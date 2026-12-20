package app.videobrowser.player

import app.videobrowser.player.player.RippleMath
import org.junit.Assert.assertEquals
import org.junit.Test

/** ⏩ The double-tap ripple's timing: held, then faded; the ring spreads; the arrows light in turn. */
class RippleTest {
    @Test fun heldThenFadedAfterTheLastTap() {
        assertEquals(1f, RippleMath.fade(0), 0f)
        assertEquals(1f, RippleMath.fade(RippleMath.HOLD_MS), 0f)
        assertEquals(0.5f, RippleMath.fade(RippleMath.HOLD_MS + RippleMath.FADE_MS / 2), 0.01f)
        assertEquals(0f, RippleMath.fade(RippleMath.HOLD_MS + RippleMath.FADE_MS), 0f)
        assertEquals(0f, RippleMath.fade(10_000), 0f)
    }

    @Test fun theRingSpreadsOnceAndTheArrowsLightInTurn() {
        assertEquals(0f, RippleMath.grow(0), 0f)
        assertEquals(0.5f, RippleMath.grow(RippleMath.GROW_MS / 2), 0.01f)
        assertEquals(1f, RippleMath.grow(RippleMath.GROW_MS * 3), 0f)
        assertEquals(listOf(0, 1, 2, 0), listOf(0L, 1L, 2L, 3L).map { RippleMath.litArrow(it * RippleMath.ARROW_MS) })
        assertEquals(400f, RippleMath.reach(1000f), 0f)
    }
}
