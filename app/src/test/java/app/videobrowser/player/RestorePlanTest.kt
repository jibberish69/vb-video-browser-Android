package app.videobrowser.player

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Playlist
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class RestorePlanTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val file get() = File(app.filesDir, "videos.json")
    private val recovery get() = File(app.filesDir, "library-recovery")
    private val video = VideoRef("content://media/1", "Trip.mp4", 10_000, durationMs = 90_000)
    private val other = video.copy(uri = "content://media/2", name = "Other.mp4")
    private val clip = Clip("clip", 1_000, 5_000, created = 101, name = "Take")
    private val edit = Edit("edit", "Trip", listOf(EditPart(video, 500, 3_000)), created = 102)
    private val list = Playlist("list", "Highlights", listOf(video), created = 103)

    @Before fun start() {
        clear()
        Store.init(app)
    }

    @After fun clear() {
        Store.resetForTest()
        Store.awaitWritesForTest()
        Privacy.resetForTest()
        file.deleteRecursively()
        recovery.deleteRecursively()
    }

    private fun backup(
        record: VideoRecord = VideoRecord(video, clips = mutableListOf(clip)),
        private: Boolean = false,
    ) = Store.Codec.encode(mapOf(record.ref.key to record), if (private) setOf(record.ref.key) else emptySet())

    @Test fun previewDoesNotWriteOrMutateAndRepeatedImportKeepsExactCutsAndCompletion() {
        Store.setRemovals(video, listOf(1_000L..2_000L))
        Store.addMark(video, 9_000)
        Store.touch(video).apply { done = 100; views = 7 }
        val source = backup(VideoRecord(video, done = 200, views = 3, playMs = 8_000,
            clips = mutableListOf(clip), marks = mutableListOf(9_000, 9_400),
            removals = mutableListOf(1_000L..2_000L, 8_000L..9_000L)))
        val review = Store.previewRestore(source)!!
        assertFalse(review.libraryScanned)
        assertEquals(0, review.newVideos)
        assertEquals(1, review.newClips)
        assertEquals(1, review.newMarks)
        assertEquals(1, review.newRemovals)
        assertEquals(100L, Store.get(video.key)!!.done)
        assertEquals(listOf(9_000L), Store.marks(video.key))
        assertTrue(Store.clips(video.key).isEmpty())
        assertFalse(file.exists())
        val first = Store.restore(source)!!
        assertEquals(1, first.newRemovals)
        assertEquals(1, first.newClips)
        val again = Store.restore(source)!!
        assertEquals(0, again.newRemovals + again.newMarks + again.newClips)
        val saved = Store.Codec.decode(file.readText()).getValue(video.key)
        assertEquals(listOf(1_000L..2_000L, 8_000L..9_000L), saved.removals)
        assertEquals(listOf(9_000L, 9_400L), saved.marks)
        assertEquals(200L, saved.done)
        assertEquals(7, saved.views)
        assertEquals(8_000L, saved.playMs)
        assertEquals(clip, saved.clips.single())
    }

    @Test fun changedIdsOfferBothVersionsWithoutMultiplyingOnRepeat() {
        Store.putClip(video, clip)
        val original = Store.saveEdit(edit)
        val playlist = Store.savePlaylist(list)
        val source = Store.Codec.encode(
            mapOf(video.key to VideoRecord(video, clips = mutableListOf(clip.copy(end = 6_500)))),
            edits = listOf(original.copy(name = "Other edit")),
            playlists = listOf(playlist.copy(videos = listOf(other))),
        )
        val review = Store.previewRestore(source)!!
        assertEquals(3, review.conflicts)
        assertEquals(0, review.newClips + review.newEdits + review.newPlaylists)
        assertEquals(3, Store.restore(source)!!.conflicts)
        assertEquals(clip, Store.clips(video.key).single())
        assertEquals(original, Store.edits().single())
        assertEquals(playlist, Store.playlists().single())
        val kept = Store.restore(source, keepBoth = true)!!
        assertEquals(3, kept.conflicts)
        assertEquals(1, kept.newClips)
        assertEquals(1, kept.edits)
        assertEquals(1, kept.playlists)
        Store.resetForTest()
        Store.init(app)
        val again = Store.restore(source, keepBoth = true)!!
        assertEquals(0, again.conflicts + again.newClips + again.edits + again.playlists)
        assertEquals(listOf(5_000L, 6_500L), Store.clips(video.key).map { it.end }.sorted())
        assertEquals(2, Store.edits().size)
        assertEquals(2, Store.playlists().size)
        assertEquals(original, Store.edit(original.id))
        assertEquals(playlist, Store.playlist(playlist.id))
        assertEquals(other, Store.playlists().single { it.id != playlist.id }.videos.single())
    }

    @Test fun exactAddressWinsAndAmbiguousFilesNeverFollowGalleryOrder() {
        val newer = video.copy(uri = "content://media/3")
        val duplicate = video.copy(uri = "content://media/4")
        val source = Store.Codec.encode(mapOf(video.key to VideoRecord(video), other.key to VideoRecord(other)),
            edits = listOf(edit), playlists = listOf(list))
        Store.syncWithLibrary(listOf(newer, duplicate))
        val review = Store.previewRestore(source)!!
        assertTrue(review.libraryScanned)
        assertEquals(1, review.ambiguous)
        assertEquals(1, review.missing)
        assertEquals(0, review.matched)
        assertNotNull(Store.restore(source))
        fun checkUri(expected: String) {
            assertEquals(expected, Store.get(video.key)!!.ref.uri)
            assertEquals(expected, Store.edit(edit.id)!!.parts.single().video.uri)
            assertEquals(expected, Store.playlist(list.id)!!.videos.single().uri)
        }
        checkUri(video.uri)
        Store.syncWithLibrary(listOf(video, duplicate))
        assertEquals(1, Store.previewRestore(source)!!.matched)
        checkUri(video.uri)
        Store.syncWithLibrary(listOf(duplicate, newer))
        checkUri(video.uri)
        Store.syncWithLibrary(listOf(newer, newer))
        checkUri(newer.uri)
        assertEquals(0, Store.previewRestore(source)!!.conflicts)
    }

    @Test fun privateFlagsIncludeLocalMatchesAndMixedTimelinesWithoutExposingNames() {
        assertTrue(Store.previewRestore(backup(private = true))!!.hasPrivate)
        val mixed = Store.Codec.encode(emptyMap(), edits = listOf(
            edit.copy(parts = edit.parts + EditPart(other, 4_000, 7_000))))
        val explicit = Store.Codec.encode(emptyMap(), playlists = listOf(list.copy(private = true)))
        assertTrue(Store.previewRestore(explicit)!!.hasPrivate)
        assertFalse(Store.previewRestore(mixed)!!.hasPrivate)
        Store.setPrivate(listOf(other), true)
        assertTrue(Store.previewRestore(mixed)!!.hasPrivate)
        Store.savePlaylist(list.copy(videos = listOf(other)))
        assertEquals(0, Store.backupCount(false).playlists)
        assertEquals(1, Store.backupCount(true).playlists)
    }

    @Test fun emptyOrFutureBackupCannotMasqueradeAsRestorable() {
        for (bad in listOf("{}", Store.Codec.encode(emptyMap()), JSONObject(backup()).put("version", 88).toString())) {
            assertNull(Store.inspect(bad))
            assertNull(Store.previewRestore(bad))
            assertNull(Store.restore(bad))
            assertFalse(file.exists())
            assertTrue(Store.all().isEmpty())
        }
        val legacy = JSONObject(backup()).apply { remove("version") }.toString()
        assertNotNull(Store.restore(legacy))
    }

    @Test fun unsupportedLocalDocumentIsKeptBeforeRecoveryAndUnresolvedWritesRemainBlocked() {
        Store.resetForTest()
        val bytes = JSONObject(backup()).put("version", 99).toString().toByteArray()
        file.writeBytes(bytes)
        Store.init(app)
        assertTrue(Store.writeBlocked)
        // A file in place of the staging directory forces a deterministic IO failure.
        recovery.writeText("unavailable")
        assertNull(Store.restore(backup()))
        assertTrue(Store.writeBlocked)
        assertEquals(Store.ProblemKind.IO, Store.lastError?.kind)
        assertTrue(Store.all().isEmpty())
        assertArrayEquals(bytes, file.readBytes())
        recovery.delete()
        assertNotNull(Store.restore(backup()))
        assertFalse(Store.writeBlocked)
        assertArrayEquals(bytes, recovery.listFiles()!!.single().readBytes())
        assertEquals(clip, Store.Codec.decode(file.readText()).getValue(video.key).clips.single())
    }

    @Test fun asyncRejectsCanceledAndStalePlansBeforePublishing() {
        var callbacks = 0
        Store.restoreAsync(backup(), false, active = { false }) { callbacks++; assertNull(it) }
        Store.awaitWritesForTest()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, callbacks)
        assertTrue(Store.all().isEmpty())
        Store.restoreAsync(backup(), false) { callbacks++; assertNull(it) }
        Store.awaitWritesForTest()
        Store.setFavorite(other, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, callbacks)
        assertTrue(Store.isFavorite(other.key))
        assertNull(Store.get(video.key))
        assertTrue(recovery.listFiles()!!.isEmpty())
    }

    @Test fun privateOriginalImportChecksLockAndExistingKeysAndPersistsBeforeSuccess() {
        val source = backup(private = true)
        var callbacks = 0
        Privacy.unlock()
        Store.restoreAsync(source, false, importing = video) { callbacks++; assertNull(it) }
        Store.awaitWritesForTest()
        Privacy.lock()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(Store.get(video.key))
        Privacy.unlock()
        Store.restoreAsync(source, false, importing = video) {
            callbacks++
            assertEquals(1, it!!.newClips)
            assertTrue(Store.isPrivate(video.key))
            assertEquals(clip, Store.Codec.decode(file.readText()).getValue(video.key).clips.single())
        }
        Store.awaitWritesForTest()
        shadowOf(Looper.getMainLooper()).idle()
        Store.restoreAsync(source, false, importing = video) { callbacks++; assertNull(it) }
        Store.awaitWritesForTest()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, callbacks)
        assertEquals(1, Store.clips(video.key).size)
    }
}
