package app.videobrowser.player

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoreOps
import app.videobrowser.player.data.StoreOps.ClipFields
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.data.applyOps
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🧺 [Store.applyOps] (docs/ROADMAP-5.md §1.2 steps 5 to 7): every op, made whole or not at all,
 * each `expect` checked against its own target only, the area kept apart, and the decoy's area
 * exactly as empty as a real empty one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreOpsTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val a = VideoRef("content://media/external/video/media/1", "a.mp4", 1000, 60_000)
    private val b = VideoRef("content://media/external/video/media/2", "b.mp4", 2000, 90_000)
    private val hid = VideoRef("content://media/external/video/media/3", "hid.mp4", 3000, 30_000)
    private val pub = Store.Viewer(false, false)
    private val real = Store.Viewer(true, false)
    private val decoy = Store.Viewer(true, true)
    private var n = 0
    private fun id() = "op%019d".format(++n)
    private val calls = CopyOnWriteArrayList<Thread>()
    private val listener: () -> Unit = { calls += Thread.currentThread() }

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(ctx)
        Store.touch(a); Store.touch(b); Store.touch(hid)
        Store.setPrivate(listOf(hid), true)
        Store.addListener(listener)
    }

    @After fun tearDown() { Store.removeListener(listener); Store.resetForTest(); Privacy.resetForTest() }

    private fun applied(o: StoreOps.Outcome): StoreOps.Outcome.Applied {
        assertTrue("applied, not $o ${(o as? StoreOps.Outcome.Failed)?.let { "${it.index} ${it.code}" }}", o is StoreOps.Outcome.Applied)
        return o as StoreOps.Outcome.Applied
    }
    private fun failed(o: StoreOps.Outcome, index: Int, code: String) {
        assertTrue("failed, not $o", o is StoreOps.Outcome.Failed)
        o as StoreOps.Outcome.Failed
        assertEquals(index to code, o.index to o.code)
    }
    private fun clip(ref: VideoRef, start: Long, end: Long, name: String = "") = Store.addClip(ref, Clip("", start, end, name = name))
    private fun exp(c: Clip) = ClipFields(start = c.start, end = c.end)

    @Test fun clipAddMakesTheWholeClipAndSaysItsId() {
        calls.clear()
        val r = applied(Store.applyOps(pub, listOf(
            StoreOps.ClipAdd(id(), a, 1000, 5000, repeat = 2, rating = 3, name = " Goal ", tags = listOf("#Wow", "wow", " sport "), zoom = Zoom(2f, 0.4f, 0.6f), on = false),
        )))
        val saved = Store.clips(a.key).single()
        assertEquals(saved.id, r.results.single().clipId)
        assertEquals(listOf(1000L, 5000L), listOf(saved.start, saved.end))
        assertEquals(listOf(2, 3), listOf(saved.repeat, saved.rating))
        assertEquals("Goal", saved.name)
        assertEquals(listOf("wow", "sport"), saved.tags)
        assertEquals(Zoom(2f, 0.4f, 0.6f), saved.zoom)
        assertFalse(saved.on)
        assertEquals("listeners told once, on main", listOf(Looper.getMainLooper().thread), calls.toList())
    }

    @Test fun clipSetAndDeleteCheckTheirOwnClip() {
        val c = clip(a, 1000, 5000)
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000, name = ""), ClipFields(end = 6000, name = "Kick")))))
        val now = Store.clips(a.key).single()
        assertEquals(6000L, now.end)
        assertEquals("Kick", now.name)
        applied(Store.applyOps(pub, listOf(StoreOps.ClipDelete(id(), a, c.id, ClipFields(start = 1000, end = 6000)))))
        assertTrue(Store.clips(a.key).isEmpty())
    }

    @Test fun anExpectWithoutWhatTheOpChangesIsInvalid() {
        val c = clip(a, 1000, 5000)
        failed(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000), ClipFields(rating = 4)))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000), ClipFields(end = 4000)))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.ClipDelete(id(), a, c.id, ClipFields()))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, exp(c), ClipFields()))), 0, "invalid")
        assertEquals(c, Store.clips(a.key).single())
    }

    @Test fun marksRemovalsAndVideoFieldsAreDeltas() {
        applied(Store.applyOps(pub, listOf(
            StoreOps.MarkAdd(id(), a, 12_000), StoreOps.MarkAdd(id(), a, 30_000),
            StoreOps.RemovalAdd(id(), a, 2000, 4000), StoreOps.RemovalAdd(id(), a, 8000, 9000),
            StoreOps.VideoSet(id(), a, fav = true, tags = listOf(" Beach ", "beach", "Sun")),
        )))
        assertEquals(listOf(12_000L, 30_000L), Store.marks(a.key))
        assertEquals(listOf(2000L..4000L, 8000L..9000L), Store.removals(a.key))
        assertTrue(Store.isFavorite(a.key))
        assertEquals(listOf("Beach", "Sun"), Store.tags(a.key))
        applied(Store.applyOps(pub, listOf(StoreOps.MarkDelete(id(), a, 12_000), StoreOps.RemovalDelete(id(), a, 2000, 4000), StoreOps.VideoSet(id(), a, fav = false))))
        assertEquals(listOf(30_000L), Store.marks(a.key))
        assertEquals(listOf(8000L..9000L), Store.removals(a.key))
        assertFalse(Store.isFavorite(a.key))
    }

    @Test fun deltasThatChangeNothingSucceedAndTellNobody() {
        Store.addMark(a, 10_000)
        Store.setFavorite(a, true)
        Store.setTags(a, listOf("x"))
        calls.clear()
        val r = applied(Store.applyOps(pub, listOf(
            StoreOps.MarkAdd(id(), a, 10_000), StoreOps.MarkAdd(id(), a, 10_400), StoreOps.MarkDelete(id(), a, 55_000),
            StoreOps.RemovalDelete(id(), a, 1000, 2000), StoreOps.VideoSet(id(), a, fav = true, tags = listOf("x")),
        )))
        assertEquals(5, r.results.size)
        assertEquals(listOf(10_000L), Store.marks(a.key))
        assertTrue("nothing changed: no listener", calls.isEmpty())
    }

    @Test fun aFailingThirdOpLeavesTheFirstTwoUnmade() {
        val o = Store.applyOps(pub, listOf(
            StoreOps.ClipAdd(id(), a, 1000, 2000), StoreOps.MarkAdd(id(), a, 3000), StoreOps.MarkAdd(id(), null, 4000), StoreOps.MarkAdd(id(), a, -1),
        ))
        failed(o, 2, "not_found")
        assertTrue(Store.clips(a.key).isEmpty())
        assertTrue(Store.marks(a.key).isEmpty())
        failed(Store.applyOps(pub, listOf(StoreOps.MarkAdd(id(), a, 3000), StoreOps.ClipAdd(id(), a, 1000, 2000), StoreOps.ClipAdd(id(), a, 1000, 1100))), 2, "invalid")
        assertTrue(Store.marks(a.key).isEmpty())
    }

    @Test fun badValuesAreInvalid() {
        val bad = listOf(
            StoreOps.ClipAdd(id(), a, 5000, 5000), StoreOps.ClipAdd(id(), a, 5000, 4000), StoreOps.ClipAdd(id(), a, -1, 4000),
            StoreOps.ClipAdd(id(), a, 0, StoreOps.MIN_CLIP_MS - 1), StoreOps.RemovalAdd(id(), a, -1, 4000),
            StoreOps.ClipAdd(id(), a, 0, 1000, tags = List(9) { "t$it" }), StoreOps.ClipAdd(id(), a, 0, 1000, name = "x".repeat(201)),
            StoreOps.ClipAdd(id(), a, 0, 1000, repeat = 0), StoreOps.ClipAdd(id(), a, 0, 1000, rating = 6),
            StoreOps.ClipAdd(id(), a, 0, 1000, zoom = Zoom(2f, 1.5f, 0.5f)),
            StoreOps.RemovalAdd(id(), a, 4000, 4000), StoreOps.VideoSet(id(), a), StoreOps.VideoSet(id(), a, tags = List(9) { "t$it" }),
            StoreOps.PlaylistAdd(id(), "Empty", emptyList()), StoreOps.PlaylistAdd(id(), "y".repeat(201), listOf(a)),
            StoreOps.Unreadable(id()),
        )
        for (op in bad) failed(Store.applyOps(pub, listOf(op)), 0, "invalid")
        // The shortest clip, and the most of everything: fine.
        applied(Store.applyOps(pub, listOf(StoreOps.ClipAdd(id(), a, 0, StoreOps.MIN_CLIP_MS), StoreOps.ClipAdd(id(), a, 0, 1000, tags = List(8) { "t$it" }, name = "x".repeat(200)))))
    }

    @Test fun aLengthThePhoneHasShortNeverRefusesAClipOrAMark() {
        // a is listed as 60 s; the player can play past a header length (4.21.1: never a reason to refuse).
        val r = applied(Store.applyOps(pub, listOf(
            StoreOps.ClipAdd(id(), a, 59_000, 63_000), StoreOps.MarkAdd(id(), a, 90_000), StoreOps.RemovalAdd(id(), a, 61_000, 75_000),
        )))
        val c = Store.clips(a.key).single()
        assertEquals(r.results[0].clipId, c.id)
        assertEquals(63_000L, c.end)
        assertEquals(listOf(90_000L), Store.marks(a.key))
        assertEquals(listOf(61_000L..75_000L), Store.removals(a.key))
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, exp(c), ClipFields(end = 120_000)))))
        assertEquals(120_000L, Store.clips(a.key).single().end)
        // Still in order and long enough.
        failed(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 59_000, end = 120_000), ClipFields(start = 120_000)))), 0, "invalid")
    }

    @Test fun aSetterThatThrowsPartWayIsBrokenAndSaysWhatWasMade() {
        try {
            StoreOps.beforeChange = { i -> if (i == 1) throw IllegalStateException("disk") }
            val o = Store.applyOps(pub, listOf(StoreOps.MarkAdd(id(), a, 1000), StoreOps.MarkAdd(id(), a, 5000), StoreOps.MarkAdd(id(), a, 9000)))
            assertTrue("broken, not $o", o is StoreOps.Outcome.Broken)
            assertEquals(1, (o as StoreOps.Outcome.Broken).made.size)
            assertEquals("the first was made: the Store has no undo", listOf(1000L), Store.marks(a.key))
        } finally { StoreOps.beforeChange = null }
    }

    @Test fun clipSetChecksOnlyWhatItSetsNotWhatThePhoneSavedBefore() {
        // The phone's own clip tools have no tag cap, and saved data is loaded as it is.
        val many = Store.addClip(a, Clip("", 1000, 5000, tags = List(9) { "t$it" }))
        val odd = Store.addClip(a, Clip("", 10_000, 15_000, repeat = 0, rating = 9, name = "n".repeat(250)))
        applied(Store.applyOps(pub, listOf(
            StoreOps.ClipSet(id(), a, many.id, exp(many), ClipFields(end = 5100)),
            StoreOps.ClipSet(id(), a, many.id, ClipFields(start = 1000, end = 5100, on = true), ClipFields(on = false)),
            StoreOps.ClipSet(id(), a, odd.id, ClipFields(start = 10_000, end = 15_000, on = true), ClipFields(on = false)),
            StoreOps.ClipSet(id(), a, odd.id, ClipFields(start = 10_000, end = 15_000), ClipFields(start = 10_100)),
        )))
        val now = Store.clips(a.key)
        assertEquals(5100L, now.first { it.id == many.id }.end)
        assertFalse(now.first { it.id == many.id }.on)
        assertEquals("the old tags stay as they were", 9, now.first { it.id == many.id }.tags.size)
        assertEquals(10_100L, now.first { it.id == odd.id }.start)
        assertEquals(0, now.first { it.id == odd.id }.repeat)
        // What the op itself sets is still checked.
        val m = now.first { it.id == many.id }
        val e = ClipFields(start = m.start, end = m.end, repeat = m.repeat, rating = m.rating, name = m.name, tags = m.tags, hasZoom = true, zoom = null)
        for (bad in listOf(
            ClipFields(repeat = 0), ClipFields(repeat = 101), ClipFields(rating = 6), ClipFields(rating = -1),
            ClipFields(name = "x".repeat(201)), ClipFields(tags = List(9) { "u$it" }), ClipFields(tags = listOf("y".repeat(201))),
            ClipFields(hasZoom = true, zoom = Zoom(25f, 0.5f, 0.5f)), ClipFields(end = m.start + 100), ClipFields(start = 6000),
        )) failed(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, m.id, e, bad))), 0, "invalid")
        // Setting the tags to eight is fine.
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, m.id, e, ClipFields(tags = List(8) { "u$it" })))))
        assertEquals(8, Store.clips(a.key).first { it.id == m.id }.tags.size)
    }

    @Test fun storedTagsNotInClipTagsFormStillMatchWhatWasRead() {
        // Older data, a restore or an import: tags with capitals or a leading #.
        val c = Store.addClip(a, Clip("", 1000, 5000, tags = listOf("Beach", "#Sun")))
        val read = Store.clips(a.key).single().tags
        assertEquals(listOf("Beach", "#Sun"), read)
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000, tags = read), ClipFields(tags = listOf("Beach", "Sea"))))))
        assertEquals("only the new value is put in clipTags form", listOf("beach", "sea"), Store.clips(a.key).single().tags)
        // A real change is still a conflict.
        val conflict = Store.applyOps(pub, listOf(StoreOps.ClipSet("x", a, c.id, ClipFields(start = 1000, end = 5000, tags = listOf("beach")), ClipFields(tags = listOf("x")))))
        assertTrue(conflict is StoreOps.Outcome.Conflict)
    }

    @Test fun aChangedTargetGivesAConflictListingOnlyItsOp() {
        val c1 = clip(a, 1000, 5000)
        val c2 = clip(a, 10_000, 15_000)
        // The phone changes c1's end meanwhile (its own clip tools).
        Store.updateClip(a.key, c1.copy(end = 5500))
        val stale = id(); val fine = id(); val gone = id()
        Store.deleteClip(a.key, c2.id)
        val o = Store.applyOps(pub, listOf(
            StoreOps.ClipSet(stale, a, c1.id, exp(c1), ClipFields(end = 4000)),
            StoreOps.MarkAdd(fine, a, 20_000),
            StoreOps.ClipDelete(gone, a, c2.id, exp(c2)),
        ))
        assertTrue(o is StoreOps.Outcome.Conflict)
        assertEquals(listOf(stale, gone), (o as StoreOps.Outcome.Conflict).ids)
        assertEquals("nothing made", 5500L, Store.clips(a.key).single().end)
        assertTrue(Store.marks(a.key).isEmpty())
    }

    @Test fun whatElseChangesNeverBlocksABatch() {
        val c1 = clip(a, 1000, 5000)
        val c2 = clip(a, 10_000, 15_000)
        // The phone plays the video (its position moves), another device edits the other clip.
        Store.savePosition(a, 42_000, 60_000)
        Store.updateClip(a.key, c2.copy(end = 16_000, name = "theirs"))
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c1.id, exp(c1), ClipFields(end = 4500)))))
        assertEquals(4500L, Store.clips(a.key).first { it.id == c1.id }.end)
        assertEquals("theirs", Store.clips(a.key).first { it.id == c2.id }.name)
    }

    @Test fun opsOfOneBatchSeeTheOnesBeforeThem() {
        val c = clip(a, 1000, 5000)
        applied(Store.applyOps(pub, listOf(
            StoreOps.ClipSet(id(), a, c.id, exp(c), ClipFields(end = 6000)),
            StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 6000), ClipFields(end = 7000)),
            StoreOps.MarkAdd(id(), a, 3000), StoreOps.MarkDelete(id(), a, 3000),
        )))
        assertEquals(7000L, Store.clips(a.key).single().end)
        assertTrue(Store.marks(a.key).isEmpty())
    }

    @Test fun playlistsAreMadeChangedAndDeletedAgainstTheirStamp() {
        val r = applied(Store.applyOps(pub, listOf(StoreOps.PlaylistAdd(id(), "Trip", listOf(a, b, a)))))
        val pid = r.results.single().playlistId!!
        var p = Store.playlist(pid)!!
        assertEquals(listOf(a.key, b.key), p.videos.map { it.key })
        assertFalse(p.private)
        // A stale stamp: conflict, nothing changed.
        val o = Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), pid, p.updated - 1, name = "X")))
        assertTrue(o is StoreOps.Outcome.Conflict)
        assertEquals("Trip", Store.playlist(pid)!!.name)
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), pid, p.updated, name = "Summer", videos = listOf(b)))))
        p = Store.playlist(pid)!!
        assertEquals("Summer", p.name)
        assertEquals(listOf(b.key), p.videos.map { it.key })
        failed(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), pid, p.updated, name = "  "))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.PlaylistDelete(id(), "nope0000", 1))), 0, "not_found")
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistDelete(id(), pid, p.updated))))
        assertNull(Store.playlist(pid))
    }

    @Test fun aPlaylistChangeKeepsTheVideosTheDeviceCantSee() {
        val p = Store.newPlaylist("Mix", listOf(a, b), private = false)
        val c = VideoRef("content://media/external/video/media/9", "c.mp4", 9000, 10_000)
        Store.touch(c)
        // The device sees only a (b is in a folder left out of its library): its new list is [c].
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), p.id, p.updated, videos = listOf(c), seen = setOf(a.key)))))
        assertEquals("a taken out, b kept, c added", listOf(b.key, c.key), Store.playlist(p.id)!!.videos.map { it.key })
        // Without [seen], every video in the area counts as seen.
        val q = Store.playlist(p.id)!!
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), p.id, q.updated, videos = listOf(a)))))
        assertEquals(listOf(a.key), Store.playlist(p.id)!!.videos.map { it.key })
    }

    @Test fun aPlaylistTakesTheOrderSent() {
        val c = VideoRef("content://media/external/video/media/9", "c.mp4", 9000, 10_000)
        val d = VideoRef("content://media/external/video/media/10", "d.mp4", 9500, 10_000)
        Store.touch(c); Store.touch(d)
        val p = Store.newPlaylist("Mix", listOf(a, b, c), private = false)
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), p.id, p.updated, videos = listOf(c, a, b)))))
        assertEquals(listOf(c.key, a.key, b.key), Store.playlist(p.id)!!.videos.map { it.key })
        // The device can't see b: it keeps its place, last, and what's new goes after it.
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), p.id, Store.playlist(p.id)!!.updated, videos = listOf(a, d, c), seen = setOf(a.key, c.key)))))
        assertEquals(listOf(a.key, c.key, b.key, d.key), Store.playlist(p.id)!!.videos.map { it.key })
        // The same again changes nothing, its stamp included.
        val q = Store.playlist(p.id)!!
        applied(Store.applyOps(pub, listOf(StoreOps.PlaylistSet(id(), p.id, q.updated, videos = q.videos))))
        assertEquals(q.updated, Store.playlist(p.id)!!.updated)
    }

    @Test fun aVideosLookAndPlaceAreSet() {
        applied(Store.applyOps(pub, listOf(StoreOps.VideoSet(id(), a, look = Look("16:9", 90, true), pos = 20_000))))
        assertEquals(Look("16:9", 90, true), Store.look(a.key))
        assertEquals(20_000L, Store.get(a.key)!!.pos)
        // Back to plain, and from the start.
        applied(Store.applyOps(pub, listOf(StoreOps.VideoSet(id(), a, look = Look(), pos = 0))))
        assertEquals(Look(), Store.look(a.key))
        assertEquals(0L, Store.get(a.key)!!.pos)
        for (bad in listOf(Look("5:4"), Look(turn = 45), Look(turn = 360), Look(turn = -90)))
            failed(Store.applyOps(pub, listOf(StoreOps.VideoSet(id(), a, look = bad))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.VideoSet(id(), a, pos = -1))), 0, "invalid")
        // With watch history off nothing of where it stopped is kept.
        Prefs.incognito = true
        try {
            applied(Store.applyOps(pub, listOf(StoreOps.VideoSet(id(), b, pos = 30_000))))
            assertEquals(0L, Store.get(b.key)!!.pos)
        } finally { Prefs.incognito = false }
    }

    @Test fun aClipGoesOffTheWallForGoodAndBack() {
        val c = clip(a, 1000, 5000, "Goal")
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000, offWall = false), ClipFields(offWall = true)))))
        assertTrue(Store.clips(a.key).single().offWall)
        assertEquals("Goal", Store.clips(a.key).single().name)
        val x = Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000, offWall = false), ClipFields(offWall = false))))
        assertTrue("it was changed on the phone meanwhile", x is StoreOps.Outcome.Conflict)
        applied(Store.applyOps(pub, listOf(StoreOps.ClipSet(id(), a, c.id, ClipFields(start = 1000, end = 5000, offWall = true), ClipFields(offWall = false)))))
        assertFalse(Store.clips(a.key).single().offWall)
    }

    @Test fun thePrivateAreasFoldersAreMadeRenamedAndDeleted() {
        val two = VideoRef("content://media/external/video/media/8", "two.mp4", 8000, 30_000)
        Store.touch(two); Store.setPrivate(listOf(two), true)
        fun folder(r: VideoRef) = Store.get(r.key)?.vaultFolder
        applied(Store.applyOps(real, listOf(StoreOps.FolderPut(id(), listOf(hid, two), " Trips "))))
        assertEquals(listOf("Trips", "Trips"), listOf(folder(hid), folder(two)))
        // By its own capitals, however it's typed.
        applied(Store.applyOps(real, listOf(StoreOps.FolderPut(id(), listOf(two), ""), StoreOps.FolderPut(id(), listOf(two), "trips"))))
        assertEquals("Trips", folder(two))
        applied(Store.applyOps(real, listOf(StoreOps.FolderRename(id(), "trips", "Summer"))))
        assertEquals(listOf("Summer", "Summer"), listOf(folder(hid), folder(two)))
        assertEquals(listOf("Summer"), Store.vaultFolders(real))
        failed(Store.applyOps(real, listOf(StoreOps.FolderRename(id(), "Trips", "X"))), 0, "not_found")
        // Several at once: each finds the folders as the ones before it leave them.
        applied(Store.applyOps(real, listOf(
            StoreOps.FolderPut(id(), listOf(two), "Art"), StoreOps.FolderRename(id(), "art", "Works"), StoreOps.FolderRename(id(), "Works", "summer"),
        )))
        assertEquals(listOf("Summer"), Store.vaultFolders(real))
        assertEquals(listOf("Summer", "Summer"), listOf(folder(hid), folder(two)))
        failed(Store.applyOps(real, listOf(StoreOps.FolderDelete(id(), "Summer"), StoreOps.FolderRename(id(), "Summer", "X"))), 1, "not_found")
        assertEquals("nothing of a refused batch is made", listOf("Summer"), Store.vaultFolders(real))
        failed(Store.applyOps(real, listOf(StoreOps.FolderRename(id(), "Summer", " "))), 0, "invalid")
        failed(Store.applyOps(real, listOf(StoreOps.FolderPut(id(), listOf(hid), "x".repeat(81)))), 0, "invalid")
        failed(Store.applyOps(real, listOf(StoreOps.FolderPut(id(), emptyList(), "New"))), 0, "invalid")
        // Never from outside the area, and a public video never goes in.
        failed(Store.applyOps(pub, listOf(StoreOps.FolderPut(id(), listOf(a), "Summer"))), 0, "invalid")
        failed(Store.applyOps(pub, listOf(StoreOps.FolderDelete(id(), "Summer"))), 0, "invalid")
        failed(Store.applyOps(real, listOf(StoreOps.FolderPut(id(), listOf(a), "Summer"))), 0, "not_found")
        // The decoy's area has no folder of that name, and doesn't say there is one.
        failed(Store.applyOps(decoy, listOf(StoreOps.FolderDelete(id(), "Summer"))), 0, "not_found")
        failed(Store.applyOps(decoy, listOf(StoreOps.FolderRename(id(), "Summer", "X"))), 0, "not_found")
        failed(Store.applyOps(decoy, listOf(StoreOps.FolderPut(id(), listOf(hid), "Summer"))), 0, "not_found")
        applied(Store.applyOps(real, listOf(StoreOps.FolderDelete(id(), "Summer"))))
        assertEquals(emptyList<String>(), Store.vaultFolders(real))
        assertTrue("still private", Store.isPrivate(hid.key) && folder(hid).isNullOrEmpty())
        assertFalse("the phone's own lock untouched", Privacy.unlocked || Privacy.decoy)
    }

    @Test fun aPublicBatchNeverTouchesAPrivateVideoOrPlaylist() {
        val pp = Store.newPlaylist("Shut", listOf(a, hid), private = false)
        val ops = { listOf(StoreOps.MarkAdd(id(), hid, 1000)) }
        val asPrivate = Store.applyOps(pub, ops())
        val asUnknown = Store.applyOps(pub, listOf(StoreOps.MarkAdd(id(), null, 1000)))
        failed(asPrivate, 0, "not_found"); failed(asUnknown, 0, "not_found")
        failed(Store.applyOps(pub, listOf(StoreOps.PlaylistDelete(id(), pp.id, pp.updated))), 0, "not_found")
        failed(Store.applyOps(pub, listOf(StoreOps.PlaylistAdd(id(), "Leak", listOf(a, hid)))), 0, "not_found")
        // Hidden after the device looked it up: still refused.
        Store.setPrivate(listOf(b), true)
        failed(Store.applyOps(pub, listOf(StoreOps.MarkAdd(id(), b, 1000))), 0, "not_found")
        assertTrue(Store.marks(hid.key).isEmpty() && Store.marks(b.key).isEmpty())
        assertTrue(Store.playlist(pp.id) != null)
        // And a private batch never touches a public one.
        failed(Store.applyOps(real, listOf(StoreOps.MarkAdd(id(), a, 1000))), 0, "not_found")
    }

    @Test fun aRealPrivateBatchChangesThePrivateArea() {
        val r = applied(Store.applyOps(real, listOf(StoreOps.ClipAdd(id(), hid, 0, 2000, name = "secret"), StoreOps.PlaylistAdd(id(), "Mine", listOf(hid)))))
        assertEquals("secret", Store.clips(hid.key).single().name)
        assertTrue(Store.isPrivatePlaylist(Store.playlist(r.results[1].playlistId!!)!!))
        assertFalse("the phone's own lock untouched", Privacy.unlocked || Privacy.decoy)
    }

    @Test fun theDecoyAreaIsExactlyAsEmptyAsARealEmptyOne() {
        Store.addClip(hid, 0, 1000, 1, 0, null)
        val pp = Store.newPlaylist("Mine", listOf(hid), private = true)
        val rnd = java.util.Random(7)
        repeat(30) {
            val ops = List(1 + rnd.nextInt(4)) { k ->
                val target = if (rnd.nextBoolean()) hid else null
                when (rnd.nextInt(9)) {
                    0 -> StoreOps.MarkAdd("d$it-$k", target, rnd.nextInt(40_000).toLong())
                    1 -> StoreOps.ClipAdd("d$it-$k", target, 0, 1 + rnd.nextInt(40_000).toLong())
                    2 -> StoreOps.PlaylistAdd("d$it-$k", "x", listOf(target))
                    3 -> StoreOps.PlaylistDelete("d$it-$k", pp.id, pp.updated)
                    4 -> StoreOps.VideoSet("d$it-$k", target, fav = true)
                    5 -> StoreOps.VideoSet("d$it-$k", target, look = Look(turn = 90), pos = 1000)
                    6 -> StoreOps.FolderPut("d$it-$k", listOf(target), "Trips")
                    7 -> if (rnd.nextBoolean()) StoreOps.FolderDelete("d$it-$k", "Trips") else StoreOps.FolderRename("d$it-$k", "Trips", "X")
                    else -> StoreOps.RemovalAdd("d$it-$k", target, 0, rnd.nextInt(2).toLong() * 1000)
                }
            }
            // Under DECOY the device's map is empty too: every target it could name is unknown.
            val asDecoy = Store.applyOps(decoy, ops)
            val asDecoyUnresolved = Store.applyOps(decoy, ops.map(::unresolved))
            val asRealEmpty = Store.applyOps(real, ops.map(::unresolved))
            assertEquals(describe(asRealEmpty), describe(asDecoy))
            assertEquals(describe(asRealEmpty), describe(asDecoyUnresolved))
            assertFalse(asDecoy is StoreOps.Outcome.Applied)
        }
        assertEquals("nothing changed", 1, Store.clips(hid.key).size)
        assertTrue(Store.marks(hid.key).isEmpty())
        assertTrue(Store.playlist(pp.id) != null)
        assertFalse(Privacy.unlocked || Privacy.decoy)
    }

    /** [op] as a REAL scope with an empty area sends it: no media id or playlist is known. */
    private fun unresolved(op: StoreOps.Op): StoreOps.Op = when (op) {
        is StoreOps.MarkAdd -> StoreOps.MarkAdd(op.id, null, op.atMs)
        is StoreOps.ClipAdd -> StoreOps.ClipAdd(op.id, null, op.start, op.end)
        is StoreOps.PlaylistAdd -> StoreOps.PlaylistAdd(op.id, op.name, op.videos.map { null })
        is StoreOps.PlaylistDelete -> StoreOps.PlaylistDelete(op.id, "gone0000", op.expectUpdated)
        is StoreOps.VideoSet -> StoreOps.VideoSet(op.id, null, op.fav, op.tags, op.look, op.pos)
        is StoreOps.FolderPut -> StoreOps.FolderPut(op.id, op.videos.map { null }, op.folder)
        is StoreOps.FolderRename -> StoreOps.FolderRename(op.id, "Gone", op.to)
        is StoreOps.FolderDelete -> StoreOps.FolderDelete(op.id, "Gone")
        is StoreOps.RemovalAdd -> StoreOps.RemovalAdd(op.id, null, op.first, op.last)
        else -> op
    }

    private fun describe(o: StoreOps.Outcome) = when (o) {
        is StoreOps.Outcome.Failed -> "failed ${o.index} ${o.code}"
        is StoreOps.Outcome.Conflict -> "conflict ${o.ids}"
        is StoreOps.Outcome.Applied -> "applied ${o.results.size}"
        is StoreOps.Outcome.Broken -> "broken ${o.made.size}"
    }

    @Test fun aReaderOnAnotherThreadNeverSeesHalfOfA500OpBatch() {
        val stop = AtomicBoolean(false)
        val seen = CopyOnWriteArrayList<Pair<Int, Int>>()
        val reader = Thread { while (!stop.get()) seen += Store.batch { Store.clips(a.key).size to Store.marks(a.key).size } }
        reader.start()
        val ops = List(500) { i -> if (i % 2 == 0) StoreOps.ClipAdd(id(), a, i * 100L, i * 100L + StoreOps.MIN_CLIP_MS) else StoreOps.MarkAdd(id(), a, i * 1100L % 59_000) }
        applied(Store.applyOps(pub, ops))
        Thread.sleep(20)
        stop.set(true); reader.join(5000)
        val after = Store.clips(a.key).size to Store.marks(a.key).size
        assertEquals(250, after.first)
        assertTrue("only before or after: ${seen.distinct()}", seen.all { it == (0 to 0) || it == after })
    }
}
