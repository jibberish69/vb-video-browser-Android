package app.videobrowser.desk.background

import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.store.SyncFolders
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🌙 VB Desk in the background (ROADMAP-5 §1.7) with [StubPhone]: the mailbox, the home-network
 * finder and its sweep, nothing sent away from home, Start with Windows, and a store folder that
 * becomes synced.
 */
class BackgroundTest {
    private val me = DesktopIdentity.create()
    private val phoneId = DesktopIdentity.create()
    private val stubs = ArrayList<StubPhone>()
    private val dir = Files.createTempDirectory("vbdesk-bg")
    private val anyAddress: (InetAddress) -> Boolean = { true }
    private var clock = 1_000_000L
    private val homeNet = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24)
    private val cafe = NetworkId("11:22:33:44:55:66", "10.0.0.0/24", "10.0.0.7", 24)
    @Volatile private var here: NetworkId? = homeNet

    @After fun tearDown() { stubs.forEach { it.close() }; dir.toFile().deleteRecursively() }

    private fun stub(id: DesktopIdentity = phoneId) = StubPhone(id = id).also { it.paired += me.fingerprintHex; stubs += it }
    private fun client(s: StubPhone) = PhoneClient(me, s.phone(), anyAddress)

    /* ---------- the mailbox ---------- */

    @Test fun `the mailbox hands events to their owners in order, and resumes with the right after`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 300))
        ev.queue(me.fingerprintHex, "backup.due", """{"setId":"S1","keep":7}""")
        ev.queue(me.fingerprintHex, "fetch", """{"reqId":"r","fileId":"f","start":0,"end":9}""")
        ev.queue(me.fingerprintHex, "unknown.kind", "{}")
        client(s).use { c ->
            val m = Mailbox.forPhone(c)
            val got = CopyOnWriteArrayList<String>()
            m.own("backup.due") { got += "due ${it.body.str("setId")}" }
            m.own("fetch") { got += "fetch ${it.seq}"; throw IllegalStateException("an owner that fails") }
            assertTrue(m.step())
            assertTrue(m.progress.settle())
            assertEquals(listOf("due S1", "fetch 2"), got)
            assertEquals(3L, m.after)
            assertEquals("run1", m.run)
            // The next poll says what was handled; nothing comes twice.
            assertTrue(m.step())
            assertTrue(m.progress.settle())
            assertEquals(2, got.size)
            assertEquals("run1" to 3L, ev.polls.last())
            ev.queue(me.fingerprintHex, "backup.due", """{"setId":"S2"}""")
            assertTrue(m.step())
            assertTrue(m.progress.settle())
            assertEquals("due S2", got.last())
            assertEquals(4L, m.after)
        }
    }

    @Test fun `a phone that started again resets after`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 200))
        ev.queue(me.fingerprintHex, "backup.due", """{"setId":"A"}""")
        client(s).use { c ->
            val m = Mailbox.forPhone(c)
            val got = CopyOnWriteArrayList<String>()
            m.own("backup.due") { got += it.body.str("setId") }
            m.step()
            assertEquals(1L, m.after)
            ev.restart("run2")
            ev.queue(me.fingerprintHex, "backup.due", """{"setId":"B"}""")
            m.step()
            assertTrue(m.progress.settle())
            assertEquals("run2", m.run)
            assertEquals(listOf("A", "B"), got)
            assertEquals(2L, m.after)
        }
    }

    @Test fun `a phone without a mailbox is asked again only after a long pause`() {
        val s = stub()
        client(s).use { c ->
            val m = Mailbox.forPhone(c)
            assertFalse(m.step())
            assertTrue(m.unsupported)
            assertEquals(300_000L, m.pauseMs())
        }
        val failing = Mailbox(poll = { _, _ -> throw IOException("gone") })
        failing.step()
        assertEquals(2_000L, failing.pauseMs())
        repeat(10) { failing.step() }
        assertEquals(60_000L, failing.pauseMs())
    }

    @Test fun `the mailbox keeps one poll open on its own thread until stopped`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 300))
        client(s).use { c ->
            val m = Mailbox.forPhone(c)
            val got = java.util.concurrent.LinkedBlockingQueue<String>()
            m.own("backup.due") { got += it.body.str("setId") }
            m.start()
            ev.queue(me.fingerprintHex, "backup.due", """{"setId":"live"}""")
            assertEquals("live", got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            m.stop()
            Thread.sleep(700)
            val n = ev.polls.size
            Thread.sleep(700)
            assertEquals(n, ev.polls.size)
        }
    }

    /* ---------- the finder ---------- */

    private fun finder(probe: (String, Int) -> Boolean, sweep: (NetworkId, Int) -> List<Pair<String, Int>> = { _, _ -> emptyList() }, home: HomeNetwork = HomeNetwork(dir, Sealer.Plain)) =
        Finder(probe, { here }, home, now = { clock }, sweepTargets = sweep, allowed = { true })

    private fun pinned(s: StubPhone) = Finder.pinnedProbe(me, s.fp, allowed = anyAddress)

    /** A home network already recorded for [fps] (VB Desk reached the phone here before). */
    private fun recorded(vararg fps: String) = HomeNetwork(dir, Sealer.Plain).apply { for (fp in fps) set(fp, homeNet) }

    @Test fun `on another network nothing is sent at all`() {
        val probes = AtomicInteger()
        val home = HomeNetwork(dir, Sealer.Plain).apply { set("fp", homeNet) }
        val f = finder({ _, _ -> probes.incrementAndGet(); true }, { _, _ -> probes.incrementAndGet(); listOf("x" to 1) }, home)
        val phone = PairedPhone("fp", "P", "192.168.1.20")
        here = cafe
        repeat(20) { clock += Finder.SWEEP_AFTER_MS; assertEquals(Finder.State.AWAY, f.tick(phone).state) }
        assertFalse(f.atHome(phone))
        here = null // can't tell where the PC is: not home either
        assertEquals(Finder.State.AWAY, f.tick(phone).state)
        assertEquals(0, probes.get())
        here = homeNet
        assertTrue(f.atHome(phone))
        assertEquals(Finder.State.FOUND, f.tick(phone).state)
        assertEquals(1, probes.get())
    }

    @Test fun `the last address is probed once a minute, and a refused one starts the sweep after 10 minutes`() {
        val probes = CopyOnWriteArrayList<String>()
        val f = finder({ h, _ -> probes += h; false }, { _, port -> listOf("192.168.1.30" to port) }, recorded("fp"))
        val phone = PairedPhone("fp", "P", "192.168.1.20")
        assertEquals(Finder.State.LOST, f.tick(phone).state)
        assertEquals(Finder.State.LOST, f.tick(phone).state) // not yet a minute
        assertEquals(1, probes.size)
        clock += Finder.PROBE_MS
        f.tick(phone)
        assertEquals(listOf("192.168.1.20", "192.168.1.20"), probes)
        clock += Finder.SWEEP_AFTER_MS
        f.tick(phone)
        assertEquals(listOf("192.168.1.20", "192.168.1.20", "192.168.1.20", "192.168.1.30"), probes)
        // No second sweep for another 10 minutes.
        clock += Finder.PROBE_MS
        f.tick(phone)
        assertEquals(5, probes.size)
    }

    @Test fun `a sweep answer with the wrong fingerprint is ignored, the pinned phone is found`() {
        val impostor = stub(DesktopIdentity.create())
        val mine = stub()
        val gone = PairedPhone(mine.phone().fp, "P", "127.0.0.1", 1) // nothing listens on port 1
        val probe = pinned(mine)
        // Both answer TLS; only one shows the pinned certificate.
        assertFalse(probe("127.0.0.1", impostor.port))
        assertTrue(probe("127.0.0.1", mine.port))
        val f = finder(probe, { _, _ -> listOf("127.0.0.1" to impostor.port, "127.0.0.1" to mine.port) }, recorded(gone.fp))
        f.tick(gone)
        clock += Finder.SWEEP_AFTER_MS
        val r = f.tick(gone)
        assertEquals(Finder.State.FOUND, r.state)
        assertTrue(r.moved)
        assertEquals(mine.port, r.port)
        // Nothing but a handshake reached either: no request at all.
        assertTrue(impostor.requests.isEmpty())
        assertTrue(mine.requests.isEmpty())
    }

    @Test fun `only a slash 24 or smaller is swept, never the PC itself`() {
        val t = Finder.slash24(NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24), 39418)
        assertEquals(253, t.size)
        assertFalse("192.168.1.10" to 39418 in t)
        assertEquals("192.168.1.1" to 39418, t.first())
        assertEquals("192.168.1.254" to 39418, t.last())
        assertTrue(Finder.slash24(NetworkId("aa:bb:cc:dd:ee:01", "10.0.0.0/16", "10.0.4.2", 16), 39418).isEmpty())
        assertTrue(Finder.slash24(NetworkId("aa:bb:cc:dd:ee:01", "8.8.8.0/24", "8.8.8.9", 24), 39418).isEmpty())
    }

    @Test fun `reaching the phone records this network as home`() {
        val home = HomeNetwork(dir, Sealer.Plain)
        val probes = AtomicInteger()
        val f = finder({ _, _ -> probes.incrementAndGet(); true }, home = home)
        val phone = PairedPhone("fp", "P", "192.168.1.20")
        // Nothing recorded yet: the background sends nothing; VB Desk's own first contact may go.
        assertFalse(f.atHome(phone))
        assertTrue(f.mayTalk(phone))
        assertEquals(Finder.State.UNKNOWN, f.tick(phone).state)
        assertEquals(0, probes.get())
        f.reached(phone)
        assertEquals(NetworkId(homeNet.gatewayMac, homeNet.network), HomeNetwork(dir, Sealer.Plain).get("fp"))
        assertTrue(f.atHome(phone))
        clock += Finder.PROBE_MS
        assertEquals(Finder.State.FOUND, f.tick(phone).state)
        assertEquals(1, probes.get())
        here = cafe
        assertFalse(f.atHome(phone))
        assertFalse(f.mayTalk(phone))
    }

    @Test fun `with no home recorded the background never probes or sweeps, on any network`() {
        val probes = CopyOnWriteArrayList<String>()
        val sweeps = AtomicInteger()
        val f = finder({ h, _ -> probes += h; false }, { _, port -> sweeps.incrementAndGet(); listOf("10.0.0.30" to port) })
        val phone = PairedPhone("fp", "P", "10.0.0.20")
        here = cafe // a laptop opened in a cafe, the first run after pairing
        // The phone can't be reached for 11 minutes, ticked every 5 s.
        repeat((11 * 60_000 / 5_000).toInt()) { clock += 5_000; assertEquals(Finder.State.UNKNOWN, f.tick(phone).state) }
        assertTrue(probes.isEmpty())
        assertEquals(0, sweeps.get())
        // And the background around it keeps no mailbox polling either.
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        client(s).use { c ->
            val bg = Background(finder(pinned(s)), autoPoll = true)
            bg.attach(c, s.phone())
            repeat(3) { clock += Finder.SWEEP_AFTER_MS; bg.tick() }
            assertNull(bg.mailbox)
            assertEquals(Background.Status.IDLE, bg.status)
            Thread.sleep(200)
            assertTrue(ev.polls.isEmpty())
            assertTrue(s.requests.isEmpty())
            bg.stop()
        }
    }

    @Test fun `hidden in the tray VB Desk's own requests follow the background's rule, shown they go`() {
        val s = stub()
        val fp = s.phone().fp
        val home = HomeNetwork(dir, Sealer.Plain)
        val bg = Background(finder(pinned(s), home = home), autoPoll = false)
        val own = OwnRequests(bg)
        // Started with Windows, hidden, the first run after this update: no home recorded yet.
        own.shown = false
        here = cafe
        own.client(me, s.phone(), anyAddress).use { c ->
            try { c.library(null); org.junit.Assert.fail() } catch (_: PhoneClient.Away) {}
            assertTrue(s.requests.isEmpty())
            // The owner opens the window: the window's request goes, and records where home is.
            own.shown = true
            c.library(null)
            assertEquals(1, s.requests.size)
            assertEquals(cafe.network, home.get(fp)!!.network)
        }
        // Hidden again, on another network than the recorded one: nothing goes.
        here = homeNet
        own.shown = false
        own.client(me, s.phone(), anyAddress).use { c ->
            try { c.call("GET", "/v1/library?area=public"); org.junit.Assert.fail() } catch (_: PhoneClient.Away) {}
            assertEquals(1, s.requests.size)
        }
        // Hidden on the recorded network: it goes.
        here = cafe
        own.client(me, s.phone(), anyAddress).use { c ->
            c.library(null)
            assertEquals(2, s.requests.size)
        }
        bg.stop()
    }

    @Test fun `the client gate reads the network at most every 2 s, and home is recorded at most every 10 s`() {
        val reads = AtomicInteger()
        val home = recorded("fp")
        val f = Finder({ _, _ -> false }, { reads.incrementAndGet(); here }, home, now = { clock }, allowed = { true })
        val bg = Background(f, autoPoll = false)
        val phone = PairedPhone("fp", "P", "192.168.1.20")
        var t = 0L
        val gate = bg.gateFor(phone, now = { t })
        assertTrue(gate())
        val after = reads.get()
        repeat(50) { assertTrue(gate()) }
        assertEquals(after, reads.get())
        here = cafe
        t += Background.GATE_MS
        assertFalse(gate())
        // The clock going back (a time change) asks again too.
        here = homeNet
        t -= 10
        assertTrue(gate())
        val answers = bg.answersFrom(phone, now = { t })
        val before = reads.get()
        repeat(50) { answers() }
        assertEquals(before + 1, reads.get())
        t += Background.REACHED_MS
        answers()
        assertEquals(before + 2, reads.get())
    }

    /* ---------- all of it together ---------- */

    @Test fun `reconnect after the phone drops and comes back at a new address`() {
        val first = stub()
        first.serveEvents(StubPhone.StubEvents(waitMs = 200))
        // The same phone (same key) at another address after a new DHCP lease.
        val second = stub()
        second.serveEvents(StubPhone.StubEvents(waitMs = 200))
        val moved = CopyOnWriteArrayList<Pair<String, Int>>()
        val f = finder(pinned(first), { _, _ -> listOf("127.0.0.1" to first.port + 0, "127.0.0.1" to second.port) }, recorded(first.phone().fp))
        val phone = first.phone()
        var c = client(first)
        val bg = Background(f, onMoved = { _, host -> moved += host to 0 }, autoPoll = false)
        bg.attach(c, phone)
        bg.tick()
        assertTrue(bg.mailbox!!.step())
        assertEquals(Finder.State.FOUND, f.state)
        // The phone leaves that address.
        first.close()
        assertFalse(bg.mailbox!!.step())
        clock += Finder.PROBE_MS
        bg.tick()
        assertEquals(Background.Status.LOOKING, bg.status)
        assertTrue(moved.isEmpty())
        clock += Finder.SWEEP_AFTER_MS
        bg.tick()
        assertEquals(listOf("127.0.0.1" to 0), moved)
        assertNull(bg.mailbox)
        // VB Desk moves there: a new client, and the mailbox runs again.
        c.close()
        c = client(second)
        bg.attach(c, second.phone())
        bg.tick()
        assertTrue(bg.mailbox!!.step())
        bg.stop(); c.close()
    }

    @Test fun `away from home the mailbox stops and nothing reaches the phone`() {
        val s = stub()
        s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        val home = recorded(s.phone().fp)
        val f = finder(pinned(s), home = home)
        client(s).use { c ->
            val bg = Background(f, autoPoll = false)
            bg.attach(c, s.phone())
            bg.tick()
            assertTrue(bg.mailbox!!.step())
            assertEquals(homeNet.network, home.get(s.phone().fp)!!.network)
            bg.mailbox!!.stop()
            here = cafe
            bg.tick()
            assertEquals(Background.Status.AWAY, bg.status)
            assertNull(bg.mailbox)
            val before = s.requests.size
            repeat(5) { clock += Finder.SWEEP_AFTER_MS; bg.tick() }
            Thread.sleep(300)
            assertEquals(before, s.requests.size)
            bg.stop()
        }
    }

    /* ---------- review fixes: the gate, resuming, slow owners, forgetting, the tray ---------- */

    @Test fun `a mailbox polling on its own sends nothing once the PC is on another network`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 150))
        val home = recorded(s.phone().fp)
        val f = finder(pinned(s), home = home)
        client(s).use { c ->
            val bg = Background(f, autoPoll = true)
            bg.attach(c, s.phone())
            bg.tick()
            val until = System.currentTimeMillis() + 5_000
            while (ev.polls.size < 3 && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(ev.polls.size >= 3)
            assertEquals(homeNet.network, home.get(s.phone().fp)!!.network)
            // The PC moves to the cafe's network, and no tick comes to stop the mailbox.
            here = cafe
            Thread.sleep(400) // the poll in flight comes back
            val before = s.requests.count { it.contains("/v1/events") }
            Thread.sleep(Mailbox.GATE_MS + 1_000)
            assertEquals(before, s.requests.count { it.contains("/v1/events") })
            assertTrue(bg.mailbox!!.held)
            assertFalse(bg.mayTalk(s.phone()))
            bg.stop()
        }
    }

    @Test fun `away and home again, the new mailbox resumes and no event comes twice`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        ev.queue(me.fingerprintHex, "backup.due", """{"setId":"S1"}""")
        ev.queue(me.fingerprintHex, "store.delete", """{"store":"offload","fileId":"f"}""")
        val f = finder(pinned(s), home = recorded(s.phone().fp))
        client(s).use { c ->
            val bg = Background(f, autoPoll = false)
            val got = CopyOnWriteArrayList<Long>()
            bg.own("backup.due") { got += it.seq }
            bg.own("store.delete") { got += it.seq }
            bg.attach(c, s.phone())
            bg.tick()
            val first = bg.mailbox!!
            assertTrue(first.step())
            assertTrue(first.progress.settle())
            assertEquals(listOf(1L, 2L), got)
            // Away before the next poll could tell the phone what was handled.
            here = cafe
            bg.tick()
            assertNull(bg.mailbox)
            here = homeNet
            bg.tick()
            val second = bg.mailbox!!
            assertNotSame(first, second)
            ev.queue(me.fingerprintHex, "backup.due", """{"setId":"S3"}""")
            assertTrue(second.step())
            assertTrue(second.progress.settle())
            assertEquals("run1" to 2L, ev.polls.last())
            assertEquals(listOf(1L, 2L, 3L), got)
            // The first one, were it still finishing a poll, hands nothing over (and sends nothing).
            val polls = ev.polls.size
            assertFalse(first.step())
            assertEquals(polls, ev.polls.size)
            bg.stop()
        }
    }

    @Test fun `a stopped mailbox never starts again`() {
        val polls = AtomicInteger()
        val m = Mailbox(poll = { _, _ -> polls.incrementAndGet(); throw IOException("gone") }, sleep = { Thread.sleep(10) })
        m.stop()
        m.start()
        Thread.sleep(200)
        assertEquals(0, polls.get())
        assertFalse(m.running)
    }

    @Test fun `an attach while a mailbox is being made never leaves it polling`() {
        val s = stub()
        s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        client(s).use { c ->
            lateinit var bg: Background
            var made: Mailbox? = null
            var other: Thread? = null
            bg = Background(finder(pinned(s), home = recorded(s.phone().fp)), mailboxFor = { cl, progress, gate ->
                // Another thread moves VB Desk to no phone right while the mailbox is made.
                other = Thread { bg.attach(null, null) }.apply { start() }
                Thread.sleep(100)
                Mailbox.forPhone(cl, progress, gate).also { made = it }
            }, autoPoll = true)
            bg.attach(c, s.phone())
            bg.tick()
            other!!.join(5_000)
            assertNull(bg.mailbox)
            assertFalse(made!!.running)
            bg.stop()
        }
    }

    @Test fun `a slow owner never holds up the next poll, and each type keeps its order`() {
        val s = stub()
        val ev = s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        ev.queue(me.fingerprintHex, "fetch", """{"n":1}""")
        client(s).use { c ->
            val m = Mailbox.forPhone(c)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val order = CopyOnWriteArrayList<Long>()
            m.own("fetch") { started.countDown(); release.await(5, TimeUnit.SECONDS); order += it.seq }
            val t0 = System.nanoTime()
            assertTrue(m.step())
            assertTrue(started.await(2, TimeUnit.SECONDS))
            ev.queue(me.fingerprintHex, "fetch", """{"n":2}""")
            ev.queue(me.fingerprintHex, "fetch", """{"n":3}""")
            // The owner is still at work on the first; the poll goes out anyway, and says so.
            assertTrue(m.step())
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
            assertEquals("run1" to 1L, ev.polls.last())
            assertEquals(3L, m.after)
            release.countDown()
            assertTrue(m.progress.settle())
            assertEquals(listOf(1L, 2L, 3L), order)
        }
    }

    @Test fun `forgetting the phone forgets its home network`() {
        val s = stub()
        s.serveEvents(StubPhone.StubEvents(waitMs = 100))
        val home = recorded(s.phone().fp)
        val f = finder(pinned(s), home = home)
        val fp = s.phone().fp
        client(s).use { c ->
            val bg = Background(f, autoPoll = false)
            bg.attach(c, s.phone())
            bg.tick()
            assertTrue(bg.mailbox!!.step())
            assertEquals(homeNet.network, home.get(fp)!!.network)
            // A new client for the same phone (a new address) keeps it.
            client(s).use { c2 ->
                bg.attach(c2, s.phone())
                assertEquals(homeNet.network, home.get(fp)!!.network)
                // Forgotten: VB Desk has no phone now.
                bg.attach(null, null)
            }
            assertNull(home.get(fp))
            assertNull(HomeNetwork(dir, Sealer.Plain).get(fp))
            bg.stop()
        }
    }

    @Test fun `in the tray the window composes nothing, so no wall tile keeps playing`() {
        val main = Files.readString(Path.of("src/main/kotlin/app/videobrowser/desk/Main.kt"))
        assertTrue(main.contains("if (shown) CompositionLocalProvider(LocalFullScreen provides full) { Shell(app, ui, chrome.backups, chrome.jobs, chrome.offload) }"))
        assertEquals(1, Regex("""Shell\(app, ui, """).findAll(main).count())
        // Leaving the composition lets every tile go: each one is released when its screen goes.
        val player = Files.readString(Path.of("src/main/kotlin/app/videobrowser/desk/PlayerScreen.kt"))
        assertTrue(player.contains("DisposableEffect(tile) { onDispose { players.unregister(tile) } }"))
    }

    /* ---------- Start with Windows ---------- */

    private class FakeRun : Autostart.Registry {
        val values = HashMap<String, String>()
        val writes = AtomicInteger()
        override fun read(name: String) = values[name]
        override fun write(name: String, value: String) { writes.incrementAndGet(); values[name] = value }
        override fun delete(name: String) { values.remove(name) }
    }

    @Test fun `the Run value is written only while the setting is on`() {
        val reg = FakeRun()
        val a = Autostart(reg) { "\"C:\\Program Files\\VB Desk\\VB Desk.exe\"" }
        assertTrue(a.apply(false))
        assertTrue(reg.values.isEmpty())
        assertEquals(0, reg.writes.get())
        assertTrue(a.apply(true))
        assertEquals("\"C:\\Program Files\\VB Desk\\VB Desk.exe\" --background", reg.values[Autostart.VALUE])
        assertTrue(a.isOn())
        a.apply(true)
        assertEquals(1, reg.writes.get()) // already right: not written again
        // VB Desk moved: the value is put right.
        Autostart(reg) { "\"D:\\VB Desk\\VB Desk.exe\"" }.apply(true)
        assertEquals("\"D:\\VB Desk\\VB Desk.exe\" --background", reg.values[Autostart.VALUE])
        assertTrue(a.apply(false))
        assertFalse(a.isOn())
        assertTrue(reg.values.isEmpty())
    }

    @Test fun `a development run or another system never writes a Run value`() {
        val reg = FakeRun()
        assertFalse(Autostart(reg) { null }.apply(true))
        assertTrue(reg.values.isEmpty())
        val none = Autostart(null)
        assertFalse(none.supported)
        assertFalse(none.apply(true))
        assertTrue(none.apply(false))
        assertFalse(none.isOn())
    }

    /* ---------- the store folder ---------- */

    @Test fun `a store folder that becomes synced pauses the store`() {
        val homeDir = Files.createDirectories(dir.resolve("user"))
        val store = Files.createDirectories(homeDir.resolve("Videos").resolve("VB Store"))
        var oneDrive: String? = null
        val sync = SyncFolders(env = { if (it == "OneDrive") oneDrive else null }, userHome = homeDir, driveRoots = { emptyList() }, ignoreCase = false)
        val bg = Background(finder({ _, _ -> false }), sync = sync, autoPoll = false)
        assertTrue(bg.storeAllowed(store))
        // OneDrive now backs up the Videos folder.
        oneDrive = homeDir.resolve("Videos").toString()
        assertFalse(bg.storeAllowed(store))
        assertEquals("OneDrive", sync.syncedBy(store))
    }

    @Test fun `cloud folders are refused, by tool`() {
        val homeDir = Files.createDirectories(dir.resolve("u"))
        val appData = Files.createDirectories(dir.resolve("appdata"))
        val box = Files.createDirectories(dir.resolve("Work Box"))
        Files.createDirectories(appData.resolve("Dropbox"))
        Files.writeString(appData.resolve("Dropbox").resolve("info.json"), """{"personal":{"path":"${box.toString().replace("\\", "\\\\")}","host":1}}""")
        val gDrive = Files.createDirectories(dir.resolve("G").resolve("My Drive"))
        val marked = Files.createDirectories(dir.resolve("elsewhere").resolve("Team"))
        Files.writeString(dir.resolve("elsewhere").resolve(".dropbox"), "")
        val sync = SyncFolders(
            env = { mapOf("APPDATA" to appData.toString(), "OneDriveCommercial" to dir.resolve("OneDrive - Work").toString())[it] },
            userHome = homeDir, driveRoots = { listOf(dir.resolve("G")) }, ignoreCase = false,
        )
        assertEquals("Dropbox", sync.syncedBy(box.resolve("VB").resolve("Store")))
        assertEquals("Google Drive", sync.syncedBy(gDrive.resolve("x")))
        assertEquals("OneDrive", sync.syncedBy(dir.resolve("OneDrive - Work").resolve("a")))
        assertEquals("iCloud Drive", sync.syncedBy(homeDir.resolve("iCloudDrive").resolve("b")))
        assertEquals("Dropbox", sync.syncedBy(marked))
        assertNull(sync.syncedBy(Files.createDirectories(dir.resolve("plain").resolve("Store"))))
        // A name that only starts like a synced folder isn't inside it.
        assertNull(sync.syncedBy(dir.resolve("Work Boxes")))
    }

    @Test fun `on Windows folder names compare without case`() {
        val homeDir = Files.createDirectories(dir.resolve("h"))
        val sync = SyncFolders(env = { if (it == "OneDrive") homeDir.resolve("OneDrive").toString() else null }, userHome = homeDir, driveRoots = { emptyList() }, ignoreCase = true)
        assertEquals("OneDrive", sync.syncedBy(homeDir.resolve("ONEDRIVE").resolve("store")))
    }
}
