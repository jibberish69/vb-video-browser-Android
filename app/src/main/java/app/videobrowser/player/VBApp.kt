package app.videobrowser.player

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.util.CrashLog

/**
 * Starts before any screen: keeps a report if VB Player stops with an error, and locks the private
 * area as soon as the phone's screen turns off (whatever ⚙ Lock timer says).
 */
class VBApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        app.videobrowser.player.pcvault.PcRemoteCut.discardInterruptedImports(this)
        // 📥 And what an import of a PC's render left half made.
        runCatching { app.videobrowser.player.desk.DeskImport.discardInterrupted(this) }
        // 📱 Side by side on a wide screen: the library on the left, the player on the right.
        app.videobrowser.player.data.Prefs.init(this)
        // 🔒 What was worked out from a video while it was public follows it into the private area (ROADMAP-5 §0.5).
        runCatching { app.videobrowser.player.data.PrivacyShift.start(this) }
        // 💾 A video hidden after it was backed up as public: the PC's plain list is made again.
        runCatching { app.videobrowser.player.data.PrivacyShift.register(app.videobrowser.player.backup.BackupPrivacyStep) }
        // 🖥 A hidden video's kept picture (its file being only on the PC) goes.
        runCatching { app.videobrowser.player.data.StoredRepo.start(this) }
        // ✨ Suggestions and scene cuts of a hidden video go; a renamed one's follow it.
        runCatching { app.videobrowser.player.suggest.SuggestStep.start(this) }
        // 🖥 The ids PCs knew a video by before it was renamed, for the check of their saved videos (ROADMAP-5 §9.3).
        runCatching { app.videobrowser.player.desk.PastNames.start(this) }
        // 🛩 What is known of a hidden video's copies goes to the private side. (Never without this while CopiesTask runs.)
        runCatching { app.videobrowser.player.dedupe.CopiesStep.start(this) }
        // 🛩 Where a hidden drone video was flown goes to the private side; a renamed one's follows it.
        runCatching { app.videobrowser.player.drone.FlightStore.start(this) }
        // 🖼 What a copy of a map file that was cut short left behind goes: it may be GBs.
        runCatching { app.videobrowser.player.map.MapBackground.tidy(this) }
        // 🔑 Private backups on the PC keep the vault key that opens them (ROADMAP-5 §16, decision 2).
        app.videobrowser.player.pcvault.KeyDependents.register(app.videobrowser.player.backup.BackupIndex.keyDependents)
        // 🖥 For the desk server's routes that need a context, before anything starts a server.
        app.videobrowser.player.desk.DeskRoutes.appContext = this
        // 🌙 The night jobs scheduled while a night task is listed, cancelled otherwise (ROADMAP-5 §1.6).
        runCatching { app.videobrowser.player.jobs.NightRunner.apply(this) }
        // 🔎 Looking through new videos while charging: scheduled or not, as the setting says (also after a restore).
        runCatching { app.videobrowser.player.catalog.AutoScan.apply(this) }
        app.videobrowser.player.ui.SideBySide.apply(this)
        // 🗂 Shared-folder videos in the library and clips play through a link on this phone: ready before they're asked for.
        app.videobrowser.player.net.Shares.startIfUsed(this)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        // 🧩 A video hidden or deleted: the home-screen widget never goes on showing it.
        Privacy.lockHook = { app.videobrowser.player.ui.LibraryPanel.forgetPrivate() }
        app.videobrowser.player.data.Store.relocateHook = { from, to, private ->
            // Each on its own: one that fails never keeps the others from following the video.
            runCatching { app.videobrowser.player.player.PlayQueue.relocate(from, to, private) }
            runCatching { app.videobrowser.player.player.MainBatch.relocate(from, to) }
            runCatching { app.videobrowser.player.edits.Exports.relocate(from, to, private) }
            // 🔎 What was found in it, and its 👍 / 👎, follow it under its new name.
            runCatching { app.videobrowser.player.catalog.Catalog.relocate(this, from.key, to.key) }
            runCatching { app.videobrowser.player.catalog.Taste.relocate(from, to) }
            // 🔒 Moved into (or within) the private area: what was kept for it follows it there.
            runCatching { app.videobrowser.player.data.PrivacyShift.relocated(from.key, to.key) }
        }
        // 🗑 A private video deleted: its 👍 / 👎 go with it, so they never count as an ordinary video's.
        app.videobrowser.player.data.Store.forgetHook = { keys -> app.videobrowser.player.catalog.Taste.forgotten(keys) }
        app.videobrowser.player.data.Store.privacyHook = {
            app.videobrowser.player.ui.ContinueWidget.update(this)
            app.videobrowser.player.ui.Shortcuts.update(this)
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { Privacy.lock(app.videobrowser.player.data.LockCause.SCREEN_OFF) }
    }
}
