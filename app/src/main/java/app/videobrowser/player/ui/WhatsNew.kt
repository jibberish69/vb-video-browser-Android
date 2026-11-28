package app.videobrowser.player.ui

import android.app.Activity
import android.os.Build
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/** ✨ Once after each update: what's new, in a few lines. Never again for that version. */
object WhatsNew {
    class Line(val glyph: String, val text: String)

    /** What this version adds. */
    val lines = listOf(
        Line("📴", "Quick lock: turn the phone face down while the private area shows and it locks and goes to the home screen (or shake it: ⚙ Settings → Private area)."),
        Line("🎭", "Decoy PIN: a second PIN that opens the private area looking empty, for when someone makes you open it (⚙ Settings → Private area)."),
        Line("💾", "Private storage (🔒 Private → ⋮): how much room it takes, the biggest videos, and the same video kept twice, to delete the extra copies."),
        Line("🧱", "2.9.1: on the clip wall, deleting the only video its clips come from now closes its tiles, instead of leaving them on the deleted video."),
    )

    fun versionCode(activity: Activity): Long = runCatching {
        val p = activity.packageManager.getPackageInfo(activity.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    }.getOrDefault(0)

    fun versionName(activity: Activity): String =
        runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull() ?: ""

    /** Shows it if this version's hasn't been shown; [showMe]: the screen's tips, if asked for. */
    fun showOnce(activity: Activity, showMe: () -> Unit): AlertDialog? {
        val now = versionCode(activity)
        if (Prefs.seenVersion >= now) return null
        Prefs.seenVersion = now
        return show(activity, showMe)
    }

    fun show(activity: Activity, showMe: () -> Unit): AlertDialog {
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(22), activity.dp(8), activity.dp(22), 0)
            for (l in lines) addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                addView(activity.text(l.glyph, 20f).apply { setPadding(0, 0, activity.dp(12), 0) }, lp(activity.dp(40), WRAP))
                addView(activity.text(l.text, 15f, R.color.text).apply { setLineSpacing(0f, 1.15f) }, lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP).apply { bottomMargin = activity.dp(14) })
            named("whatsnew")
        }
        return AlertDialog.Builder(activity)
            .setTitle("✨ New in VB Player ${versionName(activity)}")
            .setView(ScrollView(activity).apply { addView(list) })
            .setPositiveButton("Got it", null)
            .setNeutralButton("Show me the buttons") { _, _ -> showMe() }
            .show()
    }
}
