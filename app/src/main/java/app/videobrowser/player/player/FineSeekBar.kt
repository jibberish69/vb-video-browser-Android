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
