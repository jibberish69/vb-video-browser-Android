package app.videobrowser.player.drone

import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 🛩 Where a drone was at one moment of its video, as kept on the phone (docs/ROADMAP-5.md §6.6):
 * [t] in milliseconds of the video, [lat] and [lon] in 1e-7 degrees, [height] above the takeoff
 * point in decimetres, [speed] over the ground in cm/s, [pitch] of the gimbal in tenths of a
 * degree (-900: straight down). Each is [NONE] when the file didn't say.
 *
 * This file holds everything VB Desk needs to read a drone's `.SRT` and send it to the phone
 * ([SrtParser], [FlightCodec]): plain Kotlin, nothing of Android in it.
 */
data class FlightSample(val t: Long, val lat: Int = NONE, val lon: Int = NONE, val height: Int = NONE, val speed: Int = NONE, val pitch: Int = NONE) {
    /** A place is known (GPS was there). */
    val hasFix: Boolean get() = lat != NONE && lon != NONE
    val latDeg: Double get() = lat / 1e7
    val lonDeg: Double get() = lon / 1e7
    val heightM: Double get() = height / 10.0
    val speedMs: Double get() = speed / 100.0
    val pitchDeg: Double get() = pitch / 10.0

    companion object {
        const val NONE = Int.MIN_VALUE

        /** A place in 1e-7 degrees, or null when it's none on Earth, or 0,0 (how DJI writes "no GPS yet"). */
        fun place(lat: Double, lon: Double): Pair<Int, Int>? {
            if (!lat.isFinite() || !lon.isFinite() || abs(lat) > 90 || abs(lon) > 180) return null
            if (abs(lat) < 1e-6 && abs(lon) < 1e-6) return null
            return (lat * 1e7).roundToInt() to (lon * 1e7).roundToInt()
        }

        /** [v] times [scale] as kept, or [NONE] outside what a drone can do ([limit], unscaled). */
        internal fun number(v: Double?, scale: Int, limit: Double): Int =
            if (v == null || !v.isFinite() || abs(v) > limit) NONE else (v * scale).roundToInt()
    }
}

/**
 * 🛩 Reads the `.SRT` a DJI drone writes next to its videos (docs/ROADMAP-5.md §6.3), both ways it
 * has been written: a cue per frame with `[latitude: ..] [longitude: ..] [rel_alt: .. abs_alt: ..]`
 * (and sometimes `[gb_pitch: ..]`), and the older `GPS(longitude,latitude,..) .. H 25.3m, H.S 3.2m/s`, or
 * the Phantoms' `GPS(..) BAROMETER:21.9`. A plain `[altitude: ..]` may be above the sea, so it is no height.
 *
 * The file is anyone's: it is read in one pass with a fixed buffer, long lines are cut, and past
 * [MAX_BYTES] it isn't read at all. What isn't known is skipped.
 */
object SrtParser {
    /** A frame-by-frame file of a very long flight is some tens of MB. */
    const val MAX_BYTES = 192L * 1024 * 1024
    private const val MAX_LINE = 4096
    /** Two samples a second. */
    const val STEP_MS = 500L
    /** The longest video samples are kept for (it's also what fits in one `/v1/flight/put`). */
    const val MAX_MS = 6 * 60 * 60_000L

    /** What a file says: its [samples], and where its last cue ends. */
    class Track(val samples: List<FlightSample>, val endMs: Long)

    /** Null when it isn't a drone's file (no cue says anything known) or is past [maxBytes]. The caller closes [input]. */
    fun parse(input: InputStream, maxBytes: Long = MAX_BYTES, stop: () -> Boolean = { false }): Track? {
        val out = ArrayList<FlightSample>()
        val cue = Cue()
        var end = 0L
        var bucket = -1L
        var taking = false
        fun close() { if (taking) cue.sample()?.let { out += it }; taking = false }
        val whole = lines(input, maxBytes, stop) { line ->
            val times = times(line)
            when {
                times != null -> {
                    close()
                    val (a, b) = times
                    // (An end far past its start is a mistake in the file, not the video's length.)
                    end = max(end, if (b in a..a + 10_000) b else a)
                    if (a / STEP_MS > bucket && a < MAX_MS) { bucket = a / STEP_MS; cue.start(a); taking = true }
                }
                taking -> cue.read(line)
            }
        }
        close()
        return if (whole && out.isNotEmpty()) Track(out, end) else null
    }

    /**
     * [track]'s samples in the time of a video of [videoMs]: as they are when the two agree to 1 %,
     * stretched when they drift further apart, and null past 5 % (another video's file: DJI starts
     * its numbers again on each card). 0: the video's length isn't known.
     */
    fun fit(track: Track, videoMs: Long): List<FlightSample>? {
        if (videoMs <= 0) return track.samples
        if (!fits(track.endMs, videoMs)) return null
        val off = abs(track.endMs - videoMs)
        if (off <= max(videoMs / 100, 250) || track.endMs <= 0) return track.samples.filter { it.t <= videoMs }
        val by = videoMs.toDouble() / track.endMs
        return track.samples.map { it.copy(t = (it.t * by).roundToLong()) }.distinctBy { it.t }
    }

    /** Whether a file whose last cue ends at [endMs] can be of a video of [videoMs] (both known). */
    fun fits(endMs: Long, videoMs: Long): Boolean = abs(endMs - videoMs) <= max(videoMs / 20, 1_500)

    /** The cue being read. */
    private class Cue {
        private var t = 0L
        private var place: Pair<Int, Int>? = null
        private var lat: Double? = null
        private var lon: Double? = null
        private var height: Double? = null
        private var speed: Double? = null
        private var pitch: Double? = null

        fun start(at: Long) { t = at; place = null; lat = null; lon = null; height = null; speed = null; pitch = null }

        fun read(line: String) {
            if (lat == null) lat = field(line, "latitude")
            // (Some DJI firmware spells it so.)
            if (lon == null) lon = field(line, "longitude") ?: field(line, "longtitude")
            if (height == null) height = field(line, "rel_alt") ?: (OLD_HEIGHT.find(line) ?: BAROMETER.find(line))?.groupValues?.get(1)?.toDoubleOrNull()
            if (pitch == null) pitch = field(line, "gb_pitch")
            if (speed == null) speed = OLD_SPEED.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
            // Longitude first in this one.
            if (place == null) OLD_GPS.find(line)?.let { m -> place = FlightSample.place(m.groupValues[2].toDoubleOrNull() ?: Double.NaN, m.groupValues[1].toDoubleOrNull() ?: Double.NaN) }
        }

        fun sample(): FlightSample? {
            val la = lat; val lo = lon
            val at = if (la != null && lo != null) FlightSample.place(la, lo) else place
            val s = FlightSample(
                t, at?.first ?: FlightSample.NONE, at?.second ?: FlightSample.NONE,
                FlightSample.number(height, 10, 3_000.0), FlightSample.number(speed?.takeIf { it >= 0 }, 100, 300.0), FlightSample.number(pitch, 10, 180.0),
            )
            return s.takeIf { it.hasFix || it.height != FlightSample.NONE || (la != null && lo != null) }
        }
    }

    private const val NUM = "(-?\\d{1,6}(?:\\.\\d{1,12})?)"
    private val OLD_GPS = Regex("(?<![A-Za-z])GPS\\s?\\(\\s?$NUM\\s?,\\s?$NUM")
    private val OLD_HEIGHT = Regex("(?<![A-Za-z.])H[: ]?\\s?$NUM\\s?m(?![A-Za-z/])")
    private val BAROMETER = Regex("(?<![A-Za-z_])BAROMETER\\s?:\\s?$NUM")
    private val OLD_SPEED = Regex("(?<![A-Za-z.])H\\.S[: ]?\\s?$NUM\\s?m/s")

    /** The number after `[name]:` in [line], or null. */
    internal fun field(line: String, name: String): Double? {
        var from = 0
        while (true) {
            val at = line.indexOf(name, from)
            if (at < 0) return null
            var i = at + name.length
            from = i
            if (at > 0 && (line[at - 1].isLetterOrDigit() || line[at - 1] == '_')) continue
            while (i < line.length && line[i] == ' ') i++
            if (i >= line.length || line[i] != ':') continue
            i++
            while (i < line.length && line[i] == ' ') i++
            val s = i
            while (i < line.length && i - s < 24 && (line[i].isAsciiDigit() || line[i] == '.' || line[i] == '-' || line[i] == '+')) i++
            line.substring(s, i).toDoubleOrNull()?.let { return it }
        }
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'

    private val TIMES = Regex("^\\s{0,8}(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s{0,8}-->\\s{0,8}(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")

    private fun times(line: String): Pair<Long, Long>? {
        if (!line.contains("-->")) return null
        val g = TIMES.find(line)?.groupValues ?: return null
        fun at(i: Int) = ((g[i].toLong() * 60 + g[i + 1].toLong()) * 60 + g[i + 2].toLong()) * 1000 + g[i + 3].padEnd(3, '0').toLong()
        return at(1) to at(5)
    }

    /** Each line (cut at [MAX_LINE]), whatever ends it. False when there was more than [maxBytes], or it was stopped. */
    private fun lines(input: InputStream, maxBytes: Long, stop: () -> Boolean, each: (String) -> Unit): Boolean {
        val buf = ByteArray(1 shl 16)
        val line = ByteArray(MAX_LINE)
        var n = 0
        var total = 0L
        while (true) {
            if (stop()) return false
            val got = input.read(buf)
            if (got < 0) break
            total += got
            if (total > maxBytes) return false
            for (i in 0 until got) {
                val b = buf[i]
                if (b == '\n'.code.toByte() || b == '\r'.code.toByte()) {
                    if (n > 0) each(String(line, 0, n, Charsets.ISO_8859_1))
                    n = 0
                } else if (n < MAX_LINE) line[n++] = b
            }
        }
        if (n > 0) each(String(line, 0, n, Charsets.ISO_8859_1))
        return true
    }
}

/** 🛩 Where flight data came from, the least to go by first. [code] is what is saved: never renumber one. */
enum class FlightSource(val code: Int) {
    /** Looked, and there was nothing. */
    NONE(0),
    /** Only where the video starts (the MP4's own location). */
    LOCATION(1),
    DJMD(2),
    /** An `.SRT` on the PC, sent by VB Desk. */
    PC(3),
    SRT(4);

    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } }
}

/**
 * 🛩 One video's flight as saved. [stamp] says what it was made from (another one: worth reading
 * again); [flags] what was done with it ([MAIN_DONE], [SUGGESTED], [SRT_BAD]).
 */
class Flight(val source: FlightSource, val samples: List<FlightSample>, val stamp: Long = 0, val flags: Int = 0) {
    fun has(flag: Int) = flags and flag != 0
    fun copy(stamp: Long = this.stamp, flags: Int = this.flags) = Flight(source, samples, stamp, flags)

    companion object {
        /** The Main part was set from it, or turned down, or there was one already. */
        const val MAIN_DONE = 1
        const val SUGGESTED = 2
        /** There was an `.SRT`, and it couldn't be read. */
        const val SRT_BAD = 4
    }
}

/**
 * 🛩 A [Flight] as bytes: what `filesDir/flight` holds, and what VB Desk sends in
 * `/v1/flight/put` (base64; its stamp and flags are ignored there). Big-endian: `VBFL`, version,
 * source, flags, 0, stamp (8), count (4), then per sample time (4), latitude (4), longitude (4),
 * height (2), speed (2), pitch (2), the smallest value of each meaning "not known".
 */
object FlightCodec {
    private const val MAGIC = 0x5642464C
    private const val VERSION: Byte = 1
    const val HEADER = 20
    const val SAMPLE = 18
    const val MAX_SAMPLES = (SrtParser.MAX_MS / SrtParser.STEP_MS).toInt()
    const val MAX_BYTES = HEADER + MAX_SAMPLES * SAMPLE

    fun encode(f: Flight): ByteArray {
        val s = f.samples.take(MAX_SAMPLES)
        val b = ByteBuffer.allocate(HEADER + s.size * SAMPLE)
        b.putInt(MAGIC).put(VERSION).put(f.source.code.toByte()).put(f.flags.toByte()).put(0).putLong(f.stamp).putInt(s.size)
        for (p in s) b.putInt(p.t.toInt()).putInt(p.lat).putInt(p.lon).putShort(short(p.height)).putShort(short(p.speed)).putShort(short(p.pitch))
        return b.array()
    }

    /** Null for anything but a whole, sane flight: times in order, places on Earth. */
    fun decode(bytes: ByteArray): Flight? {
        val head = header(bytes) ?: return null
        val b = ByteBuffer.wrap(bytes)
        val n = b.getInt(16)
        if (n !in 0..MAX_SAMPLES || bytes.size != HEADER + n * SAMPLE) return null
        b.position(HEADER)
        val out = ArrayList<FlightSample>(n)
        var last = -1L
        repeat(n) {
            val t = b.getInt().toLong()
            val lat = b.getInt(); val lon = b.getInt()
            if (t <= last || t > SrtParser.MAX_MS) return null
            last = t
            val fix = lat != FlightSample.NONE && lon != FlightSample.NONE
            if (fix && (lat !in -900_000_000..900_000_000 || lon !in -1_800_000_000..1_800_000_000)) return null
            out += FlightSample(t, if (fix) lat else FlightSample.NONE, if (fix) lon else FlightSample.NONE, int(b.getShort()), int(b.getShort()), int(b.getShort()))
        }
        return Flight(head.source, out, head.stamp, head.flags)
    }

    /** All but the samples (none are read), from the first [HEADER] bytes. */
    fun header(bytes: ByteArray): Flight? {
        if (bytes.size < HEADER) return null
        val b = ByteBuffer.wrap(bytes)
        if (b.getInt(0) != MAGIC || b.get(4) != VERSION) return null
        val source = FlightSource.of(b.get(5).toInt()) ?: return null
        return Flight(source, emptyList(), b.getLong(8), b.get(6).toInt() and 0xFF)
    }

    private fun short(v: Int): Short = if (v == FlightSample.NONE) Short.MIN_VALUE else v.coerceIn(-32_767, 32_767).toShort()
    private fun int(v: Short): Int = if (v == Short.MIN_VALUE) FlightSample.NONE else v.toInt()
}
