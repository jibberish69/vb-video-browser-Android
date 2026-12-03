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
        Line("🔇", "Previews (timeline, jobs, trim and the timeline preview) start with the sound off: tap 🔇 to hear them. Clip cards keep their names in view, and a job preview plays each part at its own speed."),
        Line("▦", "New ▦ Wall tab: start the clip wall (shuffled, in order, how many at once, one category), and play any playlist as a wall of its clips, a grid side by side, or one after another."),
        Line("📱", "Clip wall and grid: two upright videos now share one place side by side, so there are no tall black boxes. A new upright one moves next to the one already there."),
        Line("🏷", "Clips: tap 🏷 on a clip for one-tap categories (bj, anal, missionary, doggy and more), saved as you tap. Add your own with ➕; ✎ Quick list edits the list."),
        Line("🧩", "Timeline: tap ▶ on a clip to watch it before adding it, and tap a timeline clip's picture to watch it. Drag the ═ bar (or tap ⤢) to see many more clips at once."),
        Line("⬇", "Jobs: ▶ Preview plays a waiting job's parts in turn before it's made (tap a part to watch just that one). On a finished one, ✂ Mark parts to remove opens it with A–B marking what goes; the marks stay with the video until you remove them."),
        Line("🗑", "A video deleted here and restored from the phone's gallery gets its clips, marks and history back, and 🔒 Lock the PC makes saved PC videos fetch new links."),
        Line("✂", "Timeline trim shows the video: the picture at A or B as you drag, nudges of a tenth or a whole second, and ▶ Play A–B."),
        Line("🔒", "Videos on your PC works with Video Browser's own private mode: enter the PC's PIN to see its videos, and 🔒 Lock the PC when you're done."),
        Line("↩", "Timeline now has Undo and Redo. History follows the current edit across a screen rotation and resets if another screen changes that edit."),
        Line("🧩", "Use a timeline clip's action button to set exact repeats, move it to a numbered position, split at a source time, adjust speed or sound, or append a copy."),
        Line("🎬", "Timeline's menu can save a named version, reverse clip order, clear the sequence, make every block play once, reset speeds, and mute or restore source audio."),
        Line("🔎", "My edits now searches names, source videos, titles and captions. Sort by name, recent changes or duration; filter loops, layers, multiple videos or custom zoom."),
        Line("☑", "Select saved edits to make copies, change their loop setting, delete edit definitions, or export separate MP4 files with one preset. Source files stay as they are."),
        Line("✂", "Clip tools → Selection tools: play A–B once, export it, save and advance, divide it into equal clips, move the range, or set its exact length."),
        Line("📍", "Lock selection length to move both handles together. Snap a mark to a bookmark or known scene, select between bookmarks, and undo or redo changes to A and B."),
        Line("⏱", "Typed clip times keep every millisecond. Saved-edit cards and their review sheet show output timing with speed and blended joins included. GIF timing remains separate."),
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
