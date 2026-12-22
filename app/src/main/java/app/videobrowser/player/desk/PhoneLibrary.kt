package app.videobrowser.player.desk

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.net.HttpCore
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
        DeskSnapshot.isPublic(ref, Store.privateIndex(), Prefs.hiddenFolders, DeskSnapshot.privateFiles(app))

    override fun privateSnapshot(viewer: Store.Viewer): DeskSnapshot.Private? = DeskSnapshot.takePrivate(app, viewer)

    override fun isPrivateNow(ref: VideoRef): Boolean = Store.isPrivateNow(ref) && !Store.inBin(ref.key)

    /**
     * A video's bytes: a gallery one (hidden in place too) through its content address, a vault
     * or app file as a file. Never through the phone's own caches.
     */
    override fun open(ref: VideoRef): HttpCore.Source? {
        // 🖥 Only on the store PC: passed on from there, never kept here.
        if (ref.isStored) return MediaOpener.openStored(ref.uri).let { m ->
            object : HttpCore.Source {
                override val size = m.size
                override fun read(pos: Long, buf: ByteArray, len: Int): Int = m.readAt(pos, buf, 0, len)
                override fun close() = m.close()
            }
        }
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

    /**
     * Made at about [w] wide, never at the video's full size: a 4K frame is some 33 MB, and the
     * server makes at most two of these at once. Every picture in between is recycled.
     */
    override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? {
        // 🖥 Only on the PC: the picture kept of it (none for a private one), never a frame read from there.
        val bmp = (if (ref.isStored) (if (atMs < 0) StoredRepo.poster(app, ref) else null) else if (atMs < 0) poster(ref, w) else frame(Uri.parse(ref.uri), atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, w)) ?: return null
        val scaled = if (bmp.width == w) bmp else Bitmap.createScaledBitmap(bmp, w, maxOf(1, bmp.height * w / maxOf(1, bmp.width)), true)
        try {
            for (q in intArrayOf(80, 60, 40)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() <= DeskMath.MAX_THUMB_BYTES) return out.toByteArray()
            }
            return null
        } finally {
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
    }

    /** The picture the phone's own library shows: MediaStore's thumbnail, else the frame at 1 s. */
    private fun poster(ref: VideoRef, w: Int): Bitmap? {
        val uri = Uri.parse(ref.uri)
        if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content") {
            runCatching { app.contentResolver.loadThumbnail(uri, Size(w, maxOf(1, w * 9 / 16)), null) }.getOrNull()?.let { return it }
        }
        return frame(uri, 1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w)
    }

    /** One frame, decoded at about [w] wide where Android can (8.1 and later). */
    private fun frame(uri: Uri, atUs: Long, option: Int, w: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(app, uri)
            // Fits w × 4w, so the width is what limits it (a tall phone video too).
            if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(atUs.coerceAtLeast(0), option, w, w * 4)
            else r.getFrameAtTime(atUs.coerceAtLeast(0), option)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    // The Store's listeners are the main thread's. The media library and 🙈 hidden folders count as changes too.
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val observers = HashMap<() -> Unit, ContentObserver>()
    override fun addListener(l: () -> Unit) {
        main.post {
            Store.addListener(l)
            Prefs.hiddenFoldersChanged += l
            val o = object : ContentObserver(main) { override fun onChange(selfChange: Boolean) = l() }
            observers[l] = o
            runCatching { app.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, o) }
        }
    }
    override fun removeListener(l: () -> Unit) {
        main.post {
            Store.removeListener(l)
            Prefs.hiddenFoldersChanged -= l
            observers.remove(l)?.let { o -> runCatching { app.contentResolver.unregisterContentObserver(o) } }
        }
    }
}
