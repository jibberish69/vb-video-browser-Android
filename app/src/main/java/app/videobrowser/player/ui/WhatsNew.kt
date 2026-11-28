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
        Line("🔒", "Hiding now takes a video out of the phone's gallery into VB Player's vault, so WhatsApp, Photos and the Files app can't see it. Its clips and history come along. 🔓 Unhide puts it back."),
        Line("⚠", "Videos you hid before are still in the gallery: open 🔒 Private and tap Move into the vault. Android asks once to allow removing them from the gallery."),
        Line("🗑", "In the vault, videos live only in VB Player: uninstalling it or clearing its storage deletes them."),
        Line("🛠", "Fixed: adding a second big video (or more) could close VB Player when the phone couldn't decode them all at once. Read-ahead now has a firm limit."),
        Line("🧩", "A 🧩 Timeline tab: tap your saved clips to line them up, drag to put them in any order, − / + for how many times each plays. Play it, or save it as a video."),
        Line("🔒", "Private mode: once the private area is open, every tab (Videos, Clips, Timeline, Edits, Jobs) works on it, without unlocking again. Lock is on the bar. Face unlock opens it without a Confirm tap."),
        Line("⬇", "A ⬇ Jobs tab: clips and edits being saved as video files, how far along, the ones waiting, and recent results. ⏹ Cancel any of them."),
        Line("🎞", "Each saved clip's timeline shows that clip's own frames, loads the ones on screen first, and follows the clip as you drag A or B."),
        Line("📷", "📷 Save this frame works in private videos: the picture stays private (🔒 Private → ⋮ → 📷 Pictures)."),
        Line("✏", "Rename videos (long-press → ⋯ → Rename, ✏ Rename in Info, or ⋯ in the player) and name clips (a clip's ⋯ → Rename). Clips and history stay with a renamed video."),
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
