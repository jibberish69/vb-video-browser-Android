package app.videobrowser.player.reel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.Random

/** 🌊 WAV files read on the JVM, good and hostile (docs/ROADMAP-5.md §11.7). */
class WavReaderTest {
    private fun read(b: ByteArray): BeatMath.Track = read(ByteArrayInputStream(b))
    private fun read(i: InputStream): BeatMath.Track = BeatMath.Listener().also { WavReader.read(i, it) }.finish()
    private fun refused(why: String, b: ByteArray) {
        val e = assertThrows(why, WavReader.Refused::class.java) { read(b) }
        assertTrue(e.message!!, why in e.message!!)
    }
    private val pcm = Sounds.fmt(1, 1, 22_050, 16)

    @Test fun everyKindGivesTheSameBeats() {
        for ((rate, channels, bits) in listOf(Triple(22_050, 1, 16), Triple(44_100, 2, 16), Triple(48_000, 2, 24), Triple(96_000, 1, 32), Triple(11_025, 1, 16), Triple(44_100, 6, 8), Triple(8_000, 1, 16))) {
            val s = Sounds(rate = rate).drums(120.0, 12.0)
            val t = read(Sounds.wav(s.samples, rate, channels, bits))
            assertTrue("$rate $channels $bits", t.steady)
            assertEquals(120.0, t.bpm, 1.2)
            assertEquals(12_000.0, t.durationMs.toDouble(), 2.0)
            for (b in s.beats.filter { it < 11.7 }) assertTrue("$rate $bits: $b", t.beats.any { Math.abs(it - b * 1000) <= 20 })
        }
        val s = Sounds().drums(120.0, 12.0)
        for (bits in listOf(32, 64)) assertTrue(read(Sounds.wav(s.samples, bits = bits, float = true)).steady)
    }

    @Test fun otherPiecesArePassedOverAlsoOddOnes() {
        val data = Sounds.wav(Sounds().clicks(120.0, 6.0).samples).let { it.copyOfRange(12 + 8 + 16, it.size) }
        val ext = Sounds.fmt(0xFFFE, 1, 22_050, 16) + Sounds.le(22L to 2, 16L to 2, 0L to 4, 1L to 2) + ByteArray(14)
        val b = Sounds.riff(Sounds.chunk("LIST", ByteArray(33)), Sounds.chunk("fmt ", ext), Sounds.chunk("junk", ByteArray(0)), data)
        assertTrue(read(b).steady)
    }

    @Test fun aFileCutShortOrWithNoLengthGivesWhatThereIs() {
        val sound = ByteArray(22_050 * 2 * 2)
        for (size in listOf(0L, 0xFFFF_FFFFL, 0x7FFF_FFFFL, sound.size + 100L))
            assertEquals("$size", 2_000L, read(Sounds.riff(Sounds.chunk("fmt ", pcm), "data".toByteArray() + Sounds.le(size to 4) + sound)).durationMs)
    }

    @Test fun sizesThatLieAreRefusedAndNeverMadeRoomFor() {
        val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        refused("too much", Sounds.riff("LIST".toByteArray() + Sounds.le(0xFFFF_FFFEL to 4)))
        refused("bad format", Sounds.riff("fmt ".toByteArray() + Sounds.le(0xFFFF_FFFFL to 4)))
        refused("too much", Sounds.riff("fmt ".toByteArray() + Sounds.le(0xFFFF_FFF0L to 4) + pcm + ByteArray(64)))
        refused("no sound", Sounds.riff("LIST".toByteArray() + Sounds.le(1000L to 4) + ByteArray(10)))
        refused("bad format", Sounds.riff(Sounds.chunk("fmt ", ByteArray(4))))
        assertTrue(Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } - before < 64L * 1024 * 1024)
        refused("too many", Sounds.riff(*Array(WavReader.MAX_CHUNKS + 1) { Sounds.chunk("junk", ByteArray(0)) }))
        // Many big pieces together: no more than the limit is read of them all.
        var given = 0L
        val endless = object : InputStream() {
            val head = Sounds.riff(); val piece = "junk".toByteArray() + Sounds.le(32L * 1024 * 1024 to 4)
            override fun read(): Int { val i = given++; return if (i < 12) head[i.toInt()].toInt() and 0xFF else { val k = (i - 12) % (8 + 32L * 1024 * 1024); if (k < 8) piece[k.toInt()].toInt() and 0xFF else 0 } }
        }
        assertThrows(WavReader.Refused::class.java) { read(endless.buffered(1 shl 16)) }
        assertTrue("$given", given <= WavReader.MAX_SKIP + (1 shl 17))
    }

    @Test fun oddFormatsAreRefused() {
        fun with(f: ByteArray) = Sounds.riff(Sounds.chunk("fmt ", f), Sounds.chunk("data", ByteArray(100)))
        for (f in listOf(Sounds.fmt(1, 0, 22_050, 16), Sounds.fmt(1, 9, 22_050, 16), Sounds.fmt(1, 65_535, 22_050, 16), Sounds.fmt(1, 1, 0, 16), Sounds.fmt(1, 1, 0xFFFF_FFFFL, 16)))
            refused("odd channels or rate", with(f))
        for (f in listOf(Sounds.fmt(1, 1, 22_050, 0), Sounds.fmt(1, 1, 22_050, 12), Sounds.fmt(3, 1, 22_050, 16), Sounds.fmt(2, 1, 22_050, 4), Sounds.fmt(1, 1, 22_050, 16, block = 0), Sounds.fmt(1, 2, 22_050, 16, block = 2)))
            refused("odd samples", with(f))
        refused("no format", Sounds.riff(Sounds.chunk("data", ByteArray(100))))
        refused("bad format", Sounds.riff(Sounds.chunk("fmt ", pcm), Sounds.chunk("fmt ", pcm)))
        refused("not a WAV", "RIFF____AVI _________".toByteArray())
        refused("not a WAV", ByteArray(5))
    }

    @Test fun anEndlessFileStopsAtTheLimitAndWhenAsked() {
        val head = Sounds.riff(Sounds.chunk("fmt ", Sounds.fmt(1, 1, 4_000, 8)), "data".toByteArray() + Sounds.le(0L to 4))
        fun endless() = object : InputStream() { var n = 0; override fun read() = if (n < head.size) head[n++].toInt() and 0xFF else 128 }
        val l = BeatMath.Listener()
        WavReader.read(endless().buffered(), l)
        assertTrue(l.full)
        var asked = 0
        assertThrows(WavReader.Refused::class.java) { WavReader.read(endless().buffered(), BeatMath.Listener()) { ++asked > 5 } }
    }

    @Test fun brokenFilesNeverDoWorseThanBeRefused() {
        val good = Sounds.wav(Sounds().clicks(120.0, 1.0).samples, bits = 16)
        val chance = Random(5)
        repeat(3_000) {
            val b = good.copyOf(if (it % 3 == 0) chance.nextInt(good.size) else 2_000)
            repeat(1 + chance.nextInt(4)) { if (b.isNotEmpty()) b[chance.nextInt(minOf(b.size, 60))] = chance.nextInt().toByte() }
            try { read(b) } catch (_: WavReader.Refused) { }
        }
        assertFalse(read(Sounds.riff(Sounds.chunk("fmt ", Sounds.fmt(3, 1, 22_050, 32)), Sounds.chunk("data", ByteArray(400_000) { -1 }))).steady)
    }
}
