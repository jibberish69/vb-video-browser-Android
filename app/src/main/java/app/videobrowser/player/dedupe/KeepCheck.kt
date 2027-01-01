package app.videobrowser.player.dedupe

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.SceneMath
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * 🛟 Before a copy is deleted: is the file that stays really there, whole, and the same video?
 * (docs/ROADMAP-5.md §7.) Asked last thing before each delete. Whatever can't be told counts as no:
 * then nothing is deleted and the owner is told why. Off the main thread.
 */
internal object KeepCheck {
    /** How much longer the copy may run at either end than the file that stays: a rounded length, not a scene. */
    const val EDGE_MS = 300L
    /** The last picture's data may start this long before the length the file says. */
    private const val LAST_MS = 1_000L
    /** Looked at besides the pictures along the video: this long before its end. */
    private val NEAR_END_MS = listOf(2_000L, 1_000L, 500L, 200L)

    /** For tests: whether the last of a video's own data can be read ([lastSampleRead]). */
    @Volatile var tail: (Context, VideoRef) -> Boolean = ::lastSampleRead

    /** Null when [v]'s file is there, not in the trash or half written, of the size it was, and can be read to its last byte. Quick. */
    fun fileProblem(c: Context, v: VideoRef): String? = try {
        val uri = Uri.parse(v.uri)
        when {
            !v.onPhone || v.size <= 0 -> "it isn't known to be on the phone"
            uri.scheme == "file" -> File(uri.path!!).let { f ->
                if (!f.isFile) "its file isn't there any more" else if (f.length() != v.size) CHANGED else lastByte(FileInputStream(f), v.size)
            }
            else -> (if (v.uri.startsWith("content://media/")) rowProblem(c, uri, v) else null)
                ?: c.contentResolver.openFileDescriptor(uri, "r")!!.let { fd ->
                    // (The stream closes it.)
                    if (fd.statSize != v.size) { fd.close(); CHANGED } else lastByte(ParcelFileDescriptor.AutoCloseInputStream(fd), v.size)
                }
        }
    } catch (_: Exception) {
        "its file can't be opened"
    }

    private const val CHANGED = "its file has changed"

    private fun lastByte(s: FileInputStream, size: Long): String? = s.use {
        it.channel.position(size - 1)
        if (it.read() < 0) "its file can't be read to the end" else null
    }

    /** What Android's media index says of it: asked for even if it is in the trash, which can still be opened by its address. */
    private fun rowProblem(c: Context, uri: Uri, v: VideoRef): String? {
        val cols = listOfNotNull(MediaStore.MediaColumns.SIZE,
            if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.IS_PENDING else null,
            if (Build.VERSION.SDK_INT >= 30) MediaStore.MediaColumns.IS_TRASHED else null).toTypedArray()
        val cursor = if (Build.VERSION.SDK_INT >= 30) c.contentResolver.query(uri, cols, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }, null) else c.contentResolver.query(uri, cols, null, null, null)
        return (cursor ?: return UNSURE).use { r ->
            if (!r.moveToFirst()) return "it isn't in the gallery any more"
            fun n(col: String): Long? = r.getColumnIndex(col).let { if (it < 0 || r.isNull(it)) null else r.getLong(it) }
            when {
                n(MediaStore.MediaColumns.SIZE) != v.size -> CHANGED
                Build.VERSION.SDK_INT >= 30 && n(MediaStore.MediaColumns.IS_TRASHED) != 0L -> if (n(MediaStore.MediaColumns.IS_TRASHED) == null) UNSURE else "it is in Recently deleted"
                Build.VERSION.SDK_INT >= 29 && n(MediaStore.MediaColumns.IS_PENDING) != 0L -> if (n(MediaStore.MediaColumns.IS_PENDING) == null) UNSURE else "it is still being written"
                else -> null
            }
        }
    }

    private const val UNSURE = "Android couldn't say whether it is there"

    /**
     * What [look] says. [why] null: [goes] can be deleted, if [still] says so too right before. [lasting]:
     * it is about what is in the two files, so asking again gives the same.
     */
    class Answer(val why: String?, val lasting: Boolean = false, internal val keep: String? = null, internal val goes: String? = null)

    /**
     * May [goes] be deleted because [keep] has all of it? [fileProblem], then the pictures of both
     * compared along the whole video and near its end ([keep] shows them [offsetMs] later), all of the
     * sound, and what else is in them; then the pictures again, much closer ([closely]); then
     * [fileProblem] once more, and that neither file was changed meanwhile. Slow (minutes for a long video).
     */
    fun look(c: Context, keep: VideoRef, goes: VideoRef, offsetMs: Long, stop: () -> Boolean = { false }): Answer {
        fileProblem(c, keep)?.let { return Answer(it) }
        val a = stamp(c, keep) ?: return Answer(UNSURE)
        val b = stamp(c, goes) ?: return Answer(UNSURE)
        val why = try {
            // As the files say now, not as was once listed.
            val k = CopiesTask.facts(c, keep)?.durationMs ?: 0
            val g = CopiesTask.facts(c, goes)?.durationMs ?: 0
            CopiesTask.frames(c, goes).use { small -> CopiesTask.frames(c, keep).use { large ->
                pictures(k, g, offsetMs, { print(small, it) }, { print(large, it) }, stop)
            } } ?: rest(c, keep, goes, offsetMs, quick = false, stop) ?: PictureMatch.open(c, goes).use { small -> PictureMatch.open(c, keep).use { large ->
                closely(k, g, offsetMs, small::at, large::at, stop)
            } }
        } catch (_: Exception) {
            return Answer("its pictures can't be read")
        }
        if (stop()) return Answer("the check was stopped")
        if (why != null) return Answer(why, lasting = true)
        return Answer(null, false, a, b).let { ok -> still(c, keep, goes, ok)?.let { Answer(it) } ?: ok }
    }

    /** The very last question before [goes] is deleted, some time after [ok] was said: null when both files are still those that were looked at. Quick. */
    fun still(c: Context, keep: VideoRef, goes: VideoRef, ok: Answer): String? = when {
        ok.why != null -> ok.why
        ok.goes == null || stamp(c, goes) != ok.goes -> "the copy's file has changed"
        // (Its time first, whether it's there last.)
        ok.keep == null || stamp(c, keep) != ok.keep -> CHANGED
        else -> fileProblem(c, keep)
    }

    /**
     * Besides its pictures: is [keep] whole to its last picture, and has it the sound and whatever else
     * [goes] has ([CopyContents])? [quick]: the sound in a few places only, for the night's search; before a delete, all of it.
     */
    fun rest(c: Context, keep: VideoRef, goes: VideoRef, offsetMs: Long, quick: Boolean, stop: () -> Boolean = { false }): String? =
        if (!tail(c, keep)) END else CopyContents.problem(c, keep, goes, offsetMs, quick, stop)

    /**
     * When [v]'s file was last changed, and how large it is: another file put in its place, even one of
     * the same size, says something else. Null: can't be told.
     */
    fun stamp(c: Context, v: VideoRef): String? = runCatching {
        val uri = Uri.parse(v.uri)
        if (uri.scheme == "file") return File(uri.path!!).let { f -> f.lastModified().takeIf { it > 0 }?.let { "$it ${f.length()}" } }
        val media = v.uri.startsWith("content://media/")
        val cols = if (media) arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE)
            else arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE)
        c.contentResolver.query(uri, cols, null, null, null)?.use { r ->
            if (!r.moveToFirst() || r.isNull(0) || r.isNull(1) || r.getLong(0) <= 0) null else "${r.getLong(0)} ${r.getLong(1)}"
        }
    }.getOrNull()

    private const val END = "it can't be read near its end"

    private fun print(f: app.videobrowser.player.clips.FrameSource, ms: Long) = f.at(ms, true)?.let { PHashMath.print(PHashMath.grey(it, SceneMath.W, SceneMath.H)) }

    /**
     * [goes] and [keep]: the picture of each at a moment of its own (null: can't be read). Null when
     * the file that stays ([keepMs] long) shows all that the other ([goesMs]) does.
     */
    fun pictures(keepMs: Long, goesMs: Long, offsetMs: Long, goes: (Long) -> PHashMath.Print?, keep: (Long) -> PHashMath.Print?, stop: () -> Boolean = { false }): String? {
        if (keepMs <= 0 || goesMs <= 0) return "its length can't be read"
        if (offsetMs < -EDGE_MS || offsetMs + goesMs > keepMs + EDGE_MS) return "it is shorter"
        fun inside(t: Long) = t + offsetMs in 0 until keepMs
        fun two(t: Long) = PHashMath.Two(goes(t), if (inside(t)) keep(t + offsetMs) else null)
        // One picture that is off can be a cut between two scenes that falls a moment apart; two in a row can't.
        var off = 0
        val all = ArrayList<PHashMath.Two>()
        for (t in PHashMath.times(goesMs)) {
            if (stop()) return "the check was stopped"
            if (!inside(t)) continue
            val p = two(t)
            if (p.copy != null && p.original == null) return "parts of it can't be read"
            off = if (far(p)) off + 1 else 0
            if (off > 1) return DIFFERS
            all += p
        }
        if (PHashMath.judge(all) != PHashMath.Verdict.SAME) return DIFFERS
        val end = minOf(goesMs, keepMs - offsetMs)
        var last: PHashMath.Two? = null
        for (t in (listOf(end * 97 / 100) + NEAR_END_MS.map { end - it }).filter { it > end * 9 / 10 }.sorted()) {
            if (stop()) return "the check was stopped"
            val p = two(t)
            if (p.copy == null) continue
            if (p.original == null) return END
            last = p
        }
        return if (last == null) "the end of the two can't be compared" else if (far(last)) END else null
    }

    /** A copy longer than this isn't looked at [closely], so it isn't deleted: it would take too long. */
    const val LONGEST_MS = 10 * 60_000L
    const val TOO_LONG = "a video of more than 10 minutes can't be looked at closely enough. Look at both videos first; then you can delete the copy yourself"
    /** Up to this length a picture a second is looked at, for longer ones every other second. */
    private const val EACH_SECOND_MS = 5 * 60_000L
    /** The same moment can be the picture before or after in the other file. */
    private val BESIDE_MS = listOf(0L, -17L, 17L, -34L, 34L)

    /**
     * Has [goes] anything drawn on it, covered or recoloured that [keep] hasn't ([PictureMatch])? A
     * picture of each at least every two seconds, so that a caption shown that long is seen. One picture
     * that differs is enough.
     */
    fun closely(keepMs: Long, goesMs: Long, offsetMs: Long, goes: (Long) -> FloatArray?, keep: (Long) -> FloatArray?, stop: () -> Boolean = { false }): String? {
        if (keepMs <= 0 || goesMs <= 0) return "its length can't be read"
        if (goesMs > LONGEST_MS) return TOO_LONG
        val last = minOf(goesMs, keepMs - offsetMs) - NEAR_END_MS.last()
        val step = if (goesMs <= EACH_SECOND_MS) 1_000L else 2_000L
        var beside = 0L
        for (t in (maxOf(0L, -offsetMs)..last step step) + listOf(last)) {
            if (stop()) return "the check was stopped"
            if (t < 0) continue
            val a = goes(t) ?: return "parts of the copy can't be read"
            var read = false
            // Where the last one fitted first.
            val at = (listOf(beside) + BESIDE_MS).distinct().filter { t + offsetMs + it in 0 until keepMs }.firstOrNull { d ->
                keep(t + offsetMs + d)?.let { read = true; PictureMatch.same(a, it) } == true
            }
            beside = at ?: return if (read) DRAWN else "parts of it can't be read"
        }
        return null
    }

    const val DRAWN = "its pictures aren't quite the copy's, which may have text or something else on them"
    private const val DIFFERS = "its pictures aren't the same all the way through"
    private fun far(p: PHashMath.Two) = p.copy == null || p.original == null || (!(p.copy.weak && p.original.weak) && PHashMath.distance(p.copy, p.original) > PHashMath.SAME_BITS)

    /** The picture track's data is there up to where the file says it ends: a download cut short still says its full length. */
    private fun lastSampleRead(c: Context, v: VideoRef): Boolean {
        val x = MediaExtractor()
        try {
            x.setDataSource(c, Uri.parse(v.uri), null)
            val track = (0 until x.trackCount).firstOrNull { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return false
            val f = x.getTrackFormat(track)
            val length = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else return false
            x.selectTrack(track)
            x.seekTo(length, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val most = if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val buf = ByteBuffer.allocate(most.coerceIn(8 shl 20, 32 shl 20))
            var last = -1L
            while (x.sampleTime >= 0) {
                val at = x.sampleTime
                buf.clear()
                if (x.readSampleData(buf, 0) <= 0) return false
                last = maxOf(last, at)
                if (!x.advance()) break
            }
            return last >= length - LAST_MS * 1000
        } catch (_: Exception) {
            return false
        } finally {
            x.release()
        }
    }

    fun resetForTest() { tail = ::lastSampleRead; CopyContents.resetForTest(); PictureMatch.resetForTest() }
}
