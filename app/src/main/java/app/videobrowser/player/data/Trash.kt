package app.videobrowser.player.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi

/**
 * 🗑 Android's Recently deleted (Android 11+): a video deleted there stays 30 days before it goes
 * for good, and can be restored meanwhile. VB Player sends its deleted gallery videos there, keeps
 * their saved data aside ([Store.toBin]), and lists, restores and empties them.
 */
object Trash {
    /** A video in Recently deleted: as it was ([ref], with its own name), and when Android deletes it for good. */
    class Item(val ref: VideoRef, val expiresAt: Long)

    /** Android 11 and newer keep a Recently deleted; older ones delete at once. */
    fun supported(): Boolean = Build.VERSION.SDK_INT >= 30

    /** A trashed file's name as it was: Android puts ".trashed-<time>-" in front while it's there. */
    fun originalName(name: String): String = name.replaceFirst(Regex("^\\.trashed-\\d+-"), "")

    /** Whole days left before [expiresAt] (rounded up; 0 once it's due). */
    fun daysLeft(expiresAt: Long, now: Long = System.currentTimeMillis()): Int =
        if (expiresAt <= now) 0 else ((expiresAt - now + 86_399_999L) / 86_400_000L).toInt()

    /** The videos in Recently deleted, soonest gone first (none if they can't be read). */
    @RequiresApi(30)
    fun list(context: Context): List<Item> = listOrNull(context) ?: emptyList()

    /**
     * Whether VB Player can see every video (not just some picked ones): only then does a video
     * missing from [listOrNull] mean it's gone for good.
     */
    fun fullAccess(context: Context): Boolean {
        fun has(p: String) = androidx.core.content.ContextCompat.checkSelfPermission(context, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= 33) has(android.Manifest.permission.READ_MEDIA_VIDEO)
        else has(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** As [list], or null when Android couldn't be asked (so nothing can be taken as gone). */
    @RequiresApi(30)
    fun listOrNull(context: Context): List<Item>? {
        val base = MediaRepo.collection()
        val cols = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME, MediaStore.Video.Media.DATE_MODIFIED, MediaStore.MediaColumns.DATE_EXPIRES,
        )
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY) }
        val out = ArrayList<Item>()
        val read = runCatching {
            val cursor = context.contentResolver.query(base, cols, args, null) ?: return null
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    out += Item(
                        VideoRef(
                            uri = ContentUris.withAppendedId(base, id).toString(),
                            name = originalName(c.getString(1) ?: "video $id"),
                            size = c.getLong(2), durationMs = c.getLong(3), width = c.getInt(4), height = c.getInt(5),
                            folder = c.getString(6) ?: "", modified = c.getLong(7) * 1000, mediaId = id,
                        ),
                        c.getLong(8) * 1000,
                    )
                }
            }
        }
        if (read.isFailure) return null
        return out.sortedBy { it.expiresAt }
    }

    /** Puts [uri] in (or, [trashed] false, back out of) Recently deleted without asking: VB Player's own videos, or with All files access. */
    @RequiresApi(30)
    fun setDirect(context: Context, uri: Uri, trashed: Boolean): Boolean =
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, if (trashed) 1 else 0) }, null, null) > 0

    /** Android's own question to put [uris] in (or take them out of) Recently deleted. */
    @RequiresApi(30)
    fun request(context: Context, uris: List<Uri>, trashed: Boolean): IntentSender =
        MediaStore.createTrashRequest(context.contentResolver, uris, trashed).intentSender

    /** Android's own question to delete [uris] for good (from Recently deleted). */
    @RequiresApi(30)
    fun deleteRequest(context: Context, uris: List<Uri>): IntentSender =
        MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender
}
