package app.videobrowser.player.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.backup.BackupHub
import app.videobrowser.player.backup.BackupNow
import app.videobrowser.player.backup.BackupRestore
import app.videobrowser.player.backup.BackupStatus
import app.videobrowser.player.backup.BackupTask
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * 💾 ⚙ Settings → Backups to your PC (docs/ROADMAP-5.md §3.1): which paired PC keeps them, how
 * many, how the last one went, Back up now and Restore. All of it is about the public part only:
 * the same with or without a private area, whichever PIN is open, and never a word about one.
 */
class BackupActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private val changed = { if (!isFinishing && !isDestroyed && ::list.isInitialized) paint() }
    /** Restore was tapped: the dates are shown when the PC has said them. */
    private var waiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        waiting = savedInstanceState?.getBoolean("waiting") ?: false
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("💾 Backups to your PC", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@BackupActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        paint()
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putBoolean("waiting", waiting) }
    override fun onStart() { super.onStart(); BackupNow.listeners += changed; paint() }
    override fun onStop() { super.onStop(); BackupNow.listeners -= changed }

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(14), 0, dp(4)) })
    private fun note(s: String) = list.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
    private fun button(label: String, tag: String, primary: Boolean = false, go: () -> Unit) =
        list.addView(pill(label, primary) { go() }.named(tag), lp(WRAP, WRAP).apply { topMargin = dp(6) })

    private fun paint() {
        list.removeAllViews()
        val pc = BackupStatus.storePc(this)
        list.addView(text(BackupStatus.line(this), 15f, R.color.text, bold = true).named("backup:status"), lp(MATCH, WRAP).apply { topMargin = dp(6) })
        when {
            BackupNow.busy(BackupNow.Ask.Public) -> note("Backing up now…")
            BackupNow.busy(BackupNow.Ask.List) && waiting -> note("Asking your PC what it has…")
            BackupNow.busyRestore(private = false) -> note("Restoring…")
            else -> {
                when (BackupNow.ended(BackupNow.Ask.Public)) {
                    null, BackupHub.End.DONE -> {}
                    BackupHub.End.UNREACHABLE -> note("Nothing was backed up: your PC wasn't reachable.")
                    BackupHub.End.PC_FULL -> note("Nothing was backed up: your PC is out of space for backups.")
                    else -> note("The backup didn't finish. Try again.")
                }
                BackupRestore.public?.let { note(it.text) }
            }
        }
        if (pc != null) {
            button("💾 Back up now", "backup:now", primary = true) { start(BackupNow.Ask.Public) }
            button("📂 Restore from your PC", "backup:restore") { BackupRestore.forget(private = false); waiting = true; if (!start(BackupNow.Ask.List)) waiting = false }
        }
        head("Which PC keeps them")
        val pcs = BackupStatus.pcs(this)
        if (pcs.isEmpty()) note("Turn on Desktop access in Settings, open VB Desk on your PC and pair it. Then pick it here.")
        for (d in pcs) button((if (d.id == pc?.id) "✓ " else "") + "🖥 ${d.name}", "backup:pc:${d.id}") {
            if (d.id != pc?.id) { BackupStatus.setStorePc(this, d); paint() }
        }
        if (pc != null) button("Stop backing up", "backup:off") {
            AlertDialog.Builder(this).setTitle("Stop backing up to ${pc.name}?")
                .setMessage("No new backups are made. The ones on the PC stay there.")
                .setPositiveButton("Stop") { _, _ -> BackupStatus.setStorePc(this, null); paint() }
                .setNegativeButton("Cancel", null).show()
        }
        head("Keep the last")
        val keep = BackupStatus.keep(this)
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            BackupStatus.KEEPS.forEach { n ->
                addView(pill(if (n == keep) "✓ $n" else "$n", primary = n == keep) { BackupStatus.setKeep(this@BackupActivity, n); paint() }.named("backup:keep:$n"),
                    lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }, lp(MATCH, WRAP))
        head("How it works")
        note("At night, while charging on your home Wi-Fi, VB Player opens for this PC for a few minutes and VB Desk fetches a backup of your clips, marks, favourites, history, edits and playlists. VB Desk must be running on the PC (it stays by the clock). Videos in the phone's gallery are not copied.")
        note("The newest backup on the PC opens without any key. Older ones open on this phone, or with the PC-vault key on a new one.")
        note("VB Desk always takes at least 20 GB for backups on the PC, whatever is in them. Nothing goes to the internet.")
        note("If nights are missed, let VB Player run in the background: Android settings, Apps, VB Player, Battery, Unrestricted.")
        if (waiting && !BackupNow.busy(BackupNow.Ask.List)) BackupNow.ended(BackupNow.Ask.List)?.let { end ->
            waiting = false
            if (end == BackupHub.End.DONE) RestoreChooser.show(this, private = false) { start(BackupNow.Ask.Restore(it, private = false)) }
            else Toast.makeText(this, BackupRestore.UNREACHABLE, Toast.LENGTH_LONG).show()
        }
    }

    private fun start(a: BackupNow.Ask): Boolean = BackupNow.ask(this, a).also {
        if (!it) Toast.makeText(this, "Android didn't start it. Try again with VB Player open.", Toast.LENGTH_LONG).show()
        paint()
    }

    companion object {
        fun intent(c: Context) = Intent(c, BackupActivity::class.java)
    }
}

/** 📂 The backups on the PC by date, and another phone's when the owner let this one read them: the same list everywhere. */
internal object RestoreChooser {
    /** The dates [hub] was told, newest first, with whose they are, and each one's id. */
    fun lines(hub: BackupHub): List<Pair<String, String>> =
        hub.own?.sets.orEmpty().map { BackupStatus.date(it.created) to it.setId } +
            hub.other?.let { o -> o.sets.map { "${BackupStatus.date(it.created)} · ${o.adopted}" to it.setId } }.orEmpty()

    fun show(a: Activity, private: Boolean, pick: (setId: String) -> Unit): AlertDialog {
        val lines = lines(BackupTask.hub(a))
        val b = AlertDialog.Builder(a).setTitle("Which backup?").setNegativeButton("Cancel", null)
        if (lines.isEmpty()) b.setMessage("There are no backups of this phone on the PC. To use another phone's, choose it in VB Desk first: Backups, Restore another phone's backups.")
        else b.setItems(lines.map { it.first }.toTypedArray()) { _, i -> pick(lines[i].second) }
        val d = b.create()
        if (private) PrivacyDialogs.protect(d, a)
        d.show()
        return d
    }
}
