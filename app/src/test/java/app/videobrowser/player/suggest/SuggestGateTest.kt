package app.videobrowser.player.suggest

import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ⚙ Five rated public clips turn suggestions on; private ratings never show in that (docs/ROADMAP-5.md §0.4, §5.1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuggestGateTest {
    private val app get() = SuggestRig.app
    @Before fun setUp() = SuggestRig.setUp(openGate = false)
    @After fun tearDown() = SuggestRig.tearDown()

    @Test fun offUntilFiveClipsAreRatedThenOnUnlessTurnedOff() {
        val v = SuggestRig.video(1)
        SuggestRig.rate(v, 4)
        SuggestRig.rate(v, 3, stars = 0)
        assertFalse(SuggestGate.on(app))
        assertEquals("Rate a few clips first so suggestions match your taste", SuggestGate.hint())
        // Nothing to turn off yet: it still comes on by itself.
        SuggestGate.set(app, false)
        SuggestRig.rate(v, 1, stars = 1)
        assertTrue(SuggestGate.on(app))
        assertFalse(SuggestGate.hint().contains("Rate a few"))
        SuggestGate.set(app, false)
        assertFalse(SuggestGate.on(app))
    }

    @Test fun theSameWithAndWithoutPrivateRatings() {
        val pub = SuggestRig.video(1); val priv = SuggestRig.video(2)
        for (n in listOf(4, 5)) {
            Store.resetForTest(); Store.init(app)
            SuggestRig.rate(pub, n)
            fun state() = listOf(SuggestGate.open(), SuggestGate.on(app), SuggestGate.hint(), SuggestGate.offText())
            val without = state()
            assertEquals(n == 5, SuggestGate.open())
            SuggestRig.rate(priv, 9)
            Store.setPrivate(listOf(priv), true)
            assertEquals(without, state())
            Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
            Privacy.open("1234"); assertEquals("unlocked", without, state())
            Privacy.lock(); Privacy.open("9999"); assertEquals("under the decoy", without, state())
            Privacy.resetForTest()
        }
    }
}
