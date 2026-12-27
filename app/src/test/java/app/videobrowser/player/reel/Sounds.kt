package app.videobrowser.player.reel

import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** 🥁 Made-up music whose beats are known exactly. The same every time (its own seeded chance). */
internal class Sounds(seed: Long = 1, val rate: Int = BeatMath.RATE) {
    val chance = Random(seed)

    class Song(val samples: FloatArray, val beats: List<Double>)

    private fun tail(i: Int, s: Double) = exp(-i / rate.toDouble() / s)
    private fun noise(seconds: Double, loud: Double, s: Double) = FloatArray((seconds * rate).toInt()) { (chance.nextGaussian() * loud * tail(it, s)).toFloat() }
    fun kick() = FloatArray((0.15 * rate).toInt()) { val t = it / rate.toDouble(); (sin(2 * PI * (50 * t + 1.2 * (1 - exp(-t / 0.03)))) * tail(it, 0.05)).toFloat() }
    fun snare() = noise(0.12, 0.4, 0.035)
    fun hat() = noise(0.04, 0.25, 0.01).let { x -> FloatArray(x.size) { if (it == 0) x[0] else x[it] - x[it - 1] } }
    fun click() = FloatArray((0.02 * rate).toInt()) { (sin(2 * PI * 1000 * it / rate) * tail(it, 0.004)).toFloat() }

    fun put(x: FloatArray, at: Double, s: FloatArray, loud: Double = 1.0) {
        val from = (at * rate).roundToInt()
        for (i in s.indices) if (from + i in x.indices) x[from + i] += (s[i] * loud).toFloat()
    }

    fun clicks(bpm: Double, seconds: Double, first: Double = 0.3): Song {
        val x = FloatArray((seconds * rate).toInt())
        val b = generateSequence(first) { it + 60 / bpm }.takeWhile { it < seconds }.toList()
        b.forEach { put(x, it, click()) }
        return Song(x, b)
    }

    enum class Kind { ROCK, FOUR, BALLAD }

    /** [swing]: 0 straight to 1 triplets. [jitter]: how unevenly it's played (s). [drift]: how far the tempo wanders (a share of it), up and down in 30 s. */
    fun drums(bpm: Double, seconds: Double, kind: Kind = Kind.ROCK, first: Double = 0.2, swing: Double = 0.0, jitter: Double = 0.0, drift: Double = 0.0): Song {
        val x = FloatArray((seconds * rate).toInt())
        val beats = ArrayList<Double>()
        var t = first; var i = 0
        while (t < seconds) {
            val p = 60 / bpm * (1 + drift * sin(2 * PI * t / 30))
            val u = t + if (jitter > 0) chance.nextGaussian() * jitter else 0.0
            beats += u
            val k = i % 4
            when (kind) {
                Kind.ROCK -> {
                    if (k % 2 == 0) put(x, u, kick(), if (k == 0) 1.2 else 1.0) else put(x, u, snare())
                    put(x, u, hat()); put(x, u + p * (0.5 + swing / 6), hat(), 0.8)
                    // A fill at the end of every fourth bar.
                    if (i / 4 % 4 == 3 && k == 3) for (q in listOf(0.25, 0.5, 0.75)) put(x, u + p * q, snare(), 0.7)
                }
                Kind.FOUR -> { put(x, u, kick(), if (k == 0) 1.1 else 1.0); put(x, u + p / 2, hat()); if (k % 2 == 1) put(x, u, snare(), 0.6) }
                Kind.BALLAD -> { if (k == 0) put(x, u, kick(), 1.2); if (k == 2) put(x, u, snare()); put(x, u, hat(), 1.2); put(x, u + p / 2, hat(), 0.5) }
            }
            t += p; i++
        }
        for (n in x.indices) { val s = n / rate.toDouble(); x[n] += (0.05 * (sin(2 * PI * 220 * s) + sin(2 * PI * 277 * s) + sin(2 * PI * 330 * s))).toFloat() }
        return Song(x, beats)
    }

    /** Drums at no steady times at all. */
    fun loose(seconds: Double): FloatArray {
        val x = FloatArray((seconds * rate).toInt())
        var t = 0.2
        while (t < seconds) { put(x, t, listOf(kick(), snare(), hat())[chance.nextInt(3)], 0.3 + 0.7 * chance.nextDouble()); t += 0.25 + chance.nextDouble() }
        return x
    }

    companion object {
        fun quieter(x: FloatArray, db: Int) = FloatArray(x.size) { (x[it] * 10.0.pow(db / 20.0)).toFloat() }

        fun le(vararg parts: Pair<Long, Int>): ByteArray = ByteArrayOutputStream().apply { parts.forEach { (v, n) -> repeat(n) { write((v shr (8 * it)).toInt()) } } }.toByteArray()
        fun fmt(code: Int, channels: Int, rate: Long, bits: Int, block: Int = channels * bits / 8) =
            le(code.toLong() to 2, channels.toLong() to 2, rate to 4, rate * block to 4, block.toLong() to 2, bits.toLong() to 2)
        fun chunk(tag: String, data: ByteArray, size: Long = data.size.toLong()) =
            tag.toByteArray() + le(size to 4) + data + ByteArray((size and 1).toInt().coerceAtMost(1))
        fun riff(vararg chunks: ByteArray) = "RIFF".toByteArray() + le(0L to 4) + "WAVE".toByteArray() + chunks.fold(ByteArray(0)) { a, b -> a + b }

        /** [x] as a WAV file, the same on each channel. */
        fun wav(x: FloatArray, rate: Int = BeatMath.RATE, channels: Int = 1, bits: Int = 16, float: Boolean = false): ByteArray {
            val d = ByteArrayOutputStream(x.size * channels * bits / 8)
            for (v in x) {
                val c = v.toDouble().coerceIn(-1.0, 1.0)
                val n: Long = when {
                    float && bits == 64 -> java.lang.Double.doubleToLongBits(c)
                    float -> java.lang.Float.floatToIntBits(c.toFloat()).toLong()
                    bits == 8 -> (c * 127).toLong() + 128
                    else -> (c * ((1L shl (bits - 1)) - 1)).toLong()
                }
                repeat(channels) { d.write(le(n to bits / 8)) }
            }
            return riff(chunk("fmt ", fmt(if (float) 3 else 1, channels, rate.toLong(), bits)), chunk("data", d.toByteArray()))
        }
    }
}
