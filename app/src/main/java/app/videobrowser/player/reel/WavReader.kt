package app.videobrowser.player.reel

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * 🌊 Mixes any sound to mono at [BeatMath.RATE], a piece at a time: each new sample is the average
 * of the old ones it covers, which is all that finding beats needs.
 */
internal class Mono(rate: Int, private val channels: Int, private val out: BeatMath.Listener) {
    init {
        require(rate in MIN_RATE..MAX_RATE) { "rate" }
        require(channels in 1..MAX_CHANNELS) { "channels" }
    }

    /** One old sample lasts this many new ones. */
    private val step = BeatMath.RATE.toDouble() / rate
    private val buffer = FloatArray(4096)
    private var n = 0
    private var covered = 0.0
    private var sum = 0.0
    private var mix = 0f
    private var channel = 0

    val full: Boolean get() = out.full

    /** One sample of the next channel. */
    fun add(x: Float) {
        mix += if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        if (++channel < channels) return
        val v = mix / channels
        mix = 0f; channel = 0
        var left = step
        while (covered + left >= 1.0) {
            val take = 1.0 - covered
            put((sum + v * take).toFloat())
            left -= take
            covered = 0.0; sum = 0.0
        }
        covered += left; sum += v * left
    }

    private fun put(v: Float) {
        buffer[n++] = v
        if (n == buffer.size) flush()
    }

    fun flush() { out.feed(buffer, n); n = 0 }

    companion object {
        const val MIN_RATE = 4_000
        const val MAX_RATE = 384_000
        const val MAX_CHANNELS = 8
    }
}

/**
 * 🌊 Reads a WAV file's sound (docs/ROADMAP-5.md §11.7): plain PCM of 8 to 32 bits, or 32 and 64 bit
 * floats, up to 8 channels. The file isn't trusted: every size in it is checked or only counted,
 * never made room for; nothing it says makes this read more than [MAX_SKIP] bytes before the
 * sound, look at more than [MAX_CHUNKS] of its pieces, or keep more than one small buffer.
 */
object WavReader {
    /** Not a WAV file, or not one this reads. Says what, never where or whose. */
    class Refused(why: String) : IOException(why)

    const val MAX_CHUNKS = 256
    /** Pictures and notes may come before the sound; more than this, and it's no song. */
    const val MAX_SKIP = 64L * 1024 * 1024

    /** What the file says it is. */
    data class Format(val channels: Int, val rate: Int, val bits: Int, val float: Boolean) {
        val frame: Int get() = channels * bits / 8
    }

    fun isWav(head: ByteArray): Boolean = head.size >= 12 && tag(head, 0) == "RIFF" && tag(head, 8) == "WAVE"

    /**
     * The beats' listener is fed the whole sound (or as much as it takes). A file cut short gives
     * what there is. Throws [Refused] when it can't be read, and stops soon after [stop] turns true.
     */
    fun read(input: InputStream, out: BeatMath.Listener, stop: () -> Boolean = { false }): Format {
        val head = ByteArray(12)
        if (!fill(input, head, 12) || !isWav(head)) throw Refused("not a WAV file")
        var format: Format? = null
        var skipped = 0L
        repeat(MAX_CHUNKS) {
            val h = ByteArray(8)
            if (stop()) throw Refused("stopped")
            if (!fill(input, h, 8)) throw Refused("no sound in it")
            // Unsigned: up to 4 GB is only ever counted down, never allocated.
            val size = u32(h, 4)
            when (tag(h, 0)) {
                "fmt " -> {
                    if (format != null || size < 16) throw Refused("bad format")
                    val f = ByteArray(min40(size))
                    if (!fill(input, f, f.size)) throw Refused("bad format")
                    format = format(f)
                    skipped += skip(input, size - f.size + (size and 1), MAX_SKIP - skipped, stop)
                }
                "data" -> {
                    val f = format ?: throw Refused("no format before the sound")
                    // A recorder that never went back to write the size leaves 0 or all ones: to the end of the file.
                    sound(input, f, if (size == 0L || size == 0xFFFF_FFFFL) Long.MAX_VALUE else size, out, stop)
                    return f
                }
                else -> skipped += skip(input, size + (size and 1), MAX_SKIP - skipped, stop)
            }
        }
        throw Refused("too many pieces")
    }

    private fun min40(size: Long) = if (size >= 40) 40 else 16

    private fun format(f: ByteArray): Format {
        var code = u16(f, 0)
        val channels = u16(f, 2)
        val rate = u32(f, 4)
        val block = u16(f, 12)
        val bits = u16(f, 14)
        // "Extensible": the real kind is the start of its GUID.
        if (code == 0xFFFE && f.size >= 40) code = u16(f, 24)
        if (channels !in 1..Mono.MAX_CHANNELS || rate !in Mono.MIN_RATE.toLong()..Mono.MAX_RATE.toLong()) throw Refused("odd channels or rate")
        val ok = (code == 1 && bits in setOf(8, 16, 24, 32)) || (code == 3 && bits in setOf(32, 64))
        if (!ok || block != channels * bits / 8) throw Refused("odd samples")
        return Format(channels, rate.toInt(), bits, code == 3)
    }

    private fun sound(input: InputStream, f: Format, size: Long, out: BeatMath.Listener, stop: () -> Boolean) {
        val mono = Mono(f.rate, f.channels, out)
        val bytes = f.bits / 8
        // Whole frames only: at most 8 channels of 8 bytes.
        val buffer = ByteArray(f.frame * 1024)
        var left = size
        while (left > 0 && !mono.full) {
            if (stop()) throw Refused("stopped")
            val want = minOf(left, buffer.size.toLong()).toInt()
            val got = readUpTo(input, buffer, want)
            val whole = got - got % f.frame
            var i = 0
            while (i < whole) { mono.add(sample(buffer, i, f)); i += bytes }
            left -= got
            if (got < want) break
        }
        mono.flush()
    }

    private fun sample(b: ByteArray, i: Int, f: Format): Float = when {
        f.float && f.bits == 64 -> java.lang.Double.longBitsToDouble(u32(b, i) or (u32(b, i + 4) shl 32)).toFloat()
        f.float -> java.lang.Float.intBitsToFloat(u32(b, i).toInt())
        f.bits == 8 -> ((b[i].toInt() and 0xFF) - 128) / 128f
        f.bits == 16 -> u16(b, i).toShort() / 32768f
        f.bits == 24 -> (((b[i + 2].toInt() shl 16) or u16(b, i)) / 8388608f)
        else -> u32(b, i).toInt() / 2147483648f
    }

    private fun tag(b: ByteArray, i: Int) = String(b, i, 4, Charsets.ISO_8859_1)
    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int) = u16(b, i).toLong() or (u16(b, i + 2).toLong() shl 16)

    private fun readUpTo(input: InputStream, b: ByteArray, n: Int): Int {
        var at = 0
        while (at < n) {
            val r = input.read(b, at, n - at)
            if (r < 0) break
            // (A stream that gives nothing without ending is read a byte at a time: that waits, or ends.)
            if (r == 0) { val one = input.read(); if (one < 0) break; b[at++] = one.toByte() } else at += r
        }
        return at
    }

    private fun fill(input: InputStream, b: ByteArray, n: Int): Boolean = try { readUpTo(input, b, n) == n } catch (_: EOFException) { false }

    /** Passes over [n] bytes, at most [most] of them; reads rather than trusts `skip`, which may go past the end. */
    private fun skip(input: InputStream, n: Long, most: Long, stop: () -> Boolean): Long {
        if (n > most) throw Refused("too much before the sound")
        val b = ByteArray(8192)
        var left = n
        while (left > 0) {
            if (stop()) throw Refused("stopped")
            val got = readUpTo(input, b, minOf(left, b.size.toLong()).toInt())
            if (got == 0) throw Refused("no sound in it")
            left -= got
        }
        return n
    }
}
