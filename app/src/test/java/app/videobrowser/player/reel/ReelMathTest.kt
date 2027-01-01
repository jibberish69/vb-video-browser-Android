package app.videobrowser.player.reel

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** 🎵 Which clips a reel takes and where they are cut (docs/ROADMAP-5.md §11.2). */
class ReelMathTest {
    private fun video(n: Int) = VideoRef("content://v/$n", "v$n.mp4", 100L + n, 600_000)
    private fun pick(n: Int, ms: Long, stars: Int = 4, taste: Double = 0.5, best: Long? = null, start: Long = 10_000) =
        ReelMath.Pick(video(n), Clip("c$n", start, start + ms, rating = stars, zoom = Zoom(2f, 0.3f, 0.4f)), taste, best)

    private fun track(bpm: Double, seconds: Int = 60, first: Long = 200, down: Int = 0): BeatMath.Track {
        val beats = generateSequence(first.toDouble()) { it + 60_000 / bpm }.takeWhile { it <= seconds * 1000 }.map { Math.round(it) }.toList()
        return BeatMath.Track(seconds * 1000L, bpm, 0.9, beats, down)
    }
    private val noBeat = BeatMath.Track(60_000, 97.0, 0.1, listOf(300, 900, 1500, 2100), 0)

    private fun cuts(parts: List<EditPart>) = parts.runningFold(0L) { a, p -> a + p.length }.drop(1)

    private fun wellCut(parts: List<EditPart>, picks: List<ReelMath.Pick>, g: ReelMath.Grid, limit: Long) {
        assertTrue(cuts(parts).all { it in g.points })
        assertTrue(cuts(parts).last() <= limit)
        for (p in parts) {
            val k = picks.first { it.video == p.video }
            assertTrue("inside its clip", p.start >= k.clip.start && p.end <= k.clip.end)
            assertEquals(k.clip.zoom, p.zoom); assertEquals(0f, p.volume); assertEquals(1f, p.speed)
        }
        assertEquals("each once", parts.size, parts.map { it.video }.distinct().size)
        // A part of 4 beats starts on a bar (or at the song's start).
        var at = 0L
        for (p in parts) {
            val i = g.points.indexOf(at); val n = g.points.indexOf(at + p.length) - i
            assertTrue(n >= 2)
            if (n == 4 && i > 0 && g.stretch) assertTrue("4 beats from $at", g.bars[i])
            at += p.length
        }
    }

    @Test fun everyCutIsOnABeatAndOnABarWhenLengthsAllow() {
        for (bpm in listOf(62.0, 90.0, 100.0, 120.0, 140.0, 175.0)) for (down in 0..3) for (first in listOf(20L, 150L, 310L)) {
            val g = ReelMath.grid(track(bpm, first = first, down = down))
            val picks = (1..12).map { pick(it, 20_000) }
            val parts = ReelMath.plan(picks, g, 60_000)
            wellCut(parts, picks, g, 60_000)
            if (bpm >= 100) assertTrue("$bpm $down $first", cuts(parts).dropLast(1).all { g.bars[g.points.indexOf(it)] })
            assertTrue("fills the minute", cuts(parts).last() > 60_000 - 5 * 60_000 / bpm)
        }
    }

    @Test fun clipsOfAllLengthsKeepTheRules() {
        val chance = java.util.Random(1)
        repeat(500) {
            val g = ReelMath.grid(track(60 + 120 * chance.nextDouble(), first = chance.nextInt(330).toLong(), down = chance.nextInt(4)))
            val picks = (1..1 + chance.nextInt(30)).map { n -> pick(n, 200L + chance.nextInt(9_000), stars = chance.nextInt(6), best = 10_000L + chance.nextInt(9_000)) }
            val parts = ReelMath.plan(picks, g, 30_000)
            if (parts.isNotEmpty()) wellCut(parts, picks, g, 30_000)
        }
    }

    @Test fun aClipGetsFourBeatsFromAHundredAndTwoBelow() {
        val short = (1..40).map { pick(it, 3_000) }
        val fast = ReelMath.plan(short, ReelMath.grid(track(120.0, first = 0)), 60_000)
        assertTrue(fast.all { it.length == 2_000L }); assertEquals(30, fast.size)
        val slow = ReelMath.plan(short, ReelMath.grid(track(80.0, first = 0)), 45_000)
        assertTrue(slow.all { it.length == 1_500L }); assertEquals(30, slow.size)
    }

    @Test fun longClipsGetMoreWhenThereIsRoomButNoMoreThanFourTimes() {
        val g = ReelMath.grid(track(120.0, first = 0))
        val few = ReelMath.plan(listOf(pick(1, 60_000), pick(2, 2_100), pick(3, 60_000)), g, 60_000)
        assertEquals(listOf(8_000L, 2_000L, 8_000L), few.map { it.length })
        assertEquals(listOf(4_000L, 4_000L), ReelMath.plan(listOf(pick(1, 60_000), pick(2, 60_000)), g, 8_000).map { it.length })
    }

    @Test fun shortClipsAreLeftOut() {
        val g = ReelMath.grid(track(120.0))
        assertEquals(listOf("v2.mp4"), ReelMath.plan(listOf(pick(1, 999, stars = 5), pick(2, 5_000)), g, 60_000).map { it.video.name })
        assertTrue(ReelMath.plan(listOf(pick(1, 999)), g, 60_000).isEmpty())
        assertTrue("a song too short for two beats", ReelMath.plan(listOf(pick(1, 9_000)), g, 700).isEmpty())
        assertTrue(ReelMath.plan(emptyList(), g, 60_000).isEmpty())
    }

    @Test fun theBestComeFirst() {
        val picks = listOf(pick(1, 5_000, 4), pick(2, 5_000, 5, 0.4), pick(3, 5_000, 5, 0.9), pick(4, 5_000, 4), pick(5, 5_000, 0, 1.0))
        assertEquals(listOf("v3.mp4", "v2.mp4", "v1.mp4", "v4.mp4", "v5.mp4"), ReelMath.plan(picks, ReelMath.grid(track(120.0)), 60_000).map { it.video.name })
    }

    @Test fun aPartIsTakenAroundTheMiddleOrTheBestMoment() {
        val g = ReelMath.grid(track(120.0, first = 0))
        fun at(p: ReelMath.Pick) = ReelMath.plan(listOf(p), g, 2_000).single().let { it.start to it.end }
        assertEquals(14_000L to 16_000L, at(pick(1, 10_000)))
        assertEquals(17_000L to 19_000L, at(pick(1, 10_000, best = 18_000)))
        assertEquals("never outside the clip", 18_000L to 20_000L, at(pick(1, 10_000, best = 19_900)))
        assertEquals(14_000L to 16_000L, at(pick(1, 10_000, best = 99_000)))
    }

    @Test fun withNoClearBeatEveryCutIsTwoSeconds() {
        val g = ReelMath.grid(noBeat)
        val parts = ReelMath.plan((1..50).map { pick(it, 30_000) } + pick(99, 1_999, 5), g, 30_000)
        assertEquals(15, parts.size)
        assertTrue(parts.all { it.length == 2_000L })
        assertFalse(parts.any { it.video.name == "v99.mp4" })
    }

    @Test fun theSameMomentTwiceIsUsedOnce() {
        val a = pick(1, 10_000, 5); val b = a.copy(clip = a.clip.copy(id = "x", start = 12_000, rating = 4)); val c = a.copy(clip = a.clip.copy(id = "y", start = 40_000, end = 45_000))
        assertEquals(listOf("c1", "y"), ReelMath.distinct(listOf(a, b, c)).map { it.clip.id })
    }

    @Test fun likedAndBestMoment() {
        val c = Clip("c", 10_000, 20_000)
        assertTrue(ReelMath.liked(c, listOf(5_000L..15_000L)))
        assertTrue(ReelMath.liked(c, listOf(0L..600_000L)))
        assertFalse(ReelMath.liked(c, listOf(5_000L..12_000L, 20_000L..30_000L)))
        val at = (0..30).map { it * 1_000L }
        assertEquals(17_000L, ReelMath.bestMoment(10_000, 20_000, at, at.map { if (it in 15_000..19_000) 0.9 else 0.3 }))
        assertNull(ReelMath.bestMoment(10_000, 20_000, at, at.map { 0.5 }))
        assertNull(ReelMath.bestMoment(10_000, 20_000, emptyList(), emptyList()))
    }

    @Test fun theEditIsPlainCutsWithTheSongAlone() {
        val parts = ReelMath.plan(listOf(pick(1, 9_000)), ReelMath.grid(track(120.0)), 60_000)
        val e = ReelMath.edit("id", "n", parts, "content://song")
        assertEquals(TimelineLayers(music = "content://song", musicVolume = 1f), e.layers)
        assertEquals(0L, e.fadeMs); assertFalse(e.blend); assertFalse(e.loop)
        assertTrue(ReelMath.isReel(e))
        assertFalse(ReelMath.isReel(e.copy(fadeMs = 500)))
        assertFalse(ReelMath.isReel(e.copy(layers = TimelineLayers())))
        assertFalse(ReelMath.isReel(e.copy(parts = parts.map { it.copy(volume = 1f) })))
    }

    @Test fun sundayNightAndItsWeek() {
        val monday = LocalDate.of(2026, 12, 14)
        assertEquals(monday, ReelMath.week(LocalDateTime.of(2026, 12, 20, 18, 0)))
        assertEquals(monday, ReelMath.week(LocalDateTime.of(2026, 12, 20, 23, 59)))
        assertEquals(monday, ReelMath.week(LocalDateTime.of(2026, 12, 21, 3, 0)))
        for (t in listOf(LocalDateTime.of(2026, 12, 20, 17, 59), LocalDateTime.of(2026, 12, 21, 10, 0), LocalDateTime.of(2026, 12, 19, 23, 0), LocalDateTime.of(2026, 12, 23, 3, 0)))
            assertNull("$t", ReelMath.week(t))
        assertEquals("🎵 Best of 14–20 Dec", ReelMath.weekName(monday))
        assertEquals("🎵 Best of 28 Dec–3 Jan", ReelMath.weekName(LocalDate.of(2026, 12, 28)))
    }
}
