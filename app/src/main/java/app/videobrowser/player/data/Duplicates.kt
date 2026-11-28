package app.videobrowser.player.data

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * 🧹 The same video kept more than once in the library: the same size, and the same bytes at
 * each end. Read off the main thread (it reads the files).
 */
object Duplicates {
    /**
     * Groups of the same video, each oldest first (the one kept unless another is chosen), the
     * group freeing the most room first. Links from the PC are left out.
     */
    fun find(refs: List<VideoRef>, fingerprint: (VideoRef) -> String?): List<List<VideoRef>> =
        refs.filter { !it.isRemote && it.size > 0 }
            .groupBy { it.size }.values.filter { it.size > 1 }
            .flatMap { same -> same.groupBy { fingerprint(it) }.filterKeys { it != null }.values.filter { it.size > 1 } }
            .map { g -> g.sortedWith(compareBy({ it.modified }, { it.uri })) }
            .sortedByDescending { g -> g.first().size * (g.size - 1) }

    /** The first and last megabyte of the video at [ref], and its length, as one digest (null if it can't be read). */
    fun fingerprint(context: Context, ref: VideoRef): String? = runCatching {
        context.contentResolver.openFileDescriptor(Uri.parse(ref.uri), "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                val size = ch.size()
                if (size <= 0) return@runCatching null
                val span = minOf(size, CHECK_BYTES.toLong()).toInt()
                val md = MessageDigest.getInstance("SHA-256")
                md.update(size.toString().toByteArray())
                for (at in listOf(0L, maxOf(0L, size - span)).distinct()) {
                    val buf = ByteBuffer.allocate(span)
                    var pos = at
                    while (buf.hasRemaining()) {
                        val n = ch.read(buf, pos)
                        if (n < 0) break
                        pos += n
                    }
                    md.update(buf.array(), 0, buf.position())
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }
        }
    }.getOrNull()

    private const val CHECK_BYTES = 1 shl 20
}
