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
        Line("🔎", "Looks through new videos on its own: ⚙ Settings → Clips → Look through new videos while charging. While the phone charges, new videos are looked through for the action and close-ups a few at a time, so they're ready to skip, keep or clip. One you start by hand always goes first."),
        Line("💬", "Follow clip captions: open a timeline clip's actions, then Captions for this clip. Captions travel with that scene through cuts, speed changes, reordering and every repeat."),
        Line("⏱", "Caption overview separates Fixed on timeline from Follow clip. Convert either way with an explicit occurrence choice, or keep your existing fixed captions as they are."),
        Line("✂", "Trimming keeps a caption's original source interval. Extend the trim to reveal it again. Split scenes share their caption until you edit one child independently."),
        Line("↶", "Caption edits and conversions use the timeline's Undo and Redo. Cancel and unchanged saves leave the edit untouched."),
        Line("▶", "Timeline preview and MP4 export share the same caption timing, including scene blends. Source preview is labeled separately. The overview warns when text exceeds the four-line display."),
        Line("⬇", "Queued timeline exports keep the cuts, captions, framing and speed accepted when queued. Later edits affect your next export. Private sources still require access."),
        Line("💾", "Unsupported or damaged caption data is rejected before it can replace saved work. A failed initial load pauses automatic saves and shows a recovery message."),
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
