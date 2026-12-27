package app.videobrowser.desk.clip

import androidx.compose.ui.input.key.Key

/** What a key does in the player (ROADMAP-5 §4.1). */
enum class ClipAction {
    SET_A, SET_B, GO_A, GO_B, SAVE,
    FASTER, PAUSE, JUMP_BACK,
    FRAME_NEXT, FRAME_BACK, SECOND_NEXT, SECOND_BACK, POINT_BACK, POINT_NEXT,
    MARK, UNMARK, LOOP, CLIP_NEXT, CLIP_BACK,
    RATE_0, RATE_1, RATE_2, RATE_3, RATE_4, RATE_5,
    DELETE, CLEAR, UNDO, REDO, HELP,
}

/**
 * ⌨ Turns key presses into [ClipAction]s, like a video editor's (ROADMAP-5 §4.1). It knows which
 * keys are held: K held with L or J steps a frame, and a key the keyboard repeats while it's held
 * goes on stepping but never shuttles faster, saves or deletes again.
 */
class KeyMap {
    /** A key of ours: use it up, and do [action] (null: nothing, e.g. a repeat). */
    class Hit(val action: ClipAction?)

    private val held = HashSet<Key>()

    /** A key went down (or repeats). [char] is what it types, for ? , and . wherever the layout has them. Null: not ours. */
    fun down(key: Key, char: Char? = null, shift: Boolean = false, ctrl: Boolean = false, other: Boolean = false, paused: Boolean = false): Hit? {
        if (other) return null
        val action = actionFor(key, char, shift, ctrl, paused) ?: return null
        val again = !held.add(key)
        return Hit(action.takeIf { !again || it in REPEATS })
    }

    /** A key went up. True when its press was ours (then the release is used up too). */
    fun up(key: Key): Boolean = held.remove(key)

    /** The window lost the keyboard: releases may never come. */
    fun clear() = held.clear()

    private fun actionFor(key: Key, char: Char?, shift: Boolean, ctrl: Boolean, paused: Boolean): ClipAction? {
        if (ctrl) return if (key == Key.Z) (if (shift) ClipAction.REDO else ClipAction.UNDO) else null
        if (char == '?') return ClipAction.HELP
        val k = Key.K in held
        return when (key) {
            Key.I -> if (shift) ClipAction.GO_A else ClipAction.SET_A
            Key.O -> if (shift) ClipAction.GO_B else ClipAction.SET_B
            Key.M -> if (shift) ClipAction.UNMARK else ClipAction.MARK
            Key.Tab -> if (shift) ClipAction.CLIP_BACK else ClipAction.CLIP_NEXT
            Key.DirectionRight -> if (shift) ClipAction.SECOND_NEXT else ClipAction.FRAME_NEXT.takeIf { paused }
            Key.DirectionLeft -> if (shift) ClipAction.SECOND_BACK else ClipAction.FRAME_BACK.takeIf { paused }
            else -> if (shift) null else when (key) {
                Key.S -> ClipAction.SAVE
                Key.L -> if (k) ClipAction.FRAME_NEXT else ClipAction.FASTER
                Key.J -> if (k) ClipAction.FRAME_BACK else ClipAction.JUMP_BACK
                Key.K -> ClipAction.PAUSE
                Key.DirectionUp -> ClipAction.POINT_BACK
                Key.DirectionDown -> ClipAction.POINT_NEXT
                Key.Enter, Key.NumPadEnter -> ClipAction.LOOP
                Key.Delete -> ClipAction.DELETE
                Key.Escape -> ClipAction.CLEAR
                Key.Zero, Key.NumPad0 -> ClipAction.RATE_0
                Key.One, Key.NumPad1 -> ClipAction.RATE_1
                Key.Two, Key.NumPad2 -> ClipAction.RATE_2
                Key.Three, Key.NumPad3 -> ClipAction.RATE_3
                Key.Four, Key.NumPad4 -> ClipAction.RATE_4
                Key.Five, Key.NumPad5 -> ClipAction.RATE_5
                else -> when {
                    char == '.' || (char == null && key == Key.Period) -> ClipAction.FRAME_NEXT
                    char == ',' || (char == null && key == Key.Comma) -> ClipAction.FRAME_BACK
                    else -> null
                }
            }
        }
    }

    companion object {
        /** What a held key goes on doing. */
        val REPEATS = setOf(
            ClipAction.FRAME_NEXT, ClipAction.FRAME_BACK, ClipAction.SECOND_NEXT, ClipAction.SECOND_BACK,
            ClipAction.POINT_BACK, ClipAction.POINT_NEXT,
        )

        /** The table **?** shows. */
        val TABLE = listOf(
            "I / O" to "Set A / set B at the frame on screen",
            "Shift+I / Shift+O" to "Go to A / go to B",
            "S" to "Save A–B as a clip, or into the selected clip",
            "J / K / L" to "Jump back (2, 4, 8 s) / pause / play (1×, 2×, 4×)",
            "K+L / K+J, or . / ," to "One frame forward / back",
            "→ / ← while paused" to "One frame forward / back",
            "Shift+→ / Shift+←" to "1 s forward / back",
            "↑ / ↓" to "Previous / next mark or clip edge",
            "M / Shift+M" to "Add a mark / delete the nearest mark",
            "Enter" to "Loop A–B",
            "Tab / Shift+Tab" to "Select the next / previous clip",
            "1–5, 0" to "Rate the selected clip; 0 clears",
            "Delete" to "Delete the selected clip",
            "Esc" to "Clear A and B, and select no clip",
            "Ctrl+Z / Ctrl+Shift+Z" to "Undo / redo",
            "Space" to "Play / pause",
            "N / P" to "Next / previous video",
            "F or F11, Esc" to "Fill the screen / leave it",
            "U, + / −" to "Sound on or off, louder / quieter",
            "?" to "Show or hide this table",
        )
    }
}
