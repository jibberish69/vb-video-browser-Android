package app.videobrowser.player.reel

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 🥁 Finds a song's beats (docs/ROADMAP-5.md §11.2), with nothing but arithmetic:
 *
 * 1. How strongly each moment starts a sound ([Listener]: the rise of each frequency band, by an
 *    own FFT of [FFT] samples every [HOP]).
 * 2. The tempo, 60 to 180 BPM, from how well that curve repeats, looked at in stretches of 12 s so
 *    that a tempo that wanders is followed. Of a tempo and its double, the one from 90 to 140 BPM
 *    unless the bass says otherwise ([octave]).
 * 3. The beats: the run of strong starts closest to that tempo (dynamic programming), each then
 *    placed between the curve's points.
 * 4. The bars: of the four ways to count to four, the one with the strongest bass on its "one".
 *
 * A song with no steady beat comes back with a low [Track.confidence] and is [Track.steady] no more.
 */
object BeatMath {
    /** Everything here is mono at this rate. */
    const val RATE = 22_050
    const val FFT = 1024
    const val HOP = 512
    /** Listened to at most this long; the rest of a longer recording is left out. */
    const val MAX_MS = 15 * 60_000L
    /** Shorter than this, nothing can be said of a tempo. */
    const val MIN_MS = 4_000L
    /** Beats are never closer together than this (180 BPM is 333 ms). */
    const val MIN_GAP_MS = 200L
    /** A bar. Only music counted in four is known. */
    const val BAR = 4

    /** How sure is sure enough for a song of 6 s or more; a shorter one needs more ([Track.steady]). */
    const val SURE = 0.3
    private const val SURE_SHORT = 0.7

    private const val BANDS = 40
    private const val LOW_HZ = 40.0
    private const val HIGH_HZ = 10_000.0
    private const val FPS = RATE.toDouble() / HOP
    /** The curve rises a little before a sound's own start, as its window reaches ahead: put back. */
    private const val LATE_MS = 5.0
    private const val MIN_BPM = 60.0
    /** Tempo steps to an octave. */
    private const val STEPS = 100
    private val TEMPI = DoubleArray((STEPS * ln(3.0) / ln(2.0)).toInt() + 1) { MIN_BPM * 2.0.pow(it / STEPS.toDouble()) }

    /**
     * A song's beats, in ms from its start, from the first beat to the last, all through it (also
     * where the drums pause). [downbeat]: which of the first four beats starts a bar.
     */
    data class Track(val durationMs: Long, val bpm: Double, val confidence: Double, val beats: List<Long>, val downbeat: Int) {
        /** A clear beat, good enough to cut on. */
        val steady: Boolean get() = beats.size >= BAR && durationMs >= MIN_MS && confidence >= sure(durationMs)
        fun isDownbeat(i: Int) = i % BAR == downbeat
    }

    /** A few sounds at random times can look like a beat for a moment, so a short song has to be surer. */
    internal fun sure(durationMs: Long): Double =
        SURE + (SURE_SHORT - SURE) * ((6_000.0 - durationMs) / (6_000.0 - MIN_MS)).coerceIn(0.0, 1.0)

    private fun none(durationMs: Long) = Track(durationMs, 0.0, 0.0, emptyList(), 0)

    /** For tests, and short sounds already in memory. */
    fun find(samples: FloatArray): Track = Listener().apply { feed(samples, samples.size) }.finish()

    /* ---------- 1. listening ---------- */

    /** Takes a song piece by piece, so only a small summary of it is ever kept. Not for several threads. */
    class Listener {
        private val window = FloatArray(FFT)
        // Half a window of silence first, so that the first picture is centred on the song's start.
        private var filled = FFT / 2
        private var heard = 0L
        private var frames = 0
        private var bands = FloatArray(BANDS * 1024)
        private val fft = Fft(FFT)
        private val re = FloatArray(FFT)
        private val im = FloatArray(FFT)

        /** All that will be listened to has been: more is ignored. */
        val full: Boolean get() = heard >= MAX_MS * RATE / 1000
        val durationMs: Long get() = heard * 1000 / RATE

        fun feed(samples: FloatArray, n: Int) {
            for (i in 0 until min(n, samples.size)) {
                if (full) return
                heard++
                push(samples[i])
            }
        }

        private fun push(x: Float) {
            window[filled++] = if (x.isFinite()) x.coerceIn(-4f, 4f) else 0f
            if (filled < FFT) return
            frame()
            System.arraycopy(window, HOP, window, 0, FFT - HOP)
            filled = FFT - HOP
        }

        private fun frame() {
            if ((frames + 1) * BANDS > bands.size) bands = bands.copyOf(bands.size * 2)
            for (i in 0 until FFT) { re[i] = window[i] * HANN[i]; im[i] = 0f }
            fft.run(re, im)
            val at = frames * BANDS
            for (k in 1..FFT / 2) {
                val b = BAND_OF[k]
                if (b >= 0) bands[at + b] += re[k] * re[k] + im[k] * im[k]
            }
            for (b in 0 until BANDS) bands[at + b] = sqrt(bands[at + b]) / (FFT / 4)
            frames++
        }

        fun finish(): Track {
            val ms = durationMs
            repeat(FFT / 2) { push(0f) }
            return if (ms < MIN_MS) none(ms) else solve(bands, frames, ms)
        }
    }

    private val HANN = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * Math.PI * it / FFT)).toFloat() }
    private fun edge(b: Int) = LOW_HZ * (HIGH_HZ / LOW_HZ).pow(b / BANDS.toDouble())
    private fun bandAt(hz: Double): Int = (0 until BANDS).lastOrNull { edge(it) <= hz } ?: -1
    private val BAND_OF = IntArray(FFT / 2 + 1) { val hz = it * RATE.toDouble() / FFT; if (hz >= HIGH_HZ) -1 else bandAt(hz) }
    /** Up to here: the bass drum. */
    private val KICK_BANDS = bandAt(160.0)
    /** Up to here: the drums that carry a beat, and not the hi-hat. */
    private val DRUM_BANDS = bandAt(400.0)

    /** In-place radix-2 FFT of [n] (a power of two). */
    internal class Fft(private val n: Int) {
        private val cosT = FloatArray(n / 2) { cos(-2 * Math.PI * it / n).toFloat() }
        private val sinT = FloatArray(n / 2) { sin(-2 * Math.PI * it / n).toFloat() }

        fun run(re: FloatArray, im: FloatArray) {
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val a = re[i]; re[i] = re[j]; re[j] = a
                    val b = im[i]; im[i] = im[j]; im[j] = b
                }
            }
            var len = 2
            while (len <= n) {
                val half = len / 2
                val step = n / len
                var i = 0
                while (i < n) {
                    for (k in 0 until half) {
                        val c = cosT[k * step]; val s = sinT[k * step]
                        val p = i + k; val q = p + half
                        val r = re[q] * c - im[q] * s
                        val m = re[q] * s + im[q] * c
                        re[q] = re[p] - r; im[q] = im[p] - m
                        re[p] += r; im[p] += m
                    }
                    i += len
                }
                len *= 2
            }
        }
    }

    /**
     * How strongly each moment starts a sound: [all] over every band (its own surroundings taken
     * off), [drums] in the lower ones, and [kick] in the bass, by loudness, for finding the bars.
     */
    private class Curves(val all: DoubleArray, val drums: DoubleArray, val kick: DoubleArray)

    private fun curves(m: FloatArray, n: Int): Curves? {
        var top = 0f
        for (i in 0 until n * BANDS) if (m[i] > top) top = m[i]
        // Silence, or as good as: about -80 dB.
        if (!(top > 1e-4f) || !top.isFinite()) return null
        val all = DoubleArray(n); val drums = DoubleArray(n); val kick = DoubleArray(n); val loud = DoubleArray(n)
        val was = DoubleArray(BANDS); val now = DoubleArray(BANDS)
        for (t in 0 until n) for (b in 0 until BANDS) {
            val x = m[t * BANDS + b] / top.toDouble()
            // As the ear hears it, against the song's own loudest: a quiet song is as good as a loud one.
            now[b] = ln1p(1000 * x)
            if (t > 0) {
                val up = max(0.0, now[b] - was[b])
                all[t] += up
                if (b < DRUM_BANDS) drums[t] += up
                val more = max(0.0, x - m[(t - 1) * BANDS + b] / top.toDouble())
                loud[t] += more
                if (b < KICK_BANDS) kick[t] += more
            }
            was[b] = now[b]
        }
        val sum = DoubleArray(n + 1)
        for (t in 0 until n) sum[t + 1] = sum[t] + all[t]
        val around = 17 // 0.4 s each way
        for (t in 0 until n) {
            val a = max(0, t - around); val b = min(n, t + around + 1)
            all[t] = max(0.0, all[t] - (sum[b] - sum[a]) / (b - a))
        }
        val mean = all.average()
        val spread = sqrt(all.sumOf { (it - mean) * (it - mean) } / n)
        if (!(spread > 1e-9)) return null
        for (t in 0 until n) all[t] /= spread
        return Curves(all, drums, if (kick.sum() < 0.05 * loud.sum()) loud else kick)
    }

    private fun smooth(f: DoubleArray) = DoubleArray(f.size) {
        0.5 * f[it] + 0.25 * (if (it > 0) f[it - 1] else 0.0) + 0.25 * (if (it + 1 < f.size) f[it + 1] else 0.0)
    }

    /* ---------- 2. tempo ---------- */

    /** How well each tempo of [TEMPI] fits each stretch of the song; [centre]: where the stretch is (frames). */
    private class Tempogram(val fit: List<DoubleArray>, val centre: List<Double>)

    private fun tempogram(g: DoubleArray): Tempogram {
        val n = g.size
        val w = min(n, (12 * FPS).toInt())
        val hop = (2 * FPS).toInt()
        val lags = min(w * 2 / 3, (8 * FPS).toInt() + 2)
        val fit = ArrayList<DoubleArray>(); val centre = ArrayList<Double>()
        val x = DoubleArray(w); val ac = DoubleArray(lags)
        var s = 0
        while (true) {
            var mean = 0.0
            for (i in 0 until w) mean += g[s + i]
            mean /= w
            for (i in 0 until w) x[i] = g[s + i] - mean
            for (l in 0 until lags) {
                var a = 0.0
                for (i in 0 until w - l) a += x[i] * x[i + l]
                ac[l] = a / (w - l)
            }
            fit += DoubleArray(TEMPI.size).also { if (ac[0] > 1e-9) comb(ac, it) }
            centre += s + w / 2.0
            if (s + w >= n) break
            s = min(s + hop, n - w)
        }
        return Tempogram(fit, centre)
    }

    /** A tempo fits when the curve is like itself one beat on, and two, and up to eight. */
    private fun comb(ac: DoubleArray, into: DoubleArray) {
        for (i in TEMPI.indices) {
            val lag = FPS * 60 / TEMPI[i]
            var sum = 0.0; var n = 0
            for (k in 1..8) {
                val at = k * lag
                val j = at.toInt()
                if (j + 1 >= ac.size) break
                sum += ac[j] + (ac[j + 1] - ac[j]) * (at - j); n++
            }
            into[i] = if (n >= 2) sum / n / ac[0] else 0.0
        }
    }

    /** The song's tempo through time, near tempo [c]: the best fitting path that changes little from one stretch to the next. */
    private class Path(val periods: DoubleArray, val fit: Double, val bpm: Double)

    private fun path(t: Tempogram, c: Int, frames: Int): Path {
        val lo = max(0, c - 18); val hi = min(TEMPI.lastIndex, c + 18)
        val m = hi - lo + 1
        var score = DoubleArray(m) { t.fit[0][lo + it] }
        val back = ArrayList<IntArray>()
        for (r in 1 until t.fit.size) {
            val from = IntArray(m)
            val next = DoubleArray(m) { i ->
                var best = Double.NEGATIVE_INFINITY
                for (j in 0 until m) { val v = score[j] - 0.01 * abs(i - j); if (v > best) { best = v; from[i] = j } }
                best + t.fit[r][lo + i]
            }
            score = next; back += from
        }
        val at = IntArray(t.fit.size)
        at[at.lastIndex] = score.indices.maxByOrNull { score[it] }!!
        for (r in at.lastIndex downTo 1) at[r - 1] = back[r - 1][at[r]]
        val period = DoubleArray(at.size) { FPS * 60 / TEMPI[lo + at[it]] }
        val periods = DoubleArray(frames)
        var k = 0
        for (f in 0 until frames) {
            while (k + 1 < period.size && f > t.centre[k + 1]) k++
            periods[f] = when {
                f <= t.centre[0] || k + 1 >= period.size -> period[if (f <= t.centre[0]) 0 else k]
                else -> period[k] + (period[k + 1] - period[k]) * (f - t.centre[k]) / (t.centre[k + 1] - t.centre[k])
            }
        }
        return Path(periods, at.indices.sumOf { t.fit[it][lo + at[it]] } / at.size, TEMPI[lo + at.sorted()[at.size / 2]])
    }

    /* ---------- 3. beats ---------- */

    /** The frames of the beats: strong starts, each about a beat after the one before. */
    private fun beats(g: DoubleArray, periods: DoubleArray): IntArray {
        val n = g.size
        val score = DoubleArray(n); val from = IntArray(n)
        for (t in 0 until n) {
            val p = periods[t]
            var best = 0.0; var bi = -1
            for (d in (p * 0.5).toInt()..(p * 2).toInt()) {
                val q = t - d
                if (q < 0) break
                val off = ln(d / p)
                val v = score[q] - 100 * off * off
                if (v > best) { best = v; bi = q }
            }
            score[t] = g[t] + best; from[t] = bi
        }
        var t = max(0, n - 1 - periods[n - 1].toInt())
        for (i in t until n) if (score[i] > score[t]) t = i
        val out = ArrayList<Int>()
        while (t >= 0) { out += t; t = from[t] }
        return IntArray(out.size) { out[out.size - 1 - it] }
    }

    /** The curve's strongest within a frame of [t]. */
    private fun near(f: DoubleArray, t: Int): Double {
        var m = 0.0
        for (i in max(0, t - 1)..min(f.size - 1, t + 1)) m = max(m, f[i])
        return m
    }

    /** Where the start near frame [t] peaks, between frames, in ms. */
    private fun place(f: DoubleArray, t: Int): Double {
        var j = t
        for (i in max(1, t - 2)..min(f.size - 2, t + 2)) if (f[i] > f[j]) j = i
        var at = t.toDouble()
        if (j in 1..f.size - 2 && f[j] >= 0.5) {
            val bend = f[j - 1] - 2 * f[j] + f[j + 1]
            at = j + if (bend < 0) (0.5 * (f[j - 1] - f[j + 1]) / bend).coerceIn(-0.5, 0.5) else 0.0
        }
        return at * HOP * 1000.0 / RATE + LATE_MS
    }

    private fun solve(m: FloatArray, n: Int, durationMs: Long): Track {
        val c = curves(m, n) ?: return none(durationMs)
        val g = smooth(c.all)
        val t = tempogram(g)
        val path = octave(t, g, c)
        val frames = beats(g, path.periods)
        if (frames.size < BAR) return none(durationMs)
        // Beats that fall where nothing starts are no beat, however well a slow swell repeats.
        val hit = frames.count { near(c.all, it) > 1 } / frames.size.toDouble()
        val found = frames.map { place(c.all, it) }
        val (beats, before) = throughout(found, path.periods, durationMs)
        if (beats.size < BAR) return none(durationMs)
        val strength = DoubleArray(BAR); val count = IntArray(BAR)
        frames.forEachIndexed { i, f -> val k = (i + before) % BAR; strength[k] += near(c.kick, f); count[k]++ }
        val one = (0 until BAR).maxByOrNull { if (count[it] > 0) strength[it] / count[it] else 0.0 }!!
        val sure = if (hit < 0.6) 0.0 else path.fit.coerceIn(0.0, 1.0)
        return Track(durationMs, path.bpm, sure, beats, one)
    }

    /**
     * A tempo and its double fit almost the same. The faster one is right when the drums also play
     * on the beats between (a hi-hat there only halves the beat): less proof is asked when it's
     * from 90 to 140 BPM, where most music to cut to is, and none is enough when the slower one is.
     */
    private fun octave(t: Tempogram, g: DoubleArray, c: Curves): Path {
        val n = g.size
        val fit = DoubleArray(TEMPI.size) { i -> t.fit.sumOf { it[i] } / t.fit.size }
        fun peak(j: Int): Int = (max(0, j - 6)..min(TEMPI.lastIndex, j + 6)).maxByOrNull { fit[it] }!!
        val best = fit.indices.maxByOrNull { fit[it] }!!
        var slow = best
        if (best >= STEPS - 6) peak(max(0, best - STEPS)).let { if (fit[it] > 0.6 * fit[best]) slow = it }
        val slowPath = path(t, slow, n)
        if (slow + STEPS > TEMPI.lastIndex + 6) return slowPath
        val fast = peak(min(TEMPI.lastIndex, slow + STEPS))
        if (fit[fast] <= 0.6 * fit[slow]) return slowPath
        val usual = 90.0..140.0
        if (TEMPI[slow] in usual) return if (fit[fast] > 1.25 * fit[slow]) path(t, fast, n) else slowPath
        val fastPath = path(t, fast, n)
        val b = beats(g, fastPath.periods)
        if (b.size < BAR) return slowPath
        val even = b.indices.filter { it % 2 == 0 }.map { near(c.drums, b[it]) }.average()
        val odd = b.indices.filter { it % 2 == 1 }.map { near(c.drums, b[it]) }.average()
        val between = min(even, odd) / max(max(even, odd), 1e-9)
        return if (between >= if (TEMPI[fast] in usual) 0.35 else 0.4) fastPath else slowPath
    }

    /** [found] in whole ms, carried on at the same pace to the song's start and end, and how many were put before the first. */
    private fun throughout(found: List<Double>, periods: DoubleArray, durationMs: Long): Pair<List<Long>, Int> {
        val out = ArrayList<Long>()
        val frame = HOP * 1000.0 / RATE
        val first = periods.first() * frame; val last = periods.last() * frame
        val lead = ArrayList<Long>()
        var at = found.first() - first
        while (at >= 0) { lead += at.roundToLong(); at -= first }
        var dropped = 0
        out += lead.asReversed()
        for (b in found) {
            val ms = b.roundToLong()
            if (ms < 0) { dropped++; continue }
            if (ms > durationMs) break
            // (Two placed on the same start: never, at these tempi, but never trusted either.)
            if (out.isNotEmpty() && ms - out.last() < MIN_GAP_MS) out[out.lastIndex] = ms else out += ms
        }
        at = found.last() + last
        while (at <= durationMs) { if (out.isEmpty() || at - out.last() >= MIN_GAP_MS) out += at.roundToLong(); at += last }
        return out to (lead.size + BAR - dropped % BAR) % BAR
    }

    /* ---------- kept on disk ---------- */

    private const val HEAD = "vb-beats-1"
    /** No song of [MAX_MS] has more: 4 a second. */
    const val MAX_BEATS = 4_000
    const val MAX_TEXT = 64_000

    fun encode(t: Track): String = listOf(HEAD, t.durationMs, (t.bpm * 100).roundToInt(), (t.confidence * 1000).roundToInt(), t.downbeat,
        t.beats.joinToString(" ")).joinToString("\n")

    /** A kept [Track], or null when the text isn't one in every detail. */
    fun decode(text: String): Track? {
        if (text.length > MAX_TEXT) return null
        val l = text.split('\n')
        if (l.size != 6 || l[0] != HEAD) return null
        val duration = l[1].toLongOrNull()?.takeIf { it in 0..MAX_MS } ?: return null
        val bpm = l[2].toIntOrNull()?.takeIf { it in 0..30_000 } ?: return null
        val sure = l[3].toIntOrNull()?.takeIf { it in 0..1000 } ?: return null
        val one = l[4].toIntOrNull()?.takeIf { it in 0 until BAR } ?: return null
        val beats = if (l[5].isEmpty()) emptyList() else l[5].split(' ').map { it.toLongOrNull() ?: return null }
        if (beats.size > MAX_BEATS || beats.any { it !in 0..duration }) return null
        for (i in 1 until beats.size) if (beats[i] - beats[i - 1] < MIN_GAP_MS) return null
        return Track(duration, bpm / 100.0, sure / 1000.0, beats, one)
    }
}
