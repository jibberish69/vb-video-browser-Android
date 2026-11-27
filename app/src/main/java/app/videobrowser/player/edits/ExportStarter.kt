package app.videobrowser.player.edits

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.util.Format

/**
 * ⬇ Save as a video file: says what will happen, asks Android for what it needs (storage on
 * Android 8 and 9, notifications on 13 and newer, once), and starts the export.
 * Make one while the screen is being created (it registers for permission answers).
 */
class ExportStarter(private val activity: AppCompatActivity, private val beforeSystemPrompt: () -> Unit = {}) {
    private var pending: Edit? = null

    init {
        // Android can recreate the screen while its permission prompt is up (turning the phone, say):
        // the edit waiting for the answer is kept with the screen's state.
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            android.os.Bundle().apply { pending?.let { putString("edit", it.id) } }
        }
    }

    /** The edit waiting for a permission answer, also after the screen was recreated. */
    private fun waiting(): Edit? = pending ?: runCatching {
        activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.getString("edit")?.let { Store.edit(it) }
    }.getOrNull()?.also { pending = it }

    private val askStorage = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val e = waiting() ?: return@registerForActivityResult
        if (ok) askNotifications(e)
        else Toast.makeText(activity, "VB Player needs the storage permission to save videos in Movies", Toast.LENGTH_LONG).show()
    }

    private val askNotify = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Either way: without notifications it still runs, and 🎬 My edits shows how it's going.
        waiting()?.let { go(it) }
    }

    /** [unsaved]: made just for this (clips saved as a video); kept in 🎬 Edits only once Save is pressed. */
    fun ask(e: Edit, unsaved: Boolean = false) {
        val private = Store.isPrivateEdit(e)
        val parts = if (e.parts.size == 1) "its part" else "its ${e.parts.size} parts"
        val where = if (private) {
            "It stays private: kept inside VB Player and shown only in the private area (uninstalling VB Player deletes it; ↗ Share or save there copies it elsewhere)."
        } else {
            "It's saved in Movies/${VideoFiles.FOLDER} on the phone, where the library, the gallery and apps like Google Drive see it."
        }
        AlertDialog.Builder(activity)
            .setTitle("⬇ Save “${e.name}” as a video file?")
            .setMessage(
                "VB Player makes a new MP4 video from $parts, ${Format.dur(EditPlan.totalMs(e.parts))} long, up to 1080p. " +
                    "$where" + (if (unsaved) " It's also kept in 🎬 Edits as “${e.name}”, to play or change." else "") +
                    "\n\nIt can take a few minutes and some battery. You can use other apps meanwhile; a notification shows how it's going.",
            )
            .setPositiveButton("Save") { _, _ -> askStorage(if (unsaved) Store.saveEdit(e) else e, private) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askStorage(e: Edit, private: Boolean) {
        pending = e
        val needsStorage = !private && Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needsStorage) {
            beforeSystemPrompt()
            askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            askNotifications(e)
        }
    }

    private fun askNotifications(e: Edit) {
        val prefs = activity.getSharedPreferences("prefs", 0)
        val needs = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean(ASKED_NOTIFY, false)
        if (needs) {
            prefs.edit().putBoolean(ASKED_NOTIFY, true).apply()
            beforeSystemPrompt()
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            go(e)
        }
    }

    private fun go(e: Edit) {
        pending = null
        // The saved edit as it is now (the screen may have shown an older copy).
        val now = Store.edit(e.id) ?: e
        Exports.start(activity, now)
        Toast.makeText(activity, "Saving “${now.name}” as a video. ⬇ Jobs (and the notification) shows how it's going, with Cancel.", Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val ASKED_NOTIFY = "askedNotifyForExports"
        const val STATE_KEY = "vbplayer.exportStarter"
    }
}
