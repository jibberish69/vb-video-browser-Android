package app.videobrowser.player

import app.videobrowser.player.desk.BodyRelay
import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.LongPolls
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 🖥 The four things a route can do through its [DeskCall] (docs/ROADMAP-5.md §1.1), each over
 * real TLS: answer before reading any body byte; hand a streamed body to another thread with
 * backpressure; park a long poll that holds no thread and that a second waiter releases; stream a
 * computed response that honours `Range` at the offsets it accepts and gives 416 otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskCallTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: DeskRig

    @After fun tearDown() { if (::rig.isInitialized) rig.stop() }

    private abstract class Route(override val feature: String, val prefix: String, override val bodyCap: Long = 0, val method: String = "POST") : DeskRoute {
        override val storeOnly = false
        override fun matches(method: String, path: String) = method == this.method && (path == prefix || path.startsWith("$prefix/"))
    }

    /* ---------- 1. headers first ---------- */

    @Test fun aRouteAnswersBeforeAnyBodyByteIsRead() {
        val read = AtomicLong(-1)
        val known = setOf("good")
        val put = object : Route("put", "/v1/put", bodyCap = 64L shl 20) {
            override fun handle(call: DeskCall): Boolean {
                val reqId = call.path.removePrefix("/v1/put/")
                if (reqId !in known) { read.set(call.bodyRead); call.notFound(); return false }
                call.body.readBytes()
                return call.send(204)
            }
        }
        rig = DeskRig(tmp.root, listOf(put))
        val c = rig.conn()
        // 32 MiB promised, not one byte sent: the answer comes all the same.
        c.head("POST", "/v1/put/unknown", mapOf("Content-Length" to "${32 shl 20}"))
        val a = c.response()
        assertEquals(404, a.code)
        assertEquals("not_found", a.json.getJSONObject("error").getString("code"))
        assertEquals(0L, read.get())
        assertTrue("closed without reading the body", c.closedByServer())
        // The same answer as an unknown route, byte for byte.
        val d = rig.conn()
        assertEquals(d.request("GET", "/v1/nothing").bytes, a.bytes)
        // A known one reads its body and the connection goes on.
        assertEquals(204, d.request("POST", "/v1/put/good", body = ByteArray(1000)).code)
        assertFalse(d.closedByServer())
    }

    /* ---------- 2. a streamed body handed to another thread ---------- */

    /** `/v1/put/{id}`: the body goes to the reader waiting on [relays] under that id. */
    private inner class Put : Route("put", "/v1/put", bodyCap = 64L shl 20) {
        val relays = ConcurrentHashMap<String, BodyRelay>()
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<BodyRelay.Outcome>()
        var stallMs = BodyRelay.STALL_MS
        var finishMs = BodyRelay.FINISH_MS
        override fun handle(call: DeskCall): Boolean {
            val relay = relays.remove(call.path.removePrefix("/v1/put/"))?.takeIf { it.open } ?: return call.notFound().let { false }
            val outcome = call.handOff(relay, takeMs = 3000, stallMs = stallMs, finishMs = finishMs)
            outcomes += outcome
            return when (outcome) {
                BodyRelay.Outcome.DONE -> call.send(204)
                BodyRelay.Outcome.GAVE_UP -> call.error(409, "conflict")
                BodyRelay.Outcome.GONE -> call.notFound()
            }
        }
    }

    private fun bigBody(n: Int) = ByteArray(n) { (it * 131 + (it shr 13)).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    @Test fun aStreamedBodyIsHandedToAReaderOnAnotherThreadWithBackpressure() {
        val put = Put()
        rig = DeskRig(tmp.root, listOf(put))
        val relay = BodyRelay().also { put.relays["r1"] = it }
        val n = 48 shl 20
        val body = bigBody(n)
        // The reader: takes the body, reads a little, then stops a while.
        val taken = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val readerThread = AtomicReference<String>()
        val digest = AtomicReference<ByteArray>()
        val reader = Thread({
            val s = relay.take(10_000)!!
            readerThread.set(Thread.currentThread().name)
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            val r = s.read(buf); md.update(buf, 0, r)
            taken.countDown()
            resume.await(30, TimeUnit.SECONDS)
            while (true) { val k = s.read(buf); if (k < 0) break; md.update(buf, 0, k) }
            digest.set(md.digest())
            relay.done()
        }, "the-reader").apply { start() }
        val c = rig.conn()
        val sent = AtomicLong()
        val sender = Thread {
            c.head("POST", "/v1/put/r1", mapOf("Content-Length" to "$n"))
            var at = 0
            while (at < n) { val k = minOf(256 * 1024, n - at); c.out.write(body, at, k); at += k; sent.set(at.toLong()) }
            c.out.flush()
        }.apply { start() }
        assertTrue(taken.await(20, TimeUnit.SECONDS))
        Thread.sleep(1500)
        // The reader isn't reading: the sender is held back well before the end (only the sockets' own buffers in between).
        val held = sent.get()
        assertTrue("sender held back at $held of $n", held < n - (8 shl 20))
        Thread.sleep(500)
        assertEquals("and stays held", held, sent.get())
        resume.countDown()
        sender.join(60_000)
        assertEquals(n.toLong(), sent.get())
        val a = c.response()
        assertEquals(204, a.code)
        reader.join(10_000)
        assertEquals("the-reader", readerThread.get())
        assertArrayEquals(sha(body), digest.get())
        assertEquals(listOf(BodyRelay.Outcome.DONE), put.outcomes)
        // Read whole: the connection goes on.
        assertFalse(c.closedByServer())
    }

    @Test fun aReaderThatGivesUpGets409AndTheRestIsNeverTakenForARequest() {
        val put = Put()
        rig = DeskRig(tmp.root, listOf(put))
        val relay = BodyRelay().also { put.relays["r2"] = it }
        val lateRead = AtomicReference<Result<Int>>()
        val reader = Thread {
            val s = relay.take(10_000)!!
            s.read(ByteArray(1000))
            relay.giveUp()
            // Given back: whatever the reader still holds can't read the connection any more.
            Thread.sleep(300)
            lateRead.set(runCatching { s.read(ByteArray(10)) })
        }.apply { start() }
        val c = rig.conn()
        c.head("POST", "/v1/put/r2", mapOf("Content-Length" to "100000"))
        c.out.write(ByteArray(100_000)); c.out.flush()
        val a = c.response()
        assertEquals(409, a.code)
        assertTrue(c.closedByServer())
        reader.join(10_000)
        assertTrue("a late read fails", lateRead.get()!!.isFailure)
        // Used once: the same id again is unknown.
        val d = rig.conn()
        assertEquals(404, d.request("POST", "/v1/put/r2", body = ByteArray(10)).code)
    }

    @Test fun noReaderOrAStalledOneNeverHoldsTheSenderForever() {
        val put = Put()
        rig = DeskRig(tmp.root, listOf(put))
        // A reader that stopped waiting before the body came.
        val gone = BodyRelay().also { put.relays["r3"] = it }
        assertNull(gone.take(10))
        val c = rig.conn()
        assertEquals(404, c.request("POST", "/v1/put/r3", body = ByteArray(10)).code)
        // A reader that takes the body and then neither reads nor answers.
        put.stallMs = 500
        val stalled = BodyRelay().also { put.relays["r4"] = it }
        Thread { assertNotNull(stalled.take(10_000)) }.start()
        val d = rig.conn()
        d.head("POST", "/v1/put/r4", mapOf("Content-Length" to "50000"))
        d.out.write(ByteArray(50_000)); d.out.flush()
        val a = d.response()
        assertEquals(409, a.code)
        assertEquals("""{"error":{"code":"conflict","message":"Changed on the phone"}}""", String(a.body))
        assertEquals(listOf(BodyRelay.Outcome.GAVE_UP), put.outcomes)
        // A reader that answers after the sender was told it failed learns its success didn't count.
        assertFalse(stalled.done())
    }

    @Test fun aReaderStillFinishingAfterTheWholeBodyIsNotAStall() {
        val put = Put().apply { stallMs = 500 }
        rig = DeskRig(tmp.root, listOf(put))
        val relay = BodyRelay().also { put.relays["r5"] = it }
        val n = 300_000
        val body = bigBody(n)
        val counted = AtomicReference<Boolean>()
        val got = AtomicReference<ByteArray>()
        val reader = Thread {
            val s = relay.take(10_000)!!
            got.set(s.readBytes())
            // Decrypting and writing it: far longer than a stall, and the body is all here.
            Thread.sleep(1500)
            counted.set(relay.done())
        }.apply { start() }
        val c = rig.conn()
        val a = c.request("POST", "/v1/put/r5", body = body)
        reader.join(10_000)
        assertEquals(204, a.code)
        assertEquals(true, counted.get())
        assertArrayEquals(body, got.get())
        assertEquals(listOf(BodyRelay.Outcome.DONE), put.outcomes)
        assertFalse(c.closedByServer())
    }

    @Test fun aReaderThatReadsEverythingButNeverAnswersIsLetGoInTheEnd() {
        assertTrue("finishing may take far longer than a stall", BodyRelay.FINISH_MS >= 10 * BodyRelay.STALL_MS)
        val put = Put().apply { stallMs = 200; finishMs = 800 }
        rig = DeskRig(tmp.root, listOf(put))
        val relay = BodyRelay().also { put.relays["r6"] = it }
        Thread { relay.take(10_000)!!.readBytes() }.start()
        val c = rig.conn()
        val t0 = System.nanoTime()
        val a = c.request("POST", "/v1/put/r6", body = ByteArray(20_000))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(409, a.code)
        assertTrue("let go by the finish limit, not the stall one: $ms ms", ms >= 700)
        assertFalse("too late to count", relay.done())
    }

    /* ---------- 3. long polls ---------- */

    /** `/v1/events?after=n`: answers with what's after `after`, else waits for it. */
    private inner class Events(val maxMs: Long = DeskCall.LONG_POLL_MS) : Route("events", "/v1/events", method = "GET") {
        val polls = LongPolls()
        val queue = java.util.concurrent.CopyOnWriteArrayList<String>()
        val releases = java.util.concurrent.CopyOnWriteArrayList<LongPolls.Release>()
        val inHandle = AtomicInteger()
        fun answer(call: DeskCall, after: Int): Boolean =
            call.json(200, JSONObject().put("events", org.json.JSONArray(queue.drop(after))).put("next", queue.size))
        override fun handle(call: DeskCall): Boolean {
            inHandle.incrementAndGet()
            try {
                val after = call.query?.get("after")?.toIntOrNull() ?: return call.error(400, "bad_request")
                if (queue.size > after) return answer(call, after)
                return polls.park(call, call.device.id + (call.query?.get("k") ?: ""), maxMs) { why ->
                    releases += why
                    when {
                        why == LongPolls.Release.WOKEN && queue.size <= after -> false
                        why == LongPolls.Release.WOKEN -> answer(call, after)
                        // Released (a newer wait, or time is up): an empty answer.
                        else -> call.json(200, JSONObject().put("events", org.json.JSONArray()).put("next", after))
                    }
                }
            } finally { inHandle.decrementAndGet() }
        }
        fun add(e: String) { queue += e; polls.wakeAll() }
    }

    private fun events(r: DeskRig.Response) = r.json.getJSONArray("events").let { a -> List(a.length()) { a.getString(it) } }

    @Test fun aLongPollIsReleasedByASecondWaiterWithAnEmptyAnswer() {
        assertEquals(25_000L, DeskCall.LONG_POLL_MS)
        val ev = Events()
        rig = DeskRig(tmp.root, listOf(ev))
        val first = rig.conn()
        val t0 = System.nanoTime()
        first.head("GET", "/v1/events?after=0")
        waitFor { ev.polls.isWaiting(rig.device().id) }
        val second = rig.conn()
        second.head("GET", "/v1/events?after=0")
        val a = first.response()
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(200, a.code)
        assertEquals(emptyList<String>(), events(a))
        assertTrue("released at once, not after 25 s: $tookMs ms", tookMs < 10_000)
        assertEquals(listOf(LongPolls.Release.REPLACED), ev.releases.toList())
        // The second waits on, and gets what comes.
        Thread.sleep(300)
        ev.add("backup.due")
        val b = second.response()
        assertEquals(listOf("backup.due"), events(b))
        assertEquals(listOf(LongPolls.Release.REPLACED, LongPolls.Release.WOKEN), ev.releases.toList())
        // Both connections go on after their parked answers.
        assertEquals(listOf("backup.due"), events(first.request("GET", "/v1/events?after=0")))
        assertEquals(200, second.request("GET", "/v1/hello").code)
    }

    @Test fun aWakeWithNothingNewKeepsWaitingAndTheTimeEndsIt() {
        val ev = Events(maxMs = 1200)
        rig = DeskRig(tmp.root, listOf(ev))
        val c = rig.conn()
        val t0 = System.nanoTime()
        c.head("GET", "/v1/events?after=0")
        waitFor { ev.polls.isWaiting(rig.device().id) }
        ev.polls.wakeAll() // nothing new: still waiting
        Thread.sleep(200)
        assertTrue(ev.polls.isWaiting(rig.device().id))
        val a = c.response()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(emptyList<String>(), events(a))
        assertTrue("ended by its time: $ms ms", ms in 1000..8000)
        assertEquals(listOf(LongPolls.Release.WOKEN, LongPolls.Release.TIMEOUT), ev.releases.toList())
        assertFalse(ev.polls.isWaiting(rig.device().id))
        assertEquals(200, c.request("GET", "/v1/hello").code)
    }

    @Test fun parkedCallsHoldNoThread() {
        val ev = Events()
        rig = DeskRig(tmp.root, listOf(ev))
        val conns = (1..6).map { i -> rig.conn().also { it.head("GET", "/v1/events?after=0&k=$i") } }
        waitFor { ev.polls.size == 6 }
        Thread.sleep(300)
        assertEquals("no thread is inside a route", 0, ev.inHandle.get())
        // No server thread is busy with a request: all of them are idle in the pool.
        val busy = Thread.getAllStackTraces().filter { (t, stack) ->
            t.name.startsWith("vb-desk") && stack.any { it.className.startsWith("app.videobrowser.player.desk.DeskServer") && it.methodName == "requests" }
        }
        assertEquals("threads in a request: ${busy.keys.map { it.name }}", 0, busy.size)
        ev.add("x")
        conns.forEach { assertEquals(listOf("x"), events(it.response())) }
    }

    @Test fun aParkedCallWhoseServerStopsIsDroppedQuietly() {
        val ev = Events()
        rig = DeskRig(tmp.root, listOf(ev))
        val c = rig.conn()
        c.head("GET", "/v1/events?after=0")
        waitFor { ev.polls.isWaiting(rig.device().id) }
        rig.stop()
        assertTrue("its connection closed", runCatching { c.response() }.isFailure)
        assertFalse(ev.polls.isWaiting(rig.device().id))
        ev.add("late")
        Thread.sleep(200)
        assertTrue("nothing answered a dead call", ev.releases.isEmpty())
    }

    @Test fun aCallParkingWhileItsConnectionClosesIsDeadAtOnce() {
        // A connection being closed (its PC forgotten) while its call parks: the call dies,
        // whichever comes first, so it never shows its device as waiting (online).
        val parkNow = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val inRoute = CountDownLatch(1)
        val polls = LongPolls()
        val route = object : Route("events", "/v1/events", method = "GET") {
            override fun handle(call: DeskCall): Boolean {
                inRoute.countDown()
                parkNow.await(10, TimeUnit.SECONDS)
                return polls.park(call, call.device.id) { call.json(200, JSONObject()) }.also { parked.countDown() }
            }
        }
        rig = DeskRig(tmp.root, listOf(route))
        val c = rig.conn()
        val id = rig.device().id
        val port = c.socket.localPort
        rig.server.closing = { s ->
            // Half way through closing this connection, the call parks.
            if (s.port == port) { parkNow.countDown(); parked.await(10, TimeUnit.SECONDS) }
        }
        c.head("GET", "/v1/events")
        assertTrue(inRoute.await(10, TimeUnit.SECONDS))
        val forget = Thread { rig.pairing.forget(id) }.apply { start() }
        forget.join(15_000)
        assertEquals(0L, parked.count)
        assertFalse("the parked call of a closed connection isn't waiting", polls.isWaiting(id))
        assertTrue(runCatching { c.response() }.isFailure)
    }

    private fun waitFor(ms: Long = 10_000, what: () -> Boolean) {
        val until = System.nanoTime() + ms * 1_000_000
        while (!what()) { assertTrue("timed out", System.nanoTime() < until); Thread.sleep(20) }
    }

    /* ---------- errors and small bodies ---------- */

    @Test fun everyErrorOfTheRoadmapHasItsFixedMessageAndStatus() {
        val spec = mapOf(
            "conflict" to "Changed on the phone", "op_failed" to "Not applied", "no_vault_key" to "No vault key",
            "not_store" to "Not the store PC", "phone_full" to "Not enough space",
        )
        spec.forEach { (code, message) -> assertEquals(code, message, app.videobrowser.player.desk.DeskServer.message(code)) }
        for (status in listOf(409, 422, 507)) assertNotEquals("$status", "Error", app.videobrowser.player.desk.DeskServer.reason(status))
        assertEquals("Insufficient Storage", app.videobrowser.player.desk.DeskServer.reason(507))
        // An error nobody gave a message is a bug, not an answer saying "Error".
        assertTrue(runCatching { app.videobrowser.player.desk.DeskServer.message("made_up") }.isFailure)
        val route = object : Route("ops", "/v1/ops") {
            override fun handle(call: DeskCall): Boolean = when (call.path) {
                "/v1/ops/full" -> call.error(507, "phone_full")
                "/v1/ops/bad" -> call.error(422, "op_failed")
                else -> call.error(409, "conflict")
            }
        }
        rig = DeskRig(tmp.root, listOf(route))
        val c = rig.conn()
        val a = c.request("POST", "/v1/ops", body = ByteArray(0))
        assertEquals(409, a.code)
        assertEquals("""{"error":{"code":"conflict","message":"Changed on the phone"}}""", String(a.body))
        val b = c.request("POST", "/v1/ops/full", body = ByteArray(0))
        assertEquals(507, b.code)
        assertEquals("""{"error":{"code":"phone_full","message":"Not enough space"}}""", String(b.body))
        assertEquals("""{"error":{"code":"op_failed","message":"Not applied"}}""", String(c.request("POST", "/v1/ops/bad", body = ByteArray(0)).body))
    }

    @Test fun readBodyIsForBodiesOfFourKiBAtMost() {
        assertEquals(4096L, DeskCall.SMALL_BODY)
        val results = java.util.concurrent.CopyOnWriteArrayList<Result<ByteArray?>>()
        // A route whose cap is over 4 KiB may not read its body into one array.
        val route = object : Route("jobs", "/v1/jobs", bodyCap = 16L * 1024) {
            override fun handle(call: DeskCall): Boolean {
                results += runCatching { call.readBody() }
                return call.send(204)
            }
        }
        rig = DeskRig(tmp.root, listOf(route))
        val c = rig.conn()
        val small = ByteArray(4096) { it.toByte() }
        assertEquals(204, c.request("POST", "/v1/jobs", body = small).code)
        assertArrayEquals(small, results[0].getOrNull())
        assertEquals(204, c.request("POST", "/v1/jobs", body = ByteArray(4097)).code)
        assertTrue("over 4 KiB is refused", results[1].isFailure)
        // It was left unread: the connection closes.
        assertTrue(c.closedByServer())
    }

    /* ---------- 4. computed responses honouring Range ---------- */

    /** 100,000 bytes made as they're sent; it can start only on a 1,000-byte boundary. */
    private val made = ByteArray(100_000) { (it * 7 + (it / 1000)).toByte() }

    private inner class Sealed(val cut: Long = -1) : Route("sealed", "/v1/sealed", method = "GET") {
        val opened = java.util.concurrent.CopyOnWriteArrayList<Long>()
        override fun matches(method: String, path: String) = (method == "GET" || method == "HEAD") && path == prefix
        override fun handle(call: DeskCall): Boolean = call.serveComputed(object : DeskCall.Computed {
            override val size = made.size.toLong()
            override fun accepts(from: Long) = from % 1000 == 0L
            override fun open(from: Long): InputStream {
                opened += from
                val end = if (cut >= 0) cut.toInt() else made.size
                return ByteArrayInputStream(made, from.toInt(), end - from.toInt())
            }
        }, "application/octet-stream")
    }

    @Test fun aComputedResponseHonoursRangeAtTheOffsetsItAccepts() {
        val s = Sealed()
        rig = DeskRig(tmp.root, listOf(s))
        val c = rig.conn()
        val whole = c.request("GET", "/v1/sealed")
        assertEquals(200, whole.code); assertArrayEquals(made, whole.body)
        assertEquals("bytes", whole.headers["accept-ranges"]); assertEquals("no-store", whole.headers["cache-control"])
        val part = c.request("GET", "/v1/sealed", mapOf("Range" to "bytes=2000-2999"))
        assertEquals(206, part.code); assertArrayEquals(made.copyOfRange(2000, 3000), part.body)
        assertEquals("bytes 2000-2999/100000", part.headers["content-range"])
        val open = c.request("GET", "/v1/sealed", mapOf("Range" to "bytes=99000-"))
        assertEquals(206, open.code); assertArrayEquals(made.copyOfRange(99000, 100000), open.body)
        val suffix = c.request("GET", "/v1/sealed", mapOf("Range" to "bytes=-5000"))
        assertEquals(206, suffix.code); assertArrayEquals(made.copyOfRange(95000, 100000), suffix.body)
        // An offset it doesn't take, or past the end, or nonsense: 416, and nothing made.
        val before = s.opened.size
        for (bad in listOf("bytes=2500-2999", "bytes=100000-", "bytes=-1", "bytes=x-y")) {
            val r = c.request("GET", "/v1/sealed", mapOf("Range" to bad))
            assertEquals(bad, 416, r.code)
            assertEquals(bad, "bytes */100000", r.headers["content-range"])
            assertEquals("0", r.headers["content-length"])
            assertEquals("no-store", r.headers["cache-control"])
        }
        assertEquals(before, s.opened.size)
        val head = c.request("HEAD", "/v1/sealed", mapOf("Range" to "bytes=1000-"))
        assertEquals(206, head.code); assertEquals("99000", head.headers["content-length"]); assertEquals(0, head.body.size)
        assertEquals("HEAD makes nothing", before, s.opened.size)
        assertEquals(listOf(0L, 2000L, 99000L, 95000L), s.opened.toList())
        assertFalse(c.closedByServer())
    }

    @Test fun aComputedResponseThatEndsEarlyClosesTheConnection() {
        rig = DeskRig(tmp.root, listOf(Sealed(cut = 40_000)))
        val c = rig.conn()
        val r = c.request("GET", "/v1/sealed")
        assertEquals(200, r.code)
        assertEquals(40_000, r.body.size)
        assertTrue(c.closedByServer())
    }
}
