package app.videobrowser.player.pcvault

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * 🖥 Sends private videos to the PC vault: each one encrypted on the phone ([VaultCrypto]) and
 * either written to a folder you pick, or sent over the home network to the PC vault program.
 * Nothing leaves the phone unencrypted, and file names on the way are random.
 *
 * Over the network (plain HTTP inside the home network: what is sent is already encrypted, and
 * both ends prove they hold the same key without sending it):
 *   GET  /vbv/1/hello?nonce=<32 hex>             → {"name":…, "proof": hex(HMAC(netKey, "server" · nonce))}
 *   HEAD /vbv/1/item/<itemTag>                    → 200 it's there already, 404 it isn't
 *   PUT  /vbv/1/file/<fileId hex>   body: the .vbv
 *        X-VBV-Item: <itemTag>   X-VBV-Time: <ms>   X-VBV-Auth: hex(HMAC(netKey, "put" · fileId · itemTag · time))
 *                                                 → 201 {"proof": hex(HMAC(netKey, "stored" · fileId))} once checked and stored
 * itemTag = hex(HMAC(netKey, "item" · name · "|" · size)): the same video is known again without naming it.
 */
object PcVaultExport {
    /** What the PC vault is told about a video, inside its encrypted file: the video's details and what VB Player saved for it. */
    fun meta(ref: VideoRef): ByteArray {
        val o = JSONObject().put("name", ref.name).put("size", ref.size).put("durationMs", ref.durationMs)
            .put("width", ref.width).put("height", ref.height).put("modified", ref.modified)
        Store.get(ref.key)?.let { r ->
            if (r.tags.isNotEmpty()) o.put("tags", JSONArray(r.tags))
            if (r.fav) o.put("fav", true)
            if (r.marks.isNotEmpty()) o.put("marks", JSONArray(r.marks))
            if (r.clips.isNotEmpty()) o.put("clips", JSONArray().apply {
                r.clips.forEach { c -> put(JSONObject().put("start", c.start).put("end", c.end).put("name", c.name).put("tags", JSONArray(c.tags))) }
            })
        }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    fun itemTag(netKey: ByteArray, ref: VideoRef): String =
        VaultCrypto.hex(VaultCrypto.hmac(netKey, "item".toByteArray(), ref.name.toByteArray(Charsets.UTF_8), "|".toByteArray(), ref.size.toString().toByteArray()))

    private fun openVideo(context: Context, ref: VideoRef): InputStream =
        context.contentResolver.openInputStream(Uri.parse(ref.uri)) ?: throw java.io.IOException("can't be read")

    /** The video's length in bytes as it is now (the library's figure when the file won't say). */
    private fun length(context: Context, ref: VideoRef): Long = runCatching {
        context.contentResolver.openAssetFileDescriptor(Uri.parse(ref.uri), "r")?.use { it.length }?.takeIf { it >= 0 }
    }.getOrNull() ?: ref.size

    /** "host", "host:port" or a whole http address → the PC vault's base address. */
    fun base(address: String): String? {
        var a = address.trim().removeSuffix("/")
        if (a.isEmpty() || a.any { it.isWhitespace() }) return null
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://$a"
        val u = runCatching { URL(a) }.getOrNull() ?: return null
        if (u.host.isNullOrEmpty()) return null
        return "${u.protocol}://${u.host}:${if (u.port > 0) u.port else DEFAULT_PORT}"
    }
    const val DEFAULT_PORT = 8788

    /* ---------- to a folder ---------- */

    /** Writes [ref] encrypted into the picked folder [tree] under a random name. Gives the bytes written. */
    fun toFolder(context: Context, tree: Uri, ref: VideoRef, key: ByteArray, progress: (Long) -> Unit, cancelled: () -> Boolean): Long {
        val cr = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val fileId = VaultCrypto.randomBytes(16)
        val doc = DocumentsContract.createDocument(cr, parent, "application/octet-stream", VaultCrypto.hex(fileId) + ".vbv")
            ?: throw java.io.IOException("the folder wouldn't take a new file")
        try {
            val m = meta(ref)
            openVideo(context, ref).use { input ->
                (cr.openOutputStream(doc) ?: throw java.io.IOException("the folder wouldn't take a new file")).buffered(1 shl 16).use { out ->
                    VaultCrypto.seal(key, m, input, out, fileId, progress, cancelled)
                }
            }
            return VaultCrypto.sealedSize(length(context, ref), m.size)
        } catch (e: Exception) {
            // Half a file is no use to the PC vault: taken away again.
            runCatching { DocumentsContract.deleteDocument(cr, doc) }
            throw e
        }
    }

    /* ---------- over the home network ---------- */

    class Refused(why: String) : Exception(why)

    private fun open(url: String, method: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 8_000
        readTimeout = 60_000
        useCaches = false
    }

    /** Says hello to the PC vault at [base]: its name, once it has proved it holds the same key. */
    fun hello(base: String, key: ByteArray): String {
        val net = VaultCrypto.netKey(key)
        val nonce = VaultCrypto.randomBytes(16)
        val c = open("$base/vbv/1/hello?nonce=${VaultCrypto.hex(nonce)}", "GET")
        try {
            if (c.responseCode != 200) throw Refused("the PC vault answered ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText().take(4096) })
            val want = VaultCrypto.hex(VaultCrypto.hmac(net, "server".toByteArray(), nonce))
            if (!java.security.MessageDigest.isEqual(want.toByteArray(), o.optString("proof").lowercase().toByteArray()))
                throw Refused("that PC vault has a different key (restore this phone's key there first)")
            return o.optString("name").take(60).ifEmpty { "PC vault" }
        } finally { c.disconnect() }
    }

    /** Whether the PC vault has this very video already (by name and size, told without naming it). */
    fun has(base: String, key: ByteArray, ref: VideoRef): Boolean {
        val c = open("$base/vbv/1/item/${itemTag(VaultCrypto.netKey(key), ref)}", "HEAD")
        return try { c.responseCode == 200 } finally { c.disconnect() }
    }

    /** Sends [ref] encrypted to the PC vault at [base]; done only once the PC vault has proved it checked and stored it. */
    fun toPc(context: Context, base: String, ref: VideoRef, key: ByteArray, progress: (Long) -> Unit, cancelled: () -> Boolean): Long {
        val net = VaultCrypto.netKey(key)
        val fileId = VaultCrypto.randomBytes(16)
        val idHex = VaultCrypto.hex(fileId)
        val tag = itemTag(net, ref)
        val time = System.currentTimeMillis().toString()
        val m = meta(ref)
        val total = VaultCrypto.sealedSize(length(context, ref), m.size)
        val c = open("$base/vbv/1/file/$idHex", "PUT")
        try {
            c.doOutput = true
            c.setFixedLengthStreamingMode(total)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("X-VBV-Item", tag)
            c.setRequestProperty("X-VBV-Time", time)
            c.setRequestProperty("X-VBV-Auth", VaultCrypto.hex(VaultCrypto.hmac(net, "put".toByteArray(), fileId, tag.toByteArray(), time.toByteArray())))
            openVideo(context, ref).use { input -> c.outputStream.buffered(1 shl 16).use { out -> VaultCrypto.seal(key, m, input, out, fileId, progress, cancelled) } }
            val code = c.responseCode
            if (code != 201 && code != 200) throw Refused("the PC vault answered $code")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText().take(4096) })
            val want = VaultCrypto.hex(VaultCrypto.hmac(net, "stored".toByteArray(), fileId))
            if (!java.security.MessageDigest.isEqual(want.toByteArray(), o.optString("proof").lowercase().toByteArray()))
                throw Refused("the PC vault didn't confirm it stored the video")
            return total
        } finally { c.disconnect() }
    }

    /* ---------- the job ---------- */

    /** One export under way (or just done): which video, how far, what went wrong. */
    class Job(val refs: List<VideoRef>, val where: String) {
        @Volatile var index = 0
        @Volatile var bytes = 0L
        @Volatile var sent = 0
        @Volatile var skipped = 0
        val failed = java.util.concurrent.CopyOnWriteArrayList<Pair<VideoRef, String>>()
        @Volatile var finished = false
        @Volatile var cancelled = false
    }

    @Volatile var current: Job? = null
        private set
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun tell() = main.post { listeners.forEach { it() } }
    fun busy() = current?.finished == false
    fun cancel() { current?.cancelled = true }
    fun resetForTest() { current = null; listeners.clear() }

    /**
     * Starts sending [refs]: into the folder [tree], or to the PC vault at [base] (one of the two).
     * Videos made private-no-more meanwhile, and (over the network) ones the PC vault has, are passed over.
     */
    fun start(context: Context, refs: List<VideoRef>, key: ByteArray, tree: Uri? = null, base: String? = null): Job? {
        if (busy() || refs.isEmpty() || (tree == null) == (base == null)) return null
        val app = context.applicationContext
        val job = Job(refs, if (tree != null) "the folder" else "the PC vault")
        current = job
        Thread({
            val wake = runCatching {
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vbplayer:pcvault").apply { acquire(6 * 60 * 60_000L) }
            }.getOrNull()
            try {
                if (base != null) hello(base, key)
                for ((i, r) in refs.withIndex()) {
                    if (job.cancelled) break
                    job.index = i; job.bytes = 0; tell()
                    // Only what is private right now leaves this way.
                    if (!Store.isPrivate(r.key) || r.isRemote) { job.skipped++; continue }
                    try {
                        if (base != null && has(base, key, r)) { job.skipped++; continue }
                        var last = 0L
                        val progress = { b: Long -> job.bytes = b; if (b - last >= (4 shl 20)) { last = b; tell() } }
                        if (tree != null) toFolder(app, tree, r, key, progress) { job.cancelled } else toPc(app, base!!, r, key, progress) { job.cancelled }
                        job.sent++
                    } catch (_: VaultCrypto.Cancelled) {
                        break
                    } catch (e: Exception) {
                        if (job.cancelled) break
                        job.failed += r to (e.message ?: e.javaClass.simpleName)
                        // The PC isn't answering at all: the rest would fail the same way.
                        if (e is java.net.ConnectException || e is java.net.UnknownHostException || e is java.net.SocketTimeoutException) break
                    }
                }
            } catch (e: Exception) {
                job.failed += refs.first() to (e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { wake?.release() }
                job.finished = true
                tell()
            }
        }, "pcvault-export").start()
        tell()
        return job
    }
}
