package app.videobrowser.desk

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.Executors

/** 🖥 The app's state: start, pair, refresh, change address and forget, without a window. */
class DeskAppTest {
    @get:Rule val tmp = TemporaryFolder()
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val phone = StubPhone().apply {
        library = """{"area":"public","rev":"r1","videos":[{"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"a.mp4","size":3}]}"""
    }

    @After fun tearDown() { phone.close(); mainPool.shutdownNow() }

    private fun app(sealer: Sealer = Sealer.Plain) = app { sealer }

    private fun app(sealerFor: () -> Sealer) =
        DeskApp(tmp.root.toPath(), sealerFor, main, kotlinx.coroutines.Dispatchers.IO) { id, p -> PhoneClient(id, p, { true }) }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!runBlocking(main) { ok() }) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what")
            Thread.sleep(20)
        }
    }

    private fun pairNow(a: DeskApp): PairedPhone {
        val id = runBlocking(main) { a.identity }!!
        val p = PhoneClient.Pairing(id, "127.0.0.1", phone.port) { true }
        return p.pair(p.look(), phone.code, "VB Desk on TEST").also { a.paired(it) }
    }

    @Test fun `start, pair, library, forget`() {
        val a = app()
        a.start()
        waitFor("identity") { a.identity != null }
        pairNow(a)
        waitFor("library") { a.library.videos.size == 1 }
        assertNull(runBlocking(main) { a.trouble })
        assertEquals(1, PhoneBook(tmp.root.toPath(), Sealer.Plain).all().size)
        // Opened again, the same phone comes back by itself.
        val b = app().also { it.start() }
        waitFor("phone again") { b.phone != null && b.library.videos.size == 1 }
        b.quit()
        a.forget()
        waitFor("forgotten") { a.phone == null && a.client == null && PhoneBook(tmp.root.toPath(), Sealer.Plain).all().isEmpty() }
        a.quit()
    }

    @Test fun `a new address keeps the pin, and an old client's answer is never used`() {
        val a = app().also { it.start() }
        waitFor("identity") { a.identity != null }
        pairNow(a)
        waitFor("library") { a.library.videos.size == 1 }
        val first = runBlocking(main) { a.client }!!
        a.moveTo("8.8.8.8")
        waitFor("refused") { a.trouble?.contains("home network") == true }
        assertEquals(first, runBlocking(main) { a.client })
        // The old client asks, and its answer (a library the phone had then) is held on the way.
        val gate = java.util.concurrent.CountDownLatch(1)
        phone.rev = "rOld"
        phone.library = lib("rOld", 3)
        phone.libraryGate.set(gate)
        val asked = phone.requests.count { it.startsWith("GET /v1/library") }
        // Not refreshNow: that job is cancelled with the client. A refresh nobody cancels is the
        // case the guard is for.
        a.scope.launch { a.refresh() }
        waitFor("held") { phone.libraryGate.get() == null && phone.requests.count { it.startsWith("GET /v1/library") } > asked }
        // Meanwhile the phone moves on, and the PC opens the phone again (a new client, as a new
        // address would; the tests can't give a loopback address to moveTo). The new client's
        // own first answer is held too, so nothing hides what the old one does.
        phone.rev = "rNew"
        phone.library = lib("rNew", 2)
        val gate2 = java.util.concurrent.CountDownLatch(1)
        phone.libraryGate.set(gate2)
        val asked2 = phone.requests.count { it.startsWith("GET /v1/library") }
        a.paired(runBlocking(main) { a.phone }!!)
        waitFor("new client held") { a.client !== first && phone.libraryGate.get() == null && phone.requests.count { it.startsWith("GET /v1/library") } > asked2 }
        assertTrue(first.isClosed)
        // The old answer comes (or fails, its client being closed) now: neither is used.
        gate.countDown()
        Thread.sleep(500)
        // (A newly opened phone starts from an empty library until its own answer comes.)
        assertEquals("", runBlocking(main) { a.library.rev })
        assertNull(runBlocking(main) { a.trouble })
        // The new client's answer is.
        gate2.countDown()
        waitFor("new client's library") { a.library.rev == "rNew" }
        assertEquals(2, runBlocking(main) { a.library.videos.size })
        assertNull(runBlocking(main) { a.trouble })
        a.quit()
    }

    private fun lib(rev: String, n: Int) = """{"area":"public","rev":"$rev","videos":[""" +
        (0 until n).joinToString(",") { """{"mid":"Qn3bxyE-wyekfeUpTkrqR$it","name":"v$it.mp4","size":3}""" } + "]}"

    @Test fun `try again asks DPAPI again, and works once it's back`() {
        var up = false
        val flaky = object : Sealer {
            override val suffix = ".dpapi"
            override fun seal(plain: ByteArray): ByteArray { if (!up) error("not yet"); return plain.reversedArray() }
            override fun open(sealed: ByteArray): ByteArray { if (!up) error("not yet"); return sealed.reversedArray() }
        }
        val a = app { Sealer.pick(true, flaky) }
        a.start()
        waitFor("trouble") { a.identityTrouble != null }
        assertTrue(runBlocking(main) { a.storeBroken })
        up = true
        a.start()
        waitFor("identity") { a.identity != null }
        assertNull(runBlocking(main) { a.identityTrouble })
        assertFalse(runBlocking(main) { a.storeBroken })
        // The key was kept sealed by the sealer that works now.
        assertTrue(Files.list(tmp.root.toPath()).use { st -> st.anyMatch { it.fileName.toString().endsWith(".dpapi") } })
        a.quit()
    }

    @Test fun `a broken secret store is reported and nothing is deleted`() {
        app().also { it.start() }.let { a -> waitFor("identity") { a.identity != null }; a.quit() }
        val before = Files.list(tmp.root.toPath()).use { it.count() }
        val a = app(Sealer.Unavailable("test"))
        a.start()
        waitFor("trouble") { a.identityTrouble != null }
        assertTrue(runBlocking(main) { a.storeBroken })
        a.newKey()
        Thread.sleep(200)
        waitFor("still broken") { a.storeBroken && a.identity == null }
        assertEquals(before, Files.list(tmp.root.toPath()).use { it.count() })
        assertNotNull(DesktopIdentity.loadOrCreate(tmp.root.toPath(), Sealer.Plain))
        a.quit()
    }
}
