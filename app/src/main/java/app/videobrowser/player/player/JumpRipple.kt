package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * ⏩ What a double-tap on a side of the video shows, as popular players do: that side shaded in an
 * arc from its edge, a ring spreading from the finger, three arrows lighting one after another and
 * the running total ("+30 s"). Each further tap starts the ring again and updates the total; it
 * fades out a moment after the last. Drawn only: it never takes a touch.
 */
@SuppressLint("ViewConstructor")
class JumpRipple(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(4 * density, 0f, 0f, Color.argb(160, 0, 0, 0))
    }
    private val arc = Path()
    private val oval = RectF()

    private var side = 0
    private var tapX = 0f
    private var tapY = 0f
    private var tappedAt = 0L
    private var shownAt = 0L

    /** What it says now ("+30 s"), or null when nothing shows. */
    var text: String? = null
        private set

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** A tap on [side] (−1 the left, 1 the right) at [x], [y] in this view: [total] is the jump so far. */
    fun tapped(side: Int, x: Float, y: Float, total: String) {
        val now = SystemClock.uptimeMillis()
        if (text == null || this.side != side) shownAt = now
        this.side = side
        tapX = x; tapY = y
        tappedAt = now
        text = total
        contentDescription = total
        visibility = VISIBLE
        postInvalidateOnAnimation()
        // Gone once faded, even if it isn't drawn meanwhile (the tile out of sight).
        removeCallbacks(gone)
        postDelayed(gone, RippleMath.HOLD_MS + RippleMath.FADE_MS)
    }

    private val gone = Runnable { hide() }

    /** Gone at once (another video opened, say). */
    fun hide() {
        removeCallbacks(gone)
        text = null
        visibility = GONE
    }

    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        val t = text ?: return
        val now = SystemClock.uptimeMillis()
        val sinceTap = now - tappedAt
        val fade = RippleMath.fade(sinceTap)
        if (fade <= 0f) { hide(); return }
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // The shaded arc: from the edge to a little under half the width, bulging toward the middle.
        val reach = RippleMath.reach(w)
        arc.reset()
        if (side < 0) {
            oval.set(-reach, -h * 0.25f, reach, h * 1.25f)
        } else {
            oval.set(w - reach, -h * 0.25f, w + reach, h * 1.25f)
        }
        arc.addOval(oval, Path.Direction.CW)
        canvas.save()
        canvas.clipRect(if (side < 0) 0f else w - reach, 0f, if (side < 0) reach else w, h)
        shade.alpha = (RippleMath.SHADE_ALPHA * fade).toInt()
        canvas.drawPath(arc, shade)

        // The ring from the finger, spreading and fading within the arc.
        val grow = RippleMath.grow(sinceTap)
        if (grow < 1f) {
            ring.alpha = (RippleMath.RING_ALPHA * (1f - grow) * fade).toInt()
            canvas.drawCircle(tapX, tapY, max(reach, h) * 0.6f * grow, ring)
        }
        canvas.restore()

        // Three arrows lighting in turn, and the total under them, in the middle of the arc.
        val cx = if (side < 0) reach * 0.45f else w - reach * 0.45f
        val cy = h / 2f
        val size = min(22f * density, h / 8f)
        words.textSize = size
        val lit = RippleMath.litArrow(now - shownAt)
        for (i in 0..2) {
            // The arrow nearest the edge lights first when jumping back; the one nearest the middle first going ahead.
            val k = if (side < 0) 2 - i else i
            words.alpha = ((if (k == lit) 255 else 110) * fade).toInt()
            canvas.drawText(if (side < 0) "◀" else "▶", cx + (i - 1) * size * 0.95f, cy - size * 0.2f, words)
        }
        words.alpha = (255 * fade).toInt()
        words.textSize = size * 0.8f
        canvas.drawText(t, cx, cy + size * 1.1f, words)
        postInvalidateOnAnimation()
    }
}

/** ⏩ The ripple's timing and size, plain to test. */
object RippleMath {
    /** It stays fully shown this long after the last tap, then fades over [FADE_MS]. */
    const val HOLD_MS = 550L
    const val FADE_MS = 250L

    /** The ring spreads over this long. */
    const val GROW_MS = 450L

    /** Each arrow lights for this long, in turn. */
    const val ARROW_MS = 160L

    const val SHADE_ALPHA = 46
    const val RING_ALPHA = 70

    /** How much shows, 1 to 0, [sinceTapMs] after the last tap. */
    fun fade(sinceTapMs: Long): Float = when {
        sinceTapMs <= HOLD_MS -> 1f
        sinceTapMs >= HOLD_MS + FADE_MS -> 0f
        else -> 1f - (sinceTapMs - HOLD_MS).toFloat() / FADE_MS
    }

    /** How far the ring has spread, 0 to 1. */
    fun grow(sinceTapMs: Long): Float = (sinceTapMs.toFloat() / GROW_MS).coerceIn(0f, 1f)

    /** How wide the shaded arc is for a view [width] wide: 40 % of it. */
    fun reach(width: Float): Float = width * 0.4f

    /** Which arrow is lit (0, 1, 2) [sinceShownMs] after the ripple appeared. */
    fun litArrow(sinceShownMs: Long): Int = ((sinceShownMs / ARROW_MS) % 3).toInt()
}
