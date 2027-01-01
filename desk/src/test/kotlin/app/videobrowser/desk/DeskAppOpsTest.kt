package app.videobrowser.desk

import app.videobrowser.desk.background.Background
import app.videobrowser.desk.background.Finder
import app.videobrowser.desk.background.HomeNetwork
import app.videobrowser.desk.background.NetworkId
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.Executors

/**
 * 📤 DeskApp holds the public ops queue (ROADMAP-5 §1.2): made when the phone opens, sent as
 * batches come due, kept sealed on disk across a quit, the same queue across a new client for
 * the same phone, and wiped (memory and disk) when the phone is forgotten or a new key is made. It also holds the
 * [Background] and has it follow the phone (forgetting the phone forgets its home network).
 */
class DeskAppOpsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val phone = StubPhone()
    private val model = phone.serveOps()
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val apps = ArrayList<DeskApp>()

    init {
        model.video(model.pub, mid, "a.mp4")
        model.publish(phone)
    }

    @After fun tearDown() { apps.forEach { runCatching { it.quit() } }; phone.close(); mainPool.shutdownNow() }

    private fun app() = DeskApp(tmp.root.toPath(), { Sealer.Plain }, main, kotlinx.coroutines.Dispatchers.IO) { id, p -> PhoneClient(id, p, { true }) }
        .also { apps += it }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!onMain(ok)) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what")
            Thread.sleep(20)
        }
    }

    private fun pairNow(a: DeskApp): PairedPhone {
        val id = onMain { a.identity }!!
        val p = PhoneClient.Pairing(id, "127.0.0.1", phone.port) { true }
        return p.pair(p.look(), phone.code, "VB Desk on TEST").also { a.paired(it) }
    }

    private fun started(): DeskApp = app().also { it.start(); waitFor("identity") { it.identity != null } }
    private val pending get() = tmp.root.toPath().resolve(PendingOps.FILE)

    @Test fun `a change made here goes to the phone through the queue`() {
        val a = started()
        pairNow(a)
        waitFor("queue") { a.ops != null }
        val q = onMain { a.ops }!!
        q.add(Ops.markAdd(mid, 1500))
        waitFor("sent") { model.applied == 1 && a.opsWaiting == 0 }
        assertTrue(1500L in model.pub.videos[mid]!!.marks)
        // The phone's answer moved the library on: VB Desk reads it again.
        waitFor("library follows") { a.library.rev == phone.rev }
        assertFalse("nothing left on disk", Files.exists(pending))
    }

    @Test fun `what the phone hasn't taken yet survives a quit, and goes when VB Desk opens it again`() {
        val a = started()
        pairNow(a)
        waitFor("queue") { a.ops != null }
        model.busy = true
        onMain { a.ops }!!.add(Ops.markAdd(mid, 2500))
        waitFor("tried") { model.bodies.isNotEmpty() }
        waitFor("waiting") { a.opsWaiting == 1 }
        assertTrue("kept sealed on disk", Files.exists(pending))
        a.quit()
        model.busy = false
        val applied = model.applied
        val b = started()
        waitFor("phone again") { b.phone != null && b.ops != null }
        waitFor("sent from disk") { model.applied == applied + 1 && b.opsWaiting == 0 }
        assertTrue(2500L in model.pub.videos[mid]!!.marks)
    }

    @Test fun `a new client for the same phone keeps the same queue`() {
        val a = started()
        val p = pairNow(a)
        waitFor("queue") { a.ops != null }
        val q = onMain { a.ops }
        val first = onMain { a.client }
        a.paired(p)
        waitFor("new client") { a.client !== first && a.client != null }
        assertSame(q, onMain { a.ops })
        q!!.add(Ops.markAdd(mid, 3500))
        waitFor("sent through the new client") { 3500L in model.pub.videos[mid]!!.marks && a.opsWaiting == 0 }
    }

    @Test fun `forgetting the phone wipes its queue, in memory and on disk`() {
        val a = started()
        pairNow(a)
        waitFor("queue") { a.ops != null }
        model.busy = true
        val q = onMain { a.ops }!!
        q.add(Ops.markAdd(mid, 4500))
        waitFor("on disk") { Files.exists(pending) }
        a.forget()
        waitFor("forgotten") { a.phone == null && a.ops == null }
        waitFor("file gone") { !Files.exists(pending) }
        assertEquals(0, q.waiting)
        assertEquals(0, onMain { a.opsWaiting })
        // Paired again: nothing old comes back.
        model.busy = false
        val applied = model.applied
        pairNow(a)
        waitFor("queue again") { a.ops != null }
        assertEquals(0, onMain { a.ops }!!.waiting)
        Thread.sleep(400)
        assertEquals(applied, model.applied)
    }

    @Test fun `the background follows the phone, and forgets its home with it`() {
        val homeNet = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24)
        val home = HomeNetwork(tmp.newFolder().toPath(), Sealer.Plain)
        val finder = Finder({ _, _ -> false }, { homeNet }, home, allowed = { true })
        val bg = Background(finder, autoPoll = false)
        val a = started()
        a.useBackground(bg)
        assertSame(bg, a.background)
        val p = pairNow(a)
        waitFor("open") { a.client != null }
        assertNull("not running yet", bg.mailbox)
        // VB Desk reached the phone here: this is its home now.
        bg.reached(p)
        assertTrue(finder.recorded(p))
        // The background talks to the phone through VB Desk's client.
        bg.tick()
        assertNotNull(bg.mailbox)
        a.forget()
        waitFor("forgotten") { a.phone == null }
        assertFalse("its home network went with it", finder.recorded(p))
        assertNull(bg.mailbox)
    }

    @Test fun `a new key wipes the queue, in memory and on disk, and the background lets the phone go`() {
        val homeNet = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24)
        val home = HomeNetwork(tmp.newFolder().toPath(), Sealer.Plain)
        val finder = Finder({ _, _ -> false }, { homeNet }, home, allowed = { true })
        val bg = Background(finder, autoPoll = false)
        val a = started()
        a.useBackground(bg)
        val p = pairNow(a)
        waitFor("queue") { a.ops != null && a.client != null }
        bg.reached(p)
        bg.tick()
        assertNotNull(bg.mailbox)
        model.busy = true
        val q = onMain { a.ops }!!
        q.add(Ops.markAdd(mid, 5500))
        waitFor("on disk") { Files.exists(pending) }
        val oldId = onMain { a.identity }!!
        a.newKey()
        waitFor("a new key") { a.identity != null && a.identity !== oldId }
        assertNull(onMain { a.ops })
        assertNull(onMain { a.phone })
        assertEquals(0, q.waiting)
        assertEquals(0, onMain { a.opsWaiting })
        assertFalse("file gone", Files.exists(pending))
        assertNull("the background has no phone", bg.mailbox)
        assertFalse("its home network went with it", finder.recorded(p))
        // The same phone paired again under the new key: nothing queued for the old pairing goes to it.
        model.busy = false
        val applied = model.applied
        pairNow(a)
        waitFor("queue again") { a.ops != null }
        assertEquals(0, onMain { a.ops }!!.waiting)
        Thread.sleep(400)
        assertEquals(applied, model.applied)
        assertFalse(5500L in model.pub.videos[mid]!!.marks)
    }
}
