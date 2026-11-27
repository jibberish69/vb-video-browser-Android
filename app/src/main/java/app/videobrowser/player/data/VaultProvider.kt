package app.videobrowser.player.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 🔐 Serves a private-area video to the one trusted app it was opened in ([VaultLinks]). Not
 * exported: only an app given a link by VB Player (a read-only grant for that one link) can reach
 * it. It never tells Android's media library about the video, and reads only, never writes.
 */
class VaultProvider : ContentProvider() {
    override fun onCreate() = true

    private fun link(uri: Uri): VaultLinks.Link? {
        val c = context ?: return null
        val l = VaultLinks.find(c, uri) ?: return null
        // Only the app it was given to (and VB Player itself).
        val caller = runCatching { callingPackage }.getOrNull()
        val own = Binder.getCallingUid() == android.os.Process.myUid()
        return l.takeIf { own || caller == it.pkg }
    }

    override fun getType(uri: Uri): String? = link(uri)?.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val l = link(uri) ?: return null
        val cols = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols, 1).apply {
            addRow(cols.map { if (it == OpenableColumns.DISPLAY_NAME) l.name else l.size.takeIf { s -> s >= 0 } })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        val c = context ?: throw FileNotFoundException()
        val l = link(uri) ?: throw FileNotFoundException("this link has expired or was stopped")
        val src = Uri.parse(l.uri)
        // Read as VB Player (it may read the video; the asking app may not).
        val id = Binder.clearCallingIdentity()
        try {
            return when (src.scheme) {
                "file" -> ParcelFileDescriptor.open(File(src.path ?: throw FileNotFoundException()), ParcelFileDescriptor.MODE_READ_ONLY)
                "content" -> c.contentResolver.openFileDescriptor(src, "r") ?: throw FileNotFoundException()
                else -> throw FileNotFoundException("only videos on the phone")
            }
        } finally {
            Binder.restoreCallingIdentity(id)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
