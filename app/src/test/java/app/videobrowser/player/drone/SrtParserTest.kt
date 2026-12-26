package app.videobrowser.player.drone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.random.Random

/** 🛩 A drone's .SRT, both ways DJI writes it, and files that aren't what they say (docs/ROADMAP-5.md §6.3). */
class SrtParserTest {
    private fun parse(s: String, max: Long = SrtParser.MAX_BYTES) = SrtParser.parse(s.byteInputStream(Charsets.ISO_8859_1), max)

    @Test fun theBracketedStyle() {
        val t = parse(DroneKit.srt(10_000, stepMs = 33) { ms -> DroneKit.At(47.123456, 8.123456 + ms / 1e6, ms / 100.0 / 10, pitch = -30.0) })!!
        assertEquals("two a second", 20, t.samples.size)
        val s = t.samples[0]
        assertEquals(471_234_560, s.lat)
        assertEquals(81_234_560, s.lon)
        assertEquals("not the absolute height", 0, s.height)
        assertEquals(-300, s.pitch)
        assertEquals(FlightSample.NONE, s.speed)
        assertTrue(t.samples.zipWithNext().all { (a, b) -> b.t - a.t in 400..600 })
        assertEquals(10_000L, t.endMs)
    }

    @Test fun theOlderStyleHasLongitudeFirst() {
        val t = parse("""
            1
            00:00:01,000 --> 00:00:02,000
            F/2.8, SS 206.14, ISO 150, EV 0, GPS (8.1234, 47.1234, 18), D 24.1m, H 25.3m, H.S 3.2m/s, V.S 0.4m/s

            2
            00:00:02,000 --> 00:00:03,000
            HOME(1.0,2.0) GPS(8.1235,-47.1235,18) D 9.9m H -1.5m H.S 0.0m/s
        """.trimIndent())!!
        assertEquals(FlightSample(1000, 471_234_000, 81_234_000, 253, 320), t.samples[0])
        assertEquals(FlightSample(2000, -471_235_000, 81_235_000, -15, 0), t.samples[1])
    }

    @Test fun aPlainAltitudeIsNoHeightAboveTheTakeoff() {
        val t = parse("1\n00:00:00,000 --> 00:00:00,033\n[latitude: 47.5] [longitude: 8.5] [altitude: 525.0]\n")!!
        assertTrue(t.samples[0].hasFix)
        assertEquals(FlightSample.NONE, t.samples[0].height)
    }

    /** The Phantoms' way: longitude first, and the height as BAROMETER. */
    @Test fun thePhantomStyle() {
        val t = parse("1\n00:00:01,000 --> 00:00:02,000\nHOME(8.1000,47.1000) 2026.12.20 14:11:51\nGPS(8.1234,47.1234,16) BAROMETER:21.9\nISO:100 Shutter:60 EV: Fnum:2.2\n\n" +
            "2\n00:00:02,000 --> 00:00:03,000\nGPS(8.1235,47.1235,16) BAROMETER:-3.4\n")!!
        assertEquals(FlightSample(1000, 471_234_000, 81_234_000, 219), t.samples[0])
        assertEquals(-34, t.samples[1].height)
    }

    @Test fun missingFieldsWindowsLinesAndNoFix() {
        val t = parse("\uFEFF1\r\n00:00:00,000 --> 00:00:00,500\r\n<font size=\"28\">[iso: 100] [latitude: 0.000000] [longtitude: 0.000000] [rel_alt: 1.200 abs_alt: 400.0]</font>\r\n\r\n" +
            "2\r\n00:00:00.500 --> 00:00:01.000\r\n[iso: 100]\r\n\r\n" +
            "3\r\n00:00:01,000 --> 00:00:01,500\r\n[latitude : 47.5] [longtitude : 8.5]\r\n")!!
        assertEquals(2, t.samples.size)
        assertFalse("0,0 is no GPS yet", t.samples[0].hasFix)
        assertEquals("heights still count", 12, t.samples[0].height)
        assertEquals("nothing known there", 1000L, t.samples[1].t)
        assertEquals(FlightSample.NONE, t.samples[1].height)
        assertTrue(t.samples[1].hasFix)
    }

    @Test fun aDriftIsStretchedAndAnotherVideosFileRefused() {
        val t = parse(DroneKit.srt(100_000) { DroneKit.At(47.0, 8.0, 10.0) })!!
        assertEquals("the same length: as it is", t.samples, SrtParser.fit(t, 100_400))
        val f = SrtParser.fit(t, 103_000)!!
        assertEquals(51_500L, f[100].t)
        assertEquals("nothing past the video's end", true, SrtParser.fit(t, 98_000)!!.last().t <= 98_000)
        assertNull(SrtParser.fit(t, 200_000))
        assertNull(SrtParser.fit(t, 50_000))
        assertEquals("length not known", t.samples, SrtParser.fit(t, 0))
    }

    @Test fun whatIsNoDronesFileIsNone() {
        assertNull(parse(""))
        assertNull(parse("1\n00:00:01,000 --> 00:00:02,000\nHello there\n"))
        assertNull(parse("[latitude: 47.0] [longitude: 8.0] with no times"))
        assertNull(parse("1\n99:99:99,999 --> 00:00:00,000\n[latitude: 47.0] [longitude: 8.0]\n"))
        val r = Random(5)
        repeat(50) { SrtParser.parse(r.nextBytes(20_000).inputStream()) }
    }

    @Test fun hostileFiguresAreNotTaken() {
        val t = parse("1\n00:00:00,000 --> 90:00:00,000\n[latitude: 947.0] [longitude: 8.0] [rel_alt: 99999999999999999999.0] [gb_pitch: ----] [latitude: 1e999]\n")!!
        assertFalse(t.samples[0].hasFix)
        assertEquals(FlightSample.NONE, t.samples[0].height)
        assertEquals("an end far past its start isn't the length", 0L, t.endMs)
    }

    /** Endless, with no line end at all: read in a fixed buffer, and given up on at the limit. */
    @Test fun sizesAreBounded() {
        var given = 0L
        val endless = object : InputStream() {
            override fun read(): Int = 'x'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int { b.fill('x'.code.toByte(), off, off + len); given += len; return len }
        }
        assertNull(SrtParser.parse(endless, 5_000_000))
        assertTrue("$given", given < 5_200_000)
        assertNull("stopped", SrtParser.parse(endless, stop = { given > 6_000_000 }))
        val s = DroneKit.srt(5_000) { DroneKit.At(47.0, 8.0, 10.0) }
        assertNotNull(parse(s, s.length.toLong()))
        assertNull(parse(s, s.length - 1L))
        // A line longer than is kept: what comes after it is still read.
        assertEquals(1, parse("1\n00:00:00,000 --> 00:00:00,500\n${"y".repeat(100_000)}\n[latitude: 47.0] [longitude: 8.0]\n")!!.samples.size)
    }

    /* ---------- as bytes ---------- */

    @Test fun aFlightSurvivesBeingSaved() {
        val f = Flight(FlightSource.SRT, listOf(FlightSample(0, 1, -2, 3, 4, -900), FlightSample(500), FlightSample(1000, height = -12)), 77, Flight.SUGGESTED)
        val b = FlightCodec.decode(FlightCodec.encode(f))!!
        assertEquals(f.samples, b.samples)
        assertEquals(listOf(FlightSource.SRT, 77L, Flight.SUGGESTED), listOf(b.source, b.stamp, b.flags))
        assertEquals(77L, FlightCodec.header(FlightCodec.encode(f).copyOf(FlightCodec.HEADER))!!.stamp)
        assertTrue("a request takes the longest, as base64 (1 MiB)", (FlightCodec.MAX_BYTES + 2) / 3 * 4 + 200 <= 1 shl 20)
    }

    @Test fun damagedBytesAreRefused() {
        val good = FlightCodec.encode(Flight(FlightSource.PC, listOf(FlightSample(0, 1, 2), FlightSample(500, 1, 2))))
        for (n in good.indices) assertNull("cut at $n", FlightCodec.decode(good.copyOf(n)))
        assertNull(FlightCodec.decode(good + 0))
        fun with(at: Int, vararg v: Int) = good.copyOf().also { v.forEachIndexed { i, x -> it[at + i] = x.toByte() } }
        assertNull("another kind of file", FlightCodec.decode(with(0, 1)))
        assertNull("a later version", FlightCodec.decode(with(4, 9)))
        assertNull("an unknown source", FlightCodec.decode(with(5, 99)))
        assertNull("a count it hasn't the bytes for", FlightCodec.decode(with(16, 0x7F, 0xFF, 0xFF, 0xFF)))
        assertNull(FlightCodec.decode(with(16, 0xFF, 0xFF, 0xFF, 0xFF)))
        assertNull("times out of order", FlightCodec.decode(with(38, 0, 0, 0, 0)))
        assertNull("no place on Earth", FlightCodec.decode(with(24, 0x7F)))
        val r = Random(3)
        repeat(300) { FlightCodec.decode(good.copyOf().also { b -> repeat(3) { b[r.nextInt(b.size)] = r.nextInt().toByte() } }) }
    }
}
