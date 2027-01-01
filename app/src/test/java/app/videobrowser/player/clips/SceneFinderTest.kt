package app.videobrowser.player.clips

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** 🎬 The owner's own scan works as it did: exact cuts, told on the main thread, a new one stops the one before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SceneFinderTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @After fun tearDown() = SceneFinder.resetForTest()

    private fun until(what: String, f: () -> Boolean) {
        repeat(500) { shadowOf(Looper.getMainLooper()).idle(); if (f()) return; Thread.sleep(10) }
        throw AssertionError("timed out: $what")
    }

    @Test fun cutsAreNarrowedDownAndRemembered() {
        val f = FakeFrames(gopMs = 1_000, level = FakeFrames.scenes(20_300, 45_700))
        SceneFinder.source = { _, _ -> f }
        val told = ArrayList<Boolean>()
        val scan = SceneFinder.find(app, "content://v/1", 60_000) {
            assertTrue(Looper.myLooper() == Looper.getMainLooper())
            told += it.done
        }
        until("done") { told.lastOrNull() == true }
        assertEquals(2, scan.cuts!!.size)
        assertEquals(20_300.0, scan.cuts!![0].toDouble(), 40.0)
        assertEquals(45_700.0, scan.cuts!![1].toDouble(), 40.0)
        assertEquals(1f, scan.progress)
        assertFalse(SceneFinder.busy)
        assertTrue(f.closed)
        assertEquals(scan.cuts, SceneFinder.known("content://v/1", 60_000))
        // Known now: told at once, nothing read.
        SceneFinder.source = { _, _ -> throw IllegalStateException("not read again") }
        assertEquals(scan.cuts, SceneFinder.find(app, "content://v/1", 60_000) {}.cuts)
    }

    @Test fun anotherVideoStopsTheFirstAndAVideoThatCantBeReadFails() {
        val gate = CountDownLatch(1)
        val first = FakeFrames { gate.await(); 30 }
        SceneFinder.source = { _, uri -> if (uri.endsWith("1")) first else throw IllegalArgumentException("can't open") }
        val a = SceneFinder.find(app, "content://v/1", 60_000) {}
        assertTrue(SceneFinder.busy)
        assertTrue("the same again joins it", a === SceneFinder.find(app, "content://v/1", 60_000) {})
        val b = SceneFinder.find(app, "content://v/2", 60_000) {}
        assertTrue(a.cancelled)
        gate.countDown()
        until("the second failed") { b.done }
        assertTrue(b.failed)
        assertNull(a.cuts)
        assertTrue("it stopped soon", first.asked.size <= 1)
        assertTrue(first.closed)
        assertNull(SceneFinder.known("content://v/1", 60_000))
    }
}
