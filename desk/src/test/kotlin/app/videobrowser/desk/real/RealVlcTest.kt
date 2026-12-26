package app.videobrowser.desk.real

import app.videobrowser.desk.LoopbackProxy
import app.videobrowser.desk.Vlc
import app.videobrowser.desk.VlcTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * 📺 The player with a real libVLC and a real file. Skipped where VLC (or ffmpeg, which makes the
 * test video) isn't installed, as on the CI machines.
 */
class RealVlcTest {
    private lateinit var file: File

    @Before fun ready() {
        assumeTrue("needs -Dvbdesk.realvlc", System.getProperty("vbdesk.realvlc") != null)
        assumeTrue("needs VLC", Vlc.factory.isSuccess)
        file = File.createTempFile("real", ".mp4").apply { deleteOnExit() }
        val made = ProcessBuilder(
            "ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=25:duration=8", "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-c:a", "aac", "-movflags", "+faststart", file.path,
        ).inheritIO().start().waitFor()
        assumeTrue("needs ffmpeg", made == 0)
    }

    private val phone = LoopbackProxy.Upstream { _, range, _ ->
        val size = file.length()
        val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0
        val to = range?.substringAfter('-')?.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
        val f = RandomAccessFile(file, "r").apply { seek(from) }
        LoopbackProxy.Answer(206, listOf("Content-Range" to "bytes $from-$to/$size", "Content-Length" to "${to - from + 1}"), object : java.io.InputStream() {
            private var left = to - from + 1
            override fun read(): Int = if (left <= 0) -1 else f.read().also { left-- }
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (left <= 0) -1 else f.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
            override fun close() = f.close()
        })
    }

    private fun until(what: String, ms: Long = 10_000, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (f()) return; Thread.sleep(30) }
        throw AssertionError("Never: $what")
    }

    private fun play(t: VlcTile, vararg options: String) = t.player.submit { t.play(phone, null, "Qn3bxyE-wyekfeUpTkrqRB", file.length(), *options) }

    @Test fun `silent at first, sound on and off while it plays, and only then`() {
        VlcTile(Vlc.factory.getOrThrow(), 320).use { t ->
            play(t)
            until("a picture") { t.sink.frame != null && t.timeMs > 300 }
            assertEquals("no sound track is picked", -1, t.player.audio().track())
            assertEquals(1, t.soundTracks().size)
            t.sound(true, 60)
            until("sound") { t.player.audio().track() != -1 }
            assertTrue(t.soundTracks().single().picked)
            val at = t.timeMs
            until("it plays on") { t.timeMs > at + 300 }
            t.sound(false)
            until("silence") { t.player.audio().track() == -1 }
            val then = t.timeMs
            until("it still plays") { t.timeMs > then + 300 }
        }
    }

    @Test fun `a clip plays its stretch and ends, faster when asked, and with sound when it was on`() {
        VlcTile(Vlc.factory.getOrThrow(), 320).use { t ->
            var ended = 0
            t.onFinished = { ended++ }
            t.sound(true)
            t.rate(2f)
            val t0 = System.currentTimeMillis()
            play(t, *Vlc.clipOptions(3_000, 6_000, 1))
            until("the clip's start") { t.timeMs in 2_800..6_000 }
            until("sound") { t.player.audio().track() != -1 }
            until("the end") { ended == 1 }
            assertTrue("3 s at 2× took ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 2_900)
            // The next one on the same player, as the wall does.
            t.player.submit { play(t, *Vlc.clipOptions(0, 1_000, 1)) }
            until("the next clip") { ended == 2 }
            assertNotNull(t.sink.frame)
        }
    }

    @Test fun `twelve at once`() {
        val all = List(12) { VlcTile(Vlc.factory.getOrThrow(), 240) }
        try {
            all.forEach { play(it) }
            until("twelve pictures", 20_000) { all.all { it.sink.frame != null && it.timeMs > 500 } }
            all.forEach { it.hold() }
            until("all paused") { all.none { it.isPlaying } }
            val at = all.map { it.shownMs }
            Thread.sleep(300)
            assertEquals(at, all.map { it.shownMs })
            all.forEach { it.resume() }
            until("all going") { all.all { it.isPlaying } }
        } finally { all.forEach { it.close() } }
    }

    @Test fun `a picture has its own shape, not the decoder's`() {
        for ((size, sar, turn, want) in listOf(listOf("640x360", "1", "", "1.778"), listOf("720x576", "16/11", "", "1.818"), listOf("640x360", "1", "90", "0.5625"))) {
            val made = File.createTempFile("shape", ".mp4").apply { deleteOnExit() }
            fun ff(vararg a: String) = ProcessBuilder("ffmpeg", "-y", "-loglevel", "error", *a).start().waitFor()
            ff("-f", "lavfi", "-i", "testsrc=size=$size:rate=25:duration=3", "-vf", "setsar=$sar", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-movflags", "+faststart", made.path)
            if (turn.isEmpty()) file = made
            else file = File.createTempFile("turned", ".mp4").apply { deleteOnExit(); ff("-display_rotation", turn, "-i", made.path, "-c", "copy", path) }
            VlcTile(Vlc.factory.getOrThrow(), 320).use { t ->
                play(t)
                until("a picture of $size, turned '$turn'") { t.sink.frame != null && t.sink.aspect > 0 }
                assertEquals("$size $sar $turn", want.toFloat(), t.sink.aspect, 0.01f)
            }
        }
    }
}
