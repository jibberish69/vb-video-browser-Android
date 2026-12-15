package app.videobrowser.player.desk

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Size
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.player.Frames
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** 📚 What VB Desk's server reads on this phone: the Store, the media library and the files themselves. */
class PhoneLibrary(context: Context) : DeskServer.Library {
    private val app = context.applicationContext

    override fun snapshot(): DeskSnapshot.Public? = DeskSnapshot.take(app)

    override fun isPublic(ref: VideoRef): Boolean =
        DeskSnapshot.isPublic(ref, Store.privateNames()) { DeskSnapshot.privateFile(app, it) }

    override fun open(ref: VideoRef): HttpCore.Source? {
        val u = Uri.parse(ref.uri)
        val stream: FileInputStream; val close: AutoCloseable
        if (u.scheme == "file") {
            val f = File(u.path ?: return null)
            stream = FileInputStream(f); close = stream
        } else {
            val pfd = app.contentResolver.openFileDescriptor(u, "r") ?: return null
            stream = FileInputStream(pfd.fileDescriptor); close = AutoCloseable { runCatching { stream.close() }; pfd.close() }
        }
        val ch: FileChannel = stream.channel
        val size = runCatching { ch.size() }.getOrDefault(-1L)
        // The size is part of the video's key: a different file is a different video.
        if (size < 0 || (ref.size >= 0 && size != ref.size)) { close.close(); return null }
        return object : HttpCore.Source {
            override val size = size
            override fun read(pos: Long, buf: ByteArray, len: Int): Int = ch.read(ByteBuffer.wrap(buf, 0, len), pos)
            override fun close() = close.close()
        }
    }

    override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? {
        val bmp = (if (atMs < 0) poster(ref, w) else Frames.exact(app, ref.uri, atMs)) ?: return null
        val scaled = if (bmp.width == w) bmp else Bitmap.createScaledBitmap(bmp, w, maxOf(1, bmp.height * w / maxOf(1, bmp.width)), true)
        for (q in intArrayOf(80, 60, 40)) {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() <= DeskMath.MAX_THUMB_BYTES) return out.toByteArray()
        }
        return null
    }

    /** The picture the phone's own library shows: MediaStore's thumbnail, else the frame at 1 s. */
    private fun poster(ref: VideoRef, w: Int): Bitmap? {
        val uri = Uri.parse(ref.uri)
        if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content") {
            runCatching { app.contentResolver.loadThumbnail(uri, Size(w, maxOf(1, w * 9 / 16)), null) }.getOrNull()?.let { return it }
        }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(app, uri)
            r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    // The Store's listeners are the main thread's.
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    override fun addListener(l: () -> Unit) { main.post { Store.addListener(l) } }
    override fun removeListener(l: () -> Unit) { main.post { Store.removeListener(l) } }
}
