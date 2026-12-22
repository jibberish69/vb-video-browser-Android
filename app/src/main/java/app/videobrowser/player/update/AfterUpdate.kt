package app.videobrowser.player.update

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.ui.UpdateActivity
import java.lang.ref.WeakReference

/**
 * ⬆ The first start after an update made through VB Player: a reminder, once, to turn Auto Blocker
 * back on. Also takes away an APK copy the update left behind (Android ends the app as it replaces it).
 */
object AfterUpdate {
    const val TEXT = "Update installed. Turn Auto Blocker back on: ${UpdateInstaller.AUTO_BLOCKER_PATH}"

    enum class Do { NOTHING, REMIND, FORGET }

    /**
     * [now]: the version running. [alive]: Android still has the install going. [samsung]: only those
     * phones have an Auto Blocker; elsewhere the record just goes.
     */
    fun decide(record: UpdateState.Record?, now: Long, alive: Boolean, samsung: Boolean): Do = when {
        record == null -> Do.NOTHING
        now > record.from -> if (samsung) Do.REMIND else Do.FORGET
        alive -> Do.NOTHING
        // It ended without updating: a later update made some other way never brings the reminder.
        else -> Do.FORGET
    }

    private var showing: WeakReference<Activity>? = null

    /** From the first screen's onResume, every time: it does nothing unless there's something to do. */
    fun check(activity: Activity): AlertDialog? {
        if (activity.isFinishing || showing?.get() === activity) return null
        if (!UpdateActivity.open) ApkCheck.clean(activity)
        val state = UpdateState(activity)
        val record = state.record ?: return null
        val now = runCatching { ApkCheck.installed(activity).versionCode }.getOrNull() ?: return null
        return when (decide(record, now, UpdateInstaller.alive(activity, record.session), UpdateInstaller.isSamsung())) {
            Do.NOTHING -> null
            Do.FORGET -> { state.clear(); null }
            Do.REMIND -> remind(activity, state)
        }
    }

    private fun remind(activity: Activity, state: UpdateState): AlertDialog {
        // Answered (a button, or Back): never again. A screen made anew under it, as when turned, shows it still.
        fun answered() { state.clear(); showing = null }
        val d = AlertDialog.Builder(activity).setTitle("⬆ Updated")
            .setMessage(TEXT)
            .setPositiveButton("Open security settings") { _, _ -> answered(); UpdateInstaller.openSecuritySettings(activity) }
            .setNegativeButton("OK") { _, _ -> answered() }
            .setOnCancelListener { answered() }
            .create()
        d.setCanceledOnTouchOutside(false)
        PrivacyDialogs.protect(d, activity)
        d.show()
        showing = WeakReference(activity)
        return d
    }
}
