package app.videobrowser.player.ui

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * ▤ A video's saved clips to choose from: one to start the clips playlist at (it then goes round
 * them all), all of them from the first, or the whole video.
 */
object ClipChooser {
    /** The clips it lists, in time order: the ones that are on. */
    fun clipsOf(video: VideoRef): List<Clip> = Store.clips(video.key).filter { it.on }.sortedBy { it.start }

    fun show(context: Context, video: VideoRef, onWhole: (() -> Unit)?, onClip: (Clip) -> Unit): AlertDialog? {
        val clips = clipsOf(video)
        if (clips.isEmpty()) return null
        lateinit var dialog: AlertDialog
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(8))
        }
        fun row(text: String, name: String, act: () -> Unit) {
            list.addView(context.text(text, 15f, R.color.text).apply {
                setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                gravity = Gravity.CENTER_VERTICAL
                val tv = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                isClickable = true
                setOnClickListener { dialog.dismiss(); act() }
                named(name)
            }, lp(MATCH, WRAP))
        }
        row("🔁 All ${clips.size} clips, round and round", "chooser:all") { onClip(clips.first()) }
        clips.forEachIndexed { i, c ->
            row(
                "▶ ${i + 1}.  " + (if (c.name.isNotBlank()) "${c.name} · " else "") + "${Format.precise(c.start)}–${Format.precise(c.end)} · " +
                    String.format(java.util.Locale.US, "%.1f s", c.length / 1000.0) +
                    (if (c.rating > 0) "  " + Format.stars(c.rating) else ""),
                "chooser:clip$i",
            ) { onClip(c) }
        }
        if (onWhole != null) row("🎞 The whole video", "chooser:whole") { onWhole() }
        dialog = AlertDialog.Builder(context)
            .setTitle("✂ ${video.name.substringBeforeLast('.')}: play from…")
            .setView(ScrollView(context).apply { addView(list) })
            .setNegativeButton("Cancel", null)
            .show()
        return dialog
    }
}
