package app.videobrowser.player.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * Finds videos that Android's media index skips, which is how most "hide" apps hide them:
 * files in folders whose names start with a dot, in folders holding a `.nomedia` file,
 * files whose names start with a dot, and videos renamed to another extension.
 * Encrypted videos, or videos inside another app's own storage, can't be read by any other app.
 */
object HiddenRepo {
    val VIDEO_EXT = setOf(
        "mp4", "m4v", "mov", "mkv", "webm", "3gp", "3g2", "avi", "ts", "m2ts", "mts", "mpg", "mpeg",
        "wmv", "asf", "flv", "f4v", "ogv", "vob", "divx", "xvid", "rm", "rmvb",
    )

    /** Extensions that are certainly not videos: never opened to check. */
    private val NOT_VIDEO_EXT = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "raw", "svg", "ico",
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "amr", "mid", "midi",
        "pdf", "txt", "json", "xml", "html", "htm", "css", "js", "csv", "log", "md", "ini", "cfg", "conf",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "rtf", "epub",
        "apk", "apks", "xapk", "obb", "zip", "rar", "7z", "gz", "tar", "jar", "dex", "so",
        "db", "sqlite", "db-journal", "db-wal", "db-shm", "lock", "nomedia", "thumbnails", "tmp",
        "vcf", "ics", "srt", "vtt", "ass", "sub", "ttf", "otf", "woff", "woff2",
    )

    private const val MIN_VIDEO_BYTES = 64 * 1024L
    private const val MIN_UNKNOWN_BYTES = 64 * 1024L

    data class Found(val file: File, val hiddenBy: String)

    /** Can VB Player look through the whole phone? */
    fun canSearchPhone(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /* ---------- looking through folders ---------- */

    /**
     * Videos under [root] that the media index skips. Plain videos in ordinary folders are left
     * out: they are already in the normal library.
     */
    fun scanDir(root: File, maxFiles: Int = 200_000): List<Found> {
        val out = ArrayList<Found>()
        var seen = 0
        fun walk(dir: File, hiddenBy: String?, depth: Int) {
            if (depth > 24 || seen > maxFiles) return
            val kids = dir.listFiles() ?: return
            val here = hiddenBy
                ?: if (dir.name.startsWith(".") && dir != root) "folder ${dir.name}"
                else if (kids.any { it.name.equals(".nomedia", ignoreCase = true) }) "“.nomedia” in ${dir.name}"
                else null
            for (f in kids) {
                seen++
                if (f.isDirectory) {
                    // Other apps' private folders can't be read anyway.
                    if (depth == 0 && f.name == "Android") continue
                    walk(f, here, depth + 1)
                    continue
                }
                if (!f.isFile || f.name.equals(".nomedia", ignoreCase = true)) continue
                val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val hidden = here ?: if (f.name.startsWith(".")) "hidden name" else null
                val size = f.length()
                when {
                    hidden != null && ext in VIDEO_EXT && size >= MIN_VIDEO_BYTES -> out += Found(f, hidden)
                    // Renamed videos ("clip.mp4" → "clip.dat", "1234", ".abc"): check what's inside.
                    ext !in VIDEO_EXT && ext !in NOT_VIDEO_EXT && size >= MIN_UNKNOWN_BYTES && sniffFile(f) ->
                        out += Found(f, hidden ?: "renamed (.${ext.ifEmpty { "no extension" }})")
                }
            }
        }
        walk(root, null, 0)
        return out
    }

    private fun sniffFile(f: File): Boolean = runCatching { f.inputStream().use { isVideo(head(it)) } }.getOrDefault(false)

    private fun head(input: InputStream): ByteArray {
        val buf = ByteArray(192)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r <= 0) break
            n += r
        }
        return buf.copyOf(n)
    }

    /** Recognises the common video containers from their first bytes. */
    fun isVideo(b: ByteArray): Boolean {
        fun at(i: Int, s: String) = b.size >= i + s.length && s.indices.all { b[i + it] == s[it].code.toByte() }
        if (at(4, "ftyp")) {
            // MP4/MOV/3GP family; leave out audio (M4A) and still images (HEIC/AVIF).
            val brand = if (b.size >= 12) String(b, 8, 4, Charsets.ISO_8859_1) else ""
            return brand !in setOf("M4A ", "M4B ", "M4P ", "heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis")
        }
        if (at(4, "moov") || at(4, "mdat") || at(4, "free") || at(4, "wide")) return true // older QuickTime
        if (b.size >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()) return true // MKV / WebM
        if (at(0, "RIFF") && at(8, "AVI ")) return true
        if (at(0, "FLV")) return true
        val asf = byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11)
        if (b.size >= 8 && asf.indices.all { b[it] == asf[it] }) return true // WMV / ASF
        if (b.size >= 4 && b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 1.toByte() && b[3] == 0xBA.toByte()) return true // MPEG-PS
        if (b.size >= 189 && b[0] == 0x47.toByte() && b[188] == 0x47.toByte()) return true // MPEG-TS
        return false
    }

    /* ---------- folders the user picked ---------- */

    data class DocFile(val uri: Uri, val name: String, val size: Long, val modified: Long, val folder: String)

    /** Every video in a folder the user picked (and its subfolders). */
    fun scanTree(context: Context, tree: Uri, maxFiles: Int = 50_000): List<DocFile> {
        val out = ArrayList<DocFile>()
        val cr = context.contentResolver
        var seen = 0
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        fun walk(docId: String, folderName: String, depth: Int) {
            if (depth > 16 || seen > maxFiles) return
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            runCatching {
                cr.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        seen++
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: ""
                        val mime = c.getString(2) ?: ""
                        val size = if (c.isNull(3)) -1L else c.getLong(3)
                        val mod = if (c.isNull(4)) 0L else c.getLong(4)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { walk(id, name, depth + 1); continue }
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        val video = mime.startsWith("video/") || ext in VIDEO_EXT ||
                            (ext !in NOT_VIDEO_EXT && size >= MIN_UNKNOWN_BYTES &&
                                runCatching { cr.openInputStream(uri)?.use { isVideo(head(it)) } ?: false }.getOrDefault(false))
                        if (video && (size < 0 || size >= MIN_VIDEO_BYTES)) out += DocFile(uri, name, size, mod, folderName)
                    }
                }
            }
        }
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        walk(rootId, rootId.substringAfterLast('/').substringAfterLast(':').ifEmpty { "Picked folder" }, 0)
        return out
    }

    /* ---------- all together, with lengths and sizes ---------- */

    data class Result(val videos: List<VideoRef>, val folders: Map<String, Int>, val searchedPhone: Boolean)

    /** Everything the private area can show from hidden files. Slow: call off the main thread. */
    fun load(context: Context): Result {
        val meta = MetaCache(context)
        val refs = ArrayList<VideoRef>()
        val folders = LinkedHashMap<String, Int>()
        val searched = Prefs.privateScanAll && canSearchPhone(context)
        if (searched) {
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStorageDirectory()
            for (f in scanDir(root)) {
                val rel = f.file.parentFile?.absolutePath?.removePrefix(root.absolutePath)?.trimStart('/')?.ifEmpty { "/" } ?: ""
                folders[rel] = (folders[rel] ?: 0) + 1
                refs += meta.ref(context, Uri.fromFile(f.file), f.file.name, f.file.length(), f.file.lastModified(), f.file.parentFile?.name ?: "")
            }
        }
        for (t in Prefs.privateFolders) {
            val tree = Uri.parse(t)
            for (d in scanTree(context, tree)) {
                folders[d.folder] = (folders[d.folder] ?: 0) + 1
                refs += meta.ref(context, d.uri, d.name, d.size, d.modified, d.folder)
            }
        }
        meta.save()
        return Result(refs.distinctBy { it.uri }, folders, searched)
    }

    /** Lengths and picture sizes, remembered so the private area opens quickly the next time. */
    private class MetaCache(context: Context) {
        private val file = File(context.filesDir, "hidden-meta.json")
        private val json = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
        private var dirty = false

        fun ref(context: Context, uri: Uri, name: String, size: Long, modified: Long, folder: String): VideoRef {
            val key = "$uri|$size|$modified"
            var m = json.optJSONObject(key)
            if (m == null) {
                m = JSONObject()
                val r = MediaMetadataRetriever()
                runCatching {
                    r.setDataSource(context, uri)
                    m.put("d", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L)
                    val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    m.put("w", if (rot == 90 || rot == 270) h else w).put("h", if (rot == 90 || rot == 270) w else h)
                }
                runCatching { r.release() }
                json.put(key, m)
                dirty = true
            }
            return VideoRef(
                uri = uri.toString(), name = name, size = size, durationMs = m.optLong("d"),
                width = m.optInt("w"), height = m.optInt("h"), folder = folder, modified = modified,
            )
        }

        fun save() {
            if (dirty) runCatching { file.writeText(json.toString()) }
        }
    }
}
