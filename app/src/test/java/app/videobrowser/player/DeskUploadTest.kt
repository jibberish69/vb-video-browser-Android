package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.desk.EndReason
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 📥 Bytes from the PC to the phone, `POST /v1/put/{reqId}` (docs/ROADMAP-5.md §1.4), over real TLS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskUploadTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: DeskRig
    private val now = AtomicLong(5_000_000)
    private val events = DeskEvents(clock = { now.get() }).apply { waitMs = 1000 }
    private val upload = DeskUpload(events, clock = { now.get() })
    private val file = "ab".repeat(16)

    @After fun tearDown() { if (::rig.isInitialized) rig.stop() }

    private fun start(): DeskRig = DeskRig(tmp.root, listOf(events, upload)).also { rig = it; events.attach(it.scopes); it.conn(); it.conn(it.tv) }
    private fun bytes(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    /** A reader for [f] on its own thread: what it read, and whether that counted. */
    private fun reader(f: DeskUpload.Fetch, ms: Long = 10_000): Pair<Thread, AtomicReference<ByteArray?>> {
        val got = AtomicReference<ByteArray?>()
        val t = Thread { val s = f.take(ms); if (s != null) { got.set(s.readBytes()); f.done() } }.apply { start() }
        return t to got
    }

    @Test fun itIsAFeatureWithAStreamedEightMiBCap() {
        assertEquals("put", upload.feature)
        assertEquals(8L shl 20, upload.bodyCap)
        assertTrue(upload.storeOnly)
    }

    @Test fun aFetchQueuesItsEventAndThePcsBodyReachesTheReader() {
        start()
        val pc = TransferPc(rig)
        val f = upload.fetch(rig.device(), file, 0, 999, "backup", DeskEvents.Kind.SEALED)!!
        val ev = pc.next("fetch")
        assertEquals(setOf("reqId", "fileId", "start", "end", "store"), ev.keySet())
        assertEquals(f.reqId, ev.getString("reqId")); assertEquals(22, f.reqId.length)
        assertEquals(file, ev.getString("fileId")); assertEquals(0L, ev.getLong("start")); assertEquals(999L, ev.getLong("end")); assertEquals("backup", ev.getString("store"))
        val (t, got) = reader(f)
        val body = bytes(1000)
        val a = pc.put(f.reqId, body, 734003200)
        t.join(10_000)
        assertEquals(204, a.code)
        assertArrayEquals(body, got.get())
        assertEquals(734003200L, f.total)
        assertEquals(1000L, f.length)
        // Once only.
        assertEquals(404, pc.put(f.reqId, body, 734003200).code)
        assertEquals(0, upload.waiting)
    }

    @Test fun aBadReqIdIsAnsweredBeforeAnyBodyByteAndClosed() {
        start()
        val c = rig.conn()
        // 8 MiB promised, nothing sent: the answer comes all the same.
        c.head("POST", "/v1/put/nothing-like-it", mapOf("Content-Length" to "${8 shl 20}", "X-VB-Total" to "${8 shl 20}"))
        val a = c.response()
        assertEquals(404, a.code)
        assertTrue(c.closedByServer())
        // Byte for byte an unknown route's answer.
        assertEquals(rig.conn().request("GET", "/v1/nothing").bytes, a.bytes)
        // Over the cap too: an unknown id is 404, not 413.
        val d = rig.conn()
        d.head("POST", "/v1/put/nothing", mapOf("Content-Length" to "${64 shl 20}"))
        assertEquals(404, d.response().code)
        assertTrue(d.closedByServer())
        // A good id over the cap: 413, closed, and the fetch fails.
        val f = upload.fetch(rig.device(), file, 0, 99, "offload", DeskEvents.Kind.SEALED)!!
        val e = rig.conn()
        e.head("POST", "/v1/put/${f.reqId}", mapOf("Content-Length" to "${9 shl 20}", "X-VB-Total" to "100"))
        assertEquals(413, e.response().code)
        assertTrue(e.closedByServer())
        assertEquals("bad", f.failure)
        assertNull(f.take(100))
    }

    @Test fun anotherDevicesPutIsUnknownAndLeavesTheFetchAlone() {
        start()
        val f = upload.fetch(rig.device(), file, 0, 9, "backup", DeskEvents.Kind.SEALED)!!
        val tv = TransferPc(rig, rig.tv)
        assertEquals(404, tv.put(f.reqId, bytes(10), 10).code)
        assertTrue(tv.events().isEmpty())
        val (t, got) = reader(f)
        assertEquals(204, TransferPc(rig).put(f.reqId, bytes(10), 10).code)
        t.join(10_000)
        assertArrayEquals(bytes(10), got.get())
    }

    @Test fun aReqIdRunsOutAfter60sAndItsEventToo() {
        start()
        val f = upload.fetch(rig.device(), file, 0, 9, "backup", DeskEvents.Kind.SEALED)!!
        assertEquals(1, events.queued(rig.device().id))
        now.addAndGet(60_000)
        assertEquals(0, events.queued(rig.device().id))
        assertEquals(404, TransferPc(rig).put(f.reqId, bytes(10), 10).code)
        assertEquals("expired", f.failure)
        assertNull(f.take(100))
    }

    @Test fun aBodyMustBeWhatWasAskedOrEndExactlyAtTheFilesEnd() {
        start()
        val pc = TransferPc(rig)
        fun tryPut(start: Long, end: Long, n: Int, total: Long): Pair<Int, DeskUpload.Fetch> {
            val f = upload.fetch(rig.device(), file, start, end, "backup", DeskEvents.Kind.SEALED)!!
            val (t, _) = reader(f, 3000)
            val code = pc.put(f.reqId, bytes(n), total).code
            t.join(10_000)
            return code to f
        }
        assertEquals(204, tryPut(0, 999, 1000, 5000).first)
        // Shorter, and the file ends there: fine.
        assertEquals(204, tryPut(4500, 5499, 500, 5000).first)
        assertEquals(204, tryPut(0, 999, 500, 500).first)
        // Longer: 413. Shorter without the file ending there: 400. A total before the end: 400.
        val (long, lf) = tryPut(0, 999, 1001, 5000)
        assertEquals(413, long); assertEquals("bad", lf.failure)
        assertEquals(400, tryPut(0, 999, 500, 5000).first)
        assertEquals(400, tryPut(4500, 5499, 400, 5000).first)
        assertEquals(400, tryPut(0, 999, 1000, 999).first)
        // No total, or nonsense: 400.
        val f = upload.fetch(rig.device(), file, 0, 9, "backup", DeskEvents.Kind.SEALED)!!
        assertEquals(400, rig.conn().request("POST", "/v1/put/${f.reqId}", mapOf("X-VB-Total" to "-5"), bytes(10)).code)
        val g = upload.fetch(rig.device(), file, 0, 9, "backup", DeskEvents.Kind.SEALED)!!
        assertEquals(400, rig.conn().request("POST", "/v1/put/${g.reqId}", body = bytes(10)).code)
        assertTrue(runCatching { upload.fetch(rig.device(), file, 0, (8L shl 20), "backup", DeskEvents.Kind.SEALED) }.isFailure)
    }

    @Test fun aPcThatCantSendSaysWhyWithNoBody() {
        start()
        val pc = TransferPc(rig)
        for (why in listOf("missing", "io")) {
            val f = upload.fetch(rig.device(), file, 0, 9, "offload", DeskEvents.Kind.SEALED)!!
            assertEquals(204, pc.put(f.reqId, ByteArray(0), 0, mapOf("X-VB-Error" to why)).code)
            assertNull(f.take(1000))
            assertEquals(why, f.failure)
        }
        // With a body it's not that.
        val f = upload.fetch(rig.device(), file, 0, 9, "offload", DeskEvents.Kind.SEALED)!!
        assertEquals(400, pc.put(f.reqId, bytes(10), 10, mapOf("X-VB-Error" to "io")).code)
    }

    @Test fun aReaderThatGaveUpOrNeverCameGives409() {
        start()
        upload.takeMs = 500
        val pc = TransferPc(rig)
        val f = upload.fetch(rig.device(), file, 0, 99_999, "backup", DeskEvents.Kind.SEALED)!!
        Thread { f.take(10_000)!!.read(ByteArray(100)); f.giveUp() }.start()
        assertEquals(409, pc.put(f.reqId, bytes(100_000), 100_000).code)
        // Nobody takes it.
        val g = upload.fetch(rig.device(), file, 0, 9, "backup", DeskEvents.Kind.SEALED)!!
        val a = pc.put(g.reqId, bytes(10), 10)
        assertEquals(409, a.code)
        assertEquals("""{"error":{"code":"conflict","message":"Changed on the phone"}}""", String(a.body))
    }

    @Test fun aPrivateFetchGoesWhenItsScopeEnds() {
        start()
        val d = rig.device()
        assertNull("private needs REAL", upload.fetch(d, file, 0, 9, "render", DeskEvents.Kind.PRIVATE))
        TransferPc.openScope(rig, PinKind.DECOY)
        assertNull("not under the decoy either", upload.fetch(d, file, 0, 9, "render", DeskEvents.Kind.PRIVATE))
        rig.scopes.end(d.fp, EndReason.CLIENT)
        TransferPc.openScope(rig, PinKind.REAL)
        val f = upload.fetch(d, file, 0, 9, "render", DeskEvents.Kind.PRIVATE)!!
        val pc = TransferPc(rig)
        val waiting = AtomicReference<Any?>("none")
        val t = Thread { waiting.set(f.take(20_000)) }.apply { start() }
        assertEquals(1, events.queued(d.id))
        rig.scopes.end(d.fp, EndReason.IDLE)
        t.join(5000)
        assertFalse("the reader was let go", t.isAlive)
        assertNull(waiting.get())
        assertEquals("gone", f.failure)
        assertEquals(0, events.queued(d.id))
        assertTrue(pc.events().isEmpty())
        assertEquals(404, pc.put(f.reqId, bytes(10), 10).code)
        // A new REAL scope doesn't bring it back.
        TransferPc.openScope(rig, PinKind.REAL)
        assertEquals(404, pc.put(f.reqId, bytes(10), 10).code)
    }

    @Test fun aPrivateBodyOnItsWayStopsWhenItsScopeEnds() {
        start()
        upload.stallMs = 20_000
        val d = rig.device()
        TransferPc.openScope(rig, PinKind.REAL)
        val f = upload.fetch(d, file, 0, 99_999, "render", DeskEvents.Kind.PRIVATE)!!
        val readSome = CountDownLatch(1)
        val readMore = CountDownLatch(1)
        val after = AtomicReference<Throwable?>()
        val reader = Thread {
            val s = f.take(10_000)!!
            val b = ByteArray(1000)
            var got = 0
            while (got < b.size) got += s.read(b, got, b.size - got)
            readSome.countDown()
            readMore.await()
            after.set(runCatching { s.read(ByteArray(1000)) }.exceptionOrNull())
        }.apply { start() }
        val code = AtomicInteger()
        val sender = Thread { code.set(TransferPc(rig).put(f.reqId, bytes(100_000), 100_000).code) }.apply { start() }
        assertTrue(readSome.await(10, TimeUnit.SECONDS))
        assertEquals(1, upload.streaming)
        rig.scopes.end(d.fp, EndReason.IDLE)
        sender.join(5000)
        assertFalse("answered at once, not after a stall", sender.isAlive)
        assertEquals(409, code.get())
        assertEquals("gone", f.failure)
        readMore.countDown()
        reader.join(5000)
        assertTrue("the reader's next read fails: ${after.get()}", after.get() is IOException)
        assertFalse(f.done())
        assertEquals(0, upload.streaming)
    }

    @Test fun aPrivateBodyNotYetTakenWhenItsScopeEndsIsNeverHandedOut() {
        start()
        val d = rig.device()
        TransferPc.openScope(rig, PinKind.REAL)
        val f = upload.fetch(d, file, 0, 9, "render", DeskEvents.Kind.PRIVATE)!!
        val code = AtomicInteger()
        val sender = Thread { code.set(TransferPc(rig).put(f.reqId, bytes(10), 10).code) }.apply { start() }
        val until = System.nanoTime() + 10_000_000_000
        while (f.relay.open && System.nanoTime() < until) Thread.sleep(10)
        assertFalse("the body is offered", f.relay.open)
        rig.scopes.end(d.fp, EndReason.IDLE)
        assertNull(f.take(1000))
        sender.join(5000)
        assertFalse(sender.isAlive)
        assertEquals(409, code.get())
        assertEquals("gone", f.failure)
    }

    @Test fun pullReadsARangeIntoOneArray() {
        start()
        val held = bytes(3000)
        val pc = TransferPc(rig)
        val serve = Thread {
            val ev = pc.next("fetch")
            val a = ev.getLong("start").toInt(); val b = ev.getLong("end").toInt()
            pc.put(ev.getString("reqId"), held.copyOfRange(a, minOf(b + 1, held.size)), held.size.toLong())
        }.apply { start() }
        val got = upload.pull(rig.device(), file, 2000, 3999, "offload", DeskEvents.Kind.SEALED, 10_000)
        serve.join(10_000)
        assertNotNull(got)
        assertArrayEquals(held.copyOfRange(2000, 3000), got)
    }
}
