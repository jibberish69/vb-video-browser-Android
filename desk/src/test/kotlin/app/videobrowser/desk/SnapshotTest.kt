package app.videobrowser.desk

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import app.videobrowser.player.data.Look
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** 📷 Saved pictures: named after the video and the time, never over another one, as shown on screen. */
class SnapshotTest {
    @get:Rule val tmp = TemporaryFolder()

    /** 64 by 40, red on the left half and blue on the right. */
    private val frame: ImageBitmap = Surface.makeRasterN32Premul(64, 40).run {
        canvas.clear(0xFF0000FF.toInt())
        canvas.drawRect(org.jetbrains.skia.Rect.makeWH(32f, 40f), org.jetbrains.skia.Paint().apply { color = 0xFFFF0000.toInt() })
        makeImageSnapshot().toComposeImageBitmap()
    }

    private fun read(look: Look, aspect: Float = 1.6f): ImageBitmap = Image.makeFromEncoded(Snapshot.png(frame, aspect, look)).toComposeImageBitmap()
    private fun ImageBitmap.red(x: Int, y: Int) = asSkiaBitmap().getColor(x, y).let { (it shr 16 and 0xff) > 200 && (it and 0xff) < 60 }

    @Test fun `turned, mirrored and in its own shape`() {
        read(Look()).let { assertEquals(64 to 40, it.width to it.height); assertTrue(it.red(5, 20) && !it.red(60, 20)) }
        read(Look(mirror = true)).let { assertTrue(!it.red(5, 20) && it.red(60, 20)) }
        // A quarter turn clockwise: its left side is on top.
        read(Look(turn = 90)).let { assertEquals(40 to 64, it.width to it.height); assertTrue(it.red(20, 5) && !it.red(20, 60)) }
        // Mirrored after it's turned, left to right on screen: the top stays the top.
        read(Look(turn = 90, mirror = true)).let { assertTrue(it.red(20, 5) && !it.red(20, 60)) }
        read(Look(), 2f).let { assertEquals(64 to 32, it.width to it.height) }
        read(Look(shape = "1:1")).let { assertEquals(64 to 64, it.width to it.height) }
        read(Look(shape = "stretch")).let { assertEquals(64 to 40, it.width to it.height) }
    }

    @Test fun `names are safe for Windows, and nothing is written over`() {
        val dir = tmp.root.toPath().resolve("p")
        val one = Snapshot.save(frame, 0f, Look(), "a<b>:c|d.mp4", 83_450, dir)
        val two = Snapshot.save(frame, 0f, Look(), "a<b>:c|d.mp4", 83_450, dir)
        assertEquals("a_b__c_d 1.23.45.png", one.fileName.toString())
        assertEquals("a_b__c_d 1.23.45 (2).png", two.fileName.toString())
        assertEquals(2, Files.list(dir).use { it.count() }.toInt())
        assertTrue(Snapshot.save(frame, 0f, Look(), "...mp4", 0, dir).fileName.toString().startsWith("video "))
    }

    @OptIn(InternalComposeUiApi::class)
    @Test fun `the player's keys`() {
        fun k(key: Key) = playerKey(KeyEvent(key, KeyEventType.KeyDown))
        assertEquals(PlayerKey.PLAY, k(Key.Spacebar))
        assertEquals(PlayerKey.NEXT, k(Key.N))
        assertEquals(PlayerKey.BACK, k(Key.P))
        assertEquals(PlayerKey.FULL, k(Key.F))
        assertEquals(PlayerKey.SOUND, k(Key.U))
        assertEquals(PlayerKey.LOUDER, k(Key.Equals))
        assertEquals(PlayerKey.QUIETER, k(Key.Minus))
        assertNull(k(Key.I))
        // None of them is a marking key too.
        val marking = listOf(Key.Spacebar, Key.N, Key.P, Key.F, Key.U, Key.Equals, Key.Minus)
        for (key in marking) assertNull("$key", app.videobrowser.desk.clip.KeyMap().down(key))
    }
}
