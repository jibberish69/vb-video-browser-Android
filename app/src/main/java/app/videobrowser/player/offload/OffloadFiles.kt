package app.videobrowser.player.offload

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.transfer.core.TransferMath
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/** 📄 The phone's own files, as the way to the PC and back needs them. Off the main thread. */
internal object OffloadFiles {
    /** A video of the phone's library: what can be kept only on the PC, and be put in Recently deleted. */
    fun inGallery(ref: VideoRef) = ref.uri.startsWith("content://media/")

    /** A file opened for reading at any place. */
    class Open(private val stream: FileInputStream, private val fd: Closeable) : Closeable {
        private val channel: FileChannel = stream.channel
        val size: Long get() = channel.size()
        fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int = channel.read(ByteBuffer.wrap(buf, off, len), pos)
        /** Exactly [len] bytes from [pos], or null. */
        fun bytes(pos: Long, len: Int): ByteArray? {
            val b = ByteArray(len); var n = 0
            while (n < len) { val r = read(pos + n, b, n, len - n); if (r <= 0) return null; n += r }
            return b
        }
        override fun close() { runCatching { stream.close() }; runCatching { fd.close() } }
    }

    /** Throws when it can't be opened. */
    fun open(c: Context, uri: String): Open {
        val u = Uri.parse(uri)
        if (u.scheme == "file") return FileInputStream(File(u.path!!)).let { Open(it, it) }
        val fd = c.contentResolver.openFileDescriptor(u, "r") ?: throw IOException("not there")
        return Open(FileInputStream(fd.fileDescriptor), fd)
    }

    /**
     * Hashes a whole file as the PC does (`listHash`), going on where [done] ends: the hashes of its first
     * whole slices. Null when [stop] turned true ([done] then has what was read so far). Throws when it
     * isn't [size] bytes, or can't be read to its end.
     */
    fun hash(open: Open, size: Long, done: MutableList<ByteArray> = ArrayList(), stop: () -> Boolean = { false }): String? {
        if (open.size != size) throw IOException("another size")
        val h = TransferMath.SliceHasher(done.size.toLong()) { _, b -> done += b }
        val buf = ByteArray(256 * 1024)
        var pos = done.size * TransferMath.SLICE
        while (pos < size) {
            if (stop()) return null
            val n = open.read(pos, buf, 0, minOf(buf.size.toLong(), size - pos).toInt())
            if (n <= 0) throw IOException("it ended early")
            h.update(buf, 0, n); pos += n
        }
        h.finish()
        return TransferMath.listHashHex(done)
    }

    /** What Android's index says of a gallery entry, in Recently deleted or not. */
    enum class Where {
        /** In the gallery. */ PRESENT,
        /** In Recently deleted. */ TRASHED,
        /** Android has no such entry any more. */ GONE,
        /** Android couldn't be asked, or didn't say. Never taken as gone. */ UNKNOWN,
    }

    /** [stamp]: size, date and, from Android 11, the generation Android gave its last change ("" when not all are known). */
    class Row(val where: Where, val stamp: String = "", val taken: Long = 0, val path: String = "", val mime: String = "")

    /** For tests: what the phone's index says. */
    @Volatile var rows: (Context, String) -> Row = ::ask

    fun row(c: Context, uri: String): Row = rows(c, uri)

    private fun ask(c: Context, uri: String): Row = try {
        val cols = listOfNotNull(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.Video.Media.DATE_TAKEN,
            @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA,
            if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.IS_PENDING else null,
            if (Build.VERSION.SDK_INT >= 30) MediaStore.MediaColumns.IS_TRASHED else null,
            if (Build.VERSION.SDK_INT >= 30) MediaStore.MediaColumns.GENERATION_MODIFIED else null).toTypedArray()
        val u = Uri.parse(uri)
        val q = if (Build.VERSION.SDK_INT >= 30) c.contentResolver.query(u, cols, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }, null) else c.contentResolver.query(u, cols, null, null, null)
        q?.use { r ->
            if (!r.moveToFirst()) return Row(if (app.videobrowser.player.data.Trash.fullAccess(c)) Where.GONE else Where.UNKNOWN)
            fun i(col: String) = r.getColumnIndex(col).takeIf { it >= 0 && !r.isNull(it) }
            fun n(col: String) = i(col)?.let(r::getLong)
            fun s(col: String) = i(col)?.let(r::getString) ?: ""
            val trashed = if (Build.VERSION.SDK_INT >= 30) n(MediaStore.MediaColumns.IS_TRASHED) else 0L
            val pending = if (Build.VERSION.SDK_INT >= 29) n(MediaStore.MediaColumns.IS_PENDING) else 0L
            val generation = if (Build.VERSION.SDK_INT >= 30) n(MediaStore.MediaColumns.GENERATION_MODIFIED) else 0L
            val size = n(MediaStore.MediaColumns.SIZE); val date = n(MediaStore.MediaColumns.DATE_MODIFIED)
            Row(when { trashed == null || pending == null || pending != 0L -> Where.UNKNOWN; trashed != 0L -> Where.TRASHED; else -> Where.PRESENT },
                // A generation counts only within one build of the phone's index: Android starts again when it makes a new one.
                if (size == null || date == null || generation == null) "" else "$size $date $generation " + if (Build.VERSION.SDK_INT >= 30) MediaStore.getVersion(c) else "",
                n(MediaStore.Video.Media.DATE_TAKEN) ?: 0,
                @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= 29) s(MediaStore.MediaColumns.RELATIVE_PATH) else s(MediaStore.MediaColumns.DATA),
                s(MediaStore.MediaColumns.MIME_TYPE))
        } ?: Row(Where.UNKNOWN)
    } catch (_: Exception) { Row(Where.UNKNOWN) }

    /** Tells a file that changed from one that didn't; "" when that can't be told. */
    fun stamp(c: Context, ref: VideoRef): String {
        val u = Uri.parse(ref.uri)
        if (u.scheme == "file") return File(u.path ?: return "").let { if (it.isFile) "${it.length()} ${it.lastModified()}" else "" }
        return row(c, ref.uri).takeIf { it.where == Where.PRESENT }?.stamp ?: ""
    }

    /** Does an unchanged [stamp] of a gallery video mean unchanged bytes? Only with Android 11's generations: a file's date can be set back. */
    fun stampTells(ref: VideoRef) = Build.VERSION.SDK_INT >= 30 && inGallery(ref)

    /** Reads all of [ref] and says whether it is [sha]: its stamp if so and it didn't change meanwhile, else null. Null also when [stop]ped. */
    fun same(c: Context, ref: VideoRef, sha: String, stop: () -> Boolean = { false }): String? = runCatching {
        val before = stamp(c, ref)
        if (before.isEmpty() || !open(c, ref.uri).use { TransferMath.sameHex(hash(it, ref.size, stop = stop), sha) }) null
        else before.takeIf { stamp(c, ref) == it }
    }.getOrNull()

    /** Makes a rename or a new file in [dir] last (where Android allows it). */
    fun syncDir(dir: File?) { runCatching { FileChannel.open(dir!!.toPath(), StandardOpenOption.READ).use { it.force(true) } } }

    /** Has [f] on disk. False when it can't be said. */
    fun sync(f: File): Boolean = runCatching { java.io.RandomAccessFile(f, "rw").use { it.fd.sync() }; syncDir(f.parentFile) }.isSuccess

    fun resetForTest() { rows = ::ask }
}
