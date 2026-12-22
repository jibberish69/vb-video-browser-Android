package app.videobrowser.player.map

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.color
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 🗺 A video's flight as the map shows it: its line, and a pin where each clip begins. Made off the main thread. */
class MapFlight(val video: VideoRef, val line: FlightLine, clips: List<Clip>) {
    class Pin(val clip: Clip, val x: Double, val y: Double)
    val pins: List<Pin> = clips.map { c -> line.at(c.start).let { (x, y) -> Pin(c, x, y) } }
}

/**
 * 🗺 The map (docs/ROADMAP-5.md §6.5): flights as lines and clips as pins on a plain grid in true
 * proportions, or on the owner's own map file. Drag, pinch, double tap. It has no way to ask the
 * internet for anything. What it draws and the place it opens at come only from the flights it is given.
 */
class FlightMapView(context: Context) : View(context) {
    /** What is under a finger: a clip's pin, or a flight at a moment of its video. */
    class Hit(val flight: MapFlight, val clip: Clip?, val atMs: Long)

    var onTap: (List<Hit>) -> Unit = {}
    /** The middle of the map moved, or its zoom changed. */
    var onMoved: () -> Unit = {}

    var flights: List<MapFlight> = emptyList(); private set
    var tiles: TileLoader? = null; private set
    /** Shown when there is no flight: what the owner's map covers. */
    private var home: MercatorMath.Box? = null

    var midX = 0.5; private set
    var midY = 0.5; private set
    var zoom = 1.0; private set
    /** The owner moved the map: it stays where it was put when flights are read again. */
    var moved = false; private set
    private var fitted: List<MapFlight> = emptyList()

    private val density = resources.displayMetrics.density
    private fun px(dp: Float) = dp * density
    /** The world's width in pixels at zoom 0, and now. */
    private val tile = 256.0 * density
    private val world get() = tile * 2.0.pow(zoom)
    private fun leastZoom() = if (width > 0) (log2(width / tile) - 1).coerceIn(-3.0, 4.0) else 0.0

    /* ---------- what it shows ---------- */

    /** Shows [list] instead of what was there. [anew]: at its best place for these, wherever the owner had moved it. */
    fun show(list: List<MapFlight>, anew: Boolean) {
        flights = list
        contentDescription = "Map" + if (list.isEmpty()) "" else ", ${list.size} flight${if (list.size == 1) "" else "s"}"
        if (anew) moved = false
        if (!moved) fit() else invalidate()
    }

    fun background(loader: TileLoader?) {
        tiles?.close()
        tiles = loader
        home = loader?.pack?.box
        if (flights.isEmpty() && !moved) fit()
        invalidate()
    }

    /** All of [of] in view. */
    fun fit(of: List<MapFlight> = flights) {
        fitted = of
        scroller.forceFinished(true)
        val b = MercatorMath.around(of.map { it.line.box }) ?: home ?: WORLD
        midX = MercatorMath.wrap(b.midX); midY = b.midY
        zoom = MercatorMath.zoomFor(b, width - 2.0 * px(48f), height - 2.0 * px(56f), tile, leastZoom())
        settle()
    }

    /** [f] alone in view, and there it stays. */
    fun goTo(f: MapFlight) { fit(listOf(f)); moved = true }

    fun zoomBy(d: Double) { moved = true; zoomAt(zoom + d, width / 2.0, height / 2.0) }

    private fun zoomAt(z: Double, fx: Double, fy: Double) {
        val x = midX + (fx - width / 2.0) / world; val y = midY + (fy - height / 2.0) / world
        zoom = z.coerceIn(leastZoom(), MercatorMath.MAX_ZOOM)
        midX = x - (fx - width / 2.0) / world; midY = y - (fy - height / 2.0) / world
        settle()
    }

    private fun drag(dx: Double, dy: Double) { midX += dx / world; midY += dy / world; settle() }

    private fun settle() {
        midX = MercatorMath.wrap(midX); midY = midY.coerceIn(TOP, 1 - TOP)
        zoom = zoom.coerceIn(leastZoom(), MercatorMath.MAX_ZOOM)
        invalidate(); onMoved()
    }

    /** Nothing of what was shown is kept (the private area locked). */
    fun forget() = show(emptyList(), anew = true)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); if (!moved || oldw == 0) fit(fitted) else settle() }

    /* ---------- drawing ---------- */

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = context.color(R.color.surface2); strokeWidth = max(1f, px(0.7f)) }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics); textAlign = Paint.Align.LEFT }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val back = context.color(R.color.bg)
    private val ink = context.color(R.color.text)
    private val gold = context.color(R.color.gold)
    private val from = Rect(); private val to = Rect()
    private val north = Path()
    private val ends = DoubleArray(4)
    private var points = FloatArray(4096)

    private fun view(margin: Double = 0.0): MercatorMath.Box {
        val w = (width / 2.0 + margin) / world; val h = (height / 2.0 + margin) / world
        return MercatorMath.Box(midX - w, midY - h, midX + w, midY + h)
    }

    /** Calls [f] for each turn of the world on which [b] is in [v]: how far to move it there. */
    private inline fun turns(b: MercatorMath.Box, v: MercatorMath.Box, f: (Double) -> Unit) {
        if (b.minY > v.maxY || b.maxY < v.minY) return
        var k = ceil(v.minX - b.maxX)
        while (b.minX + k <= v.maxX) { f(k); k += 1.0 }
    }

    /** The points for the zoom now, or fewer when too many would be on the screen at once. */
    private fun level(v: MercatorMath.Box): Int {
        var z = floor(zoom).toInt() + 1
        while (z > 0) {
            var n = 0
            for (f in flights) turns(f.line.box, v) { k -> val seen = v.moved(-k); for (b in f.line.level(z).boxes) if (b.meets(seen)) n += FlightLine.PIECE }
            // (A flight counts for as much when it is a point or two, however far off: that many are no trouble.)
            if (n <= max(MOST_LINES, flights.size * FlightLine.PIECE * 3)) break
            z--
        }
        return z
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(back)
        if (width == 0 || height == 0) return
        lines(canvas); squares(canvas)
        drawFlights(canvas)
        compass(canvas); scale(canvas)
    }

    /** The plain grid: at every halving of the world, some 60 to 120 dp apart. */
    private fun lines(canvas: Canvas) {
        val step = 2.0.pow(-floor(log2(world / px(60f))))
        val v = view()
        var i = ceil(v.minX / step)
        while (i * step <= v.maxX) { val x = sx(i * step); canvas.drawLine(x, 0f, x, height.toFloat(), grid); i++ }
        i = ceil(v.minY / step)
        while (i * step <= v.maxY) { val y = sy(i * step); canvas.drawLine(0f, y, width.toFloat(), y, grid); i++ }
    }

    private fun sx(x: Double) = ((x - midX) * world + width / 2.0).toFloat()
    private fun sy(y: Double) = ((y - midY) * world + height / 2.0).toFloat()

    /** The owner's map, where it has something at this zoom. */
    private fun squares(canvas: Canvas) {
        val t = tiles ?: return
        val z = zoom.roundToInt().coerceIn(t.pack.minZoom, t.pack.maxZoom)
        if (z > zoom + 1.5) { t.want(LongArray(0)); return }
        val n = 1 shl z; val v = view()
        val x0 = floor(v.minX * n).toInt(); val x1 = floor(v.maxX * n).toInt()
        val y0 = max(0, floor(v.minY * n).toInt()); val y1 = min(n - 1, floor(v.maxY * n).toInt())
        if (y1 < y0 || (x1 - x0 + 1L) * (y1 - y0 + 1L) > TileLoader.MOST) { t.want(LongArray(0)); return }
        val want = ArrayList<LongArray>()
        for (y in y0..y1) for (x in x0..x1) {
            val wx = Math.floorMod(x, n)
            val away = hypot((x + 0.5) / n - midX, (y + 0.5) / n - midY) * 1e9
            want += longArrayOf(away.toLong(), TileLoader.id(z, wx, y))
            // The picture, or meanwhile its part of a wider one that is there already.
            for (up in 0..min(5, z - t.pack.minZoom)) {
                val b = t.get(z - up, wx shr up, y shr up) ?: continue
                val part = 1 shl up
                val px = wx - ((wx shr up) shl up); val py = y - ((y shr up) shl up)
                from.set(b.width * px / part, b.height * py / part, max(1, b.width * (px + 1) / part), max(1, b.height * (py + 1) / part))
                to.set(sx(x.toDouble() / n).roundToInt(), sy(y.toDouble() / n).roundToInt(), sx((x + 1.0) / n).roundToInt(), sy((y + 1.0) / n).roundToInt())
                canvas.drawBitmap(b, from, to, image)
                break
            }
        }
        want.sortBy { it[0] }
        t.want(LongArray(want.size) { want[it][1] }.distinct().toLongArray())
    }

    private fun drawFlights(canvas: Canvas) {
        val v = view(px(24f).toDouble())
        val z = level(v)
        flights.forEachIndexed { i, f ->
            val c = COLORS[i % COLORS.size]
            turns(f.line.box, v) { k ->
                val n = collect(f.line, f.line.level(z), v, k)
                line.strokeCap = if (n < 20_000) Paint.Cap.ROUND else Paint.Cap.BUTT
                line.color = CASE; line.strokeWidth = px(5f); canvas.drawLines(points, 0, n, line)
                line.color = c; line.strokeWidth = px(3f); canvas.drawLines(points, 0, n, line)
                // Where it began: all there is to see of one far off, or of a place alone.
                dot(canvas, sx(f.line.x[0] + k), sy(f.line.y[0]), if (f.line.single) 7f else 4f, c)
            }
        }
        for (f in flights) turns(f.line.box, v) { k -> for (p in f.pins) pin(canvas, sx(p.x + k), sy(p.y)) }
    }

    /** The line's stretches in view into [points], cut at the edges. How many numbers. */
    private fun collect(l: FlightLine, level: FlightLine.Level, v: MercatorMath.Box, k: Double): Int {
        var n = 0
        val w = world; val hw = width / 2.0; val hh = height / 2.0; val m = px(24f).toDouble()
        l.stretches(level, v.moved(-k)) { a, b ->
            if (MercatorMath.cut((l.x[a] + k - midX) * w + hw, (l.y[a] - midY) * w + hh, (l.x[b] + k - midX) * w + hw, (l.y[b] - midY) * w + hh, -m, -m, width + m, height + m, ends)) {
                if (n + 4 > points.size) points = points.copyOf(points.size * 2)
                for (e in ends) points[n++] = e.toFloat()
            }
        }
        return n
    }

    private fun dot(canvas: Canvas, x: Float, y: Float, r: Float, c: Int) {
        fill.color = CASE; canvas.drawCircle(x, y, px(r + 1.5f), fill)
        fill.color = c; canvas.drawCircle(x, y, px(r), fill)
    }

    /** ▶ in a gold round. */
    private fun pin(canvas: Canvas, x: Float, y: Float) {
        if (x < -px(12f) || y < -px(12f) || x > width + px(12f) || y > height + px(12f)) return
        dot(canvas, x, y, 8f, gold)
        fill.color = CASE
        north.rewind(); north.moveTo(x - px(2.5f), y - px(4f)); north.lineTo(x + px(4.5f), y); north.lineTo(x - px(2.5f), y + px(4f)); north.close()
        canvas.drawPath(north, fill)
    }

    private fun label(canvas: Canvas, s: String, x: Float, y: Float) {
        words.style = Paint.Style.STROKE; words.strokeWidth = px(3f); words.color = back; canvas.drawText(s, x, y, words)
        words.style = Paint.Style.FILL; words.color = ink; canvas.drawText(s, x, y, words)
    }

    private fun compass(canvas: Canvas) {
        val x = width - px(26f); val y = px(30f)
        fill.color = back; canvas.drawCircle(x, y, px(18f), fill)
        fill.color = ink
        north.rewind(); north.moveTo(x, y - px(14f)); north.lineTo(x + px(5f), y - px(2f)); north.lineTo(x - px(5f), y - px(2f)); north.close()
        canvas.drawPath(north, fill)
        label(canvas, "N", x - words.measureText("N") / 2, y + px(11f))
    }

    private fun scale(canvas: Canvas) {
        val each = MercatorMath.metresAcross(midY) / world
        val m = MercatorMath.scaleBar(each, px(110f).toDouble())
        if (m <= 0) return
        val x = px(14f); val y = height - px(14f); val w = (m / each).toFloat()
        for ((c, t) in listOf(back to 5f, ink to 2f)) {
            line.strokeCap = Paint.Cap.SQUARE; line.color = c; line.strokeWidth = px(t)
            canvas.drawLine(x, y, x + w, y, line); canvas.drawLine(x, y - px(5f), x, y, line); canvas.drawLine(x + w, y - px(5f), x + w, y, line)
        }
        label(canvas, MercatorMath.distance(m), x + px(4f), y - px(7f))
    }

    /* ---------- fingers ---------- */

    /**
     * What is within reach of (x, y), the nearest first and each once: the pins there, then the flights. A pin
     * alone is meant by itself, as its flight can be tapped anywhere else, unless all of that is in reach too.
     */
    internal fun under(x: Float, y: Float): List<Hit> {
        val v = view(px(REACH).toDouble()); val reach = px(REACH).toDouble()
        val pins = ArrayList<Pair<Double, Hit>>(); val lines = ArrayList<Pair<Double, Hit>>()
        val z = level(v); val part = DoubleArray(1)
        for (f in flights) {
            val l = f.line
            var best = Double.MAX_VALUE; var at = 0L
            turns(l.box, v) { k ->
                for (p in f.pins) hypot(sx(p.x + k) - x, sy(p.y) - y).toDouble().let { if (it <= reach) pins += it to Hit(f, p.clip, p.clip.start) }
                hypot(sx(l.x[0] + k) - x, sy(l.y[0]) - y).toDouble().let { if (it < best) { best = it; at = l.t[0] } }
                l.stretches(l.level(z), v.moved(-k)) { a, b ->
                    val d = MercatorMath.away(x.toDouble(), y.toDouble(), (l.x[a] + k - midX) * world + width / 2.0, (l.y[a] - midY) * world + height / 2.0,
                        (l.x[b] + k - midX) * world + width / 2.0, (l.y[b] - midY) * world + height / 2.0, part)
                    if (d < best) { best = d; at = l.t[a] + (part[0] * (l.t[b] - l.t[a])).toLong() }
                }
            }
            if (best <= reach) lines += best to Hit(f, null, at)
        }
        fun List<Pair<Double, Hit>>.near() = sortedBy { it.first }.map { it.second }.distinctBy { it.flight.video.key to it.clip?.id }
        val near = pins.near()
        val alone = near.singleOrNull()?.flight?.line?.box?.let { b -> maxOf(b.maxX - b.minX, b.maxY - b.minY) * world > 3 * reach } == true
        return if (alone) near else near + lines.near()
    }

    private val scroller = OverScroller(context)
    private var flungX = 0; private var flungY = 0

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean { moved = true; drag(dx.toDouble(), dy.toDouble()); return true }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            flungX = 0; flungY = 0
            scroller.fling(0, 0, -vx.toInt(), -vy.toInt(), -FAR, FAR, -FAR, FAR)
            postInvalidateOnAnimation()
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performClick(); under(e.x, e.y).let { if (it.isNotEmpty()) onTap(it) }; return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { moved = true; zoomAt(zoom + 1, e.x.toDouble(), e.y.toDouble()); return true }
    })
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val f = d.scaleFactor.toDouble()
            if (f > 0 && f.isFinite()) { moved = true; zoomAt(zoom + log2(f), d.focusX.toDouble(), d.focusY.toDouble()) }
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    @SuppressLint("ClickableViewAccessibility") // The tap itself is told by [gestures], which calls performClick.
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(e)
        if (!pinch.isInProgress) gestures.onTouchEvent(e)
        else MotionEvent.obtain(e).run { action = MotionEvent.ACTION_CANCEL; gestures.onTouchEvent(this); recycle() }
        return true
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        drag((scroller.currX - flungX).toDouble(), (scroller.currY - flungY).toDouble())
        flungX = scroller.currX; flungY = scroller.currY
        postInvalidateOnAnimation()
    }

    internal fun linesForTest(): Int { val v = view(px(24f).toDouble()); val z = level(v); var n = 0; for (f in flights) turns(f.line.box, v) { k -> n += collect(f.line, f.line.level(z), v, k) / 4 }; return n }

    companion object {
        private val WORLD = MercatorMath.Box(0.0, 0.15, 1.0, 0.75)
        private val TOP = MercatorMath.y(MercatorMath.MAX_LAT)
        private const val REACH = 22f
        private const val FAR = 1 shl 20
        private const val MOST_LINES = 30_000
        /** Told apart on a dark grid and on a light map, each with a dark edge. */
        private val COLORS = intArrayOf(0xFF4DB6FF.toInt(), 0xFFFF7A6B.toInt(), 0xFF6EDC8C.toInt(), 0xFFD79BFF.toInt(), 0xFFFFA94D.toInt(), 0xFF5CE0D8.toInt())
        private val CASE = Color.argb(230, 15, 17, 21)
    }
}
