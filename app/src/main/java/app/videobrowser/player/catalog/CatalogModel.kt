package app.videobrowser.player.catalog

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 🔎 The detector's model: fetched once, the first time it's needed (it isn't part of VB Player
 * itself), checked to be exactly the file expected, and kept in VB Player's own storage.
 */
object CatalogModel {
    const val URL = "https://huggingface.co/deepghs/nudenet_onnx/resolve/main/320n.onnx"
    const val SHA256 = "c15d8273adad2d0a92f014cc69ab2d6c311a06777a55545f2c4eb46f51911f0f"
    const val SIZE = 12_150_158L

    fun file(c: Context) = File(c.filesDir, "models/nudenet-320n.onnx")

    fun ready(c: Context) = file(c).length() == SIZE

    /** Fetches the model (blocking: call off the main thread), telling [progress] from 0 to 1. Throws when it can't, or the file isn't the one expected. */
    fun download(c: Context, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        if (ready(c)) return
        val out = file(c)
        out.parentFile?.mkdirs()
        val part = File(out.parentFile, out.name + ".part")
        val conn = URL(URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000; conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            if (conn.responseCode != 200) throw java.io.IOException("The download answered ${conn.responseCode}")
            val sha = MessageDigest.getInstance("SHA-256")
            var got = 0L
            conn.inputStream.use { i ->
                part.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw java.io.IOException("Stopped")
                        val n = i.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n); sha.update(buf, 0, n); got += n
                        progress((got.toFloat() / SIZE).coerceAtMost(1f))
                    }
                }
            }
            if (got != SIZE || hex(sha.digest()) != SHA256) throw java.io.IOException("The download wasn't the file expected")
            if (!part.renameTo(out)) throw java.io.IOException("Couldn't keep the download")
        } finally {
            conn.disconnect()
            part.delete()
        }
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
