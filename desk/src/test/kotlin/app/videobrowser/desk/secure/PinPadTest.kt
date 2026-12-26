package app.videobrowser.desk.secure

import androidx.compose.ui.input.key.Key
import app.videobrowser.desk.padDigit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🔢 The PC's PIN pad (docs/DESK.md §8.13): digits only, at most 8, ⌫, cleared on focus loss. */
class PinPadTest {
    @Test fun `only digits are taken, and at most 8`() {
        val p = PinPad()
        for (c in "a-1 2.x3") p.press(c)
        assertEquals(3, p.length)
        for (c in "4567890") p.press(c)
        assertEquals(8, p.length)
        assertFalse(p.press('9'))
        assertArrayEquals("12345678".toCharArray(), p.take())
        assertTrue(p.isZeroed())
        assertEquals(0, p.length)
    }

    @Test fun `backspace takes the last digit away and zeroes its place`() {
        val p = PinPad()
        "1234".forEach { p.press(it) }
        p.back()
        assertEquals(3, p.length)
        assertFalse(p.ready)
        assertNull("fewer than 4 digits are never handed over", p.take())
        assertEquals(3, p.length)
        p.back(); p.back(); p.back(); p.back()
        assertEquals(0, p.length)
        assertTrue(p.isZeroed())
    }

    @Test fun `losing focus and cancelling clear the pad`() {
        val p = PinPad()
        "98765".forEach { p.press(it) }
        p.focusLost()
        assertEquals(0, p.length)
        assertTrue(p.isZeroed())
        "1111".forEach { p.press(it) }
        p.clear()
        assertTrue(p.isZeroed())
        assertNull(p.take())
    }

    @Test fun `the keyboard types digits from the number row and the number pad only`() {
        assertEquals('0', padDigit(Key.Zero))
        assertEquals('7', padDigit(Key.Seven))
        assertEquals('3', padDigit(Key.NumPad3))
        assertNull(padDigit(Key.A))
        assertNull(padDigit(Key.Spacebar))
        assertNull(padDigit(Key.V))
    }
}
