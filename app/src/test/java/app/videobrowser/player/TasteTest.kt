package app.videobrowser.player

import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.CatalogMath.Kind
import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.CatalogMath.Stretch
import app.videobrowser.player.catalog.TasteMath
import app.videobrowser.player.catalog.TasteMath.Choice
import app.videobrowser.player.catalog.TasteMath.Evidence
import app.videobrowser.player.catalog.TasteMath.Scene
import app.videobrowser.player.catalog.TasteMath.Verdict
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🧠 Learning what the owner skips: scenes, what counts as watched or skipped, and when a scene is judged. */
class TasteTest {
    /** 0-4 s talking, 5-14 s action with a hips close-up at 8-11 s, 15-19 s nothing found. */
    private val looks = (0 until 20).map { i -> Look(i * 1000L, if (i in 5..14) 0.9f else 0f, 0f, if (i in 8..11) 0.4f else 0f, faceOnly = i < 5) }
    private val stretches = listOf(
        Stretch(0, 5_000, Kind.BREAK), Stretch(5_000, 15_000, Kind.ACTION),
        Stretch(8_000, 12_000, Kind.CLOSE_HIPS), Stretch(15_000, 20_000, Kind.BREAK),
    )

    @Test fun eachLookHasAScene() {
        val s = TasteMath.scenes(looks, stretches)
        assertEquals(List(5) { Scene.TALK } + List(3) { Scene.ACTION } + List(4) { Scene.CLOSE_HIPS } + List(3) { Scene.ACTION } + List(5) { Scene.BREAK }, s)
    }

    @Test fun oneOddLookTakesTheKindAroundIt() {
        val l = looks.mapIndexed { i, x -> if (i == 2) x.copy(faceOnly = false) else x }
        assertEquals(Scene.TALK, TasteMath.scenes(l, stretches)[2])
    }

    @Test fun timeIsSplitByScene() {
        val s = TasteMath.scenes(looks, stretches)
        val ms = TasteMath.tally(looks, s, 1000, 3_500, 9_000)
        // 3.5-5 s talking, 5-8 s action, 8-9 s close-up of the hips.
        assertEquals(1_500L, ms[Scene.TALK.ordinal])
        assertEquals(3_000L, ms[Scene.ACTION.ordinal])
        assertEquals(1_000L, ms[Scene.CLOSE_HIPS.ordinal])
        assertEquals(0L, ms[Scene.BREAK.ordinal])
        // The last look covers one step.
        assertEquals(1_000L, TasteMath.tally(looks, s, 1000, 19_000, 25_000)[Scene.BREAK.ordinal])
    }

    @Test fun playingOnIsWatchedAndJumpingAheadIsSkipped() {
        val w = TasteMath.Watcher()
        assertNull("the first tick only starts", w.next(10_000, playing = true, seeking = false))
        assertEquals(TasteMath.Seen(10_000, 10_200, skipped = false), w.next(10_200, playing = true, seeking = false))
        assertNull("paused: nothing moves", w.next(10_200, playing = false, seeking = false))
        w.userMoved()
        assertEquals("double-tap 10 s ahead", TasteMath.Seen(10_200, 20_200, skipped = true), w.next(20_200, playing = true, seeking = false))
        assertNull("a move the owner didn't make (a preview, a handle placed) teaches nothing", w.next(30_200, playing = true, seeking = false))
        w.userMoved()
        assertNull("back is never a skip", w.next(5_000, playing = true, seeking = false))
        w.userMoved()
        assertNull("far ahead is going somewhere, not skipping a scene", w.next(5_000 + TasteMath.MAX_SKIP_MS + 1, playing = true, seeking = false))
    }

    @Test fun holdingTheBarCountsOnceWhenLetGo() {
        val w = TasteMath.Watcher()
        w.next(10_000, true, false)
        assertNull(w.next(40_000, true, seeking = true))
        assertNull(w.next(25_000, true, seeking = true))
        w.userMoved()
        assertEquals(TasteMath.Seen(10_000, 30_000, skipped = true), w.next(30_000, true, seeking = false))
    }

    @Test fun vbPlayersOwnJumpsAreNotTheOwners() {
        val w = TasteMath.Watcher()
        w.next(10_000, true, false)
        w.movedTo(30_000)
        assertNull(w.next(30_000, true, false))
        assertEquals(TasteMath.Seen(30_000, 30_200, false), w.next(30_200, true, false))
    }

    @Test fun theOwnersShortJumpsAreSkipsToo() {
        val w = TasteMath.Watcher()
        w.next(10_000, playing = true, seeking = false)
        w.userMoved()
        assertEquals("a 3 s jump ahead while playing", TasteMath.Seen(10_000, 13_000, skipped = true), w.next(13_000, playing = true, seeking = false))
        assertEquals("then playing on", TasteMath.Seen(13_000, 13_200, skipped = false), w.next(13_200, playing = true, seeking = false))
        w.userMoved()
        assertEquals("paused too", TasteMath.Seen(13_200, 15_200, skipped = true), w.next(15_200, playing = false, seeking = false))
        w.userMoved()
        assertNull("a jump back is never a skip", w.next(5_000, playing = true, seeking = false))
        assertEquals("and doesn't make the next tick one", TasteMath.Seen(5_000, 5_200, false), w.next(5_200, playing = true, seeking = false))
        // Kept in step with another video: VB Player's jump, even right after the owner's.
        w.userMoved(); w.movedTo(40_000)
        assertNull(w.next(40_000, true, false))
    }

    @Test fun aSceneIsJudgedOnlyWithEnoughSeen() {
        assertEquals(Verdict.UNSURE, TasteMath.verdict(Evidence(skippedMs = 100_000)))
        assertEquals(Verdict.SKIPPED, TasteMath.verdict(Evidence(watchedMs = 40_000, skippedMs = 80_000)))
        assertEquals(Verdict.WATCHED, TasteMath.verdict(Evidence(watchedMs = 100_000, skippedMs = 20_000)))
        assertEquals(Verdict.MIXED, TasteMath.verdict(Evidence(watchedMs = 70_000, skippedMs = 50_000)))
    }

    @Test fun lowStarsCountAgainstAndHighStarsFor() {
        val a = LongArray(5).also { it[Scene.CLOSE_HIPS.ordinal] = 30_000 }
        val r = TasteMath.ratings(listOf(1 to a, 2 to a, 3 to a, 5 to a))
        assertEquals(Evidence(likedMs = 30_000, dislikedMs = 60_000), r[Scene.CLOSE_HIPS])
        val both = TasteMath.combine(mapOf(Scene.CLOSE_HIPS to Evidence(watchedMs = 10_000, skippedMs = 50_000)), r)
        assertEquals(Evidence(10_000, 50_000, 30_000, 60_000), both[Scene.CLOSE_HIPS])
        assertEquals(Verdict.SKIPPED, TasteMath.verdict(both[Scene.CLOSE_HIPS]!!))
    }

    @Test fun theOwnersChoiceWins() {
        val ev = mapOf(Scene.TALK to Evidence(skippedMs = 200_000), Scene.ACTION to Evidence(watchedMs = 200_000))
        assertEquals(setOf(Scene.TALK), TasteMath.toSkip(ev, emptyMap()))
        assertEquals(setOf(Scene.ACTION), TasteMath.toSkip(ev, mapOf(Scene.TALK to Choice.NEVER, Scene.ACTION to Choice.ALWAYS)))
    }

    @Test fun skippedScenesBecomeStretchesTheSkipperTakes() {
        val s = TasteMath.scenes(looks, stretches)
        val skip = TasteMath.skipStretches(looks, s, 1000, 20_000, setOf(Scene.TALK, Scene.CLOSE_HIPS))
        assertEquals(listOf(Stretch(0, 5_000, Kind.BREAK), Stretch(8_000, 12_000, Kind.BREAK)), skip)
        assertEquals("a shorter video ends during the talking, before the old close-up",
            listOf(Stretch(0, 4_500, Kind.BREAK)), TasteMath.skipStretches(looks, s, 1000, 4_500, setOf(Scene.TALK, Scene.CLOSE_HIPS)))
        assertTrue("shorter than 4 s plays", TasteMath.skipStretches(looks, s, 1000, 20_000, setOf(Scene.CLOSE_HIPS), minMs = 5_000).isEmpty())
        // Together with the breaks: touching stretches join.
        val all = TasteMath.union(listOf(Stretch(15_000, 20_000, Kind.BREAK)), TasteMath.skipStretches(looks, s, 1000, 20_000, setOf(Scene.ACTION, Scene.CLOSE_HIPS)))
        assertEquals(listOf(Stretch(5_000, 20_000, Kind.BREAK)), all)
        // The break skipper jumps over one as it plays into it.
        assertEquals(12_000L, CatalogMath.breakAt(skip, 8_200)?.endMs)
    }

    @Test fun whatWasLearnedIsKeptAsText() {
        val e = mapOf(Scene.TALK to Evidence(1, 2), Scene.CLOSE_GENITALS to Evidence(30_000, 4_000))
        val back = TasteMath.decode(TasteMath.encode(e))
        assertEquals(Evidence(1, 2), back[Scene.TALK])
        assertEquals(Evidence(30_000, 4_000), back[Scene.CLOSE_GENITALS])
        assertEquals(Evidence(), back[Scene.ACTION])
        assertEquals(Evidence(), TasteMath.decode("garbage")[Scene.TALK])
        val c = mapOf(Scene.ACTION to Choice.NEVER, Scene.TALK to Choice.LEARN, Scene.BREAK to Choice.ALWAYS)
        assertEquals(mapOf(Scene.ACTION to Choice.NEVER, Scene.BREAK to Choice.ALWAYS), TasteMath.decodeChoices(TasteMath.encodeChoices(c)))
        assertEquals(emptyMap<Scene, Choice>(), TasteMath.decodeChoices("NOPE=ALWAYS;TALK=WHAT"))
        val added = TasteMath.add(e, LongArray(5) { 1_000 }, skipped = true)
        assertArrayEquals(longArrayOf(1, 30_000), longArrayOf(added[Scene.TALK]!!.watchedMs, added[Scene.CLOSE_GENITALS]!!.watchedMs))
        assertEquals(1_002L, added[Scene.TALK]!!.skippedMs)
    }
}
