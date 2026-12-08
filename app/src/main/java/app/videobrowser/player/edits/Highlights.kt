package app.videobrowser.player.edits

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.util.Format

/**
 * ✨ A highlight reel from a video's 📍 marks: a few seconds around each, one after another, kept
 * as a timeline (an edit) to play, change or save as a video (copied quickly with ⚡ Same as source).
 */
object Highlights {
    /** How long a moment lasts around its mark: its name, how long before, how long after. */
    val lengths = listOf(Triple("5 s", 2_000L, 3_000L), Triple("10 s", 3_000L, 7_000L), Triple("20 s", 5_000L, 15_000L))

    /** Asks how long each moment is, then makes the reel and opens it in 🧩 Timeline. Null when [ref] has no marks. */
    fun ask(activity: Activity, ref: VideoRef, private: Boolean): AlertDialog? {
        val marks = Store.marks(ref.key)
        if (marks.isEmpty()) {
            Toast.makeText(activity, "No 📍 marks in this video yet: ⋯ → Mark this moment while it plays", Toast.LENGTH_LONG).show()
            return null
        }
        val labels = lengths.map { (name, before, after) ->
            val parts = EditPlan.highlights(marks, ref.durationMs, before, after)
            "$name around each mark: ${parts.size} ${if (parts.size == 1) "moment" else "moments"}, ${Format.dur(parts.sumOf { it.second - it.first })}"
        }.toTypedArray()
        return AlertDialog.Builder(activity)
            .setTitle("✨ Highlight reel from ${marks.size} ${if (marks.size == 1) "mark" else "marks"}")
            .setItems(labels) { _, i -> make(activity, ref, private, i) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Makes the reel with [lengths]`[`[which]`]` and opens it. Returns it (for tests). */
    fun make(activity: Activity, ref: VideoRef, private: Boolean, which: Int): Edit? {
        val (_, before, after) = lengths[which.coerceIn(0, lengths.lastIndex)]
        val parts = EditPlan.highlights(Store.marks(ref.key), ref.durationMs, before, after).map { (s, e) -> EditPart(ref, s, e) }
        if (parts.isEmpty()) return null
        val e = EditSaves.save(activity, Edit(Store.newEditId(), "✨ ${Rename.baseName(ref.name)} highlights", parts, loop = false)) ?: return null
        Toast.makeText(activity, "✨ “${e.name}” is in 🧩 Timeline: ${parts.size} ${if (parts.size == 1) "moment" else "moments"}", Toast.LENGTH_SHORT).show()
        activity.startActivity(TimelineActivity.intent(activity, private || Store.isPrivate(ref.key), e.id))
        return e
    }
}
