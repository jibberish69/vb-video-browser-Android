package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.widget.SeekBar
import kotlin.math.roundToInt

/**
 * 🎯 The seek bar, with fine scrubbing: drag up off the bar and the time moves slower (half, a
 * quarter, a tenth as fast), for finding the exact moment. Once a drag has gone fine it stays
 * relative to the finger, so coming back down never makes it jump.
 */
@SuppressLint("AppCompatCustomView")
class FineSeekBar(context: Context) : SeekBar(context) {
    /** How much of the finger's movement moves the time now (1: all of it). */
    var fineness = 1f
        private set
    /** Told when the fineness changes during a drag. */
    var onFineness: ((Float) -> Unit)? = null

    /** 📍 Where the video's marks are, as shares of the bar (0..1): drawn as small ticks. */
    var marks: FloatArray = FloatArray(0)
        set(v) { if (!field.contentEquals(v)) { field = v; invalidate() } }
    private val markPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD54F.toInt() }

    /** 🔎 Where the scene catalog found the action and close-ups: (from, to, colour), as shares of the bar, drawn as a band under it. */
    var spans: List<Triple<Float, Float, Int>> = emptyList()
        set(v) { if (field != v) { field = v; invalidate() } }
    private val spanPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        if (marks.isEmpty() && spans.isEmpty()) return
        val d = resources.displayMetrics.density
        val track = (width - paddingLeft - paddingRight).toFloat()
        val cy = height / 2f
        for ((a, b, colour) in spans) {
            spanPaint.color = colour
            canvas.drawRoundRect(paddingLeft + track * a, cy + 5 * d, paddingLeft + track * b, cy + 8 * d, 1.5f * d, 1.5f * d, spanPaint)
        }
        for (m in marks) {
            val x = paddingLeft + track * m
            canvas.drawRoundRect(x - 1.5f * d, cy - 6 * d, x + 1.5f * d, cy + 6 * d, 1.5f * d, 1.5f * d, markPaint)
        }
    }

    private var relative = false
    private var lastX = 0f
    private var exact = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                relative = false
                setFine(1f)
                lastX = e.x
                val r = super.onTouchEvent(e)
                exact = progress.toFloat()
                return r
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val above = -e.y / resources.displayMetrics.density
                val f = ScrubMath.fineness(above)
                if (f < 1f) relative = true
                if (!relative) {
                    lastX = e.x
                    val r = super.onTouchEvent(e)
                    exact = progress.toFloat()
                    return r
                }
                setFine(f)
                val track = (width - paddingLeft - paddingRight).coerceAtLeast(1)
                exact = (exact + (e.x - lastX) / track * max * f).coerceIn(0f, max.toFloat())
                lastX = e.x
                // The bar itself is told where the time is now, as if the finger were there.
                val x = paddingLeft + track * exact / max
                val moved = MotionEvent.obtain(e).apply { setLocation(x, height / 2f) }
                val r = super.onTouchEvent(moved)
                moved.recycle()
                if (e.actionMasked == MotionEvent.ACTION_UP) { relative = false; setFine(1f) }
                return r
            }
        }
        return super.onTouchEvent(e)
    }

    private fun setFine(f: Float) {
        if (f != fineness) { fineness = f; onFineness?.invoke(f) }
    }

    /** For tests: the progress a drag has reached, to the fraction. */
    fun exactProgress(): Int = exact.roundToInt()
}
