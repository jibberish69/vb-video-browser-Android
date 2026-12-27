package app.videobrowser.desk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🧺 [PrivateMirror] as the one in-memory home of private data (ROADMAP-5 §4.4, §9.5, §10.6):
 * what later features keep goes in its slots, and the wipe takes all of it, in order.
 */
class PrivateMirrorSlotsTest {
    private val log = CopyOnWriteArrayList<String>()

    /** A feature's private state: some private bytes, zeroed by [wipe]. */
    private inner class Held(val name: String) : PrivateMirror.Wipeable {
        val bytes = ByteArray(8) { 7 }
        override fun wipe() { bytes.fill(0); log += "wipe $name" }
    }

    private val queue = PrivateMirror.Key<Held>("queue")
    private val frames = PrivateMirror.Key<Held>("frames")

    private fun mirror() = PrivateMirror(0, 60_000, decode = { null })

    @Test fun `a slot is made once and kept until the wipe`() {
        val m = mirror()
        var made = 0
        val a = m.slot(queue) { made++; Held("q") }!!
        val b = m.slot(queue) { made++; Held("q2") }!!
        assertSame(a, b)
        assertEquals(1, made)
        assertSame(a, m.peek(queue))
        assertNull(m.peek(frames))
    }

    @Test fun `the wipe tells the workers, then wipes every slot, then the pictures`() {
        val m = mirror()
        val q = m.slot(queue) { Held("queue") }!!
        val f = m.slot(frames) { Held("frames") }!!
        val jpeg = ByteArray(16) { 1 }
        m.put("Qn3bxyE-wyekfeUpTkrqRB", jpeg)
        m.onWipe { log += "worker stops (alive=${m.alive}, queue=${q.bytes[0]})" }
        m.wipe()
        assertEquals(listOf("worker stops (alive=false, queue=7)", "wipe queue", "wipe frames"), log)
        assertTrue(q.bytes.all { it == 0.toByte() })
        assertTrue(f.bytes.all { it == 0.toByte() })
        assertTrue(jpeg.all { it == 0.toByte() })
        // Wiped once: a second wipe tells no one again.
        m.wipe()
        assertEquals(3, log.size)
    }

    @Test fun `nothing is kept after the wipe`() {
        val m = mirror()
        m.wipe()
        var made = 0
        assertNull(m.slot(queue) { made++; Held("late") })
        assertEquals("not even made", 0, made)
        assertNull(m.peek(queue))
        // A worker that arrives late is told at once.
        m.onWipe { log += "told" }
        assertEquals(listOf("told"), log)
    }

    @Test fun `a slot made while the wipe ran is wiped itself, never kept`() {
        val m = mirror()
        val r = m.slot(queue) { m.wipe(); Held("made during") }
        assertNull(r)
        assertEquals(listOf("wipe made during"), log)
    }

    @Test fun `a worker can take its listener back, and a failing slot doesn't stop the others`() {
        val m = mirror()
        val off = m.onWipe { log += "gone worker" }
        off()
        m.slot(PrivateMirror.Key("bad")) { PrivateMirror.Wipeable { error("boom") } }
        m.slot(queue) { Held("queue") }
        m.onWipe { error("boom") }
        m.onWipe { log += "worker" }
        m.wipe()
        assertEquals(listOf("worker", "wipe queue"), log)
    }

    @Test fun `stop alone ends the reads and tells the workers, and keeps nothing new`() {
        val m = mirror()
        m.onWipe { log += "stopped" }
        val q = m.slot(queue) { Held("queue") }!!
        m.stop()
        assertEquals(listOf("stopped"), log)
        assertTrue(!m.alive)
        assertNull(m.slot(frames) { Held("frames") })
        val jpeg = ByteArray(4) { 1 }
        assertNull(m.put("Qn3bxyE-wyekfeUpTkrqRB", jpeg))
        assertTrue(jpeg.all { it == 0.toByte() })
        m.wipe()
        assertTrue(q.bytes.all { it == 0.toByte() })
        assertEquals(listOf("stopped", "wipe queue"), log)
    }

    @Test fun `flushables are the slots with work owed`() {
        val m = mirror()
        val owed = object : PrivateMirror.Flushable {
            override suspend fun flush() {}
            override fun wipe() {}
        }
        m.slot(PrivateMirror.Key("ops")) { owed }
        m.slot(queue) { Held("queue") }
        assertEquals(listOf<Any>(owed), m.flushables())
        m.wipe()
        assertTrue(m.flushables().isEmpty())
    }
}
