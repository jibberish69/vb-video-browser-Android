package app.videobrowser.player.drone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.VideoRef
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/** 🛩 The files a drone leaves around its videos, and the videos' own bytes. Off the main thread. */
object DroneFiles {
    /** An `.SRT` or `.LRF` in the picked folder. */
    data class Item(val uri: Uri, val name: String, val size: Long, val modified: Long) {
        val isSrt: Boolean get() = name.endsWith(".srt", ignoreCase = true)
    }

    private const val MAX_SEEN = 50_000
    private const val MAX_DEPTH = 8

    /** For tests: a stand-in for the picked folder. */
    @Volatile internal var lister: (Context, Uri) -> List<Item>? = ::walk

    /**
     * The `.SRT` and `.LRF` files in the picked folder, by the name they share with their video
     * ([DjiDetect.base]). Empty without a folder; null when it can't be read now.
     */
    fun index(c: Context): Map<String, List<Item>>? {
        val tree = DronePrefs.folder(c) ?: return emptyMap()
        return lister(c, tree)?.groupBy { DjiDetect.base(it.name) }
    }

    private fun walk(c: Context, tree: Uri): List<Item>? {
        val out = ArrayList<Item>()
        var seen = 0
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        fun folder(id: String, depth: Int): Boolean {
            if (depth > MAX_DEPTH) return true
            val inside = ArrayList<String>()
            val cursor = c.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), cols, null, null, null) ?: return false
            cursor.use {
                while (it.moveToNext() && seen < MAX_SEEN) {
                    seen++
                    val doc = it.getString(0) ?: continue
                    val name = it.getString(1) ?: continue
                    if (it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) { inside += doc; continue }
                    if (!name.endsWith(".srt", true) && !name.endsWith(".lrf", true)) continue
                    out += Item(DocumentsContract.buildDocumentUriUsingTree(tree, doc), name, if (it.isNull(3)) -1 else it.getLong(3), if (it.isNull(4)) 0 else it.getLong(4))
                }
            }
            return inside.all { folder(it, depth + 1) }
        }
        return try { if (folder(DocumentsContract.getTreeDocumentId(tree), 0)) out else null } catch (_: Exception) { null }
    }

    /** The `.SRT` right next to [ref]'s file, where Android lets VB Player read it without a picked folder. */
    fun beside(c: Context, ref: VideoRef): Item? = runCatching {
        val u = Uri.parse(ref.uri)
        val path = if (u.scheme == "file") u.path else c.contentResolver.query(u, @Suppress("DEPRECATION") arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        val video = File(path ?: return null)
        listOf(".SRT", ".srt").map { File(video.parentFile, video.nameWithoutExtension + it) }.firstOrNull { it.isFile && it.canRead() }
            ?.let { Item(Uri.fromFile(it), it.name, it.length(), it.lastModified()) }
    }.getOrNull()

    /** The media ids of the videos DJI's apps saved (Android 10 and later say who did, to an app that may see those apps). */
    fun savedByDji(c: Context): Set<Long> {
        if (Build.VERSION.SDK_INT < 29) return emptySet()
        return runCatching {
            val marks = DjiDetect.PACKAGES.joinToString(",") { "?" }
            c.contentResolver.query(MediaRepo.collection(), arrayOf(MediaStore.Video.Media._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME),
                "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} IN ($marks)", DjiDetect.PACKAGES.toTypedArray(), null)?.use {
                val out = HashSet<Long>()
                while (it.moveToNext()) if (it.getString(1) in DjiDetect.PACKAGES) out += it.getLong(0)
                out
            }
        }.getOrNull() ?: emptySet()
    }

    /** Android hands out where videos were filmed (before Android 10 it never hid it). */
    fun maySeePlaces(c: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
        ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** A video's bytes, with its place left in where that is allowed. Null when it can't be opened. */
    fun open(c: Context, ref: VideoRef): Source? = runCatching {
        if (!ref.onPhone) return null
        var u = Uri.parse(ref.uri)
        if (Build.VERSION.SDK_INT >= 29 && ref.uri.startsWith("content://media/") && maySeePlaces(c)) u = MediaStore.setRequireOriginal(u)
        c.contentResolver.openFileDescriptor(u, "r")?.let(::Source)
    }.getOrNull()

    class Source(private val file: ParcelFileDescriptor) : ByteSource, Closeable {
        private val channel = FileInputStream(file.fileDescriptor).channel
        override val size: Long = channel.size()
        override fun read(at: Long, into: ByteArray, offset: Int, length: Int): Int =
            try { channel.read(ByteBuffer.wrap(into, offset, length), at) } catch (_: java.io.IOException) { -1 }
        override fun close() = file.close()
    }

    internal fun resetForTest() { lister = ::walk }
}
