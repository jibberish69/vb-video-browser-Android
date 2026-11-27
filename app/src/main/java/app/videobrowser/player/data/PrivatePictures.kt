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
 * 📷 Frames saved from private videos: JPEGs in VB Player's own storage, next to its private videos
 * (so, like them, out of the gallery, other apps and Google's cloud backup). Shown in 🔒 Private →
 * ⋮ → 📷 Pictures.
 */
object PrivatePictures {
    fun dir(context: Context) = File(VideoFiles.privateDir(context), "pictures")

    /** Newest first. */
    fun list(context: Context): List<File> =
        (dir(context).listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".jpg", ignoreCase = true) && it.length() > 0 }
            .sortedByDescending { it.lastModified() }

    fun count(context: Context) = list(context).size

    /** Saves [b] as [fileName] (or a free name like it); written whole or not at all. */
    fun save(context: Context, b: Bitmap, fileName: String): File {
        val d = dir(context).apply { mkdirs() }
        val name = ExportPlan.unique(fileName) { File(d, it).exists() }
        val tmp = File(d, ".$name.part")
        tmp.outputStream().use { if (!b.compress(Bitmap.CompressFormat.JPEG, 95, it)) throw IOException("couldn't make the picture") }
        val f = File(d, name)
        if (!tmp.renameTo(f)) { tmp.delete(); throw IOException("couldn't save the picture") }
        return f
    }

    fun delete(context: Context, f: File): Boolean =
        f.canonicalPath.startsWith(dir(context).canonicalPath + File.separator) && f.delete()

    /** ⬇ A copy in the phone's gallery, only when asked (Pictures/VB Player). */
    fun copyToGallery(context: Context, f: File) {
        val b = BitmapFactory.decodeFile(f.path) ?: throw IOException("couldn't read the picture")
        Frames.save(context, b, f.name)
    }
}
