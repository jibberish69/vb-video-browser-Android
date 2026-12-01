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
    /** Just before the original goes: what shows it can move to the new file. */
    private val onSwap: (old: VideoRef, new: VideoRef, done: Exports.Done) -> Unit = { _, _, _ -> },
) : DefaultLifecycleObserver {
    private val changed = { activity.runOnUiThread { check() } }

    init { activity.lifecycle.addObserver(this) }

    override fun onResume(owner: LifecycleOwner) { Exports.addListener(changed); check() }
    override fun onPause(owner: LifecycleOwner) { Exports.removeListener(changed) }

    fun check() {
        if (activity.isDestroyed || Exports.autoReplace.isEmpty()) return
        for (d in Exports.history()) {
            if (d.editId !in Exports.autoReplace) continue
            if (d.private && !private()) continue
            Exports.autoReplace -= d.editId
            val made = d.video ?: continue
            val original = d.original ?: continue
            if (!VideoFiles.stillThere(activity, made.uri)) continue
            Exports.replaced += d.editId
            onSwap(original, made, d)
            actions.deleteNow(listOf(original))
        }
    }
}
