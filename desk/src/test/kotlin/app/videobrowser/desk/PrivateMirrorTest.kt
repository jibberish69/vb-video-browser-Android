package app.videobrowser.desk

import app.videobrowser.desk.secure.CaptureGuard
import app.videobrowser.desk.secure.SessionWatch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 🔒 The private area on the PC (docs/DESK.md §8.13), headless, against [StubPhone]: unlocking
 * with the real and the decoy PIN looks the same; wrong PINs, refusals and timeouts say so; the
 * mirror is wiped (players, views, pictures, the mirror itself) on every lock, and nothing
 * private is ever written to disk.
 */
class PrivateMirrorTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val phone = StubPhone().apply {
        library = """{"area":"public","rev":"r1","videos":[{"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"a.mp4","size":3}]}"""
        changesWaitMs = 1_500
    }
    private val apps = mutableListOf<DeskApp>()
    /** What the fake SetWindowDisplayAffinity saw: the value, and whether anything private was up then. */
    private val affinity = CopyOnWriteArrayList<String>()
    private val windows = CopyOnWriteArrayList<FakeWindows>()

    private val mid = "pT0wq2vX8sY1nC4dE5fG6h"
    private val library1 = """{"area":"private","rev":"p1","generated":2,"videos":[
        {"mid":"$mid","name":"trip.mp4","size":100,"vaultFolder":"Trips",
         "clips":[{"id":"c","start":0,"end":4000,"on":true}]}],
        "playlists":[{"id":"x","name":"Best","videos":["$mid"]}],"edits":[],"folders":["Trips"]}"""

    @After fun tearDown() {
        for (a in apps) runCatching { runBlocking(main) { a.quit() } }
        phone.close()
        mainPool.shutdownNow()
    }

    private class FakeWindows : SessionWatch.Platform {
        @Volatile var sink: SessionWatch.Sink? = null
        override fun listen(sink: SessionWatch.Sink): Boolean { this.sink = sink; return true }
        override fun inputDesktopOpen(): Boolean? = true
        override fun stop() {}
    }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }

    private fun waitFor(what: String, ms: Long = 10_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!onMain(ok)) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what")
            Thread.sleep(20)
        }
    }

    private fun app(
        home: Path = tmp.newFolder().toPath(),
        unlockTimeoutMs: Long = PhoneClient.UNLOCK_TIMEOUT_MS,
        art: VlcArtCache? = null,
        capMs: Long = app.videobrowser.player.desk.DeskMath.SCOPE_CAP_MS,
    ): DeskApp {
        lateinit var a: DeskApp
        val w = FakeWindows().also { windows += it }
        val guard = CaptureGuard(true) { _, v ->
            affinity += "$v ${if (a.priv.mirror == null && a.priv.step != PrivateArea.Step.OPEN) "before" else "while open"}"
            true
        }.apply { this.windows = { listOf(7L) } }
        a = DeskApp(
            home, { Sealer.Plain }, main, kotlinx.coroutines.Dispatchers.IO,
            guard = guard, sessionPlatform = w, decode = { null }, art = art, privateCapMs = capMs,
        ) { id, p -> PhoneClient(id, p, { true }, unlockTimeoutMs = unlockTimeoutMs) }
        apps += a
        a.start()
        waitFor("identity") { a.identity != null }
        val id = onMain { a.identity }!!
        val p = PhoneClient.Pairing(id, "127.0.0.1", phone.port) { true }
        a.paired(p.pair(p.look(), phone.code, "VB Desk on TEST"))
        waitFor("hello") { a.features.isNotEmpty() && a.library.videos.size == 1 }
        return a
    }

    private fun type(a: DeskApp, pin: String) = onMain {
        a.tab = DeskApp.Tab.PRIVATE
        a.priv.openPad()
        assertEquals(PrivateArea.Step.PAD, a.priv.step)
        pin.forEach { a.priv.pad.press(it) }
        a.priv.submit()
    }

    /** What the person at the PC sees (and what the PC holds), as text. */
    private fun seen(a: DeskApp): String = onMain {
        val p = a.priv
        val lib = p.mirror?.library
        "${p.step} msg=${p.message} videos=${lib?.videos?.size} playlists=${lib?.playlists?.size} folders=${lib?.folders} " +
            "banner=${p.captureNotBlocked} tab=${a.tab} pad=${p.pad.length}"
    }

    /** Read on the window's thread; call it outside [onMain] blocks. */
    private fun clientHex(a: DeskApp) = onMain { a.identity!!.fingerprintHex }

    private fun unlockAndRecord(a: DeskApp, pin: String): List<String> {
        val states = mutableListOf<String>()
        type(a, pin)
        states += seen(a)
        waitFor("open") { a.priv.step == PrivateArea.Step.OPEN }
        waitFor("library read") { a.priv.mirror?.rev?.isNotEmpty() == true }
        states += seen(a)
        onMain { a.priv.lock("user") }
        states += seen(a)
        return states
    }

    @Test fun `the real PIN over an empty private area and the decoy PIN look the same`() {
        phone.privateLibrary = phone.emptyPrivate
        phone.privateRev = phone.emptyRev
        val real = app()
        val decoy = app()
        val a = unlockAndRecord(real, phone.realPin)
        val b = unlockAndRecord(decoy, phone.decoyPin)
        assertEquals(a, b)
        assertTrue(a[0], a[0].startsWith("WAITING msg=null"))
        assertTrue(a[1], a[1].startsWith("OPEN msg=null videos=0 playlists=0 folders=[]"))
        assertTrue(a[2], a[2].startsWith("LOCKED msg=null videos=null"))
        waitFor("both locks sent") { phone.lockReasons.size == 2 }
        assertEquals(listOf("user", "user"), phone.lockReasons)
        // Capture blocked before anything private, released after the wipe, the same for both.
        assertEquals(listOf("17 before", "0 before", "17 before", "0 before"), affinity)
    }

    @Test fun `a wrong PIN, a refused tap and no tap in time each say so`() {
        val a = app()
        type(a, "1111")
        waitFor("wrong") { a.priv.step == PrivateArea.Step.PAD && a.priv.message == "Wrong PIN" }
        assertEquals(0, onMain { a.priv.pad.length })
        onMain { a.priv.cancelPad() }

        phone.tap = StubPhone.Tap.DENY
        type(a, phone.realPin)
        waitFor("denied") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.message == "Not allowed on the phone" }

        phone.tap = StubPhone.Tap.NONE
        phone.confirmMs = 300
        type(a, phone.decoyPin)
        assertEquals(PrivateArea.Step.WAITING, onMain { a.priv.step })
        waitFor("timed out") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.message == "Not allowed on the phone" }

        phone.backoffS = 40
        type(a, phone.realPin)
        waitFor("backoff") { a.priv.message == "Too many tries. Try again in 40 s" }
        assertEquals(PrivateArea.Step.PAD, onMain { a.priv.step })
        // The pad takes no PIN while it waits.
        val asked = phone.unlocks.get()
        onMain { phone.realPin.forEach { a.priv.pad.press(it) }; a.priv.submit() }
        Thread.sleep(200)
        assertEquals(asked, phone.unlocks.get())
        assertEquals(PrivateArea.Step.PAD, onMain { a.priv.step })
        assertTrue(phone.lockReasons.isEmpty())
        assertNull(onMain { a.priv.mirror })
    }

    @Test fun `no answer from the phone, and the phone is told to stop waiting`() {
        phone.unlockSilent = true
        val a = app(unlockTimeoutMs = 500)
        type(a, phone.realPin)
        waitFor("no answer") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.message == "No answer from the phone" }
        waitFor("cancel sent", 8_000) { phone.lockReasons.contains("cancel") }
        assertEquals("never asked again by itself", 1, phone.unlocks.get())
    }

    @Test fun `cancel while waiting tells the phone, which stops waiting`() {
        phone.tap = StubPhone.Tap.NONE
        val a = app()
        val hex = clientHex(a)
        type(a, phone.realPin)
        waitFor("pending") { phone.scopeOf(hex) == StubPhone.Scope.PENDING }
        onMain { a.priv.cancelWait() }
        assertEquals(PrivateArea.Step.LOCKED, onMain { a.priv.step })
        waitFor("phone stopped waiting") { phone.lockReasons == listOf("cancel") && phone.scopeOf(hex) == StubPhone.Scope.NONE }
    }

    private fun openReal(a: DeskApp) {
        phone.privateLibrary = library1
        phone.privateRev = "p1"
        phone.privateFiles[mid] = ByteArray(100) { it.toByte() }
        type(a, phone.realPin)
        waitFor("open") { a.priv.step == PrivateArea.Step.OPEN && a.priv.mirror?.library?.videos?.size == 1 }
    }

    @Test fun `locked true from the phone wipes everything within one poll, and nothing private can be read after`() {
        val a = app()
        openReal(a)
        val m = onMain { a.priv.mirror }!!
        assertEquals("trip.mp4", m.library.videos.single().ref.name)
        assertEquals(listOf("Trips"), m.library.folders)
        assertNull(runBlocking(main) { a.priv.picture(mid) }) // the fake decoder makes no image
        val pictures = m.pictureArrays()
        assertEquals(1, pictures.size)
        assertTrue(pictures[0].any { it != 0.toByte() })
        val c = onMain { a.client }!!
        val up = onMain { a.priv.upstream(c, m) }
        up.open(mid, "bytes=0-9", false)!!.use { assertEquals(206, it.status) }

        phone.endAll()
        waitFor("wiped", 5_000) { a.priv.step == PrivateArea.Step.LOCKED }
        assertNull(onMain { a.priv.mirror })
        assertFalse(m.alive)
        assertTrue("the picture bytes are zeroed", pictures.all { b -> b.all { it == 0.toByte() } })
        assertTrue(m.pictureArrays().isEmpty())
        assertTrue(m.library.videos.isEmpty())
        try { up.open(mid, null, false); fail("read after the wipe") } catch (_: IOException) {}
        assertNull("the phone says the same", c.open(mid, null, false))
        assertTrue("the phone started it: no lock sent", phone.lockReasons.isEmpty())
        assertEquals("17 before", affinity.first())
        assertEquals("0 before", affinity.last())
    }

    @Test fun `a 404 on a private picture wipes`() {
        val a = app()
        openReal(a)
        phone.scopes[clientHex(a)] = StubPhone.Scope.NONE
        assertNull(runBlocking(main) { a.priv.picture(mid) })
        waitFor("wiped") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.mirror == null }
    }

    @Test fun `Windows locking the session wipes and tells the phone`() {
        val a = app()
        openReal(a)
        val m = onMain { a.priv.mirror }!!
        windows.last().sink!!.wts(7)
        waitFor("wiped") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.mirror == null }
        assertFalse(m.alive)
        waitFor("lock sent") { phone.lockReasons == listOf("session") }
        val hex = clientHex(a)
        assertEquals(StubPhone.Scope.NONE, phone.scopeOf(hex))
        // Sleeping while waiting for the tap cancels the request too.
        phone.tap = StubPhone.Tap.NONE
        type(a, phone.realPin)
        waitFor("pending") { phone.scopeOf(hex) == StubPhone.Scope.PENDING }
        windows.last().sink!!.power(4)
        waitFor("cancelled") { a.priv.step == PrivateArea.Step.LOCKED && phone.lockReasons == listOf("session", "sleep") }
    }

    @Test fun `the PC's own idle timer locks`() {
        phone.idleMs = 1_200
        val a = app()
        openReal(a)
        waitFor("idle", 6_000) { a.priv.step == PrivateArea.Step.LOCKED }
        waitFor("lock sent") { phone.lockReasons == listOf("idle") }
    }

    @Test fun `quitting wipes and tells the phone before the client goes`() {
        val a = app()
        openReal(a)
        val m = onMain { a.priv.mirror }!!
        onMain { a.quit() }
        assertFalse(m.alive)
        assertEquals(listOf("quit"), phone.lockReasons)
        assertNull(onMain { a.priv.mirror })
    }

    @Test fun `nothing is written under the app's folder, the home folder or the temp folder during a private session`() {
        val home = tmp.newFolder("appdata").toPath()
        val userHome = tmp.newFolder("home").toPath()
        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", userHome.toString())
        try {
            val a = app(home)
            val roots = listOf(home, userHome, Path.of(System.getProperty("java.io.tmpdir")))
            val before = roots.map(::listing)
            openReal(a)
            assertNull(runBlocking(main) { a.priv.picture(mid) })
            val m = onMain { a.priv.mirror }!!
            val c = onMain { a.client }!!
            onMain { a.priv.upstream(c, m) }.open(mid, null, false)!!.use { it.body.readBytes() }
            onMain { a.priv.lock("user") }
            waitFor("lock sent") { phone.lockReasons == listOf("user") }
            assertEquals(before, roots.map(::listing))
            assertNull(onMain { a.priv.mirror })
            assertTrue(m.pictureArrays().isEmpty())
        } finally {
            System.setProperty("user.home", oldHome)
        }
    }

    /** Every file and folder under [root], with sizes. */
    private fun listing(root: Path): List<String> = Files.walk(root).use { s ->
        s.map { p -> "${root.relativize(p)} ${if (Files.isRegularFile(p)) Files.size(p) else -1}" }.sorted().toList()
    }

    private fun locksSent() = phone.requests.count { it.startsWith("POST /v1/lock") }

    @Test fun `a cancel that couldn't be sent goes before the next PIN, and never ends the next scope`() {
        phone.unlockSilent = true
        phone.lockFails = true
        // Long enough for the tap below (1.5 s), short enough for the silent phone to time out.
        val a = app(unlockTimeoutMs = 3_000)
        val hex = clientHex(a)
        type(a, phone.realPin)
        waitFor("no answer") { a.priv.step == PrivateArea.Step.LOCKED && a.priv.message == "No answer from the phone" }
        waitFor("the cancel tried and failed") { locksSent() >= 1 }
        // The phone is back. The owed cancel goes first, before the new /v1/unlock.
        phone.unlockSilent = false
        phone.lockFails = false
        phone.tapAfterMs = 1_500
        type(a, phone.realPin)
        waitFor("pending") { phone.scopeOf(hex) == StubPhone.Scope.PENDING }
        val order = phone.requests.filter { it.startsWith("POST /v1/lock") || it.startsWith("POST /v1/unlock") }
        assertEquals(listOf("POST /v1/unlock", "POST /v1/lock", "POST /v1/lock", "POST /v1/unlock"), order.map { it.substringBeforeLast(' ') })
        assertEquals(listOf("cancel"), phone.lockReasons)
        // The public poll answers meanwhile, and again once open: nothing more is sent.
        onMain { a.refreshNow() }
        waitFor("open") { a.priv.step == PrivateArea.Step.OPEN }
        onMain { a.refreshNow() }
        Thread.sleep(700)
        assertEquals(PrivateArea.Step.OPEN, onMain { a.priv.step })
        assertEquals(StubPhone.Scope.REAL, phone.scopeOf(hex))
        assertEquals(listOf("cancel"), phone.lockReasons)
    }

    @Test fun `a lock owed for an earlier try is dropped once a new PIN went, whatever the public poll does`() {
        phone.unlockSilent = true
        phone.lockFails = true
        val a = app(unlockTimeoutMs = 500)
        val hex = clientHex(a)
        type(a, phone.realPin)
        waitFor("no answer") { a.priv.message == "No answer from the phone" }
        waitFor("the cancel tried and failed") { locksSent() >= 1 }
        // Still failing when the next PIN goes: the owed cancel is tried once more, then dropped.
        phone.unlockSilent = false
        type(a, phone.realPin)
        waitFor("open") { a.priv.step == PrivateArea.Step.OPEN }
        phone.lockFails = false
        onMain { a.refreshNow() }
        Thread.sleep(700)
        onMain { a.refreshNow() }
        Thread.sleep(700)
        assertEquals(PrivateArea.Step.OPEN, onMain { a.priv.step })
        assertEquals(StubPhone.Scope.REAL, phone.scopeOf(hex))
        assertTrue(phone.lockReasons.toString(), phone.lockReasons.isEmpty())
    }

    @Test fun `a phone clock hours off doesn't move the PC's cap, which counts from the 200`() {
        phone.untilShiftMs = -5 * 3_600_000L
        val a = app()
        openReal(a)
        Thread.sleep(2_500)
        assertEquals(PrivateArea.Step.OPEN, onMain { a.priv.step })
        assertTrue(phone.lockReasons.isEmpty())
        onMain { a.priv.lock("user") }

        phone.untilShiftMs = 0
        val b = app(capMs = 1_500)
        openReal(b)
        waitFor("capped", 6_000) { b.priv.step == PrivateArea.Step.LOCKED }
        waitFor("lock sent") { phone.lockReasons == listOf("user", "idle") }
    }

    @Test fun `libVLC can't cache a cover while the private area is open, and its art folder comes back after`() {
        val root = tmp.newFolder("vlc").toPath()
        val old = root.resolve("art/arturl/old/art.jpg")
        Files.createDirectories(old.parent)
        Files.write(old, byteArrayOf(1, 2, 3))
        val a = app(art = VlcArtCache(root))
        openReal(a)
        assertTrue("an empty file stands in for the folder", Files.isRegularFile(root.resolve("art")) && Files.size(root.resolve("art")) == 0L)
        assertTrue(Files.isRegularFile(root.resolve(VlcArtCache.HELD).resolve("arturl/old/art.jpg")))
        // What libVLC's ArtCacheCreateDir and fopen would do: both fail.
        try { Files.createDirectories(root.resolve("art/artistalbum/Me/Trips")); fail("art could be cached") } catch (_: IOException) {}
        try { Files.write(root.resolve("art/arturl/x/art.jpg"), byteArrayOf(9)); fail("art could be cached") } catch (_: IOException) {}
        onMain { a.priv.lock("user") }
        waitFor("art folder back") { Files.isDirectory(root.resolve("art")) && !Files.exists(root.resolve(VlcArtCache.HELD)) }
        assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(old))
    }

    @Test fun `quitting while two pictures hang on a quiet phone still tells the phone at once`() {
        val a = app()
        openReal(a)
        val hold = java.util.concurrent.CountDownLatch(1)
        phone.thumbHold = hold
        try {
            onMain { repeat(2) { a.scope.launch { a.priv.picture(mid) } } }
            waitFor("both pictures asked") { phone.requests.count { it.startsWith("GET /v1/thumb/") } >= 2 }
            val t0 = System.nanoTime()
            onMain { a.quit() }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("quit took $ms ms", ms < PrivateArea.LOCK_WAIT_MS + 1_000)
            assertEquals(listOf("quit"), phone.lockReasons)
        } finally { hold.countDown() }
    }

    @Test fun `the private tab without a phone that serves it says update`() {
        phone.features = listOf("library", "media", "thumb")
        val a = app()
        onMain { a.priv.openPad() }
        assertEquals(PrivateArea.Step.LOCKED, onMain { a.priv.step })
        assertEquals(PrivateArea.UPDATE, onMain { a.priv.message })
        assertNotNull(onMain { a.client })
    }
}
