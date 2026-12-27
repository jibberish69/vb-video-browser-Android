package app.videobrowser.player.clips

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 🎬 Looking through a video for its scenes (docs/ROADMAP-5.md §5.2), with made-up pictures. */
class SceneScanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val video = FakeFrames.scenes(20_000, 45_000, life = 8)

    @Test fun findsTheCutsAndKeepsEveryChange() {
        val r = SceneScan(FakeFrames(level = video)) { false }.run(60_000)!!
        assertEquals(500L, r.stepMs)
        assertEquals(120, r.diffs.size)
        assertEquals(listOf(20_000L, 45_000L), r.cuts)
        assertTrue(r.anyRead)
        assertEquals(0.0, r.diffs[0], 0.0)
        assertTrue("the life between the cuts shows too", r.diffs[3] > 0 && r.diffs[3] < r.diffs[40])
    }

    @Test fun neverAsksForExactFrames() {
        val f = FakeFrames(level = video)
        SceneScan(f) { false }.run(60_000)
        assertEquals(0, f.exact)
        assertEquals(120, f.asked.size)
    }

    @Test fun stoppingIsHonouredWithinOneStepAndCarryingOnGivesTheSameAsOneRun() {
        val whole = SceneScan(FakeFrames(level = video)) { false }.run(60_000)!!
        val files = SceneFiles(tmp.root)
        for (at in listOf(0, 1, 7, 40, 41, 50, 99, 119)) {
            val f = FakeFrames(level = video)
            var saved: SceneScan.Progress? = null
            assertNull(SceneScan(f) { f.asked.size >= at }.run(60_000, save = { saved = it }))
            assertEquals("stopped at once", at, f.asked.size)
            assertEquals(at, saved!!.next)
            // Through the file, as another slice reads it.
            files.savePart("k", SceneFiles.Part(saved!!, 1))
            val back = files.part("k")!!
            assertEquals(1, back.tries)
            val g = FakeFrames(level = video)
            val r = SceneScan(g) { false }.run(60_000, from = back.progress)!!
            assertArrayEquals("stopped at $at", whole.diffs, r.diffs, 0.0)
            assertEquals(whole.cuts, r.cuts)
            assertEquals("only the rest is read, and the picture before it", 120 - at + (if (at > 0) 1 else 0), g.asked.size)
        }
    }

    @Test fun aPictureThatCantBeReadIsComparedAcrossAlsoWhenCarryingOn() {
        val holes: (Long) -> Int? = { ms -> if (ms in 19_500..20_500) null else video(ms) }
        val whole = SceneScan(FakeFrames(level = holes)) { false }.run(60_000)!!
        assertEquals(listOf(21_000L, 45_000L), whole.cuts)
        // Stopped inside the hole: the last picture that could be read is the one compared with.
        val f = FakeFrames(level = holes)
        var saved: SceneScan.Progress? = null
        SceneScan(f) { f.asked.size >= 41 }.run(60_000, save = { saved = it })
        assertEquals(38, saved!!.last)
        val r = SceneScan(FakeFrames(level = holes)) { false }.run(60_000, from = saved)!!
        assertArrayEquals(whole.diffs, r.diffs, 0.0)
    }

    @Test fun progressIsKeptEveryFiftyPicturesAndAtTheEnd() {
        val at = ArrayList<Int>()
        SceneScan(FakeFrames(level = video)) { false }.run(60_000, save = { at += it.next })
        assertEquals(listOf(50, 100, 120), at)
        // All of it done already: nothing is read again.
        val f = FakeFrames(level = video)
        val done = SceneScan(FakeFrames(level = video)) { false }.run(60_000)!!
        val r = SceneScan(f) { false }.run(60_000, from = SceneScan.Progress(60_000, 120, 119, done.diffs))!!
        assertEquals(done.cuts, r.cuts)
        assertTrue(f.asked.isEmpty())
    }

    @Test fun progressOfAnotherLengthIsNotUsed() {
        val f = FakeFrames(level = video)
        val r = SceneScan(f) { false }.run(60_000, from = SceneScan.Progress(50_000, 40, 39, DoubleArray(40) { 1.0 }))!!
        assertEquals(120, f.asked.size)
        assertEquals(listOf(20_000L, 45_000L), r.cuts)
    }

    @Test fun aVideoThatGivesNoPictureSaysSo() {
        val r = SceneScan(FakeFrames { null }) { false }.run(60_000)!!
        assertFalse(r.anyRead)
        assertTrue(r.cuts.isEmpty())
    }

    @Test fun refiningFindsTheFrameTheKeyFramesMissed() {
        // Key frames every 2 s, the change at 21.3 s.
        val f = FakeFrames(gopMs = 2_000, level = FakeFrames.scenes(21_300))
        val r = SceneScan(f) { false }.run(60_000)!!
        assertEquals(listOf(22_000L), r.cuts)
        val exact = SceneScan.refineCut(f, 22_000, 60_000)!!
        assertEquals(21_300.0, exact.toDouble(), 40.0)
        assertNull("no change there", SceneScan.refineCut(f, 40_000, 60_000))
    }

    @Test fun whatWasFoundIsKeptByAHashOfTheVideo() {
        val files = SceneFiles(tmp.root)
        val key = "beach.mp4|1000"
        files.savePart(key, SceneFiles.Part(SceneScan.Progress(60_000, 2, 1, doubleArrayOf(0.0, 0.5)), 0))
        files.saveDone(key, SceneFiles.Found(60_000, 500, listOf(20_000, 45_000), doubleArrayOf(0.0, 0.123456)))
        assertNull("the part goes", files.part(key))
        val f = files.found(key)!!
        assertEquals(listOf(20_000L, 45_000L), f.cuts)
        assertEquals(0.1235, f.diffs[1], 0.00001)
        assertEquals(setOf(files.name(key)), files.done())
        assertTrue(tmp.root.list()!!.none { "beach" in it })

        files.move(key, "shore.mp4|1000")
        assertNull(files.found(key))
        assertNotNull(files.found("shore.mp4|1000"))
        files.saveDone(key, f)
        files.keepOnly(listOf(key))
        assertEquals(setOf(files.name(key)), files.done())
        files.delete(key)
        assertTrue(tmp.root.list()!!.isEmpty())
    }

    @Test fun aDamagedFileIsAsIfItWasNeverThere() {
        val files = SceneFiles(tmp.root)
        files.partFile("k").writeText("1,0,60000,5,4\n0.1,0.2")
        assertNull("fewer changes than it says", files.part("k"))
        files.partFile("k").writeText("rubbish")
        assertNull(files.part("k"))
        files.doneFile("k").writeText("")
        assertNull(files.found("k"))
    }
}
