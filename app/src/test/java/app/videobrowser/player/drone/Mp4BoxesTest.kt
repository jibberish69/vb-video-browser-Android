package app.videobrowser.player.drone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** 🛩 What is read out of a video's own file, however it is damaged (docs/ROADMAP-5.md §6.3). */
class Mp4BoxesTest {
    private fun read(b: ByteArray) = Mp4Boxes.read(DroneKit.Bytes(b))

    @Test fun placeTimeAndTracks() {
        val m = read(DroneKit.mp4(place = "+47.1234+008.1234+512.1/", format = "djmd", samples = listOf(byteArrayOf(1))))
        assertEquals(471_234_000 to 81_234_000, m.place)
        assertEquals(1_765_800_000_000, m.createdMs)
        assertEquals(60_000L, m.durationMs)
        assertEquals(listOf("vide" to "hvc1", "meta" to "djmd"), m.tracks.map { it.handler to it.format })
        assertNotNull(m.djmd)
        assertNull(read(DroneKit.mp4()).djmd)
        assertNull(read(DroneKit.mp4()).place)
    }

    @Test fun placesHoweverTheyAreWritten() {
        assertEquals(-335_000_000 to 1_512_500_000, Mp4Boxes.iso6709("-33.5+151.25/"))
        assertEquals("degrees and minutes", 475_000_000 to -82_500_000, Mp4Boxes.iso6709("+4730.0-00815.0/"))
        assertEquals("and seconds", 475_100_000 to 82_500_000, Mp4Boxes.iso6709("+473036.0+0081500.0/"))
        assertEquals("a longitude not padded", 471_234_000 to 81_234_000, Mp4Boxes.iso6709("+47.1234+8.1234/"))
        assertEquals(-471_234_000 to -781_234_000, Mp4Boxes.iso6709("-47.1234-78.1234+12.0/"))
        assertEquals(71_000_000 to 1_781_000_000, Mp4Boxes.iso6709("+7.1+178.1/"))
        for (s in listOf("", "/", "+47.0+0815.0/", "+473.0+08.0/", "+47.0+181.0/", "+47", "47.0,8.0", "+99.0+008.0/", "+00.0000+000.0000/", "+471.0+008.0/", "+" + "4".repeat(500))) assertNull(s, Mp4Boxes.iso6709(s))
    }

    @Test(timeout = 60_000) fun damagedFilesNeitherFailNorHang() {
        val good = DroneKit.mp4(place = "+47.1234+008.1234/", format = "djmd", samples = List(4) { ByteArray(20) { it.toByte() } })
        fun all(b: ByteArray) { val m = read(b); m.tracks.forEach { t -> m.samples(t, 500) { _, _ -> true } } }
        for (n in good.indices) all(good.copyOf(n))
        val r = Random(11)
        repeat(3_000) { all(good.copyOf().also { b -> repeat(1 + r.nextInt(4)) { b[r.nextInt(b.size)] = r.nextInt().toByte() } }) }
        repeat(200) { all(r.nextBytes(3_000)) }
        // Boxes in boxes in boxes, and very many of them.
        var deep = DroneKit.box("stbl"); repeat(200) { deep = DroneKit.box("stbl", deep) }
        all(DroneKit.box("moov", DroneKit.box("trak", deep)))
        all(DroneKit.box("moov", *Array(100_000) { DroneKit.box("trak") }).also { assertTrue(read(it).tracks.size <= 32) })
        all(ByteArray(0))
    }

    @Test fun tablesThatClaimTooMuch() {
        fun with(stsz: ByteArray, stco: ByteArray) = DroneKit.box("moov", DroneKit.box("trak", DroneKit.box("mdia", DroneKit.box("mdhd", DroneKit.ints(0, 0, 0, 1000, 0, 0)),
            DroneKit.box("minf", DroneKit.box("stbl", DroneKit.box("stts", DroneKit.ints(0, 1, 2, 500)), DroneKit.box("stsc", DroneKit.ints(0, 1, 1, 2, 1)), stsz, stco)))))
        fun ok(b: ByteArray): Boolean { val m = read(b); return m.samples(m.tracks[0], 500) { _, _ -> true } }
        assertTrue(ok(with(DroneKit.box("stsz", DroneKit.ints(0, 4, 2)), DroneKit.box("stco", DroneKit.ints(0, 1, 0)))))
        assertFalse("more sizes than there's room for", ok(with(DroneKit.box("stsz", DroneKit.ints(0, 0, 1_000_000)), DroneKit.box("stco", DroneKit.ints(0, 1, 0)))))
        assertFalse("a sample past the end", ok(with(DroneKit.box("stsz", DroneKit.ints(0, 4, 2)), DroneKit.box("stco", DroneKit.ints(0, 1, 1_000_000)))))
        assertFalse(ok(with(DroneKit.box("stsz", DroneKit.ints(0, 4, -1)), DroneKit.box("stco", DroneKit.ints(0, 1, 0)))))
    }

    /* ---------- djmd: a made-up layout, as no real one is known yet ---------- */

    private val layout = DjmdReader.Layout(lat = intArrayOf(3, 1), lon = intArrayOf(3, 2), height = intArrayOf(4), radians = true)

    /** {1: name, 3: {1: lat, 2: lon (radians)}, 4: height (float)}. */
    private fun sample(name: String?, lat: Double, lon: Double, h: Float): ByteArray {
        val place = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).put(0x09).putDouble(Math.toRadians(lat)).put(0x11).putDouble(Math.toRadians(lon)).array()
        val head = name?.let { byteArrayOf(0x0A, it.length.toByte()) + it.toByteArray() } ?: ByteArray(0)
        return head + byteArrayOf(0x10, 0x96.toByte(), 0x01, 0x1A, 18) + place + ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(0x25).putFloat(h).array()
    }

    @Test fun djmdOnlyForAModelThatIsKnown() {
        val m = read(DroneKit.mp4(format = "djmd", samples = listOf(sample("dvtm_test.proto", 47.0, 8.0, 12.5f), sample(null, 47.001, 8.0, 13f))))
        assertTrue("none is verified yet", DjmdReader.KNOWN.isEmpty())
        assertNull(DjmdReader.read(m))
        assertNull(DjmdReader.read(m, mapOf("dvtm_other.proto" to layout)))
        assertEquals(listOf(FlightSample(0, 470_000_000, 80_000_000, 125), FlightSample(500, 470_010_000, 80_000_000, 130)), DjmdReader.read(m, mapOf("dvtm_test.proto" to layout)))
    }

    @Test fun damagedSamplesAreNothing() {
        val s = sample("dvtm_test.proto", 47.0, 8.0, 12.5f)
        val r = Random(2)
        repeat(5_000) { DjmdReader.Proto.number(s.copyOf().also { b -> b[r.nextInt(b.size)] = r.nextInt().toByte() }.copyOf(r.nextInt(s.size + 1)), intArrayOf(3, 1)) }
        assertNull(DjmdReader.Proto.number(byteArrayOf(0x1A, 0x7F, 1), intArrayOf(3, 1)))
        assertNull("no end to it", DjmdReader.Proto.number(ByteArray(50) { -1 }, intArrayOf(1)))
    }
}
