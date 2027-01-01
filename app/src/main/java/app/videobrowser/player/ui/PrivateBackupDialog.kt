package app.videobrowser.player.ui

import android.app.Activity
import android.content.Context
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import app.videobrowser.player.R
import app.videobrowser.player.backup.BackupHub
import app.videobrowser.player.backup.BackupNow
import app.videobrowser.player.backup.BackupRestore
import app.videobrowser.player.backup.BackupStatus
import app.videobrowser.player.backup.PrivateState
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.pcvault.DecoyKeyBox
import app.videobrowser.player.pcvault.PcVaultActivity
import app.videobrowser.player.pcvault.RealKeyBox
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * 🔒 The private area's menu → **💾 Include the private area in PC backups** (docs/ROADMAP-5.md
 * §3.1). It needs the PC-vault key and a checked backup of it: without them it leads to the key
 * screen. With them: on or off, the last private backup, how far it is, what went wrong, Back up
 * the private area now, and restoring it. This is the only place any of that is ever said.
 *
 * 🎭 Under the decoy PIN it is the same entry, screens and words, as for a private area with
 * nothing in it: the decoy session's own key ([DecoyKeyBox]) and its own switch ([DECOY]), gone
 * when it locks. The real state is never read or changed there.
 */
object PrivateBackupDialog {
    /** What the dialog shows and does: the real area's state, or a decoy session's. */
    internal interface Area {
        val included: Boolean
        fun include(on: Boolean)
        val last: Long
        val sentAt: Long
        val failure: String?
        val sent: Long
        val total: Long
        /** Videos whose copy on the PC is damaged and that can't be sent again now. */
        val damaged: Int
        val ask: BackupNow.Ask
        fun restore(setId: String): BackupNow.Ask
        val restored: BackupRestore.Outcome?
        fun forgetRestored()
        /** Private videos are on the PC, and need the key. */
        val onPc: Boolean
        fun giveUp()
    }

    private class Real(private val c: Context) : Area {
        private fun <T> state(f: (PrivateState) -> T) = PrivateState.read(c, f)
        override val included get() = BackupStatus.included(c)
        override fun include(on: Boolean) = BackupStatus.setIncluded(c, on)
        override val last get() = state { it.last }
        override val sentAt get() = state { it.sentAt }
        override val failure get() = state { it.failure }
        override val sent get() = state { it.sent }
        override val total get() = state { it.total }
        override val damaged get() = state { it.damaged }
        override val ask get() = BackupNow.Ask.Private
        override fun restore(setId: String) = BackupNow.Ask.Restore(setId, private = true)
        override val restored get() = BackupRestore.private
        override fun forgetRestored() = BackupRestore.forget(private = true)
        override val onPc get() = BackupStatus.privateOnPc(c)
        override fun giveUp() = BackupStatus.giveUpPrivate(c)
    }

    /** 🎭 A decoy session's: on or off, its last backup ([BackupRestore.decoyMade]), and how its Back up now went ([BackupRestore.decoyFailed]). */
    internal data class DecoyState(val included: Boolean = false, val last: Long = 0, val failure: String? = null)
    internal val DECOY = DecoyMemory.Slot("backupPrivate", { DecoyState() })

    private class Decoy(private val c: Context) : Area {
        private val s get() = DecoyMemory.get(DECOY)
        override val included get() = s.included
        override fun include(on: Boolean) { DecoyMemory.update(DECOY) { it.copy(included = on) } }
        override val last get() = s.last
        override val sentAt get() = 0L
        override val failure get() = s.failure
        override val sent get() = 0L
        override val total get() = 0L
        override val damaged get() = 0
        override val ask get() = BackupNow.Ask.Decoy
        override fun restore(setId: String) = BackupNow.Ask.Restore(setId, private = true, decoy = true)
        override val restored get() = DecoyMemory.get(BackupRestore.DECOY).takeIf { it.text.isNotEmpty() }
        override fun forgetRestored() { DecoyMemory.set(BackupRestore.DECOY, BackupRestore.Outcome(true, "")) }
        override val onPc get() = false
        override fun giveUp() {}
    }

    /** The real area, for tests. */
    internal fun realForTest(c: Context): Area = Real(c)

    /** What is said about the private backups now, a line each. */
    internal fun lines(c: Context, a: Area, busy: Boolean): List<String> {
        val pc = BackupStatus.storePc(c)
        return listOfNotNull(
            "Pick the PC that keeps the backups first: Settings, Backups to your PC.".takeIf { pc == null },
            if (!a.included) "The private area isn't in your PC backups." else if (a.last > 0) "Last private backup: ${BackupStatus.date(a.last)}" else "No private backup yet.",
            "${Format.size(a.sent)} of ${Format.size(a.total)} sent".takeIf { a.included && a.total > 0 && a.sent < a.total },
            "Everything is on your PC. It can be restored from after the next backup.".takeIf { a.included && a.total > 0 && a.sent >= a.total && a.sentAt > a.last && a.damaged == 0 },
            "The PC's copy of ${a.damaged} private ${if (a.damaged == 1) "video is" else "videos are"} damaged, and can't be replaced while the ${if (a.damaged == 1) "file isn't" else "files aren't"} on this phone or can't be read.".takeIf { a.included && a.damaged > 0 },
            "Working on it now…".takeIf { busy },
            when (a.failure.takeIf { a.included && !busy }) {
                null -> null
                "pc_full" -> "Your PC is out of space for the private part."
                "unreachable" -> "Your PC wasn't reachable the last time."
                else -> "The last private backup didn't finish. It goes on with the next one."
            },
            BackupRestore.progress?.takeIf { !Privacy.decoy }?.let { (n, of) -> "Restoring: $n of $of videos" },
            a.restored?.text,
        )
    }

    /** Opens it, or the key screen when the key isn't ready for it. Nothing when the private area is locked. */
    fun open(activity: Activity): AlertDialog? {
        if (!Privacy.unlocked) return null
        val decoy = Privacy.decoy
        val keys = if (decoy) DecoyKeyBox else RealKeyBox(activity.applicationContext)
        val area: Area = if (decoy) Decoy(activity.applicationContext) else Real(activity.applicationContext)
        val ready = keys.has() && keys.backedUp() && keys.get()?.also { it.fill(0) } != null
        // Without the key there is one thing left to do about backups made with it: give them up.
        if (!ready && !area.onPc) {
            Toast.makeText(activity, "First make the PC-vault key and check its backup", Toast.LENGTH_LONG).show()
            activity.startActivity(PcVaultActivity.intent(activity, emptyList()))
            return null
        }
        return show(activity, area, decoy, ready)
    }

    private fun show(activity: Activity, a: Area, decoy: Boolean, ready: Boolean): AlertDialog {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(activity.dp(20), activity.dp(8), activity.dp(20), activity.dp(8)) }
        val d = AlertDialog.Builder(activity).setTitle("💾 The private area in PC backups")
            .setView(ScrollView(activity).apply { addView(body) }).setPositiveButton("Close", null).create()
        var waiting = false
        fun open() = Privacy.unlocked && Privacy.decoy == decoy && !activity.isFinishing && !activity.isDestroyed
        fun ask(x: BackupNow.Ask): Boolean = BackupNow.ask(activity, x).also {
            if (!it) Toast.makeText(activity, "Android didn't start it. Try again with VB Player open.", Toast.LENGTH_LONG).show()
        }
        fun paint() {
            if (!open()) { d.dismiss(); return }
            body.removeAllViews()
            body.addView(SwitchCompat(activity).apply {
                text = "Include the private area"
                setTextColor(activity.color(R.color.text))
                isChecked = a.included
                setOnCheckedChangeListener { _, on -> if (open()) { a.include(on); paint() } }
            }.named("pbackup:include"), lp(MATCH, WRAP))
            val busy = BackupNow.busy(a.ask) || BackupNow.busyRestore(private = true, decoy = decoy)
            if (!ready) body.addView(activity.pill("🔑 The PC-vault key isn't ready: restore it, or check its backup") {
                if (open()) { d.dismiss(); activity.startActivity(PcVaultActivity.intent(activity, emptyList())) }
            }.named("pbackup:key"), lp(MATCH, WRAP).apply { topMargin = activity.dp(6) })
            lines(activity, a, busy).forEach { body.addView(activity.text(it, 14f, R.color.text), lp(MATCH, WRAP).apply { topMargin = activity.dp(6) }) }
            if (BackupStatus.storePc(activity) != null) {
                if (a.included) body.addView(activity.pill("💾 Back up the private area now", primary = true) { if (open()) { ask(a.ask); paint() } }.named("pbackup:now"),
                    lp(WRAP, WRAP).apply { topMargin = activity.dp(10) })
                body.addView(activity.pill("📂 Restore the private area from your PC") {
                    if (open()) { a.forgetRestored(); waiting = ask(BackupNow.Ask.List); paint() }
                }.named("pbackup:restore"), lp(WRAP, WRAP).apply { topMargin = activity.dp(6) })
            }
            if (a.onPc) body.addView(activity.pill("🗑 Delete the private backups") {
                if (open()) PrivacyDialogs.protect(AlertDialog.Builder(activity).setTitle("Delete the private backups?")
                    .setMessage("The private videos in your PC backups can't be restored any more, and the vault key is free to be replaced. They leave the PC as newer backups take their place; to be rid of them at once, delete the older backups in VB Desk. The videos on this phone stay.")
                    .setPositiveButton("Delete") { _, _ -> if (open()) { a.giveUp(); paint() } }.setNegativeButton("Cancel", null).create(), activity).show()
            }.named("pbackup:delete"), lp(WRAP, WRAP).apply { topMargin = activity.dp(6) })
            body.addView(activity.text(
                "Private videos are locked with the PC-vault key before they leave the phone, and go only to the PC you picked, on your home Wi-Fi. Without that key nobody can open them, so keep its backup. " +
                    "The PC shows no names, no counts and no size of any video, and its folder shows only that more than 20 GB is kept, once there is. Someone signed in to your Windows account could work out about how much there is in total.\n\n" +
                    "Turned off, the next backups leave the private area out, and what is on the PC goes as older backups make way for new ones.",
                13f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = activity.dp(12) })
            if (waiting && !BackupNow.busy(BackupNow.Ask.List)) BackupNow.ended(BackupNow.Ask.List)?.let { end ->
                waiting = false
                if (end == BackupHub.End.DONE) RestoreChooser.show(activity, private = true) { id -> if (open()) { ask(a.restore(id)); paint() } }
                else Toast.makeText(activity, BackupRestore.UNREACHABLE, Toast.LENGTH_LONG).show()
            }
        }
        val changed = { if (d.isShowing) paint() }
        BackupNow.listeners += changed
        d.setOnDismissListener { BackupNow.listeners -= changed }
        PrivacyDialogs.protect(d, activity)
        paint()
        d.show()
        return d
    }
}
