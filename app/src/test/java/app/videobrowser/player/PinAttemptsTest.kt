package app.videobrowser.player

import app.videobrowser.player.data.BreakInLog
import app.videobrowser.player.data.PinAttempts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** 🔢 One count of wrong PINs for the phone and every device, and the waits it makes devices take. */
class PinAttemptsTest {
    @Before fun reset() = PinAttempts.resetForTest()
    @After fun after() = PinAttempts.resetForTest()

    @Test fun theBackoffTable() {
        val want = listOf(0L, 0L, 0L, 5L, 10L, 20L, 40L, 80L, 160L, 300L, 300L, 300L, 300L)
        assertEquals(want.map { it * 1000 }, (0..12).map { PinAttempts.backoffMs(it) })
        assertEquals(300_000L, PinAttempts.backoffMs(1_000_000))
    }

    @Test fun theWaitCountsFromTheLastWrongPinAndIsRenewedByEachOne() {
        repeat(3) { PinAttempts.failed(1000L * it) }
        assertEquals(5000 - 0L, PinAttempts.waitMs(2000))
        assertEquals(1000L, PinAttempts.waitMs(6000))
        assertEquals(0L, PinAttempts.waitMs(7000))
        repeat(7) { PinAttempts.failed(100_000) }
        assertEquals(10, PinAttempts.count())
        assertEquals(300_000L, PinAttempts.waitMs(100_000))
        PinAttempts.failed(500_000)
        assertEquals("renewed", 300_000L, PinAttempts.waitMs(500_000))
        assertEquals(1L, PinAttempts.waitMs(799_999))
    }

    @Test fun aRightPinStartsTheCountAgain() {
        repeat(5) { PinAttempts.failed(10) }
        PinAttempts.succeeded()
        assertEquals(0, PinAttempts.count())
        assertEquals(0L, PinAttempts.waitMs(10))
    }

    @Test fun thePhoneAndDevicesShareOneCount() {
        // The phone's own dialog and a device's /v1/unlock both call failed(): two each make four.
        PinAttempts.failed(1); PinAttempts.failed(2)
        PinAttempts.failed(3); PinAttempts.failed(4)
        assertEquals(4, PinAttempts.count())
        assertEquals(10_000L - 0, PinAttempts.waitMs(4))
    }

    @Test fun breakInLinesNameTheDevice() {
        val from = BreakInLog.from(listOf("100\tPC VB Desk on DESKTOP-1", "200\tTV VB TV 1A2B", "junk"))
        assertEquals("• 20 Dec 14:03 · PC VB Desk on DESKTOP-1: wrong PIN", BreakInLog.line(100, "20 Dec", "14:03", from))
        assertEquals("• 20 Dec 14:04 · TV VB TV 1A2B: wrong PIN", BreakInLog.line(200, "20 Dec", "14:04", from))
        assertEquals("the phone's own keep their line", "• 20 Dec 14:05", BreakInLog.line(300, "20 Dec", "14:05", from))
    }
}
