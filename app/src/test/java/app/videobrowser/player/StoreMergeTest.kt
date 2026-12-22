package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoreMerge
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.player.ClipNames
import org.json.JSONArray
import org.json.JSONObject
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

/** 🛩 [Store.mergeInto] and its undo (docs/ROADMAP-5.md §7.3): nothing the owner saved is ever lost by it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreMergeTest {
    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val copy = VideoRef("content://media/external/video/media/1", "dji_fly.mp4", 1_000, 60_500, 1280, 720, "DJI Album", 5, 1)
    private val original = VideoRef("content://media/external/video/media/2", "DJI_0042.MP4", 9_000, 60_000, 3840, 2160, "Camera", 4, 2)
    private val other = VideoRef("content://media/external/video/media/3", "Beach.mp4", 5_000, 60_000)
    private val file get() = File(app.filesDir, "videos.json")
    private val public = Store.Viewer(false, false)

    @Before fun setUp() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Store.resetForTest(); file.delete(); Store.init(app)
    }

    @After fun tearDown() { Store.resetForTest(); file.delete() }

    private fun clip(id: String, a: Long, b: Long, name: String = "", rating: Int = 0, zoom: Zoom? = null, tags: List<String> = emptyList()) =
        Clip(id, a, b, 1, rating, zoom, true, 7L, name, tags)

    private fun spans(v: VideoRef) = Store.clips(v.key).map { it.start to it.end }.sortedBy { it.first }
    private fun merge(offset: Long = 750) = Store.mergeInto(copy, original, offset)!!

    /** All that is saved of the videos, whatever order it's in (the undo and time stamps left out). */
    private fun saved(): String {
        fun norm(x: Any?): String = when (x) {
            is JSONObject -> x.keys().asSequence().sorted().filterNot { it in setOf("updated", "merges") }.joinToString(",", "{", "}") { it + ":" + norm(x.get(it)) }
            is JSONArray -> (0 until x.length()).map { norm(x.get(it)) }.sorted().joinToString(",", "[", "]")
            else -> x.toString()
        }
        assertTrue(Store.saveNow())
        return norm(JSONObject(file.readText()))
    }

    private fun restart() { assertTrue(Store.saveNow()); Store.resetForTest(); Store.init(app); assertNull(Store.lastError) }

    private fun fill() {
        Store.addClip(copy, clip("a", 1_000, 5_000, "Take-off", 4, Zoom(2f, 0.3f, 0.6f), listOf("sea")))
        Store.addClip(copy, clip("b", 2_000, 6_000))
        Store.addClip(copy, clip("twin", 20_000, 25_000, tags = listOf("boat")))
        Store.addClip(copy, clip("main", 3_000, 50_000, ClipNames.MAIN))
        Store.addClip(original, clip("o", 20_700, 25_800, "Boat"))
        Store.addClip(original, clip("a", 30_000, 31_000))
        listOf(4_000L, 9_000L, 60_400L).forEach { Store.addMark(copy, it) }
        Store.addMark(original, 9_800)
        Store.setRemovals(copy, listOf(10_000L..12_000L))
        Store.setTags(copy, listOf("Holiday", "x")); Store.setTags(original, listOf("holiday"))
        Store.setFavorite(copy, true)
        Store.setSubtitles(copy, "content://subs/1", 100)
        Store.addPlayTime(copy, 5_000); Store.addPlayTime(original, 2_000)
        Store.addView(original); Store.addView(copy); Store.savePosition(copy, 8_000, 60_500)
        val cue = ClipCaption("cue1", 1_500, 2_500, "Up we go")
        Store.saveEdit(Edit("e1", "Best of", listOf(
            EditPart(copy, 1_000, 4_000, 2f, Zoom(2f, 0.5f, 0.5f), 0.5f, listOf(cue)), EditPart(other, 0, 1_000),
            EditPart(copy, 1_200, 4_500, clipCaptions = listOf(cue)), EditPart(original, 5_000, 6_000),
        )))
        Store.newPlaylist("Just the copy", listOf(other, copy), private = false)
        Store.newPlaylist("Both", listOf(copy, other, original), private = false)
    }

    @Test fun everythingMovesShiftedAndNothingIsDoubled() {
        fill()
        val r = merge()
        assertFalse(r.copyNeeded)
        assertEquals(4, r.clips); assertEquals(1, r.edits); assertEquals(2, r.playlists)
        assertTrue(Store.clips(copy.key).isEmpty()); assertTrue(Store.marks(copy.key).isEmpty()); assertTrue(Store.removals(copy.key).isEmpty())
        val now = Store.clips(original.key)
        assertEquals("overlapping ones both, the one it had once",
            listOf(1_750L to 5_750L, 2_750L to 6_750L, 3_750L to 50_750L, 20_700L to 25_800L, 30_000L to 31_000L), spans(original))
        assertEquals(now.size, now.map { it.id }.toSet().size)
        now.first { it.start == 1_750L }.let { assertEquals("Take-off", it.name); assertEquals(4, it.rating); assertEquals(Zoom(2f, 0.3f, 0.6f), it.zoom); assertEquals(7L, it.created) }
        assertEquals("what the copy said of the same clip is kept", listOf("boat"), now.first { it.id == "o" }.tags)
        assertEquals("Boat", now.first { it.id == "o" }.name)
        assertEquals("the same moment once, one past the end at the end", listOf(4_750L, 9_800L, 60_000L), Store.marks(original.key))
        assertEquals(listOf(10_750L..12_750L), Store.removals(original.key))
        val rec = Store.get(original.key)!!
        assertEquals(listOf("holiday", "x"), rec.tags); assertTrue(rec.fav)
        assertEquals(2, rec.views); assertEquals(7_000L, rec.playMs); assertEquals(8_750L, rec.pos)
        assertEquals("content://subs/1" to 850L, Store.subtitles(original.key))
        val e = Store.edit("e1")!!
        assertEquals(listOf(original.key, other.key, original.key, original.key), e.parts.map { it.video.key })
        assertEquals(original.uri, e.parts[0].video.uri)
        assertEquals(1_750L to 4_750L, e.parts[0].start to e.parts[0].end)
        assertEquals(2f, e.parts[0].speed); assertEquals(0.5f, e.parts[0].volume)
        assertEquals(2_250L to 3_250L, e.parts[2].clipCaptions.single().let { it.sourceStartMs to it.sourceEndMs })
        assertEquals(5_000L, e.parts[3].start)
        val lists = Store.playlists().associateBy { it.name }
        assertEquals(listOf(other.key, original.key), lists.getValue("Just the copy").videos.map { it.key })
        assertEquals(listOf(original.key, other.key), lists.getValue("Both").videos.map { it.key })
        assertTrue("nothing uses the copy any more", Store.edits().none { x -> x.parts.any { it.video.key == copy.key } })
    }

    @Test fun undoPutsItAllBackAlsoAfterARestart() {
        fill()
        val before = saved()
        val id = merge().undoId!!
        assertFalse(before == saved())
        restart()
        assertEquals(listOf(id), Store.merges(public).map { it.id })
        assertTrue(Store.undoMerge(id))
        assertEquals(before, saved())
        assertFalse("once", Store.undoMerge(id))
        assertTrue(Store.merges(public).isEmpty())
    }

    @Test fun undoLeavesWhatWasDoneSince() {
        fill()
        val id = merge().undoId!!
        val moved = Store.clips(original.key).first { it.start == 1_750L }
        Store.updateClip(original.key, moved.copy(name = "Lift-off"))
        Store.addClip(original, clip("new", 40_000, 41_000))
        Store.addClip(copy, clip("late", 42_000, 43_000))
        val e = Store.edit("e1")!!
        Store.saveEdit(e.copy(name = "Renamed", parts = listOf(e.parts[1], e.parts[0], e.parts[2].copy(end = 5_000), e.parts[3])))
        assertTrue(Store.undoMerge(id))
        assertEquals("the one worked on stays too", listOf(1_750L to 5_750L, 20_700L to 25_800L, 30_000L to 31_000L, 40_000L to 41_000L), spans(original))
        assertEquals(listOf(1_000L to 5_000L, 2_000L to 6_000L, 3_000L to 50_000L, 20_000L to 25_000L, 42_000L to 43_000L), spans(copy))
        val now = Store.edit("e1")!!
        assertEquals("Renamed", now.name)
        assertEquals(listOf(other.key, copy.key, original.key, original.key), now.parts.map { it.video.key })
        assertEquals(1_000L, now.parts[1].start)
        assertEquals("its caption too, at the copy's time", 1_500L, now.parts[1].clipCaptions.single().sourceStartMs)
        assertEquals(2_250L, now.parts[2].clipCaptions.single().sourceStartMs)
    }

    @Test fun clampsAndLeavesOnTheCopyWhatHasNoPlaceThere() {
        Store.addClip(copy, clip("start", 100, 4_000)); Store.addClip(copy, clip("gone", 0, 1_200)); Store.addClip(copy, clip("tiny", 5_000, 5_200))
        val r = merge(-1_000)
        assertEquals("cut at the start; one the owner made that short stays that short", listOf(0L to 3_000L, 4_000L to 4_200L), spans(original))
        assertEquals("under 300 ms left of it: not moved, not lost", listOf(0L to 1_200L), spans(copy))
        assertEquals(1, r.clipsLeft); assertTrue(r.copyNeeded)
        Store.undoMerge(r.undoId!!)
        assertEquals(3, Store.clips(copy.key).size); assertTrue(Store.clips(original.key).isEmpty())
        // At the end.
        Store.addClip(copy, clip("end", 55_000, 60_500))
        merge(750)
        assertTrue(55_750L to 60_000L in spans(original))
    }

    @Test fun aTimelineThatWouldntFitIsLeftAsItIs() {
        Store.saveEdit(Edit("e1", "Start", listOf(EditPart(copy, 0, 1_100), EditPart(copy, 5_000, 6_000))))
        Store.addClip(copy, clip("a", 5_000, 6_000))
        val r = merge(-1_000)
        assertEquals(1, r.editsLeft); assertTrue(r.copyNeeded)
        assertEquals(listOf(copy.key, copy.key), Store.edit("e1")!!.parts.map { it.video.key })
        assertEquals(listOf(0L, 5_000L), Store.edit("e1")!!.parts.map { it.start })
        assertEquals(1, Store.clips(original.key).size)
    }

    @Test fun differentNamesOrZoomsOverTheSameMomentsAreBothKept() {
        Store.addClip(copy, clip("a", 0, 1_000, "Jump")); Store.addClip(original, clip("b", 50, 1_050, "Splash"))
        Store.addClip(copy, clip("c", 5_000, 6_000, zoom = Zoom(2f, 0.1f, 0.1f))); Store.addClip(original, clip("d", 5_000, 6_000, zoom = Zoom(2f, 0.9f, 0.9f)))
        merge(0)
        assertEquals(4, Store.clips(original.key).size)
    }

    @Test fun theOriginalsMainPartWinsAndTheCopysIsAClip() {
        Store.addClip(copy, clip("m", 1_000, 50_000, ClipNames.MAIN, 5)); Store.addClip(original, clip("n", 2_000, 40_000, ClipNames.MAIN))
        val r = merge()
        assertTrue("and the owner is told", r.mainKept); assertFalse(r.copyNeeded)
        assertTrue(Store.clips(copy.key).isEmpty())
        assertEquals(listOf(2_000L to 40_000L), Store.clips(original.key).filter { it.name == ClipNames.MAIN }.map { it.start to it.end })
        Store.clips(original.key).single { it.name != ClipNames.MAIN }.let { assertEquals(StoreMerge.COPY_MAIN, it.name); assertEquals(1_750L to 50_750L, it.start to it.end); assertEquals(5, it.rating) }
        assertTrue(Store.undoMerge(r.undoId!!))
        assertEquals(ClipNames.MAIN, Store.clips(copy.key).single().name)
        assertEquals(listOf("n"), Store.clips(original.key).map { it.id })
        // The same Main part on both is one; none on the original: the copy's is.
        Store.updateClip(original.key, Store.clips(original.key).single().copy(start = 1_750, end = 50_700))
        assertFalse(merge().mainKept)
        assertEquals(1, Store.clips(original.key).size); assertEquals(5, Store.clips(original.key).single().rating)
        Store.addClip(copy, clip("m2", 1_000, 50_000, ClipNames.MAIN))
        Store.deleteClip(original.key, Store.clips(original.key).single().id)
        merge()
        assertEquals(ClipNames.MAIN, Store.clips(original.key).single().name)
    }

    /* ---------- several moves of the same videos ---------- */

    private val second = VideoRef("content://media/external/video/media/4", "second.mp4", 2_000, 60_000, 1280, 720, "DJI Album", 6, 4)
    private fun move(a: VideoRef, b: VideoRef) = Store.mergeInto(a, b, 0)!!.undoId!!

    @Test fun anOlderMoveIsNotTakenBackWhileALaterOneRestsOnIt() {
        for (v in listOf(copy, second)) { Store.addClip(v, clip("c" + v.size, 1_000, 5_000)); Store.addMark(v, 3_000); Store.setTags(v, listOf("sea")) }
        val a = move(copy, original)
        val b = move(second, original)
        assertEquals("one clip, from both", 1, Store.clips(original.key).size)
        Store.toBin(listOf(second))
        assertFalse(Store.undoMerge(a))
        assertEquals(1, Store.clips(original.key).size); assertEquals(listOf(3_000L), Store.marks(original.key)); assertEquals(listOf("sea"), Store.get(original.key)!!.tags)
        assertEquals("and what to do is said", listOf(null, second.key), Store.merges(public).map { it.after?.key })
        restart()
        assertFalse(Store.undoMerge(a))
        Store.fromBin(listOf(second))
        assertTrue("newest first", Store.undoMerge(b)); assertTrue(Store.undoMerge(a))
        for (v in listOf(copy, second)) { assertEquals(1, Store.clips(v.key).size); assertEquals(listOf(3_000L), Store.marks(v.key)) }
        assertTrue(Store.clips(original.key).isEmpty())
    }

    @Test fun onceALaterCopyIsGoneForGoodTheOlderMoveStays() {
        for (v in listOf(copy, second)) Store.addClip(v, clip("c" + v.size, 1_000, 5_000))
        val a = move(copy, original)
        move(second, original)
        Store.forget(listOf(second))
        assertFalse(Store.undoMerge(a)); assertTrue(Store.merges(public).isEmpty())
        assertEquals("still there for the video that's gone", 1, Store.clips(original.key).size)
    }

    @Test fun aChainOfMovesIsTakenBackFromItsEnd() {
        Store.addClip(copy, clip("c", 1_000, 5_000))
        val one = move(copy, second)
        val two = move(second, original)
        assertFalse(Store.undoMerge(one))
        assertEquals(listOf(0, 0, 1), listOf(copy, second, original).map { Store.clips(it.key).size })
        assertTrue(Store.undoMerge(two)); assertTrue(Store.undoMerge(one))
        assertEquals(listOf(1, 0, 0), listOf(copy, second, original).map { Store.clips(it.key).size })
    }

    @Test fun oneThatCantBeReadTakesTheOlderOnesWithIt() {
        for (v in listOf(copy, second)) Store.addClip(v, clip("c" + v.size, 1_000, 5_000))
        move(copy, original); move(second, original)
        assertTrue(Store.saveNow())
        val o = JSONObject(file.readText())
        o.getJSONArray("merges").put(1, JSONObject())
        Store.resetForTest(); file.writeText(o.toString()); Store.init(app)
        assertNull(Store.lastError); assertTrue(Store.merges(public).isEmpty())
    }

    @Test fun noUndoWhileTheOriginalIsInRecentlyDeleted() {
        fill()
        val before = Store.clips(copy.key).toSet()
        val id = merge().undoId!!
        Store.toBin(listOf(original))
        assertFalse(Store.undoMerge(id))
        assertTrue(Store.merges(public).single().originalBinned)
        assertTrue(Store.clips(copy.key).isEmpty())
        assertNull("nor is anything moved to it there", Store.mergeInto(copy, original, 0))
        Store.fromBin(listOf(original))
        assertTrue(Store.undoMerge(id))
        assertEquals(before, Store.clips(copy.key).toSet()); assertEquals(2, Store.clips(original.key).size)
    }

    /* ---------- the copy being deleted ---------- */

    @Test fun whatIsSavedOnACopyUntilItsFileGoesFollowsInTheSameStep() {
        for (trashed in listOf(true, false)) {
            Store.addClip(copy, clip("a$trashed", 1_000, 5_000)); merge()
            val n = Store.clips(original.key).size
            Store.addClip(copy, clip("late$trashed", 20_000L + 1_000 * n, 23_000L + 1_000 * n)); Store.addMark(copy, 30_000)
            Store.saveEdit(Edit("late$trashed", "Late", listOf(EditPart(copy, 7_000, 8_000))))
            Store.copyGone(copy, original, 750, trashed)
            assertEquals(n + 1, Store.clips(original.key).size); assertTrue(30_750L in Store.marks(original.key))
            assertEquals(original.key, Store.edit("late$trashed")!!.parts.single().video.key)
            assertEquals(trashed, Store.inBin(copy.key)); assertNull(Store.get(copy.key))
            if (trashed) Store.fromBin(listOf(copy))
        }
        // Gone for good with something that has no place in the original: kept all the same.
        Store.addClip(copy, clip("early", 0, 1_000))
        Store.copyGone(copy, original, -5_000, trashed = false)
        assertEquals("early", Store.clips(copy.key).single().id)
    }

    @Test fun nothingOutlivesACopysDeletionThatDidntHappen() {
        merge(); restart()
        assertFalse("no mark in what is saved", file.readText().contains("mergesGoing"))
        Store.addClip(copy, clip("later", 20_000, 21_000))
        Store.toBin(listOf(copy))
        assertTrue(Store.clips(original.key).none { it.id == "later" })
    }

    @Test fun bothDeletedTogetherAndOnlyTheCopyRestoredItHasItsOwn() {
        Store.addClip(copy, clip("a", 1_000, 5_000)); merge()
        Store.addClip(copy, clip("later", 20_000, 21_000))
        Store.toBin(listOf(copy, original))
        Store.fromBin(listOf(copy))
        assertEquals(listOf("later"), Store.clips(copy.key).map { it.id })
        // And by the copies' own screen, the original deleted while Android was asking.
        Store.toBin(emptyList())
        Store.copyGone(copy, original, 0, trashed = true); Store.fromBin(listOf(copy))
        assertEquals(listOf("later"), Store.clips(copy.key).map { it.id })
    }

    /* ---------- the original's own things ---------- */

    @Test fun undoNeverTakesWhatADuplicateOfTheOriginalBrought() {
        val twin = VideoRef("content://media/external/video/media/9", "DJI_0042 (1).MP4", 9_000, 60_000, 3840, 2160, "Camera", 4, 9)
        // Either name may be the one that stays.
        for (back in listOf(false, true)) {
            Store.resetForTest(); file.delete(); Store.init(app)
            Store.setTags(copy, listOf("sea", "boat")); Store.setFavorite(copy, true); Store.addMark(copy, 9_000); Store.addMark(copy, 20_000); Store.setRemovals(copy, listOf(2_000L..4_000L, 5_000L..7_000L))
            val id = merge(0).undoId!!
            Store.setTags(twin, listOf("Sea")); Store.setFavorite(twin, true); Store.addMark(twin, 9_100); Store.setRemovals(twin, listOf(2_000L..4_000L))
            val stays = if (back) twin else original
            Store.relocate(if (back) original else twin, stays, false)
            restart()
            assertTrue(Store.undoMerge(id))
            val o = Store.get(stays.key)!!
            assertEquals("its own tag, and not the copy's other", listOf("sea"), o.tags.map { it.lowercase() })
            assertTrue(o.fav); assertEquals("one mark there, not two", 1, o.marks.size); assertEquals(listOf(2_000L..4_000L), o.removals.toList())
            assertEquals(2, Store.marks(copy.key).size)
        }
    }

    @Test fun undoNeverTakesWhatTheOwnerPutThereAgain() {
        Store.setTags(copy, listOf("sea")); Store.setFavorite(copy, true); Store.addMark(copy, 9_000)
        val id = merge(0).undoId!!
        Store.setTags(original, emptyList()); Store.setFavorite(original, false); Store.removeMark(original.key, 9_000)
        Store.setTags(original, listOf("sea")); Store.setFavorite(original, true); Store.addMark(original, 9_000)
        assertTrue(Store.undoMerge(id))
        Store.get(original.key)!!.let { assertEquals(listOf("sea"), it.tags); assertTrue(it.fav); assertEquals(listOf(9_000L), it.marks.toList()) }
    }

    /* ---------- the private area ---------- */

    @Test fun aLaterMoveOnTheOtherSideIsNeverNamed() {
        for (v in listOf(copy, second)) Store.addClip(v, clip("c" + v.size, 1_000, 5_000))
        val a = move(copy, original); move(second, original)
        assertEquals(second.key, Store.merges(public).last().after!!.key)
        Store.setPrivate(listOf(second), true)
        Store.merges(public).single().let { assertEquals(a, it.id); assertTrue("can't be undone", it.waits); assertNull("and nothing says for which video", it.after) }
        assertFalse(Store.undoMerge(a))
        // The other way round: the private area doesn't name a public one as if it were in there.
        Store.setPrivate(listOf(copy, original), true); Store.setPrivate(listOf(second), false)
        Store.merges(Store.Viewer(true, false)).single().let { assertTrue(it.waits); assertNull(it.after) }
        assertTrue(Store.merges(Store.Viewer(true, true)).isEmpty())
    }

    @Test fun aPrivateTimelineThatNeedsTheCopyIsCountedApart() {
        Store.saveEdit(Edit("p", "Secret", listOf(EditPart(copy, 0, 1_000), EditPart(other, 0, 1_000))))
        Store.saveEdit(Edit("q", "Open", listOf(EditPart(copy, 0, 1_000))))
        Store.setPrivate(listOf(other), true)
        Store.mergeInto(copy, original, -5_000)!!.let { assertEquals(2, it.editsLeft); assertEquals(1, it.editsHidden); assertTrue(it.copyNeeded) }
    }

    /* ---------- a damaged file ---------- */

    private val tmp get() = File(app.filesDir, "videos.json.tmp")
    private fun damaged() = app.filesDir.listFiles()!!.filter { it.name.startsWith("videos.json.damaged-") }

    @Test fun aDamagedFileIsKeptAsideAndTheWholeOneBesideItLoaded() {
        Store.addClip(copy, clip("a", 1_000, 5_000)); assertTrue(Store.saveNow())
        val whole = file.readText()
        Store.resetForTest()
        // Cut short, and an empty one, as a phone that lost power leaves it.
        for (bad in listOf(whole.take(whole.length / 2), "")) {
            file.writeText(bad); tmp.writeText(whole)
            Store.init(app)
            assertFalse(Store.writeBlocked); assertNull(Store.lastError)
            assertEquals("a", Store.clips(copy.key).single().id)
            assertEquals(bad, damaged().single().readText()); assertEquals(whole, file.readText()); assertFalse(tmp.exists())
            assertTrue(Store.saveNow())
            Store.resetForTest(); damaged().forEach { it.delete() }
        }
        // Stopped between setting it aside and giving the whole one its name.
        file.renameTo(File(app.filesDir, "videos.json.damaged-1")); tmp.writeText(whole)
        Store.init(app)
        assertEquals("a", Store.clips(copy.key).single().id)
        damaged().forEach { it.delete() }
    }

    @Test fun theOneBesideItIsNeverPreferredToAFileThatCanBeRead() {
        Store.addClip(copy, clip("a", 1_000, 5_000)); assertTrue(Store.saveNow())
        val whole = file.readText()
        Store.addClip(copy, clip("b", 10_000, 15_000)); assertTrue(Store.saveNow())
        val newer = file.readText()
        Store.resetForTest(); tmp.writeText(whole); Store.init(app)
        assertEquals(2, Store.clips(copy.key).size); assertTrue(damaged().isEmpty())
        // Neither can be read: nothing is touched, and saving is paused as before.
        Store.resetForTest(); file.writeText(newer.dropLast(9)); tmp.writeText(whole.dropLast(9)); Store.init(app)
        assertTrue(Store.writeBlocked); assertEquals(newer.dropLast(9), file.readText()); assertEquals(whole.dropLast(9), tmp.readText()); assertTrue(damaged().isEmpty())
        Store.resetForTest(); tmp.delete()
    }

    /* ---------- writing ---------- */

    @Test fun beingStoppedWhileSavingIsNotAnError() {
        Store.addMark(copy, 1_000)
        var said: Boolean? = null
        var thrown: Throwable? = null
        val t = Thread { Thread.currentThread().interrupt(); said = Store.saveNow() }
        t.setUncaughtExceptionHandler { _, e -> thrown = e }
        t.start(); t.join(10_000)
        assertNull(thrown); assertEquals("not known to be written", false, said)
    }

    @Test fun writesLandInTheOrderTheyWereTaken() {
        assertTrue(Store.saveNow())
        // The first write has taken what is saved, and is held up before the writer has it.
        val held = java.util.concurrent.CountDownLatch(1)
        val second = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        Store.handOver = { if (first.getAndSet(false)) { held.countDown(); second.await(1, java.util.concurrent.TimeUnit.SECONDS) } }
        val one = Thread { Store.flush() }.apply { start() }
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // Meanwhile something is added, and written too.
        val two = Thread { Store.addClip(copy, clip("new", 1_000, 5_000)); Store.flush(); second.countDown() }.apply { start() }
        one.join(20_000); two.join(20_000)
        Store.awaitWritesForTest()
        assertTrue("the newest is what is on the disk", file.readText().contains("\"new\""))
        assertFalse(tmp.exists())
    }

    @Test fun neverAcrossThePrivateLine() {
        fill()
        for (hide in listOf(copy, original)) {
            Store.setPrivate(listOf(hide), true)
            val before = saved()
            assertNull(Store.mergeInto(copy, original, 0))
            assertEquals(before, saved())
            Store.setPrivate(listOf(hide), false)
        }
        // Moved, then one of them hidden: undoing would take clips across it.
        val id = merge().undoId!!
        Store.setPrivate(listOf(original), true)
        assertFalse(Store.undoMerge(id))
        assertTrue(Store.merges(public).isEmpty())
        // Both private: seen in the private area only, and not under the decoy PIN.
        Store.setPrivate(listOf(copy), true)
        assertTrue(Store.merges(public).isEmpty())
        assertTrue(Store.merges(Store.Viewer(true, true)).isEmpty())
        assertEquals(1, Store.merges(Store.Viewer(true, false)).size)
        assertFalse("and never in a backup", Store.backupText(withPrivate = true).contains("\"merges\""))
        assertTrue(Store.undoMerge(id))
        assertEquals(4, Store.clips(copy.key).size)
        assertTrue("a private copy's record stays", Store.isPrivate(copy.key))
    }

    @Test fun stoppedHalfwayNothingIsLost() {
        fill()
        assertTrue(Store.saveNow())
        // Stopped before it was written: as if it had never been.
        merge()
        Store.resetForTest(); Store.init(app)
        assertEquals(4, Store.clips(copy.key).size); assertEquals(2, Store.clips(original.key).size)
        assertTrue(Store.merges(public).isEmpty())
        // Written: all of it, with its undo.
        merge()
        restart()
        assertTrue(Store.clips(copy.key).isEmpty()); assertEquals(5, Store.clips(original.key).size)
        assertEquals(1, Store.merges(public).size)
    }

    @Test fun savingSaysWhenItCouldnt() {
        Store.addMark(copy, 1_000)
        assertTrue(Store.saveNow())
        assertTrue(file.readText().contains("dji_fly.mp4"))
        file.delete(); file.mkdirs(); File(file, "in the way").writeText("x")
        try { assertFalse(Store.saveNow()) } finally { file.deleteRecursively() }
        Store.resetForTest()
        assertFalse("nothing read, nothing to write", Store.saveNow())
    }

    @Test fun theCopyInRecentlyDeletedHasToComeBackFirst() {
        fill()
        val before = Store.clips(copy.key).toSet()
        val id = merge().undoId!!
        Store.toBin(listOf(copy))
        assertEquals("the original keeps them", 5, Store.clips(original.key).size)
        assertEquals(4, Store.edit("e1")!!.parts.size)
        assertFalse(Store.undoMerge(id))
        restart()
        Store.fromBin(listOf(copy))
        assertTrue(Store.undoMerge(id))
        assertEquals(before, Store.clips(copy.key).toSet())
        // Deleted for good: they stay with the original.
        val again = merge().undoId!!
        Store.forget(listOf(copy))
        assertFalse(Store.undoMerge(again))
        assertEquals(5, Store.clips(original.key).size)
    }

    @Test fun undoFollowsARenameAndEndsAfterADay() {
        fill()
        val id = merge().undoId!!
        val a = copy.copy(name = "a.mp4"); val b = original.copy(name = "b.mp4")
        Store.relocate(copy, a, false); Store.relocate(original, b, false)
        assertEquals(a.key to b.key, Store.merges(public).single().let { it.from.key to it.to.key })
        val day = 24 * 60 * 60_000L
        assertFalse(Store.undoMerge(id, System.currentTimeMillis() + day + 1_000))
        assertTrue(Store.undoMerge(id, System.currentTimeMillis() + day - 60_000))
        assertEquals(4, Store.clips(a.key).size)
        assertEquals(2, Store.clips(b.key).size)
        assertEquals(a.key, Store.edit("e1")!!.parts[0].video.key)
    }

    @Test fun historyClearedStaysCleared() {
        fill()
        val id = merge().undoId!!
        Store.clearHistory()
        assertTrue(Store.undoMerge(id))
        assertEquals(0, Store.get(copy.key)!!.views); assertEquals(0L, Store.get(copy.key)!!.playMs)
        assertEquals(4, Store.clips(copy.key).size)
    }

    @Test fun anUndoThatCantBeReadNeverStopsSavedDataFromLoading() {
        fill(); merge()
        assertTrue(Store.saveNow())
        val o = JSONObject(file.readText())
        for (bad in listOf<Any>("x", JSONArray("[1,{},{\"id\":\"q\"}]"), JSONObject())) {
            Store.resetForTest()
            file.writeText(o.put("merges", bad).toString())
            Store.init(app)
            assertNull("$bad", Store.lastError); assertFalse(Store.writeBlocked)
            assertEquals(5, Store.clips(original.key).size)
            assertTrue(Store.merges(public).isEmpty())
        }
    }

    @Test fun aVideoOnThePcKeepsItsRecordAndAddress() {
        fill()
        val gone = original.asStored(StoredStub.ID)
        Store.relocate(original, gone, false)
        val id = merge().undoId!!
        assertEquals(gone.uri, Store.get(original.key)!!.ref.uri)
        assertEquals("the timeline names it where it is", gone.uri, Store.edit("e1")!!.parts[0].video.uri)
        assertEquals(5, Store.clips(original.key).size)
        assertTrue(Store.undoMerge(id))
        assertEquals(gone.uri, Store.get(original.key)!!.ref.uri)
        // The copy itself on the PC: emptied, never dropped, even by clearing the history.
        val far = copy.asStored(StoredStub.ID2)
        Store.relocate(copy, far, false)
        val again = merge().undoId!!
        Store.setFavorite(far, false); Store.setTags(far, emptyList())
        Store.clearHistory()
        assertEquals(far.uri, Store.get(copy.key)!!.ref.uri)
        Store.forget(listOf(copy))
        assertNotNull("only its leftover phone copy went", Store.get(copy.key))
        assertTrue(Store.undoMerge(again))
        assertEquals(far.uri, Store.get(copy.key)!!.ref.uri); assertEquals(4, Store.clips(copy.key).size)
        assertEquals(far.uri, Store.edit("e1")!!.parts[0].video.uri)
    }

    @Test fun refusesWhatMakesNoSense() {
        fill()
        assertNull(Store.mergeInto(copy, copy, 0))
        assertNull(Store.mergeInto(copy, original, 3_600_000))
        assertNull(Store.mergeInto(copy.copy(uri = "http://10.0.0.2/x.mp4"), original, 0))
        val r = Store.mergeInto(other.copy(name = "none.mp4"), original, 0)!!
        assertNull("nothing saved for it: nothing to undo", r.undoId)
    }
}
