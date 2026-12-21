package app.videobrowser.desk

import app.videobrowser.desk.secure.CaptureGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * ⏳ Background work never keeps a private scope open (ROADMAP-5 §1.9), the PC's half, against
 * [StubPhone] with a fake clock: work nobody watches reads with `X-VB-Bg: 1` and never counts as
 * use, here or on the phone; only the owner's input and playback the owner can see do. Also the
 * scope's own loopback links, the 404 rule for every private route, and the owner's lock that
 * lets queued work go first.
 */
class BackgroundScopeTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val mid = "pT0wq2vX8sY1nC4dE5fG6h"
    private val video = ByteArray(200_000) { (it * 7 % 251).toByte() }
    private val phone = StubPhone().apply {
        changesWaitMs = 1_000
        privateLibrary = """{"area":"private","rev":"p1","generated":2,"videos":[{"mid":"$mid","name":"trip.mp4","size":${video.size}}],"playlists":[],"edits":[],"folders":[]}"""
        privateRev = "p1"
        privateFiles[mid] = video
    }
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    /** The PC's monotonic clock, moved by hand. */
    private val now = AtomicLong(1_000_000)
    private val client: PhoneClient = run {
        val p = PhoneClient.Pairing(me, "127.0.0.1", phone.port, anyAddress)
        PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), anyAddress)
    }
    private val playing = AtomicBoolean(false)
    private val area = PrivateArea(
        scope, Dispatchers.IO, client = { client }, features = { phone.features }, publicRev = { "r1" }, publicChanged = {},
        guard = CaptureGuard(true) { _, _ -> true }.apply { windows = { listOf(7L) } },
        decode = { null }, mono = { now.get() }, tickMs = 10,
    ).also { it.playbackSeen = { playing.get() } }
    private val workers = mutableListOf<Thread>()

    @After fun tearDown() {
        for (w in workers) w.interrupt()
        runCatching { onMain { area.dropClient(client, "quit") } }
        scope.cancel()
        client.close()
        phone.close()
        mainPool.shutdownNow()
    }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }

    private fun waitFor(what: String, ms: Long = 10_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!onMain(ok)) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what")
            Thread.sleep(10)
        }
    }

    private fun open() {
        onMain {
            area.openPad()
            phone.realPin.forEach { area.pad.press(it) }
            area.submit()
        }
        waitFor("open") { area.isOpen && area.mirror?.rev == "p1" }
    }

    /** The private requests the phone saw (media, thumbs, the private library), with their `X-VB-Bg`. */
    private fun privateCalls(): List<String> = phone.calls.filter {
        it.path.startsWith("/v1/media/") || it.path.startsWith("/v1/thumb/") || (it.path == "/v1/library" && it.query("area") == "private")
    }.map { "${it.method} ${it.path} bg=${it.header("X-VB-Bg")}" }

    /** A worker that reads private media and pictures with `background = true` until the area locks. */
    private fun worker(reads: AtomicLong, stoppedBy: CopyOnWriteArrayList<String>): Thread = Thread {
        var pos = 0
        while (!Thread.currentThread().isInterrupted) {
            val pc = area.privateClient() ?: run { stoppedBy += "no client"; return@Thread }
            try {
                val end = minOf(pos + 9_999, video.size - 1)
                pc.background.open(mid, "bytes=$pos-$end", false)!!.use { a ->
                    assertEquals(206, a.status)
                    assertArrayEquals(video.copyOfRange(pos, end + 1), a.body.readBytes())
                }
                pos = (end + 1) % video.size
                pc.call("GET", "/v1/thumb/$mid?atMs=-1&w=224", background = true).let { assertEquals(200, it.status) }
                reads.incrementAndGet()
            } catch (e: PrivateClient.Locked) {
                stoppedBy += "locked"; return@Thread
            } catch (e: IOException) {
                // Cut by the wipe while reading.
            }
            Thread.sleep(5)
        }
    }.also { it.isDaemon = true; workers += it; it.start() }

    @Test fun `a worker streaming private media for five minutes with no input still locks at idleMs`() {
        open()
        val start = now.get()
        val reads = AtomicLong()
        val stopped = CopyOnWriteArrayList<String>()
        worker(reads, stopped)
        waitFor("worker started") { reads.get() > 0 }
        var lockedAt = -1L
        // Five minutes in 5 s steps, each long enough for the worker to read and the timer to tick.
        while (now.get() - start < 300_000) {
            val before = reads.get()
            now.addAndGet(5_000)
            val until = System.currentTimeMillis() + 2_000
            while (onMain { area.isOpen } && reads.get() == before && System.currentTimeMillis() < until) Thread.sleep(5)
            Thread.sleep(40)
            if (!onMain { area.isOpen }) { lockedAt = now.get() - start; break }
        }
        assertTrue("locked at $lockedAt", lockedAt in 60_000..65_000)
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
        assertNull(onMain { area.mirror })
        workers.single().join(5_000)
        assertFalse("the worker stopped at the lock", workers.single().isAlive)
        assertEquals(1, stopped.size)
        // Every request the worker made said it was background; only the area's own read of the
        // private library (when it opened) went without.
        val calls = privateCalls()
        assertTrue(calls.toString(), calls.count { it.startsWith("GET /v1/media/") } >= 10)
        assertEquals(calls.toString(), listOf("GET /v1/library bg=null"), calls.filter { !it.endsWith("bg=1") })
    }

    @Test fun `background reads never stand in for the owner's use on the phone`() {
        // The owner is at the PC but looks only at pictures already here; a worker reads all the
        // while. The PC must still ask the phone for the private library (a 304) at half of idleMs,
        // so the phone's timer stays in step: the worker's reads don't count there.
        open()
        val start = now.get()
        val reads = AtomicLong()
        worker(reads, CopyOnWriteArrayList())
        waitFor("worker started") { reads.get() > 0 }
        val opened = privateCalls().count { it.startsWith("GET /v1/library") }
        while (now.get() - start < 45_000) {
            now.addAndGet(5_000)
            onMain { area.touch() }
            val r = reads.get()
            val until = System.currentTimeMillis() + 2_000
            while (reads.get() == r && System.currentTimeMillis() < until) Thread.sleep(5)
            Thread.sleep(30)
        }
        assertTrue(onMain { area.isOpen })
        val lib = privateCalls().filter { it.startsWith("GET /v1/library") }
        assertTrue("a keep-alive went at idleMs / 2: $lib", lib.size > opened)
        assertTrue("and it counts on the phone (no X-VB-Bg): $lib", lib.all { it.endsWith("bg=null") })
    }

    @Test fun `private playback counts only on a window the owner can see`() {
        open()
        val start = now.get()
        playing.set(true)
        while (now.get() - start < 120_000) {
            now.addAndGet(5_000)
            Thread.sleep(30)
        }
        assertTrue("a watched video keeps it open", onMain { area.isOpen })
        area.watching = false
        val hidden = now.get()
        while (onMain { area.isOpen } && now.get() - hidden < 120_000) {
            now.addAndGet(5_000)
            Thread.sleep(30)
        }
        assertFalse(onMain { area.isOpen })
        assertTrue("locked within idleMs of being hidden", now.get() - hidden in 60_000..65_000)
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
    }

    @Test fun `the foreground is counted, the background marked, and a 404 on any private route wipes`() {
        open()
        val pc = onMain { area.privateClient() }!!
        assertEquals(200, pc.call("GET", "/v1/thumb/$mid?atMs=-1&w=320", background = false).status)
        assertEquals(200, pc.call("GET", "/v1/thumb/$mid?atMs=-1&w=320", background = true).status)
        pc.playback.open(mid, "bytes=0-9", false)!!.use { assertEquals(206, it.status) }
        pc.background.open(mid, null, true)!!.use { a ->
            assertEquals(200, a.status)
            assertEquals("${video.size}", a.headers.toMap()["Content-Length"])
        }
        assertEquals(
            listOf("GET /v1/thumb/$mid bg=null", "GET /v1/thumb/$mid bg=1", "GET /v1/media/$mid bg=null", "HEAD /v1/media/$mid bg=1"),
            privateCalls().drop(1),
        )
        // A later route of the private area (the phone answers 404 for a scope that ended): with
        // goneOn404 = false the caller decides; otherwise the PC wipes, and never tells the phone
        // (the phone started it).
        phone.extra += { call -> if (call.path == "/v1/index/frame/$mid") StubPhone.Reply.error(404, "not_found") else null }
        assertEquals(404, pc.call("GET", "/v1/index/frame/$mid?atMs=0", background = true, goneOn404 = false).status)
        Thread.sleep(100)
        assertTrue(onMain { area.isOpen })
        assertEquals(404, pc.call("GET", "/v1/index/frame/$mid?atMs=0", background = true).status)
        waitFor("wiped") { !area.isOpen && area.mirror == null }
        assertNull(onMain { area.privateClient() })
        val n = phone.calls.size
        try { pc.call("GET", "/v1/thumb/$mid", background = true); fail("a dead client reached the phone") } catch (_: PrivateClient.Locked) {}
        try { pc.background.open(mid, null, false); fail() } catch (_: PrivateClient.Locked) {}
        try { pc.playback.open(mid, null, false); fail() } catch (_: PrivateClient.Locked) {}
        assertEquals("nothing reached the phone after the wipe", n, phone.calls.size)
        Thread.sleep(100)
        assertTrue(phone.lockReasons.isEmpty())
    }

    @Test fun `the scope's own links serve private media without a mid, in the background, and die at the lock`() {
        assertNull("no links while locked", area.links())
        open()
        val links = area.links()!!
        assertTrue(links.opaque)
        val url = links.alias(mid)
        assertFalse(url.contains(mid))
        val c = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.setRequestProperty("Range", "bytes=100-199")
        assertEquals(206, c.responseCode)
        assertArrayEquals(video.copyOfRange(100, 200), c.inputStream.readBytes())
        assertEquals("GET /v1/media/$mid bg=1", privateCalls().last())
        assertEquals("one proxy per scope", links, area.links())
        onMain { area.lock("user") }
        assertNull(area.links())
        val after = runCatching { (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply { connectTimeout = 2000; readTimeout = 2000 }.responseCode }
        assertTrue("the link is dead: $after", after.isFailure || after.getOrNull() == 404)
        // A new scope gets new links: the old one never works again.
        waitFor("lock sent") { phone.lockReasons == listOf("user") }
        open()
        val again = area.links()!!
        assertFalse(again.token == links.token)
        val old = runCatching { (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply { connectTimeout = 2000; readTimeout = 2000 }.responseCode }
        assertTrue(old.isFailure || old.getOrNull() == 404)
    }

    @Test fun `the owner's lock goes at FLUSH_MS even while a flush is stuck in a blocking call`() {
        // A phone that takes the request and never answers: PrivateClient.call blocks in
        // HttpClient.send, which no coroutine cancel reaches. The lock must still go at FLUSH_MS.
        val answer = java.util.concurrent.CountDownLatch(1)
        phone.extra += { call -> if (call.path == "/v1/ops") { answer.await(30, java.util.concurrent.TimeUnit.SECONDS); StubPhone.Reply.json(200, "{}") } else null }
        open()
        val log = CopyOnWriteArrayList<String>()
        val pc = onMain { area.privateClient() }!!
        val ops = PrivateMirror.Key<PrivateMirror.Flushable>("ops")
        onMain {
            area.mirror!!.slot(ops) {
                object : PrivateMirror.Flushable {
                    override suspend fun flush() {
                        log += "sending"
                        try { pc.call("POST", "/v1/ops", "{}".toByteArray(), background = false); log += "answer kept" }
                        catch (e: PrivateClient.Locked) { log += "answer dropped" }
                    }
                    override fun wipe() { log += "wiped" }
                }
            }
        }
        val t0 = System.currentTimeMillis()
        onMain { area.lockByOwner() }
        waitFor("sending") { log.contains("sending") }
        waitFor("locked anyway", ms = 20_000) { !area.isOpen }
        val took = System.currentTimeMillis() - t0
        assertTrue("took $took ms", took in PrivateArea.FLUSH_MS - 100..PrivateArea.FLUSH_MS + 1_500)
        assertNull(onMain { area.mirror })
        waitFor("lock sent") { phone.lockReasons == listOf("user") }
        assertEquals(listOf("sending", "wiped"), log)
        // The phone answers late: the flush gets its answer only after the wipe, and drops it.
        answer.countDown()
        waitFor("late answer") { log.size == 3 }
        assertEquals(listOf("sending", "wiped", "answer dropped"), log)
    }

    @Test fun `the wipe cuts private bodies still being read`() {
        val big = "pB1gq2vX8sY1nC4dE5fG6h"
        phone.privateFiles[big] = ByteArray(8_000_000) { (it % 253).toByte() }
        open()
        val pc = onMain { area.privateClient() }!!
        val s = pc.stream("/v1/media/$big", background = true)
        val a = pc.background.open(big, null, false)!!
        assertEquals(200, s.status)
        assertEquals(200, a.status)
        val buf = ByteArray(1_000)
        assertTrue(s.body.read(buf) > 0)
        assertTrue(a.body.read(buf) > 0)
        onMain { area.lock("idle") }
        // Whatever was still on its way (or already buffered here) never reaches the reader.
        for (body in listOf(s.body, a.body)) {
            try { val n = body.read(buf); fail("read $n more private bytes after the lock") } catch (_: IOException) {}
        }
        // A stream asked for after the lock never starts.
        try { pc.stream("/v1/media/$big", background = true); fail() } catch (_: PrivateClient.Locked) {}
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
    }

    @Test fun `an answer that comes after the lock is zeroed before it is dropped`() {
        // The phone takes a private request and answers only once the area has locked.
        val answer = java.util.concurrent.CountDownLatch(1)
        val secret = """{"name":"holiday-secret.mp4"}"""
        phone.extra += { call -> if (call.path == "/v1/thumb/$mid") { answer.await(30, java.util.concurrent.TimeUnit.SECONDS); StubPhone.Reply.json(200, secret) } else null }
        open()
        val pc = onMain { area.privateClient() }!!
        val dropped = CopyOnWriteArrayList<ByteArray>()
        pc.dropped = { dropped += it }
        val outcome = CopyOnWriteArrayList<String>()
        val t = Thread {
            try { pc.call("GET", "/v1/thumb/$mid?atMs=-1&w=224", background = true); outcome += "kept" }
            catch (_: PrivateClient.Locked) { outcome += "locked" }
        }.also { it.isDaemon = true; workers += it; it.start() }
        waitFor("asked") { phone.calls.any { it.path == "/v1/thumb/$mid" } }
        onMain { area.lock("idle") }
        answer.countDown()
        t.join(10_000)
        assertEquals(listOf("locked"), outcome)
        assertEquals(1, dropped.size)
        assertEquals("the late answer had the private bytes", secret.length, dropped[0].size)
        assertTrue("no private byte is left in it", dropped[0].all { it == 0.toByte() })
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
    }

    @Test fun `a link asked for after the lock fails as Locked, an IOException`() {
        open()
        val links = area.links()!!
        onMain { area.lock("idle") }
        try { links.alias(mid); fail("a link after the lock") } catch (e: IOException) {
            assertTrue("$e", e is PrivateClient.Locked)
        }
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
    }

    @Test fun `Ctrl+L is the owner's lock while open, and nothing otherwise`() {
        assertFalse(onMain { area.lockKey() })
        open()
        val log = CopyOnWriteArrayList<String>()
        onMain {
            area.mirror!!.slot(PrivateMirror.Key<PrivateMirror.Flushable>("ops")) {
                object : PrivateMirror.Flushable {
                    override suspend fun flush() { log += "sent" }
                    override fun wipe() { log += "wiped" }
                }
            }
        }
        assertTrue(onMain { area.lockKey() })
        waitFor("locked") { !area.isOpen }
        assertEquals(listOf("sent", "wiped"), log)
        waitFor("lock sent") { phone.lockReasons == listOf("user") }
        assertFalse(onMain { area.lockKey() })
    }

    @Test fun `the owner's lock sends what the slots owe first, other locks drop it`() {
        open()
        val log = CopyOnWriteArrayList<String>()
        val ops = PrivateMirror.Key<PrivateMirror.Flushable>("ops")
        fun owed(name: String, flushMs: Long) = object : PrivateMirror.Flushable {
            override suspend fun flush() { delay(flushMs); log += "$name sent (lock sent: ${phone.lockReasons.isNotEmpty()})" }
            override fun wipe() { log += "$name wiped" }
        }
        onMain { area.mirror!!.slot(ops) { owed("queue", 50) } }
        onMain { area.lockByOwner() }
        waitFor("locked") { !area.isOpen }
        waitFor("lock sent") { phone.lockReasons == listOf("user") }
        assertEquals(listOf("queue sent (lock sent: false)", "queue wiped"), log)

        // A phone that never answers: the lock still goes after FLUSH_MS.
        log.clear(); phone.lockReasons.clear()
        open()
        onMain { area.mirror!!.slot(ops) { owed("stuck", 60_000) } }
        val t0 = System.currentTimeMillis()
        onMain { area.lockByOwner() }
        assertTrue("open while it sends", onMain { area.isOpen })
        waitFor("locked anyway") { !area.isOpen }
        val took = System.currentTimeMillis() - t0
        assertTrue("took $took ms", took in PrivateArea.FLUSH_MS - 100..PrivateArea.FLUSH_MS + 1_500)
        assertEquals(listOf("stuck wiped"), log)
        waitFor("lock sent") { phone.lockReasons == listOf("user") }

        // Any other lock never waits and never sends.
        log.clear(); phone.lockReasons.clear()
        open()
        onMain { area.mirror!!.slot(ops) { owed("idle", 0) } }
        onMain { area.lock("session") }
        assertFalse(onMain { area.isOpen })
        Thread.sleep(100)
        assertEquals(listOf("idle wiped"), log)
        waitFor("lock sent") { phone.lockReasons == listOf("session") }
    }
}
