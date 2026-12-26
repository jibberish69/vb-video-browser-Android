package app.videobrowser.desk.secure

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 🔎 What's typed into the private grid's Find box (docs/DESK.md §8.13). It is read from raw key
 * events on a focusable node that isn't a text field, as the PIN pad is: no text input session,
 * so no IME (whose dictionary learns typed words, on disk), no text suggestions, no clipboard,
 * no undo history. At most [max] characters; control characters are refused. Kept in memory
 * only, and dropped with the private views. Touched on the window's thread only.
 */
class FindKeys(private val max: Int = MAX) {
    var text by mutableStateOf(""); private set

    /** Adds [c] when it's a printable character and there's room; false otherwise. */
    fun type(c: Char): Boolean {
        if (c.isISOControl() || !c.isDefined() || c == '\uFFFF' || c.isSurrogate() || text.length >= max) return false
        text += c
        return true
    }

    /** ⌫: the last character goes. */
    fun back() { if (text.isNotEmpty()) text = text.dropLast(1) }

    /** Starts from [t] (a name to change), cut to what fits. */
    fun set(t: String) { text = t.filter { !it.isISOControl() }.take(max) }

    /** Esc: everything goes. */
    fun clear() { text = "" }

    companion object {
        const val MAX = 40
    }
}
