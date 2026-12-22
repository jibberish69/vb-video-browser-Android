package app.videobrowser.desk.clip

import app.videobrowser.desk.DeskApp
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.secure.CaptureGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** ✂ The public library kept up with the phone while a player is open ([PublicMarks.follow]). */
class PublicMarksTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val phone = StubPhone()
    private val model = phone.serveOps()
    private val video = model.video(model.pub, mid).also { model.publish(phone) }
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val app by lazy {
        DeskApp(
            tmp.root.toPath(), { Sealer.Plain }, main, Dispatchers.IO,
            guard = CaptureGuard(true) { _, _ -> true }.apply { windows = { listOf(7L) } },
        ) { id, p -> PhoneClient(id, p, { true }) }
    }

    @After fun tearDown() { scope.cancel(); runCatching { onMain { app.quit() } }; phone.close(); mainPool.shutdownNow() }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }
    private fun waitFor(what: String, ms: Long = 10_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!onMain(ok)) { if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what"); Thread.sleep(20) }
    }

    private fun follow() {
        app.start()
        waitFor("identity") { app.identity != null }
        val p = PhoneClient.Pairing(onMain { app.identity }!!, "127.0.0.1", phone.port) { true }
        app.paired(p.pair(p.look(), phone.code, "VB Desk on TEST"))
        // A busy PC may miss the first try: the next comes with DeskApp's own poll (30 s).
        waitFor("library", 45_000) { app.library.rev == phone.rev && !app.loading }
        scope.launch { PublicMarks(app).follow() }
        waitFor("following") { polls().isNotEmpty() }
    }
    private fun polls() = phone.requests.filter { "/v1/changes" in it }

    @Test fun `a library that takes longer than the next question still lands, one read at a time`() {
        follow()
        val running = AtomicInteger(); val most = AtomicInteger(); val reads = AtomicInteger()
        phone.extra += { call ->
            if (call.path == "/v1/library") {
                reads.incrementAndGet()
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                try { Thread.sleep(3_500) } finally { running.decrementAndGet() }
            }
            null
        }
        model.phoneEdit(model.pub) { video.marks += 7_000L }; model.publish(phone)
        waitFor("the change shows", 15_000) { app.library.byMid[mid]!!.marks == listOf(7_000L) }
        assertEquals("one at a time", 1, most.get())
        assertEquals("read once", 1, reads.get())
    }

    @Test fun `while the phone's rev keeps moving, it is asked less and less`() {
        follow()
        val n = polls().size
        val until = System.currentTimeMillis() + 14_000
        while (System.currentTimeMillis() < until) { model.phoneEdit(model.pub) { video.fav = !video.fav }; model.publish(phone); Thread.sleep(250) }
        assertTrue("${polls().size - n}", polls().size - n <= 4) // every 2 s would be 7
        waitFor("and it still follows", 20_000) { app.library.rev == phone.rev }
    }

    @Test fun `with the private area open, only the private area waits at changes`() {
        phone.tapAfterMs = 20
        follow()
        onMain { app.priv.openPad(); phone.realPin.forEach { app.priv.pad.press(it) }; app.priv.submit() }
        waitFor("open") { app.priv.isOpen }
        waitFor("the area waits") { polls().any { "open=1" in it } }
        Thread.sleep(2_500) // the question already waiting is answered, and noticed
        val n = polls().size
        Thread.sleep(6_000)
        assertEquals("nothing asked while nothing changes", emptyList<String>(), polls().drop(n))
        model.phoneEdit(model.pub) { video.marks += 7_000L }; model.publish(phone)
        waitFor("a public change still shows") { app.library.byMid[mid]!!.marks == listOf(7_000L) }
        onMain { app.priv.lock("idle") }
        waitFor("follows again itself") { polls().drop(n).any { "open=0" in it } }
    }

    @Test fun `a slow public library still lands while the private area is open`() {
        phone.tapAfterMs = 20
        follow()
        onMain { app.priv.openPad(); phone.realPin.forEach { app.priv.pad.press(it) }; app.priv.submit() }
        waitFor("open") { app.priv.isOpen }
        // The area's own watch asks every second or so: it must not start the read again each time.
        phone.extra += { call -> if (call.path == "/v1/library") Thread.sleep(3_500); null }
        model.phoneEdit(model.pub) { video.marks += 7_000L }; model.publish(phone)
        waitFor("the change shows", 15_000) { app.library.byMid[mid]!!.marks == listOf(7_000L) }
    }
}
