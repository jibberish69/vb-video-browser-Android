package app.videobrowser.player

import android.app.Application
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.media3.transformer.ExportResult
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.AcceptedRender
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.PlayQueue
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.time.Duration

/**
 * 4.21.1 lets a part end past its video's listed length (a vault or hidden-file header short of
 * what the player plays). What comes after the save must take such a part too: a waiting video
 * job when its source is renamed or moved, and making the file. Synthetic videos only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavedPastLengthTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val played = Exporter.playedLengthMs

    @Before fun setup() {
        Privacy.resetForTest()
        Store.resetForTest()
        File(app.filesDir, "videos.json").delete()
        Prefs.init(app)
        Exports.resetForTest()
    }

    @After fun cleanup() {
        Exporter.playedLengthMs = played
        ShadowMediaMetadataRetriever.reset()
        Exports.resetForTest()
        PlayQueue.resetForTest()
        Store.resetForTest()
        Privacy.resetForTest()
    }

    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun vault(name: String, dur: Long) = VideoRef(
        Uri.fromFile(File(app.filesDir, "vault/v/$name")).toString(), name, 8_000_000L, durationMs = dur, width = 1280, height = 720,
    )

    private fun saved(e: Edit): Edit {
        val r = Store.trySaveEdit(e)
        assertTrue("$r", r is Store.SaveEditResult.Saved)
        return (r as Store.SaveEditResult.Saved).edit
    }

    @Test fun aWaitingVideoJobFollowsItsVideoRenamedOrMovedWhenAPartReachesPastTheNewPlacesLength() {
        Privacy.unlock()
        val v = vault("beach.mp4", 120_000)
        Store.addView(v)
        Store.setPrivate(listOf(v), true)
        // Saved past the vault's length (4.21.1): the part's copy of the length is its end.
        val far = saved(Edit("far", "Far", listOf(EditPart(v, 150_000, 152_000)), loop = false))
        assertEquals(152_000, far.parts.single().video.durationMs)
        val near = saved(Edit("near", "Near", listOf(EditPart(v, 1_000, 3_000)), loop = false))
        // ⬇ Save as a video, twice: both wait (no job is being made in this test).
        assertTrue(Exports.start(app, far))
        assertTrue(Exports.start(app, near))
        assertTrue(Exports.isWaiting("far") && Exports.isWaiting("near"))
        // ✏ Renamed: the new place lists the same bytes 120 s long again.
        val renamed = v.copy(uri = Uri.fromFile(File(app.filesDir, "vault/v/renamed.mp4")).toString(), name = "renamed.mp4")
        Store.relocate(v, renamed, private = true)
        idle()
        val farJob = Exports.job("far")!!
        val farPart = farJob.render!!.edit.parts.single()
        assertEquals(renamed.uri, farPart.video.uri)
        assertEquals(152_000, farPart.video.durationMs)
        assertEquals(150_000L to 152_000L, farPart.start to farPart.end)
        assertEquals(renamed.uri, farJob.parts.single().video.uri)
        // The job waiting after it follows too.
        val nearPart = Exports.job("near")!!.render!!.edit.parts.single()
        assertEquals(renamed.uri, nearPart.video.uri)
        assertEquals(120_000, nearPart.video.durationMs)
        // 🔒 And back out of the vault, to the gallery, which lists it 100 s long.
        val out = renamed.copy(uri = "content://media/external/video/media/4242", durationMs = 100_000)
        Store.relocate(renamed, out, private = false)
        idle()
        val again = Exports.job("far")!!.render!!.edit.parts.single()
        assertEquals(out.uri, again.video.uri)
        assertEquals(152_000, again.video.durationMs)
        assertEquals(out.uri, Exports.job("near")!!.render!!.edit.parts.single().video.uri)
    }

    /** A hidden-in-place video whose header says 1:37.0, the player not having measured it this run. */
    private val hidden = VideoRef("content://media/external/video/media/77", "hidden.mp4", 5_000_000L, durationMs = 97_000, width = 1280, height = 720)

    private fun header(ref: VideoRef, ms: Long) {
        val source = DataSource.toDataSource(app, Uri.parse(ref.uri))
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_DURATION, ms.toString())
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "1280")
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "720")
    }

    private fun accepted(vararg parts: EditPart) = AcceptedRender.capture(Store.mendLengths(Edit("x", "X", parts.toList(), loop = false)))

    @Test fun aPartFarPastAShortHeaderIsMadeToItsEndWhenTheFilePlaysThatFar() {
        header(hidden, 97_000)
        var asked = 0
        Exporter.playedLengthMs = { _, uri -> asked++; if (uri == hidden.uri) 105_000L else 0L }
        assertEquals(0, Store.knownLength(hidden))
        val made = Exporter(app).madeFrom(accepted(EditPart(hidden, 96_000, 104_000)))
        // Nothing cut: the file plays to 1:45, so the clip's 1:44 end is made.
        assertEquals(96_000L to 104_000L, made.edit.parts.single().let { it.start to it.end })
        assertEquals(1, asked)
        // VB Player knows that length from here on, as if the player had measured it.
        idle()
        assertEquals(105_000, Store.knownLength(hidden))
        // Within the header's last 1.5 s, or within it: the file is not read again.
        Exporter(app).madeFrom(accepted(EditPart(hidden, 90_000, 97_900)))
        Exporter(app).madeFrom(accepted(EditPart(hidden, 0, 5_000)))
        assertEquals(1, asked)
    }

    @Test fun aPartPastAFileThatReallyEndsThereEndsThereAndTheMadeTimelineSaysSo() {
        header(hidden, 97_000)
        // Media3 reads it as the header does: the file does end at 1:37.0.
        Exporter.playedLengthMs = { _, _ -> 97_000L }
        val e = accepted(EditPart(hidden, 90_000, 104_000))
        val made = Exporter(app).madeFrom(e)
        assertEquals(90_000L to 97_000L, made.edit.parts.single().let { it.start to it.end })
        assertEquals(0, Store.knownLength(hidden))
        // A started export keeps the timeline as it was made, for the new file's clips and log.
        val ex = Exporter(app)
        var finished = false
        ex.start(e, 1280 to 720, File(app.cacheDir, "made-test.mp4"), object : Exporter.Listener {
            override fun onDone(result: ExportResult) { finished = true }
            override fun onError(message: String) { finished = true }
        })
        val until = System.currentTimeMillis() + 10_000
        while (ex.made == null && System.currentTimeMillis() < until) idle()
        ex.cancel()
        assertEquals(97_000L, ex.made!!.edit.parts.single().end)
        assertEquals(104_000L, e.edit.parts.single().end)
    }
}
