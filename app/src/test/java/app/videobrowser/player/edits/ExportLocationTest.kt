package app.videobrowser.player.edits

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.XmpData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.ExportResult
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** 🗺 A video VB Player makes doesn't say where the one it's made from was filmed (docs/ROADMAP-5.md §6.7). */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExportLocationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val dir get() = File(app.cacheDir, "export-location")
    private lateinit var video: VideoRef

    @Before fun setUp() {
        Prefs.init(app); Store.resetForTest(); Store.init(app)
        dir.deleteRecursively(); dir.mkdirs()
        val f = File(dir, "filmed.mp4").apply { writeBytes(File("src/test/resources/fixtures/filmed-at-a-place.mp4").readBytes()) }
        video = VideoRef(Uri.fromFile(f).toString(), f.name, f.length(), 3_000, 64, 48)
        assertTrue("(the source says it)", saysWhere(f))
    }
    @After fun tearDown() { Store.resetForTest(); dir.deleteRecursively() }

    /** The box, or the place as text, anywhere in the file. */
    private fun saysWhere(f: File) = f.readBytes().toString(Charsets.ISO_8859_1).let { "\u00a9xyz" in it || "47.12" in it }

    private fun made(start: (File, Exporter.Listener) -> Unit): File {
        val out = File(dir, "made.mp4")
        var done = false
        var failed: String? = null
        start(out, object : Exporter.Listener {
            override fun onDone(result: ExportResult) { done = true }
            override fun onError(message: String) { failed = message }
        })
        val until = System.currentTimeMillis() + 30_000
        while (!done && failed == null && System.currentTimeMillis() < until) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); Thread.sleep(2) }
        assertNull(failed)
        assertTrue("made in time", done)
        assertTrue("a real video", out.length() > 5_000)
        return out
    }

    @Test fun aCopyTrimmedToAPart() {
        val c = Copier(app)
        val f = made { out, l -> c.start(Copier.Plan(listOf(Copier.Piece(video.uri, 1_000_000, 3_000_000, atKeyframe = true)), sound = true, shiftMs = 0), out, l) }
        assertFalse(saysWhere(f))
    }

    @Test fun partsJoinedAsTheyAre() {
        val c = Copier(app)
        val f = made { out, l -> c.start(Copier.Plan(listOf(Copier.Piece(video.uri, 0, 1_000_000, true), Copier.Piece(video.uri, 2_000_000, 3_000_000, true)), sound = true, shiftMs = 0), out, l) }
        assertFalse(saysWhere(f))
    }

    /** Saved timelines and grids are made anew, which needs a phone's encoder: here, that all of them are written the same way. */
    @Test fun everythingMadeHereIsWrittenThatWay() {
        val makers = File("src/main/java").walk().filter { it.extension == "kt" && "Transformer.Builder(" in it.readText() }.map { it.name to it.readText().split("Transformer.Builder(").size - 1 }.toList()
        assertEquals("one place, and it takes the place out", listOf("Exporter.kt" to 1), makers)
        val told = ArrayList<Metadata.Entry>()
        val m = NoPlaceMuxer(object : Muxer {
            override fun addTrack(format: Format) = 0
            override fun writeSampleData(trackId: Int, byteBuffer: java.nio.ByteBuffer, bufferInfo: BufferInfo) {}
            override fun addMetadataEntry(metadataEntry: Metadata.Entry) { told += metadataEntry }
            override fun close() {}
        })
        val fps = MdtaMetadataEntry(MdtaMetadataEntry.KEY_ANDROID_CAPTURE_FPS, ByteArray(4), MdtaMetadataEntry.TYPE_INDICATOR_FLOAT32)
        val turn = Mp4OrientationData(90)
        listOf(Mp4LocationData(47.1f, 8.1f), XmpData(ByteArray(3)), fps, turn,
            MdtaMetadataEntry("com.apple.quicktime.location.ISO6709", "+47.1+008.1/".toByteArray(), MdtaMetadataEntry.TYPE_INDICATOR_STRING)).forEach(m::addMetadataEntry)
        assertEquals("the rest is kept", listOf(fps, turn), told)
    }

    @Test fun aVideoTurnedForGood() {
        val c = Copier(app)
        val f = made { out, l -> c.startTurned(video, 90, out, l) }
        assertFalse(saysWhere(f))
    }
}
