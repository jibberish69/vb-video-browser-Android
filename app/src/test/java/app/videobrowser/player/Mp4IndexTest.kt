package app.videobrowser.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import app.videobrowser.player.desk.Mp4Index
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 🎞 A private save from the PC arrives as a fragmented MP4: it's given one index, in place, so the player can seek in it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(UnstableApi::class)
class Mp4IndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(): File = File(tmp.root, "in-${System.nanoTime()}.mp4").also { f ->
        javaClass.getResourceAsStream("/fixtures/fragmented-five-seconds.mp4")!!.use { i -> f.outputStream().use { i.copyTo(it) } }
    }

    private class Found(val seekable: Boolean, val durationUs: Long, val at2s: Long)

    /** What the player itself (Media3) finds in the file. */
    private fun played(f: File, x: Extractor): Found {
        var map: SeekMap? = null
        x.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
            override fun endTracks() {}
            override fun seekMap(m: SeekMap) { map = m }
        })
        RandomAccessFile(f, "r").use { r ->
            val reader = DataReader { b, off, len -> r.read(b, off, len).let { if (it < 0) C.RESULT_END_OF_INPUT else it } }
            val hold = PositionHolder()
            var input = DefaultExtractorInput(reader, 0, r.length())
            while (map == null) when (x.read(input, hold)) {
                Extractor.RESULT_SEEK -> { r.seek(hold.position); input = DefaultExtractorInput(reader, hold.position, r.length()) }
                Extractor.RESULT_END_OF_INPUT -> break
            }
        }
        return map!!.let { Found(it.isSeekable, it.durationUs, it.getSeekPoints(2_500_000).first.position) }
    }

    @Test fun afterwardsThePlayerSeeksInItAndKnowsItsLength() {
        val f = fixture()
        val before = played(f, FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        assertFalse("as it came, it can't be sought in", before.seekable)
        assertEquals(C.TIME_UNSET, before.durationUs)
        val info = Mp4Index.finish(f)!!
        assertTrue("${info.durationMs}", info.durationMs in 4_950..5_100)
        assertEquals(160 to 90, info.width to info.height)
        val after = played(f, Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        assertTrue(after.seekable)
        assertTrue("${after.durationUs}", after.durationUs in 4_950_000..5_100_000)
        assertTrue("a moment in the middle is found in the middle", after.at2s in f.length() / 5..f.length() * 4 / 5)
    }

    @Test fun noPictureOrSoundIsTouchedAndASecondLookChangesNothing() {
        val f = fixture()
        val was = f.readBytes()
        val moov = String(was, Charsets.ISO_8859_1).indexOf("moov") - 4
        Mp4Index.finish(f)
        val now = f.readBytes()
        assertArrayEquals(was.copyOfRange(0, moov), now.copyOfRange(0, moov))
        assertArrayEquals(was.copyOfRange(moov + 16, was.size), now.copyOfRange(moov + 16, was.size))
        assertTrue(now.size > was.size)
        assertNotNull(Mp4Index.finish(f))
        assertArrayEquals(now, f.readBytes())
    }

    @Test fun aFileCutShortIsRefusedAndLeftAlone() {
        val whole = fixture()
        for (cut in listOf(1L, 1000L, whole.length() / 2, whole.length() - 10)) {
            val f = fixture()
            RandomAccessFile(f, "rw").use { it.setLength(whole.length() - cut) }
            val was = f.readBytes()
            assertNull("$cut", Mp4Index.finish(f))
            assertArrayEquals(was, f.readBytes())
        }
        val none = File(tmp.root, "none.mp4").apply { writeText("this is not a video at all, whatever its name says") }
        assertNull(Mp4Index.finish(none))
        // An ordinary one too: its index names pictures past its end.
        val f = fixture(); Mp4Index.finish(f)
        val b = f.readBytes()
        val at = String(b, Charsets.ISO_8859_1).lastIndexOf("co64") + 12
        b[at + 4] = 0x7f
        f.writeBytes(b)
        assertNull(Mp4Index.finish(f))
    }

    private fun run(vararg a: String): String {
        val p = ProcessBuilder(*a).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(60, TimeUnit.SECONDS)); assertEquals(out, 0, p.exitValue())
        return out
    }

    /** ffmpeg reads the same pictures and sounds at the same moments before and after, in several shapes of file. */
    @Test fun ffmpegFindsTheSameFramesAtTheSameTimes() {
        assumeTrue(File("/usr/bin/ffmpeg").exists() && File("/usr/bin/ffprobe").exists())
        val shapes = listOf(
            listOf("-c:v", "libx264", "-g", "60"),
            listOf("-c:v", "libx264", "-g", "20", "-bf", "0"),
            listOf("-c:v", "libx264", "-g", "250", "-bf", "3", "-r", "30000/1001"),
            listOf("-c:v", "libx264", "-g", "1"),
        )
        shapes.forEachIndexed { i, how ->
            val f = File(tmp.root, "s$i.mp4")
            run("/usr/bin/ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=96x64:rate=30",
                "-f", "lavfi", "-i", "sine=sample_rate=48000", "-t", "7", *how.toTypedArray(), "-pix_fmt", "yuv420p", "-c:a", "aac",
                "-f", "mp4", "-movflags", "+frag_keyframe+empty_moov+default_base_moof", f.path)
            fun frames(kind: String) = run("/usr/bin/ffprobe", "-v", "error", "-select_streams", kind, "-show_entries", "packet=pts_time,size,flags,data_hash",
                "-show_data_hash", "md5", "-of", "csv=p=0", f.path).trim().lines().map { it.trim(',').split(',') }
            val was = listOf("v", "a").associateWith(::frames)
            assertNotNull(Mp4Index.finish(f))
            for (kind in was.keys) {
                val a = was.getValue(kind); val b = frames(kind)
                assertEquals(a.size, b.size)
                for (k in a.indices) {
                    assertTrue("$i $kind $k: ${a[k]} ${b[k]}", abs(a[k][0].toDouble() - b[k][0].toDouble()) < 0.002)
                    assertEquals(a[k].drop(1), b[k].drop(1))
                }
            }
            assertEquals("", run("/usr/bin/ffmpeg", "-hide_banner", "-v", "error", "-i", f.path, "-f", "null", "-"))
        }
    }
}
