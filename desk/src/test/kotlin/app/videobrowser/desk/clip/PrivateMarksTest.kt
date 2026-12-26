package app.videobrowser.desk.clip

import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.PrivateArea
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.secure.CaptureGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 🔒 Marking private videos (ROADMAP-5 §4.5): everything through the open area's own client and in
 * its mirror; the owner's lock sends what's queued first, every other lock drops it silently.
 */
class PrivateMarksTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val mid = "pT0wq2vX8sY1nC4dE5fG6h"
    private val phone = StubPhone().apply { changesWaitMs = 500; features = features + "ops" }
    private val model = phone.serveOps()
    private val video = model.video(model.priv, mid).also { model.publish(phone); phone.privateFiles[mid] = ByteArray(10) }
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val now = AtomicLong(1_000_000)
    private val client = DesktopIdentity.create().let { me ->
        val p = PhoneClient.Pairing(me, "127.0.0.1", phone.port) { true }
        PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), { true })
    }
    private val area = PrivateArea(
        scope, Dispatchers.IO, client = { client }, features = { phone.features }, publicRev = { phone.rev }, publicChanged = {},
        guard = CaptureGuard(true) { _, _ -> true }.apply { windows = { listOf(7L) } },
        decode = { null }, mono = { now.get() }, tickMs = 10,
    )
    private val p = FakePlayer()

    @After fun tearDown() {
        runCatching { onMain { area.dropClient(client, "quit") } }
        scope.cancel(); client.close(); phone.close(); mainPool.shutdownNow()
    }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }
    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!onMain(ok)) { if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what"); Thread.sleep(10) }
    }

    private fun open(): Pair<PrivateMarks, ClipSession> {
        onMain { area.openPad(); phone.realPin.forEach { area.pad.press(it) }; area.submit() }
        waitFor("open") { area.isOpen && area.mirror?.library?.byMid?.containsKey(mid) == true }
        val m = onMain { PrivateMarks.of(area) }!!
        waitFor("hello") { m.queue != null }
        val s = ClipSession(mid, p, m.video(mid), { m.queue })
        onMain { m.showing(s, null) }
        return m to s
    }
    private fun ClipSession.markAt(ms: Long) = onMain { p.shownMs = ms; act(ClipAction.MARK) }
    private fun opsCalls() = phone.calls.filter { it.path == "/v1/ops" }

    @Test fun `a private mark goes to the phone as the owner's own use`() {
        val (m, s) = open()
        assertSame("one per scope", m, onMain { PrivateMarks.of(area) })
        s.markAt(4_000)
        waitFor("sent") { 4_000L in video.marks && m.waiting == 0 }
        assertNull("not in the background", opsCalls().single().header("X-VB-Bg"))
        assertTrue(model.bodies.single().contains("\"area\":\"private\""))
        waitFor("the library follows") { m.video(mid)?.marks == listOf(4_000L) }
    }

    @Test fun `sending again by itself never counts as use`() {
        val (m, s) = open()
        model.busy = true
        s.markAt(4_000)
        waitFor("tried again") { opsCalls().size >= 2 }
        assertNull(opsCalls()[0].header("X-VB-Bg"))
        assertEquals("1", opsCalls()[1].header("X-VB-Bg"))
        model.busy = false
        waitFor("sent") { m.waiting == 0 && 4_000L in video.marks }
    }

    @Test fun `the owner's lock sends what's queued first`() {
        val (m, s) = open()
        onMain { p.shownMs = 7_000; s.act(ClipAction.MARK); area.lockByOwner() }
        waitFor("locked") { !area.isOpen }
        assertEquals(listOf(7_000L), video.marks.toList())
        assertNull(m.queue)
        assertTrue(s.marks.isEmpty())
        assertNull(onMain { PrivateMarks.of(area) })
    }

    @Test fun `every other lock drops the queue silently`() {
        for (reason in listOf("idle", "session", "sleep", "stopped")) {
            val (m, s) = open()
            onMain { p.shownMs = 9_000; s.act(ClipAction.MARK); assertEquals(1, m.waiting); area.lock(reason) }
            assertEquals(0, m.waiting)
            assertNull(m.queueNotice)
            assertNull(s.notice)
            assertTrue(s.marks.isEmpty())
            waitFor("lock sent") { reason in phone.lockReasons }
            Thread.sleep(400)
            assertTrue(reason, video.marks.isEmpty())
            assertTrue(model.bodies.isEmpty())
        }
    }

    @Test fun `the phone ending the scope wipes it too`() {
        val (m, s) = open()
        phone.endAll()
        s.markAt(3_000)
        waitFor("locked") { !area.isOpen }
        assertEquals(0, m.waiting)
        assertNull(m.queueNotice)
        assertTrue(video.marks.isEmpty())
    }

    @Test fun `a phone without ops says so, and marking never locks the area`() {
        phone.features = phone.features - "ops"
        onMain { area.openPad(); phone.realPin.forEach { area.pad.press(it) }; area.submit() }
        waitFor("open") { area.isOpen && area.mirror?.rev?.isNotEmpty() == true }
        val m = onMain { PrivateMarks.of(area) }!!
        waitFor("refused") { m.refused != null }
        assertEquals(Marking.UPDATE, m.refused)
        assertNull(m.queue)
        assertTrue(opsCalls().isEmpty())
        assertTrue(onMain { area.isOpen })
    }

    @Test fun `the filmstrip's pictures are background requests`() {
        val (m, _) = open()
        assertFalse(m.thumb(mid, 5_000)!!.isEmpty())
        val c = phone.calls.last { it.path.startsWith("/v1/thumb/") }
        assertEquals("1", c.header("X-VB-Bg"))
        assertEquals("160", c.query("w"))
        onMain { area.lock("idle") }
        try { m.thumb(mid, 6_000); throw AssertionError("a picture after the lock") } catch (_: java.io.IOException) {}
    }
}
