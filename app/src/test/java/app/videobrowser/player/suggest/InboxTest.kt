package app.videobrowser.player.suggest

import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.catalog.TasteMath.Scene
import app.videobrowser.player.clips.FakeFrames
import app.videobrowser.player.clips.SceneFiles
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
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

/** ✨ The suggestions waiting, and what ✓ and ✕ do (docs/ROADMAP-5.md §5.4, §5.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InboxTest {
    private val app get() = SuggestRig.app
    private val now get() = System.currentTimeMillis()
    private val v = SuggestRig.video(1); private val w = SuggestRig.video(2)

    @Before fun setUp() = SuggestRig.setUp()
    @After fun tearDown() = SuggestRig.tearDown()

    private fun s(v: VideoRef, start: Long, end: Long = start + 10_000, score: Double = 0.5, made: Long = now) =
        Suggestion(v.key, start, end, score, SuggestMath.WHY_LIVELY, made)
    private fun only() = Inbox.shown(app, listOf(v, w)).single()

    @Test fun theBestFiftyForThirtyDays() {
        val many = List(60) { s(SuggestRig.video(it + 10), 0, score = it / 100.0) }
        Inbox.add(app, many)
        assertEquals(50, Inbox.all(app).size)
        assertEquals("the best first", 0.59, Inbox.all(app).first().score, 1e-9)
        assertEquals(0.10, Inbox.all(app).last().score, 1e-9)
        assertTrue(Inbox.all(app, now + Inbox.KEEP_MS + 1000).isEmpty())
        Inbox.prune(app, null, now + Inbox.KEEP_MS + 1000)
        assertEquals("[]", Inbox.file(app).readText())
    }

    @Test fun itSurvivesARestartAndADamagedFile() {
        val l = listOf(s(v, 0), s(v, 10_000).copy(why = "🛩 Reveal"))
        Inbox.add(app, l)
        Inbox.resetForTest()
        assertEquals(l.toSet(), Inbox.all(app).toSet())
        Inbox.file(app).writeText("""[{"key":"a|1","start":5,"end":5},{"start":1,"end":9},3,{"key":"b|2","start":0,"end":9000,"score":1,"why":"lively","made":${now}}]""")
        Inbox.resetForTest()
        assertEquals(listOf("b|2"), Inbox.all(app).map { it.key })
        Inbox.file(app).writeText("{oops")
        Inbox.resetForTest()
        assertTrue(Inbox.all(app).isEmpty())
    }

    @Test fun theSameStretchIsListedOnce() {
        Inbox.add(app, listOf(s(v, 0), s(v, 10_000)))
        Inbox.add(app, listOf(s(v, 1_000, score = 0.9)))
        assertEquals(setOf(1_000L, 10_000L), Inbox.all(app).map { it.start }.toSet())
    }

    @Test fun keepMakesAClipAndALikeAndNarrowsItsCuts() {
        SuggestRig.looked(v, 0, 60_000)
        Inbox.scenes(app).saveDone(v.key, SceneFiles.Found(60_000, 500, listOf(20_000, 30_000), DoubleArray(120)))
        Inbox.frames = { _, _ -> FakeFrames(level = FakeFrames.scenes(19_700, 29_800)) }
        Inbox.add(app, listOf(s(v, 20_000, 30_000)))
        val clip = Inbox.keep(app, only())!!
        assertEquals("a clip at once", listOf(20_000L to 30_000L), Store.clips(v.key).map { it.start to it.end })
        assertTrue(Inbox.all(app).isEmpty())
        val verdict = Taste.verdicts().single()
        assertTrue(verdict.up)
        assertEquals(v.key, verdict.key)
        assertEquals("the action it holds is learned from", 10_000L, verdict.scenes[Scene.ACTION.ordinal])
        assertTrue(Taste.ratings(app)[Scene.ACTION]!!.likedMs >= 10_000)
        SuggestRig.idle()
        val now = Store.clips(v.key).single()
        assertEquals(clip.id, now.id)
        assertEquals(19_700.0, now.start.toDouble(), 40.0)
        assertEquals(29_800.0, now.end.toDouble(), 40.0)
    }

    @Test fun aKeptClipTheOwnerChangedMeanwhileIsLeftAlone() {
        Inbox.scenes(app).saveDone(v.key, SceneFiles.Found(60_000, 500, listOf(20_000, 30_000), DoubleArray(120)))
        Inbox.frames = { _, _ -> FakeFrames(level = FakeFrames.scenes(19_700, 29_800)) }
        Inbox.add(app, listOf(s(v, 20_000, 30_000)))
        val clip = Inbox.keep(app, only())!!
        Store.updateClip(v.key, clip.copy(end = 27_000))
        SuggestRig.idle()
        assertEquals(20_000L to 27_000L, Store.clips(v.key).single().let { it.start to it.end })
    }

    @Test fun rejectIsADislikeThatTurnsDownOnlyThatStretch() {
        SuggestRig.looked(v, 0, 60_000)
        Inbox.add(app, listOf(s(v, 20_000)))
        Inbox.reject(app, only())
        assertTrue(Inbox.all(app).isEmpty())
        assertTrue(Store.clips(v.key).isEmpty())
        val verdict = Taste.verdicts().single()
        assertFalse(verdict.up)
        assertEquals(10_000L, Taste.ratings(app)[Scene.ACTION]!!.dislikedMs)
        assertTrue("the minute of action around it still plays, and still goes into ✂ Keep the action", Taste.turnedDown(app, v).isEmpty())
    }

    @Test fun bothCanBeTakenBack() {
        Inbox.add(app, listOf(s(v, 20_000)))
        val i = only()
        val clip = Inbox.keep(app, i)
        Inbox.undo(app, i, clip)
        assertTrue(Store.clips(v.key).isEmpty() && Taste.verdicts().isEmpty())
        assertEquals(i, only())
        Inbox.reject(app, i)
        Inbox.undo(app, i, null)
        assertTrue(Taste.verdicts().isEmpty())
        assertEquals(i, only())
    }

    @Test fun aVideoTurnedPrivateLosesItsSuggestionsAndItsScenes() {
        PrivacyShift.start(app)
        SuggestStep.start(app)
        val files = Inbox.scenes(app)
        for (x in listOf(v, w)) files.saveDone(x.key, SceneFiles.Found(60_000, 500, listOf(1), DoubleArray(2)))
        Inbox.add(app, listOf(s(v, 0), s(w, 0)))
        val before = Inbox.shown(app, listOf(v, w)).first { it.video == v }
        Store.setPrivate(listOf(v), true)
        assertEquals("at once, before anything was cleaned up", listOf(w), Inbox.shown(app, listOf(v, w)).map { it.video })
        assertTrue(Inbox.all(app).none { it.key == v.key })
        SuggestRig.idle()
        assertFalse(Inbox.file(app).readText().contains(v.name))
        assertEquals(setOf(files.name(w.key)), files.done())
        // A tap on a card still showing does nothing to it.
        assertNull(Inbox.keep(app, before))
        Inbox.reject(app, before)
        Inbox.undo(app, before, null)
        assertTrue(Store.clips(v.key).isEmpty() && Taste.verdicts().isEmpty())
        assertTrue(Inbox.all(app).none { it.key == v.key })
        // Public again: it's looked at again, nothing of before comes back.
        Store.setPrivate(listOf(v), false)
        SuggestRig.idle()
        assertTrue(Inbox.all(app).none { it.key == v.key })
    }

    @Test fun oneHiddenBeforeTheAppLastClosedIsCleanedUpAtStart() {
        Inbox.add(app, listOf(s(v, 0)))
        Store.setPrivate(listOf(v), true)
        PrivacyShift.start(app)
        SuggestStep.start(app)
        SuggestRig.idle()
        assertEquals("[]", Inbox.file(app).readText())
    }

    @Test fun aRenamedVideoKeepsThemAndOneMovedIntoTheVaultDoesNot() {
        PrivacyShift.start(app)
        SuggestStep.start(app)
        val files = Inbox.scenes(app)
        files.saveDone(v.key, SceneFiles.Found(60_000, 500, listOf(1), DoubleArray(2)))
        Inbox.add(app, listOf(s(v, 0)))
        val renamed = v.copy(name = "better name.mp4")
        Store.touch(v)
        Store.relocate(v, renamed, private = false)
        SuggestRig.idle()
        assertEquals(listOf(renamed), Inbox.shown(app, listOf(renamed)).map { it.video })
        assertNotNull(files.found(renamed.key))
        assertNull(files.found(v.key))
        val vaulted = renamed.copy(uri = "file:///vault/x", name = "better name (1).mp4")
        Store.relocate(renamed, vaulted, private = true)
        SuggestRig.idle()
        assertTrue(files.done().isEmpty())
        assertEquals("[]", Inbox.file(app).readText())
    }

    @Test fun onlyWhatCanBeWatchedAndIsNoClipYetShows() {
        Inbox.add(app, listOf(s(v, 0), s(v, 20_000), s(SuggestRig.video(3), 0), s(w, 0)))
        Store.addClip(v, 1_000, 9_000, 1, 0, null)
        val main = Store.addClip(v, 0, 60_000, 1, 0, null)
        Store.updateClip(v.key, main.copy(name = "Main part"))
        val got = Inbox.shown(app, listOf(v, w.copy(uri = "http://pc/w.mp4")))
        assertEquals("not a clip's, not a deleted video's, not the PC's", listOf(20_000L), got.map { it.s.start })
    }
}
