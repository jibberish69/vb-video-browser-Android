package app.videobrowser.desk.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🛡 Capture blocking (docs/DESK.md §8.13) with a fake `SetWindowDisplayAffinity`. */
class CaptureGuardTest {
    private val calls = mutableListOf<Pair<Long, Int>>()

    private fun guard(accept: (Int) -> Boolean) = CaptureGuard(true) { h, v -> calls += h to v; accept(v) }.apply { windows = { listOf(42L) } }

    @Test fun `excluded from capture first, and back to normal after`() {
        val g = guard { true }
        assertEquals(CaptureGuard.Level.EXCLUDED, g.protect())
        assertEquals(listOf(42L to 0x11), calls)
        g.release()
        assertEquals(listOf(42L to 0x11, 42L to 0), calls)
        assertNull(g.level)
    }

    @Test fun `an older Windows falls back to the monitor-only setting`() {
        val g = guard { it != CaptureGuard.WDA_EXCLUDEFROMCAPTURE }
        assertEquals(CaptureGuard.Level.MONITOR, g.protect())
        assertEquals(listOf(42L to 0x11, 42L to 1), calls)
    }

    @Test fun `when both fail the private views are told, and nothing is pretended`() {
        val g = guard { it == CaptureGuard.WDA_NONE }
        assertEquals(CaptureGuard.Level.NONE, g.protect())
        val none = CaptureGuard(true) { _, _ -> true }
        assertEquals("no window known means not protected", CaptureGuard.Level.NONE, none.protect())
    }

    @Test fun `off Windows nothing is called`() {
        var called = false
        val g = CaptureGuard(false) { _, _ -> called = true; true }.apply { windows = { listOf(1L) } }
        assertEquals(CaptureGuard.Level.UNSUPPORTED, g.protect())
        g.release()
        assertTrue(!called)
    }
}
