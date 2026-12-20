package app.videobrowser.desk

import kotlinx.coroutines.asCoroutineDispatcher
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

    private fun app(sealer: Sealer = Sealer.Plain) =
        DeskApp(tmp.root.toPath(), sealer, main, kotlinx.coroutines.Dispatchers.IO) { id, p -> PhoneClient(id, p) { true } }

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
        // A refresh that was asked of a client since let go changes nothing.
        runBlocking(main) { a.close() }
        runBlocking(main) { a.refresh() }
        assertFalse(runBlocking(main) { a.loading })
        assertTrue(first.isClosed)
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
