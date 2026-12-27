package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 🙋 Asking the phone to delete, move and rename files: over real TLS, with a pretend owner answering there. */
class PhoneAskTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val model = phone.serveOps()
    private val stub = StubAsks(phone, model)
    private val mids = listOf("A", "B", "C").map { it.padEnd(22, 'x') }
    private val window = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + window)

    init {
        mids.forEach { model.video(model.pub, it, "${it[0]}.mp4") }
        model.publish(phone)
        phone.paired += me.fingerprintHex
    }

    private val client = PhoneClient(me, phone.phone(), { true })
    private val firsts = AtomicInteger()
    private val changes = AtomicInteger()
    private val asks = PhoneAsk(scope, Dispatchers.IO, DeskLibrary.PUBLIC, { m, p, b -> client.call(m, p, b) }, { firsts.incrementAndGet() }, { changes.incrementAndGet() }, everyMs = 20)

    @After fun tearDown() { scope.cancel(); client.close(); phone.close(); window.close() }

    private fun <T> onWindow(f: () -> T): T = runBlocking { withContext(window) { f() } }
    private fun videos(vararg i: Int) = lib().videos.filter { v -> i.any { mids[it] == v.mid } }
    private fun lib() = (client.library(null) as PhoneClient.LibraryAnswer.Changed).library
    private fun ask(kind: PhoneAsk.Kind, list: List<DeskVideo>, name: String = "") = onWindow { asks.ask(kind, list, name) }
    private fun until(what: String, f: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!onWindow(f)) { if (System.currentTimeMillis() > end) throw AssertionError("Never: $what; ${asks.now?.text}; ${asks.said}"); Thread.sleep(5) }
    }

    @Test fun `deleting waits for the yes on the phone`() {
        assertTrue(ask(PhoneAsk.Kind.DELETE, videos(0, 1)))
        until("it waits") { asks.now?.waiting == true }
        assertEquals("📱 Say yes on your phone to delete 2 videos. Nothing changes until you do.", asks.now!!.text)
        assertEquals("what was queued went first", 1, firsts.get())
        assertEquals(3, model.pub.videos.size)
        val sent = J.parse(stub.bodies.single())!!
        assertEquals(listOf("public", "delete"), listOf(sent.str("area"), sent.str("kind")))
        assertEquals(mids.take(2), sent.arr("items").map { (it as JsonObject).str("mid") })
        assertFalse("one at a time", ask(PhoneAsk.Kind.RENAME, videos(2), "x"))
        assertTrue(asks.said!!.contains("still asking"))
        stub.yes()
        until("done") { asks.now == null }
        assertEquals("🗑 2 videos deleted.", asks.said)
        assertEquals(1, changes.get())
        assertEquals(setOf(mids[2]), model.pub.videos.keys)
    }

    @Test fun `no, a request taken back, and one the phone gave up on change nothing`() {
        ask(PhoneAsk.Kind.HIDE, videos(0)); until("it waits") { asks.now?.waiting == true }
        stub.no()
        until("denied") { asks.now == null }
        assertEquals("You said no on the phone. Nothing was moved.", asks.said)
        ask(PhoneAsk.Kind.DELETE, videos(0)); until("it waits") { asks.now?.waiting == true }
        assertNull("said no more", asks.said)
        onWindow { asks.cancel() }
        until("taken back") { asks.now == null }
        assertEquals("Taken back. Nothing was deleted.", asks.said)
        assertNull(stub.waiting)
        ask(PhoneAsk.Kind.DELETE, videos(0)); until("it waits") { asks.now?.waiting == true }
        stub.waiting!!.state = "ended"
        until("over") { asks.now == null }
        assertTrue(asks.said!!.startsWith("The phone stopped waiting"))
        assertEquals(3, model.pub.videos.size)
        assertEquals(0, changes.get())
    }

    @Test fun `a rename the phone may make at once is made at once`() {
        ask(PhoneAsk.Kind.RENAME, videos(1), "Goal")
        until("done") { asks.now == null && asks.said != null }
        assertEquals("✏ 1 video renamed.", asks.said)
        assertTrue(lib().videos.any { it.ref.name == "Goal.mp4" } && mids[1] !in lib().byMid)
        assertEquals(1, changes.get())
    }

    @Test fun `some done and some not are both said`() {
        ask(PhoneAsk.Kind.HIDE, videos(0, 1, 2)); until("it waits") { asks.now?.waiting == true }
        stub.waiting!!.apply { state = "working"; done = 1 }
        until("at work") { asks.now?.text == "📱 The phone is working on it: 1 of 3" }
        onWindow { asks.cancel() }
        synchronized(stub.asks) { stub.asks.values.last().state = "waiting" }
        stub.yes(fail = 1)
        until("done") { asks.now == null }
        assertEquals("🔒 2 videos moved into the vault. 1 wasn't.", asks.said)
        ask(PhoneAsk.Kind.HIDE, videos(0)); until("it waits") { asks.now?.waiting == true }
        stub.yes(fail = 1)
        until("none") { asks.now == null }
        assertTrue(asks.said!!.startsWith("Nothing was moved."))
    }

    @Test fun `a phone that can't ask, refuses, or is busy says why`() {
        stub.canAsk = false
        ask(PhoneAsk.Kind.DELETE, videos(0)); until("told") { asks.now == null && asks.said != null }
        assertTrue(asks.said!!.contains("notifications are off"))
        assertNull("taken back there", stub.waiting)
        stub.canAsk = true
        stub.refuse = "invalid"
        ask(PhoneAsk.Kind.RENAME, videos(0), "x"); until("refused") { asks.now == null && asks.said != null }
        assertTrue(asks.said!!, asks.said!!.startsWith("The phone can't rename “A.mp4”."))
        stub.refuse = "not_found"
        ask(PhoneAsk.Kind.DELETE, videos(0)); until("gone") { asks.now == null && asks.said != null }
        assertEquals("“A.mp4” isn't on the phone any more. Nothing was deleted.", asks.said)
        assertEquals("the library is read again", 1, changes.get())
        stub.refuse = ""
        stub.busy = 9
        ask(PhoneAsk.Kind.DELETE, videos(0)); until("busy") { asks.now == null && asks.said != null }
        assertTrue(asks.said!!.startsWith("The phone is busy"))
    }

    @Test fun `the same request goes again when the phone went quiet, and is taken once`() {
        val v = videos(0)
        stub.silent = 1
        stub.busy = 1
        ask(PhoneAsk.Kind.DELETE, v); until("it waits") { asks.now?.waiting == true }
        assertEquals("the very same", 1, stub.bodies.toSet().size)
        assertEquals(1, stub.asks.size)
        // The phone restarts VB Player: it knows nothing about it any more.
        synchronized(stub.asks) { stub.asks.clear() }
        until("forgotten") { asks.now == null }
        assertTrue(asks.said!!.contains("doesn't know about this any more"))
        assertEquals(1, changes.get())
    }

    @Test fun `what is only on this PC isn't asked for, and a lock drops everything`() {
        val here = DeskVideo("S".padEnd(22, 'x'), videos(0)[0].ref, storeId = "s1")
        assertFalse(ask(PhoneAsk.Kind.DELETE, listOf(here)))
        assertTrue(asks.said!!.contains("only on this PC"))
        assertTrue(ask(PhoneAsk.Kind.DELETE, videos(0) + here))
        until("it waits") { asks.now?.waiting == true }
        assertEquals(1, stub.waiting!!.items.size)
        onWindow { asks.wipe() }
        assertNull(asks.now); assertNull(asks.said)
        assertFalse(ask(PhoneAsk.Kind.DELETE, videos(0)))
        assertNull(asks.said)
    }
}
