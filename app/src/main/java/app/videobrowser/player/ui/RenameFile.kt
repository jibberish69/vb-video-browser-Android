package app.videobrowser.player.ui

import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import java.io.File

/** ✏ Renaming a video's file, for the phone's own screens ([VideoActions]) and a paired PC (`desk/DeskAsks`). */
internal object RenameFile {
    /** Why [ref] can't be renamed here, or null when it can. */
    fun why(context: android.content.Context, ref: VideoRef): String? {
        val u = Uri.parse(ref.uri)
        return when {
            ref.isStored -> "This video is only on your PC. Bring it back to the phone, then rename it."
            ref.isRemote -> "Videos on the PC are renamed in Video Browser on the PC."
            u.scheme == "file" && !VideoFiles.isPrivateFile(context, ref.uri) && Store.isPrivate(ref.key) ->
                "Another app hid this one, so rename it in that app (VB Player would lose track of it for that app)."
            u.scheme == "android.resource" -> "VB Player's own practice video can't be renamed."
            else -> null
        }
    }

    /** 🔒 The gallery's original of the vault video [ref], if Android left it there: known by the old name, it stays hidden ([followed]). Off the main thread. */
    fun original(context: android.content.Context, ref: VideoRef): VideoRef? =
        Vault.entryAt(context, ref.uri)?.let { e -> MediaRepo.load(context).firstOrNull { Vault.madeFrom(e, it) } }

    /** The file has its new name: its clips, edits and history follow it. On the main thread. */
    fun followed(ref: VideoRef, to: VideoRef, original: VideoRef?, log: Boolean) {
        Store.relocate(ref, to, private = Store.isPrivate(ref.key))
        if (original != null) Store.setPrivate(listOf(original), true)
        if (log) Store.addLog(to, "✏ Renamed from “${ref.name}”")
    }

    /** Renames the file itself (call off the main thread); gives the video under its new name (and address, if that changed). */
    fun file(context: android.content.Context, ref: VideoRef, name: String): VideoRef {
        val u = Uri.parse(ref.uri)
        val cr = context.contentResolver
        fun shownName(uri: Uri, col: String): String? = runCatching {
            cr.query(uri, arrayOf(col), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return when {
            // 🔒 VB Player's own private videos.
            app.videobrowser.player.edits.VideoFiles.isPrivateFile(context, ref.uri) -> {
                Vault.entryAt(context, ref.uri)?.let { return Vault.rename(context, it, name) }
                synchronized(VideoFiles) {
                    val f = File(u.path!!)
                    val dir = f.parentFile ?: throw java.io.IOException("no folder")
                    val target = File(dir, app.videobrowser.player.player.ExportPlan.unique(name) { File(dir, it).exists() })
                    if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                    ref.copy(uri = Uri.fromFile(target).toString(), name = target.name)
                }
            }
            // A video in the phone's gallery.
            u.scheme == "content" && u.authority == MediaStore.AUTHORITY -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    val n = cr.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
                    if (n == 0) throw java.io.IOException("Android didn't rename it")
                    ref.copy(name = shownName(u, MediaStore.MediaColumns.DISPLAY_NAME) ?: name)
                } else {
                    @Suppress("DEPRECATION")
                    val path = shownName(u, MediaStore.MediaColumns.DATA) ?: throw java.io.IOException("Android didn't say where it is")
                    val f = File(path)
                    val target = File(f.parentFile, name)
                    if (target.exists()) throw java.io.IOException("a video with that name is already in its folder")
                    if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                    @Suppress("DEPRECATION")
                    cr.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.DATA, target.path); put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(f.path, target.path), null, null)
                    ref.copy(name = name)
                }
            }
            // A file opened from a file manager, or in a folder picked for the private area.
            u.scheme == "content" && DocumentsContract.isDocumentUri(context, u) -> {
                val nu = DocumentsContract.renameDocument(cr, u, name) ?: u
                ref.copy(uri = nu.toString(), name = shownName(nu, android.provider.OpenableColumns.DISPLAY_NAME) ?: name)
            }
            // A video saved on Android 8 or 9 (named by its path).
            u.scheme == "file" -> {
                val f = File(u.path!!)
                val target = File(f.parentFile, name)
                if (target.exists()) throw java.io.IOException("a video with that name is already in its folder")
                if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                android.media.MediaScannerConnection.scanFile(context, arrayOf(f.path, target.path), null, null)
                ref.copy(uri = Uri.fromFile(target).toString(), name = name)
            }
            else -> throw UnsupportedOperationException("VB Player can't rename this one")
        }
    }
}
