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
        Line("✂", "Tap ✂ N on a video in the library to pick which of its clips to play. A clip's ⋯ → Edit this clip: cut parts out, keep only a part, split off smaller clips, or save it as its own file."),
        Line("▤", "Clip tools: a Saved clips tab lists every clip with its own timeline of pictures; drag A and B to fine-tune each one."),
        Line("➕", "＋ picks several videos at once (long-press in the list), on a clip wall too; with several videos, ⋯ starts with adding."),
        Line("📷", "⚙ Settings → Private area can allow screenshots there."),
        Line("🎬", "Edits start with trimming: drag the handles on the strip to where the new video starts and ends, then ⬇ Save as a video, right in the edit tools."),
        Line("⬇", "Saving a video file works on Android 15 and later (it closed VB Player). A saved clip's ⋯ can save just that clip as a file."),
        Line("🔐", "Private videos open in Astra VB Player or Clip Cutter, and nowhere else: in 🔒 Private, ⋯ → Open in. Clips cut there come back into 🔒 Private, never the gallery."),
        Line("▦", "Up to 12 videos at once (long-press to pick, or ＋ in the player), in a grid that gives each the most room."),
        Line("⬇", "Save looped clips as one new video file: in the clip tools, ⋯ while clips loop, or the Clips tab."),
        Line("🔒", "Pick videos with a long-press, then 🔒 Hide right on the bar (🔓 Unhide in the private area)."),
        Line("🎞", "Clip tools: a strip of the video's pictures with A and B handles to drag."),
        Line("💡", "Tips no longer pop up by themselves. Tap ? on a screen to see what its buttons do, or turn tips on in ⚙ Settings → Help and tips."),
        Line("⚙", "A newer video engine (Media3 1.9) with many playback fixes."),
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
