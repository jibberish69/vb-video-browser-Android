package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.*
import app.videobrowser.player.edits.TimelineCaptionEditor
import app.videobrowser.player.player.SplitFiles
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BatchThreeTest {
    private val video = VideoRef("content://fixture/video", "Game.mp4", 200, 12_000)

    @Before fun setup() {
        Store.resetForTest()
        Privacy.resetForTest()
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        Prefs.init(c)
        Store.init(c)
    }

    @After fun cleanup() { Store.resetForTest(); Privacy.resetForTest() }

    @Test fun splitCoversEveryFrameAndRejectsUnusableCuts() {
        val parts = SplitFiles.parts(video, 12_000, listOf(6000L, 2000L, 6000L, 0L, 12_000L))
        assertEquals(listOf(0L to 2000L, 2000L to 6000L, 6000L to 12_000L), parts.map { it.start to it.end })
        assertTrue(SplitFiles.parts(video, 12_000, listOf(45L)).isEmpty())
        assertTrue(SplitFiles.parts(video, 12_000, emptyList()).isEmpty())
    }

    @Test fun timelineLayersRoundTripAndOldEditsKeepPlaying() {
        val layers = TimelineLayers("Final", listOf(TimedCaption(510, 1500, "Left | right")), "content://audio/1", .2f)
        val edit = Edit("game", "Highlights", listOf(EditPart(video, 0, 12_000)), layers = layers)
        val saved = Store.Codec.encode(emptyMap(), edits = listOf(edit))
        assertEquals(layers, Store.Codec.decodeEdits(saved).single().layers)
        val json = org.json.JSONObject(saved)
        json.getJSONArray("edits").getJSONObject(0).remove("layers")
        assertFalse(Store.Codec.decodeEdits(json.toString()).single().layers.active)
        assertEquals(layers.captions, TimelineCaptionEditor.read("0:00.510 | 0:01.500 | Left | right", 2000))
        assertTrue(runCatching { TimelineCaptionEditor.read("0:00 | 0:12 | Too long", 2000) }.isFailure)
    }

    @Test fun folderNamesFollowRenamesAndStayOutOfPublicBackupsAndDecoy() {
        Privacy.unlock()
        Store.setPrivate(listOf(video), true)
        Store.fileInVaultFolder(listOf(video), "Final cuts")
        assertEquals(listOf("Final cuts"), Store.vaultFolders())
        val moved = video.copy(name = "Final.mp4")
        Store.relocate(video, moved, true)
        assertEquals("Final cuts", Store.get(moved.key)?.vaultFolder)
        assertFalse(Store.backupText(false).contains("Final cuts"))
        Privacy.unlock(decoy = true)
        assertTrue(Store.vaultFolders().isEmpty())
        Store.fileInVaultFolder(listOf(moved), "decoy")
        Privacy.unlock()
        assertEquals(listOf("Final cuts"), Store.vaultFolders())
        Store.setPrivate(listOf(moved), false)
        // The folder stays, with nothing in it, until it's deleted; only a backup of the private area names it.
        assertEquals(listOf("Final cuts"), Store.vaultFolders())
        assertEquals("", Store.get(moved.key)?.vaultFolder)
        assertFalse(Store.backupText(false).contains("Final cuts"))
        assertTrue(Store.backupText(true).contains("Final cuts"))
        Store.deleteVaultFolder("Final cuts")
        assertTrue(Store.vaultFolders().isEmpty())
    }
}
