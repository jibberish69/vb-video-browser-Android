package app.videobrowser.player.map

import app.videobrowser.player.drone.FlightSample
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * 🗺 Where places go on the flight map (docs/ROADMAP-5.md §6.5): Web Mercator, the whole world 1 wide
 * and 1 high with 0,0 in the north-west. Sideways the world goes round, so an x may be below 0 or above
 * 1 (a flight across the 180th meridian goes on, it doesn't jump); map pictures end at 85° north
 * and south, but places go on to [MAX_LAT]. Plain, so it can be tested.
 */
object MercatorMath {
    /** Nearer a pole than this is drawn here: the pole itself is infinitely far up. */
    const val MAX_LAT = 89.99
    const val EQUATOR_M = 40_075_016.686
    const val MAX_ZOOM = 21.0
    /** What one place alone is shown in: this many metres across. */
    const val MIN_SPAN_M = 200.0

    /** A stretch of the map. [maxX] is never below [minX], but either may be outside 0..1. */
    data class Box(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
        val midX get() = (minX + maxX) / 2
        val midY get() = (minY + maxY) / 2
        fun meets(o: Box) = minX <= o.maxX && maxX >= o.minX && minY <= o.maxY && maxY >= o.minY
        fun moved(dx: Double) = Box(minX + dx, minY, maxX + dx, maxY)
    }

    fun x(lon: Double) = (lon + 180) / 360
    fun y(lat: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT))
        return 0.5 - ln(tan(PI / 4 + r / 2)) / (2 * PI)
    }
    fun lon(x: Double) = wrap(x) * 360 - 180
    fun lat(y: Double) = Math.toDegrees(2 * atan(exp((0.5 - y) * 2 * PI)) - PI / 2)

    /** [x] on the world's first turn: 0 up to (not with) 1. */
    fun wrap(x: Double) = (x - floor(x)).let { if (it >= 1.0) 0.0 else it }
    /** [x] on whichever turn is nearest to [to]. */
    fun near(x: Double, to: Double) = x + Math.rint(to - x)

    /** Metres on the ground across the whole map at [y]. */
    fun metresAcross(y: Double) = EQUATOR_M * cos(Math.toRadians(lat(y)))

    /** The smallest box with all of [boxes] in it, across the 180th meridian when that is shorter. Null when there are none. */
    fun around(boxes: List<Box>): Box? {
        if (boxes.isEmpty()) return null
        val top = boxes.minOf { it.minY }; val bottom = boxes.maxOf { it.maxY }
        // Each one's stretch of the way round, then the widest part none is on: the box begins after it.
        val s = boxes.map { b -> wrap(b.minX).let { it to it + (b.maxX - b.minX) } }.sortedBy { it.first }
        var reach = s.maxOf { it.second } - 1
        var gap = 0.0; var from = 0.0
        for ((a, b) in s) {
            if (a - reach > gap) { gap = a - reach; from = a }
            reach = max(reach, b)
        }
        return Box(from, top, from + 1 - gap, bottom)
    }

    /** The zoom at which [box] fits in [w] by [h] pixels, when the world at zoom 0 is [tile] pixels wide. */
    fun zoomFor(box: Box, w: Double, h: Double, tile: Double, minZoom: Double): Double {
        if (w <= 0 || h <= 0) return minZoom
        val least = MIN_SPAN_M / metresAcross(box.midY)
        val world = min(w / max(box.maxX - box.minX, least), h / max(box.maxY - box.minY, least))
        return log2(world / tile).coerceIn(minZoom, MAX_ZOOM)
    }

    /** A scale bar no wider than [room] pixels: how many metres it stands for (1, 2 or 5 and noughts). */
    fun scaleBar(metresPerPixel: Double, room: Double): Double {
        val most = metresPerPixel * room
        if (!(most > 0) || most.isInfinite()) return 0.0
        val ten = 10.0.pow(floor(log10(most)))
        return listOf(5, 2, 1).map { it * ten }.firstOrNull { it <= most } ?: ten
    }

    fun distance(m: Double): String = when {
        m >= 1000 -> "${number(m / 1000)} km"
        else -> "${number(m)} m"
    }
    private fun number(v: Double) = if (v >= 1) v.roundToInt().toString() else String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')

    /** "47.12345° N, 8.12345° E". */
    fun place(x: Double, y: Double): String {
        val la = lat(y); val lo = lon(x)
        return String.format(Locale.US, "%.5f° %s, %.5f° %s", abs(la), if (la < 0) "S" else "N", abs(lo), if (lo < 0) "W" else "E")
    }

    /**
     * The part of the line from (x1,y1) to (x2,y2) inside a rectangle, into [out] as four numbers.
     * False: none of it. A line drawn whole could be so long that its place on the screen is lost to rounding.
     */
    fun cut(x1: Double, y1: Double, x2: Double, y2: Double, left: Double, top: Double, right: Double, bottom: Double, out: DoubleArray): Boolean {
        val dx = x2 - x1; val dy = y2 - y1
        var a = 0.0; var b = 1.0
        for (side in 0..3) {
            val p = when (side) { 0 -> -dx; 1 -> dx; 2 -> -dy; else -> dy }
            val q = when (side) { 0 -> x1 - left; 1 -> right - x1; 2 -> y1 - top; else -> bottom - y1 }
            if (p == 0.0) { if (q < 0) return false; continue }
            val r = q / p
            if (p < 0) { if (r > b) return false; if (r > a) a = r } else { if (r < a) return false; if (r < b) b = r }
        }
        out[0] = x1 + a * dx; out[1] = y1 + a * dy; out[2] = x1 + b * dx; out[3] = y1 + b * dy
        return true
    }

    /** How far (px,py) is from the line between two points, and into [at]\[0] how far along it is nearest (0 to 1). */
    fun away(px: Double, py: Double, x1: Double, y1: Double, x2: Double, y2: Double, at: DoubleArray): Double {
        val dx = x2 - x1; val dy = y2 - y1
        val l = dx * dx + dy * dy
        val t = if (l == 0.0) 0.0 else (((px - x1) * dx + (py - y1) * dy) / l).coerceIn(0.0, 1.0)
        at[0] = t
        return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
    }
}

/**
 * 🗺 One flight's line, ready to draw at any zoom: samples without a place left out, going on across the
 * 180th meridian, and thinned for each zoom so that a far look at a long flight is a few points. Made
 * off the main thread, never changed after.
 */
class FlightLine private constructor(val x: DoubleArray, val y: DoubleArray, val t: LongArray, private val begins: BooleanArray) {
    val size get() = x.size
    val box = MercatorMath.Box(x.min(), y.min(), x.max(), y.max())
    /** Only a place, with no way flown. */
    val single get() = size == 1

    /** The points used at one zoom, in pieces with a box each, so that what is off the screen is skipped as a piece. */
    class Level(val index: IntArray, val boxes: Array<MercatorMath.Box>)

    private val levels: Array<Level> = run {
        var now = IntArray(size) { it }
        var last: Level? = null
        Array(LEVELS) { n ->
            // From the nearest zoom out: each is made from the one before it.
            val less = thin(now, 0.5 / (256.0 * 2.0.pow(LEVELS - 1 - n)))
            val l = last?.takeIf { less.size == now.size } ?: Level(less, boxes(less))
            now = less; last = l
            l
        }.also { it.reverse() }
    }
    fun level(zoom: Int) = levels[zoom.coerceIn(0, LEVELS - 1)]

    private fun thin(from: IntArray, least: Double): IntArray {
        val out = IntArray(from.size); var n = 0
        for (k in from.indices) {
            val i = from[k]
            val end = k == from.lastIndex || begins[from[k + 1]]
            if (begins[i] || end || hypot(x[i] - x[out[n - 1]], y[i] - y[out[n - 1]]) >= least) out[n++] = i
        }
        return if (n == from.size) from else out.copyOf(n)
    }

    private fun boxes(index: IntArray) = Array((index.size + PIECE - 2) / PIECE) { p ->
        var a = Double.MAX_VALUE; var b = Double.MAX_VALUE; var c = -Double.MAX_VALUE; var d = -Double.MAX_VALUE
        for (k in p * PIECE..min((p + 1) * PIECE, index.lastIndex)) {
            val i = index[k]
            a = min(a, x[i]); b = min(b, y[i]); c = max(c, x[i]); d = max(d, y[i])
        }
        MercatorMath.Box(a, b, c, d)
    }

    /** Calls [f] with both ends (as places in [x], [y], [t]) of each stretch of [l] in the pieces that meet [view]. */
    inline fun stretches(l: Level, view: MercatorMath.Box, f: (Int, Int) -> Unit) {
        for (p in l.boxes.indices) if (l.boxes[p].meets(view))
            for (k in p * PIECE until min((p + 1) * PIECE, l.index.lastIndex)) if (joined(l.index[k + 1])) f(l.index[k], l.index[k + 1])
    }

    /** Point [i] was flown to from the one before it (no gap in what is known between them). */
    fun joined(i: Int) = !begins[i]

    /** Where the drone was at [ms]: between the two points around it, or the nearest known. */
    fun at(ms: Long): Pair<Double, Double> {
        val k = t.binarySearch(ms).let { if (it >= 0) it else -it - 1 }
        if (k <= 0) return x[0] to y[0]
        if (k >= size) return x[size - 1] to y[size - 1]
        val span = t[k] - t[k - 1]
        if (!joined(k)) return (if (ms - t[k - 1] <= t[k] - ms) k - 1 else k).let { x[it] to y[it] }
        val f = if (span <= 0) 1.0 else (ms - t[k - 1]).toDouble() / span
        return x[k - 1] + f * (x[k] - x[k - 1]) to y[k - 1] + f * (y[k] - y[k - 1])
    }

    companion object {
        const val LEVELS = 22
        const val PIECE = 64
        /** Without a place for longer than this, what was flown meanwhile isn't drawn. */
        const val GAP_MS = 10_000L

        /** Null when no sample has a place. */
        fun of(samples: List<FlightSample>): FlightLine? {
            val s = samples.filter { it.hasFix }.sortedBy { it.t }
            if (s.isEmpty()) return null
            val x = DoubleArray(s.size); val y = DoubleArray(s.size)
            for (i in s.indices) {
                val v = MercatorMath.x(s[i].lonDeg)
                x[i] = if (i == 0) v else MercatorMath.near(v, x[i - 1])
                y[i] = MercatorMath.y(s[i].latDeg)
            }
            return FlightLine(x, y, LongArray(s.size) { s[it].t }, BooleanArray(s.size) { it == 0 || s[it].t - s[it - 1].t > GAP_MS })
        }
    }
}
