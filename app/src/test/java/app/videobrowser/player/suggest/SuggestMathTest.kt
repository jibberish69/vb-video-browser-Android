package app.videobrowser.player.suggest

import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.TasteMath
import app.videobrowser.player.catalog.TasteMath.Choice
import app.videobrowser.player.catalog.TasteMath.Evidence
import app.videobrowser.player.catalog.TasteMath.Scene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ✨ Which stretches are suggested (docs/ROADMAP-5.md §5.2). */
class SuggestMathTest {
    private fun flat(n: Int, v: Double = 0.05) = DoubleArray(n) { v }
    private fun len(r: LongRange) = r.last - r.first

    @Test fun segmentsAreTheScenesOfThreeToTwentySeconds() {
        val c = SuggestMath.candidates(listOf(10_000, 12_000, 30_000), flat(60), 500, 48_000)
        assertEquals("the 2 s one is too short", listOf(0L..10_000L, 12_000L..30_000L, 30_000L..48_000L), c)
    }

    @Test fun longScenesAreSplitIntoWindowsOfEightToTwelveSecondsAtTheStrongestChanges() {
        for (ms in listOf(20_500L, 23_000, 24_000, 24_500, 27_900, 28_000, 31_000, 60_000, 600_000)) {
            val w = SuggestMath.split(5_000..(5_000 + ms), flat(((ms + 5_000) / 500).toInt()), 500)
            assertEquals(5_000L, w.first().first)
            assertEquals(5_000 + ms, w.last().last)
            w.zipWithNext { a, b -> assertEquals(a.last, b.first) }
            assertTrue("$ms: ${w.map(::len)}", w.all { len(it) in 8_000..12_000 })
        }
        val d = flat(80).also { it[19] = 0.12; it[41] = 0.12 } // 9.5 s and 20.5 s
        assertEquals(listOf(0L..9_500L, 9_500L..20_500L), SuggestMath.split(0L..40_000L, d, 500).take(2))
    }

    @Test fun windowsHoldAlsoWhereNoPictureFalls() {
        // A very long video is looked at every 9 s: no change falls inside some windows.
        val w = SuggestMath.split(0L..200_000L, flat(23), 9_000)
        assertTrue("${w.map(::len)}", w.all { len(it) in 8_000..12_000 })
        assertEquals(200_000L, w.last().last)
        // Nor where nothing changes at all.
        assertTrue(SuggestMath.split(0L..60_000L, DoubleArray(120), 500).all { len(it) in 8_000..12_000 })
    }

    @Test fun whatIsMostlyAClipOrWasTurnedDownIsLeftOut() {
        val cuts = listOf(10_000L, 20_000, 30_000, 40_000)
        val c = SuggestMath.candidates(cuts, flat(100), 500, 50_000,
            clips = listOf(0L..5_000L, 10_000L..15_500L, 33_000L..36_000L, 37_000L..40_000L), rejected = listOf(41_000L..49_000L))
        assertEquals("half of it isn't more than half", listOf(0L..10_000L, 20_000L..30_000L), c)
    }

    @Test fun onlyWithinTheMainPart() {
        val c = SuggestMath.candidates(listOf(10_000, 20_000, 30_000), flat(80), 500, 40_000, bounds = 5_000L..31_000L)
        assertEquals(listOf(5_000L..10_000L, 10_000L..20_000L, 20_000L..30_000L), c)
    }

    @Test fun overlapsCountOnce() {
        assertEquals(0.5, SuggestMath.covered(0L..10_000L, listOf(0L..4_000L, 1_000L..5_000L)), 1e-9)
        assertEquals(0.0, SuggestMath.covered(0L..10_000L, listOf(10_000L..12_000L)), 1e-9)
    }

    @Test fun livelinessIsTheChangeInsideNotTheCutItStartsAt() {
        val d = DoubleArray(40).also { it[20] = 0.9; for (i in 21 until 40) it[i] = 0.075 }
        assertEquals(0.5, SuggestMath.lively(10_000L..20_000L, d, 500), 1e-9)
        assertEquals(0.0, SuggestMath.lively(0L..10_000L, d, 500), 1e-9)
        assertEquals(0.0, SuggestMath.lively(0L..100L, d, 500), 1e-9)
    }

    /** Three scenes of 10 s: action, talking, a break. */
    private fun taste(e: Map<Scene, Evidence>, choices: Map<Scene, Choice> = emptyMap()) = SuggestMath.Taste(
        List(30) { Look(it * 1000L, 0f, 0f, 0f, false) },
        List(30) { listOf(Scene.ACTION, Scene.TALK, Scene.BREAK)[it / 10] }, 1000, e, choices)

    private val three = listOf(0L..10_000L, 10_000L..20_000L, 20_000L..30_000L)

    @Test fun likedScenesComeFirstAndSayWhy() {
        val t = taste(mapOf(Scene.ACTION to Evidence(likedMs = 600_000), Scene.TALK to Evidence(watchedMs = 600_000, skippedMs = 50_000)))
        val b = SuggestMath.best(three, flat(60, 0.03), 500, 0, t)
        assertEquals(listOf(0L..10_000L, 10_000L..20_000L, 20_000L..30_000L), b.map { it.range })
        assertEquals(listOf(SuggestMath.WHY_LIKED, SuggestMath.WHY_WATCHED, SuggestMath.WHY_LIVELY), b.map { it.why })
        assertEquals("Like clips you gave 5 ★", SuggestMath.label(b[0].why))
        assertEquals("A lively part", SuggestMath.label(b[2].why))
        assertEquals("another feature's own words", "🛩 Reveal", SuggestMath.label("🛩 Reveal"))
    }

    @Test fun scenesUsuallySkippedOrChosenToSkipAreNotSuggested() {
        val t = taste(mapOf(Scene.ACTION to Evidence(dislikedMs = 600_000)), mapOf(Scene.TALK to Choice.ALWAYS))
        assertEquals(listOf(20_000L..30_000L), SuggestMath.best(three, flat(60), 500, 0, t).map { it.range })
    }

    @Test fun withNothingKnownTheLiveliestComeFirstAndStillOnesNotAtAll() {
        val d = DoubleArray(60) { if (it < 20) 0.03 else if (it < 40) 0.10 else 0.001 }
        val b = SuggestMath.best(three, d, 500, 0, null)
        assertEquals(listOf(10_000L..20_000L, 0L..10_000L), b.map { it.range })
        assertTrue(b.all { it.why == SuggestMath.WHY_LIVELY })
        assertNull(SuggestMath.score(three[2], d, 500, 0, null))
    }

    @Test fun atMostFiveAVideoAndNewerOnesALittleHigher() {
        val many = List(12) { (it * 10_000L)..(it * 10_000L + 10_000L) }
        assertEquals(5, SuggestMath.best(many, flat(240), 500, 0, null).size)
        val day = 24L * 60 * 60_000
        val new = SuggestMath.score(three[0], flat(60), 500, 0, null)!!.score
        val old = SuggestMath.score(three[0], flat(60), 500, 300 * day, null)!!.score
        assertTrue(new > old && new - old < 0.1)
    }

    @Test fun littleSeenMovesTheEstimateLittle() {
        val sure = SuggestMath.liking(Evidence(likedMs = 100 * TasteMath.MIN_EVIDENCE_MS), Choice.LEARN)
        val unsure = SuggestMath.liking(Evidence(likedMs = 5_000), Choice.LEARN)
        assertTrue(sure > 0.95 && unsure in 0.5..0.55)
        assertEquals(0.5, SuggestMath.liking(Evidence(), Choice.NEVER), 1e-9)
    }
}
