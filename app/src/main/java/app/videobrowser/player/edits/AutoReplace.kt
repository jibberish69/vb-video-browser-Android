package app.videobrowser.player.edits

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.VideoActions

/**
 * ✂ Trimmed or cut for good: when such a job's new file is saved, the screen in front sends the
 * original to 🗑 Recently deleted (through Android's own question where it needs one) without
 * another tap. Only while the new file is really there; a failed job leaves the original alone.
 */
class AutoReplace(
    private val activity: AppCompatActivity,
    private val actions: VideoActions,
    /** Whether this screen is the private area's (private jobs are only finished off there). */
    private val private: () -> Boolean = { false },
) : DefaultLifecycleObserver {
    private val changed = { activity.runOnUiThread { check() } }

    init { activity.lifecycle.addObserver(this) }

    override fun onResume(owner: LifecycleOwner) { Exports.addListener(changed); check() }
    override fun onPause(owner: LifecycleOwner) { Exports.removeListener(changed) }

    fun check() {
        if (activity.isDestroyed || Exports.autoReplace.isEmpty()) return
        Exports.refreshPrivacy()
        // Every finished one together: one request to Android (one approval, where it asks) covers all the originals.
        val gone = ArrayList<VideoRef>()
        for (d in (Exports.history() + Exports.pendingReplace).distinctBy { it.editId }) {
            if (d.editId !in Exports.autoReplace) continue
            if (d.private && !private()) continue
            // 🎭 Under the decoy PIN the private area looks empty: a private original is neither asked about
            // nor deleted there. It waits for a real session.
            if (d.private && app.videobrowser.player.data.Privacy.decoy) continue
            Exports.autoReplace -= d.editId
            Exports.pendingReplace.removeAll { it.editId == d.editId }
            val made = d.video ?: continue
            val original = d.original ?: continue
            if (!VideoFiles.stillThere(activity, made.uri)) continue
            Exports.replaced += d.editId
            // Players move to the new file first (also one beside this screen), so none is left on the original.
            Exports.announceSwap(original, made, d)
            // 🧮 What that freed; and the new file takes the original's name once it's gone.
            if (app.videobrowser.player.data.Prefs.ready && original.size > made.size && made.size > 0)
                app.videobrowser.player.data.Prefs.savedBytes += original.size - made.size
            Exports.takeName[original.key] = made to original.name
            gone += original
        }
        if (gone.isNotEmpty()) actions.deleteNow(gone.distinctBy { it.key })
    }
}
