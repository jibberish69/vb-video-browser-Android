package app.videobrowser.desk.secure

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 🔢 The PIN as it's typed on the PC's own digit pad (docs/DESK.md §8.13): 0 to 9 and ⌫, at most
 * [MAX] digits, held in one [CharArray] and never in a String, a text field or anything Compose
 * keeps. The screen shows only [length] (as dots). There's no IME, autofill, undo history,
 * clipboard or spell-check behind it.
 *
 * [take] hands the digits over in a new array, for the request (which zeroes it), and clears the
 * pad. [clear] zeroes the array; the screen calls it on cancel and when the window loses focus
 * ([focusLost]). Touched on the window's thread only.
 */
class PinPad {
    private val digits = CharArray(MAX)

    /** How many digits are typed (what the dots show). */
    var length by mutableStateOf(0); private set

    /** Enough digits to send. */
    val ready: Boolean get() = length >= MIN

    /** Adds [c] when it's a digit and there's room; false otherwise. */
    fun press(c: Char): Boolean {
        if (c !in '0'..'9' || length >= MAX) return false
        digits[length] = c
        length += 1
        return true
    }

    /** ⌫: the last digit goes (and its place is zeroed). */
    fun back() {
        if (length == 0) return
        digits[length - 1] = '\u0000'
        length -= 1
    }

    /** Every digit goes, and the array is zeroed. */
    fun clear() {
        digits.fill('\u0000')
        length = 0
    }

    /** The window lost focus: the pad forgets what was typed. */
    fun focusLost() = clear()

    /**
     * The digits typed, in a new array the caller zeroes once they're sent; the pad itself is
     * cleared. Null (and nothing cleared) when fewer than [MIN] digits are typed.
     */
    fun take(): CharArray? {
        if (!ready) return null
        val out = digits.copyOf(length)
        clear()
        return out
    }

    /** For the tests: whether every place of the pad's own array is zero. */
    internal fun isZeroed(): Boolean = digits.all { it == '\u0000' }

    companion object {
        const val MIN = 4
        const val MAX = 8
    }
}
