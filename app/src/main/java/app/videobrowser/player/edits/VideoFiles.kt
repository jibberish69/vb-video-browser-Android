package app.videobrowser.player.edits

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.ExportPlan
import java.io.File

/** Where saved edits go. */
object VideoFiles {
    /** The folder, under the phone's Movies, that saved edits go in. */
    const val FOLDER = "VB Player"

    /**
     * Private videos VB Player makes stay in its own storage: never in Android's media library, the
     * gallery or other apps, and not in Android's cloud backup. Uninstalling VB Player deletes them.
     */
    fun privateDir(context: Context) = File(context.filesDir, "private-videos")

    /** Private videos other trusted apps handed back (a cut clip from Clip Cutter, say). */
    fun fromAppsDir(context: Context) = File(privateDir(context), "from-apps")

    /** The kinds of video file kept in the private folders. */
    private val videoExtensions = setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "ts", "avi")

    /** A file name for a video handed in as [shown] (its type [mime]): no folders, a video extension. */
    fun safeName(shown: String?, mime: String?): String {
        var n = (shown ?: "").substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim().trimStart('.')
        if (n.isEmpty()) n = "Video"
        var ext = n.substringAfterLast('.', "").lowercase()
        if (ext in videoExtensions) {
            n = n.substringBeforeLast('.')
        } else {
            val fromMime = mime?.substringAfter("video/", "")?.let { if (it == "quicktime") "mov" else if (it == "x-matroska") "mkv" else it }
            ext = fromMime?.takeIf { it in videoExtensions } ?: "mp4"
        }
        // A long name is shortened before its extension, which it always keeps (the private list needs it).
        n = ExportPlan.fit(n, 120, 220).trimEnd().trimEnd('.').ifEmpty { "Video" }
        return "$n.$ext"
    }

    /**
     * Whether the video at [uri] is still there to play (not deleted, nor in 🗑 Recently deleted):
     * checked before ↩ Replace the original deletes the video it was made from.
     */
    fun stillThere(context: Context, uri: String): Boolean = runCatching {
        val u = Uri.parse(uri)
        if (u.scheme == "file") return@runCatching File(u.path ?: return@runCatching false).let { it.isFile && it.length() > 0 }
        if (android.os.Build.VERSION.SDK_INT >= 30 && u.authority == android.provider.MediaStore.AUTHORITY) {
            val trashed = context.contentResolver.query(u, arrayOf(android.provider.MediaStore.MediaColumns.IS_TRASHED), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@runCatching false
                c.getInt(0) == 1
            } ?: return@runCatching false
            if (trashed) return@runCatching false
        }
        context.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize != 0L } ?: false
    }.getOrDefault(false)

    fun isPrivateFile(context: Context, uri: String): Boolean {
        val u = Uri.parse(uri)
        if (u.scheme != "file") return false
        val path = u.path ?: return false
        return File(path).canonicalPath.startsWith(privateDir(context).canonicalPath + File.separator)
    }

    /** The private videos VB Player keeps (made here, saved from other apps, moved out of the gallery), as library entries (newest first). */
    fun privateVideos(context: Context, lengthOf: (File) -> Long): List<VideoRef> =
        listOf(privateDir(context) to "Made in VB Player", fromAppsDir(context) to "Saved from other apps").flatMap { (dir, folder) ->
            (dir.listFiles() ?: emptyArray())
                .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in videoExtensions && it.length() > 0 }
                .map { f ->
                    VideoRef(
                        uri = Uri.fromFile(f).toString(), name = f.name, size = f.length(), durationMs = lengthOf(f),
                        folder = folder, modified = f.lastModified(),
                    )
                }
        }.plus(app.videobrowser.player.data.Vault.entries(context).map { it.ref }).sortedByDescending { it.modified }

    /** Takes a saved video back out (its export was cancelled while it was being put in place). */
    fun remove(context: Context, ref: VideoRef) {
        val u = Uri.parse(ref.uri)
        runCatching {
            when (u.scheme) {
                "content" -> context.contentResolver.delete(u, null, null)
                "file" -> u.path?.let { p ->
                    File(p).delete()
                    // A file the media library may already have seen (Android 8 and 9).
                    MediaScannerConnection.scanFile(context, arrayOf(p), null, null)
                }
            }
        }
    }

    /** Moves a made video into the private folder as [fileName] (or a free name like it). */
    fun keepPrivate(context: Context, made: File, fileName: String, durationMs: Long, w: Int, h: Int): VideoRef {
        val dir = privateDir(context).apply { mkdirs() }
        val name = ExportPlan.unique(fileName) { File(dir, it).exists() }
        val f = File(dir, name)
        if (!made.renameTo(f)) {
            made.copyTo(f, overwrite = true)
            made.delete()
        }
        return VideoRef(
            uri = Uri.fromFile(f).toString(), name = f.name, size = f.length(), durationMs = durationMs,
            width = w, height = h, folder = "Made in VB Player", modified = f.lastModified(),
        )
    }

    /** A video it was made from was hidden while it was being put in place: it must be kept privately instead. */
    class BecamePrivate : Exception("a video in it was hidden meanwhile")

    /** What became of something [publish] said it created. */
    enum class Left { GONE, HALF, WHOLE }

    /**
     * What became of [created] (as [publish] told it) for a video of [size] bytes: whole in its
     * place, half made (nobody sees it), or not there. Throws when that can't be told now.
     */
    fun look(context: Context, created: String, size: Long): Left {
        if (!created.startsWith("content:")) return File(created).let { if (!it.isFile) Left.GONE else if (isPart(it)) Left.HALF else if (it.length() == size) Left.WHOLE else Left.GONE }
        if (Build.VERSION.SDK_INT < 29) return Left.GONE
        @Suppress("DEPRECATION")
        val u = MediaStore.setIncludePending(Uri.parse(created))
        val pending = context.contentResolver.query(u, arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getInt(0) == 1 else null.also { return Left.GONE } } ?: throw java.io.IOException("the media library didn't answer")
        if (pending) return Left.HALF
        return try {
            context.contentResolver.openFileDescriptor(Uri.parse(created), "r")!!.use { if (it.statSize == size) Left.WHOLE else Left.GONE }
        } catch (_: java.io.FileNotFoundException) { Left.GONE }
    }

    /** Takes away what [publish] left half made as [created], and only that: never a video in its place. */
    fun discard(context: Context, created: String) {
        if (look(context, created, -1) != Left.HALF) return
        if (created.startsWith("content:")) context.contentResolver.delete(Uri.parse(created), null, null) else File(created).delete()
    }
    private fun isPart(f: File) = f.name.startsWith(".vb-") && f.name.endsWith(".part")

    /** Waits until the video at [uri], [size] bytes long, is on the disk itself, safe from the phone stopping. Throws when that can't be said. */
    fun settle(context: Context, uri: String, size: Long) {
        val u = Uri.parse(uri)
        if (u.scheme == "file") return settle(File(u.path!!), size, folderToo = false)
        context.contentResolver.openFileDescriptor(u, "r")!!.use { p ->
            if (p.statSize != size) throw java.io.IOException("not all of it is there")
            p.fileDescriptor.sync()
        }
    }

    /** The same for [f] and its name in its folder. Without [folderToo], a folder that can't be synced (some memory cards) is let pass. */
    fun settle(f: File, size: Long, folderToo: Boolean = true) {
        if (f.length() != size) throw java.io.IOException("not all of it is there")
        java.io.RandomAccessFile(f, "r").use { it.fd.sync() }
        try {
            // The folder may be new itself: its own name is in the one above.
            for (d in listOfNotNull(f.parentFile, f.parentFile?.parentFile.takeIf { folderToo }))
                java.nio.channels.FileChannel.open(d.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (e: java.io.IOException) { if (folderToo) throw e }
    }

    /**
     * Puts a made video in the phone's Movies/VB Player folder, in Android's media library, so the
     * library, the gallery and other apps (Drive, a TV app…) see it. Android 8 and 9 need the
     * storage permission for this (asked for before exporting).
     *
     * [created]: told what this makes in shared storage (an address in the media library, or a
     * hidden file's path) before anything is written in it, and the place it then gets if that is
     * another one, so it can be found again ([look]) and what is half made taken away ([discard]) if
     * VB Player is closed in the middle.
     */
    fun publish(
        context: Context, made: File, fileName: String, durationMs: Long, w: Int, h: Int,
        staysPrivate: () -> Boolean = { false }, cancelled: () -> Boolean = { false },
        created: (String) -> Unit = {},
    ): VideoRef {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("Android didn't make room for the video")
            try {
                created(uri.toString())
                resolver.openOutputStream(uri)?.use { out -> made.inputStream().use { it.copyTo(out) } }
                    ?: throw IllegalStateException("Android didn't open the new video for writing")
                // Cancelled while it was being copied: it never shows up (it's still pending, so unseen).
                if (cancelled()) throw java.util.concurrent.CancellationException("cancelled")
                // A video it's made from may have been hidden while it was copied. Hiding takes the
                // saved data's lock, so with it held, either the video was hidden before this (and
                // the file never shows up), or it is hidden after the file was already out.
                synchronized(Store) {
                    if (staysPrivate()) throw BecamePrivate()
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                }
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            // Android may have renamed it ("name (1).mp4") if the name was taken.
            val shown = resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: fileName
            val size = made.length()
            made.delete()
            return VideoRef(
                uri = uri.toString(), name = shown, size = size, durationMs = durationMs, width = w, height = h,
                folder = FOLDER, modified = System.currentTimeMillis(), mediaId = ContentUris.parseId(uri),
            )
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER).apply { mkdirs() }
        // Copied under a name the gallery passes over (it starts with a dot) that is this attempt's
        // alone (a cancelled attempt still copying mustn't share it with the next), then given its
        // own name only if no video it's made from was hidden meanwhile (see above). The name is
        // chosen at that moment, so two attempts can't pick the same one.
        val part = File(dir, ".vb-${java.util.UUID.randomUUID()}.part")
        lateinit var f: File
        try {
            created(part.path)
            made.copyTo(part, overwrite = true)
            if (cancelled()) throw java.util.concurrent.CancellationException("cancelled")
            synchronized(Store) {
                if (staysPrivate()) throw BecamePrivate()
                f = File(dir, ExportPlan.unique(fileName) { File(dir, it).exists() })
                // Its place too, before it is there.
                created(f.path)
                if (!part.renameTo(f)) throw java.io.IOException("couldn't name the new video")
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        made.delete()
        MediaScannerConnection.scanFile(context, arrayOf(f.path), arrayOf("video/mp4"), null)
        return VideoRef(
            uri = Uri.fromFile(f).toString(), name = f.name, size = f.length(), durationMs = durationMs,
            width = w, height = h, folder = FOLDER, modified = f.lastModified(),
        )
    }
}
