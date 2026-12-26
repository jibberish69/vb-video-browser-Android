package app.videobrowser.tv

import android.view.KeyEvent

/**
 * 🎮 What the remote's keys do while a video plays: OK and play/pause toggle, left and right
 * step 10 s, rewind and fast-forward 30 s. Back is left to the screen (it closes the player).
 */
object Remote {
    sealed class Action {
        object Toggle : Action()
        object Play : Action()
        object Pause : Action()
        data class Seek(val byMs: Long) : Action()
        object Stop : Action()
    }

    const val STEP_MS = 10_000L
    const val JUMP_MS = 30_000L

    fun action(keyCode: Int): Action? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> Action.Toggle
        KeyEvent.KEYCODE_MEDIA_PLAY -> Action.Play
        KeyEvent.KEYCODE_MEDIA_PAUSE -> Action.Pause
        KeyEvent.KEYCODE_DPAD_LEFT -> Action.Seek(-STEP_MS)
        KeyEvent.KEYCODE_DPAD_RIGHT -> Action.Seek(STEP_MS)
        KeyEvent.KEYCODE_MEDIA_REWIND -> Action.Seek(-JUMP_MS)
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> Action.Seek(JUMP_MS)
        KeyEvent.KEYCODE_MEDIA_STOP -> Action.Stop
        else -> null
    }

    /** Where a seek by [byMs] from [at] lands, kept inside 0 to [duration] (unknown: no upper bound). */
    fun seekTarget(at: Long, byMs: Long, duration: Long): Long {
        val t = (at + byMs).coerceAtLeast(0)
        return if (duration > 0) t.coerceAtMost(duration) else t
    }
}
