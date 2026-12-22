package app.videobrowser.player.drone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Locale

/** 🛩 What the drone tests are made from: .SRT texts as DJI writes them, flights, and small MP4s. */
internal object DroneKit {
    data class At(val lat: Double, val lon: Double, val height: Double, val pitch: Double? = null)

    private fun time(ms: Long) = String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    /** The bracketed style, a cue every [stepMs]. */
    fun srt(lengthMs: Long, stepMs: Long = 500, at: (Long) -> At): String = buildString {
        var n = 1
        var t = 0L
        while (t < lengthMs) {
            val e = minOf(t + stepMs, lengthMs)
            val p = at(t)
            append(n).append('\n').append(time(t)).append(" --> ").append(time(e)).append('\n')
            append("<font size=\"28\">FrameCnt: $n, DiffTime: ${stepMs}ms\n2026-12-20 14:30:05.123\n")
            append(String.format(Locale.US, "[iso: 100] [shutter: 1/1000.0] [fnum: 1.7] [latitude: %.6f] [longitude: %.6f] [rel_alt: %.3f abs_alt: %.3f]", p.lat, p.lon, p.height, p.height + 480))
            p.pitch?.let { append(String.format(Locale.US, " [gb_yaw: 12.0 gb_pitch: %.1f gb_roll: 0.0]", it)) }
            append(" </font>\n\n")
            n++; t = e
        }
    }

    /** Metres north in degrees. */
    fun north(m: Double) = m / 111_195.08

    /** A flight's samples, two a second, from height (m), metres north, and pitch at each moment (seconds). */
    fun flight(seconds: Int, height: (Double) -> Double?, north: (Double) -> Double? = { 0.0 }, pitch: (Double) -> Double? = { null }): List<FlightSample> =
        List(seconds * 2) { i ->
            val s = i / 2.0
            val at = north(s)?.let { FlightSample.place(47.0 + DroneKit.north(it), 8.0) }
            FlightSample(i * 500L, at?.first ?: FlightSample.NONE, at?.second ?: FlightSample.NONE,
                FlightSample.number(height(s), 10, 3000.0), pitch = FlightSample.number(pitch(s), 10, 180.0))
        }

    /** Metres flown by [s] at [speed] m/s, starting at [from]. */
    fun flown(s: Double, from: Double, speed: Double) = maxOf(0.0, s - from) * speed

    /** Up from the ground at 2 m/s from the 5th second, along from the 10th, down again to land 5 s before the end. */
    fun whole(seconds: Int, top: Double = 40.0) = flight(seconds,
        height = { s -> minOf(top, maxOf(0.0, (s - 5) * 2), maxOf(0.0, (seconds - 5 - s) * 2)) },
        north = { s -> flown(minOf(s, seconds - 20.0), 10.0, 5.0) })

    /* ---------- MP4 ---------- */

    fun box(kind: String, vararg parts: ByteArray): ByteArray {
        val body = join(*parts)
        return ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(kind.toByteArray(Charsets.ISO_8859_1)).put(body).array()
    }
    fun join(vararg parts: ByteArray) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
    fun ints(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 4).also { b -> v.forEach { b.putInt(it) } }.array()

    /** Filmed at [createdMs], [place] as ISO 6709; with [samples] in a data track of [format] (one every 500 ms). */
    fun mp4(createdMs: Long = 1_765_800_000_000, durationMs: Int = 60_000, place: String? = null, format: String? = null, samples: List<ByteArray> = emptyList()): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(), ints(0))
        val media = join(*samples.toTypedArray())
        val mdat = box("mdat", media)
        val mvhd = box("mvhd", ints(0, (createdMs / 1000 + 2_082_844_800L).toInt(), 0, 1000, durationMs), ByteArray(80))
        fun track(handler: String, entry: String, vararg tables: ByteArray) = box("trak", box("mdia",
            box("mdhd", ints(0, 0, 0, 1000, durationMs, 0)), box("hdlr", ints(0, 0), handler.toByteArray(), ByteArray(13)),
            box("minf", box("stbl", box("stsd", ints(0, 1), box(entry, ByteArray(8))), *tables))))
        val udta = place?.let { box("udta", box("\u00a9xyz", byteArrayOf(0, it.length.toByte(), 0x15, 0xC7.toByte()), it.toByteArray())) } ?: ByteArray(0)
        val data = format?.let {
            track("meta", it, box("stts", ints(0, 1, samples.size, 500)), box("stsc", ints(0, 1, 1, samples.size, 1)),
                box("stsz", ints(0, 0, samples.size, *samples.map { s -> s.size }.toIntArray())), box("stco", ints(0, 1, ftyp.size + 8)))
        } ?: ByteArray(0)
        return join(ftyp, mdat, box("moov", mvhd, track("vide", "hvc1"), data, udta))
    }

    class Bytes(private val b: ByteArray) : ByteSource {
        override val size get() = b.size.toLong()
        override fun read(at: Long, into: ByteArray, offset: Int, length: Int): Int {
            if (at >= b.size) return -1
            val n = minOf(length, b.size - at.toInt())
            b.copyInto(into, offset, at.toInt(), at.toInt() + n)
            return n
        }
    }
}
