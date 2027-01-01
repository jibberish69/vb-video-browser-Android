package app.videobrowser.player.dedupe

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 🔊 Whether one sound is another one saved again: the same waves, whatever the volume, the sample rate
 * and the loss of saving it smaller (docs/ROADMAP-5.md §7). Not whether they sound alike: with music or a
 * voice added, the waves are others. It would rather say no to a real copy than yes to anything else. Pure.
 */
internal object SoundMatch {
    /** Samples a second it works with. */
    const val RATE = 8_000
    /** The sound may start this much earlier or later than the pictures say. */
    const val SLIDE_MS = 400L
    /** For the night's search: this long a stretch, in this many places. */
    private const val STRETCH_MS = 4_000L
    private const val PLACES = 5
    /** Before a delete: all of it, this much at a time. */
    private const val PIECE_MS = 10_000L
    /** How much more sound the copy may have at its end. */
    private const val END_MS = 300L
    /** One look: a quarter of a second. */
    private const val WINDOW = RATE / 4
    /** Quieter than this (of 1) nobody hears. */
    private const val SILENT = 0.001
    /** Quieter than this, what saving it again did to it counts for more. */
    private const val FAINT = 0.005
    private const val SAME = 0.95
    private const val NEARLY = 0.85
    private const val LEAST_OFF = 0.012
    private const val SAME_FAINT = 0.7

    const val OTHER = "its sound isn't the same as the copy's"
    private const val SHORT = "its sound ends before the copy's"
    private const val LENGTH = "its sound isn't as long as the copy's"
    private const val UNREAD = "the sound of the two can't be read"
    private const val SILENCE = "one of the two is silent where the other isn't"

    /** Sound on its way to [RATE]: each of the source's samples added to the moment it belongs to. */
    class Mix(private val fromMs: Long, private val toMs: Long) {
        private val sum = FloatArray(((toMs - fromMs) * RATE / 1000).toInt())
        private val n = IntArray(sum.size)

        /** The [i]th sample of a run at [rate] that starts at [startUs]. */
        fun add(startUs: Long, i: Int, rate: Int, v: Float) {
            val at = (startUs - fromMs * 1000) * RATE / 1_000_000.0 + i.toDouble() * RATE / rate
            if (at < 0 || at >= sum.size) return
            sum[at.toInt()] += v; n[at.toInt()]++
        }

        /** Null when too much of it is missing, inside a track [lengthMs] long. */
        fun done(lengthMs: Long): FloatArray? {
            val first = ((0 - fromMs) * RATE / 1000).coerceIn(0, sum.size.toLong()).toInt()
            val last = ((lengthMs - END_MS - fromMs) * RATE / 1000).coerceIn(0, sum.size.toLong()).toInt()
            val missing = (first until last).count { n[it] == 0 }
            // (A track's first moments may be empty: the encoder's run-in.)
            if (missing > (last - first) / 20 + RATE / 10) return null
            return FloatArray(sum.size) { if (n[it] == 0) 0f else sum[it] / n[it] }
        }
    }

    /**
     * [copy] and [original]: each one's sound from one of its own moments to another (null: can't be read;
     * silence outside it). Null when the original, [offsetMs] later, has all the sound of the copy.
     */
    fun problem(
        copyMs: Long, originalMs: Long, offsetMs: Long, quick: Boolean,
        copy: (Long, Long) -> FloatArray?, original: (Long, Long) -> FloatArray?, stop: () -> Boolean = { false },
    ): String? {
        if (copyMs <= 0 || originalMs <= 0) return UNREAD
        if (copyMs + offsetMs > originalMs + END_MS) return SHORT
        if (abs(copyMs - originalMs) > maxOf(1_500L + abs(offsetMs), originalMs / 100)) return LENGTH
        // What the night's look turns down is never let through by the longer one.
        if (!quick) problem(copyMs, originalMs, offsetMs, true, copy, original, stop)?.let { return it }
        // The copy's last few moments past the original's end aren't there to compare.
        val end = minOf(copyMs, originalMs - offsetMs)
        val pieces = if (!quick || end <= PLACES * STRETCH_MS) (0 until end step PIECE_MS).map { it to minOf(it + PIECE_MS, end) }
            else (0 until PLACES).map { i -> ((end - STRETCH_MS) * i / (PLACES - 1)).let { it to it + STRETCH_MS } }
        var slide: Double? = null
        var waiting = 0
        // How far off each loud quarter second is, over all of it.
        val off = ArrayList<Double>()
        for ((from, to) in pieces) {
            if (stop()) return "the check was stopped"
            if (to - from < 1000L * WINDOW / RATE) continue
            val a = copy(from, to) ?: return UNREAD
            val b = original(from + offsetMs - SLIDE_MS, to + offsetMs + SLIDE_MS) ?: return UNREAD
            if (stop()) return "the check was stopped"
            val x = Bands(a)
            val y = Bands(b)
            // Lined up by the first piece with something to hear; the later ones only a hair apart from it.
            if (rms(x.low, 0, x.low.size) >= FAINT / 2)
                slide = slide?.let { slideOf(x.low, y.low, it.toInt() - 4, it.toInt() + 5) } ?: slideOf(x.low, y.low, 0, y.low.size - x.low.size)
            val at = slide ?: (SLIDE_MS * RATE / 1000).toDouble()
            look(x, y, at, slide != null, { i -> from + offsetMs - SLIDE_MS + (i + at) * 1000 / RATE in 0.0..originalMs.toDouble() }, waiting, off)?.let { (why, n) ->
                if (why != null) return why
                waiting = n
            }
        }
        return if (sticksOut(off)) OTHER else null
    }

    /**
     * Something quiet added for a while (a voice under the wind): a second in a row that is much
     * further off than the rest of the same two sounds, which only saving it again made differ.
     */
    private fun sticksOut(off: List<Double>): Boolean {
        if (off.size < 8) return false
        val limit = maxOf(LEAST_OFF, 5 * off.sorted()[off.size / 2])
        return off.windowed(4).any { l -> l.all { it > limit } }
    }

    /** Below 1,200 Hz, where the waves can be laid over each other, and the rest, of which only how much there is counts. */
    private class Bands(all: FloatArray) {
        val low = lowPass(all)
        val high = FloatArray(all.size) { all[it] - low[it] }
    }

    private const val TAPS = 32
    private val filter = DoubleArray(2 * TAPS + 1) { i ->
        val t = i - TAPS
        val f = 1_200.0 / RATE
        (if (t == 0) 2 * f else sin(2 * PI * f * t) / (PI * t)) * (0.54 + 0.46 * cos(PI * t / TAPS))
    }

    private fun lowPass(a: FloatArray) = FloatArray(a.size) { i ->
        var s = 0.0
        for (k in maxOf(0, i - TAPS)..minOf(a.size - 1, i + TAPS)) s += a[k] * filter[k - i + TAPS]
        s.toFloat()
    }

    private fun rms(a: FloatArray, from: Int, n: Int): Double { var s = 0.0; for (i in from until from + n) s += a[i].toDouble() * a[i]; return if (n == 0) 0.0 else sqrt(s / n) }

    /** [b] between its samples. */
    private fun at(b: FloatArray, i: Double): Double {
        val k = i.toInt()
        fun g(j: Int) = if (j in b.indices) b[j].toDouble() else 0.0
        val t = i - k
        val p = g(k - 1); val q = g(k); val r = g(k + 1); val s = g(k + 2)
        return q + 0.5 * t * (r - p + t * (2 * p - 5 * q + 4 * r - s + t * (3 * (q - r) + s - p)))
    }

    private fun like(a: FloatArray, from: Int, n: Int, b: (Int) -> Double): Double {
        var ab = 0.0; var aa = 0.0; var bb = 0.0
        for (i in from until from + n) { val y = b(i); val x = a[i].toDouble(); ab += x * y; aa += x * x; bb += y * y }
        return if (aa <= 0 || bb <= 0) 0.0 else ab / sqrt(aa * bb)
    }

    /** Where in [b], from [lo] to [hi], [a] fits best: found with its loudest two seconds. */
    private fun slideOf(a: FloatArray, b: FloatArray, lo: Int, hi: Int): Double {
        val n = minOf(a.size, 2 * RATE)
        val from = (0..a.size - n step WINDOW).maxByOrNull { rms(a, it, n) } ?: 0
        val best = (maxOf(0, lo)..minOf(hi, b.size - a.size)).maxByOrNull { s -> like(a, from, n) { b[it + s].toDouble() } } ?: return maxOf(0, lo).toDouble()
        return (-5..5).map { best + it / 10.0 }.maxByOrNull { s -> like(a, from, n) { at(b, it + s) } }!!
    }

    /** Each window of the piece. [lined]: [slide] is known. What is wrong, or how many windows in a row at the end were only nearly the same. */
    private fun look(x: Bands, y: Bands, slide: Double, lined: Boolean, inside: (Int) -> Boolean, before: Int, off: MutableList<Double>): Pair<String?, Int>? {
        var row = before
        var loud = 0
        var nearly = 0
        for (w in 0..x.low.size - WINDOW step WINDOW) {
            if (!inside(w) || !inside(w + WINDOW)) continue
            val shift = FloatArray(WINDOW) { at(y.low, w + it + slide).toFloat() }
            val whole = slide.toInt()
            val a = rms(x.low, w, WINDOW)
            val b = rms(shift, 0, WINDOW)
            val aHigh = rms(x.high, w, WINDOW)
            val bHigh = rms(y.high, w + whole, minOf(WINDOW, y.high.size - w - whole).coerceAtLeast(0))
            val most = maxOf(a, b, aHigh, bHigh)
            if (most < SILENT) continue
            // One says something, the other nothing.
            if (maxOf(a, aHigh) < SILENT && maxOf(b, bHigh) > FAINT || maxOf(b, bHigh) < SILENT && maxOf(a, aHigh) > FAINT) return SILENCE to 0
            // A faint voice over next to nothing: too quiet for the waves to be laid over each other.
            if (maxOf(b, bHigh) < SILENT && maxOf(a, aHigh) > maxOf(SILENT, 2 * maxOf(b, bHigh))) return SILENCE to 0
            if (!lined) { if (most > FAINT) return OTHER to 0 else continue }
            val gain = if (b > SILENT && a > SILENT) a / b else 1.0
            if (gain !in 0.05..20.0) return OTHER to 0
            // More above than the original's own, at the copy's volume.
            if (aHigh > FAINT && aHigh > 2 * gain * bHigh + SILENT) return OTHER to 0
            if (maxOf(a, b) < SILENT) continue
            val same = like(x.low, w, WINDOW) { shift[it - w].toDouble() }
            if (a < FAINT) { if (a > 2 * SILENT && same < SAME_FAINT) return OTHER to 0; continue }
            loud++
            off += 1 - same * same
            if (same < NEARLY) return OTHER to 0
            // A click or a sudden gust comes out a little different; a second of it, or often, is something else.
            if (same < SAME) { nearly++; if (++row >= 4) return OTHER to 0 } else row = 0
        }
        return if (nearly > 1 + loud / 10) OTHER to 0 else null to row
    }
}
