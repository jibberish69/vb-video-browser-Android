package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskSnapshot
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 🖥 What a paired PC is sent is the public library only: no private or hidden-in-place video, no
 * clip, edit or playlist touching one, the same whether the phone is locked, open, or open with
 * the decoy PIN, and its version never moves for a private change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskSnapshotTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val midKey = ByteArray(32) { it.toByte() }

    private val pub = VideoRef("content://media/external/video/media/1", "holiday.mp4", 1_048_576, 93_000, 1920, 1080, "Camera", 1_765_000_000_000)
    private val other = VideoRef("content://media/external/video/media/4", "beach.mp4", 5000, 10_000, folder = "Camera")
    /** Hidden in place: still in shared storage, marked private. */
    private val hidden = VideoRef("content://media/external/video/media/2", "Secret Trip.mp4", 2000, folder = "Hidden")
    /** Another video with a private one's name (the PC lists hide such names too). */
    private val namesake = VideoRef("content://media/external/video/media/3", "secret trip.MP4", 9999)
    private val binned = VideoRef("content://media/external/video/media/5", "deleted.mp4", 7000)
    private val remote = VideoRef("http://192.168.1.5:8080/v/pc.mp4", "pc.mp4", 50)
    private lateinit var vaultFile: VideoRef
    private lateinit var fromApps: VideoRef

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(ctx)
        vaultFile = VideoRef("file://" + File(ctx.filesDir, "private-videos/moved/vaulted.mp4").path, "vaulted.mp4", 3000)
        fromApps = VideoRef("file://" + File(ctx.filesDir, "private-videos/from-apps/cut.mp4").path, "cut.mp4", 3100)
        Store.setPrivate(listOf(hidden), true)
        Store.addClip(pub, 1000, 5000, 1, 3, null)
        Store.addMark(pub, 12_000)
        Store.addClip(hidden, 100, 900, 1, 5, null).also { Store.updateClip(hidden.key, it.copy(name = "PRIVATE CLIP")) }
        Store.addMark(hidden, 777_777)
        Store.addClip(binned, 0, 100, 1, 0, null)
        Store.toBin(listOf(binned))
        Store.saveEdit(Edit("pubedit1", "Best bits", listOf(EditPart(pub, 1000, 5000))))
        Store.saveEdit(Edit("mixedit1", "MIXED EDIT", listOf(EditPart(pub, 0, 1000), EditPart(hidden, 0, 500))))
        Store.saveEdit(Edit("vaultedt", "VAULT EDIT", listOf(EditPart(vaultFile, 0, 500))))
        Store.newPlaylist("Summer", listOf(pub, other, namesake), private = false)
        Store.newPlaylist("WITH HIDDEN", listOf(pub, hidden), private = false)
        Store.newPlaylist("MADE PRIVATE", listOf(pub), private = true)
    }

    @After fun tearDown() { Store.resetForTest(); Privacy.resetForTest(); Prefs.hiddenFolders = emptySet() }

    private val candidates get() = listOf(pub, other, hidden, namesake, binned, remote, vaultFile, fromApps)

    private fun snap(now: Long = 1L) =
        DeskSnapshot.encode(DeskSnapshot.collect(candidates) { DeskSnapshot.privateFile(ctx, it) }, midKey, now)

    @Test fun onlyPublicVideosClipsEditsAndPlaylistsAreSent() {
        val s = snap()
        val text = String(s.body)
        val o = JSONObject(text)
        assertEquals("public", o.getString("area"))
        val videos = o.getJSONArray("videos")
        val names = (0 until videos.length()).map { videos.getJSONObject(it).getString("name") }.toSet()
        assertEquals(setOf("holiday.mp4", "beach.mp4"), names)
        assertEquals(setOf(DeskMath.mid(midKey, pub.key), DeskMath.mid(midKey, other.key)), s.mids.keys)
        val holiday = (0 until videos.length()).map { videos.getJSONObject(it) }.first { it.getString("name") == "holiday.mp4" }
        assertEquals("the mid of the docs' vector", "Qn3bxyE-wyekfeUpTkrqRB", holiday.getString("mid"))
        assertEquals(1, holiday.getJSONArray("clips").length())
        assertEquals(12_000L, holiday.getJSONArray("marks").getLong(0))
        assertEquals(1920, holiday.getInt("width"))
        // Nothing private, in any form.
        for (leak in listOf("Secret Trip", "secret trip", "PRIVATE CLIP", "777777", "MIXED EDIT", "mixedit1", "VAULT EDIT", "WITH HIDDEN",
            "MADE PRIVATE", "vaulted", "cut.mp4", "deleted.mp4", "pc.mp4", "content://", "file:", "http", "uri", "mediaId", "vaultFolder",
            DeskMath.mid(midKey, hidden.key), DeskMath.mid(midKey, namesake.key), DeskMath.mid(midKey, vaultFile.key)))
            assertFalse("leaked: $leak", text.contains(leak))
        val edits = o.getJSONArray("edits")
        assertEquals(1, edits.length())
        assertEquals("Best bits", edits.getJSONObject(0).getString("name"))
        assertEquals(DeskMath.mid(midKey, pub.key), edits.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("mid"))
        val playlists = o.getJSONArray("playlists")
        assertEquals(1, playlists.length())
        val summer = playlists.getJSONObject(0)
        assertEquals("Summer", summer.getString("name"))
        assertEquals("the namesake is left out of it", listOf(DeskMath.mid(midKey, pub.key), DeskMath.mid(midKey, other.key)),
            (0 until summer.getJSONArray("videos").length()).map { summer.getJSONArray("videos").getString(it) })
    }

    @Test fun theAnswerIsTheSameLockedOpenAndUnderTheDecoyPin() {
        val locked = snap()
        Privacy.unlock(decoy = false)
        val open = snap()
        Privacy.lock(); Privacy.unlock(decoy = true)
        val decoy = snap()
        assertEquals(String(locked.body), String(open.body))
        assertEquals(String(locked.body), String(decoy.body))
        assertEquals(locked.rev, decoy.rev)
    }

    @Test fun theVersionMovesForPublicChangesOnly() {
        val before = snap(1)
        assertEquals("generated time doesn't move it", before.rev, snap(2).rev)
        Store.addClip(hidden, 2000, 3000, 1, 0, null)
        Store.addMark(hidden, 1234)
        Store.newPlaylist("ANOTHER PRIVATE", listOf(hidden), private = true)
        Store.saveEdit(Edit("priv0002", "P2", listOf(EditPart(hidden, 0, 500))))
        assertEquals("private changes are invisible", before.rev, snap().rev)
        Store.addMark(pub, 48_000)
        assertNotEquals(before.rev, snap().rev)
        assertTrue(DeskMath.rev(ByteArray(32), "x").length <= 32)
    }

    @Test fun aVideoHiddenAfterTheSnapshotIsNoLongerPublic() {
        assertTrue(DeskSnapshot.isPublic(pub, Store.privateIndex(), emptySet()) { DeskSnapshot.privateFile(ctx, it) })
        Store.setPrivate(listOf(pub), true)
        assertFalse(DeskSnapshot.isPublic(pub, Store.privateIndex(), emptySet()) { DeskSnapshot.privateFile(ctx, it) })
        assertTrue(DeskSnapshot.privateFile(ctx, vaultFile))
        assertTrue(DeskSnapshot.privateFile(ctx, fromApps))
        assertFalse(DeskSnapshot.privateFile(ctx, other))
        assertTrue("a path that climbs out is still judged where it lands",
            DeskSnapshot.privateFile(ctx, VideoRef("file://" + File(ctx.filesDir, "x/../private-videos/a.mp4").path, "a.mp4", 1)))
    }

    @Test fun foldersLeftOutOfTheLibraryAreLeftOutOnThePcToo() {
        val o = JSONObject(String(DeskSnapshot.encode(DeskSnapshot.collect(candidates, setOf("Camera")) { DeskSnapshot.privateFile(ctx, it) }, midKey, 1).body))
        val videos = o.getJSONArray("videos")
        val names = (0 until videos.length()).map { videos.getJSONObject(it).getString("name") }
        assertFalse(names.contains("holiday.mp4") || names.contains("beach.mp4"))
        assertEquals("their edit goes too", 0, o.getJSONArray("edits").length())
        val summer = o.getJSONArray("playlists").getJSONObject(0)
        assertEquals("and they leave the playlist", 0, summer.getJSONArray("videos").length())
        assertFalse(DeskSnapshot.isPublic(pub, Store.privateIndex(), setOf("Camera")) { false })
        assertTrue(DeskSnapshot.isPublic(pub, Store.privateIndex(), setOf("Other")) { false })
    }

    @Test fun thePrivateIndexAnswersAsTheStoreDoes() {
        val idx = Store.privateIndex()
        for (v in candidates) {
            assertEquals(v.name, Store.isPrivate(v.key), idx.isPrivate(v.key))
            assertEquals(v.name, Store.isPrivateNow(v), idx.isPrivateNow(v))
            assertEquals(v.name, Store.isPrivateUri(v.uri), idx.isPrivateUri(v.uri))
            assertEquals(v.name, Store.inBin(v.key), idx.inBin(v.key))
        }
        assertEquals(Store.privateNames(), idx.names)
        assertTrue("another name at a private address", idx.isPrivateNow(hidden.copy(name = "renamed.mp4")))
    }
}
