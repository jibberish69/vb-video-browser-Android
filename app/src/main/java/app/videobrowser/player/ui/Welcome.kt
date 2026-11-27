package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.videobrowser.player.R
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import kotlin.math.abs

/** 🎓 Starting the tutorials from anywhere. */
object Tutorials {
    /** 👆 Opens the practice video with the gesture practice over it. */
    fun practice(activity: Activity) {
        Walkthroughs.stop(activity)
        // (Not a reason for a player underneath to go into picture-in-picture.)
        activity.startActivity(PlayerActivity.practiceIntent(activity).addFlags(android.content.Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }
}

/** 👋 The welcome cards shown the first time VB Player opens (and from ❓ Help): swipe through, or skip. */
object Welcome {
    /** [art]: a few big symbols, or "gestures" for the drawing of where to touch. */
    class Card(val art: String, val title: String, val text: String)

    val cards = listOf(
        Card("🎞", "Welcome to VB Player", "Your phone's videos, up to 12 playing at once. Tap a video to play it. Long-press one to pick several. Videos, Clips and Edits are the tabs along the bottom."),
        Card("gestures", "Touch the video", "Tap to pause. Double-tap a side to jump. Swipe sideways to move, up and down for brightness (left half) and volume (right half). Pinch to zoom, hold to play fast."),
        Card("✂ 🎬", "Clips and edits", "✂ marks the best part of a video as a clip: loop it, save it, or fill the clip wall with your clips. 🎬 cuts the boring parts out, and can save the result as a new video."),
        Card("🔒", "Private area", "Hide videos behind a PIN or your fingerprint: long-press a video, then 🔒 Hide. It moves out of the gallery into VB Player's vault, where other apps can't see it, and shows only in 🔒 Private."),
        Card("💡 ❓", "Help when you want it", "Tap ? on any screen to see what its buttons do. ❓ Help (under ⋮) has a page for every topic, the gesture practice, and step-by-step “Show me how” walkthroughs."),
    )

    /** Shows the cards; [onDone] when they're closed (finished, skipped, or Back). */
    fun show(activity: Activity, onDone: () -> Unit = {}): Dialog {
        val dialog = Dialog(activity, R.style.Theme_VBPlayer)
        var i = 0
        val art = FrameLayout(activity)
        val title = activity.text("", 22f, R.color.text, bold = true).apply { gravity = Gravity.CENTER }
        val body = activity.text("", 16f, R.color.text).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f) }
        val dots = activity.text("", 14f, R.color.muted).apply { gravity = Gravity.CENTER }
        lateinit var paint: () -> Unit
        val back = activity.pill("Back") { if (i > 0) { i--; paint() } }.named("welcome:back")
        val next = activity.pill("Next", primary = true) { if (i < cards.lastIndex) { i++; paint() } else dialog.dismiss() }.named("welcome:next")
        val practice = activity.pill("👆 Practice the gestures") { dialog.dismiss(); Tutorials.practice(activity) }.named("welcome:practice")
        val skip = activity.pill("Skip") { dialog.dismiss() }.named("welcome:skip")
        paint = {
            val c = cards[i]
            art.removeAllViews()
            if (c.art == "gestures") art.addView(GestureMap(activity), FrameLayout.LayoutParams(activity.dp(300), activity.dp(210), Gravity.CENTER))
            else art.addView(activity.text(c.art, 64f).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
            title.text = c.title
            body.text = c.text
            dots.text = cards.indices.joinToString(" ") { if (it == i) "●" else "○" }
            back.visibility = if (i > 0) View.VISIBLE else View.INVISIBLE
            next.text = if (i == cards.lastIndex) "Start" else "Next"
            practice.visibility = if (i == cards.lastIndex) View.VISIBLE else View.GONE
            skip.visibility = if (i == cards.lastIndex) View.INVISIBLE else View.VISIBLE
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(activity.color(R.color.bg))
            setPadding(dp(24), dp(16), dp(24), dp(20))
            addView(LinearLayout(activity).apply { gravity = Gravity.END; addView(skip) }, lp(MATCH, WRAP))
            addView(art, lp(MATCH, 0, 1.1f))
            addView(title, lp(MATCH, WRAP))
            addView(body, lp(MATCH, 0, 1f).apply { topMargin = dp(12) })
            addView(practice, lp(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(8) })
            addView(dots, lp(MATCH, WRAP).apply { bottomMargin = dp(10) })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(back, lp(WRAP, WRAP))
                addView(View(activity), lp(0, 1, 1f))
                addView(next, lp(WRAP, WRAP))
            }, lp(MATCH, WRAP))
            named("welcome")
        }
        // Swiping sideways turns the cards too.
        val swipes = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) < abs(vy) * 1.5f || abs(vx) < 300f) return false
                if (vx < 0 && i < cards.lastIndex) { i++; paint() } else if (vx > 0 && i > 0) { i--; paint() }
                return true
            }
        })
        @SuppressLint("ClickableViewAccessibility")
        fun listen() = root.setOnTouchListener { _, e -> swipes.onTouchEvent(e) }
        listen()
        paint()
        dialog.setContentView(root)
        dialog.setOnDismissListener { onDone() }
        dialog.show()
        return dialog
    }

    /** A drawing of a video and where to touch it: the three thirds for taps, the halves for swipes. */
    private class GestureMap(context: Context) : View(context) {
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); color = context.color(R.color.muted) }
        private val dash = Paint(line).apply { strokeWidth = dp(1).toFloat(); pathEffect = DashPathEffect(floatArrayOf(dp(5).toFloat(), dp(5).toFloat()), 0f) }
        private val fill = Paint().apply { color = context.color(R.color.surface) }
        private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = dp(22).toFloat(); color = context.color(R.color.text) }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = dp(11).toFloat(); color = context.color(R.color.text) }
        private val box = RectF()

        init { contentDescription = "Double-tap the left third to jump back and the right third to jump ahead; tap the middle to pause. Swipe up and down on the left for brightness, on the right for volume, and sideways to move." }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val pad = dp(2).toFloat(); val r = dp(14).toFloat()
            box.set(pad, pad, w - pad, h - pad)
            c.drawRoundRect(box, r, r, fill)
            c.drawRoundRect(box, r, r, line)
            c.drawLine(w / 3, pad, w / 3, h * 0.48f, dash)
            c.drawLine(w * 2 / 3, pad, w * 2 / 3, h * 0.48f, dash)
            c.drawLine(pad, h * 0.48f, w - pad, h * 0.48f, dash)
            c.drawLine(w / 2, h * 0.48f, w / 2, h * 0.86f, dash)
            fun put(x: Float, y: Float, glyph: String, vararg words: String) {
                c.drawText(glyph, x, y, big)
                words.forEachIndexed { n, s -> c.drawText(s, x, y + dp(15) + n * dp(13), small) }
            }
            put(w / 6, h * 0.20f, "⏪", "double-tap:", "jump back")
            put(w / 2, h * 0.20f, "⏯", "tap:", "pause, play")
            put(w * 5 / 6, h * 0.20f, "⏩", "double-tap:", "jump ahead")
            put(w / 4, h * 0.66f, "☀ ↕", "swipe up, down:", "brightness")
            put(w * 3 / 4, h * 0.66f, "🔊 ↕", "swipe up, down:", "volume")
            c.drawText("↔ swipe sideways: move back or ahead", w / 2, h - dp(8), small)
        }
    }
}
