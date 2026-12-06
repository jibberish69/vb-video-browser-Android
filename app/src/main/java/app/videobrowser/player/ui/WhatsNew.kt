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
        Line("🧠", "Learns what you skip: in videos looked through with 🔎, VB Player notes which kinds of scene you jump over and how you rate clips. ⚙ Settings → Clips → What you usually skip shows what it learned, lets you decide for each kind, and can skip those scenes as videos play."),
        Line("⏭", "Play the next video: ⚙ Settings → Playback → When a video or clip ends. A video you open from the library is followed by the one after it there, after a 5-second Up next countdown with Play now and Cancel."),
        Line("🆕", "NEW on videos added to the phone in the last 7 days that you haven't opened yet. Turn it off in ⚙ Settings → Library."),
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
