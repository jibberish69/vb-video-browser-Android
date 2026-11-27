package app.videobrowser.player.clips

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import app.videobrowser.player.R
import app.videobrowser.player.player.TrimMath
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import java.util.concurrent.Executors

/**
 * 🎞 A strip of the video's pictures with the clip's A and B as handles to drag, the place playing
 * now, and the clips already saved underneath. A touch on the strip away from the handles goes
 * there. 🔍 [zoomTo] shows a part of the video close up, for fine changes.
 * The pictures are made in the background, kept in memory only (never saved), and dropped when
 * the clip tools close.
 */
@SuppressLint("ViewConstructor")
class TrimBar(context: Context, private val listener: Listener, stripDp: Int = 52) : View(context) {
    interface Listener {
        /** A handle was dragged to [ms] (already kept in order); [done] when let go. */
        fun onMark(which: Char, ms: Long, done: Boolean)
        /** The strip was touched or dragged at [ms]; [done] when let go. */
        fun onScrub(ms: Long, done: Boolean)
    }

    var duration = 0L
        private set
    var a = -1L
        private set
    var b = -1L
        private set
    var playhead = 0L
        set(v) { if (field != v) { field = v; invalidate() } }
    private var clips: List<Pair<Long, Long>> = emptyList()
    private var windowStart = 0L
    private var windowEnd = 0L
    var zoomed = false
        private set

    private var uri: String? = null
    private var frames: Array<Bitmap?> = emptyArray()
    private var framesFor: String? = null
    private var generation = 0
    private val main = Handler(Looper.getMainLooper())

    private val stripH = dp(stripDp).toFloat()
    private val pad = dp(14).toFloat()
    private val handleW = dp(14).toFloat()
    private val reach = dp(26).toFloat()
    private val strip = RectF()
    private val src = Rect()
    private val dst = RectF()
    private val empty = Paint().apply { color = context.color(R.color.surface2) }
    private val dim = Paint().apply { color = 0xA6000000.toInt() }
    private val gold = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.color(R.color.gold) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.color(R.color.gold); style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeWidth = dp(2).toFloat() }
    private val savedMark = Paint().apply { color = context.color(R.color.accent) }
    private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt(); textAlign = Paint.Align.CENTER; textSize = dp(11).toFloat(); isFakeBoldText = true }

    private var dragging: Char? = null // 'A', 'B', 'S' (the strip)

    init {
        contentDescription = "Strip of the video's pictures: drag A and B to where the clip starts and ends"
        isClickable = true
    }

    /** The video shown; its pictures are made again when it (or the zoom) changes. */
    fun setVideo(uri: String?, durationMs: Long) {
        if (uri != this.uri || durationMs != duration) {
            this.uri = uri
            duration = durationMs
            if (!zoomed || windowEnd <= windowStart) { windowStart = 0; windowEnd = durationMs }
            reload()
        }
    }

    fun setMarks(a: Long, b: Long, saved: List<Pair<Long, Long>>) {
        this.a = a; this.b = b; clips = saved
        invalidate()
    }

    /** 🔍 Close up on [range] (or, with null, the whole video again). */
    fun zoomTo(range: LongRange?) {
        zoomed = range != null && range.last > range.first
        if (zoomed) { windowStart = range!!.first; windowEnd = range.last } else { windowStart = 0; windowEnd = duration }
        reload()
        invalidate()
    }

    fun window(): LongRange = windowStart..windowEnd

    /** For tests: how many pictures are made so far. */
    fun framesReady() = frames.count { it != null }

    /** The clip tools closed: the pictures go (they may be of a private video). */
    fun release() {
        generation++
        frames = emptyArray()
        framesFor = null
        uri = null
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (stripH + dp(14)).toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        placeStrip()
        reload()
    }

    /** Where the strip is in the view (touches need it before anything is drawn). */
    private fun placeStrip() = strip.set(pad, dp(2).toFloat(), width - pad, dp(2) + stripH)

    private fun slots(): Int {
        val w = width - 2 * pad
        if (w <= 0) return 0
        // Pictures about 16:9 at the strip's height.
        return (w / (stripH * 16 / 9)).toInt().coerceIn(4, 14)
    }

    private fun reload() {
        val u = uri ?: return
        val n = slots()
        if (n == 0 || windowEnd <= windowStart) return
        val key = "$u|$windowStart|$windowEnd|$n"
        if (key == framesFor) return
        framesFor = key
        val gen = ++generation
        frames = arrayOfNulls(n)
        invalidate()
        val start = windowStart; val end = windowEnd
        val w = (stripH * 16 / 9).toInt(); val h = stripH.toInt()
        val app = context.applicationContext
        worker.execute {
            val r = MediaMetadataRetriever()
            try {
                val p = Uri.parse(u)
                when (p.scheme) {
                    "file" -> r.setDataSource(p.path)
                    "http", "https" -> r.setDataSource(u, HashMap())
                    else -> r.setDataSource(app, p)
                }
                for (i in 0 until n) {
                    if (gen != generation) return@execute
                    val at = start + (end - start) * (2 * i + 1) / (2L * n)
                    val bmp = runCatching {
                        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
                        else r.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { small(it, w, h) }
                    }.getOrNull() ?: continue
                    main.post { if (gen == generation && i < frames.size) { frames[i] = bmp; invalidate() } }
                }
            } catch (_: Exception) {
                // No pictures (a link the phone can't read this way): the strip still works, plain.
            } finally {
                runCatching { r.release() }
            }
        }
    }

    private fun x(ms: Long) = TrimMath.xAt(ms, strip.left, strip.right, windowStart, windowEnd)

    override fun onDraw(c: Canvas) {
        placeStrip()
        val r = dp(6).toFloat()
        // The pictures, each cropped to its slot.
        val n = frames.size
        if (n == 0) c.drawRoundRect(strip, r, r, empty)
        for (i in 0 until n) {
            dst.set(strip.left + strip.width() * i / n, strip.top, strip.left + strip.width() * (i + 1) / n, strip.bottom)
            val bmp = frames[i]
            if (bmp == null || bmp.isRecycled) { c.drawRect(dst.left, dst.top, dst.right - 1, dst.bottom, empty); continue }
            val want = dst.width() / dst.height()
            val have = bmp.width.toFloat() / bmp.height
            if (have > want) { val cw = (bmp.height * want).toInt(); src.set((bmp.width - cw) / 2, 0, (bmp.width + cw) / 2, bmp.height) }
            else { val ch = (bmp.width / want).toInt(); src.set(0, (bmp.height - ch) / 2, bmp.width, (bmp.height + ch) / 2) }
            c.drawBitmap(bmp, src, dst, null)
        }
        // Outside the clip: darker.
        val xa = if (a >= 0) x(a) else null
        val xb = if (b >= 0) x(b) else null
        if (xa != null || xb != null) {
            val l = (xa ?: strip.left).coerceIn(strip.left, strip.right)
            val rr = (xb ?: strip.right).coerceIn(strip.left, strip.right)
            if (l > strip.left) c.drawRect(strip.left, strip.top, l, strip.bottom, dim)
            if (rr < strip.right) c.drawRect(rr, strip.top, strip.right, strip.bottom, dim)
            if (xa != null && xb != null && rr > l) c.drawRect(l, strip.top + 1, rr, strip.bottom - 1, border)
        }
        // Saved clips, under the strip.
        val y = strip.bottom + dp(4)
        for ((s, e) in clips) {
            val l = x(s).coerceIn(strip.left, strip.right); val rr = x(e).coerceIn(strip.left, strip.right)
            if (rr > l) c.drawRect(l, y, maxOf(rr, l + dp(2)), y + dp(4), savedMark)
        }
        // Playing now.
        if (duration > 0) {
            val xp = x(playhead)
            if (xp >= strip.left && xp <= strip.right) c.drawLine(xp, strip.top - dp(2), xp, strip.bottom + dp(2), head)
        }
        // The handles.
        fun handle(at: Float?, label: String) {
            at ?: return
            if (at < strip.left - 1 || at > strip.right + 1) return
            dst.set(at - handleW / 2, strip.top - dp(2), at + handleW / 2, strip.bottom + dp(2))
            c.drawRoundRect(dst, dp(4).toFloat(), dp(4).toFloat(), gold)
            c.drawText(label, at, dst.centerY() + letter.textSize / 3, letter)
        }
        handle(xa, "A")
        handle(xb, "B")
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (duration <= 0) return false
        val ms = TrimMath.msAt(e.x, strip.left, strip.right, windowStart, windowEnd)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = TrimMath.handleAt(e.x, if (a >= 0) x(a) else null, if (b >= 0) x(b) else null, reach) ?: 'S'
                move(ms, false)
            }
            MotionEvent.ACTION_MOVE -> move(ms, false)
            MotionEvent.ACTION_UP -> { move(ms, true); dragging = null; performClick() }
            MotionEvent.ACTION_CANCEL -> { move(ms, true); dragging = null }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun move(ms: Long, done: Boolean) {
        when (dragging) {
            'A' -> { a = TrimMath.clampA(ms, b, duration); listener.onMark('A', a, done) }
            'B' -> { b = TrimMath.clampB(ms, a, duration); listener.onMark('B', b, done) }
            'S' -> { playhead = ms; listener.onScrub(ms, done) }
        }
        invalidate()
    }

    companion object {
        /** Android 8.0 gives full-size pictures: shrunk to fit [w]×[h] (keeping its shape), and the big one let go. */
        internal fun small(full: Bitmap, w: Int, h: Int): Bitmap {
            val k = minOf(w.toFloat() / full.width, h.toFloat() / full.height, 1f)
            if (k >= 1f) return full
            val s = Bitmap.createScaledBitmap(full, maxOf(1, (full.width * k).toInt()), maxOf(1, (full.height * k).toInt()), true)
            if (s !== full) full.recycle()
            return s
        }

        /** One thread makes the pictures for whichever strip asks, newest request first in line. */
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-trim-frames").apply { isDaemon = true } }
    }
}
