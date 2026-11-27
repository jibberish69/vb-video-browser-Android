package app.videobrowser.player.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TrustedApps
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.util.dp
import java.io.File

/**
 * 🔐 A trusted app (Clip Cutter's cut clip, say) hands a video back into the private area
 * ([VaultShare.ACTION_SAVE]): it is copied into VB Player's own storage, never into the phone's
 * Movies or Android's media library. Adding a video doesn't show the private area, so no PIN is asked.
 * The result is RESULT_OK once it is saved, so the app can delete its own copy.
 */
class VaultImportActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        Prefs.init(this)
        Store.init(this)
        if (savedInstanceState != null) return // the copy carries on (or finished) in the first one
        val uri = intent.data ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        val origin = uri?.takeIf { it.scheme == "content" }?.authority?.let { runCatching { packageManager.resolveContentProvider(it, 0)?.packageName }.getOrNull() }
        if (intent.action != VaultShare.ACTION_SAVE || uri == null || !TrustedApps.isTrusted(this, origin)) {
            Toast.makeText(this, "Only ${TrustedApps.known.joinToString(" and ") { it.label }} can save videos into VB Player's private area.", Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Saving into 🔒 Private…")
            .setView(ProgressBar(this).apply { isIndeterminate = true; setPadding(0, dp(16), 0, dp(16)) })
            .setCancelable(false)
            .show()
        val app = applicationContext
        Thread {
            val saved = runCatching { copyIn(app, uri) }.getOrNull()
            runOnUiThread {
                dialog?.dismiss()
                if (saved != null) {
                    Toast.makeText(this, "Saved in VB Player's 🔒 Private, under “Saved from other apps”.", Toast.LENGTH_LONG).show()
                    setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_TITLE, saved.name))
                } else {
                    Toast.makeText(this, "Couldn't save that video into the private area.", Toast.LENGTH_LONG).show()
                    setResult(Activity.RESULT_CANCELED)
                }
                finish()
            }
        }.start()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        /** Copies the video at [uri] into the private folder for videos from other apps; its file. */
        fun copyIn(context: android.content.Context, uri: Uri): File {
            val cr = context.contentResolver
            val shown = runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            val dir = VideoFiles.fromAppsDir(context).apply { mkdirs() }
            val name = VideoFiles.safeName(shown, cr.getType(uri))
            val part = File.createTempFile(".in-", ".part", dir)
            try {
                (cr.openInputStream(uri) ?: error("unreadable")).use { input -> part.outputStream().use { input.copyTo(it, 1 shl 16) } }
                if (part.length() == 0L) error("empty")
                synchronized(VideoFiles) {
                    val f = File(dir, ExportPlan.unique(name) { File(dir, it).exists() })
                    if (!part.renameTo(f)) error("rename")
                    return f
                }
            } finally {
                if (part.exists()) part.delete()
            }
        }
    }
}
