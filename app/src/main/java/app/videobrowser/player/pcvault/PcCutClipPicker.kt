package app.videobrowser.player.pcvault

import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.ClipChooser
import app.videobrowser.player.util.Format
import java.util.Locale

/** Ranges are meaningful only for the precise source whose upload the PC acknowledged. */
internal object PcCutClipPicker {
    internal fun savedClips(ref: VideoRef): List<Clip> {
        if (!Privacy.unlocked || Privacy.decoy || !Store.isPrivate(ref.key)) return emptyList()
        val current = Store.get(ref.key)?.ref ?: return emptyList()
        if (current.uri != ref.uri || current.modified != ref.modified || current.durationMs != ref.durationMs) return emptyList()
        return ClipChooser.clipsOf(ref).filter { c ->
            c.start >= 0 && c.end > c.start && (ref.durationMs <= 0 || c.end <= ref.durationMs)
        }
    }

    fun show(
        activity: AppCompatActivity,
        address: () -> String,
        sourceId: () -> String,
        apply: (Long, Long) -> Unit,
    ) {
        fun visible() = !activity.isFinishing && !activity.isDestroyed && Privacy.unlocked && !Privacy.decoy &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !PcRemoteCutJobs.busy

        fun message() {
            if (visible()) Toast.makeText(activity,
                "Choose a recent upload with a saved clip on this phone, or enter the cut times.",
                Toast.LENGTH_LONG).show()
        }

        if (!visible()) return
        val server = PcVaultExport.base(address()) ?: run { message(); return }
        val generation = VaultKey.generation(activity) ?: return
        val id = sourceId().trim().lowercase(Locale.ROOT)
        if (!Regex("[0-9a-f]{32}").matches(id)) { message(); return }

        // A file ID is scoped to its PC and key. Recheck the receipt after a choice in
        // case another upload completed, or the activity's input changed in the meantime.
        fun withSource(onFound: (VideoRef) -> Unit) {
            Thread {
                val ref = runCatching {
                    VaultKey.get(activity)?.let { key ->
                        try { PcVaultExport.lastSource(activity, key, server, id) }
                        finally { key.fill(0) }
                    }
                }.getOrNull()
                activity.runOnUiThread {
                    if (visible() && VaultKey.generation(activity) == generation && id == sourceId().trim().lowercase(Locale.ROOT) && server == PcVaultExport.base(address())) {
                        if (ref == null) message() else onFound(ref)
                    }
                }
            }.start()
        }

        withSource { ref ->
            val clips = savedClips(ref)
            if (clips.isEmpty()) { message(); return@withSource }
            val labels = clips.map { c ->
                val range = "${Format.hundredths(c.start)}–${Format.hundredths(c.end)}"
                if (c.name.isBlank()) range else "${c.name}  ·  $range"
            }.toTypedArray()
            val dialog = AlertDialog.Builder(activity)
                .setTitle("Use a saved clip")
                .setItems(labels) { _, index ->
                    val chosen = clips[index]
                    withSource { now ->
                        val current = savedClips(now).firstOrNull { it.id == chosen.id }
                        if (current != null && current.start == chosen.start && current.end == chosen.end) apply(chosen.start, chosen.end)
                        else message()
                    }
                }
                .setNegativeButton("Cancel", null)
                .create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) dialog.dismiss() }
            activity.lifecycle.addObserver(observer)
            dialog.setOnDismissListener { activity.lifecycle.removeObserver(observer) }
            dialog.show()
        }
    }
}
