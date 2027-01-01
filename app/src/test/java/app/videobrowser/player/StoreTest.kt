package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreTest {
    private val ref = VideoRef(uri = "content://media/external/video/media/7", name = "Beach Day.mp4", size = 123456, durationMs = 600_000)

    @Before fun setUp() {
        Store.resetForTest()
        Store.init(ApplicationProvider.getApplicationContext())
    }

    @After fun tearDown() = Store.resetForTest()

    @Test fun playlistsKeepTheirOrderAreSavedAndStayPrivateOnceTheyAre() {
        val a = VideoRef("content://a", "A.mp4", 1)
        val b = VideoRef("content://b", "B.mp4", 2)
        val c = VideoRef("content://c", "C.mp4", 3)
        val trip = Store.newPlaylist("  Road trip ", listOf(a, b, a), private = false)
        assertEquals("named, trimmed, each video once", "Road trip", trip.name)
        assertEquals(listOf(a, b), trip.videos)
        assertEquals("added at the end, those already in stay", 1, Store.addToPlaylist(trip.id, listOf(b, c)))
        assertEquals(listOf("A.mp4", "B.mp4", "C.mp4"), Store.playlist(trip.id)!!.videos.map { it.name })
        Store.movePlaylistVideos(trip.id, setOf(c.key), toTop = true)
        assertEquals(listOf("C.mp4", "A.mp4", "B.mp4"), Store.playlist(trip.id)!!.videos.map { it.name })
        Store.movePlaylistVideos(trip.id, setOf(c.key), toTop = false)
        Store.removeFromPlaylist(trip.id, setOf(a.key))
        assertEquals(listOf("B.mp4", "C.mp4"), Store.playlist(trip.id)!!.videos.map { it.name })
        Store.renamePlaylist(trip.id, "Summer")
        // Kept in the saved file.
        val back = Store.Codec.decodePlaylists(Store.Codec.encode(emptyMap(), playlists = listOf(Store.playlist(trip.id)!!)))
        assertEquals(listOf("Summer"), back.map { it.name })
        assertEquals(listOf("B.mp4", "C.mp4"), back.single().videos.map { it.name })
        // 🔒 A video in it hidden: it's private (shown only there), and stays so once its private video is gone.
        assertEquals(listOf(trip.id), Store.playlists(private = false).map { it.id })
        Store.setPrivate(listOf(b), true)
        assertTrue(Store.playlists(private = false).isEmpty())
        assertEquals(listOf(trip.id), Store.playlists(private = true).map { it.id })
        Store.forget(listOf(b))
        assertEquals("the playlist stays, without the deleted video", listOf("C.mp4"), Store.playlist(trip.id)!!.videos.map { it.name })
        assertTrue("still private: its name isn't shown outside", Store.playlists(private = false).isEmpty())
        // Made in the private area: private, even with nothing private in it.
        val mine = Store.newPlaylist("Mine", listOf(c), private = true)
        assertTrue(Store.isPrivatePlaylist(mine))
        // A video renamed or moved: the playlist follows it.
        val c2 = c.copy(uri = "content://c2", name = "C2.mp4")
        Store.relocate(c, c2, private = false)
        assertEquals(listOf("C2.mp4"), Store.playlist(mine.id)!!.videos.map { it.name })
        Store.deletePlaylist(mine.id)
        assertNull(Store.playlist(mine.id))
    }

    @Test fun marksAreKeptInOrderSavedAndSurviveClearingHistory() {
        assertTrue(Store.addMark(ref, 40_000))
        assertTrue(Store.addMark(ref, 10_000))
        assertTrue("one that close: no", !Store.addMark(ref, 10_400))
        assertEquals(listOf(10_000L, 40_000L), Store.marks(ref.key))
        val back = Store.Codec.decode(Store.Codec.encode(mapOf(ref.key to Store.get(ref.key)!!)))
        assertEquals(listOf(10_000L, 40_000L), back[ref.key]!!.marks)
        Store.clearHistory()
        assertEquals("marks, like clips, stay", listOf(10_000L, 40_000L), Store.marks(ref.key))
        Store.removeMark(ref.key, 10_000)
        assertEquals(listOf(40_000L), Store.marks(ref.key))
    }

    @Test fun timeWatchedIsKeptByDayForOrdinaryVideosOnly() {
        val secret = VideoRef("content://s", "Secret.mp4", 9)
        Store.setPrivate(listOf(secret), true)
        Store.addPlayTime(ref, 120_000)
        Store.addPlayTime(secret, 600_000)
        val today = app.videobrowser.player.player.StatsMath.day(System.currentTimeMillis())
        assertEquals("the private area's time isn't in the days", mapOf(today to 120_000L), Store.dayTotals())
        assertEquals(600_000L, Store.get(secret.key)!!.playMs)
        assertEquals(mapOf(today to 120_000L), Store.Codec.decodeDays(Store.Codec.encode(emptyMap(), days = Store.dayTotals())))
        Store.clearHistory()
        assertTrue(Store.dayTotals().isEmpty())
    }

    @Test fun noWatchHistoryWhileIncognito() {
        app.videobrowser.player.data.Prefs.init(ApplicationProvider.getApplicationContext())
        app.videobrowser.player.data.Prefs.incognito = true
        val r = VideoRef("content://y", "y.mp4", 456)
        Store.savePosition(r, 30_000, 600_000)
        Store.addView(r)
        Store.addPlayTime(r, 12_000)
        assertNull("nothing recorded", Store.get(r.key))
        // Favorites and clips are still kept.
        Store.setFavorite(r, true)
        assertTrue(Store.isFavorite(r.key))
        assertEquals(0L, Store.position(r.key))
        app.videobrowser.player.data.Prefs.incognito = false
        Store.savePosition(r, 30_000, 600_000)
        assertEquals(30_000L, Store.position(r.key))
    }

    @Test fun aVideoRemembersToLoopItsClips() {
        val r = app.videobrowser.player.data.VideoRef("content://x", "x.mp4", 123)
        Store.addClip(r, 1_000, 2_000, 1, 0, null)
        Store.addClip(r, 500, 900, 1, 0, null)
        val c3 = Store.addClip(r, 3_000, 4_000, 1, 0, null)
        Store.updateClip(r.key, c3.copy(on = false))
        assertEquals("on ones, in time order", listOf(500L, 1_000L), Store.loopableClips(r.key).map { it.start })
        assertTrue(!Store.loopsClips(r.key))
        Store.setLoopClips(r, true)
        assertTrue(Store.loopsClips(r.key))
        // Kept in the saved file.
        val back = Store.Codec.decode(Store.Codec.encode(mapOf(r.key to Store.get(r.key)!!)))
        assertTrue(back[r.key]!!.loopClips)
        Store.setLoopClips(r, false)
        assertTrue(!Store.loopsClips(r.key))
        assertTrue(!Store.Codec.decode(Store.Codec.encode(mapOf(r.key to Store.get(r.key)!!)))[r.key]!!.loopClips)
    }

    @Test fun aRenamedOrMovedVideosRecordClipsMarkAndEditsFollowIt() {
        val r = VideoRef("content://media/external/video/media/9", "Old.mp4", 1234)
        val c = Store.addClip(r, 1_000, 2_000, 1, 3, null)
        Store.updateClip(r.key, c.copy(name = "Kickoff"))
        Store.setPrivate(listOf(r), true)
        val e = Store.saveEdit(Edit(Store.newEditId(), "My edit", listOf(EditPart(r, 0, 1_000))))
        val to = r.copy(uri = "file:///data/x/New.mp4", name = "New.mp4")
        Store.relocate(r, to, private = true)
        assertTrue(Store.get(r.key) == null && !Store.isPrivate(r.key))
        assertEquals(listOf("Kickoff"), Store.clips(to.key).map { it.name })
        assertTrue(Store.isPrivate(to.key))
        assertEquals(to.uri, Store.edit(e.id)!!.parts.single().video.uri)
        assertEquals(to.key, Store.edit(e.id)!!.parts.single().video.key)
    }

    @Test fun aCopyDeletedOntoTheOneKeptBringsItsMarksFavoriteAndHistory() {
        // Two copies of one video under different names: each has its own saved record.
        val kept = VideoRef("content://media/external/video/media/20", "Holiday.mp4", 5000, durationMs = 600_000)
        val extra = VideoRef("content://media/external/video/media/21", "Holiday (1).mp4", 5000, durationMs = 600_000)
        Store.addView(kept); Store.savePosition(kept, 30_000, 600_000); Store.addPlayTime(kept, 60_000)
        Store.addMark(kept, 10_000)
        Thread.sleep(5)
        Store.addView(extra); Store.savePosition(extra, 90_000, 600_000); Store.addPlayTime(extra, 40_000)
        Store.addMark(extra, 10_300) // the same moment as one already there
        Store.addMark(extra, 50_000)
        Store.setFavorite(extra, true)
        val clip = Store.addClip(extra, 1_000, 2_000, 1, 3, null)
        Store.relocate(extra, kept, private = false)
        assertNull(Store.get(extra.key))
        val r = Store.get(kept.key)!!
        assertEquals("marks of both, the same moment once", listOf(10_000L, 50_000L), r.marks)
        assertTrue("a favorite stays one", r.fav)
        assertEquals(2, r.views)
        assertEquals(100_000L, r.playMs)
        assertEquals("carries on from the copy watched last", 90_000L, r.pos)
        assertEquals(listOf(clip.id), r.clips.map { it.id })
        assertEquals("the kept copy's own address", kept.uri, r.ref.uri)
    }

    @Test fun aVideoInRecentlyDeletedKeepsItsClipsMarksAndHistoryForRestore() {
        val v = VideoRef("content://media/external/video/media/30", "Trip.mp4", 9_000, durationMs = 120_000)
        Store.addView(v); Store.savePosition(v, 40_000, 120_000); Store.setFavorite(v, true)
        Store.addMark(v, 30_000)
        val clip = Store.addClip(v, 1_000, 3_000, 1, 3, null)
        Store.toBin(listOf(v))
        assertNull("gone from the library's saved data", Store.get(v.key))
        assertTrue(Store.inBin(v.key))
        // Kept in the saved file meanwhile.
        val back = Store.Codec.decodeBin(Store.Codec.encode(emptyMap(), bin = mapOf(v.key to app.videobrowser.player.data.VideoRecord(v, pos = 40_000, fav = true, marks = mutableListOf(30_000L)))))
        assertEquals(listOf(30_000L), back[v.key]!!.marks)
        assertTrue(back[v.key]!!.fav)
        // Restored: all of it back.
        Store.fromBin(listOf(v))
        val r = Store.get(v.key)!!
        assertEquals(listOf(30_000L), r.marks)
        assertEquals(listOf(clip.id), r.clips.map { it.id })
        assertTrue(r.fav)
        assertEquals(40_000L, r.pos)
        assertTrue(!Store.inBin(v.key))
        // No longer in Recently deleted (its 30 days up): what was kept goes.
        Store.toBin(listOf(v))
        Store.keepInBinOnly(emptySet())
        assertTrue(!Store.inBin(v.key))
    }

    @Test fun aNewFileOfAVideoGetsItsClipsMarksAndHistory() {
        val v = VideoRef("content://media/external/video/media/40", "Long.mp4", 90_000, durationMs = 600_000)
        Store.addView(v); Store.savePosition(v, 120_000, 600_000); Store.setFavorite(v, true)
        Store.addMark(v, 50_000); Store.addMark(v, 150_000)
        Store.addClip(v, 110_000, 130_000, 1, 3, null)
        Store.addClip(v, 10_000, 20_000, 1, 3, null)
        Store.setLook(v, app.videobrowser.player.data.Look(turn = 90))
        // ✂ Trimmed to 1:40–3:00: what's inside, moved to the new start.
        val trimmed = VideoRef("content://media/external/video/media/41", "Long (trimmed).mp4", 20_000, durationMs = 80_000)
        Store.carryOver(v, trimmed, 100_000, 180_000)
        val t = Store.get(trimmed.key)!!
        assertEquals(listOf(10_000L to 30_000L), t.clips.map { it.start to it.end })
        assertEquals(listOf(50_000L), t.marks)
        assertEquals(20_000L, t.pos)
        assertTrue(t.fav)
        assertEquals("the picture as shown", 90, t.look.turn)
        // ✓ Watched to the end, then turned for good: the new file counts as watched too (a cut one doesn't).
        Store.savePosition(v, 599_000, 600_000)
        assertTrue(Store.get(v.key)!!.done > 0)
        val cut = VideoRef("content://media/external/video/media/46", "Long (cut).mp4", 20_000, durationMs = 80_000)
        Store.carryOver(v, cut, 100_000, 180_000)
        assertEquals(0L, Store.get(cut.key)!!.done)
        // 🔄 Turned for good: the turn is in the file now, so not again on top.
        val turned = VideoRef("content://media/external/video/media/42", "Long (turned).mp4", 90_000, durationMs = 600_000)
        Store.carryOver(v, turned, turned = true)
        assertEquals(0, Store.get(turned.key)!!.look.turn)
        assertEquals(Store.get(v.key)!!.done, Store.get(turned.key)!!.done)
        // 🔄 A video VB Player showed as it is, turned for good: no opposite turn on the new file.
        val plain = VideoRef("content://media/external/video/media/43", "Plain.mp4", 9_000, durationMs = 60_000)
        Store.addView(plain)
        val plainTurned = VideoRef("content://media/external/video/media/44", "Plain (turned).mp4", 9_000, durationMs = 60_000)
        Store.carryOver(plain, plainTurned, turned = true)
        assertTrue(Store.get(plainTurned.key)!!.look.isPlain)
        // 🗜 Made anew as shown (turned and mirrored in the picture): nothing applied again.
        Store.setLook(v, app.videobrowser.player.data.Look(turn = 90, mirror = true))
        val shrunk = VideoRef("content://media/external/video/media/45", "Long (720p).mp4", 30_000, durationMs = 600_000)
        Store.carryOver(v, shrunk, baked = true)
        assertTrue(Store.get(shrunk.key)!!.look.isPlain)
        assertEquals(2, Store.get(turned.key)!!.clips.size)
        assertEquals("the original keeps its own", 2, Store.get(v.key)!!.clips.size)
    }

    @Test fun aVideosSpeedTagsAndHistoryAreKeptAndGoWithATrimmedFile() {
        val v = VideoRef("content://media/external/video/media/80", "Lecture.mp4", 80_000, durationMs = 600_000)
        Store.setSpeed(v, 1.5f)
        Store.setTags(v, listOf("School", " maths ", "school"))
        Store.addLog(v, "✏ Renamed from “Old.mp4”", at = 1_000)
        assertEquals(1.5f, Store.speed(v.key))
        assertEquals("none chosen: the usual starting speed", null, Store.speed("nothing|1"))
        assertEquals(listOf("School", "maths"), Store.tags(v.key))
        // 🕘 Clearing watch history leaves tags, the chosen speed and the file's history.
        Store.clearHistory()
        assertEquals(1.5f, Store.speed(v.key))
        assertEquals(listOf("School", "maths"), Store.tags(v.key))
        assertEquals(listOf("maths" to 1, "School" to 1), Store.videoTags(private = false))
        // 🎭 A private video's tags never show under the decoy PIN.
        Store.setPrivate(listOf(v), true)
        assertEquals(2, Store.videoTags(private = true).size)
        app.videobrowser.player.data.Privacy.unlock(decoy = true)
        assertTrue(Store.videoTags(private = true).isEmpty())
        app.videobrowser.player.data.Privacy.unlock()
        app.videobrowser.player.data.Privacy.lock()
        Store.setPrivate(listOf(v), false)
        // Saved and read back.
        val text = Store.backupText(withPrivate = false)
        Store.resetForTest()
        Store.restore(text)
        assertEquals(1.5f, Store.speed(v.key))
        assertEquals(listOf(1_000L to "✏ Renamed from “Old.mp4”"), Store.log(v.key))
        // ✂ A trimmed file carries them on.
        val cut = VideoRef("content://media/external/video/media/81", "Lecture (trimmed).mp4", 60_000, durationMs = 500_000)
        Store.carryOver(v, cut, 50_000, 550_000)
        assertEquals(listOf("School", "maths"), Store.tags(cut.key))
        assertEquals(1.5f, Store.speed(cut.key))
        assertEquals(1, Store.log(cut.key).size)
    }

    @Test fun aBackupFromAnotherPhoneFindsItsVideosHereByNameAndSize() {
        val there = VideoRef("content://media/external/video/media/900", "Holiday.mp4", 77_000, durationMs = 60_000)
        Store.addClip(there, 1_000, 5_000, 1, 0, null)
        val backup = Store.backupText(withPrivate = false)
        Store.resetForTest()
        val here = there.copy(uri = "content://media/external/video/media/12", mediaId = 12)
        Store.syncWithLibrary(listOf(here))
        Store.restore(backup)
        assertEquals("the clip plays this phone's file", here.uri, Store.get(here.key)!!.ref.uri)
    }

    /** Moving to VB Player 2: the backup first, then the private videos, out of one app's own storage and into the other's. */
    @Test fun aPrivateVideoMovedFromAnotherVBPlayerFindsItsClipsAndStaysPrivate() {
        val there = VideoRef("file:///data/user/0/app.videobrowser.player/files/vault/ab12/Lake.mp4", "Lake.mp4", 88_000, durationMs = 60_000)
        Store.addClip(there, 1_000, 5_000, 1, 0, null)
        Store.addMark(there, 9_000)
        Store.setFavorite(there, true)
        Store.setPrivate(listOf(there), true)
        val other = VideoRef("content://media/external/video/media/31", "Street.mp4", 99_000, durationMs = 60_000)
        Store.addClip(other, 2_000, 3_000, 1, 0, null)
        val backup = Store.backupText(withPrivate = true)
        Store.resetForTest()
        Store.syncWithLibrary(listOf(other))
        assertNotNull(Store.restore(backup))
        // Not here yet: kept, and private.
        assertTrue(Store.isPrivate(there.key))
        assertEquals(1, Store.get(there.key)!!.clips.size)
        // Put back in the gallery by the other app: private from the moment it's seen here, with all that's its own.
        val gallery = there.copy(uri = "content://media/external/video/media/77", mediaId = 77)
        Store.syncWithLibrary(listOf(other, gallery))
        val r = Store.get(gallery.key)!!
        assertEquals(gallery.uri, r.ref.uri)
        assertTrue(Store.isPrivate(gallery.key))
        // Moved into this app's own storage.
        val vault = there.copy(uri = "file:///data/user/0/app.videobrowser.player.second/files/vault/cd34/Lake.mp4")
        Store.relocate(gallery, vault, private = true)
        Store.syncWithLibrary(listOf(other))
        val kept = Store.get(vault.key)!!
        assertEquals(vault.uri, kept.ref.uri)
        assertTrue(Store.isPrivate(vault.key))
        assertEquals(listOf(1_000L to 5_000L), kept.clips.map { it.start to it.end })
        assertEquals(listOf(9_000L), kept.marks)
        assertTrue(kept.fav)
        assertFalse(Store.isPrivate(other.key))
    }

    @Test fun aVideoWithAStretchCutOutKeepsItsClipsAndMarksWhereTheyAreNow() {
        val v = VideoRef("content://media/external/video/media/70", "Film.mp4", 70_000, durationMs = 100_000)
        Store.addClip(v, 5_000, 10_000, 1, 0, null)
        Store.addClip(v, 60_000, 70_000, 1, 0, null)
        Store.addClip(v, 25_000, 30_000, 1, 0, null)
        Store.addMark(v, 30_000); Store.addMark(v, 80_000)
        Store.savePosition(v, 55_000, 100_000)
        val cut = VideoRef("content://media/external/video/media/71", "Film (cut).mp4", 50_000, durationMs = 70_000)
        Store.carryOverKept(v, cut, listOf(0L..20_000L, 50_000L..100_000L))
        val r = Store.get(cut.key)!!
        assertEquals(listOf(5_000L to 10_000L, 30_000L to 40_000L), r.clips.map { it.start to it.end }.sortedBy { it.first })
        assertEquals(listOf(50_000L), r.marks)
        assertEquals(25_000L, r.pos)
    }

    @Test fun aVideoIsWatchedToTheEndOnlyWhenReallyPlayedThere() {
        val short = VideoRef("content://media/external/video/media/60", "Short.mp4", 1_000, durationMs = 8_000)
        Store.savePosition(short, 0, 8_000)
        assertEquals("opened and left: not watched", 0L, Store.get(short.key)!!.done)
        Store.savePosition(short, 7_500, 8_000)
        assertTrue(Store.get(short.key)!!.done > 0)
        val long = VideoRef("content://media/external/video/media/61", "Long.mp4", 2_000, durationMs = 600_000)
        Store.savePosition(long, 300_000, 600_000)
        assertEquals(0L, Store.get(long.key)!!.done)
        Store.savePosition(long, 595_000, 600_000)
        assertTrue(Store.get(long.key)!!.done > 0)
        // Kept for its favourite, and one waiting in Recently deleted: clearing history clears "watched" too.
        Store.setFavorite(long, true); Store.setFavorite(short, true)
        Store.toBin(listOf(short))
        Store.clearHistory()
        Store.fromBin(listOf(short))
        assertEquals(0L, Store.get(long.key)!!.done)
        assertEquals(0L, Store.get(short.key)!!.done)
    }

    @Test fun clearingWatchHistoryAlsoClearsVideosInRecentlyDeleted() {
        val v = VideoRef("content://media/external/video/media/50", "Watched.mp4", 9_000, durationMs = 60_000)
        Store.addView(v); Store.savePosition(v, 30_000, 60_000); Store.setFavorite(v, true)
        Store.addClip(v, 1_000, 5_000, 0, 0, null)
        Store.toBin(listOf(v))
        Store.clearHistory()
        Store.fromBin(listOf(v))
        val back = Store.get(v.key)!!
        assertEquals("no views come back", 0, back.views)
        assertEquals("no place to resume", 0L, back.pos)
        assertTrue("its favorite stays", back.fav)
        assertEquals("its clips stay", 1, back.clips.size)
    }

    @Test fun aBackupBringsEverythingBackWithoutTakingAnythingAway() {
        val v = VideoRef("content://media/external/video/media/60", "Trip.mp4", 9_000, durationMs = 60_000)
        val secret = VideoRef("content://media/external/video/media/61", "Secret.mp4", 8_000, durationMs = 60_000)
        Store.addView(v); Store.setFavorite(v, true)
        val clip = Store.addClip(v, 1_000, 5_000, 1, 0, null)
        Store.updateClip(v.key, clip.copy(tags = listOf("goals")))
        Store.addMark(v, 30_000)
        Store.addClip(secret, 2_000, 4_000, 1, 0, null)
        Store.setPrivate(listOf(secret), true)
        val edit = Store.saveEdit(Edit(Store.newEditId(), "Cut", listOf(EditPart(v, 0, 4_000))))
        val public = Store.backupText(withPrivate = false)
        assertTrue("nothing private in it unless unlocked", !public.contains("Secret.mp4"))
        val all = Store.backupText(withPrivate = true)
        assertTrue(all.contains("Secret.mp4"))
        // A new phone: nothing saved; then one clip made before the restore.
        Store.resetForTest()
        val later = Store.addClip(v, 40_000, 45_000, 1, 0, null)
        val got = Store.restore(all)!!
        assertEquals(2, got.videos)
        assertEquals(1, got.edits)
        val clips = Store.clips(v.key)
        assertEquals("the backup's clip and the one made since", setOf(clip.id, later.id), clips.map { it.id }.toSet())
        assertEquals(listOf("goals"), clips.first { it.id == clip.id }.tags)
        assertEquals(listOf(30_000L), Store.marks(v.key))
        assertTrue(Store.isFavorite(v.key))
        assertTrue("still private", Store.isPrivate(secret.key))
        assertEquals("Cut", Store.edit(edit.id)!!.name)
        // Restored twice: nothing doubled.
        Store.restore(all)
        assertEquals(2, Store.clips(v.key).size)
        assertEquals(1, Store.get(v.key)!!.views)
        assertEquals("not a backup", null, Store.restore("hello"))
    }

    @Test fun aPartsVolumeIsKeptAndMeansItCantBeCopiedAsItIs() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Loud and quiet", listOf(EditPart(ref, 0, 4_000, volume = 0f), EditPart(ref, 9_000, 12_000, volume = 1.5f), EditPart(ref, 20_000, 22_000))))
        val back = Store.Codec.decodeEdits(Store.Codec.encode(emptyMap(), edits = listOf(e))).single()
        assertEquals(listOf(0f, 1.5f, 1f), back.parts.map { it.volume })
        assertTrue("made anew: its sound changes", !app.videobrowser.player.player.ExportPlan.copyable(back.parts.take(1), 0) { true })
        assertTrue(app.videobrowser.player.player.ExportPlan.copyable(back.parts.drop(2), 0) { true })
    }

    @Test fun aBlendIsKeptWithTheEdit() {
        val e = Store.saveEdit(Edit(Store.newEditId(), "Blended", listOf(EditPart(ref, 0, 4_000), EditPart(ref, 9_000, 12_000)), fadeMs = 1_000, blend = true))
        val back = Store.Codec.decodeEdits(Store.Codec.encode(emptyMap(), edits = listOf(e))).single()
        assertTrue(back.blend)
        assertEquals(1_000L, back.fadeMs)
        val plain = Store.Codec.decodeEdits(Store.Codec.encode(emptyMap(), edits = listOf(e.copy(blend = false)))).single()
        assertTrue("through black, as before", !plain.blend)
    }

    @Test fun keyFollowsNameAndSize() {
        assertEquals("beach day.mp4|123456", ref.key)
        assertEquals(ref.key, ref.copy(uri = "content://other/9").key)
    }

    @Test fun resumeNearTheEndStartsOver() {
        Store.savePosition(ref, 120_000, ref.durationMs)
        assertEquals(120_000, Store.position(ref.key))
        Store.savePosition(ref, 595_000, ref.durationMs)
        assertEquals(0, Store.position(ref.key))
    }

    @Test fun clipsAndHistory() {
        val c = Store.addClip(ref, 20_000, 10_000, repeat = 2, rating = 4, zoom = Zoom(2f, 0.25f, 0.75f))
        assertEquals(10_000, c.start) // A and B are put in order
        assertEquals(20_000, c.end)
        Store.addClip(ref, 1_000, 2_000, 1, 0, Zoom(1f, 0.5f, 0.5f)).let { assertNull(it.zoom) } // no zoom saved when not zoomed
        assertEquals(2, Store.allClips().size)
        Store.setFavorite(ref, true)
        Store.addView(ref)
        Store.clearHistory()
        val r = Store.get(ref.key)!!
        assertEquals(0, r.views)
        assertTrue(r.fav)
        assertEquals(2, r.clips.size)
        Store.deleteClip(ref.key, c.id)
        assertEquals(1, Store.clips(ref.key).size)
    }

    @Test fun movedVideoKeepsItsClips() {
        Store.addClip(ref, 1_000, 2_000, 1, 0, null)
        val moved = ref.copy(uri = "content://media/external/video/media/99", mediaId = 99, folder = "Movies")
        Store.syncWithLibrary(listOf(moved))
        val c = Store.allClips().single()
        assertEquals(moved.uri, c.video.uri)
        assertEquals("Movies", c.video.folder)
        // A link from the PC is left alone.
        val link = VideoRef("http://192.168.1.10:8787/play/t/Beach Day.mp4", "Beach Day.mp4")
        Store.addClip(link, 0, 1_000, 1, 0, null)
        Store.syncWithLibrary(listOf(VideoRef("content://x/1", "Beach Day.mp4")))
        assertTrue(Store.allClips().any { it.video.uri == link.uri })
    }

    @Test fun linksFromThePcGetTheirSizeSoSameNamesStayApart() {
        // A tiny stand-in for Video Browser: answers a one-byte range request with the total size.
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val serving = Thread {
            runCatching {
                while (true) {
                    server.accept().use { sock ->
                        val first = sock.getInputStream().bufferedReader().readLine() ?: ""
                        val total = if (first.contains("tokenA")) 111_111L else 222_222L
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/$total\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val base = "http://127.0.0.1:${server.localPort}/play"
            val a = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("$base/tokenA/Holiday.mp4", "Holiday.mp4"))
            val b = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("$base/tokenB/Holiday.mp4", "Holiday.mp4"))
            assertEquals(111_111L, a.size)
            assertEquals(222_222L, b.size)
            assertTrue(a.key != b.key)
            // A server that doesn't answer leaves the link as it was.
            val none = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("http://127.0.0.1:1/play/x/Holiday.mp4", "Holiday.mp4"), 500)
            assertEquals(-1L, none.size)
        } finally {
            server.close()
            serving.interrupt()
        }
    }

    @Test fun jsonRoundTrip() {
        Store.addClip(ref, 10_000, 15_500, 3, 5, Zoom(2.5f, 0.4f, 0.6f))
        Store.savePosition(ref, 42_000, ref.durationMs)
        Store.setFavorite(ref, true)
        val text = Store.Codec.encode(Store.all().associateBy { it.ref.key })
        val back = Store.Codec.decode(text)
        val r = back[ref.key]!!
        assertEquals(ref, r.ref)
        assertEquals(42_000, r.pos)
        assertTrue(r.fav)
        val c = r.clips.single()
        assertEquals(10_000, c.start)
        assertEquals(15_500, c.end)
        assertEquals(3, c.repeat)
        assertEquals(5, c.rating)
        assertEquals(2.5f, c.zoom!!.s, 0.001f)
        assertEquals(0.4f, c.zoom!!.x, 0.001f)
    }

    @Test fun badFileIsIgnored() {
        assertTrue(runCatching { Store.Codec.decode("not json") }.isFailure)
        assertTrue(Store.Codec.decode("{}").isEmpty())
    }

    private val other = VideoRef(uri = "content://media/external/video/media/9", name = "Lake.mov", size = 777, durationMs = 90_000)

    private fun anEdit(vararg parts: EditPart, name: String = "Beach Day (edit)") =
        Edit(Store.newEditId(), name, parts.toList())

    @Test fun editsAreKeptInTheSavedFile() {
        val z = Zoom(2f, 0.25f, 0.75f)
        val e = Store.saveEdit(anEdit(EditPart(ref, 1_000, 9_000), EditPart(other, 0, 30_000, speed = 1.5f, zoom = z)).copy(loop = false))
        val text = Store.Codec.encode(emptyMap(), emptySet(), listOf(e))
        val back = Store.Codec.decodeEdits(text).single()
        assertEquals(e.id, back.id)
        assertEquals(e.name, back.name)
        assertEquals(false, back.loop)
        assertEquals(e.created, back.created)
        assertEquals(e.updated, back.updated)
        assertEquals(listOf(EditPart(ref, 1_000, 9_000), EditPart(other, 0, 30_000, speed = 1.5f, zoom = z)), back.parts)
        // A file from before edits existed has none.
        assertTrue(Store.Codec.decodeEdits("""{"version":1,"videos":{},"private":[]}""").isEmpty())
    }

    @Test fun anEditWithAPrivateVideoIsPrivate() {
        val normal = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000)))
        val mixed = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000), EditPart(other, 0, 5_000), name = "Mixed"))
        assertEquals(setOf(normal.id, mixed.id), Store.edits().map { it.id }.toSet())
        Store.setPrivate(listOf(other), true)
        assertEquals(listOf(normal.id), Store.edits().map { it.id })
        assertEquals(listOf(mixed.id), Store.edits(private = true).map { it.id })
        assertTrue(Store.isPrivateEdit(mixed))
        Store.setPrivate(listOf(other), false)
        assertEquals(2, Store.edits().size)
    }

    @Test fun editsListLastChangedFirstAndAnEmptyOneIsDeleted() {
        val a = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000), name = "A"))
        val b = Store.saveEdit(anEdit(EditPart(ref, 5_000, 9_000), name = "B"))
        assertEquals(listOf("B", "A"), Store.edits().map { it.name })
        Store.saveEdit(a.copy(name = "A2"))
        assertEquals(listOf("A2", "B"), Store.edits().map { it.name })
        Store.saveEdit(b.copy(parts = emptyList()))
        assertNull(Store.edit(b.id))
        Store.deleteEdit(a.id)
        assertTrue(Store.edits().isEmpty())
    }

    @Test fun deletingAVideoTakesItsPartsOutOfEdits() {
        val both = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000), EditPart(other, 1_000, 4_000), EditPart(ref, 8_000, 9_000), name = "Both"))
        val onlyOther = Store.saveEdit(anEdit(EditPart(other, 0, 5_000), name = "Other"))
        Store.forget(listOf(other))
        assertEquals(listOf(EditPart(ref, 0, 5_000), EditPart(ref, 8_000, 9_000)), Store.edit(both.id)?.parts)
        assertNull("nothing left in it", Store.edit(onlyOther.id))
    }

    @Test fun editsFollowAMovedVideo() {
        val e = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000)))
        val moved = ref.copy(uri = "content://media/external/video/media/70", folder = "Moved", mediaId = 70)
        Store.syncWithLibrary(listOf(moved))
        assertEquals(moved.uri, Store.edit(e.id)?.parts?.single()?.video?.uri)
        assertEquals("Moved", Store.edit(e.id)?.parts?.single()?.video?.folder)
    }

    @Test fun anEditsFadesAreKept() {
        val e = Edit(Store.newEditId(), "Fades", listOf(EditPart(ref, 0, 5_000), EditPart(ref, 6_000, 9_000)), fadeMs = 400)
        val back = Store.Codec.decodeEdits(Store.Codec.encode(emptyMap(), emptySet(), listOf(e))).single()
        assertEquals(400L, back.fadeMs)
        assertEquals("none unless set", 0L, Store.Codec.decodeEdits(Store.Codec.encode(emptyMap(), emptySet(), listOf(e.copy(fadeMs = 0)))).single().fadeMs)
    }

    @Test fun clipTagsAreKeptAndCounted() {
        val c = Store.addClip(ref, 1_000, 3_000, 1, 0, null)
        val d = Store.addClip(ref, 5_000, 8_000, 1, 0, null)
        Store.updateClip(ref.key, c.copy(tags = listOf("goals", "funny")))
        Store.updateClip(ref.key, d.copy(tags = listOf("goals")))
        val back = Store.Codec.decode(Store.Codec.encode(Store.all().associateBy { it.ref.key }))[ref.key]!!
        assertEquals(listOf("goals", "funny"), back.clips.single { it.id == c.id }.tags)
        assertEquals(listOf("goals" to 2, "funny" to 1), Store.allTags())
        assertTrue("a private video's tags stay with the private ones", Store.allTags(private = true).isEmpty())
    }

    @Test fun aVideosLookAndSubtitlesAreKept() {
        val look = app.videobrowser.player.data.Look(shape = "4:3", turn = 90, mirror = true)
        Store.setLook(ref, look)
        Store.setSubtitles(ref, "content://subs/1", -1_500)
        val back = Store.Codec.decode(Store.Codec.encode(Store.all().associateBy { it.ref.key }))[ref.key]!!
        assertEquals(look, back.look)
        assertEquals("content://subs/1", back.subs)
        assertEquals(-1_500L, back.subsShiftMs)
        // Clearing the history keeps them (they're how the video is watched, not where you were).
        Store.clearHistory()
        assertEquals(look, Store.look(ref.key))
        // Back to plain: nothing new is stored for a video without a record.
        Store.setLook(other, app.videobrowser.player.data.Look())
        assertNull(Store.get(other.key))
    }

    @Test fun aVideosSoundTrackIsKept() {
        Store.setSoundTrack(ref, 2)
        val back = Store.Codec.decode(Store.Codec.encode(Store.all().associateBy { it.ref.key }))[ref.key]!!
        assertEquals(2, back.sound)
        // Clearing the history keeps it, as with the subtitles.
        Store.clearHistory()
        assertEquals(2, Store.soundTrack(ref.key))
        // The player's own choice for a video without a record: nothing is stored.
        Store.setSoundTrack(other, 0)
        assertNull(Store.get(other.key))
        assertEquals(0, Store.soundTrack(other.key))
    }

    @Test fun clearingTheHistoryKeepsEdits() {
        val e = Store.saveEdit(anEdit(EditPart(ref, 0, 5_000)))
        Store.clearHistory()
        assertEquals(e, Store.edit(e.id))
    }

    /* ---------- 💾 clip info in a file, and the old app's backup after its videos were moved here ---------- */

    private fun video(name: String, size: Long, uri: String = "content://media/external/video/media/$size", ms: Long = 60_000) =
        VideoRef(uri = uri, name = name, size = size, durationMs = ms)

    private fun freshApp() { Store.resetForTest(); Store.init(ApplicationProvider.getApplicationContext()) }

    @Test fun clipInfoHasTheClipsButNotTheWatchingAndComesBackOnce() {
        val a = video("a.mp4", 11); val b = video("b.mp4", 22); val none = video("none.mp4", 33)
        val clip = Store.addClip(a, 1_000, 4_000, 2, 5, null).let { it.copy(name = "Goal", tags = listOf("goals")).also { c -> Store.updateClip(a.key, c) } }
        Store.addMark(a, 7_000)
        Store.setTags(b, listOf("Family"))
        Store.savePosition(a, 30_000, 60_000)
        Store.touch(none)
        val info = Store.clipInfo(listOf(a, b, none), private = false)!!
        assertEquals(2, info.videos)
        assertEquals(1, info.clips)
        assertFalse(info.text, info.text.contains("none.mp4"))
        assertNull("nothing saved: no file", Store.clipInfo(listOf(none), private = false))
        assertNull("not the other side's", Store.clipInfo(listOf(a), private = true))
        freshApp()
        assertEquals(2, Store.bringBackClipInfo(info.text, listOf(a, b))!!.videos)
        assertEquals(listOf(clip.copy(id = clip.id)), Store.clips(a.key))
        assertEquals(listOf(7_000L), Store.marks(a.key).toList())
        assertEquals("not where it was watched to", 0L, Store.get(a.key)!!.pos)
        Store.bringBackClipInfo(info.text, listOf(a, b))
        assertEquals("twice is the same as once", 1, Store.clips(a.key).size)
    }

    @Test fun clipInfoLeavesEachVideoOnItsSideOfThePrivateArea() {
        val hid = video("hid.mp4", 11); val seen = video("seen.mp4", 22); val away = video("away.mp4", 33)
        listOf(hid, seen, away).forEach { Store.addClip(it, 0, 2_000, 1, 0, null) }
        Store.setPrivate(listOf(hid, seen, away), true)
        val text = Store.clipInfo(listOf(hid, seen, away), private = true)!!.text
        freshApp()
        // Here now: one private, one not; the third isn't here.
        Store.setPrivate(listOf(hid), true)
        Store.touch(seen)
        Store.bringBackClipInfo(text, listOf(hid, seen))
        assertTrue(Store.isPrivate(hid.key))
        assertFalse("public here, so it stays public", Store.isPrivate(seen.key))
        assertTrue("saved from the private area and not here: private when it comes", Store.isPrivate(away.key))
        assertTrue(listOf(hid, seen, away).all { Store.clips(it.key).size == 1 })
    }

    @Test fun videosMovedToThisAppFirstGetTheirClipsFromTheOldAppsBackup() {
        // The old app: its vault, with clips; one of them renamed on its way through the gallery.
        val a = video("a.mp4", 1_111, "file:///data/old/files/private/moved/1/a.mp4")
        val b = video("b.mp4", 2_222, "file:///data/old/files/private/moved/2/b.mp4")
        for (v in listOf(a, b)) { Store.setPrivate(listOf(v), true); Store.addClip(v, 1_000, 4_000, 1, 0, null); Store.addMark(v, 9_000) }
        val backup = Store.backup(withPrivate = true).text
        // The new app, the videos already in its vault.
        freshApp()
        val a2 = a.copy(uri = "file:///data/new/files/private/moved/8/a.mp4")
        val b2 = b.copy(uri = "file:///data/new/files/private/moved/9/b (1).mp4", name = "b (1).mp4")
        Store.setPrivate(listOf(a2, b2), true)
        Store.restore(backup)
        for (v in listOf(a2, b2)) {
            assertEquals(v.name, listOf(1_000L to 4_000L), Store.clips(v.key).map { it.start to it.end })
            assertEquals(v.name, listOf(9_000L), Store.marks(v.key).toList())
            assertTrue(v.name, Store.isPrivate(v.key))
            assertEquals("plays from this app's vault", v.uri, Store.get(v.key)!!.ref.uri)
        }
        assertNull("the old name is gone", Store.get(b.key))
    }

    @Test fun aClipOffTheWallAndAnEmptyFolderAreSaved() {
        app.videobrowser.player.data.Privacy.resetForTest()
        app.videobrowser.player.data.Privacy.unlock()
        val c = Store.addClip(ref, 0, 2_000, 1, 0, null); val d = Store.addClip(ref, 5_000, 8_000, 1, 0, null)
        Store.setOffWall(listOf(app.videobrowser.player.data.ClipRef(ref, c)), true)
        assertEquals(listOf(d.id), Store.wallClips(ref.key).map { it.id })
        assertEquals("both still loop", 2, Store.loopableClips(ref.key).size)
        assertEquals("Trips", Store.addVaultFolder(" Trips "))
        assertEquals("one folder by that name", "Trips", Store.addVaultFolder("trips"))
        assertNull(Store.addVaultFolder("  "))
        Store.flush()
        Store.awaitWritesForTest()
        freshApp()
        assertEquals(listOf(true, false), Store.clips(ref.key).sortedBy { it.start }.map { it.offWall })
        assertEquals(listOf("Trips"), Store.vaultFolders())
        // Renamed to one there is: they become one.
        Store.setPrivate(listOf(other), true)
        Store.fileInVaultFolder(listOf(other), "Beach")
        // 📁 With a sort order of its own, which goes along.
        fun order(name: String, decoy: Boolean = false) = app.videobrowser.player.ui.FolderSort.key("vaultfolder:$name", true, decoy)!!
            .let { app.videobrowser.player.ui.FolderSort.get(app.videobrowser.player.data.Prefs.folderSorts, it) }
        app.videobrowser.player.data.Prefs.folderSorts = app.videobrowser.player.ui.FolderSort.set("", app.videobrowser.player.ui.FolderSort.key("vaultfolder:Beach", true)!!, "name")
        assertEquals("Trips", Store.renameVaultFolder("Beach", "TRIPS"))
        assertEquals("name", order("Trips")); assertNull(order("Beach"))
        assertEquals(listOf("Trips"), Store.vaultFolders())
        assertEquals("Trips", Store.get(other.key)!!.vaultFolder)
        // 🎭 The decoy session has its own, gone at the next lock, and doesn't touch the real ones.
        app.videobrowser.player.data.Privacy.unlock(decoy = true)
        assertTrue(Store.vaultFolders().isEmpty())
        Store.addVaultFolder("Mine")
        assertEquals(listOf("Mine"), Store.vaultFolders())
        Store.deleteVaultFolder("Trips"); Store.renameVaultFolder("Trips", "Gone")
        app.videobrowser.player.data.Privacy.lock()
        app.videobrowser.player.data.Privacy.unlock()
        assertEquals(listOf("Trips"), Store.vaultFolders())
        assertEquals("nor their order", "name", order("Trips"))
        Store.deleteVaultFolder("Trips")
        assertNull("gone with the folder", order("Trips"))
        app.videobrowser.player.data.Privacy.resetForTest()
    }
}
