package app.videobrowser.desk.media

import app.videobrowser.desk.LoopbackProxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** 🖼 Pictures of a video on this PC in one pass, into memory only. */
class FrameGrabberTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `the first key frame at or after each time, with its real time and pixels`() {
        TestFfmpeg.need()
        val f = TestFfmpeg.clock(tmp.root.toPath().resolve("my secret name.mp4"), 6)
        val r = Recorder()
        LoopbackProxy(FakePhone(emptyMap()), opaque = true).use { p ->
            p.start()
            val g = FrameGrabber(Ffmpeg(TestFfmpeg.exe!!, TestFfmpeg.probe!!, launcher = r), 6, p)
            val got = ArrayList<FrameGrabber.Frame>()
            assertTrue(g.grab(f, listOf(3_100, 0, 1_000, 4_900, 60_000), 32) { got += it; true })
            // Key frames are a second apart.
            assertEquals(listOf(0L, 1_000L, 4_000L, 5_000L), got.map { it.timeMs })
            for (x in got) {
                assertEquals(32 * 32 * 3, x.rgb.size)
                // Brightness 16 + 20 a second, from video levels to full ones.
                val want = x.timeMs / 1000.0 * 20 * 255 / 219
                assertEquals(want, (x.rgb[1500].toInt() and 0xff).toDouble(), 6.0)
            }
            got.clear()
            assertTrue(g.grab(f, listOf(0, 1_000, 2_000), 32) { got += it; false })
            assertEquals(1, got.size)
            assertEquals("no link is left", 0, p.aliasCount)
            assertFalse(r.argv.flatten().any { "secret" in it || "3.1" in it })
            val bad = tmp.newFile("list.mp4").toPath().also { Files.writeString(it, "#EXTM3U\n") }
            assertFalse(g.grab(bad, listOf(0), 32) { true })
        }
        assertEquals("no file is made", setOf("my secret name.mp4", "list.mp4"), tmp.root.list()!!.toSet())
    }
}
