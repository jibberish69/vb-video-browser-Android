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
        Line("🔎", "Player ⋯ → 🔎 Find the action and close-ups: VB Player looks through the video on this phone, then ✂ keeps just the action (breaks taken out) or 🏷 saves the close-ups as clips."),
        Line("📡", "Library ⋯ → 📡 Network videos: play videos from a NAS, Plex, Jellyfin or a PC's shared folder on the same Wi-Fi, without copying them. Clips and the wall work as usual."),
        Line("👉", "Clip wall: swipe a tile sideways to skip its clip. ⋯ → 📌 Pin keeps a tile on its clip while the rest move on, and ⋯ → 🏷 Show a category or playlist switches what the wall plays without leaving it."),
        Line("▦", "A playlist's wall remembers how many tiles it had and starts with that many next time."),
        Line("🏷", "Clips → 🏷 Sort clips: the clips without a category play one at a time with a big button for each category. One tap sorts it and the next one plays; ⏭ skips, ↩ takes the last one back."),
        Line("✂", "In the player, right after ✂ saving a clip, the quick categories appear under the clip tools: one tap puts one on the clip just saved."),
        Line("🎯", "Experimental: ⋯ → 🎯 Auto-frame makes the picture fill the tile and follow faces and movement, handy for upright videos in a wide tile. Pinch to take over."),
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
