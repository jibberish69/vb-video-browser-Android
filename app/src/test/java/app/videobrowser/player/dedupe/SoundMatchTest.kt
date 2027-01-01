package app.videobrowser.player.dedupe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** 🔊 Whether a copy's sound is the original's: made-up sounds, no decoder (that was tried against ffmpeg's AAC by hand). */
class SoundMatchTest {
    /** A minute of sound, at any moment: made of slow noise, so that no two moments are alike. */
    class Sound(val seed: Int, val ms: Long = 60_000, val late: Long = 0, val loud: Double = 0.2, val noise: Double = 0.0, val to: Long = Long.MAX_VALUE, val extra: (Double) -> Double = { 0.0 }) {
        private val table = java.util.Random(seed.toLong()).let { r -> DoubleArray(1 shl 16) { r.nextGaussian() } }
        private fun wave(t: Double): Double {
            val x = t * 1_600
            val k = Math.floor(x).toLong()
            val f = x - k
            fun g(i: Long) = table[(i and 0xFFFF).toInt()]
            val s = f * f * (3 - 2 * f)
            return g(k) * (1 - s) + g(k + 1) * s
        }
        fun at(from: Long, until: Long): FloatArray? {
            if (until - SoundMatch.SLIDE_MS > to) return null
            val r = java.util.Random(from + seed)
            return FloatArray(((until - from) * SoundMatch.RATE / 1000).toInt()) { i ->
                val t = from / 1000.0 + i.toDouble() / SoundMatch.RATE
                if (t < 0 || t * 1000 >= ms) 0f else (loud * wave(t + late / 1000.0) + extra(t) + noise * loud * r.nextGaussian()).toFloat()
            }
        }
    }

    private fun both(copy: Sound, original: Sound, offset: Long = 0) = listOf(true, false).map { q -> SoundMatch.problem(copy.ms, original.ms, offset, q, copy::at, original::at) }
    private fun same(why: String, l: List<String?>) = l.forEach { assertNull(why, it) }
    private fun not(why: String, l: List<String?>) = l.forEach { assertNotNull(why, it) }

    @Test fun theSameSoundSavedAgainIs() {
        same("as it is", both(Sound(1), Sound(1)))
        same("a little lossy, and quieter", both(Sound(1, loud = 0.05, noise = 0.05), Sound(1)))
        same("starting later", both(Sound(1, late = 750, ms = 59_000), Sound(1), 750))
        same("and the encoder's own delay", both(Sound(1, late = 750 + 47, ms = 59_000), Sound(1), 750))
        same("both silent", both(Sound(1, loud = 0.0), Sound(2, loud = 0.0)))
        same("silent at first", both(Sound(1, loud = 0.0, extra = { t -> if (t > 30) sin(2 * PI * 300 * t) * sin(t * t) * 0.2 else 0.0 }), Sound(1, loud = 0.0, extra = { t -> if (t > 30) sin(2 * PI * 300 * t) * sin(t * t) * 0.2 else 0.0 })))
    }

    @Test fun anythingElseIsNot() {
        not("another sound", both(Sound(2), Sound(1)))
        not("music over nothing", both(Sound(2), Sound(1, loud = 0.0)))
        not("nothing over sound", both(Sound(1, loud = 0.0), Sound(1)))
        not("a second too late", both(Sound(1, late = 1_000), Sound(1)))
        not("music over all of it", both(Sound(1, extra = { t -> 0.15 * sin(2 * PI * 440 * t) }), Sound(1)))
        not("a whistle, too high for the waves to be compared", both(Sound(1, extra = { t -> 0.3 * sin(2 * PI * 3_000 * t) }), Sound(1)))
        not("it can't be read from 82 % on", both(Sound(1), Sound(1, to = 49_000)))
        not("nor can the copy", both(Sound(1, to = 49_000), Sound(1)))
        assertEquals(listOf("its sound ends before the copy's"), both(Sound(1), Sound(1, ms = 50_000)).distinct())
        not("much longer", both(Sound(1, ms = 50_000), Sound(1)))
        not("of no length", both(Sound(1, ms = 0), Sound(1)))
        not("other in the last seconds only", both(Sound(1, extra = { t -> if (t > 57) 0.3 * sin(2 * PI * 440 * t) else 0.0 }), Sound(1)))
    }

    @Test fun aFewWordsBetweenThePlacesTheNightHearsAreFoundBeforeADelete() {
        val said = Sound(1, extra = { t -> if (t in 20.0..23.0) 0.06 * sin(2 * PI * 440 * t) else 0.0 })
        val (night, all) = both(said, Sound(1))
        assertNull(night)
        assertEquals("quieter than the sound under them", SoundMatch.OTHER, all)
        val faint = Sound(1, loud = 0.0005, extra = { t -> if (t in 20.0..23.0) 0.003 * sin(2 * PI * 440 * t) else 0.0 })
        assertNotNull("next to nothing under them", both(faint, Sound(1, loud = 0.0005)).last())
        same("and just next to nothing", both(Sound(1, loud = 0.0005, noise = 0.05), Sound(1, loud = 0.0005)))
    }

    @Test fun whatTheNightTurnsDownIsNeverLetThroughBeforeADelete() {
        // Beeps at the start: much for four seconds, little for ten.
        val beeps = Sound(1, extra = { t -> if (t < 2.25 && t >= 0.5 && (t * 4).toInt() % 2 == 0) 0.09 * sin(2 * PI * 440 * t) else 0.0 })
        val (night, all) = both(beeps, Sound(1))
        assertEquals(SoundMatch.OTHER, night); assertEquals(SoundMatch.OTHER, all)
    }

    class Made(val sounds: List<Pair<Sound, Int>> = emptyList(), override val pictures: Int = 1, override val hdr: Boolean = false, override val fps: Int = 30, override val words: Int = 0) : CopyContents.Source {
        override val audio get() = sounds.map { CopyContents.Audio(it.first.ms, it.second) }
        override fun sound(track: Int, fromMs: Long, toMs: Long, stop: () -> Boolean) = sounds[track].first.at(fromMs, toMs)
    }

    private fun ask(keep: Made, goes: Made) = CopyContents.compare(keep, goes, 0, quick = true) { false }

    @Test fun whateverElseTheCopyHasTheOriginalMustHaveToo() {
        val a = Sound(1) to 2; val b = Sound(2) to 2
        assertNull(ask(Made(listOf(a)), Made(listOf(a)))); assertNull("no sound to lose", ask(Made(listOf(a)), Made())); assertNull(ask(Made(), Made()))
        assertNull("in another order", ask(Made(listOf(a, b)), Made(listOf(b, a)))); assertNull("less is fine", ask(Made(listOf(a, b), 2, true, 60, 1), Made(listOf(b))))
        assertEquals("it has no sound, and the copy has", ask(Made(), Made(listOf(a))))
        for ((what, goes) in mapOf(
            "another sound" to Made(listOf(b)), "one more sound track" to Made(listOf(a, b)), "a sound with more channels" to Made(listOf(Sound(1) to 6)),
            "subtitles" to Made(listOf(a), words = 1), "HDR" to Made(listOf(a), hdr = true), "another picture track" to Made(listOf(a), 2), "smoother pictures" to Made(listOf(a), fps = 60),
        )) assertNotNull(what, ask(Made(listOf(a)), goes))
    }
}
