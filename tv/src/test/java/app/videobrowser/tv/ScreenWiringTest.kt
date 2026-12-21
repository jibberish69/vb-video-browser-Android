package app.videobrowser.tv

import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Every VB TV screen tells [TvSession] when it is resumed, not only when it is started
 * (docs/ROADMAP-5.md §12.7: the remote's poll runs only while a screen is in front). A real
 * activity paused under an overlay is still on screen but no longer in front.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class ScreenWiringTest {
    @Before fun setUp() = TvSession.resetScreens()

    @After fun tearDown() {
        TvSession.clear()
        idle()
        TvSession.resetScreens()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun aRealScreenIsInFrontOnlyWhileItIsResumed(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val heard = mutableListOf<Boolean>()
        val l: (Boolean) -> Unit = { heard += it }
        TvSession.addFrontListener(l)
        val ctl = Robolectric.buildActivity(PinActivity::class.java).setup()
        idle()
        assertTrue(TvSession.onScreen)
        assertTrue(TvSession.inFront)
        assertEquals(listOf(true), heard)

        // Paused under an overlay: still started, no longer in front.
        ctl.pause()
        assertTrue("still started", TvSession.onScreen)
        assertFalse("not in front", TvSession.inFront)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS))
        assertEquals(listOf(true, false), heard)

        ctl.resume()
        assertTrue(TvSession.inFront)
        assertEquals(listOf(true, false, true), heard)

        ctl.pause().stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS))
        assertFalse(TvSession.onScreen)
        assertFalse(TvSession.inFront)
        assertEquals(listOf(true, false, true, false), heard)
        TvSession.removeFrontListener(l)
        ctl.destroy()
    }
}
