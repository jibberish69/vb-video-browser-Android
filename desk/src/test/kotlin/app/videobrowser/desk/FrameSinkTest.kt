package app.videobrowser.desk

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import javax.swing.SwingUtilities

/** 🖼 A player's pictures, without libVLC: nothing of the last frames stays once it's let go. */
class FrameSinkTest {
    private fun frameOf(b: Byte, n: Int): ByteBuffer = ByteBuffer.allocateDirect(n).also { buf -> repeat(n) { buf.put(b) }; buf.flip() }

    private fun pixels(i: ImageBitmap): ByteArray = i.asSkiaBitmap().readPixels()!!

    private fun onWindow() = SwingUtilities.invokeAndWait {}

    @Test fun `frames two back are erased, and the wipe erases and lets go of every picture held`() {
        val s = FrameSink(64)
        s.getBufferFormat(4, 2)
        val n = 4 * 2 * 4
        s.take(frameOf(0x51, n)); onWindow()
        val first = s.frame!!
        assertTrue(pixels(first).any { it != 0.toByte() })
        s.take(frameOf(0x52, n)); onWindow()
        s.take(frameOf(0x53, n)); onWindow()
        assertTrue("two frames on, the first is erased", pixels(first).all { it == 0.toByte() })
        val last = s.frame!!
        val images = s.heldImages()
        assertEquals(2, images.size)
        assertTrue(s.stagingBytes().any { it != 0.toByte() })

        s.stopped = true
        s.wipe(); onWindow()
        assertNull(s.frame)
        assertTrue("the staging bytes are zeroed", s.stagingBytes().all { it == 0.toByte() })
        assertTrue("the frame shown last is erased", pixels(last).all { it == 0.toByte() })
        assertTrue("the images are closed", images.all { it.isClosed })
        assertTrue(s.heldImages().isEmpty())
    }

    @Test fun `a frame that comes once stopped is never shown`() {
        val s = FrameSink(64)
        s.getBufferFormat(2, 2)
        s.take(frameOf(0x22, 16)); onWindow()
        assertNotNull(s.frame)
        s.stopped = true
        s.take(frameOf(0x33, 16)); onWindow()
        assertTrue(pixels(s.frame!!).all { it == 0x22.toByte() })
    }

    /* ---------- with a ring (the big player, ROADMAP-5 §4.7) ---------- */

    private var now = 0L
    private val n = 2 * 2 * 4
    private fun ringed() = FrameSink(64, app.videobrowser.desk.clip.FrameRing()) { now }.also { it.getBufferFormat(2, 2); it.frameMs = 40.0 }
    private fun FrameSink.at(ms: Long, b: Int) { now = ms; take(frameOf(b.toByte(), n)); onWindow() }
    private fun FrameSink.shows() = pixels(frame!!)[0].toInt()
    private fun <T> onWindow(f: () -> T): T { var r: T? = null; SwingUtilities.invokeAndWait { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }

    @Test fun `stepping back shows the frames kept with their times, and on again up to the newest`() {
        val s = ringed()
        s.playing(true)
        s.vlcTime(0)
        for (i in 1..5) s.at(i * 40L, i)
        assertEquals(5, s.shows())
        assertEquals(200L, s.shownMs)
        s.playing(false)
        assertTrue(onWindow { s.back() })
        assertEquals(4, s.shows())
        assertEquals(160L, s.shownMs)
        assertTrue(onWindow { s.back() })
        assertEquals(120L, s.shownMs)
        // The paused picture libVLC shows again changes nothing.
        s.at(400, 5)
        assertEquals(3, s.shows())
        assertTrue(onWindow { s.forward() })
        assertEquals(160L, s.shownMs)
        assertTrue(onWindow { s.forward() })
        assertEquals(5, s.shows())
        assertTrue("on the newest: libVLC steps from here", !onWindow { s.forward() })
        s.stepping()
        s.at(500, 6)
        assertEquals(240L, s.shownMs)
        assertEquals(6, s.shows())
        repeat(5) { assertTrue(onWindow { s.back() }) }
        assertEquals(40L, s.shownMs)
        assertTrue("past the ring: a seek", !onWindow { s.back() })
    }

    @Test fun `frames that come faster than the window draws are all kept, and the newest is shown`() {
        val s = ringed()
        s.playing(true)
        s.vlcTime(0)
        SwingUtilities.invokeAndWait { for (i in 1..4) { now = i * 40L; s.take(frameOf(i.toByte(), n)) } }
        onWindow()
        assertEquals(4, s.shows())
        assertTrue(onWindow { s.back() })
        assertEquals("not one of them was dropped", 120L, s.shownMs)
    }

    @Test fun `a seek shows its time at once and forgets the frames before it`() {
        val s = ringed()
        s.playing(true)
        for (i in 1..3) s.at(i * 40L, i)
        s.playing(false)
        onWindow { s.seeking(9_000) }
        assertEquals(9_000L, s.shownMs)
        assertTrue(!onWindow { s.back() })
        // libVLC shows the old paused picture again while the phone sends the new place: not the seek's frame.
        s.at(600, 3)
        s.stepping()
        s.at(650, 8)
        assertEquals(9_000L, s.shownMs)
        s.at(660, 7)
        assertEquals("the step asked for meanwhile", 9_040L, s.shownMs)
        onWindow { s.seeking(9_000) }
        s.at(700, 9)
        assertEquals(9_000L, s.shownMs)
        assertEquals(9, s.shows())
    }

    @Test fun `the wipe zeroes every frame kept`() {
        val ring = app.videobrowser.desk.clip.FrameRing()
        val s = FrameSink(64, ring) { now }
        s.getBufferFormat(2, 2)
        s.playing(true)
        for (i in 1..3) s.at(i * 40L, i)
        val held = listOfNotNull(ring.first, ring.last).map { it.bytes }
        assertTrue(held.all { a -> a.any { it != 0.toByte() } })
        s.stopped = true
        s.wipe(); onWindow()
        assertEquals(0, ring.size)
        assertTrue(held.all { a -> a.all { it == 0.toByte() } })
        assertNull(s.frame)
    }

    @Test fun `opening a media again starts it elsewhere and keeps its other options`() {
        val o = arrayOf(":start-time=1.500", ":no-media-library")
        assertEquals(1_500L, Vlc.startMs(o))
        assertEquals(0L, Vlc.startMs(arrayOf(":no-media-library")))
        assertEquals(listOf(":no-media-library", ":start-time=7.250"), Vlc.startingAt(o, 7_250).toList())
    }
}
