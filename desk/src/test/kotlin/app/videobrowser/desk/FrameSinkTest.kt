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
}
