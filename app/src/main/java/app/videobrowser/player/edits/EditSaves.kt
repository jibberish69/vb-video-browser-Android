package app.videobrowser.player.edits

import android.content.Context
import android.widget.Toast
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Store

/**
 * 💾 Saving an edit from a screen: saved, or (saving paused after a failed load, or the edit
 * refused) a short explanation and null, so the screen stops instead of crashing.
 */
object EditSaves {
    fun save(c: Context, e: Edit): Edit? = when (val r = Store.trySaveEdit(e)) {
        is Store.SaveEditResult.Saved -> r.edit
        is Store.SaveEditResult.Rejected -> {
            Toast.makeText(c, "Not saved: ${r.problem.reason}", Toast.LENGTH_LONG).show()
            null
        }
    }
}
