package app.videobrowser.player

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskConfirm
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskServerHolder
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightRunner
import app.videobrowser.player.jobs.NightState
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.jobs.StoreWindow
import app.videobrowser.player.jobs.UserTransferJob
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.desk.ScopeState
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🌙 The store window's server (docs/ROADMAP-5.md §1.6.3) over real TLS: `Mode.STORE_ONLY` serves
 * only `hello` and the store-only routes, and only to the store PC; every other paired device is
 * answered as if unpaired. One server, handed over between Desktop access and the window
 * ([DeskServerHolder]). And §1.9: background requests never keep a private scope open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskStoreOnlyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val plain = object : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }
    private val phone = DeskIdentity.software("VB-TEST")
    private val storePc = DeskIdentity.software("VB Desk STORE")
    private val otherPc = DeskIdentity.software("VB Desk OTHER")
    private val stranger = DeskIdentity.software("VB Desk STRANGER")
    private val pub = VideoRef("content://media/external/video/media/1", "holiday.mp4", 3000, 93_000)
    private val priv = VideoRef("content://media/external/video/media/2", "secret.mp4", 300_000, 5000)
    private val privData = ByteArray(300_000) { (it * 13).toByte() }

    /** Added to the scopes' clock: time passing without waiting for it. */
    @Volatile private var skew = 0L
    private val scopes = DeskScopes(clock = { System.nanoTime() / 1_000_000 + skew })
    private lateinit var pairing: DeskPairing
    @Volatile private var storeId: String? = null
    private val servers = ArrayList<DeskServer>()

    /** One public and one private video. */
    private object Lib : DeskServer.Library {
        lateinit var pub: VideoRef
        lateinit var priv: VideoRef
        lateinit var privData: ByteArray
        private fun v(r: VideoRef) = DeskSnapshot.Video(r, false, 0, 1, 0, 0f, emptyList(), Look(), emptyList(), emptyList(), emptyList(), "")
        override fun snapshot() = DeskSnapshot.Public(listOf(v(pub)), emptyList(), emptyList())
        override fun isPublic(ref: VideoRef) = ref.key == pub.key
        override fun privateSnapshot(viewer: Store.Viewer) =
            DeskSnapshot.Private(if (viewer.decoy) emptyList() else listOf(v(priv)), emptyList(), emptyList(), emptyList())
        override fun isPrivateNow(ref: VideoRef) = ref.key == priv.key
        override fun open(ref: VideoRef): HttpCore.Source? = if (ref.key != priv.key) null else object : HttpCore.Source {
            override val size = privData.size.toLong()
            override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                if (pos >= size) return -1
                val n = minOf(len.toLong(), size - pos).toInt()
                System.arraycopy(privData, pos.toInt(), buf, 0, n)
                return n
            }
            override fun close() {}
        }
        override fun thumb(ref: VideoRef, atMs: Long, w: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)
        override fun addListener(l: () -> Unit) {}
        override fun removeListener(l: () -> Unit) {}
    }

    /** A registry route for tests: answers 200 "ok <feature>". */
    private class Probe(override val feature: String, override val storeOnly: Boolean, val path: String = "/v1/$feature/plan") : DeskRoute {
        val calls = AtomicInteger()
        override val bodyCap = 0L
        override fun matches(method: String, path: String) = method == "GET" && path == this.path
        override fun handle(call: DeskCall): Boolean { calls.incrementAndGet(); return call.send(200, "ok $feature".toByteArray(), "text/plain") }
    }

    private val backup = Probe("backup", storeOnly = true)
    private val ops = Probe("ops", storeOnly = false, path = "/v1/ops")
    /** How often a PIN was looked at. */
    private val classified = AtomicInteger()
    private val pins = object : DeskServer.Pins {
        override fun ready() = true
        override fun classify(pin: String): PinKind { classified.incrementAndGet(); return PinKind.REAL }
        override fun failed(now: Long) {}
        override fun succeeded() {}
        override fun waitMs(now: Long) = 0L
        override fun noteWrong(now: Long, label: String) {}
    }

    private fun server(mode: DeskServer.Mode, s: DeskScopes = scopes): DeskServer =
        DeskServer(phone, pairing, Lib, scopes = s, pins = pins, routes = listOf(backup, ops), storePc = { storeId }, mode = mode)
            .also { it.peerCheck = { _, _ -> true }; servers += it }

    private fun setUp(mode: DeskServer.Mode): DeskServer {
        Lib.pub = pub; Lib.priv = priv; Lib.privData = privData
        pairing = DeskPairing(tmp.newFile("devices.bin").also { it.delete() }, plain)
        // Both PCs are paired (on a full server, as the owner does it), then the first is picked as the store PC.
        val full = server(DeskServer.Mode.FULL)
        full.start(InetAddress.getByName("127.0.0.1"), 0)
        for (id in listOf(storePc, otherPc)) pair(full, id)
        full.stop()
        storeId = pairing.byFingerprint(storePc.fingerprintHex)!!.id
        return server(mode).also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
    }

    @After fun tearDown() { servers.forEach { runCatching { it.stop() } }; DeskServerHolder.resetForTest() }

    private fun pair(s: DeskServer, id: DeskIdentity) {
        val c = Client(s, id)
        val code = pairing.newCode()
        val body = JSONObject().put("v", 1).put("name", if (id === storePc) "VB Desk on STORE" else "VB Desk on OTHER")
            .put("proof", DeskMath.b64u(DeskMath.desktopProof(code, c.seenPhoneFp!!, id.fingerprint))).toString().toByteArray()
        assertEquals(200, c.request("POST", "/v1/pair", mapOf("Content-Type" to "application/json"), body).code)
        c.close()
    }

    private fun code(r: Response) = r.json.getJSONObject("error").getString("code")

    @Test fun storeOnlyServesItsRoutesToTheStorePcOnly() {
        val s = setUp(DeskServer.Mode.STORE_ONLY)
        val store = Client(s, storePc)
        val other = Client(s, otherPc)
        val nobody = Client(s, stranger)

        // The store PC: paired, the same features as ever, its store-only route.
        val hello = store.request("GET", "/v1/hello").json
        assertTrue(hello.getBoolean("paired"))
        assertEquals(storeId, hello.getJSONObject("device").getString("id"))
        assertEquals(features(), (0 until hello.getJSONArray("features").length()).map { hello.getJSONArray("features").getString(it) })
        assertEquals("ok backup", String(store.request("GET", "/v1/backup/plan").body))
        // Nothing else: the server's own routes and the other routes are an unknown path's 404.
        val unknown = store.request("GET", "/v1/nothing").bytes
        for (path in listOf("/v1/ops", "/v1/library?area=public", "/v1/library?area=private", "/v1/changes?since=x", "/v1/media/AAAAAAAAAAAAAAAAAAAAAA", "/v1/thumb/AAAAAAAAAAAAAAAAAAAAAA")) {
            assertEquals(path, unknown, store.request("GET", path).bytes)
        }
        assertEquals(0, ops.calls.get())
        // No unlock in the window: the PIN is never looked at, and no scope starts.
        val unlock = store.request("POST", "/v1/unlock", mapOf("Content-Type" to "application/json"), "{\"v\":1,\"pin\":\"1234\"}".toByteArray())
        assertEquals(404, unlock.code)
        assertEquals(0, classified.get())
        assertEquals(ScopeState.NONE, scopes.state(storePc.fingerprintHex, storeId!!))

        // Another paired PC is a stranger now: the very bytes a stranger gets.
        val otherHello = other.request("GET", "/v1/hello")
        val nobodyHello = nobody.request("GET", "/v1/hello")
        assertFalse(otherHello.json.getBoolean("paired"))
        assertEquals(nobodyHello.bytes, otherHello.bytes)
        for (path in listOf("/v1/backup/plan", "/v1/library?area=public", "/v1/ops", "/v1/nothing")) {
            val a = other.request("GET", path)
            assertEquals(path, 401, a.code)
            assertEquals("not_paired", code(a))
            assertEquals(path, nobody.request("GET", path).bytes, a.bytes)
        }
        assertEquals("only the store PC's call reached the route", 1, backup.calls.get())
        // Pairing isn't open in the window either.
        assertEquals(401, nobody.request("POST", "/v1/pair", mapOf("Content-Type" to "application/json"), "{}".toByteArray()).code)
        listOf(store, other, nobody).forEach { it.close() }
    }

    @Test fun onlyTheStorePcIsToldWhichOfItsFilesAStoredVideoIs() {
        val s = setUp(DeskServer.Mode.FULL)
        Lib.pub = pub.asStored("0123456789abcdef0123456789abcdef")
        val store = Client(s, storePc)
        val other = Client(s, otherPc)
        fun video(c: Client) = c.request("GET", "/v1/library?area=public").json.getJSONArray("videos").getJSONObject(0)
        assertEquals("0123456789abcdef0123456789abcdef", video(store).getString("storeId"))
        assertTrue(video(other).getBoolean("stored"))
        assertFalse(video(other).has("storeId"))
        // Another PC keeps them from now on: what was kept for each PC's answer isn't used again.
        storeId = pairing.byFingerprint(otherPc.fingerprintHex)!!.id
        assertFalse(video(store).has("storeId"))
        assertTrue(video(other).has("storeId"))
        listOf(store, other).forEach { it.close() }
    }

    @Test fun withNoStorePcPickedNobodyIsServed() {
        val s = setUp(DeskServer.Mode.STORE_ONLY)
        storeId = null
        val c = Client(s, storePc)
        assertFalse(c.request("GET", "/v1/hello").json.getBoolean("paired"))
        assertEquals(401, c.request("GET", "/v1/backup/plan").code)
        c.close()
    }

    @Test fun aFullServerServesStoreOnlyRoutesTooAndEveryPairedPc() {
        val s = setUp(DeskServer.Mode.FULL)
        val other = Client(s, otherPc)
        assertEquals("ok backup", String(other.request("GET", "/v1/backup/plan").body))
        assertEquals("ok ops", String(other.request("GET", "/v1/ops").body))
        assertEquals(200, other.request("GET", "/v1/library?area=public").code)
        other.close()
    }

    @Test fun switchingModesKeepsTheSocketAndTheStorePcsConnection() {
        val s = setUp(DeskServer.Mode.STORE_ONLY)
        val port = s.port
        val store = Client(s, storePc)
        val other = Client(s, otherPc)
        assertEquals(401, other.request("GET", "/v1/library?area=public").code)
        // Desktop access takes over: the same port, the same connections, everything served.
        s.switchTo(DeskServer.Mode.FULL)
        assertEquals(port, s.port)
        assertEquals(200, store.request("GET", "/v1/library?area=public").code)
        assertEquals(200, other.request("GET", "/v1/library?area=public").code)
        // A scope opens on the other PC; then Desktop access is turned off while the window still needs the server.
        val otherDev = pairing.byFingerprint(otherPc.fingerprintHex)!!
        scopes.confirm(scopes.begin(otherDev.fp, otherDev.id, PinKind.REAL)!!.token)
        assertEquals(ScopeState.REAL, scopes.state(otherDev.fp, otherDev.id))
        s.switchTo(DeskServer.Mode.STORE_ONLY)
        assertEquals("every private scope ends first", ScopeState.NONE, scopes.state(otherDev.fp, otherDev.id))
        assertTrue("the other PC's connection is closed", other.closedByServer())
        assertEquals("the store PC's goes on", "ok backup", String(store.request("GET", "/v1/backup/plan").body))
        assertEquals(port, s.port)
        store.close()
    }

    @Test fun oneServerIsHandedOverBetweenTheWindowAndDesktopAccess() {
        setUp(DeskServer.Mode.FULL).stop()
        val made = AtomicInteger()
        val holder = DeskServerHolder(scopes) { sc -> made.incrementAndGet(); server(DeskServer.Mode.FULL, sc) }
        val lo = InetAddress.getByName("127.0.0.1")
        // The window opens first: its own store-only server.
        val w = holder.acquire(DeskServerHolder.User.WINDOW, lo, 24, 0)
        assertEquals(DeskServer.Mode.STORE_ONLY, w.mode)
        val store = Client(w, storePc)
        assertEquals("ok backup", String(store.request("GET", "/v1/backup/plan").body))
        // Desktop access is turned on: it takes over the very server, on the same socket.
        val d = holder.acquire(DeskServerHolder.User.SERVICE, lo, 24, 0)
        assertSame(w, d)
        assertEquals(1, made.get())
        assertEquals(DeskServer.Mode.FULL, d.mode)
        assertEquals(200, store.request("GET", "/v1/library?area=public").code)
        // The window ends: the server stays up for Desktop access.
        holder.release(DeskServerHolder.User.WINDOW)
        assertTrue(d.running)
        assertEquals(DeskServer.Mode.FULL, d.mode)
        // A window opening now only uses it, and leaves it running.
        assertSame(d, holder.join(DeskServerHolder.User.WINDOW))
        assertEquals(DeskServer.Mode.FULL, d.mode)
        // Desktop access off while the window still needs it: store-only again, without its confirmer.
        d.confirmer = object : DeskServer.Confirmer {
            override fun ask(device: DeskPairing.Device, token: ByteArray) {}
            override fun dismiss(device: DeskPairing.Device) {}
        }
        holder.release(DeskServerHolder.User.SERVICE)
        assertTrue(d.running)
        assertEquals(DeskServer.Mode.STORE_ONLY, d.mode)
        assertSame(DeskServer.Confirmer.None, d.confirmer)
        assertEquals("ok backup", String(store.request("GET", "/v1/backup/plan").body))
        // The last one out stops it.
        holder.release(DeskServerHolder.User.WINDOW)
        assertFalse(d.running)
        assertEquals(null, holder.current())
        assertEquals(null, holder.join(DeskServerHolder.User.WINDOW))
        store.close()
    }

    @Test fun desktopAccessMovesTheServerWhenItsAddressChangesAndOthersNeverDo() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        val lo = InetAddress.getByName("127.0.0.1")
        val a = holder.acquire(DeskServerHolder.User.SERVICE, lo, 24, 0)
        assertSame("a window takes it where it is", a, holder.acquire(DeskServerHolder.User.WINDOW, lo, 8, 0))
        val b = holder.acquire(DeskServerHolder.User.SERVICE, lo, 16, 0)
        assertNotSame("the Wi-Fi changed: moved", a, b)
        assertFalse(a.running)
        assertTrue(b.running)
        assertEquals(setOf(DeskServerHolder.User.SERVICE, DeskServerHolder.User.WINDOW), holder.users())
        holder.release(DeskServerHolder.User.SERVICE)
        holder.release(DeskServerHolder.User.WINDOW)
        assertFalse(b.running)
    }

    @Test fun aPortInUseLeavesNothingHeld() {
        setUp(DeskServer.Mode.FULL).stop()
        val taken = java.net.ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        val r = runCatching { holder.acquire(DeskServerHolder.User.WINDOW, InetAddress.getByName("127.0.0.1"), 24, taken.localPort) }
        assertTrue(r.isFailure)
        assertEquals(emptySet<DeskServerHolder.User>(), holder.users())
        assertEquals(null, holder.current())
        taken.close()
    }

    /* ---------- counted holds, and the network watched without Desktop access ---------- */

    private val lo: InetAddress get() = InetAddress.getByName("127.0.0.1")
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** A watch for tests: each one started, its address, whether it's stopped, and its lost call. */
    private class Watch(val at: InetAddress, val lost: () -> Unit) { @Volatile var closed = false }
    private val watches = CopyOnWriteArrayList<Watch>()
    @Volatile private var lostAtOnce = false
    private val watch: (InetAddress, Int, () -> Unit) -> AutoCloseable? = { at, _, lost ->
        val w = Watch(at, lost).also { watches += it }
        if (lostAtOnce) lost()
        AutoCloseable { w.closed = true }
    }
    private fun live() = watches.filter { !it.closed }

    private fun open(holder: DeskServerHolder, user: DeskServerHolder.User = DeskServerHolder.User.WINDOW, locks: Boolean = false) =
        StoreWindow.open(ctx, user, holder, home = { StoreWindow.Home(lo, 24) }, port = 0, locks = locks)

    @Test fun twoWindowsOfOneKindAreTwoHolds() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        val a = open(holder, DeskServerHolder.User.TRANSFER)!!
        val b = open(holder, DeskServerHolder.User.TRANSFER)!!
        val s = holder.current()!!
        assertEquals(2, holder.count(DeskServerHolder.User.TRANSFER))
        a.close()
        assertTrue("the second transfer still has it", s.running)
        assertSame(s, b.server)
        a.close()
        assertTrue("closing twice is one release", s.running)
        b.close()
        assertFalse("the last hold out stops it", s.running)
        assertEquals(emptySet<DeskServerHolder.User>(), holder.users())
        // Desktop access is one, however often it asks.
        holder.acquire(DeskServerHolder.User.SERVICE, lo, 24, 0)
        val d = holder.acquire(DeskServerHolder.User.SERVICE, lo, 24, 0)
        assertEquals(1, holder.count(DeskServerHolder.User.SERVICE))
        holder.release(DeskServerHolder.User.SERVICE)
        assertFalse(d.running)
    }

    @Test fun withoutDesktopAccessTheHolderWatchesTheNetworkAndStopsWhenItGoes() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes, watch) { sc -> server(DeskServer.Mode.FULL, sc) }
        val w = open(holder)!!
        val s = holder.current()!!
        assertEquals("the window's own server is watched", 1, live().size)
        assertEquals(lo, live().single().at)
        // Desktop access takes it: it watches the Wi-Fi itself.
        holder.acquire(DeskServerHolder.User.SERVICE, lo, 24, 0)
        assertEquals(0, live().size)
        val before = watches.last()
        // Access off (or its Wi-Fi went): the holder watches again.
        holder.release(DeskServerHolder.User.SERVICE)
        assertEquals(DeskServer.Mode.STORE_ONLY, s.mode)
        assertEquals(1, live().size)
        // An old watch's call does nothing.
        before.lost()
        assertTrue(s.running)
        assertFalse(w.lost)
        // The Wi-Fi goes, or the phone turns into a hotspot: the server stops at once.
        live().single().lost()
        assertFalse(s.running)
        assertEquals(null, holder.current())
        assertTrue(w.lost)
        assertEquals(null, w.server)
        assertEquals(0, live().size)
        w.close()
        assertEquals(emptySet<DeskServerHolder.User>(), holder.users())
    }

    @Test fun aWindowWhoseNetworkIsGoneAsItOpensHoldsNothing() {
        setUp(DeskServer.Mode.FULL).stop()
        lostAtOnce = true
        val holder = DeskServerHolder(scopes, watch) { sc -> server(DeskServer.Mode.FULL, sc) }
        assertEquals(null, open(holder))
        assertEquals(null, holder.current())
        assertEquals(emptySet<DeskServerHolder.User>(), holder.users())
        assertEquals(0, live().size)
    }

    @Test fun sharingTurnedOnDuringAWindowStopsTheServerAndTheWork() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes, watch) { sc -> server(DeskServer.Mode.FULL, sc) }
        var seen: Boolean? = null
        var server: DeskServer? = null
        val task = object : NightTask {
            override val id = "backup"
            override val needs = setOf(Need.CHARGING, Need.HOME_WIFI, Need.STORE_PC)
            override fun due(c: Context, now: Long) = true
            override fun run(c: Context, stop: () -> Boolean): Boolean {
                server = holder.current()
                assertFalse(stop())
                live().single().lost()
                seen = stop()
                return true
            }
        }
        NightState.clear(ctx)
        val more = NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(task), { true }, { open(holder) })
        assertEquals("the task was told to stop", true, seen)
        assertFalse(server!!.running)
        assertTrue("to be done later, on the home Wi-Fi", more)
        assertEquals(emptySet<DeskServerHolder.User>(), holder.users())

        // A transfer the owner started stops the same way.
        seen = null
        UserTransferJob.tasks = { listOf(task) }
        UserTransferJob.windows = { open(holder, DeskServerHolder.User.TRANSFER) }
        try {
            assertFalse(UserTransferJob.work(ctx, "backup") { false })
            assertEquals(true, seen)
            assertEquals(NightState.Result.MORE, NightState.result(ctx, "backup"))
        } finally {
            UserTransferJob.tasks = { app.videobrowser.player.jobs.NightTasks.all }
            UserTransferJob.windows = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }
        }
    }

    @Test fun aTransfersWakeLockLastsAsLongAsItsWindowAndANightWindowsTimesOut() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        val t = open(holder, DeskServerHolder.User.TRANSFER, locks = true)!!
        val wake = ShadowPowerManager.getLatestWakeLock()!!
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofHours(3))
        assertTrue("held 3 hours into a transfer", wake.isHeld)
        t.close()
        assertFalse(wake.isHeld)
        val w = open(holder, DeskServerHolder.User.WINDOW, locks = true)!!
        val night = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(night.isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11))
        assertFalse("a night window's runs out", night.isHeld)
        w.close()
    }

    /* ---------- DeskService takes over the window's server ---------- */

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what")
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The service's Wi-Fi callback, told the Wi-Fi has [at] (/24). */
    private fun wifiHas(at: InetAddress) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val cb = shadowOf(cm).networkCallbacks.single()
        val lp = LinkProperties()
        val la = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType).newInstance(at, 24)
        LinkProperties::class.java.getMethod("addLinkAddress", LinkAddress::class.java).invoke(lp, la)
        cb.onLinkPropertiesChanged(ShadowNetwork.newInstance(77), lp)
    }

    private fun service(holder: DeskServerHolder) {
        DeskServerHolder.installForTest(holder)
        DeskService.bindable = { it.isLoopbackAddress }
    }

    @Test fun desktopAccessTurnedOnDuringAWindowTakesOverItsServerAndGivesItBack() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        service(holder)
        try {
            val w = open(holder)!!
            val s = holder.current()!!
            val port = s.port
            assertEquals(DeskServer.Mode.STORE_ONLY, s.mode)
            val ctl = Robolectric.buildService(DeskService::class.java).create().startCommand(0, 1)
            wifiHas(lo)
            until("the service holds it") { holder.holds(DeskServerHolder.User.SERVICE) && DeskService.address != null }
            assertSame("the window's very server", s, holder.current())
            assertTrue(s.running)
            assertEquals(port, s.port)
            assertEquals(DeskServer.Mode.FULL, s.mode)
            assertSame("with Desktop access's confirmer", DeskConfirm.current, s.confirmer)
            assertNotSame(DeskServer.Confirmer.None, s.confirmer)
            // A private area open meanwhile.
            val dev = pairing.byFingerprint(otherPc.fingerprintHex)!!
            assertTrue(scopes.confirm(scopes.begin(dev.fp, dev.id, PinKind.REAL)!!.token))
            assertEquals(listOf(dev.fp), scopes.open())
            // Desktop access off: the window keeps the server, store-only, with every scope ended.
            ctl.destroy()
            until("the service let go") { !holder.holds(DeskServerHolder.User.SERVICE) }
            assertSame(s, holder.current())
            assertTrue(s.running)
            assertEquals(port, s.port)
            assertEquals(DeskServer.Mode.STORE_ONLY, s.mode)
            assertSame(DeskServer.Confirmer.None, s.confirmer)
            assertEquals(emptyList<String>(), scopes.open())
            w.close()
            assertFalse(s.running)
        } finally { DeskService.bindable = DeskMath::bindable }
    }

    @Test fun desktopAccessStoppedDuringATransferLeavesTheTransferRunningToItsEnd() {
        setUp(DeskServer.Mode.FULL).stop()
        val holder = DeskServerHolder(scopes) { sc -> server(DeskServer.Mode.FULL, sc) }
        service(holder)
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val task = object : NightTask {
            override val id = "backup"
            override val needs = setOf(Need.CHARGING, Need.HOME_WIFI, Need.STORE_PC)
            override fun due(c: Context, now: Long) = false
            override fun run(c: Context, stop: () -> Boolean): Boolean { inside.countDown(); gate.await(5, TimeUnit.SECONDS); return false }
        }
        UserTransferJob.tasks = { listOf(task) }
        UserTransferJob.windows = { open(holder, DeskServerHolder.User.TRANSFER) }
        try {
            val transfer = Intent(ctx, DeskService::class.java).setAction(DeskService.ACTION_TRANSFER).putExtra(DeskService.EXTRA_TASK, "backup")
            val ctl = Robolectric.buildService(DeskService::class.java, transfer).create().startCommand(0, 1)
            val svc = ctl.get()
            assertTrue(inside.await(5, TimeUnit.SECONDS))
            val s = holder.current()!!
            // Desktop access turned on during the transfer: the same server, full.
            svc.onStartCommand(Intent(ctx, DeskService::class.java), 0, 2)
            wifiHas(lo)
            until("the service holds it") { holder.holds(DeskServerHolder.User.SERVICE) }
            assertSame(s, holder.current())
            assertEquals(DeskServer.Mode.FULL, s.mode)
            // Stop pressed: access ends, the transfer goes on with its own notification.
            svc.onStartCommand(Intent(ctx, DeskService::class.java).setAction(DeskService.ACTION_STOP), 0, 3)
            until("the service let go") { !holder.holds(DeskServerHolder.User.SERVICE) }
            assertFalse(DeskService.running)
            assertTrue(DeskService.transferring)
            assertFalse("still running", shadowOf(svc).isStoppedBySelf)
            val note = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications.last()
            assertEquals("VB Player is working with your PC", note.extras.getString("android.title"))
            assertSame(s, holder.current())
            assertEquals(DeskServer.Mode.STORE_ONLY, s.mode)
            // The transfer ends: so does the service, and the server with the last hold.
            gate.countDown()
            until("the transfer ended") { !DeskService.transferring }
            assertTrue(shadowOf(svc).isStoppedBySelf)
            assertFalse(s.running)
            ctl.destroy()
        } finally {
            gate.countDown()
            DeskService.bindable = DeskMath::bindable
            UserTransferJob.tasks = { app.videobrowser.player.jobs.NightTasks.all }
            UserTransferJob.windows = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }
        }
    }

    /* ---------- §1.9: background work never keeps a scope open ---------- */

    /**
     * A worker fetching private pictures and stream pieces for 5 minutes (on the scopes' clock)
     * with no input: with `X-VB-Bg: 1` the scope still ends at its idle limit; without it, the
     * same requests keep it open (so the header is what makes the difference).
     */
    private fun worker(background: Boolean): ScopeState {
        val s = setUp(DeskServer.Mode.FULL)
        val dev = pairing.byFingerprint(otherPc.fingerprintHex)!!
        scopes.confirm(scopes.begin(dev.fp, dev.id, PinKind.REAL)!!.token)
        val c = Client(s, otherPc)
        val h = if (background) mapOf(DeskScopes.BG_HEADER to "1") else emptyMap()
        assertEquals(200, c.request("GET", "/v1/library?area=private", h).code)
        val mid = DeskMath.mid(dev.midKey, priv.key)
        var last = ScopeState.REAL
        repeat(15) {
            skew += 20_000
            val st = scopes.state(dev.fp, dev.id)
            if (st != ScopeState.REAL) { last = st; return@repeat }
            c.request("GET", "/v1/thumb/$mid?w=100&atMs=${it * 1000}", h)
            c.request("GET", "/v1/media/$mid", h + ("Range" to "bytes=0-65535"))
            c.request("GET", "/v1/library?area=private", h)
            last = scopes.state(dev.fp, dev.id)
        }
        c.close()
        return last
    }

    @Test fun backgroundFetchesStillLockAtTheIdleLimit() {
        assertEquals(ScopeState.NONE, worker(background = true))
    }

    @Test fun theSameFetchesWithoutTheHeaderCountAsUse() {
        assertEquals(ScopeState.REAL, worker(background = false))
    }

    /* ---------- a client ---------- */

    private fun features() = listOf("library", "media", "thumb", "changes", "private", "backup", "ops")

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val json: JSONObject get() = JSONObject(String(body))
        val bytes: String get() = "$code\n" + headers.entries.joinToString("\n") + "\n" + String(body)
    }

    private inner class Client(s: DeskServer, val id: DeskIdentity) {
        var seenPhoneFp: ByteArray? = null
        private val socket: SSLSocket
        private val input: InputStream

        init {
            val trust = object : X509ExtendedTrustManager() {
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) { seenPhoneFp = DeskMath.fingerprint(chain[0].encoded) }
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, socket: Socket?) = checkServerTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, engine: javax.net.ssl.SSLEngine?) = checkServerTrusted(chain, authType)
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) {}
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            }
            val keys = object : javax.net.ssl.X509ExtendedKeyManager() {
                override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf("me")
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = "me"
                override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: javax.net.ssl.SSLEngine?) = "me"
                override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = null
                override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = null
                override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
                override fun getPrivateKey(alias: String?) = id.key
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(trust), SecureRandom()) }
            socket = ctx.socketFactory.createSocket("127.0.0.1", s.port) as SSLSocket
            socket.soTimeout = 10_000
            socket.startHandshake()
            input = BufferedInputStream(socket.inputStream)
        }

        fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): Response {
            val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: phone\r\n")
            headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
            if (body != null) sb.append("Content-Length: ${body.size}\r\n")
            sb.append("\r\n")
            socket.outputStream.write(sb.toString().toByteArray())
            body?.let { socket.outputStream.write(it) }
            socket.outputStream.flush()
            val status = HttpCore.readLine(input) ?: throw java.io.EOFException("closed")
            val h = LinkedHashMap<String, String>()
            while (true) { val l = HttpCore.readLine(input)!!; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val n = if (method == "HEAD" || status.contains(" 304 ")) 0 else h["content-length"]!!.toInt()
            val b = ByteArray(n); var got = 0
            while (got < n) { val r = input.read(b, got, n - got); if (r < 0) break; got += r }
            return Response(status.split(' ')[1].toInt(), h, if (got < n) b.copyOf(got) else b)
        }

        fun close() = runCatching { socket.close() }

        fun closedByServer(): Boolean = runCatching { request("GET", "/v1/hello"); false }.getOrDefault(true)
    }
}
