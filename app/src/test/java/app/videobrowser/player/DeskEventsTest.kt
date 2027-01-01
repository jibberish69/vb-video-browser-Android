package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.EndReason
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

/** 📬 The mailbox, `GET /v1/events` (docs/ROADMAP-5.md §1.3), over real TLS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskEventsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: DeskRig
    private val now = AtomicLong(1_000_000)
    private val events = DeskEvents(clock = { now.get() }, wall = { 1765800000000L }).apply { waitMs = 800 }

    @After fun tearDown() { if (::rig.isInitialized) rig.stop() }

    private fun start(): DeskRig = DeskRig(tmp.root, listOf(events)).also { rig = it; events.attach(it.scopes); it.conn() }
    private fun body(vararg kv: Pair<String, Any>) = JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }
    private fun seqs(r: DeskRig.Response) = r.json.getJSONArray("events").let { a -> List(a.length()) { a.getJSONObject(it).getLong("seq") } }
    private fun types(r: DeskRig.Response) = r.json.getJSONArray("events").let { a -> List(a.length()) { a.getJSONObject(it).getString("type") } }

    @Test fun itIsAFeatureTheStoreWindowServes() {
        assertEquals("events", events.feature)
        assertEquals(0L, events.bodyCap)
        assertTrue(events.storeOnly)
        assertEquals(11, events.run.length)
        assertNotEquals(events.run, DeskEvents().run)
    }

    @Test fun anEventWaitingIsAnsweredAtOnceAndANewOneEndsAWait() {
        start()
        val c = rig.conn()
        val d = rig.device()
        assertEquals(1L, events.post(d, "backup.due", body("setId" to "T0pX", "keep" to 7), DeskEvents.Kind.PUBLIC))
        val t0 = System.nanoTime()
        val a = c.request("GET", "/v1/events")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 600)
        assertEquals(events.run, a.json.getString("run"))
        assertEquals(listOf(1L), seqs(a))
        assertEquals(1L, a.json.getLong("next"))
        val e = a.json.getJSONArray("events").getJSONObject(0)
        assertEquals("""{"seq":1,"type":"backup.due","at":1765800000000,"body":{"setId":"T0pX","keep":7}}""", e.toString())
        // Nothing after 1: it waits, and a new event ends the wait.
        c.head("GET", "/v1/events?run=${events.run}&after=1")
        Thread.sleep(200)
        val t1 = System.nanoTime()
        events.post(d, "fetch", body("reqId" to "r", "fileId" to "0".repeat(32), "start" to 0, "end" to 9, "store" to "backup"), DeskEvents.Kind.SEALED)
        val b = c.response()
        assertTrue((System.nanoTime() - t1) / 1_000_000 < 600)
        assertEquals(listOf(2L), seqs(b))
    }

    @Test fun aWaitWithNothingEndsAfterItsTimeWithNoEvents() {
        start()
        val c = rig.conn()
        val t0 = System.nanoTime()
        val a = c.request("GET", "/v1/events?run=${events.run}&after=0")
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited $ms ms", ms in 700..5000)
        assertEquals(emptyList<Long>(), seqs(a))
        assertEquals(0L, a.json.getLong("next"))
        assertEquals(25_000L, DeskEvents().waitMs)
    }

    @Test fun anotherRunOrNoneGetsEverythingAndAfterDropsWhatWasHandled() {
        start()
        val c = rig.conn()
        val d = rig.device()
        repeat(3) { events.post(d, "backup.list", body(), DeskEvents.Kind.PUBLIC) }
        assertEquals(listOf(1L, 2L, 3L), seqs(c.request("GET", "/v1/events?run=AAAAAAAAAAA&after=2")))
        assertEquals(listOf(1L, 2L, 3L), seqs(c.request("GET", "/v1/events")))
        // The same run: what's up to `after` was handled, and goes.
        assertEquals(listOf(3L), seqs(c.request("GET", "/v1/events?run=${events.run}&after=2")))
        assertEquals(1, events.queued(d.id))
        assertEquals(listOf(3L), seqs(c.request("GET", "/v1/events")))
        // Bad numbers.
        for (q in listOf("after=-1", "after=x", "after=1.5", "after=+3")) assertEquals(q, 400, c.request("GET", "/v1/events?run=${events.run}&$q").code)
        assertEquals(400, c.request("GET", "/v1/events?run=a&run=b").code)
    }

    @Test fun eachDeviceHasItsOwnNumbers() {
        start()
        val pc = rig.conn(); val tv = rig.conn(rig.tv)
        repeat(5) { events.post(rig.device(), "backup.list", body(), DeskEvents.Kind.PUBLIC) }
        events.post(rig.device(rig.tv), "remote.play", body(), DeskEvents.Kind.PUBLIC)
        assertEquals(listOf(1L), seqs(tv.request("GET", "/v1/events")))
        assertEquals(5, seqs(pc.request("GET", "/v1/events")).size)
    }

    @Test fun atMost256AndTheOldestThatIsntStickyGoesFirst() {
        start()
        val d = rig.device()
        events.post(d, "store.delete", body("store" to "offload", "fileId" to "1".repeat(32)), DeskEvents.Kind.SEALED, sticky = true)
        for (i in 1..300) events.post(d, "backup.list", body("i" to i), DeskEvents.Kind.PUBLIC)
        assertEquals(256, events.queued(d.id))
        val a = rig.conn().request("GET", "/v1/events")
        assertEquals("store.delete", types(a).first())
        assertEquals(46L, a.json.getJSONArray("events").getJSONObject(1).getJSONObject("body").getLong("i"))
        assertEquals(301L, a.json.getLong("next"))
        // A queue full of sticky events takes no more.
        val tv = rig.device(rig.tv.also { rig.conn(it) })
        repeat(256) { events.post(tv, "store.delete", body("fileId" to "%032x".format(it)), DeskEvents.Kind.SEALED, sticky = true) }
        assertEquals(-1L, events.post(tv, "backup.list", body(), DeskEvents.Kind.PUBLIC))
    }

    @Test fun eventsRunOutButStickyOnesStay() {
        start()
        val d = rig.device()
        events.post(d, "fetch", body("reqId" to "a"), DeskEvents.Kind.SEALED)
        events.post(d, "embed.text", body("t" to 1), DeskEvents.Kind.PUBLIC)
        events.post(d, "store.delete", body("fileId" to "2".repeat(32)), DeskEvents.Kind.SEALED, sticky = true)
        events.post(d, "job.update", body(), DeskEvents.Kind.PUBLIC, lifetimeMs = 5000)
        assertEquals(4, events.queued(d.id))
        now.addAndGet(4_999)
        assertEquals(4, events.queued(d.id))
        now.addAndGet(5_001) // the 5 s one and embed.text (10 s) are gone
        assertEquals(2, events.queued(d.id))
        now.addAndGet(50_000) // fetch: 60 s
        assertEquals(listOf("store.delete"), types(rig.conn().request("GET", "/v1/events")))
        now.addAndGet(100L * 24 * 3600 * 1000)
        assertEquals(1, events.queued(d.id))
        // A key replaces what's still queued under it.
        events.post(d, "backup.due", body("setId" to "1"), DeskEvents.Kind.PUBLIC, key = "due")
        events.post(d, "backup.due", body("setId" to "2"), DeskEvents.Kind.PUBLIC, key = "due")
        assertEquals(2, events.queued(d.id))
        events.cancel(d.id, "due")
        assertEquals(1, events.queued(d.id))
        assertEquals(60_000L, DeskEvents.lifetimeOf("fetch")); assertEquals(60_000L, DeskEvents.lifetimeOf("verify"))
        assertEquals(30_000L, DeskEvents.lifetimeOf("remote.ctl")); assertEquals(120_000L, DeskEvents.lifetimeOf("anything"))
    }

    @Test fun aSecondWaiterReleasesTheFirstWithNothing() {
        events.waitMs = 20_000
        start()
        val first = rig.conn(); val second = rig.conn()
        val t0 = System.nanoTime()
        first.head("GET", "/v1/events?run=${events.run}&after=0")
        Thread.sleep(300)
        second.head("GET", "/v1/events?run=${events.run}&after=0")
        val a = first.response()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5000)
        assertEquals(emptyList<Long>(), seqs(a))
        events.post(rig.device(), "backup.list", body(), DeskEvents.Kind.PUBLIC)
        assertEquals(listOf(1L), seqs(second.response()))
    }

    private fun privateBody() = body("jobId" to "j1")

    @Test fun privateEventsAreQueuedOnlyUnderRealAndGoWithEveryScopeEnd() {
        start()
        rig.conn()
        val d = rig.device()
        // NONE, PENDING, DECOY: never.
        assertEquals(-1L, events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE))
        rig.scopes.begin(d.fp, d.id, PinKind.REAL)
        assertEquals(-1L, events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE))
        rig.scopes.end(d.fp, EndReason.DENIED)
        TransferPc.openScope(rig, PinKind.DECOY)
        assertEquals(-1L, events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE))
        rig.scopes.end(d.fp, EndReason.CLIENT)
        for (why in EndReason.values()) {
            TransferPc.openScope(rig, PinKind.REAL)
            events.post(d, "backup.list", body(), DeskEvents.Kind.PUBLIC)
            assertTrue(events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE) > 0)
            assertEquals(2, events.queued(d.id))
            rig.scopes.end(d.fp, why)
            assertEquals("$why", 1, events.queued(d.id))
            assertFalse(types(rig.conn().request("GET", "/v1/events")).contains("job.update"))
            events.cancel(d.id) { _, _ -> true }
        }
        // All at once (the server stopping, the phone's lock).
        TransferPc.openScope(rig, PinKind.REAL)
        events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE)
        rig.scopes.endAll(EndReason.PHONE_LOCK)
        assertEquals(0, events.queued(d.id))
    }

    @Test fun aPrivateEventOfAnEndedScopeIsNeverAnswered() {
        start()
        rig.conn()
        val d = rig.device()
        TransferPc.openScope(rig, PinKind.REAL)
        events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE)
        // Not told (another server's scopes): the next answer still leaves it out, as its epoch is gone.
        rig.scopes.listeners.clear()
        rig.scopes.end(d.fp, EndReason.IDLE)
        TransferPc.openScope(rig, PinKind.REAL)
        assertEquals(emptyList<String>(), types(rig.conn().request("GET", "/v1/events")))
    }

    @Test fun sealedEventsNeedNoScopeAndCarryNoMidOrName() {
        start()
        rig.conn()
        val d = rig.device()
        assertTrue(events.post(d, "verify", body("reqId" to "r", "fileId" to "3".repeat(32), "store" to "backup", "nonce" to "n", "ranges" to org.json.JSONArray()), DeskEvents.Kind.SEALED) > 0)
        for (bad in listOf("mid", "name", "title", "path")) {
            assertTrue(bad, runCatching { events.post(d, "fetch", body(bad to "x"), DeskEvents.Kind.SEALED) }.isFailure)
        }
        assertEquals(listOf("verify"), types(rig.conn().request("GET", "/v1/events")))
    }

    @Test fun decoyAndNoneGetTheSameBytesAsRealWithNothingPrivate() {
        start()
        val c = rig.conn()
        val d = rig.device()
        events.post(d, "backup.due", body("setId" to "S", "keep" to 3), DeskEvents.Kind.PUBLIC)
        events.post(d, "fetch", body("reqId" to "q", "fileId" to "4".repeat(32), "start" to 0, "end" to 99, "store" to "offload"), DeskEvents.Kind.SEALED)
        val none = c.request("GET", "/v1/events").bytes
        TransferPc.openScope(rig, PinKind.DECOY)
        // The decoy area has nothing to send: whatever is tried isn't queued.
        events.post(d, "job.update", privateBody(), DeskEvents.Kind.PRIVATE)
        val decoy = c.request("GET", "/v1/events").bytes
        rig.scopes.end(d.fp, EndReason.CLIENT)
        TransferPc.openScope(rig, PinKind.REAL)
        val real = c.request("GET", "/v1/events").bytes
        assertEquals(real, none)
        assertEquals(real, decoy)
    }

    @Test fun theMailboxNeverTouchesAScope() {
        start()
        val c = rig.conn()
        val d = rig.device()
        TransferPc.openScope(rig, PinKind.REAL)
        val before = rig.scopes.scope(d.fp, d.id)!!.lastUsed
        Thread.sleep(50)
        events.post(d, "backup.list", body(), DeskEvents.Kind.PUBLIC)
        c.request("GET", "/v1/events")
        assertEquals(before, rig.scopes.scope(d.fp, d.id)!!.lastUsed)
    }

    @Test fun aDeviceIsOnlineWhileItWaitsAndFor30sAfter() {
        start()
        val c = rig.conn()
        val d = rig.device()
        assertFalse(events.online(d.id))
        c.head("GET", "/v1/events?run=${events.run}&after=0")
        Thread.sleep(300)
        assertTrue(events.online(d.id))
        c.response()
        assertTrue(events.online(d.id))
        now.addAndGet(29_000)
        assertTrue(events.online(d.id))
        now.addAndGet(2_000)
        assertFalse(events.online(d.id))
        assertFalse(events.online(rig.device(rig.tv.also { rig.conn(it) }).id))
        events.forget(d.id)
        assertFalse(events.online(d.id))
    }
}
