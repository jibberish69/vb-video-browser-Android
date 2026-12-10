package app.videobrowser.player.pcvault

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import app.videobrowser.player.data.Privacy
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
 *   PUT  /vbv/1/file/<fileId hex>   body: the .vbv
 *        X-VBV-Item: <itemTag>   X-VBV-Time: <ms>   X-VBV-Auth: hex(HMAC(netKey, "put" · fileId · itemTag · time))
 *                                                 → 201 {"proof": hex(HMAC(netKey, "stored" · fileId))} once checked and stored
 * itemTag = hex(HMAC(netKey, "item" · name · "|" · size)): a legacy routing hint, never proof of media or metadata identity.
 */
object PcVaultExport {
    /** What the PC vault is told about a video, inside its encrypted file: the video's details and what VB Player saved for it. */
    fun meta(ref: VideoRef, byteCount: Long = ref.size): ByteArray {
        val o = JSONObject().put("name", ref.name).put("size", byteCount).put("durationMs", ref.durationMs)
            .put("width", ref.width).put("height", ref.height).put("modified", ref.modified)
        synchronized(Store) {
            Store.get(ref.key)?.takeIf { it.ref.uri == ref.uri }?.let { record ->
                if (record.tags.isNotEmpty()) o.put("tags", JSONArray(record.tags))
                if (record.fav) o.put("fav", true)
                if (record.marks.isNotEmpty()) o.put("marks", JSONArray(record.marks))
                if (record.clips.isNotEmpty()) o.put("clips", Store.Codec.clipsJson(record.clips, includeEmptyLabels = true))
            }
        }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    fun itemTag(netKey: ByteArray, ref: VideoRef): String =
        VaultCrypto.hex(VaultCrypto.hmac(netKey, "item".toByteArray(), ref.name.toByteArray(Charsets.UTF_8), "|".toByteArray(), ref.size.toString().toByteArray()))

    /** Binds a PC receipt to the local source without keeping private filenames or URIs in preferences. */
    private fun sourceTag(net: ByteArray, server: String, fileId: String, ref: VideoRef): String {
        val fields = JSONArray().put("vbv1 local receipt").put(server).put(fileId)
            .put(ref.uri).put(ref.key).put(ref.modified).put(ref.durationMs)
        val tag = VaultCrypto.hmac(net, fields.toString().toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(tag, android.util.Base64.NO_WRAP)
    }

    data class UploadedSource(val id: String, val ref: VideoRef)

    private const val RECENT_LIMIT = 24
    private val fileIdPattern = Regex("[0-9a-f]{32}")
    private data class Receipt(val id: String, val proof: String, val localTag: String)

    private fun receiptHistory(values: Map<String, *>, fingerprint: String): List<Receipt> {
        val history = mutableListOf<Receipt>()
        val raw = values["recentSources_$fingerprint"] as? String
        val rows = raw?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (rows != null) {
            for (i in 0 until minOf(rows.length(), RECENT_LIMIT)) {
                val row = rows.optJSONArray(i) ?: continue
                val id = row.optString(0)
                if (fileIdPattern.matches(id)) history.add(Receipt(id, row.optString(1), row.optString(2)))
            }
        }
        // Older installations saved one receipt. It can still be matched to the correct PC
        // using its original proof, even though it predates the local lookup tag.
        val oldId = values["lastSent_$fingerprint"] as? String
        val oldProof = values["lastSource_$fingerprint"] as? String
        if (oldId != null && oldProof != null && fileIdPattern.matches(oldId) && history.none { it.id == oldId }) {
            history.add(0, Receipt(oldId, oldProof, ""))
        }
        return history
    }

    /** Call only after the PC confirms the complete encrypted upload. No names or URIs are persisted. */
    @Synchronized
    internal fun rememberConfirmed(context: Context, key: ByteArray, server: String, fileId: String, ref: VideoRef) {
        val prefs = context.getSharedPreferences("pcvault", Context.MODE_PRIVATE)
        val fingerprint = VaultCrypto.fingerprint(key)
        val net = VaultCrypto.netKey(key)
        val latest = Receipt(fileId, sourceTag(net, server, fileId, ref), sourceTag(net, server, "", ref))
        val rows = JSONArray()
        val previous = receiptHistory(prefs.all, fingerprint).filter { it.id != fileId }
        for (receipt in (listOf(latest) + previous).take(RECENT_LIMIT)) {
            rows.put(JSONArray().put(receipt.id).put(receipt.proof).put(receipt.localTag))
        }
        prefs.edit().putString("recentSources_$fingerprint", rows.toString())
            .putString("lastSent_$fingerprint", latest.id)
            .putString("lastSource_$fingerprint", latest.proof).apply()
    }

    /** Matches receipts to this server and the exact files still in the unlocked private area. Use off the UI thread. */
    fun recentSources(context: Context, key: ByteArray, base: String, fileId: String? = null): List<UploadedSource> {
        if (!Privacy.unlocked || Privacy.decoy) return emptyList()
        val server = PcVaultExport.base(base) ?: return emptyList()
        val prefs = context.getSharedPreferences("pcvault", Context.MODE_PRIVATE)
        val receipts = receiptHistory(prefs.all, VaultCrypto.fingerprint(key)).filter { fileId == null || it.id == fileId }
        if (receipts.isEmpty()) return emptyList()
        val net = VaultCrypto.netKey(key)
        val refs = Store.all(private = true).map { it.ref }
        val byTag = refs.associateBy { sourceTag(net, server, "", it) }
        val found = receipts.mapNotNull { receipt ->
            val ref = if (receipt.localTag.isEmpty()) {
                refs.firstOrNull { sourceTag(net, server, receipt.id, it) == receipt.proof }
            } else {
                byTag[receipt.localTag]?.takeIf { sourceTag(net, server, receipt.id, it) == receipt.proof }
            }
            ref?.takeIf { Store.isPrivateUri(it.uri) }?.let { UploadedSource(receipt.id, it) }
        }
        return if (Privacy.unlocked && !Privacy.decoy) found.distinctBy { it.ref.uri } else emptyList()
    }

    fun lastSource(context: Context, key: ByteArray, base: String, fileId: String): VideoRef? =
        recentSources(context, key, base, fileId).firstOrNull()?.ref

    private fun openVideo(context: Context, ref: VideoRef): InputStream =
        context.contentResolver.openInputStream(Uri.parse(ref.uri)) ?: throw java.io.IOException("can't be read")

    /** SAF providers can omit a length. Count once in that case so the authenticated metadata is accurate. */
    private fun length(context: Context, ref: VideoRef, cancelled: () -> Boolean): Long {
        val measured = runCatching {
            context.contentResolver.openAssetFileDescriptor(Uri.parse(ref.uri), "r")?.use { it.length }
        }.getOrNull()
        if (measured != null && measured >= 0) return measured
        return openVideo(context, ref).use { input ->
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                if (cancelled()) throw VaultCrypto.Cancelled()
                val n = input.read(buffer)
                if (n < 0) break
                size += n
            }
            size
        }
    }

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
            val plainSize = length(context, ref, cancelled)
            val m = meta(ref, plainSize)
            var written = 0L
            openVideo(context, ref).use { input ->
                (cr.openOutputStream(doc) ?: throw java.io.IOException("the folder wouldn't take a new file")).buffered(1 shl 16).use { out ->
                    VaultCrypto.seal(key, m, input, out, fileId, { bytes -> written = bytes; progress(bytes) }, cancelled)
                }
            }
            if (written != plainSize) throw java.io.IOException("Video length changed during export")
            return VaultCrypto.sealedSize(written, m.size)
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
        instanceFollowRedirects = false
    }

    /** Keep a misconfigured host from allocating a large reply before its proof is checked. */
    private fun readReply(connection: HttpURLConnection): JSONObject {
        val bytes = ByteArray(4097)
        var count = 0
        connection.inputStream.use { input ->
            while (count < bytes.size) {
                val n = input.read(bytes, count, bytes.size - count)
                if (n < 0) break
                count += n
            }
        }
        if (count == bytes.size) throw Refused("the PC vault reply is too large")
        return JSONObject(String(bytes, 0, count, Charsets.UTF_8))
    }

    /** Says hello to the PC vault at [base]: its name, once it has proved it holds the same key. */
    fun hello(base: String, key: ByteArray): String {
        val net = VaultCrypto.netKey(key)
        val nonce = VaultCrypto.randomBytes(16)
        val c = open("$base/vbv/1/hello?nonce=${VaultCrypto.hex(nonce)}", "GET")
        try {
            if (c.responseCode != 200) throw Refused("the PC vault answered ${c.responseCode}")
            val o = readReply(c)
            val want = VaultCrypto.hex(VaultCrypto.hmac(net, "server".toByteArray(), nonce))
            if (!java.security.MessageDigest.isEqual(want.toByteArray(), o.optString("proof").lowercase().toByteArray()))
                throw Refused("that PC vault has a different key (restore this phone's key there first)")
            return o.optString("name").take(60).ifEmpty { "PC vault" }
        } finally { c.disconnect() }
    }

    /** Sends [ref] encrypted to the PC vault at [base]; done only once the PC vault has proved it checked and stored it. */
    fun toPc(context: Context, base: String, ref: VideoRef, key: ByteArray, progress: (Long) -> Unit, cancelled: () -> Boolean): Long {
        val net = VaultCrypto.netKey(key)
        val fileId = VaultCrypto.randomBytes(16)
        val idHex = VaultCrypto.hex(fileId)
        val plainSize = length(context, ref, cancelled)
        val tag = itemTag(net, ref.copy(size = plainSize))
        val time = System.currentTimeMillis().toString()
        val m = meta(ref, plainSize)
        val total = VaultCrypto.sealedSize(plainSize, m.size)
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
            val o = readReply(c)
            val want = VaultCrypto.hex(VaultCrypto.hmac(net, "stored".toByteArray(), fileId))
            if (!java.security.MessageDigest.isEqual(want.toByteArray(), o.optString("proof").lowercase().toByteArray()))
                throw Refused("the PC vault didn't confirm it stored the video")
            rememberConfirmed(context, key, base, idHex, ref)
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
        val remaining: Int get() = refs.size - sent - skipped - failed.size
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
     * Recheck privacy at send time. The receiver deduplicates authenticated contents and metadata.
     */
    @Synchronized
    fun start(context: Context, refs: List<VideoRef>, key: ByteArray, tree: Uri? = null, base: String? = null): Job? {
        if (busy() || refs.isEmpty() || (tree == null) == (base == null)) return null
        val app = context.applicationContext
        val job = Job(refs.toList(), if (tree != null) "the folder" else "the PC vault")
        current = job
        Thread({
            val wake = runCatching {
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vbplayer:pcvault").apply { acquire(6 * 60 * 60_000L) }
            }.getOrNull()
            try {
                if (base != null) hello(base, key)
                for ((i, r) in job.refs.withIndex()) {
                    if (job.cancelled) break
                    job.index = i; job.bytes = 0; tell()
                    // Only what is private right now leaves this way.
                    if (!Store.isPrivate(r.key) || r.isRemote) { job.skipped++; continue }
                    try {
                        // A name/size match cannot verify either the bytes or the current clip metadata.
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
                job.failed += job.refs.first() to (e.message ?: e.javaClass.simpleName)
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
