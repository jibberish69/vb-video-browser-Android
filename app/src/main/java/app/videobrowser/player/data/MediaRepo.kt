package app.videobrowser.player.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat

/** Videos on the phone, from Android's media index. */
object MediaRepo {

    /** The permissions to ask for on this Android version. */
    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
        Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        // Android 8 and 9: deleting a video needs write access too (no system "allow" screen there).
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    enum class Access { ALL, SOME, NONE }

    fun access(context: Context): Access {
        fun has(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 && has(Manifest.permission.READ_MEDIA_VIDEO) -> Access.ALL
            Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SOME
            Build.VERSION.SDK_INT < 33 && has(Manifest.permission.READ_EXTERNAL_STORAGE) -> Access.ALL
            else -> Access.NONE
        }
    }

    internal fun collection(): Uri =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    /** How each video is turned to be shown (0, 90, 180 or 270), by address, as of the last [load] (Android 10+ says). */
    private val rotations = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 🔎 How far [uri] is turned to be shown: an upright phone video is usually stored wide, turned 90°. */
    fun rotation(uri: String): Int = rotations[uri] ?: 0

    /** Every video the phone knows about. Slow on big libraries: call off the main thread. */
    fun load(context: Context): List<VideoRef> = loadOrNull(context) ?: emptyList()

    /** As [load], but null when Android couldn't be asked (no answer, or the read failed part way): not the same as no videos. */
    fun loadOrNull(context: Context): List<VideoRef>? {
        val out = ArrayList<VideoRef>()
        val cols = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
        ) + if (android.os.Build.VERSION.SDK_INT >= 29) arrayOf(MediaStore.MediaColumns.ORIENTATION) else emptyArray()
        val base = collection()
        val read = runCatching {
            val cursor = context.contentResolver.query(base, cols, null, null, null) ?: return null
            cursor.use { c ->
                val iId = c.getColumnIndexOrThrow(cols[0])
                val iName = c.getColumnIndexOrThrow(cols[1])
                val iBucket = c.getColumnIndexOrThrow(cols[2])
                val iDur = c.getColumnIndexOrThrow(cols[3])
                val iSize = c.getColumnIndexOrThrow(cols[4])
                val iMod = c.getColumnIndexOrThrow(cols[5])
                val iW = c.getColumnIndexOrThrow(cols[6])
                val iH = c.getColumnIndexOrThrow(cols[7])
                val iTurn = cols.getOrNull(8)?.let { c.getColumnIndex(it) } ?: -1
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val uri = ContentUris.withAppendedId(base, id).toString()
                    if (iTurn >= 0 && !c.isNull(iTurn)) rotations[uri] = ((c.getInt(iTurn) % 360) + 360) % 360 else rotations.remove(uri)
                    out += VideoRef(
                        uri = uri,
                        name = c.getString(iName) ?: "video $id",
                        size = c.getLong(iSize),
                        durationMs = c.getLong(iDur),
                        width = c.getInt(iW),
                        height = c.getInt(iH),
                        folder = c.getString(iBucket) ?: "",
                        modified = c.getLong(iMod) * 1000,
                        mediaId = id,
                    )
                }
            }
        }
        return if (read.isSuccess) out else null
    }

    /** A video handed to us by another app or the file picker. */
    fun fromUri(context: Context, uri: Uri, mime: String? = null): VideoRef {
        var name: String? = null
        var size = -1L
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val iN = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val iS = c.getColumnIndex(OpenableColumns.SIZE)
                        if (iN >= 0) name = c.getString(iN)
                        if (iS >= 0 && !c.isNull(iS)) size = c.getLong(iS)
                    }
                }
            }
        }
        if (uri.scheme == "file") {
            // A file named by its path: its real size, so it's recognised as the video it is.
            runCatching { uri.path?.let { java.io.File(it) }?.takeIf { it.isFile }?.let { size = it.length() } }
        }
        if (name.isNullOrBlank()) name = nameFromPath(uri)
        return VideoRef(uri = uri.toString(), name = name ?: "video", size = size, folder = if (uri.scheme?.startsWith("http") == true) "From the PC" else "")
    }

    /**
     * A link's file size, asked of the server with a one-byte range request (the total comes back
     * in Content-Range), so links to different videos with the same name get different keys.
     * Gives the link back unchanged if the server doesn't say. Network: call off the main thread.
     */
    fun withRemoteSize(ref: VideoRef, timeoutMs: Int = 4000): VideoRef {
        if (!ref.isRemote || ref.size >= 0) return ref
        val size = runCatching {
            val c = java.net.URL(ref.uri).openConnection() as java.net.HttpURLConnection
            try {
                c.connectTimeout = timeoutMs
                c.readTimeout = timeoutMs
                c.setRequestProperty("Range", "bytes=0-0")
                val code = c.responseCode
                val range = c.getHeaderField("Content-Range") // "bytes 0-0/12345"
                when {
                    code == 206 && range != null -> range.substringAfterLast('/').trim().toLongOrNull()
                    code == 200 -> c.contentLengthLong.takeIf { it > 0 }
                    else -> null
                }
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        return if (size != null && size > 0) ref.copy(size = size) else ref
    }

    /** "/play/abc123/My%20Video.mp4?dl=1" → "My Video.mp4" */
    fun nameFromPath(uri: Uri): String? = uri.lastPathSegment?.takeIf { it.isNotBlank() }
}
