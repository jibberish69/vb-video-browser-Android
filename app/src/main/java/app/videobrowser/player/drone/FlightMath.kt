package app.videobrowser.player.drone

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 🛩 What a flight's samples say (docs/ROADMAP-5.md §6.4), kept plain so it can be tested: where the
 * takeoff ends and the landing starts, the still ends, reveals, fast passes, and the figures in
 * a video's info.
 */
object FlightMath {
    const val MIN_MAIN_MS = 10_000L
    const val STILL_MIN_MS = 3_000L
    const val STILL_MAX_MS = 60_000L
    const val CLIP_MIN_MS = 3_000L
    const val CLIP_MAX_MS = 10_000L
    /** No camera drone is faster over the ground: a jump of the GPS. */
    private const val MAX_SPEED = 60.0
    private const val GROUND_M = 1.5

    enum class Why(val label: String, val score: Double) { REVEAL("🛩 Reveal", 0.65), FAST("🛩 Fast pass", 0.6) }
    data class Moment(val range: LongRange, val why: Why)

    /** What a video's info says. */
    data class Summary(val airMs: Long, val maxHeightM: Int?, val metres: Double?)

    /** Metres between two places. */
    fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val a = sin(Math.toRadians(lat2 - lat1) / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(Math.toRadians(lon2 - lon1) / 2).pow(2)
        return 2 * 6_371_008.8 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    private fun metres(a: FlightSample, b: FlightSample) = haversine(a.latDeg, a.lonDeg, b.latDeg, b.lonDeg)

    /** [samples] with the ground speed filled in where the file didn't say it: over the 2 seconds around each. */
    fun withSpeed(samples: List<FlightSample>): List<FlightSample> {
        if (samples.all { it.speed != FlightSample.NONE }) return samples
        return samples.mapIndexed { i, s ->
            if (s.speed != FlightSample.NONE || !s.hasFix) return@mapIndexed s
            val (from, to) = around(samples, i, 1_000)
            val a = samples.subList(from, i + 1).firstOrNull { it.hasFix } ?: s
            val b = samples.subList(i, to + 1).lastOrNull { it.hasFix } ?: s
            if (b.t - a.t < 400) return@mapIndexed s
            val v = metres(a, b) * 1000 / (b.t - a.t)
            if (v > MAX_SPEED) s else s.copy(speed = (v * 100).roundToInt())
        }
    }

    /** The first and last sample within [ms] of sample [i]. */
    private fun around(s: List<FlightSample>, i: Int, ms: Long): Pair<Int, Int> {
        var a = i; var b = i
        while (a > 0 && s[i].t - s[a - 1].t <= ms) a--
        while (b < s.lastIndex && s[b + 1].t - s[i].t <= ms) b++
        return a to b
    }

    /** The samples smoothed: height (m), climb (m/s) and ground speed (m/s) at each, NaN where not known. */
    private class Curve(raw: List<FlightSample>) {
        val s = withSpeed(raw)
        val n = s.size
        val height = DoubleArray(n) { i -> median(i, 500) { if (it.height == FlightSample.NONE) Double.NaN else it.heightM } }
        val speed = DoubleArray(n) { i -> median(i, 1_000) { if (it.speed == FlightSample.NONE) Double.NaN else it.speedMs } }
        /** No height anywhere in it: then the speed alone tells. */
        val flat = height.all { it.isNaN() }
        val climb = DoubleArray(n) { i ->
            val (a, b) = around(s, i, 1_000)
            val ms = s[b].t - s[a].t
            if (ms < 400) Double.NaN else (height[b] - height[a]) * 1000 / ms
        }

        private inline fun median(i: Int, ms: Long, f: (FlightSample) -> Double): Double {
            val (a, b) = around(s, i, ms)
            val v = ArrayList<Double>(b - a + 1)
            for (k in a..b) f(s[k]).let { if (!it.isNaN()) v += it }
            if (v.isEmpty()) return Double.NaN
            v.sort()
            return if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2
        }

        /**
         * Hovering: not moving, not climbing. (What the gimbal does changes nothing: standing still while
         * only the gimbal moves is the fiddling to be cut too.) Where the GPS is lost there's no telling, so it isn't.
         */
        fun still(i: Int) = speed[i] < 0.5 && (flat || abs(climb[i]) < 0.3)

        /** Stretches (first and last sample) where [f] holds. */
        fun runs(f: (Int) -> Boolean): List<IntRange> {
            val out = ArrayList<IntRange>()
            var from = -1
            for (i in 0..n) {
                val on = i < n && f(i)
                if (on && from < 0) from = i
                if (!on && from >= 0) { out += from until i; from = -1 }
            }
            return out
        }
        fun ms(r: IntRange) = s[r.last].t - s[r.first].t
    }

    /** What stays without the dull ends, however short; null when the drone never left the ground or never stopped hovering, or neither its heights nor its speed are known. Below the takeoff point (into a valley) is in the air as well as above. */
    private fun bounds(c: Curve, durationMs: Long): LongRange? {
        val known = (0 until c.n).filter { !c.height[it].isNaN() }
        var from = 0L
        var to = durationMs
        if (known.isNotEmpty() && abs(c.height[known.first()]) < GROUND_M) {
            from = c.s[takeoff(c) ?: return null].t
        } else if (c.still(0)) {
            var i = 0
            while (i + 1 < c.n && c.still(i + 1)) i++
            // Hovering all the way (a time-lapse, say): there's no dull end to it.
            if (i == c.n - 1) return null
            if (c.s[i].t - c.s[0].t >= STILL_MIN_MS) from = min(c.s[i].t, STILL_MAX_MS)
        }
        if (known.isNotEmpty() && landed(c, known.last())) {
            to = c.s[known.lastOrNull { abs(c.height[it]) >= 5 } ?: return null].t
        } else if (c.still(c.n - 1)) {
            var i = c.n - 1
            while (i > 0 && c.still(i - 1)) i--
            if (c.s[c.n - 1].t - c.s[i].t >= STILL_MIN_MS) to = max(c.s[i].t, durationMs - STILL_MAX_MS)
        }
        to = min(to, durationMs)
        return if (to > from) from..to else null
    }

    /** On the ground at [i], the end: about where it took off, or a little below it, standing still (the barometer drifts as it flies). */
    private fun landed(c: Curve, i: Int) = abs(c.height[i]) < GROUND_M || (c.height[i] in -5.0..0.0 && c.speed[i] < 0.5)

    /** The first sample 5 m up or down, or 3 m with the climb over for 2 seconds. */
    private fun takeoff(c: Curve): Int? = (0 until c.n).firstOrNull { i ->
        abs(c.height[i]) >= 5 || (abs(c.height[i]) >= 3 && run {
            // Away from the takeoff point, whichever way that is.
            fun away(k: Int) = if (c.height[i] < 0) -c.climb[k] else c.climb[k]
            var k = i
            while (k < c.n && away(k) < 0.5 && c.s[k].t - c.s[i].t < 2_000) k++
            k < c.n && away(k) < 0.5 && c.s[k].t - c.s[i].t >= 2_000
        })
    }

    /**
     * ✂ The Main part of a video of [durationMs]: without the takeoff and the landing, or the hovering at
     * an end that is in the air. In a flight of several files only the [first] one's start and the
     * [last] one's end are cut. Null: nothing to cut, or under [MIN_MAIN_MS] would be left.
     */
    fun mainPart(samples: List<FlightSample>, durationMs: Long, first: Boolean = true, last: Boolean = true): LongRange? {
        if (samples.size < 2 || durationMs <= 0) return null
        val b = bounds(Curve(samples), durationMs) ?: return null
        val from = if (first) b.first else 0L
        val to = if (last) b.last else durationMs
        return (from..to).takeIf { (from > 0 || to < durationMs) && to - from >= MIN_MAIN_MS }
    }

    /** ✨ Reveals and fast passes worth suggesting as clips (3 to 10 seconds each, none over another), in order. */
    fun moments(samples: List<FlightSample>, durationMs: Long, max: Int = 5): List<Moment> {
        if (samples.size < 2 || durationMs < CLIP_MIN_MS) return emptyList()
        val c = Curve(samples)
        val within = bounds(c, durationMs) ?: return emptyList()
        val out = ArrayList<Moment>()
        fun add(from: Long, to: Long, why: Why) {
            val r = clip(from, to, within) ?: return
            if (out.none { it.range.first < r.last && r.first < it.range.last }) out += Moment(r, why)
        }
        if (c.s.any { it.pitch != FlightSample.NONE }) {
            // The camera comes up from the ground to the view.
            var low = -1
            for (i in 0 until c.n) {
                val p = c.s[i].pitch
                if (p == FlightSample.NONE) continue
                if (p < -450) low = i
                else if (p > -200 && low >= 0) {
                    if (c.s[i].t - c.s[low].t in 2_000..8_000) add(c.s[low].t - 1_000, c.s[i].t + 1_000, Why.REVEAL)
                    low = -1
                }
            }
        } else c.runs { c.climb[it] > 1.5 && c.speed[it] > 1 }.filter { c.ms(it) >= 3_000 }.forEach { add(c.s[it.first].t, c.s[it.last].t, Why.REVEAL) }
        c.runs { c.speed[it] > 10 && c.height[it] < 30 }.filter { c.ms(it) >= 2_000 }.forEach { r ->
            // A long one: around where it's fastest.
            val top = c.s[r.maxByOrNull { c.speed[it] }!!].t
            val a = c.s[r.first].t; val b = c.s[r.last].t
            if (b - a <= CLIP_MAX_MS) add(a, b, Why.FAST)
            else (top - CLIP_MAX_MS / 2).coerceIn(a, b - CLIP_MAX_MS).let { add(it, it + CLIP_MAX_MS, Why.FAST) }
        }
        return out.sortedBy { it.why }.take(max).sortedBy { it.range.first }
    }

    /** [from]..[to] made 3 to 10 seconds long, inside [within]; null when that has no room. */
    private fun clip(from: Long, to: Long, within: LongRange): LongRange? {
        var a = max(from, within.first)
        var b = min(min(to, within.last), a + CLIP_MAX_MS)
        if (b - a < 1_000) return null
        val short = CLIP_MIN_MS - (b - a)
        if (short > 0) { a = max(within.first, a - (short + 1) / 2); b = min(within.last, a + CLIP_MIN_MS); a = max(within.first, b - CLIP_MIN_MS) }
        return (a..b).takeIf { b - a >= CLIP_MIN_MS }
    }

    /** Null for a video with no flight, only a place. */
    fun summary(samples: List<FlightSample>): Summary? {
        if (samples.size < 2) return null
        val c = Curve(samples)
        val highest = c.height.filter { !it.isNaN() }.maxOrNull()
        var air = 0L
        var sum = 0.0
        var moved = false
        for (i in 1 until c.n) {
            val ms = min(c.s[i].t - c.s[i - 1].t, 2_000)
            // No heights: it's taken to be flying. At the takeoff point's own height, it is while it moves.
            if (c.height[i].isNaN() || abs(c.height[i]) >= GROUND_M || c.speed[i] > 1) air += ms
            // (Slower than this is the GPS wandering on the spot.)
            if (!c.speed[i].isNaN()) { moved = true; if (c.speed[i] >= 0.5) sum += c.speed[i] * ms / 1000 }
        }
        return Summary(air, highest?.let { max(0, it.roundToInt()) }, if (moved) sum else null)
    }

    /** "4:12 in the air, up to 87 m, 1.9 km flown". */
    fun say(s: Summary): String {
        val secs = s.airMs / 1000
        val time = if (secs >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60)
        else String.format(java.util.Locale.US, "%d:%02d", secs / 60, secs % 60)
        return listOfNotNull(
            "$time in the air",
            s.maxHeightM?.let { "up to $it m" },
            s.metres?.let { m -> if (m >= 1000) String.format(java.util.Locale.US, "%.1f km flown", m / 1000) else "${m.roundToInt()} m flown" },
        ).joinToString(", ")
    }
}
