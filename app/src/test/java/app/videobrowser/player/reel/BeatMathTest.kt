package app.videobrowser.player.reel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** 🥁 Beats, tempo and bars found in made-up music with known ones (docs/ROADMAP-5.md §11.7). */
class BeatMathTest {
    private fun off(found: List<Long>, ms: Double) = found.minOf { abs(it - ms) }

    /** Every true beat (but one cut off at the end) has a found one within [ms], and the other way round. */
    private fun matches(name: String, song: Sounds.Song, t: BeatMath.Track, ms: Double = 20.0) {
        val end = song.samples.size * 1000.0 / BeatMath.RATE - 300
        val missed = song.beats.map { it * 1000 }.filter { it < end && off(t.beats, it) > ms }
        val extra = t.beats.filter { b -> b > song.beats[0] * 1000 - 100 && b < end && song.beats.minOf { abs(it * 1000 - b) } > ms }
        println("beats $name: ${"%.1f".format(t.bpm)} BPM, sure ${"%.2f".format(t.confidence)}, worst ${"%.0f".format(song.beats.map { it * 1000 }.filter { it < end }.maxOf { off(t.beats, it) })} ms")
        assertTrue("$name: clear", t.steady)
        assertTrue("$name at ${t.bpm}: missed $missed, extra $extra", missed.isEmpty() && extra.isEmpty())
    }

    private fun bars(name: String, song: Sounds.Song, t: BeatMath.Track) {
        t.beats.forEachIndexed { i, b ->
            val k = song.beats.indexOfFirst { abs(it * 1000 - b) <= 20 }
            if (k >= 0) assertEquals("$name: beat at $b", k % 4 == 0, t.isDownbeat(i))
        }
    }

    @Test fun clickTracksAreFoundWithin20Ms() {
        for (bpm in listOf(62.0, 90.0, 105.0, 120.0, 133.0, 140.0, 160.0)) {
            val s = Sounds().clicks(bpm, 30.0)
            val t = BeatMath.find(s.samples)
            matches("clicks $bpm", s, t)
            assertEquals(bpm, t.bpm, bpm * 0.01)
        }
    }

    @Test fun drumsWithFillsAndSwingAreFoundWithin20MsAndBarsStartOnTheBar() {
        for (bpm in listOf(90.0, 100.0, 120.0, 128.0, 140.0)) for (swing in listOf(0.0, 1.0)) {
            val s = Sounds().drums(bpm, 40.0, swing = swing)
            val t = BeatMath.find(s.samples)
            matches("drums $bpm swing $swing", s, t)
            bars("drums $bpm swing $swing", s, t)
        }
        val s = Sounds().drums(124.0, 40.0, Sounds.Kind.FOUR, first = 0.33)
        val t = BeatMath.find(s.samples)
        matches("four on the floor", s, t); bars("four on the floor", s, t)
    }

    @Test fun slowAndFastSongsLandInTheRightOctave() {
        for ((bpm, kind) in listOf(65.0 to Sounds.Kind.BALLAD, 70.0 to Sounds.Kind.BALLAD, 75.0 to Sounds.Kind.BALLAD, 70.0 to Sounds.Kind.ROCK,
            175.0 to Sounds.Kind.ROCK, 175.0 to Sounds.Kind.FOUR)) {
            val s = Sounds().drums(bpm, 60.0, kind)
            val t = BeatMath.find(s.samples)
            assertEquals("$kind", bpm, t.bpm, bpm * 0.01)
            matches("$kind $bpm", s, t)
        }
    }

    @Test fun quietSongsAreAsGood() {
        val s = Sounds().drums(120.0, 30.0)
        for (db in listOf(-20, -40, -60)) {
            // As a 16 bit file holds it: at -60 dB, some 30 steps high.
            val x = Sounds.quieter(s.samples, db).let { q -> FloatArray(q.size) { Math.round(q[it] * 32768) / 32768f } }
            matches("quiet $db dB", Sounds.Song(x, s.beats), BeatMath.find(x))
        }
        // A quiet start, then loud.
        val x = s.samples.copyOf(); for (i in 0 until 10 * BeatMath.RATE) x[i] *= 0.05f
        matches("quiet start", Sounds.Song(x, s.beats), BeatMath.find(x))
    }

    @Test fun unevenPlayingAndAWanderingTempoAreFollowed() {
        for (jitter in listOf(0.01, 0.02)) { val s = Sounds().drums(110.0, 40.0, jitter = jitter); matches("uneven by $jitter s", s, BeatMath.find(s.samples), 25.0) }
        for (drift in listOf(0.03, 0.06)) { val s = Sounds().drums(110.0, 60.0, drift = drift); matches("tempo wanders by $drift", s, BeatMath.find(s.samples), 25.0) }
    }

    @Test fun shortSongs() {
        for (seconds in listOf(4.5, 5.0, 8.0)) { val s = Sounds().drums(120.0, seconds); matches("short $seconds s", s, BeatMath.find(s.samples)) }
        for (n in listOf(0, 1, 100, BeatMath.FFT, BeatMath.RATE, 3 * BeatMath.RATE)) {
            val t = BeatMath.find(Sounds().drums(120.0, 4.0).samples.copyOf(n))
            assertFalse("$n samples say nothing of a tempo", t.steady)
            assertEquals(n * 1000L / BeatMath.RATE, t.durationMs)
        }
    }

    @Test fun silenceGivesNone() {
        for (x in listOf(FloatArray(20 * BeatMath.RATE), FloatArray(20 * BeatMath.RATE) { 0.00001f * (it % 2) }, FloatArray(10 * BeatMath.RATE) { Float.NaN })) {
            val t = BeatMath.find(x)
            assertTrue(t.beats.isEmpty()); assertFalse(t.steady)
        }
    }

    @Test fun noBeatIsSaidToBeNone() {
        val chance = java.util.Random(3)
        val noise = FloatArray(30 * BeatMath.RATE) { (chance.nextGaussian() * 0.1).toFloat() }
        assertFalse("noise", BeatMath.find(noise).steady)
        val hum = FloatArray(40 * BeatMath.RATE) { val t = it / BeatMath.RATE.toDouble(); (0.2 * sin(2 * PI * 220 * t) * (1 + 0.5 * sin(2 * PI * 0.13 * t))).toFloat() }
        assertFalse("a slow swell", BeatMath.find(hum).steady)
        val wrong = (1..60L).count { seed -> BeatMath.find(Sounds(seed).loose(listOf(4.5, 6.0, 8.0, 12.0, 30.0)[(seed % 5).toInt()])).steady }
        println("beats at random times taken for a beat: $wrong of 60")
        assertTrue("$wrong of 60", wrong <= 1)
        for (seed in 1..6L) assertFalse(BeatMath.find(Sounds(seed).loose(30.0)).steady)
    }

    @Test fun beatsGoOnThroughTheWholeSong() {
        val s = Sounds().drums(120.0, 40.0)
        // Nothing for the first 6 s, nor in the middle.
        val x = s.samples.copyOf(); for (i in x.indices) if (i < 6 * BeatMath.RATE || i in 20 * BeatMath.RATE until 23 * BeatMath.RATE) x[i] = 0f
        val t = BeatMath.find(x)
        assertTrue(t.steady)
        assertTrue("${t.beats.first()}", t.beats.first() < 520)
        assertTrue(t.beats.last() > 39_400)
        assertTrue(t.beats.zipWithNext().all { (a, b) -> b - a in 430..570 })
    }

    @Test fun heardInPiecesIsTheSameAsAtOnce() {
        val s = Sounds().drums(120.0, 10.0).samples
        val l = BeatMath.Listener()
        var i = 0; var n = 1
        while (i < s.size) { val m = minOf(n, s.size - i); l.feed(s.copyOfRange(i, i + m), m); i += m; n = n * 7 % 5003 + 1 }
        assertEquals(BeatMath.find(s), l.finish())
    }

    @Test fun onlySoMuchIsListenedTo() {
        val l = BeatMath.Listener()
        val piece = FloatArray(BeatMath.RATE)
        repeat(16 * 60) { l.feed(piece, piece.size) }
        assertTrue(l.full)
        assertEquals(BeatMath.MAX_MS, l.durationMs)
    }

    @Test fun keptBeatsComeBackAndBadOnesDont() {
        val t = BeatMath.Track(5_000, 120.5, 0.812, listOf(100, 600, 1100, 1600), 3)
        assertEquals(t, BeatMath.decode(BeatMath.encode(t)))
        val none = BeatMath.Track(0, 0.0, 0.0, emptyList(), 0)
        assertEquals(none, BeatMath.decode(BeatMath.encode(none)))
        val good = BeatMath.encode(t)
        for (bad in listOf("", "x", good + "\n", good.replace("vb-beats-1", "vb-beats-2"), good.replace("600", "150"), good.replace("600", "-5"), good.replace("1600", "9999"),
            good.replace("5000", "99999999999"), good.replace("\n3\n", "\n4\n"), good.replace("812", "1001"), good.replace("100 ", "1e2 "), "9".repeat(BeatMath.MAX_TEXT + 1)))
            assertNull(bad.take(60), BeatMath.decode(bad))
    }
}
