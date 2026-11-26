package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.view.Gravity
import android.widget.LinearLayout
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * 👆 Gesture practice: a card over the practice video that asks for one gesture at a time
 * ([PracticePlan]) and ticks it off when it's done on the video.
 */
@SuppressLint("ViewConstructor")
class Practice(private val activity: PlayerActivity, private val tile: VideoTile, private val onEnd: () -> Unit) : LinearLayout(activity) {
    val steps = PracticePlan.steps(
        Prefs.skipBackSecs, Prefs.skipFwdSecs, Prefs.swipeSeek, Prefs.swipeVolume, Prefs.swipeBrightness,
        Prefs.holdSpeed, Prefs.middleDoubleTap == "zoom",
    )
    var index = 0
        private set
    val finished get() = index >= steps.size
    private val count = activity.text("", 12f, R.color.muted)
    private val label = activity.text("", 16f, R.color.text, bold = true)
    private val skip = activity.pill("Skip this one") { advance() }.named("practice:skip")
    private val end = activity.pill("End practice") { onEnd() }.named("practice:end")
    private val next = Runnable { index++; paint() }

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.panel_bg)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        isClickable = true
        addView(count, lp(MATCH, WRAP))
        addView(label, lp(MATCH, WRAP))
        addView(LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            addView(skip, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(end, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        named("practice")
        tile.onGesture = { g -> onGesture(g) }
        paint()
    }

    /** What it's asking for now (for tests). */
    fun asking(): Gesture? = steps.getOrNull(index)?.gesture
    fun text(): String = label.text.toString()

    private fun onGesture(g: Gesture) {
        if (finished || g != steps[index].gesture || label.text.startsWith("✓")) return
        // A moment to see the tick, then the next one.
        label.text = "✓ That's it."
        removeCallbacks(next)
        postDelayed(next, 900)
    }

    private fun advance() {
        removeCallbacks(next)
        index++
        paint()
    }

    private fun paint() {
        if (finished) {
            count.text = "👆 Gesture practice"
            label.text = "✓ That's all of them. ⋯ on a video has everything else, and ⚙ Settings → Gestures changes any of these."
            skip.visibility = GONE
            end.text = "Done"
            return
        }
        count.text = "👆 Gesture practice · ${index + 1} of ${steps.size}"
        label.text = steps[index].text
    }

    fun release() {
        removeCallbacks(next)
        tile.onGesture = null
    }
}
