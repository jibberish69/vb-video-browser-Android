package app.videobrowser.player.ui

import android.app.RecoverableSecurityException
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.Html
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import app.videobrowser.player.R
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.text
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Deleting videos and showing their details. Create one per screen as a field (it registers
 * for the system's "allow deleting" answer, which has to happen before the screen starts).
 */
class VideoActions(
    private val activity: AppCompatActivity,
    /** Runs just before Android's own "allow deleting" screen opens (the private area must not lock for it). */
    private val beforeSystemPrompt: () -> Unit = {},
    private val onDeleted: (List<VideoRef>) -> Unit,
) {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var waiting: List<VideoRef> = emptyList()

    init {
        // Android's "allow deleting" screen may outlive this one (rotation, low memory): remember
        // which videos were waiting, so they're forgotten (or retried) when the answer comes back.
        val registry = activity.savedStateRegistry
        registry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply { putParcelableArrayList("waiting", ArrayList(waiting)) }
        }
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onCreate(owner: androidx.lifecycle.LifecycleOwner) {
                registry.consumeRestoredStateForKey(STATE_KEY)?.let { b ->
                    androidx.core.os.BundleCompat.getParcelableArrayList(b, "waiting", VideoRef::class.java)?.let { waiting = it }
                }
            }
        })
    }

    private val askSystem = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val refs = waiting
        waiting = emptyList()
        if (result.resultCode == AppCompatActivity.RESULT_OK) {
            // Android 11+: the system deleted them. Android 10: allowed now, so try again.
            if (Build.VERSION.SDK_INT >= 30) finished(refs, emptyList()) else deleteNow(refs)
        }
    }

    /* ---------- delete ---------- */

    /** Asks first, then deletes the files from the phone. */
    fun confirmDelete(refs: List<VideoRef>) {
        val links = refs.filter { it.isRemote }
        val local = refs - links.toSet()
        if (local.isEmpty()) {
            Toast.makeText(activity, "Videos on the PC can only be deleted in Video Browser", Toast.LENGTH_LONG).show()
            return
        }
        val what = if (local.size == 1) "“${local[0].name}”" else "${local.size} videos"
        AlertDialog.Builder(activity)
            .setTitle("Delete $what?")
            .setMessage(
                "This deletes the file${if (local.size == 1) "" else "s"} from the phone, with ${if (local.size == 1) "its" else "their"} clips and history in VB Player. It can't be undone." +
                    if (links.isNotEmpty()) "\n\n${links.size} video${if (links.size == 1) "" else "s"} from the PC will be left alone." else ""
            )
            .setPositiveButton("Delete") { _, _ -> deleteNow(local) }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** Deletes without asking (after [confirmDelete], or for tests). */
    fun deleteNow(refs: List<VideoRef>) {
        val media = refs.filter { it.uri.startsWith("content://media/") }
        val others = refs - media.toSet()
        io.execute {
            val done = ArrayList<VideoRef>()
            val failed = ArrayList<VideoRef>()
            val needAsk = ArrayList<VideoRef>()
            try {
                deleteFiles(others, media, done, failed, needAsk)
            } finally {
                // Whatever happened, report it, so deleted videos are always forgotten.
                main.post {
                    // The screen was recreated (turned) while deleting: its launcher and views are gone.
                    // Keep the saved data tidy; the new screen reloads its list, and the rest can be deleted again.
                    if (activity.isDestroyed) { if (done.isNotEmpty()) Store.forget(done); return@post }
                    if (needAsk.isNotEmpty()) askToDelete(needAsk)
                    if (done.isNotEmpty() || failed.isNotEmpty()) finished(done, failed)
                }
            }
        }
    }

    private fun deleteFiles(others: List<VideoRef>, media: List<VideoRef>, done: MutableList<VideoRef>, failed: MutableList<VideoRef>, needAsk: MutableList<VideoRef>) {
        val app = activity.applicationContext
        run {
            // Files found by "Find hidden videos", and files in folders picked with the system picker.
            for (r in others) {
                val uri = Uri.parse(r.uri)
                val ok = runCatching {
                    when (uri.scheme) {
                        "file" -> File(uri.path!!).delete()
                        "content" -> DocumentsContract.deleteDocument(app.contentResolver, uri)
                        else -> false
                    }
                }.getOrDefault(false)
                if (ok) done += r else failed += r
            }
            // Videos in the phone's library.
            if (media.isEmpty()) return
            val canDirect = Build.VERSION.SDK_INT < 30 || runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            for (r in media) {
                if (!canDirect) { needAsk += r; continue }
                try {
                    if (app.contentResolver.delete(Uri.parse(r.uri), null, null) > 0) done += r else failed += r
                } catch (e: SecurityException) {
                    if (Build.VERSION.SDK_INT >= 29 && Android10.isRecoverable(e)) needAsk += r else failed += r
                } catch (e: Exception) {
                    failed += r
                }
            }
        }
    }

    /** Android asks the user itself before an app deletes videos it didn't make. */
    private fun askToDelete(refs: List<VideoRef>) {
        val uris = refs.map { Uri.parse(it.uri) }
        val sender = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                MediaStore.createDeleteRequest(activity.contentResolver, uris).intentSender
            } else if (Build.VERSION.SDK_INT == 29) {
                // Android 10: one at a time, through the exception's own request.
                Android10.deleteRequest(activity.contentResolver, uris[0])
            } else null
        }.getOrNull()
        if (sender == null) { finished(emptyList(), refs); return }
        waiting = refs
        beforeSystemPrompt()
        askSystem.launch(IntentSenderRequest.Builder(sender).build())
    }

    private fun finished(done: List<VideoRef>, failed: List<VideoRef>) {
        if (done.isNotEmpty()) {
            // Close what shows them first: a closing player tile saves its place, which would bring
            // the saved record back (and, for a private video, outside the private area).
            onDeleted(done)
            Store.forget(done)
        }
        val msg = when {
            failed.isEmpty() -> "Deleted ${if (done.size == 1) "1 video" else "${done.size} videos"}"
            done.isEmpty() -> "Couldn't delete ${if (failed.size == 1) "it" else "them"}"
            else -> "Deleted ${done.size}; couldn't delete ${failed.size}"
        }
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    /** Android 10's way of asking to delete another app's video. */
    private companion object {
        const val STATE_KEY = "vbplayer.videoActions"
    }

    @androidx.annotation.RequiresApi(29)
    private object Android10 {
        fun isRecoverable(e: SecurityException) = e is RecoverableSecurityException

        fun deleteRequest(cr: android.content.ContentResolver, uri: Uri): android.content.IntentSender? = try {
            cr.delete(uri, null, null)
            null
        } catch (e: RecoverableSecurityException) {
            e.userAction.actionIntent.intentSender
        }
    }

    /* ---------- info ---------- */

    fun showInfo(ref: VideoRef) {
        val app = activity.applicationContext
        io.execute {
            val rows = infoRows(ref, app)
            main.post {
                // Closed, or recreated (turned) while reading the file: there's no window to show it on.
                if (activity.isFinishing || activity.isDestroyed) return@post
                val html = rows.joinToString("<br>") { (k, v) -> "<b>${esc(k)}</b>: ${esc(v)}" }
                val tv = activity.text("", 15f, R.color.text).apply {
                    text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
                    setPadding(activity.dp(22), activity.dp(12), activity.dp(22), activity.dp(8))
                    setLineSpacing(0f, 1.2f)
                    setTextIsSelectable(true)
                }
                AlertDialog.Builder(activity)
                    .setTitle("ℹ️ ${ref.name}")
                    .setView(ScrollView(activity).apply { addView(tv) })
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun esc(s: String) = Html.escapeHtml(s)

    /** Everything worth knowing about a video, in plain words. */
    private fun infoRows(ref: VideoRef, context: android.content.Context): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val uri = Uri.parse(ref.uri)
        rows += "Name" to ref.name
        rows += "Where" to where(ref, context)
        if (ref.size > 0) rows += "Size" to "${Format.size(ref.size)} (${String.format(Locale.US, "%,d", ref.size)} bytes)"
        // Tracks: codecs, picture, frame rate.
        var dur = ref.durationMs
        if (!ref.isRemote) runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, uri, null)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (f.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, f.getLong(MediaFormat.KEY_DURATION) / 1000)
                    if (mime.startsWith("video/")) {
                        val w = f.getInteger(MediaFormat.KEY_WIDTH)
                        val h = f.getInteger(MediaFormat.KEY_HEIGHT)
                        val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull() else null
                        rows += "Picture" to "${w}×$h${Format.res(w, h).let { if (it.isNotEmpty()) " ($it)" else "" }}${fps?.let { ", $it fps" } ?: ""}"
                        rows += "Video" to codec(mime)
                    } else if (mime.startsWith("audio/")) {
                        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                        rows += "Sound" to codec(mime) + (if (ch > 0) ", ${if (ch == 1) "mono" else if (ch == 2) "stereo" else "$ch channels"}" else "") +
                            (if (rate > 0) ", ${rate / 1000.0} kHz" else "")
                    }
                }
            } finally {
                ex.release()
            }
        }
        if (dur > 0) rows += "Length" to Format.dur(dur)
        if (dur > 0 && ref.size > 0) rows += "Bit rate" to String.format(Locale.US, "%.1f Mbit/s", ref.size * 8.0 / (dur / 1000.0) / 1_000_000)
        if (ref.modified > 0) rows += "Date" to Format.date(ref.modified)
        val rec = Store.get(ref.key)
        if (rec != null) {
            if (rec.views > 0) rows += "Watched" to "${rec.views} time${if (rec.views == 1) "" else "s"}" + (if (rec.last > 0) ", last on ${Format.date(rec.last)}" else "")
            if (rec.playMs > 60_000) rows += "Time watched" to Format.dur(rec.playMs)
            if (rec.pos > 0) rows += "Stopped at" to Format.dur(rec.pos)
            if (rec.clips.isNotEmpty()) rows += "Clips" to rec.clips.size.toString()
        }
        if (Store.isPrivate(ref.key)) rows += "Private" to "yes: only shown in the private area"
        return rows
    }

    private fun where(ref: VideoRef, context: android.content.Context): String {
        val uri = Uri.parse(ref.uri)
        return when {
            ref.isRemote -> "Video Browser on the PC (${uri.host})"
            uri.scheme == "file" -> uri.path ?: ref.uri
            ref.uri.startsWith("content://media/") -> runCatching {
                @Suppress("DEPRECATION")
                context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: (ref.folder.ifEmpty { "Phone" })
            else -> "Picked folder: ${ref.folder}"
        }
    }

    private fun codec(mime: String): String = when (mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "H.265 (HEVC)"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/av01" -> "AV1"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "H.263"
        "video/mpeg2" -> "MPEG-2"
        "audio/mp4a-latm" -> "AAC"
        "audio/mpeg" -> "MP3"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        "audio/flac" -> "FLAC"
        else -> mime.substringAfter('/')
    }
}
