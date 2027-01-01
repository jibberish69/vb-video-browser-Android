package app.videobrowser.player.clips

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.R
import app.videobrowser.player.player.TrimMath
import app.videobrowser.player.util.buzz
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp

/**
 * 🎞 A strip of the video's pictures with the clip's A and B as handles to drag, the place playing
 * now, and the clips already saved underneath. A touch on the strip away from the handles goes
 * there. 🔍 [zoomTo] shows a part of the video close up, for fine changes.
 * The pictures are made in the background, kept in memory only (never saved), and dropped when
 * the clip tools close. A strip on screen gets its pictures first; pictures already made (by this
 * strip before, or another of the same video) show at once. A short stretch gets its exact frames,
 * not the nearest key frame, so a clip's strip shows that clip.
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
    /** 🎬 Where the scenes change (ticks on the strip). */
    private var scenes: List<Long> = emptyList()
    private val sceneTick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6FFFFFF.toInt(); strokeWidth = dp(2).toFloat() }
    private var windowStart = 0L
    private var windowEnd = 0L
    var zoomed = false
        private set
    /** The owner moves both handles as one range, so the old opposite handle is not a limit. */
    var moveTogether = false

    private var uri: String? = null
    private var frames: Array<Bitmap?> = emptyArray()
    /** The video time of each picture slot. */
    private var frameTimes: LongArray = LongArray(0)
    private var framesFor: String? = null
    /** The video [frames] are pictures of. */
    private var framesUri: String? = null
    /** Pictures wanted while the strip was off screen: made once it scrolls into view. */
    private var pending = false
    @Volatile private var generation = 0
    private val scrolled = android.view.ViewTreeObserver.OnScrollChangedListener { if (pending) reload() }

    /** How dark the video outside the clip is, 0–255 (lighter on the saved clips' own strips). */
    var shade = 0xA6
        set(v) { field = v; dim.color = (v.coerceIn(0, 255) shl 24); invalidate() }

    /** A handle or the strip is being dragged now. */
    val isDragging: Boolean get() = dragging != null
    private val main = Handler(Looper.getMainLooper())

    private val stripH = dp(stripDp).toFloat()
    private val pad = dp(14).toFloat()
    private val handleW = dp(20).toFloat()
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

    /** 🎬 The scene changes found, shown as ticks across the top of the strip. */
    fun setScenes(cuts: List<Long>) { scenes = cuts; invalidate() }

    /** ✂ Stretches marked to be removed: shaded red on the strip. */
    private var removed: List<LongRange> = emptyList()
    private val removedPaint = Paint().apply { color = 0x99D32F2F.toInt() }
    fun setRemoved(r: List<LongRange>) { removed = r; invalidate() }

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

    /** This strip goes: its pictures stop being made. [forgetAll] drops the pictures kept. */
    fun release() {
        generation++
        frames = emptyArray()
        frameTimes = LongArray(0)
        framesFor = null
        framesUri = null
        pending = false
        uri = null
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(scrolled)
        if (pending) post { reload() }
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(scrolled)
        super.onDetachedFromWindow()
    }

    private val seen = Rect()
    private fun onScreen(): Boolean = isShown && width > 0 && getGlobalVisibleRect(seen) && seen.height() > 0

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
        // 🖥 Only on the PC: a plain strip (its pictures would each be read over the network).
        if (u.startsWith(app.videobrowser.player.data.VideoRef.STORED_SCHEME)) {
            generation++; frames = emptyArray(); framesFor = u; framesUri = u; invalidate()
            return
        }
        val n = slots()
        if (n == 0 || windowEnd <= windowStart) return
        val key = "$u|$windowStart|$windowEnd|$n"
        if (key == framesFor && !pending) return
        val start = windowStart; val end = windowEnd
        val w = (stripH * 16 / 9).toInt(); val h = stripH.toInt()
        // A short stretch: each slot its own frame (key frames may be seconds apart, which would repeat one picture).
        val exact = (end - start) / n < EXACT_BELOW_MS
        val times = LongArray(n) { i -> start + (end - start) * (2 * i + 1) / (2L * n) }
        if (key != framesFor) {
            // Kept ones at once; until the rest come, the nearest picture showing now stands in (no grey
            // gaps), but only one of this same video: another video's pictures never stand in.
            val old = if (framesUri == u) frames else emptyArray()
            val oldTimes = if (framesUri == u) frameTimes else LongArray(0)
            frames = Array(n) { i ->
                cache.get(frameKey(u, times[i], exact, w, h))
                    ?: oldTimes.indices.filter { old.getOrNull(it) != null }.minByOrNull { kotlin.math.abs(oldTimes[it] - times[i]) }?.let { old[it] }
            }
            frameTimes = times
            framesFor = key
            framesUri = u
            invalidate()
        }
        val missing = (0 until n).filter { cache.get(frameKey(u, times[it], exact, w, h)) == null }
        if (missing.isEmpty()) { pending = false; return }
        // Off screen (further down the list): made when it scrolls into view.
        if (!onScreen()) { pending = true; return }
        pending = false
        val gen = ++generation
        val app = context.applicationContext
        worker.execute {
            if (gen != generation) return@execute
            val r = MediaMetadataRetriever()
            try {
                MediaOpener.setSource(r, app, u)
                val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                for (i in missing) {
                    if (gen != generation) return@execute
                    val at = times[i]
                    val bmp = runCatching {
                        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(at * 1000, option, w, h)
                        else r.getFrameAtTime(at * 1000, option)?.let { small(it, w, h) }
                    }.getOrNull() ?: continue
                    cache.put(frameKey(u, at, exact, w, h), bmp)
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
        for (g in removed) {
            val l = x(g.first).coerceIn(strip.left, strip.right); val rr = x(g.last).coerceIn(strip.left, strip.right)
            if (rr > l) c.drawRect(l, strip.top, rr, strip.bottom, removedPaint)
        }
        // 🎬 Scene changes: a tick down from the top of the strip.
        for (t in scenes) {
            val xs = x(t)
            if (xs < strip.left || xs > strip.right) continue
            c.drawLine(xs, strip.top - dp(3), xs, strip.top + strip.height() * 0.4f, sceneTick)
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

    /** Holding a handle at an end of a close-up strip slides the strip along that way (−1, 0, 1). */
    private var edgeDir = 0
    private var panned = false
    private val pan = object : Runnable {
        override fun run() {
            if ((dragging != 'A' && dragging != 'B') || edgeDir == 0 || !zoomed) return
            val len = windowEnd - windowStart
            val step = maxOf(len / 40, 50L)
            val shift = if (edgeDir > 0) minOf(step, duration - windowEnd) else -minOf(step, windowStart)
            if (shift != 0L) {
                windowStart += shift; windowEnd += shift; panned = true
                move(if (edgeDir > 0) windowEnd else windowStart, false)
            }
            postDelayed(this, 40)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (duration <= 0) return false
        // A handle past an end of the strip keeps going; the strip itself (a tap or drag to seek) stays on it.
        val ms = if (dragging == 'A' || dragging == 'B') TrimMath.msAtOpen(e.x, strip.left, strip.right, windowStart, windowEnd, 0, duration)
        else TrimMath.msAt(e.x, strip.left, strip.right, windowStart, windowEnd)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = TrimMath.handleAt(e.x, if (a >= 0) x(a) else null, if (b >= 0) x(b) else null, reach) ?: 'S'
                panned = false
                move(TrimMath.msAt(e.x, strip.left, strip.right, windowStart, windowEnd), false)
            }
            MotionEvent.ACTION_MOVE -> {
                move(ms, false)
                val edge = dp(8)
                val dir = if (e.x >= strip.right - edge) 1 else if (e.x <= strip.left + edge) -1 else 0
                if (dir != edgeDir) { edgeDir = dir; removeCallbacks(pan); if (dir != 0) postDelayed(pan, 250) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                edgeDir = 0
                removeCallbacks(pan)
                move(ms, true)
                dragging = null
                // Slid along: the pictures for where it is now.
                if (panned) { panned = false; reload() }
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /** 🎬 The scene change a handle last snapped to (a buzz once on reaching it). */
    private var snappedTo = -1L

    /** A handle within a finger's wobble of a scene change goes right onto it, with a light buzz. */
    private fun snap(ms: Long): Long {
        if (scenes.isEmpty() || strip.width() <= 0) { snappedTo = -1; return ms }
        val within = ((windowEnd - windowStart) * dp(9) / strip.width()).toLong()
        val cut = scenes.minByOrNull { kotlin.math.abs(it - ms) }?.takeIf { kotlin.math.abs(it - ms) <= within }
        if (cut == null) { snappedTo = -1; return ms }
        if (cut != snappedTo) { snappedTo = cut; buzz() }
        return cut
    }

    private fun move(msRaw: Long, done: Boolean) {
        val ms = if (dragging == 'A' || dragging == 'B') snap(msRaw) else msRaw
        when (dragging) {
            'A' -> { a = if (moveTogether) ms.coerceIn(0, duration) else TrimMath.clampA(ms, b, duration); listener.onMark('A', a, done) }
            'B' -> { b = if (moveTogether) ms.coerceIn(0, duration) else TrimMath.clampB(ms, a, duration); listener.onMark('B', b, done) }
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

        /** Stretches shorter than this per picture get exact frames. */
        private const val EXACT_BELOW_MS = 4_000L

        /**
         * Two threads make the pictures for whichever strips ask, the newest request first: the
         * strip just scrolled to or just changed is the one being looked at.
         */
        private val worker = java.util.concurrent.ThreadPoolExecutor(
            2, 2, 30, java.util.concurrent.TimeUnit.SECONDS,
            object : java.util.concurrent.LinkedBlockingDeque<Runnable>() {
                override fun offer(e: Runnable): Boolean = offerFirst(e)
            },
        ) { r -> Thread(r, "vb-trim-frames").apply { isDaemon = true } }

        /** Pictures already made, shared by every strip (memory only). */
        private val cache = object : android.util.LruCache<String, Bitmap>(
            (Runtime.getRuntime().maxMemory() / 24).toInt().coerceIn(4 shl 20, 32 shl 20),
        ) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        private fun frameKey(uri: String, at: Long, exact: Boolean, w: Int, h: Int) = "$uri|$at|$exact|$w|$h"

        /** The clip or edit tools closed: the pictures kept go (they may be of a private video). */
        fun forgetAll() = cache.evictAll()
    }
}
