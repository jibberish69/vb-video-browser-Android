package app.videobrowser.player.pcvault

import android.content.Context
import android.net.Uri
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.util.Format
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.json.JSONObject

internal data class PcCutRequest(
    val server: String, val source: String, val startMs: Long, val endMs: Long, val jobId: String,
) {
    init {
        require(id.matches(source) && id.matches(jobId) && startMs >= 0 && endMs > startMs)
        require(PcVaultExport.base(server) == server)
    }

    fun json() = JSONObject().put("source", source).put("startMs", startMs)
        .put("endMs", endMs).put("jobId", jobId)

    companion object {
        private val id = Regex("[0-9a-f]{32}")
        private val timecode = Regex("[0-9]{1,9}(:[0-9]{1,2}){0,2}([.,][0-9]{1,3})?")
        fun milliseconds(value: String): Long? {
            val digits = value.trim()
            if (!timecode.matches(digits)) return null
            return Format.parseTime(digits)?.takeIf { it <= 999_999_999_999L }
        }

        fun fromJson(o: JSONObject) = PcCutRequest(o.getString("server"), o.getString("source"),
            o.getLong("startMs"), o.getLong("endMs"), o.getString("jobId"))
    }
}

internal object PcRemoteCut {
    private fun connection(url: String, method: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        instanceFollowRedirects = false
        useCaches = false
        connectTimeout = 10_000
        readTimeout = 120_000
        setRequestProperty("Accept-Encoding", "identity")
    }

    private fun checkPeer(base: String, net: ByteArray) {
        val nonce = VaultCrypto.randomBytes(16)
        val c = connection("$base/vbv/1/hello?nonce=${VaultCrypto.hex(nonce)}", "GET")
        try {
            if (c.responseCode != 200) throw IOException("The PC vault did not accept the connection.")
            val reply = c.inputStream.use { stream ->
                val buf = ByteArray(4097)
                val input = DataInputStream(stream)
                var used = 0
                while (used < buf.size) {
                    val count = input.read(buf, used, buf.size - used)
                    if (count < 0) break
                    used += count
                }
                if (used == buf.size) throw IOException("Unexpected PC vault reply.")
                JSONObject(String(buf, 0, used, Charsets.UTF_8))
            }
            val want = VaultCrypto.hmac(net, "server".toByteArray(), nonce)
            if (!matches(want, reply.optString("proof"))) throw IOException("The PC could not confirm this vault key.")
        } finally { c.disconnect() }
    }

    private fun matches(expected: ByteArray, proof: String?): Boolean {
        if (proof == null || proof.length != expected.size * 2) return false
        return VaultCrypto.unhex(proof)?.let { MessageDigest.isEqual(expected, it) } == true
    }

    fun run(context: Context, key: ByteArray, request: PcCutRequest): VideoRef {
        val net = VaultCrypto.netKey(key)
        checkPeer(request.server, net)
        val body = request.json().toString().toByteArray(Charsets.UTF_8)
        val time = System.currentTimeMillis().toString()
        val c = connection(request.server + "/vbv/1/cut", "POST")
        try {
            c.doOutput = true
            c.readTimeout = 30 * 60_000
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("X-VBV-Time", time)
            c.setRequestProperty("X-VBV-Auth", VaultCrypto.hex(VaultCrypto.hmac(net, "cut".toByteArray(), time.toByteArray(), body)))
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code != 200) throw IOException(when (code) {
                401, 403 -> "The PC refused the request. Check the vault key and both clocks."
                404 -> "The PC could not find the source or does not support remote cutting."
                409 -> "The PC reported a job conflict. Retry, or clear the request to start another."
                400, 422 -> "The PC could not render that source or range."
                503 -> "The PC is already rendering. Wait a moment before retrying."
                else -> "The PC could not finish the cut (HTTP $code)."
            })
            val wireSize = c.contentLengthLong
            if (wireSize <= 0L) throw IOException("The PC did not send a complete result length.")
            val proof = c.getHeaderField("X-VBV-Result")
            return c.inputStream.use { stream ->
                importVideo(context, key, stream, wireSize) { fileId ->
                    matches(VaultCrypto.hmac(net, "cut-result".toByteArray(), VaultCrypto.unhex(request.jobId)!!, fileId), proof)
                }
            }
        } finally { c.disconnect() }
    }

    private fun stagingDir(context: Context) = File(context.noBackupFilesDir, "pc-cut-staging")

    /** Called once before any activity or worker starts; only unpublished imports use this folder. */
    fun discardInterruptedImports(context: Context) {
        stagingDir(context).listFiles()?.filter { it.name.startsWith(".pc-cut-") && it.extension == "part" }?.forEach { it.delete() }
    }

    /** Stage in app-private storage. A complete authenticated stream is required before its video becomes visible. */
    fun importVideo(context: Context, key: ByteArray, stream: InputStream, wireSize: Long = -1,
               acceptsId: (ByteArray) -> Boolean = { true }): VideoRef {
        val input = BufferedInputStream(stream)
        input.mark(28)
        val header = ByteArray(28).also { DataInputStream(input).readFully(it) }
        input.reset()
        val id = header.copyOfRange(4, 20)
        val fields = ByteBuffer.wrap(header, 20, 8)
        if (!header.copyOfRange(0, 4).contentEquals(VaultCrypto.MAGIC) || fields.int != VaultCrypto.CHUNK ||
            fields.int !in VaultCrypto.TAG_BYTES..VaultCrypto.MAX_META || !acceptsId(id)) {
            throw IOException("The encrypted file could not be verified for this request.")
        }
        val dir = VideoFiles.fromAppsDir(context).apply { mkdirs() }
        if (wireSize > 0 && dir.usableSpace < wireSize) throw IOException("There is not enough free space for this copy.")
        val staging = stagingDir(context).apply { mkdirs() }
        val part = File.createTempFile(".pc-cut-", ".part", staging)
        try {
            val result = part.outputStream().use { out ->
                val opened = VaultCrypto.open(key, input, out)
                out.fd.sync()
                opened
            }
            val meta = JSONObject(String(result.meta, Charsets.UTF_8))
            val size = part.length()
            if (size <= 0 || size != meta.getLong("size") ||
                (wireSize >= 0 && VaultCrypto.sealedSize(size, result.meta.size) != wireSize)) {
                throw IOException("The returned file size could not be verified.")
            }
            val shown = VideoFiles.safeName(meta.optString("name", "PC cut"), "video/mp4")
            val stem = shown.substringBeforeLast('.').take(36)
            val file = File(dir, "$stem-${VaultCrypto.hex(id)}.${shown.substringAfterLast('.')}")
            publishVerified(part, file)
            return VideoRef(uri = Uri.fromFile(file).toString(), name = file.name, size = size,
                durationMs = meta.optLong("durationMs").coerceAtLeast(0), width = meta.optInt("width").coerceAtLeast(0),
                height = meta.optInt("height").coerceAtLeast(0), folder = "Saved from other apps", modified = file.lastModified())
        } finally { part.delete() }
    }

    private fun publishVerified(staged: File, destination: File) {
        // Trusted-app imports and private renames use the same lock while choosing and publishing names.
        synchronized(VideoFiles) {
            if (destination.exists()) {
                if (!sameContents(destination, staged)) {
                    throw IOException("A different private file already has this result name.")
                }
                return
            }
            Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun sameContents(a: File, b: File): Boolean {
        if (!a.isFile || a.length() != b.length()) return false
        fun digest(f: File): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            return hash.digest()
        }
        return MessageDigest.isEqual(digest(a), digest(b))
    }
}
