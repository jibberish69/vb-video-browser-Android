package app.videobrowser.desk.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** 👁 When Windows makes the private area lock (docs/DESK.md §8.13), without Windows. */
class SessionWatchTest {
    @Test fun `session codes lock for lock, logoff and both disconnects only`() {
        val r = SessionRules()
        assertEquals("session", r.wts(7))
        assertEquals("session", r.wts(6))
        assertEquals("session", r.wts(2))
        assertEquals("session", r.wts(4))
        for (other in listOf(1, 3, 5, 8, 9)) assertNull("code $other", r.wts(other))
        assertEquals("sleep", r.power(4))
        assertNull(r.power(7))
        assertNull(r.power(18))
        assertEquals("quit", r.queryEnd())
    }

    @Test fun `the poll locks on a locked input desktop and on a 16 s clock jump`() {
        val r = SessionRules(pollMs = 2_000)
        assertNull(r.poll(true, 1_000_000, 50_000))
        assertNull(r.poll(true, 1_002_000, 52_000))
        assertNull("can't tell: not locked", r.poll(null, 1_004_000, 54_000))
        assertEquals("session", r.poll(false, 1_006_000, 56_000))
        // Slept 16 s: the wall clock moved on, the monotonic one didn't.
        assertEquals("sleep", r.poll(true, 1_024_000, 58_000))
        assertNull(r.poll(true, 1_026_000, 60_000))
        // Or both moved on together, long after the poll was due.
        assertEquals("sleep", r.poll(true, 1_044_000, 78_000))
        // A small skew is nothing.
        assertNull(r.poll(true, 1_047_000, 80_000))
    }

    @Test fun `the idle timer expires without use and starts again on use`() {
        var now = 0L
        val t = IdleTimer(60_000) { now }
        now = 59_999
        assertFalse(t.expired())
        t.touch()
        now = 119_998
        assertFalse(t.expired())
        now = 119_999
        assertTrue(t.expired())
    }

    @Test fun `background work never starts the idle timer again, input and watched playback do`() {
        var now = 0L
        val t = IdleTimer(60_000) { now }
        // A worker reading private frames every second for five minutes, with no one at the PC.
        while (now < 300_000) {
            now += 1_000
            t.use(IdleTimer.Use.BACKGROUND)
            if (now == 60_000L) assertTrue("expired at idleMs, whatever the worker does", t.expired())
        }
        assertTrue(t.expired())
        assertEquals(0L, t.lastUse)
        t.use(IdleTimer.Use.PLAYBACK)
        assertFalse(t.expired())
        now += 60_000
        assertTrue(t.expired())
        t.use(IdleTimer.Use.INPUT)
        assertFalse(t.expired())
    }

    private class FakeWindows(val listens: Boolean) : SessionWatch.Platform {
        var sink: SessionWatch.Sink? = null
        @Volatile var desktopOpen: Boolean? = true
        var stopped = false
        override fun listen(sink: SessionWatch.Sink): Boolean { this.sink = sink; return listens }
        override fun inputDesktopOpen(): Boolean? = desktopOpen
        override fun stop() { stopped = true }
    }

    @Test fun `windows messages and the poll both reach the lock`() {
        val got = CopyOnWriteArrayList<String>()
        val fake = FakeWindows(true)
        var wall = 1_000_000L
        var mono = 0L
        // No timer: only the test polls, so no background poll races with these clocks.
        val w = SessionWatch(fake, { got += it }, pollMs = 60_000, wall = { wall }, mono = { mono }, poller = null)
        w.start()
        assertTrue(w.listening)
        fake.sink!!.wts(7)
        fake.sink!!.power(4)
        fake.sink!!.queryEnd()
        fake.sink!!.wts(5)
        assertEquals(listOf("session", "sleep", "quit"), got.take(3))
        got.clear()
        w.pollNow()
        fake.desktopOpen = false
        w.pollNow()
        assertEquals(listOf("session"), got)
        fake.desktopOpen = true
        got.clear()
        wall += 16_000
        mono += 100
        w.pollNow()
        assertEquals(listOf("sleep"), got)
        w.stop()
        assertTrue(fake.stopped)
    }

    @Test fun `when listening fails the poll still runs`() {
        val got = CopyOnWriteArrayList<String>()
        val fake = FakeWindows(false).apply { desktopOpen = false }
        val w = SessionWatch(fake, { got += it }, pollMs = 50)
        w.start()
        assertFalse(w.listening)
        val until = System.currentTimeMillis() + 5_000
        while (got.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
        w.stop()
        assertEquals("session", got.first())
    }
}
