package app.videobrowser.player

import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoreOps
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskOpIds
import app.videobrowser.player.desk.DeskOps
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🧺 `POST /v1/ops` over real TLS against the real Store (docs/ROADMAP-5.md §1.2): what a batch is
 * answered with, replay, the main-thread wait, and that a private batch says nothing a device
 * may not know: under NONE or PENDING it is an unknown route, under DECOY it is an empty REAL area.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskOpsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private val a = VideoRef("content://media/external/video/media/1", "a.mp4", 1000, 60_000)
    private val b = VideoRef("content://media/external/video/media/2", "b.mp4", 2000, 90_000, folder = "Hidden")
    private val c = VideoRef("content://media/external/video/media/4", "c.mp4", 4000, 50_000)
    private val hid = VideoRef("content://media/external/video/media/3", "hid.mp4", 3000, 30_000)
    private val all = listOf(a, b, c, hid)

    /** The phone's library, read from the Store as the phone's own is; videos in "Hidden" are left out. */
    private inner class StoreLibrary : DeskServer.Library {
        private val hidden = setOf("Hidden")
        override fun snapshot() = DeskSnapshot.collect(all, hidden) { false }
        override fun isPublic(ref: VideoRef) = DeskSnapshot.isPublic(ref, Store.privateIndex(), hidden) { false }
        override fun privateSnapshot(viewer: Store.Viewer) = DeskSnapshot.collectPrivate(viewer, all) { true }
        override fun isPrivateNow(ref: VideoRef) = Store.isPrivateNow(ref) && !Store.inBin(ref.key)
        override fun open(ref: VideoRef): HttpCore.Source? = null
        override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? = null
        override fun addListener(l: () -> Unit) = Store.addListener(l)
        override fun removeListener(l: () -> Unit) = Store.removeListener(l)
    }
    private val library = StoreLibrary()

    /** The route's phone: the real main thread (or none, while [hold]), a fake clock. */
    private inner class Env : DeskOps.Env {
        @Volatile var clock = 1_000_000L
        @Volatile var hold = false
        val held = CopyOnWriteArrayList<Runnable>()
        private val main = Handler(Looper.getMainLooper())
        /** Batches the route has begun on (it asks [loaded] once for each). */
        val begun = java.util.concurrent.atomic.AtomicInteger()
        /** True: [loaded] doesn't look at the Store, which waits while a batch is being made. */
        @Volatile var surelyLoaded = false
        override fun loaded(): Boolean { begun.incrementAndGet(); return surelyLoaded || Store.loaded }
        override fun onMain(task: Runnable) { if (hold) held += task else main.post(task) }
        override fun rev(device: DeskPairing.Device, viewer: Store.Viewer): String? =
            if (viewer.private) library.privateSnapshot(viewer).let { DeskSnapshot.encodePrivate(it, device.midKey).rev }
            else DeskSnapshot.encode(library.snapshot(), device.midKey).rev
        override fun now() = clock
    }

    private val plain = object : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }
    private val phone = DeskIdentity.software("VB-TEST")
    private val desktop = DeskIdentity.software("VB Desk TEST")
    private val other = DeskIdentity.software("VB Desk OTHER")
    private lateinit var pairing: DeskPairing
    private val mono = { System.nanoTime() / 1_000_000 }
    private val scopes = DeskScopes(mono)
    private val env = Env()
    private lateinit var route: DeskOps
    private val servers = ArrayList<DeskServer>()
    private lateinit var server: DeskServer
    private val pool = Executors.newCachedThreadPool()
    private val rnd = SecureRandom()

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(ctx)
        all.forEach { Store.touch(it) }
        Store.setPrivate(listOf(hid), true)
        pairing = DeskPairing(java.io.File(tmp.newFolder(), "devices.bin"), plain)
        route = DeskOps(env)
        server = start(route)
    }

    @After fun tearDown() {
        servers.forEach { it.stop() }
        pool.shutdownNow()
        assertFalse("the phone's own lock never touched", Privacy.unlocked || Privacy.decoy)
        Store.resetForTest(); Privacy.resetForTest()
    }

    private fun start(r: DeskOps): DeskServer =
        DeskServer(phone, pairing, library, mono = mono, scopes = scopes, routes = listOf(r)).also {
            it.peerCheck = { _, _ -> true }
            it.start(InetAddress.getByName("127.0.0.1"), 0)
            servers += it
        }

    /* ---------- the client ---------- */

    /** Runs [block] on another thread while this one (Robolectric's main thread) runs what's posted to it. */
    private fun <T> pumped(block: () -> T): T {
        val f = pool.submit(Callable { block() })
        val until = System.currentTimeMillis() + 30_000
        while (!f.isDone) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
            check(System.currentTimeMillis() < until) { "no answer" }
        }
        return f.get()
    }

    private fun opId() = DeskMath.b64u(ByteArray(16).also { rnd.nextBytes(it) })
    private fun device(id: DeskIdentity = desktop) = pairing.byFingerprint(id.fingerprintHex)!!
    private fun mid(ref: VideoRef, id: DeskIdentity = desktop) = DeskMath.mid(device(id).midKey, ref.key)
    private val json = mapOf("Content-Type" to "application/json")

    private fun batch(area: String, vararg ops: JSONObject) =
        JSONObject().put("v", 1).put("area", area).put("ops", JSONArray(ops.toList())).toString().toByteArray()
    private fun op(name: String, vararg fields: Pair<String, Any?>) =
        JSONObject().put("id", opId()).put("op", name).apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }

    private fun post(c: Conn, body: ByteArray, headers: Map<String, String> = json) = pumped { c.request("POST", "/v1/ops", headers, body) }

    private fun conn(id: DeskIdentity = desktop): Conn {
        if (pairing.byFingerprint(id.fingerprintHex) == null) {
            val p = Conn(id)
            val code = pairing.newCode()
            val body = JSONObject().put("v", 1).put("name", "VB Desk on DESKTOP-1")
                .put("proof", DeskMath.b64u(DeskMath.desktopProof(code, p.seenPhoneFp!!, id.fingerprint))).toString().toByteArray()
            assertEquals(200, p.request("POST", "/v1/pair", json, body).code)
            p.close()
        }
        return Conn(id)
    }

    /** [id]'s scope opened as [kind] (the PIN typed on it, Allow tapped on the phone). */
    private fun open(kind: PinKind, id: DeskIdentity = desktop) {
        val d = device(id)
        val p = scopes.begin(d.fp, d.id, kind)!!
        assertTrue(scopes.confirm(p.token))
    }

    private fun pending(id: DeskIdentity = desktop) { val d = device(id); assertNotNull(scopes.begin(d.fp, d.id, PinKind.REAL)) }

    private fun lock(id: DeskIdentity = desktop) = scopes.end(device(id).fp, EndReason.CLIENT)

    inner class Conn(val id: DeskIdentity) {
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
            socket = ctx.socketFactory.createSocket("127.0.0.1", server.port) as SSLSocket
            socket.soTimeout = 15_000
            socket.startHandshake()
            input = BufferedInputStream(socket.inputStream)
        }

        fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null, length: Long? = body?.size?.toLong()): Response {
            val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: phone\r\n")
            (if (length != null) headers + ("Content-Length" to "$length") else headers).forEach { (k, v) -> sb.append("$k: $v\r\n") }
            sb.append("\r\n")
            socket.outputStream.write(sb.toString().toByteArray())
            body?.let { socket.outputStream.write(it) }
            socket.outputStream.flush()
            val status = HttpCore.readLine(input) ?: throw java.io.EOFException("closed")
            val h = LinkedHashMap<String, String>()
            while (true) { val l = HttpCore.readLine(input)!!; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val n = if (method == "HEAD" || status.contains(" 304 ")) 0 else h["content-length"]!!.toInt()
            val bytes = ByteArray(n); var got = 0
            while (got < n) { val r = input.read(bytes, got, n - got); if (r < 0) break; got += r }
            return Response(status.split(' ')[1].toInt(), h, bytes)
        }

        fun close() = runCatching { socket.close() }
    }

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val json: JSONObject get() = JSONObject(String(body))
        /** Everything as bytes (no Date is ever sent). */
        val bytes: String get() = "$code\n" + headers.entries.joinToString("\n") + "\n" + String(body)
    }

    /* ---------- the tests ---------- */

    @Test fun helloSaysOpsAndTheRouteKeepsTheBodyRules() {
        val k = conn()
        val features = k.request("GET", "/v1/hello").json.getJSONArray("features")
        assertEquals(listOf("ops", "ops2"), List(2) { features.getString(features.length() - 2 + it) })
        val unknown = k.request("GET", "/v1/nothing")
        assertEquals("a GET is an unknown route", unknown.bytes, k.request("GET", "/v1/ops").bytes)
        assertEquals(411, k.request("POST", "/v1/ops", json).code)
        k.close()
        val big = conn()
        assertEquals(413, big.request("POST", "/v1/ops", json, ByteArray(0), length = DeskOps.BODY_CAP + 1).code)
        big.close()
    }

    @Test fun aPublicBatchIsMadeAndAnsweredWithTheNewRev() {
        val existing = Store.addClip(a, 1000, 5000, 1, 0, null)
        val k = conn()
        val add = op("clip.add", "mid" to mid(a), "start" to 10_000, "end" to 14_000, "repeat" to 2, "rating" to 4, "name" to "Kick", "tags" to JSONArray(listOf("goal")), "zoom" to null)
        val set = op("clip.set", "mid" to mid(a), "clipId" to existing.id, "expect" to JSONObject().put("start", 1000).put("end", 5000), "end" to 6000)
        val mark = op("mark.add", "mid" to mid(c), "atMs" to 12_000)
        val r = post(k, batch("public", add, set, mark))
        assertEquals(String(r.body), 200, r.code)
        val results = r.json.getJSONArray("results")
        assertEquals(listOf(add.getString("id"), set.getString("id"), mark.getString("id")), List(3) { results.getJSONObject(it).getString("id") })
        val newId = results.getJSONObject(0).getString("clipId")
        assertEquals(listOf("id"), results.getJSONObject(1).keys().asSequence().toList())
        // The phone's own screens see it.
        val made = Store.clips(a.key).first { it.id == newId }
        assertEquals(listOf(10_000L, 14_000L, 2L, 4L), listOf(made.start, made.end, made.repeat.toLong(), made.rating.toLong()))
        assertEquals("Kick", made.name)
        assertEquals(6000L, Store.clips(a.key).first { it.id == existing.id }.end)
        assertEquals(listOf(12_000L), Store.marks(c.key))
        // The rev is the one the library now has.
        val lib = k.request("GET", "/v1/library?area=public")
        assertEquals("\"${r.json.getString("rev")}\"", lib.headers["etag"])
        k.close()
    }

    @Test fun looksPlacesTheWallAndFoldersAreMadeOverTheWire() {
        val cl = Store.addClip(a, 1000, 5000, 1, 0, null)
        val k = conn()
        val look = JSONObject().put("shape", "16:9").put("turn", 90).put("mirror", true)
        val r = post(k, batch("public",
            op("video.set", "mid" to mid(a), "look" to look, "pos" to 20_000),
            op("clip.set", "mid" to mid(a), "clipId" to cl.id, "expect" to JSONObject().put("start", 1000).put("end", 5000).put("offWall", false), "offWall" to true)))
        assertEquals(String(r.body), 200, r.code)
        val lib = k.request("GET", "/v1/library?area=public").json.getJSONArray("videos").let { v -> List(v.length()) { v.getJSONObject(it) } }.single { it.getString("name") == "a.mp4" }
        assertEquals("""{"shape":"16:9","turn":90,"mirror":true}""", lib.getJSONObject("look").toString())
        assertEquals(20_000L, lib.getLong("pos"))
        assertTrue(lib.getJSONArray("clips").getJSONObject(0).getBoolean("offWall"))
        for (bad in listOf(op("video.set", "mid" to mid(a), "look" to JSONObject().put("shape", "").put("turn", 90)), op("video.set", "mid" to mid(a), "pos" to "20"),
            op("video.set", "mid" to mid(a), "look" to "wide"), op("folder.put", "mids" to JSONArray(listOf(mid(a))), "folder" to "Trips"), op("folder.add", "folder" to "Trips")))
            assertEquals(bad.toString(), "invalid", post(k, batch("public", bad)).json.getString("opCode"))
        open(PinKind.REAL)
        val f = post(k, batch("private", op("folder.put", "mids" to JSONArray(listOf(mid(hid))), "folder" to "Trips")))
        assertEquals(String(f.body), 200, f.code)
        fun area() = k.request("GET", "/v1/library?area=private").json
        assertEquals("Trips", area().getJSONArray("videos").getJSONObject(0).getString("vaultFolder"))
        assertEquals("""["Trips"]""", area().getJSONArray("folders").toString())
        assertEquals(200, post(k, batch("private", op("folder.rename", "folder" to "Trips", "name" to "Summer"))).code)
        assertEquals("""["Summer"]""", area().getJSONArray("folders").toString())
        assertEquals(200, post(k, batch("private", op("folder.delete", "folder" to "Summer"))).code)
        assertEquals("[]", area().getJSONArray("folders").toString())
        k.close()
    }

    @Test fun failuresSayWhichOpAndNothingIsMade() {
        val k = conn()
        val ok = op("mark.add", "mid" to mid(a), "atMs" to 1000)
        val bad = op("mark.add", "mid" to "Qn3bxyE-wyekfeUpTkrqRB", "atMs" to 2000)
        val f = post(k, batch("public", ok, ok.let { op("mark.add", "mid" to mid(a), "atMs" to 3000) }, bad))
        assertEquals(422, f.code)
        assertEquals("""{"error":{"code":"op_failed","message":"Not applied"},"failed":2,"opCode":"not_found"}""", String(f.body))
        assertTrue(Store.marks(a.key).isEmpty())
        val inv = post(k, batch("public", op("clip.add", "mid" to mid(a), "start" to 5000, "end" to 4000)))
        assertEquals("""{"error":{"code":"op_failed","message":"Not applied"},"failed":0,"opCode":"invalid"}""", String(inv.body))
        val unk = post(k, batch("public", op("clip.paint", "mid" to mid(a))))
        assertEquals(422, unk.code)
        assertEquals("invalid", unk.json.getString("opCode"))
        // A changed target: 409 naming only it.
        val cl = Store.addClip(a, 1000, 5000, 1, 0, null)
        Store.updateClip(a.key, cl.copy(end = 5200))
        val stale = op("clip.set", "mid" to mid(a), "clipId" to cl.id, "expect" to JSONObject().put("start", 1000).put("end", 5000), "end" to 4000)
        val fine = op("mark.add", "mid" to mid(a), "atMs" to 9000)
        val x = post(k, batch("public", fine, stale))
        assertEquals(409, x.code)
        assertEquals("""{"error":{"code":"conflict","message":"Changed on the phone"},"conflicts":["${stale.getString("id")}"]}""", String(x.body))
        assertTrue(Store.marks(a.key).isEmpty())
        assertEquals(5200L, Store.clips(a.key).single().end)
        k.close()
    }

    @Test fun aBatchSentAgainGetsTheSameAnswerAndIsMadeOnce() {
        val k = conn()
        val body = batch("public", op("clip.add", "mid" to mid(a), "start" to 0, "end" to 1000), op("mark.add", "mid" to mid(a), "atMs" to 2000))
        val first = post(k, body)
        assertEquals(200, first.code)
        val again = post(k, body)
        assertEquals(first.bytes, again.bytes)
        assertEquals("made once", 1, Store.clips(a.key).size)
        // Some ids known, some not: 400, nothing made.
        val known = JSONObject(String(body)).getJSONArray("ops").getJSONObject(0)
        val mixed = post(k, batch("public", known, op("mark.add", "mid" to mid(a), "atMs" to 30_000)))
        assertEquals(400, mixed.code)
        assertEquals(listOf(2000L), Store.marks(a.key))
        // 24 h later it's forgotten: a new batch.
        env.clock += DeskOpIds.TTL_MS
        assertEquals(200, post(k, body).code)
        assertEquals(2, Store.clips(a.key).size)
        // A failed batch isn't kept: sent again it's checked again.
        val failing = batch("public", op("mark.add", "mid" to "Qn3bxyE-wyekfeUpTkrqRB", "atMs" to 1))
        assertEquals(422, post(k, failing).code)
        assertEquals(422, post(k, failing).code)
        // Another device's ids are its own: the same op ids, with its own media ids.
        val o = conn(other)
        val sent = JSONObject(String(body))
        val ops = sent.getJSONArray("ops")
        for (i in 0 until ops.length()) ops.getJSONObject(i).put("mid", mid(a, other))
        val theirs = post(o, sent.toString().toByteArray())
        assertEquals(200, theirs.code)
        assertEquals(3, Store.clips(a.key).size)
        k.close(); o.close()
    }

    @Test fun aBatchThatIsntOneIsABadRequest() {
        val bodies = listOf(
            "not json", "[]", "{\"v\":2,\"area\":\"public\",\"ops\":[{\"id\":\"${opId()}\",\"op\":\"mark.add\"}]}",
            "{\"v\":1,\"area\":\"shared\",\"ops\":[{\"id\":\"${opId()}\",\"op\":\"mark.add\"}]}",
            "{\"v\":1,\"area\":\"public\",\"ops\":[]}",
            "{\"v\":1,\"area\":\"public\",\"ops\":[{\"id\":\"short\",\"op\":\"mark.add\"}]}",
            "{\"v\":1,\"area\":\"public\",\"ops\":[{\"op\":\"mark.add\"}]}",
            "{\"v\":1,\"area\":\"public\",\"ops\":[\"x\"]}",
            "{\"v\":1,\"area\":\"public\",\"ops\":[{\"id\":\"${opId()}\",\"op\":\"mark.add\"}]} trailing",
            "{\"v\":1,\"v\":1,\"area\":\"public\",\"ops\":[{\"id\":\"${opId()}\",\"op\":\"mark.add\"}]}",
            opId().let { id -> "{\"v\":1,\"area\":\"public\",\"ops\":[{\"id\":\"$id\",\"op\":\"mark.add\"},{\"id\":\"$id\",\"op\":\"mark.add\"}]}" },
            "{\"v\":1,\"area\":\"public\",\"ops\":[" + List(DeskOps.MAX_OPS + 1) { "{\"id\":\"${opId()}\",\"op\":\"mark.add\"}" }.joinToString(",") + "]}",
        ).map { it.toByteArray() } + listOf(
            // Not UTF-8.
            "{\"v\":1,\"area\":\"public\",\"ops\":[{\"id\":\"${opId()}\",\"op\":\"mark.add\",\"name\":\"".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "\"}]}".toByteArray(),
        )
        for (body in bodies) {
            val k = conn()
            val r = post(k, body)
            assertEquals(String(body).take(80), 400, r.code)
            assertEquals("bad_request", r.json.getJSONObject("error").getString("code"))
            k.close()
        }
        val k = conn()
        val most = post(k, batch("public", *Array(DeskOps.MAX_OPS) { i -> op("mark.add", "mid" to mid(a), "atMs" to i * 100) }))
        assertEquals("500 ops are fine", 200, most.code)
        k.close()
    }

    @Test fun beforeSavedDataIsReadItsBusy() {
        val k = conn()
        Store.resetForTest()
        val r = post(k, batch("public", op("mark.add", "mid" to "Qn3bxyE-wyekfeUpTkrqRB", "atMs" to 1)))
        assertEquals(503, r.code)
        assertEquals("busy", r.json.getJSONObject("error").getString("code"))
        k.close()
    }

    @Test fun aBusyMainThreadGivesBusyAndNothingIsMadeLater() {
        servers.forEach { it.stop() }
        val slow = DeskOps(env, mainWaitMs = 200)
        server = start(slow)
        env.hold = true
        val k = conn()
        val r = post(k, batch("public", op("clip.add", "mid" to mid(a), "start" to 0, "end" to 1000)))
        assertEquals(503, r.code)
        assertEquals("busy", r.json.getJSONObject("error").getString("code"))
        // The main thread gets to it at last: it sees it was given up, and makes nothing.
        assertEquals(1, env.held.size)
        env.held.forEach { it.run() }
        assertTrue(Store.clips(a.key).isEmpty())
        // Nor was it kept as answered: sent again it's made.
        env.hold = false
        k.close()
    }

    @Test fun aPrivateBatchWaitingForTheMainThreadWhenTheScopeEndsMakesNothing() {
        val k = conn()
        val unknown = k.request("GET", "/v1/nothing").bytes
        open(PinKind.REAL)
        env.hold = true
        val body = batch("private", op("clip.add", "mid" to mid(hid), "start" to 0, "end" to 2000), op("mark.add", "mid" to mid(hid), "atMs" to 500))
        val f = pool.submit(Callable { k.request("POST", "/v1/ops", json, body) })
        val until = System.currentTimeMillis() + 10_000
        while (env.held.isEmpty()) { Thread.sleep(1); check(System.currentTimeMillis() < until) { "never posted" } }
        // The owner locks the phone while the batch waits for the main thread.
        lock()
        env.held.forEach { it.run() }
        env.hold = false
        val r = f.get()
        assertEquals("the no-scope answer", unknown, r.bytes)
        assertTrue("nothing made", Store.clips(hid.key).isEmpty() && Store.marks(hid.key).isEmpty())
        assertTrue("nothing kept", route.ids.keys().none { it.private })
        k.close()
    }

    @Test fun aScopeEndingDropsOnlyThatScopesAnswers() {
        val k = conn()
        open(PinKind.REAL)
        assertEquals(200, post(k, batch("private", op("mark.add", "mid" to mid(hid), "atMs" to 1000))).code)
        val d = device()
        val epoch = scopes.scope(d.fp, d.id)!!.epoch
        assertEquals(setOf(epoch), route.ids.keys().filter { it.private }.map { it.epoch }.toSet())
        // An entry of another (still open) epoch of the same device stays when this one ends.
        val keep = DeskOpIds.Key(d.fp, d.id, DeskOpIds.PRIVATE, epoch + 1)
        route.ids.put(keep, listOf(opId() to "{}"), null)
        lock()
        assertEquals(listOf(keep), route.ids.keys().filter { it.private })
        k.close()
    }

    @Test fun aBatchAnsweredBusyWhileItWasBeingMadeIsReplayedNotMadeAgain() {
        servers.forEach { it.stop() }
        val slow = DeskOps(env, mainWaitMs = 1_500, runningWaitMs = 100)
        route = slow
        server = start(slow)
        val k = conn()
        val body = batch("public", op("clip.add", "mid" to mid(a), "start" to 0, "end" to 1000), op("clip.add", "mid" to mid(a), "start" to 2000, "end" to 3000))
        env.hold = true
        env.surelyLoaded = true
        fun nextHeld(): Runnable {
            val until = System.currentTimeMillis() + 10_000
            while (env.held.isEmpty()) { Thread.sleep(1); check(System.currentTimeMillis() < until) { "never posted" } }
            return env.held.removeAt(0)
        }
        // The first copy is answered busy while it's still being made; the device sends it again (§1.2: the same op ids) meanwhile.
        val first = pool.submit(Callable { k.request("POST", "/v1/ops", json, body) })
        val second = pool.submit(Callable { first.get().also { assertEquals(503, it.code) }; k.request("POST", "/v1/ops", json, body) })
        try {
            // The main thread takes it in time, but making it takes longer than the desk thread waits: until
            // the second copy has looked at the replay entries (found nothing) and waits for the Store.
            StoreOps.beforeChange = { i ->
                if (i == 0) {
                    val until = System.currentTimeMillis() + 10_000
                    while (env.begun.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(1)
                    Thread.sleep(500) // From there to the replay entries is a few lines.
                }
            }
            nextHeld().run()
        } finally { StoreOps.beforeChange = null }
        assertEquals("it was made", 2, Store.clips(a.key).size)
        // The second copy reaches the main thread after the first was made: it's answered from what that one made.
        nextHeld().run()
        env.hold = false
        val again = second.get()
        assertEquals(String(again.body), 200, again.code)
        assertEquals("never made twice", 2, Store.clips(a.key).size)
        val made = Store.clips(a.key).map { it.id }.toSet()
        val results = again.json.getJSONArray("results")
        assertEquals(made, List(2) { results.getJSONObject(it).getString("clipId") }.toSet())
        // And sent once more later: the same answer.
        assertEquals(again.bytes, post(k, body).bytes)
        assertEquals(2, Store.clips(a.key).size)
        k.close()
    }

    @Test fun aSetterThatThrowsAfterSomeWereMadeIsNotBusyAndIsNeverMadeTwice() {
        val k = conn()
        val body = batch("public", op("clip.add", "mid" to mid(a), "start" to 0, "end" to 1000), op("clip.add", "mid" to mid(a), "start" to 2000, "end" to 3000))
        val r = try {
            StoreOps.beforeChange = { i -> if (i == 1) throw IllegalStateException("disk") }
            post(k, body)
        } finally { StoreOps.beforeChange = null }
        assertEquals(500, r.code)
        assertEquals("internal", r.json.getJSONObject("error").getString("code"))
        assertEquals(1, Store.clips(a.key).size)
        // Sent again (as a device does after a 5xx): some of its ids are known, so 400 and the device reads the library again.
        val again = post(k, body)
        assertEquals(400, again.code)
        assertEquals("the first op is never made twice", 1, Store.clips(a.key).size)
        // One that throws before anything is made keeps nothing: sent again, it's made.
        val other = batch("public", op("mark.add", "mid" to mid(a), "atMs" to 4000))
        try {
            StoreOps.beforeChange = { throw IllegalStateException("disk") }
            assertEquals(500, post(k, other).code)
        } finally { StoreOps.beforeChange = null }
        assertTrue(Store.marks(a.key).isEmpty())
        assertEquals(200, post(k, other).code)
        assertEquals(listOf(4000L), Store.marks(a.key))
        k.close()
    }

    @Test fun aPlaylistsVideosAreLookedUpOnlyInTheBatchsOwnArea() {
        val mine = Store.newPlaylist("Mine", listOf(hid), private = true)
        val ours = Store.newPlaylist("Ours", listOf(a, c), private = false)
        var looks = 0
        val visible: (VideoRef) -> Boolean = { looks++; true }
        val decoy = Store.Viewer(true, true)
        val real = Store.Viewer(true, false)
        val pub = Store.Viewer(false, false)
        // Under DECOY a real private playlist's id looks up nothing: the time says nothing of its size.
        assertEquals(emptySet<String>(), DeskOps.seen(mine, decoy, visible))
        assertEquals(emptySet<String>(), DeskOps.seen(ours, decoy, visible))
        // Nor does a batch of the other area.
        assertEquals(emptySet<String>(), DeskOps.seen(mine, pub, visible))
        assertEquals(emptySet<String>(), DeskOps.seen(ours, real, visible))
        assertEquals(emptySet<String>(), DeskOps.seen(null, real, visible))
        assertEquals(0, looks)
        assertEquals(setOf(hid.key), DeskOps.seen(mine, real, visible))
        assertEquals(setOf(a.key, c.key), DeskOps.seen(ours, pub, visible))
        assertEquals(3, looks)
        assertEquals("one the device can't see stays out", setOf(c.key), DeskOps.seen(ours, pub) { it.key == c.key })
    }

    @Test fun theRevComesFromTheDeskServersOwnBuild() {
        conn().close()
        val d = device()
        DeskOps.revs = null
        assertNull("without it the answer leaves rev out", DeskOps.Phone.rev(d, Store.Viewer(false, false)))
        try {
            DeskOps.revs = DeskOps.Revs { dev, v -> "R-${v.private}-${v.decoy}-${dev.id}" }
            assertEquals("R-true-true-${d.id}", DeskOps.Phone.rev(d, Store.Viewer(true, true)))
            DeskOps.revs = DeskOps.Revs { _, _ -> throw IllegalStateException("no build") }
            assertNull(DeskOps.Phone.rev(d, Store.Viewer(false, false)))
        } finally { DeskOps.revs = null }
    }

    @Test fun listenersHearOfABatchOnceOnTheMainThread() {
        val heard = CopyOnWriteArrayList<Thread>()
        val l: () -> Unit = { heard += Thread.currentThread() }
        val k = conn()
        val ops = Array(10) { i -> op("mark.add", "mid" to mid(a), "atMs" to i * 2000) }
        Store.addListener(l)
        try {
            assertEquals(200, post(k, batch("public", *ops)).code)
        } finally { Store.removeListener(l) }
        assertEquals(listOf(Looper.getMainLooper().thread), heard.toList())
        assertEquals(10, Store.marks(a.key).size)
        k.close()
    }

    @Test fun aPrivateBatchWithoutAnOpenScopeIsAnUnknownRoute() {
        val k = conn()
        val unknown = k.request("GET", "/v1/nothing").bytes
        val body = batch("private", op("mark.add", "mid" to mid(hid), "atMs" to 1000))
        assertEquals("NONE", unknown, post(k, body).bytes)
        pending()
        assertEquals("PENDING", unknown, post(k, body).bytes)
        assertTrue(Store.marks(hid.key).isEmpty())
        k.close()
    }

    @Test fun aRealScopeChangesThePrivateAreaAndAnswersAreDroppedWithTheScope() {
        val k = conn()
        open(PinKind.REAL)
        val body = batch("private", op("clip.add", "mid" to mid(hid), "start" to 0, "end" to 2000, "name" to "secret"))
        val r = post(k, body)
        assertEquals(String(r.body), 200, r.code)
        assertEquals("secret", Store.clips(hid.key).single().name)
        val lib = k.request("GET", "/v1/library?area=private")
        assertEquals("\"${r.json.getString("rev")}\"", lib.headers["etag"])
        assertEquals("replayed while the scope lasts", r.bytes, post(k, body).bytes)
        assertEquals(1, Store.clips(hid.key).size)
        lock()
        assertTrue("the private answers went with the scope", route.ids.keys().none { it.private })
        open(PinKind.REAL)
        assertEquals("a new scope: a new batch", 200, post(k, body).code)
        assertEquals(2, Store.clips(hid.key).size)
        k.close()
    }

    @Test fun realThenLockThenDecoyGetsWhatAnEmptyRealAreaGets() {
        val k = conn()
        val ops = arrayOf(op("mark.add", "mid" to mid(hid), "atMs" to 1000))
        open(PinKind.REAL)
        assertEquals(200, post(k, batch("private", *ops)).code)
        lock()
        open(PinKind.DECOY)
        val decoy = post(k, batch("private", *ops))
        lock()
        // The same phone with an empty private area, under REAL.
        Store.forget(listOf(hid))
        open(PinKind.REAL)
        val empty = post(k, batch("private", *ops))
        assertEquals(422, empty.code)
        assertEquals(empty.bytes, decoy.bytes)
        k.close()
    }

    @Test fun decoyAndAnEmptyRealAreaGiveTheSameBytesForRandomBatches() {
        val pp = Store.newPlaylist("Mine", listOf(hid), private = true)
        Store.addClip(hid, 0, 1000, 1, 0, null)
        val k = conn()
        // A REAL scope first, so the private mids and playlist are ones the phone has.
        val privMid = mid(hid)
        val clipId = Store.clips(hid.key).single().id
        val r = java.util.Random(11)
        val batches = List(20) {
            List(1 + r.nextInt(5)) {
                val m = when (r.nextInt(4)) { 0 -> privMid; 1 -> mid(a); 2 -> "Qn3bxyE-wyekfeUpTkrqRB"; else -> privMid }
                when (r.nextInt(8)) {
                    0 -> op("mark.add", "mid" to m, "atMs" to r.nextInt(20_000))
                    1 -> op("clip.add", "mid" to m, "start" to 0, "end" to 1 + r.nextInt(20_000))
                    2 -> op("clip.set", "mid" to m, "clipId" to clipId, "expect" to JSONObject().put("start", 0).put("end", 1000), "end" to 900)
                    3 -> op("playlist.add", "name" to "x", "mids" to JSONArray(listOf(m)))
                    4 -> op("playlist.delete", "playlistId" to pp.id, "expect" to JSONObject().put("updated", pp.updated))
                    5 -> op("video.set", "mid" to m, "fav" to true)
                    6 -> op("removal.add", "mid" to m, "first" to 0, "last" to r.nextInt(3) * 1000)
                    else -> op("clip.paint", "mid" to m)
                }
            }.toTypedArray()
        }
        open(PinKind.DECOY)
        val asDecoy = batches.map { post(k, batch("private", *it)).bytes }
        lock()
        Store.forget(listOf(hid))
        Store.deletePlaylist(pp.id)
        open(PinKind.REAL)
        val asEmpty = batches.map { post(k, batch("private", *it)).bytes }
        assertEquals(asEmpty, asDecoy)
        assertTrue(asDecoy.all { it.startsWith("422\n") })
        k.close()
    }

    @Test fun aPublicBatchNamingAPrivateMidIsAnsweredAsAnUnknownOne() {
        val k = conn()
        open(PinKind.REAL)
        val first = op("mark.add", "mid" to mid(a), "atMs" to 1000)
        val priv = post(k, batch("public", first, op("mark.add", "mid" to mid(hid), "atMs" to 1000)))
        val unknown = post(k, batch("public", op("mark.add", "mid" to mid(a), "atMs" to 1000), op("mark.add", "mid" to "Qn3bxyE-wyekfeUpTkrqRB", "atMs" to 1000)))
        assertEquals(422, priv.code)
        assertEquals(priv.bytes, unknown.bytes)
        assertTrue(Store.marks(hid.key).isEmpty() && Store.marks(a.key).isEmpty())
        // Nor can a private batch name a public video.
        assertEquals("not_found", post(k, batch("private", op("mark.add", "mid" to mid(a), "atMs" to 1000))).json.getString("opCode"))
        k.close()
    }

    @Test fun aPlaylistChangeFromThePcKeepsWhatThePcCantSee() {
        // b is in a folder left out of the library: the PC never sees it.
        val p = Store.newPlaylist("Mix", listOf(a, b), private = false)
        val k = conn()
        val lib = k.request("GET", "/v1/library?area=public").json
        val pl = lib.getJSONArray("playlists").getJSONObject(0)
        assertEquals(1, pl.getJSONArray("videos").length())
        val r = post(k, batch("public", op("playlist.set", "playlistId" to p.id, "expect" to JSONObject().put("updated", pl.getLong("updated")), "mids" to JSONArray(listOf(mid(c))), "name" to "New")))
        assertEquals(String(r.body), 200, r.code)
        val now = Store.playlist(p.id)!!
        assertEquals("New", now.name)
        assertEquals(listOf(b.key, c.key), now.videos.map { it.key })
        val add = post(k, batch("public", op("playlist.add", "name" to "Fresh", "mids" to JSONArray(listOf(mid(a), mid(c))))))
        val pid = add.json.getJSONArray("results").getJSONObject(0).getString("playlistId")
        assertEquals(listOf(a.key, c.key), Store.playlist(pid)!!.videos.map { it.key })
        k.close()
    }

    @Test fun everyOpOverTheWire() {
        val cl = Store.addClip(a, 1000, 5000, 1, 0, null)
        val gone = Store.addClip(a, 20_000, 25_000, 1, 0, null)
        Store.addMark(a, 40_000)
        Store.setRemovals(a, listOf(30_000L..31_000L))
        val pl = Store.newPlaylist("Old", listOf(a), private = false)
        val dead = Store.newPlaylist("Dead", listOf(c), private = false)
        val k = conn()
        val r = post(k, batch("public",
            op("clip.set", "mid" to mid(a), "clipId" to cl.id, "expect" to JSONObject().put("start", 1000).put("end", 5000).put("on", true).put("zoom", JSONObject.NULL),
                "on" to false, "zoom" to JSONObject().put("s", 2).put("x", 0.5).put("y", 0.25)),
            op("clip.delete", "mid" to mid(a), "clipId" to gone.id, "expect" to JSONObject().put("start", 20_000).put("end", 25_000)),
            op("mark.delete", "mid" to mid(a), "atMs" to 40_000),
            op("removal.delete", "mid" to mid(a), "first" to 30_000, "last" to 31_000),
            op("removal.add", "mid" to mid(c), "first" to 1000, "last" to 2000),
            op("video.set", "mid" to mid(c), "fav" to true, "tags" to JSONArray(listOf("Beach"))),
            op("playlist.set", "playlistId" to pl.id, "expect" to JSONObject().put("updated", pl.updated), "mids" to JSONArray(listOf(mid(a), mid(c)))),
            op("playlist.delete", "playlistId" to dead.id, "expect" to JSONObject().put("updated", dead.updated)),
        ))
        assertEquals(String(r.body), 200, r.code)
        val now = Store.clips(a.key).single()
        assertFalse(now.on)
        assertEquals(app.videobrowser.player.data.Zoom(2f, 0.5f, 0.25f), now.zoom)
        assertTrue(Store.marks(a.key).isEmpty())
        assertTrue(Store.removals(a.key).isEmpty())
        assertEquals(listOf(1000L..2000L), Store.removals(c.key))
        assertTrue(Store.isFavorite(c.key))
        assertEquals(listOf("Beach"), Store.tags(c.key))
        assertEquals(listOf(a.key, c.key), Store.playlist(pl.id)!!.videos.map { it.key })
        assertEquals(null, Store.playlist(dead.id))
        k.close()
    }

    @Test fun aPrivateBatchKeepsTheScopeOpenUnlessItsBackgroundWork() {
        val k = conn()
        open(PinKind.REAL)
        val d = device()
        val before = scopes.scope(d.fp, d.id)!!.lastUsed
        Thread.sleep(30)
        post(k, batch("private", op("mark.add", "mid" to mid(hid), "atMs" to 1000)), json + ("X-VB-Bg" to "1"))
        assertEquals("background work doesn't count", before, scopes.scope(d.fp, d.id)!!.lastUsed)
        post(k, batch("private", op("mark.add", "mid" to mid(hid), "atMs" to 3000)))
        assertTrue(scopes.scope(d.fp, d.id)!!.lastUsed > before)
        k.close()
    }

    @Test fun clipsMadeOnThePcCarryEverything() {
        val k = conn()
        val r = post(k, batch("public", op("clip.add", "mid" to mid(c), "start" to 100, "end" to 900, "on" to false, "tags" to JSONArray(listOf("#Fun")), "zoom" to JSONObject().put("s", 1.5).put("x", 0.1).put("y", 0.9))))
        assertEquals(200, r.code)
        val made: Clip = Store.clips(c.key).single()
        assertFalse(made.on)
        assertEquals(listOf("fun"), made.tags)
        assertEquals(1.5f, made.zoom!!.s)
        k.close()
    }
}
