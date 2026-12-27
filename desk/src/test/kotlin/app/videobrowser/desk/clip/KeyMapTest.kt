package app.videobrowser.desk.clip

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ⌨ The editor's keys (ROADMAP-5 §4.1), with held keys and repeats. */
class KeyMapTest {
    private val k = KeyMap()

    /** Presses and lets go. */
    private fun tap(key: Key, char: Char? = null, shift: Boolean = false, ctrl: Boolean = false, paused: Boolean = false): ClipAction? =
        k.down(key, char, shift, ctrl, paused = paused)?.action.also { k.up(key) }

    @Test fun `every key of the table`() {
        assertEquals(ClipAction.SET_A, tap(Key.I))
        assertEquals(ClipAction.SET_B, tap(Key.O))
        assertEquals(ClipAction.GO_A, tap(Key.I, shift = true))
        assertEquals(ClipAction.GO_B, tap(Key.O, shift = true))
        assertEquals(ClipAction.SAVE, tap(Key.S))
        assertEquals(ClipAction.JUMP_BACK, tap(Key.J))
        assertEquals(ClipAction.PAUSE, tap(Key.K))
        assertEquals(ClipAction.FASTER, tap(Key.L))
        assertEquals(ClipAction.FRAME_NEXT, tap(Key.Period, '.'))
        assertEquals(ClipAction.FRAME_BACK, tap(Key.Comma, ','))
        assertEquals(ClipAction.SECOND_NEXT, tap(Key.DirectionRight, shift = true))
        assertEquals(ClipAction.SECOND_BACK, tap(Key.DirectionLeft, shift = true))
        assertEquals(ClipAction.POINT_BACK, tap(Key.DirectionUp))
        assertEquals(ClipAction.POINT_NEXT, tap(Key.DirectionDown))
        assertEquals(ClipAction.MARK, tap(Key.M))
        assertEquals(ClipAction.UNMARK, tap(Key.M, shift = true))
        assertEquals(ClipAction.LOOP, tap(Key.Enter))
        assertEquals(ClipAction.CLIP_NEXT, tap(Key.Tab))
        assertEquals(ClipAction.CLIP_BACK, tap(Key.Tab, shift = true))
        val rows = listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five)
        val pad = listOf(Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4, Key.NumPad5)
        for (i in 0..5) for (key in listOf(rows[i], pad[i])) assertEquals("RATE_$i", tap(key)!!.name)
        assertEquals(ClipAction.DELETE, tap(Key.Delete))
        assertEquals(ClipAction.CLEAR, tap(Key.Escape))
        assertEquals(ClipAction.UNDO, tap(Key.Z, ctrl = true))
        assertEquals(ClipAction.REDO, tap(Key.Z, shift = true, ctrl = true))
        // ? is wherever the keyboard's layout has it.
        assertEquals(ClipAction.HELP, tap(Key.Slash, '?', shift = true))
        assertEquals(ClipAction.HELP, tap(Key.Minus, '?', shift = true))
    }

    @Test fun `arrows step a frame only while paused`() {
        assertEquals(ClipAction.FRAME_NEXT, tap(Key.DirectionRight, paused = true))
        assertEquals(ClipAction.FRAME_BACK, tap(Key.DirectionLeft, paused = true))
        assertNull(tap(Key.DirectionRight))
        assertNull(tap(Key.DirectionLeft))
    }

    @Test fun `K held with L or J steps a frame, and goes on while they are held`() {
        assertEquals(ClipAction.PAUSE, k.down(Key.K)!!.action)
        assertEquals(ClipAction.FRAME_NEXT, k.down(Key.L)!!.action)
        assertEquals(ClipAction.FRAME_NEXT, k.down(Key.L)!!.action)
        k.up(Key.L)
        assertEquals(ClipAction.FRAME_BACK, k.down(Key.J)!!.action)
        k.up(Key.J)
        // K itself repeating is used up, and does nothing more.
        assertNull(k.down(Key.K)!!.action)
        k.up(Key.K)
        assertEquals(ClipAction.FASTER, k.down(Key.L)!!.action)
    }

    @Test fun `a held key never shuttles faster, saves or deletes again`() {
        for (key in listOf(Key.L, Key.J, Key.S, Key.M, Key.Delete, Key.I, Key.Enter, Key.Tab)) {
            assertNotNull(k.down(key)!!.action)
            val again = k.down(key)
            assertNotNull("still used up", again)
            assertNull(again!!.action)
            assertTrue(k.up(key))
        }
        assertEquals(ClipAction.SECOND_NEXT, k.down(Key.DirectionRight, shift = true)!!.action)
        assertEquals(ClipAction.SECOND_NEXT, k.down(Key.DirectionRight, shift = true)!!.action)
    }

    @Test fun `other keys and shortcuts are left alone`() {
        assertNull(k.down(Key.L, ctrl = true)) // the owner's lock
        assertNull(k.down(Key.S, ctrl = true))
        assertNull(k.down(Key.F4, other = true))
        assertNull(k.down(Key.Tab, other = true))
        assertNull(k.down(Key.Q))
        assertNull(k.down(Key.S, shift = true))
        assertFalse(k.up(Key.Q))
    }

    @Test fun `a release lost with the window's focus doesn't leave K held`() {
        k.down(Key.K)
        k.clear()
        assertEquals(ClipAction.FASTER, k.down(Key.L)!!.action)
    }
}
