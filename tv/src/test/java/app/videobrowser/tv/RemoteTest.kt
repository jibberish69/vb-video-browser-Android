package app.videobrowser.tv

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 🎮 The remote's keys while a video plays. */
class RemoteTest {
    @Test fun keys() {
        assertEquals(Remote.Action.Toggle, Remote.action(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(Remote.Action.Toggle, Remote.action(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(Remote.Action.Seek(-10_000), Remote.action(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(Remote.Action.Seek(10_000), Remote.action(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(Remote.Action.Seek(-30_000), Remote.action(KeyEvent.KEYCODE_MEDIA_REWIND))
        assertEquals(Remote.Action.Seek(30_000), Remote.action(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        assertNull("Back is the screen's", Remote.action(KeyEvent.KEYCODE_BACK))
    }

    @Test fun seeksStayInsideTheVideo() {
        assertEquals(0, Remote.seekTarget(4_000, -10_000, 60_000))
        assertEquals(60_000, Remote.seekTarget(55_000, 10_000, 60_000))
        assertEquals(70_000, Remote.seekTarget(60_000, 10_000, 0))
    }
}
