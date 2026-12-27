package app.videobrowser.player.suggest

import app.videobrowser.player.clips.FakeFrames
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** ✨ The overnight look through new videos (docs/ROADMAP-5.md §5.2, §5.5, §5.6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuggestTaskTest {
    private val app get() = SuggestRig.app
    private val read = java.util.Collections.synchronizedList(ArrayList<String>())
    private val files get() = Inbox.scenes(app)
    private val scenes = FakeFrames.scenes(10_000, 25_000, 40_000, life = 12)

    @Before fun setUp() {
        SuggestRig.setUp()
        SuggestTask.allSeen = { true }
        SuggestTask.pause = { Thread.sleep(2) }
        SuggestTask.frames = { _, r -> read += r.name; FakeFrames(level = scenes) }
    }

    @After fun tearDown() = SuggestRig.tearDown()

    private fun phone(vararg v: VideoRef) { SuggestTask.videos = { v.toList() } }

    @Test fun itIsAQuietJobTask() {
        assertEquals("suggest", SuggestTask.id)
        assertEquals(setOf(Need.CHARGING, Need.IDLE), SuggestTask.needs)
        assertEquals(NightRunner.QUIET, NightRunner.jobFor(SuggestTask))
    }

    @Test fun newVideosGetSuggestionsNewestFirstAndOnlyOnce() {
        val a = SuggestRig.video(2); val b = SuggestRig.video(1)
        phone(a, b)
        assertTrue(SuggestTask.due(app, 0))
        assertFalse(SuggestRig.run())
        assertEquals("newest first", listOf(b.name, a.name), read)
        val got = Inbox.all(app).filter { it.key == a.key }
        assertTrue("$got", got.isNotEmpty() && got.size <= 5)
        assertTrue(got.all { it.end - it.start in 3_000..20_000 && it.why == SuggestMath.WHY_LIVELY })
        assertEquals("the cuts are kept", listOf(10_000L, 25_000L, 40_000L), files.found(a.key)!!.cuts)
        assertEquals(120, files.found(a.key)!!.diffs.size)
        assertNull(files.part(a.key))
        read.clear()
        assertFalse(SuggestRig.run())
        assertTrue("not looked at again", read.isEmpty())
    }

    @Test fun privateRemoteShortAndPracticeVideosAreNeverLookedAt() {
        val hidden = SuggestRig.video(3)
        Store.setPrivate(listOf(hidden), true)
        phone(hidden, SuggestRig.video(4, ms = 19_999), SuggestRig.video(5).copy(uri = "http://pc/v.mp4"),
            SuggestRig.video(6).copy(uri = "android.resource://app/raw/practice"), SuggestRig.video(7, ms = 20_000))
        assertFalse(SuggestRig.run())
        assertEquals(listOf("video7.mp4"), read)
        assertFalse(files.doneFile(hidden.key).exists() || files.partFile(hidden.key).exists())
    }

    @Test fun videosInFoldersLeftOutOfTheLibraryAreNotLookedAtAndLoseNothing() {
        val left = SuggestRig.video(1).copy(folder = "Work"); val v = SuggestRig.video(2).copy(folder = "Camera"); val none = SuggestRig.video(3)
        val later = SuggestRig.video(4).copy(folder = "Camera")
        phone(left)
        assertFalse(SuggestRig.run())
        val had = Inbox.all(app)
        assertTrue(had.isNotEmpty())
        read.clear()
        // Left out now: what it had stays for when it's shown again, and new ones there aren't looked at.
        Prefs.hiddenFolders = setOf("Work")
        val new = SuggestRig.video(0).copy(folder = "Work")
        // Left out while the run is on: not looked at either.
        SuggestTask.frames = { _, r -> read += r.name; if (r.key == none.key) Prefs.hiddenFolders = setOf("Work", "Camera"); FakeFrames(level = scenes) }
        phone(left, new, v, none, later)
        assertFalse(SuggestRig.run())
        assertEquals(listOf(v.name, none.name), read)
        assertTrue(Inbox.all(app).containsAll(had))
        assertNotNull(files.found(left.key))
        assertFalse(files.doneFile(new.key).exists() || files.partFile(new.key).exists())
        // Shown again: looked at after all.
        read.clear()
        Prefs.hiddenFolders = emptySet()
        assertFalse(SuggestRig.run())
        assertEquals(listOf(new.name, later.name), read)
    }

    @Test fun offOrBelowTheGateItDoesNothing() {
        phone(SuggestRig.video(1))
        SuggestGate.set(app, false)
        assertFalse(SuggestTask.due(app, 0))
        assertFalse(SuggestRig.run())
        assertTrue(read.isEmpty())
    }

    @Test fun itStopsOnTimeNotOnCount() {
        val clock = AtomicLong(0)
        SuggestTask.mono = { clock.get() }
        // A minute a video: eight fit, of twelve.
        SuggestTask.frames = { _, r -> read += r.name; clock.addAndGet(60_000); FakeFrames(level = scenes) }
        phone(*Array(12) { SuggestRig.video(it + 1) })
        assertTrue("more is left", SuggestRig.run())
        assertEquals(8, read.size)
        assertEquals("the eighth is stopped as the time runs out", 7, files.done().size)
        // The next run goes on.
        SuggestTask.mono = { 0 }
        assertFalse(SuggestRig.run())
        assertEquals(12, files.done().size)
    }

    @Test fun aLongVideoCarriesOnWhereTheLastRunStopped() {
        val v = SuggestRig.video(1, ms = 600_000)
        phone(v)
        val reads = AtomicInteger()
        SuggestTask.frames = { _, _ -> FakeFrames { reads.incrementAndGet(); scenes(it) } }
        var runs = 0
        while (SuggestRig.run(stop = { reads.get() >= (runs + 1) * 300 })) { runs++; assertTrue(runs < 20) }
        assertEquals(4, runs)
        assertTrue("little is read twice: ${reads.get()}", reads.get() in 1200..1210)
        assertEquals(listOf(10_000L, 25_000L, 40_000L), files.found(v.key)!!.cuts)
        assertTrue(Inbox.all(app).isNotEmpty())
    }

    @Test fun itStepsAsideForTheOwnersScan() {
        val v = SuggestRig.video(1)
        phone(v)
        val own = java.util.concurrent.CountDownLatch(1)
        SceneFinder.source = { _, _ -> FakeFrames { own.await(); 30 } }
        val mine = java.util.Collections.synchronizedList(ArrayList<FakeFrames>())
        SuggestTask.frames = { _, _ -> FakeFrames { ms ->
            // The owner starts their scan while this one is at 5 s.
            if (ms == 5_000L && mine.size == 1) SceneFinder.find(app, "content://other", 60_000) {}
            scenes(ms)
        }.also { mine += it } }
        var waited = 0
        SuggestTask.pause = {
            assertTrue("it let go of the video reader", mine.single().closed)
            if (++waited == 5) own.countDown()
            Thread.sleep(2)
        }
        assertFalse(SuggestRig.run())
        assertTrue("it waited", waited >= 5)
        assertEquals("then went on with the rest", 2, mine.size)
        assertEquals("within one picture", 5_000L, mine[0].asked.last())
        assertEquals(5_000L, mine[1].asked.first())
        assertNotNull(files.found(v.key))
        assertFalse("the owner's scan was left alone", SceneFinder.current!!.cancelled)
    }

    @Test fun aVideoHiddenWhileLookedAtLeavesNothing() {
        PrivacyShift.start(app)
        SuggestStep.start(app)
        val v = SuggestRig.video(1); val w = SuggestRig.video(2)
        phone(v, w)
        SuggestTask.frames = { _, r -> FakeFrames { ms ->
            if (r.key == v.key && ms == 30_000L) Store.setPrivate(listOf(v), true)
            scenes(ms)
        } }
        assertFalse(SuggestRig.run())
        SuggestRig.idle()
        assertEquals("only the other's", setOf(files.name(w.key)), files.done())
        assertEquals(1, File(app.filesDir, "scenes").list()!!.size)
        assertTrue(Inbox.all(app).none { it.key == v.key })
        assertFalse(Inbox.file(app).readText().contains(v.name))
    }

    @Test fun aVideoThatCantBeReadIsGivenUpOnAfterAFewRuns() {
        val bad = SuggestRig.video(1); val good = SuggestRig.video(2)
        phone(bad, good)
        var tries = 0
        SuggestTask.frames = { _, r -> if (r.key == bad.key) { tries++; throw IllegalStateException("can't open") } else FakeFrames(level = scenes) }
        repeat(6) { assertFalse("no hurry to try it again", SuggestRig.run()) }
        assertEquals(3, tries)
        assertEquals(2, files.done().size)
        assertTrue(Inbox.all(app).all { it.key == good.key })
    }

    @Test fun beingStoppedAgainAndAgainIsNotAFailure() {
        val v = SuggestRig.video(1)
        phone(v)
        repeat(6) {
            var n = 0
            SuggestTask.frames = { _, _ -> n = 1; FakeFrames(level = scenes) }
            assertTrue(SuggestRig.run(stop = { n > 0 }))
        }
        SuggestTask.frames = { _, _ -> FakeFrames(level = scenes) }
        assertFalse(SuggestRig.run())
        assertTrue(Inbox.all(app).isNotEmpty())
    }

    @Test fun tasteRanksTheScenesAndSaysWhy() {
        // The owner gave 5 stars to a lot of action in another video; this one's action is from 25 to 40 s.
        val other = SuggestRig.video(50, ms = 600_000)
        SuggestRig.looked(other, 0, 600_000)
        Store.addClip(other, 0, 500_000, 1, 5, null)
        val v = SuggestRig.video(1)
        SuggestRig.looked(v, 25_000, 40_000)
        phone(v)
        assertFalse(SuggestRig.run())
        val best = Inbox.all(app).first()
        assertEquals(25_000L..40_000L, best.range)
        assertEquals(SuggestMath.WHY_LIKED, best.why)
    }

    @Test fun deletedVideosSuggestionsGoButNotWhenAndroidShowsOnlySome() {
        val v = SuggestRig.video(1)
        phone(v)
        SuggestRig.run()
        assertTrue(Inbox.all(app).isNotEmpty())
        val w = SuggestRig.video(2, ms = 5_000)
        phone(w)
        SuggestTask.allSeen = { false }
        SuggestRig.run()
        assertTrue(Inbox.all(app).isNotEmpty())
        SuggestTask.allSeen = { true }
        phone()
        SuggestRig.run()
        assertTrue("an empty answer isn't believed", Inbox.all(app).isNotEmpty())
        phone(w)
        SuggestRig.run()
        assertTrue(Inbox.all(app).isEmpty())
        assertTrue(files.done().isEmpty())
    }
}
