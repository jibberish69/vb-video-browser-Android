package app.videobrowser.desk.clip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🎞 The frames kept for stepping back, and which time each has (ROADMAP-5 §4.7). */
class FrameRingTest {
    private fun FrameRing.put(ms: Long, b: Byte = 1, n: Int = 10) = add(ms, array(n).also { it.fill(b) })

    @Test fun `steps back and on inside the ring, and says when it's past the end`() {
        val r = FrameRing()
        val f = (0 until 5).map { r.put(it * 33L, it.toByte()) }
        assertEquals(99L, r.before(f[4].seq)!!.ms)
        assertEquals(66L, r.before(f[3].seq)!!.ms)
        assertEquals(3.toByte(), r.after(f[2].seq)!!.bytes[0])
        assertNull("the oldest: a seek is needed", r.before(f[0].seq))
        assertNull("the newest", r.after(f[4].seq))
        assertNull(r.before(99))
        assertNull(r.after(-5))
    }

    @Test fun `at most 90 frames, and at most the bytes it may have`() {
        val many = FrameRing()
        repeat(200) { many.put(it.toLong()) }
        assertEquals(90, many.size)
        assertEquals(110L, many.first!!.ms)
        val small = FrameRing(maxBytes = 35)
        repeat(9) { small.put(it.toLong()) }
        assertEquals(3, small.size)
        assertEquals(8L, small.last!!.ms)
    }

    @Test fun `an evicted frame's array is used again, and the wipe zeroes them all`() {
        val r = FrameRing(maxFrames = 2)
        val a = r.put(1, 7).bytes
        val b = r.put(2, 7).bytes
        r.put(3, 7)
        val again = r.array(10)
        assertSame(a, again)
        r.cut()
        assertNull(r.last)
        assertTrue("still known as the picture shown last", r.same(ByteArray(10) { 7 }))
        r.add(9, again)
        r.wipe()
        assertEquals(0, r.size)
        assertTrue((a + b).all { it == 0.toByte() })
    }

    @Test fun `a picture of another size starts again`() {
        val r = FrameRing()
        r.put(1); r.put(2)
        val f = r.put(3, n = 20)
        assertEquals(1, r.size)
        assertNull(r.before(f.seq))
    }

    /* ---------- the times ---------- */

    private val clock = FrameClock().apply { frameMs = 40.0 }
    private val new = { false }
    private val same = { true }

    @Test fun `while playing the time runs on from libVLC's events, always forward`() {
        clock.seek(1_000, 0)
        clock.playing(true, 0)
        assertEquals(1_000L, clock.frame(5, new)!!.ms)
        assertTrue("the seek is over: what came before doesn't lead here", clock.time(1_000, 10))
        var last = 1_000L
        for (i in 1..25) {
            val t = 10L + i * 40
            if (i % 6 == 0) assertFalse(clock.time(1_000L + i * 40 + 15, t))
            val ms = clock.frame(t, new)!!.ms
            assertTrue("$ms after $last", ms > last)
            assertTrue("$ms near ${1_000 + i * 40}", kotlin.math.abs(ms - (1_000 + i * 40)) <= 20)
            last = ms
        }
    }

    @Test fun `at 2x the time runs twice as fast, and a stall adds none`() {
        clock.playing(true, 0)
        clock.time(0, 0)
        clock.rate(2f, 0)
        for (i in 1..10) clock.frame(i * 40L, new)
        assertEquals(880L, clock.frame(440, new)!!.ms)
        // The Wi-Fi stalls for 5 s: the next frame is only a little further on.
        val after = clock.frame(5_440, new)!!.ms
        assertTrue("$after", after in 881..1_300)
    }

    @Test fun `an event far off is followed, and the frames before it are let go`() {
        clock.playing(true, 0)
        clock.time(0, 0)
        clock.frame(40, new)
        assertTrue(clock.time(9_000, 80))
        assertEquals(9_040L, clock.frame(120, new)!!.ms)
    }

    @Test fun `paused, each step is one frame, and a picture shown again counts for nothing`() {
        clock.seek(2_000, 0)
        assertNull("the old picture again", clock.frame(80, same))
        assertEquals(2_000L, clock.frame(300, new)!!.ms)
        assertNull(clock.frame(380, same))
        clock.step(400)
        assertNull(clock.frame(410, same))
        assertEquals(2_040L, clock.frame(430, new)!!.ms)
        clock.step(500); clock.step(501)
        assertEquals(2_080L, clock.frame(510, new)!!.ms)
        assertEquals(2_120L, clock.frame(520, new)!!.ms)
        assertNull(clock.frame(1_000, same))
    }

    @Test fun `a still scene's next frame counts after a moment, but never past the end`() {
        clock.seek(2_000, 0)
        clock.frame(1, new)
        clock.lengthMs = 2_050
        clock.step(100)
        assertNull(clock.frame(180, same))
        assertEquals(2_040L, clock.frame(420, same)!!.ms)
        clock.step(500)
        assertNull("the last frame", clock.frame(900, same))
        assertNull(clock.frame(1_300, same))
    }

    @Test fun `after a seek while paused, the seek's own frame replaces one that was on its way`() {
        clock.seek(5_000, 0)
        assertEquals(5_000L, clock.frame(10, new)!!.ms)
        val own = clock.frame(200, new)!!
        assertEquals(5_000L, own.ms)
        assertTrue(own.cut)
        clock.step(300)
        assertEquals(5_040L, clock.frame(310, new)!!.ms)
    }

    @Test fun `an event from before the seek doesn't end it`() {
        clock.playing(true, 0)
        clock.time(60_000, 0)
        clock.seek(10_000, 100)
        assertFalse(clock.time(60_100, 110))
        assertEquals(10_000L, clock.frame(120, new)!!.ms)
        assertTrue(clock.time(10_050, 400))
        assertNotNull(clock.frame(440, new))
    }
}
