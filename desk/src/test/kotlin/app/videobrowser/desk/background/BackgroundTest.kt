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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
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
            assertEquals(listOf("due S1", "fetch 2"), got)
            assertEquals(3L, m.after)
            assertEquals("run1", m.run)
            // The next poll says what was handled; nothing comes twice.
            assertTrue(m.step())
            assertEquals(2, got.size)
            assertEquals("run1" to 3L, ev.polls.last())
            // A mailbox made again (VB Desk reconnected) starts from scratch and the phone gives what it still holds.
            ev.queue(me.fingerprintHex, "backup.due", """{"setId":"S2"}""")
            assertTrue(m.step())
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
        val f = finder({ h, _ -> probes += h; false }, { _, port -> listOf("192.168.1.30" to port) })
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
        val f = finder(probe, { _, _ -> listOf("127.0.0.1" to impostor.port, "127.0.0.1" to mine.port) })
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
        val f = finder({ _, _ -> true }, home = home)
        val phone = PairedPhone("fp", "P", "192.168.1.20")
        assertTrue(f.atHome(phone)) // nothing recorded yet: the last address only
        f.tick(phone)
        assertEquals(NetworkId(homeNet.gatewayMac, homeNet.network), HomeNetwork(dir, Sealer.Plain).get("fp"))
        here = cafe
        assertFalse(f.atHome(phone))
    }

    /* ---------- all of it together ---------- */

    @Test fun `reconnect after the phone drops and comes back at a new address`() {
        val first = stub()
        first.serveEvents(StubPhone.StubEvents(waitMs = 200))
        // The same phone (same key) at another address after a new DHCP lease.
        val second = stub()
        second.serveEvents(StubPhone.StubEvents(waitMs = 200))
        val moved = CopyOnWriteArrayList<Pair<String, Int>>()
        val f = finder(pinned(first), { _, _ -> listOf("127.0.0.1" to first.port + 0, "127.0.0.1" to second.port) })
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
        val home = HomeNetwork(dir, Sealer.Plain)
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
