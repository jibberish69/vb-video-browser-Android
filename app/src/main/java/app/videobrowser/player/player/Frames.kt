package app.videobrowser.player.player

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Zoom
import java.io.File

/** 📷 Saving the frame showing as a picture, in the phone's Pictures/VB Player. */
object Frames {
    const val FOLDER = "VB Player"

    /**
     * The video's own frame at [timeMs], at its full size (null when it can't be read this way,
     * e.g. a format Android's frame reader lacks).
     */
    fun exact(context: Context, uri: String, timeMs: Long): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            val u = Uri.parse(uri)
            if (u.scheme == "http" || u.scheme == "https") r.setDataSource(uri, HashMap()) else r.setDataSource(context, u)
            r.getFrameAtTime(timeMs.coerceAtLeast(0) * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * 🖼 The frame as the video's [look] shows it: in its forced shape ([shape]: false for a picture
     * already in that shape, as taken from the screen), turned and mirrored.
     */
    fun applyLook(b: Bitmap, look: Look, shape: Boolean = true): Bitmap {
        if (look.isPlain) return b
        var out = b
        if (shape) {
            val (w, _) = LookMath.shownSize(b.width, b.height, look.copy(turn = 0))
            if (w != b.width && w > 0) out = Bitmap.createScaledBitmap(out, w, out.height, true)
        }
        if (look.turn % 360 != 0 || look.mirror) {
            val m = Matrix()
            m.postRotate(look.turn.toFloat())
            if (look.mirror) m.postScale(-1f, 1f)
            out = Bitmap.createBitmap(out, 0, 0, out.width, out.height, m, true)
        }
        return out
    }

    /** Only the part a zoom shows. */
    fun crop(b: Bitmap, z: Zoom): Bitmap {
        if (!z.isZoomed) return b
        val c = FrameMath.crop(b.width, b.height, z.s, z.x, z.y)
        return Bitmap.createBitmap(b, c[0], c[1], c[2] - c[0], c[3] - c[1])
    }

    /** The video it's from was hidden while the picture was being saved: it must be kept privately instead. */
    class BecamePrivate : Exception("its video was hidden meanwhile")

    /**
     * Saves it as a JPEG in Pictures/VB Player, where the gallery sees it. Android 8 and 9 need the
     * storage permission. [staysPrivate] is asked at the last moment, with the saved data's lock
     * held (hiding takes it too): if its video was hidden meanwhile, nothing shows up and
     * [BecamePrivate] is thrown.
     */
    fun save(context: Context, b: Bitmap, fileName: String, staysPrivate: () -> Boolean = { false }): Uri =
        saveAs(context, fileName, "image/jpeg", staysPrivate) { out ->
            if (!b.compress(Bitmap.CompressFormat.JPEG, 95, out)) throw java.io.IOException("couldn't make the picture")
        }

    /** 🖼 A picture already made (a GIF), copied into Pictures/VB Player the same way as [save]. */
    fun saveFile(context: Context, f: File, fileName: String, mime: String, staysPrivate: () -> Boolean = { false }): Uri =
        saveAs(context, fileName, mime, staysPrivate) { out -> f.inputStream().use { it.copyTo(out) } }

    private fun saveAs(context: Context, fileName: String, mime: String, staysPrivate: () -> Boolean, write: (java.io.OutputStream) -> Unit): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + FOLDER)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("Android didn't make room for the picture")
            try {
                resolver.openOutputStream(uri)?.use { write(it) }
                    ?: throw IllegalStateException("Android didn't open the picture for writing")
                // Still pending, so unseen: shown only if its video is still not private.
                synchronized(app.videobrowser.player.data.Store) {
                    if (staysPrivate()) throw BecamePrivate()
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                }
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            return uri
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), FOLDER).apply { mkdirs() }
        // Written under a name the gallery passes over (it starts with a dot), then given its own.
        val part = File.createTempFile(".vb-", ".part", dir)
        lateinit var f: File
        try {
            part.outputStream().use { write(it) }
            synchronized(app.videobrowser.player.data.Store) {
                if (staysPrivate()) throw BecamePrivate()
                f = File(dir, app.videobrowser.player.player.ExportPlan.unique(fileName) { File(dir, it).exists() })
                if (!part.renameTo(f)) throw java.io.IOException("couldn't name the picture")
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        MediaScannerConnection.scanFile(context, arrayOf(f.path), arrayOf(mime), null)
        return Uri.fromFile(f)
    }

    /** Takes a picture [save]d or [saveFile]d back out of the gallery. */
    fun remove(context: Context, uri: Uri) {
        runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else context.contentResolver.delete(uri, null, null) }
    }
}
