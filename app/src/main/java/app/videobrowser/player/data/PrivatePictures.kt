package app.videobrowser.player.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.Frames
import java.io.File
import java.io.IOException

/**
 * 📷 Frames saved from private videos (and 🖼 GIFs made from private edits): in VB Player's own storage, next to its private videos
 * (so, like them, out of the gallery, other apps and Google's cloud backup). Shown in 🔒 Private →
 * ⋮ → 📷 Pictures.
 */
object PrivatePictures {
    fun dir(context: Context) = File(VideoFiles.privateDir(context), "pictures")

    /** Newest first. */
    fun list(context: Context): List<File> =
        (dir(context).listFiles() ?: emptyArray())
            .filter { it.isFile && !it.name.startsWith(".") && (it.name.endsWith(".jpg", ignoreCase = true) || isGif(it)) && it.length() > 0 }
            .sortedByDescending { it.lastModified() }

    fun count(context: Context) = list(context).size

    /**
     * Saves [b] as [fileName] (or a free name like it); written whole or not at all. Each save
     * writes a file of its own, and the name is picked when it's done (one at a time), so two
     * saves at once never share either.
     */
    fun save(context: Context, b: Bitmap, fileName: String): File {
        val d = dir(context).apply { mkdirs() }
        val tmp = File.createTempFile(".pic-", ".part", d)
        try {
            tmp.outputStream().use { if (!b.compress(Bitmap.CompressFormat.JPEG, 95, it)) throw IOException("couldn't make the picture") }
            synchronized(this) {
                val f = File(d, ExportPlan.unique(fileName) { File(d, it).exists() })
                if (!tmp.renameTo(f)) throw IOException("couldn't save the picture")
                return f
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun isGif(f: File) = f.name.endsWith(".gif", ignoreCase = true)

    /** 🖼 Keeps a picture already made (a GIF of a private edit) here, as [fileName] or a free name like it. */
    fun keep(context: Context, made: File, fileName: String): File {
        val d = dir(context).apply { mkdirs() }
        val tmp = File.createTempFile(".pic-", ".part", d)
        try {
            made.inputStream().use { i -> tmp.outputStream().use { i.copyTo(it) } }
            synchronized(this) {
                val f = File(d, ExportPlan.unique(fileName) { File(d, it).exists() })
                if (!tmp.renameTo(f)) throw IOException("couldn't save the picture")
                return f
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun delete(context: Context, f: File): Boolean =
        f.canonicalPath.startsWith(dir(context).canonicalPath + File.separator) && f.delete()

    /** ⬇ A copy in the phone's gallery, only when asked (Pictures/VB Player). */
    fun copyToGallery(context: Context, f: File) {
        if (isGif(f)) { Frames.saveFile(context, f, f.name, "image/gif"); return }
        val b = BitmapFactory.decodeFile(f.path) ?: throw IOException("couldn't read the picture")
        Frames.save(context, b, f.name)
    }
}
