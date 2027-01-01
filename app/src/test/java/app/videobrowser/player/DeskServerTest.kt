package app.videobrowser.player

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinAttempts
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Playlist
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.desk.ScopeState
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🖥 VB Desk's server end to end over real TLS on this computer: software keys stand in for the
 * Keystore, and a fake library for the Store. Pairing, then only public videos, whole or in part,
 * and every private id answering exactly like an unknown one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskServerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pub = VideoRef("content://media/external/video/media/1", "holiday.mp4", 300_000, 93_000)
    /** Hidden in place: still a gallery video, marked private. Big enough for a stream of several chunks. */
    private val priv = VideoRef("content://media/external/video/media/2", "secret.mp4", 600_000, 5000)
    /** Moved into the vault: a file of VB Player's own. */
    private val vaulted = VideoRef("file:///data/user/0/app/files/private-videos/moved/trip.mp4", "trip.mp4", 2000, 3000, folder = "Vault")
    private val data = ByteArray(300_000) { (it * 7).toByte() }
    private val privData = ByteArray(600_000) { (it * 13).toByte() }
    private val vaultData = ByteArray(2000) { (it * 3).toByte() }

    /** A library with one public video ([hidden] hides it); [priv] is known to the phone but never public. */
    private inner class Fake : DeskServer.Library {
        @Volatile var hidden = false
        val listeners = CopyOnWriteArrayList<() -> Unit>()
        /** How many times the public view was built. */
        val builds = AtomicInteger()
        /** When set, the first read of a video waits for it ([firstRead] says it got there). */
        @Volatile var readGate: CountDownLatch? = null
        @Volatile var firstRead = CountDownLatch(1)
        /** When set, every picture waits for it ([thumbsIn] counts them in). */
        @Volatile var thumbGate: CountDownLatch? = null
        val thumbsIn = CountDownLatch(DeskMath.MAX_THUMBS)
        /** What the real private area holds (REAL scopes see it; DECOY never). */
        @Volatile var privateVideos: List<VideoRef> = listOf(priv, vaulted)
        @Volatile var folders: List<String> = listOf("Trips")
        /** The public video's view count: changing it changes the public view. */
        @Volatile var views = 1
        /** The media library can't be read: no view, public or private. */
        @Volatile var unreadable = false
        val privateBuilds = AtomicInteger()
        val viewers = CopyOnWriteArrayList<Store.Viewer>()
        fun changed() = listeners.forEach { it() }
        private fun v(r: VideoRef, folder: String = "") =
            DeskSnapshot.Video(r, false, 0, views, 0, 0f, emptyList(), app.videobrowser.player.data.Look(), emptyList(), emptyList(), emptyList(), folder)
        override fun privateSnapshot(viewer: Store.Viewer): DeskSnapshot.Private? {
            privateBuilds.incrementAndGet(); viewers += viewer
            if (unreadable) return null
            // As the Store answers a decoy viewer: nothing.
            val vids = if (viewer.decoy) emptyList() else privateVideos
            return DeskSnapshot.Private(vids.map { v(it, if (it == vaulted) "Trips" else "") },
                if (viewer.decoy || vids.isEmpty()) emptyList() else listOf(Playlist("pp000001", "PRIVATE LIST", listOf(priv), created = 1, updated = 1, private = true)),
                emptyList(), if (viewer.decoy) emptyList() else folders)
        }
        @Volatile var privGone = false
        override fun isPrivateNow(ref: VideoRef) = !privGone && privateVideos.any { it.key == ref.key }
        override fun snapshot() = if (unreadable) null else builds.incrementAndGet().let { DeskSnapshot.Public(
            listOf(v(pub)),
            listOf(Playlist("pl000001", "Summer", listOf(pub), created = 1, updated = 1)),
            listOf(Edit("ed000001", "Best", listOf(EditPart(pub, 0, 1000)), created = 1, updated = 1)),
        ) }
        override fun isPublic(ref: VideoRef) = ref.key == pub.key && !hidden
        override fun open(ref: VideoRef): HttpCore.Source? = when (ref.key) {
            pub.key -> source(data); priv.key -> source(privData); vaulted.key -> source(vaultData); else -> null
        }
        private fun source(data: ByteArray) = object : HttpCore.Source {
            override val size = data.size.toLong()
            override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                if (pos >= size) return -1
                val n = minOf(len.toLong(), size - pos).toInt()
                System.arraycopy(data, pos.toInt(), buf, 0, n)
                if (pos == 0L) readGate?.let { firstRead.countDown(); it.await(10, TimeUnit.SECONDS) }
                return n
            }
            override fun close() {}
        }
        override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray {
            thumbGate?.let { thumbsIn.countDown(); it.await(10, TimeUnit.SECONDS) }
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), w.toByte(), atMs.toByte())
        }
        override fun addListener(l: () -> Unit) { listeners += l }
        override fun removeListener(l: () -> Unit) { listeners -= l }
    }

    private val plain = object : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }

    private val phone = DeskIdentity.software("VB-TEST")
    private val desktop = DeskIdentity.software("VB Desk TEST")
    private val stranger = DeskIdentity.software("VB Desk OTHER")
    private lateinit var pairing: DeskPairing
    private lateinit var lib: Fake
    private lateinit var server: DeskServer
    private lateinit var scopes: DeskScopes
    private lateinit var tapper: Tapper
    private lateinit var pins: CountingPins
    /** Added to the scopes' clock: time passing without waiting for it. */
    @Volatile private var skew = 0L

    /** The phone's owner: answers each request with [answer] ("allow", "deny" or "none") after [delayMs]. */
    private inner class Tapper : DeskServer.Confirmer {
        @Volatile var answer = "allow"
        @Volatile var delayMs = 300L
        val asked = CopyOnWriteArrayList<String>()
        val dismissed = AtomicInteger()
        /** When the last tap came (System.nanoTime). */
        @Volatile var tappedAt = 0L
        override fun ask(device: DeskPairing.Device, token: ByteArray) {
            asked += device.label
            Thread {
                Thread.sleep(delayMs)
                tappedAt = System.nanoTime()
                when (answer) { "allow" -> scopes.confirm(token); "deny" -> scopes.deny(token) }
            }.start()
        }
        override fun dismiss(device: DeskPairing.Device) { dismissed.incrementAndGet() }
    }

    /** The phone's own PIN handling, counted: how often a PIN was looked at at all. */
    private class CountingPins : DeskServer.Pins {
        @Volatile var ready = true
        val classified = AtomicInteger()
        override fun ready() = ready
        override fun classify(pin: String): PinKind { classified.incrementAndGet(); return DeskServer.Pins.Phone.classify(pin) }
        override fun failed(now: Long) = DeskServer.Pins.Phone.failed(now)
        override fun succeeded() = DeskServer.Pins.Phone.succeeded()
        override fun waitMs(now: Long) = DeskServer.Pins.Phone.waitMs(now)
        override fun noteWrong(now: Long, label: String) = DeskServer.Pins.Phone.noteWrong(now, label)
    }

    private val ctx get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        Prefs.init(ctx)
        ctx.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        Privacy.lockHooks.clear()
        PinAttempts.resetForTest()
        Privacy.setPin("1234")
        Privacy.setDecoyPin("9999")
        pairing = DeskPairing(tmp.newFile("devices.bin").also { it.delete() }, plain)
        lib = Fake()
        scopes = DeskScopes(clock = { System.currentTimeMillis() + skew })
        tapper = Tapper()
        pins = CountingPins()
        server = DeskServer(phone, pairing, lib, scopes = scopes, confirmer = tapper, pins = pins)
        server.peerCheck = { _, _ -> true }
        server.confirmWaitMs = 3000
        server.changesWaitMs = 1500
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After fun tearDown() { server.stop(); Privacy.lockHooks.clear(); Privacy.resetForTest(); PinAttempts.resetForTest() }

    /** A PC: its own certificate, and the phone's fingerprint as seen in TLS. */
    private inner class Client(val id: DeskIdentity?) {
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
            val km = id?.let { arrayOf(clientKeys(it)) }
            val ctx = SSLContext.getInstance("TLS").apply { init(km, arrayOf(trust), SecureRandom()) }
            socket = ctx.socketFactory.createSocket("127.0.0.1", server.port) as SSLSocket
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
            val status = HttpCore.readLine(input)!!
            val h = LinkedHashMap<String, String>()
            while (true) { val l = HttpCore.readLine(input)!!; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val n = if (method == "HEAD" || status.contains(" 304 ")) 0 else h["content-length"]!!.toInt()
            val b = ByteArray(n); var got = 0
            while (got < n) { val r = input.read(b, got, n - got); if (r < 0) break; got += r }
            // Cut short (the server stopped the stream): only what came.
            return Response(status.split(' ')[1].toInt(), h, if (got < n) b.copyOf(got) else b)
        }

        fun close() = socket.close()

        /** Has the server closed this connection? (The next request gets nothing.) */
        fun closedByServer(): Boolean = runCatching { request("GET", "/v1/hello"); false }.getOrDefault(true)
    }

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val json: JSONObject get() = JSONObject(String(body))
        /** Everything but the Date (none is sent), as bytes. */
        val bytes: String get() = "$code\n" + headers.entries.joinToString("\n") + "\n" + String(body)
    }

    private fun clientKeys(id: DeskIdentity) = object : javax.net.ssl.X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf("me")
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = "me"
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: javax.net.ssl.SSLEngine?) = "me"
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = null
        override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
        override fun getPrivateKey(alias: String?) = id.key
    }

    private fun pairBody(code: String, c: Client, name: String = "VB Desk on DESKTOP-1", kind: String? = null) =
        JSONObject().put("v", 1).put("name", name).apply { if (kind != null) put("kind", kind) }
            .put("proof", DeskMath.b64u(DeskMath.desktopProof(code, c.seenPhoneFp!!, desktop.fingerprint))).toString().toByteArray()

    private val json = mapOf("Content-Type" to "application/json")

    private fun paired(): Client {
        val c = Client(desktop)
        val code = pairing.newCode()
        val r = c.request("POST", "/v1/pair", json, pairBody(code, c))
        assertEquals(200, r.code)
        return c
    }

    @Test fun anUnpairedPcGetsOnlyHelloAndPairing() {
        val c = Client(stranger)
        assertArrayEquals("the phone's own certificate", phone.fingerprint, c.seenPhoneFp)
        val hello = c.request("GET", "/v1/hello")
        assertEquals(200, hello.code)
        assertFalse(hello.json.getBoolean("paired"))
        assertEquals(phone.fingerprintHex, hello.json.getJSONObject("phone").getString("fp"))
        assertEquals(0, hello.json.getJSONArray("features").length())
        assertFalse("no version, counts or private hints", hello.json.has("appVersion") || hello.json.has("device"))
        assertEquals("no-store", hello.headers["cache-control"])
        assertEquals("nosniff", hello.headers["x-content-type-options"])
        assertFalse(hello.headers.containsKey("server") || hello.headers.containsKey("set-cookie"))
        for (path in listOf("/v1/library?area=public", "/v1/media/Qn3bxyE-wyekfeUpTkrqRB", "/v1/thumb/Qn3bxyE-wyekfeUpTkrqRB", "/v1/nothing")) {
            val r = c.request("GET", path)
            assertEquals(path, 401, r.code)
            assertEquals("not_paired", r.json.getJSONObject("error").getString("code"))
        }
        assertEquals("no live code", 409, c.request("POST", "/v1/pair", json, pairBody("7Q2K9M4XHT", c)).code)
        c.close()
    }

    @Test fun pairingChecksTheProofAndAnswersWithThePhonesOwn() {
        val c = Client(desktop)
        val code = pairing.newCode()
        val wrong = DeskMath.newCode()
        assertEquals(403, c.request("POST", "/v1/pair", json, pairBody(wrong, c)).code)
        assertEquals("no length", 411, c.request("POST", "/v1/pair", json).code)
        c.close()
        val c2 = Client(desktop)
        assertEquals("too big", 413, c2.request("POST", "/v1/pair", json, ByteArray(5000)).code)
        c2.close()
        val c3 = Client(desktop)
        val ok = c3.request("POST", "/v1/pair", json, pairBody(code, c3))
        assertEquals(200, ok.code)
        val phoneProof = DeskMath.unb64u(ok.json.getString("proof"))
        assertTrue(DeskMath.same(phoneProof, DeskMath.phoneProof(code, phone.fingerprint, desktop.fingerprint)))
        assertEquals(phone.fingerprintHex, ok.json.getJSONObject("phone").getString("fp"))
        assertEquals("VB Desk on DESKTOP-1", pairing.devices().single().name)
        assertEquals("used up", 409, c3.request("POST", "/v1/pair", json, pairBody(code, c3)).code)
        val hello = c3.request("GET", "/v1/hello").json
        assertTrue(hello.getBoolean("paired"))
        assertEquals(pairing.devices().single().id, hello.getJSONObject("device").getString("id"))
        c3.close()
        // Kept across a restart, wrapped.
        val again = DeskPairing(java.io.File(tmp.root, "devices.bin"), plain)
        assertEquals(desktop.fingerprintHex, again.devices().single().fp)
        assertFalse(String(java.io.File(tmp.root, "devices.bin").readBytes()).contains(desktop.fingerprintHex))
    }

    @Test fun threeWrongTriesStopTheCode() {
        val code = pairing.newCode()
        val c = Client(desktop)
        repeat(3) { assertEquals(403, c.request("POST", "/v1/pair", json, pairBody(DeskMath.newCode(), c)).code) }
        assertEquals(DeskPairing.CodeState.STOPPED, pairing.codeState())
        assertEquals("even the right code now", 409, c.request("POST", "/v1/pair", json, pairBody(code, c)).code)
        assertEquals(403, Client(desktop).let { c2 -> pairing.newCode(); c2.request("POST", "/v1/pair", json, JSONObject().put("v", 1).put("proof", "!!").toString().toByteArray()).code })
    }

    @Test fun aPairedPcSeesThePublicLibraryAndStreamsIt() {
        val c = paired()
        val midKey = pairing.devices().single().midKey
        val mid = DeskMath.mid(midKey, pub.key)
        val lib = c.request("GET", "/v1/library?area=public")
        assertEquals(200, lib.code)
        assertEquals("application/json; charset=utf-8", lib.headers["content-type"])
        assertEquals(mid, lib.json.getJSONArray("videos").getJSONObject(0).getString("mid"))
        val rev = lib.json.getString("rev")
        assertEquals("\"$rev\"", lib.headers["etag"])
        assertEquals(304, c.request("GET", "/v1/library?area=public", mapOf("If-None-Match" to "\"$rev\"")).code)
        assertEquals("only public in v1", 404, c.request("GET", "/v1/library?area=private").code)
        assertEquals(404, c.request("GET", "/v1/library").code)

        val whole = c.request("GET", "/v1/media/$mid")
        assertEquals(200, whole.code); assertArrayEquals(data, whole.body)
        assertEquals("bytes", whole.headers["accept-ranges"]); assertEquals("video/mp4", whole.headers["content-type"])
        assertEquals("no-store", whole.headers["cache-control"])
        val part = c.request("GET", "/v1/media/$mid", mapOf("Range" to "bytes=1000-1999"))
        assertEquals(206, part.code); assertArrayEquals(data.copyOfRange(1000, 2000), part.body)
        assertEquals("bytes 1000-1999/300000", part.headers["content-range"])
        val bad = c.request("GET", "/v1/media/$mid", mapOf("Range" to "bytes=300000-"))
        assertEquals(416, bad.code); assertEquals("bytes */300000", bad.headers["content-range"])
        val head = c.request("HEAD", "/v1/media/$mid")
        assertEquals(200, head.code); assertEquals("300000", head.headers["content-length"]); assertEquals(0, head.body.size)

        val thumb = c.request("GET", "/v1/thumb/$mid?atMs=5&w=100")
        assertEquals(200, thumb.code); assertEquals("image/jpeg", thumb.headers["content-type"])
        assertEquals(100.toByte(), thumb.body[2]); assertEquals(5.toByte(), thumb.body[3])
        assertEquals("w is kept within 64..640", 64.toByte(), c.request("GET", "/v1/thumb/$mid?w=10").body[2])
        assertEquals(400, c.request("GET", "/v1/thumb/$mid?w=big").code)
        assertEquals(405, c.request("PUT", "/v1/hello").code)
        assertEquals(405, c.request("POST", "/v1/library?area=public", json, ByteArray(0)).code)
        c.close()
    }

    @Test fun aPrivateIdAnswersExactlyLikeAnUnknownOne() {
        val c = paired()
        val midKey = pairing.devices().single().midKey
        c.request("GET", "/v1/library?area=public")
        val privMid = DeskMath.mid(midKey, priv.key)
        val unknown = "AAAAAAAAAAAAAAAAAAAAAA"
        for (route in listOf("/v1/media/", "/v1/thumb/")) {
            val a = c.request("GET", route + privMid)
            val b = c.request("GET", route + unknown)
            assertEquals(404, a.code)
            assertEquals(route, b.bytes, a.bytes)
            assertEquals("not_found", a.json.getJSONObject("error").getString("code"))
        }
        assertEquals(c.request("HEAD", "/v1/media/$unknown").bytes, c.request("HEAD", "/v1/media/$privMid").bytes)
        // Hidden after the library was fetched: gone at once, the same 404.
        val mid = DeskMath.mid(midKey, pub.key)
        lib.hidden = true
        assertEquals(c.request("GET", "/v1/media/$unknown").bytes, c.request("GET", "/v1/media/$mid").bytes)
        assertEquals(c.request("GET", "/v1/thumb/$unknown").bytes, c.request("GET", "/v1/thumb/$mid").bytes)
        for (p in listOf("/v1/media/$unknown/", "/v1//hello", "/v1/./hello", "/v1/media/..%2Fx", "/v1/Hello"))
            assertEquals(p, 404, c.request("GET", p).code)
        c.close()
    }

    @Test fun aForgottenPcIsCutOffAtOnce() {
        val c = paired()
        assertEquals(200, c.request("GET", "/v1/hello").code)
        pairing.forget(pairing.devices().single().id)
        assertFalse("its connection is closed", runCatching { c.request("GET", "/v1/hello").code == 200 }.getOrDefault(false))
        val again = Client(desktop)
        assertEquals(401, again.request("GET", "/v1/library?area=public").code)
        again.close()
    }

    @Test fun aPcWithoutACertificateOrFromOutsideTheHomeNetworkIsRefused() {
        assertFalse("no client certificate", runCatching { Client(null).request("GET", "/v1/hello"); true }.getOrDefault(false))
        server.peerCheck = { _, _ -> false }
        assertFalse("refused before TLS", runCatching { Client(desktop); true }.getOrDefault(false))
    }

    @Test fun aBodyOnAnyOtherRouteClosesTheConnectionRatherThanBeReadAsTheNextRequest() {
        val c = paired()
        // Read on as a request, this body would be answered (and the next answer would be out of step).
        val body = "GET /v1/hello HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray()
        assertEquals(405, c.request("POST", "/v1/library?area=public", json, body).code)
        assertTrue("closed, not read on", c.closedByServer())
        val c2 = Client(desktop)
        assertEquals(405, c2.request("POST", "/v1/hello", json, body).code)
        assertTrue(c2.closedByServer())
        val c3 = Client(desktop)
        assertEquals(405, c3.request("PUT", "/v1/hello", body = body).code)
        assertTrue(c3.closedByServer())
        val stranger = Client(this.stranger)
        assertEquals(401, stranger.request("POST", "/v1/library?area=public", json, body).code)
        assertTrue(stranger.closedByServer())
        val c4 = Client(desktop)
        assertEquals("no body: kept open", 405, c4.request("POST", "/v1/library?area=public", json, ByteArray(0)).code)
        assertEquals(200, c4.request("GET", "/v1/hello").code)
        c4.close()
    }

    @Test fun aVideoHiddenWhileItPlaysStopsThere() {
        val c = paired()
        val mid = DeskMath.mid(pairing.devices().single().midKey, pub.key)
        c.request("GET", "/v1/library?area=public")
        val gate = CountDownLatch(1)
        lib.readGate = gate
        var got: Response? = null
        val t = Thread { got = c.request("GET", "/v1/media/$mid") }.apply { start() }
        assertTrue(lib.firstRead.await(10, TimeUnit.SECONDS))
        lib.hidden = true
        lib.changed()
        gate.countDown()
        t.join(10_000)
        assertEquals(200, got!!.code)
        assertTrue("cut short: ${got!!.body.size}", got!!.body.size < data.size)
        assertTrue(c.closedByServer())
    }

    @Test fun onlyAFewPicturesAreMadeAtOnce() {
        val c = paired()
        val mid = DeskMath.mid(pairing.devices().single().midKey, pub.key)
        c.request("GET", "/v1/library?area=public")
        val gate = CountDownLatch(1)
        lib.thumbGate = gate
        val codes = CopyOnWriteArrayList<Int>()
        val busy = (1..DeskMath.MAX_THUMBS).map { Client(desktop) }
        val threads = busy.map { b -> Thread { codes += b.request("GET", "/v1/thumb/$mid").code }.apply { start() } }
        assertTrue(lib.thumbsIn.await(10, TimeUnit.SECONDS))
        val over = c.request("GET", "/v1/thumb/$mid")
        assertEquals(503, over.code)
        assertEquals("1", over.headers["retry-after"])
        gate.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals(List(DeskMath.MAX_THUMBS) { 200 }, codes.toList())
        lib.thumbGate = null
        assertEquals("free again", 200, c.request("GET", "/v1/thumb/$mid").code)
    }

    @Test fun theLibraryIsBuiltOncePerChangeNotPerPoll() {
        val c = paired()
        val first = c.request("GET", "/v1/library?area=public")
        val tag = first.headers["etag"]!!
        repeat(3) { assertEquals(304, c.request("GET", "/v1/library?area=public", mapOf("If-None-Match" to tag)).code) }
        assertEquals(200, c.request("GET", "/v1/library?area=public").code)
        assertEquals(1, lib.builds.get())
        lib.changed()
        assertEquals(304, c.request("GET", "/v1/library?area=public", mapOf("If-None-Match" to tag)).code)
        assertEquals("built again after a change", 2, lib.builds.get())
        c.close()
    }

    @Test fun connectionsStillInTheHandshakeAreFewAndTimed() {
        server.handshakeMs = 3000
        // Two that never finish their handshake: a third is closed at once, a real PC too.
        val idle = (1..DeskMath.MAX_HANDSHAKES_PER_PEER).map { Socket("127.0.0.1", server.port).apply { soTimeout = 300 } }
        Thread.sleep(200)
        val third = Socket("127.0.0.1", server.port).apply { soTimeout = 2000 }
        assertEquals("closed after accept", -1, runCatching { third.getInputStream().read() }.getOrDefault(-1))
        assertFalse(runCatching { Client(desktop); true }.getOrDefault(false))
        for (s in idle) assertTrue("still waiting", runCatching { s.getInputStream().read(); false }.getOrElse { it is java.net.SocketTimeoutException })
        // A byte now and then doesn't keep one open past the deadline.
        val drip = idle[0]
        val t0 = System.currentTimeMillis()
        var closed = false
        drip.soTimeout = 50
        // A TLS record that says 16 KiB follow, then a byte at a time.
        drip.getOutputStream().write(byteArrayOf(0x16, 0x03, 0x01, 0x40, 0x00))
        while (System.currentTimeMillis() - t0 < 6000 && !closed) {
            runCatching { drip.getOutputStream().write(0); drip.getOutputStream().flush() }.onFailure { closed = true }
            closed = closed || runCatching { drip.getInputStream().read() == -1 }.getOrDefault(false)
        }
        assertTrue("cut at the deadline", closed)
        assertTrue(System.currentTimeMillis() - t0 < 5000)
        idle.forEach { it.close() }
        // The server frees their slots once it sees them close; on a busy machine that can take
        // longer than a moment, so a real PC is let in again within a few seconds, not at once.
        val until = System.currentTimeMillis() + 3000
        var c: Client? = null
        while (c == null && System.currentTimeMillis() < until) {
            c = runCatching { Client(desktop) }.getOrNull() ?: run { Thread.sleep(100); null }
        }
        assertNotNull("a real PC gets in again once the stuck ones are gone", c)
        assertEquals(200, c!!.request("GET", "/v1/hello").code)
        c.close()
    }

    @Test fun afterStopNothingIsServedAndTheLocksAreLeftAlone() {
        val events = CopyOnWriteArrayList<Boolean>()
        server.onActive = { events += it }
        val c = paired()
        assertEquals(200, c.request("GET", "/v1/hello").code)
        assertEquals(listOf(true), events.toList())
        server.stop()
        assertTrue(c.closedByServer())
        assertEquals("the service lets go of its locks itself", listOf(true), events.toList())
    }

    /* ---------- 🔒 M3: the private area (docs/DESK.md §8.7 to §8.14) ---------- */

    private fun device() = pairing.devices().single()
    private fun midOf(r: VideoRef) = DeskMath.mid(device().midKey, r.key)
    private fun unlockBody(pin: String) = "{\"v\":1,\"pin\":\"$pin\"}".toByteArray()
    private fun unlock(c: Client, pin: String) = c.request("POST", "/v1/unlock", json, unlockBody(pin))
    private fun lock(c: Client, body: String = "") = c.request("POST", "/v1/lock", json, body.toByteArray())
    private fun state() = scopes.state(device().fp, device().id)
    private val unknown = "AAAAAAAAAAAAAAAAAAAAAA"
    /** A response's bytes without the times that differ from one to the next. */
    private fun noTimes(r: Response) = r.bytes.replace(Regex("\"(generated|until|time)\":\\d+"), "")
    private fun keys(o: JSONObject) = o.keys().asSequence().toList()

    private fun untouched() {
        assertFalse("the phone's own lock is never opened", Privacy.unlocked)
        assertFalse(Privacy.decoy)
    }

    @Test fun everyPairedDeviceIsToldThePrivateAreaExists() {
        val c = paired()
        val f = c.request("GET", "/v1/hello").json.getJSONArray("features")
        assertEquals(listOf("library", "media", "thumb", "changes", "private", "ops", "events", "put", "sealed", "remote", "backup", "jobs", "filekey", "ask", "ops2"), (0 until f.length()).map { f.getString(it) })
        Privacy.clearDecoy()
        val again = c.request("GET", "/v1/hello").json.getJSONArray("features")
        assertEquals("whatever the PIN state", f.toString(), again.toString())
        c.close()
    }

    @Test fun theRealPinAndATapOpenTheRealPrivateAreaWithHiddenInPlaceAndVaultVideos() {
        val c = paired()
        assertEquals(c.request("GET", "/v1/library?area=bogus").bytes, c.request("GET", "/v1/library?area=private").bytes)
        val t0 = System.currentTimeMillis()
        val r = unlock(c, "1234")
        assertEquals(200, r.code)
        assertEquals(listOf("scope", "until", "idleMs"), keys(r.json))
        assertEquals("private", r.json.getString("scope"))
        assertEquals(60_000L, r.json.getLong("idleMs"))
        assertTrue(r.json.getLong("until") - t0 in DeskMath.SCOPE_CAP_MS - 5000..DeskMath.SCOPE_CAP_MS + 5000)
        assertEquals("the owner was asked, naming the device only", listOf("PC VB Desk on DESKTOP-1"), tapper.asked.toList())
        assertTrue(tapper.dismissed.get() >= 1)
        assertEquals(ScopeState.REAL, state())

        val area = c.request("GET", "/v1/library?area=private")
        assertEquals(200, area.code)
        val o = area.json
        assertEquals(listOf("area", "rev", "generated", "videos", "playlists", "edits", "folders"), keys(o))
        val vids = (0 until o.getJSONArray("videos").length()).map { o.getJSONArray("videos").getJSONObject(it) }
        assertEquals(setOf("secret.mp4", "trip.mp4"), vids.map { it.getString("name") }.toSet())
        assertEquals("vaultFolder comes last", "vaultFolder", keys(vids[0]).last())
        assertEquals("Trips", vids.first { it.getString("name") == "trip.mp4" }.getString("vaultFolder"))
        assertEquals("Trips", o.getJSONArray("folders").getString(0))
        assertFalse(String(area.body).contains("content://") || String(area.body).contains("file:"))
        val tag = area.headers["etag"]!!
        assertEquals(304, c.request("GET", "/v1/library?area=private", mapOf("If-None-Match" to tag)).code)
        assertNotEquals("a private rev never matches the public one", c.request("GET", "/v1/library?area=public").json.getString("rev"), o.getString("rev"))

        // The hidden-in-place video streams like any other: whole, in part, past its end, headers only.
        val mid = midOf(priv)
        val whole = c.request("GET", "/v1/media/$mid")
        assertEquals(200, whole.code); assertArrayEquals(privData, whole.body)
        val part = c.request("GET", "/v1/media/$mid", mapOf("Range" to "bytes=10-19"))
        assertEquals(206, part.code); assertArrayEquals(privData.copyOfRange(10, 20), part.body)
        assertEquals(416, c.request("GET", "/v1/media/$mid", mapOf("Range" to "bytes=600000-")).code)
        val head = c.request("HEAD", "/v1/media/$mid")
        assertEquals(200, head.code); assertEquals("600000", head.headers["content-length"])
        // And the vault file too.
        val v = c.request("GET", "/v1/media/${midOf(vaulted)}")
        assertEquals(200, v.code); assertArrayEquals(vaultData, v.body)
        val thumb = c.request("GET", "/v1/thumb/$mid?w=100")
        assertEquals(200, thumb.code); assertEquals("image/jpeg", thumb.headers["content-type"])
        assertEquals("kept in memory: the same bytes again", String(thumb.body), String(c.request("GET", "/v1/thumb/$mid?w=100").body))
        // Hidden no longer, or binned: gone at once, an unknown mid's 404.
        lib.privGone = true
        assertEquals(c.request("GET", "/v1/media/$unknown").bytes, c.request("GET", "/v1/media/$mid").bytes)
        untouched()
        c.close()
    }

    @Test fun theDecoyPinLooksExactlyLikeAnEmptyRealArea() {
        lib.privateVideos = emptyList(); lib.folders = emptyList()
        val c = paired()
        c.request("GET", "/v1/library?area=public")
        val mid = midOf(priv)
        fun round(pin: String): List<String> {
            val u = unlock(c, pin)
            val lag = (System.nanoTime() - tapper.tappedAt) / 1_000_000
            assertTrue("answered within 200 ms of the tap: $lag", lag in 0..200)
            val library = c.request("GET", "/v1/library?area=private")
            val pubRev = c.request("GET", "/v1/library?area=public").json.getString("rev")
            val changes = c.request("GET", "/v1/changes?since=$pubRev&privateSince=&open=1")
            val out = listOf(noTimes(u), noTimes(library), changes.bytes,
                c.request("GET", "/v1/media/$mid").bytes, c.request("HEAD", "/v1/media/$mid").bytes, c.request("GET", "/v1/thumb/$mid").bytes)
            assertEquals(200, u.code); assertEquals(200, library.code)
            assertEquals(204, lock(c).code)
            return out
        }
        val real = round("1234")
        val decoy = round("9999")
        for (i in real.indices) assertEquals("answer $i", real[i], decoy[i])
        assertEquals("the same prompt both times", listOf("PC VB Desk on DESKTOP-1", "PC VB Desk on DESKTOP-1"), tapper.asked.toList())
        assertTrue("built for the decoy viewer", lib.viewers.contains(Store.Viewer(private = true, decoy = true)))
        assertTrue("and the real one", lib.viewers.contains(Store.Viewer(private = true, decoy = false)))
        // The media library unread: 503 for both, alike.
        lib.unreadable = true
        assertEquals(200, unlock(c, "9999").code)
        val d503 = c.request("GET", "/v1/library?area=private").bytes
        lock(c)
        assertEquals(200, unlock(c, "1234").code)
        assertEquals(d503, c.request("GET", "/v1/library?area=private").bytes)
        assertTrue(d503.startsWith("503"))
        untouched()
        c.close()
    }

    @Test fun underDecoyEvenAKnownPrivateMidIsAnUnknownOne() {
        val c = paired()
        c.request("GET", "/v1/library?area=public")
        val unknownAnswers = listOf("GET /v1/media/", "HEAD /v1/media/", "GET /v1/thumb/").map { k ->
            val (m, route) = k.split(' ')
            c.request(m, route + unknown).bytes
        }
        fun same(why: String) {
            for (r in listOf(priv, vaulted)) {
                val m = midOf(r)
                assertEquals(why, unknownAnswers, listOf(c.request("GET", "/v1/media/$m").bytes, c.request("HEAD", "/v1/media/$m").bytes, c.request("GET", "/v1/thumb/$m").bytes))
            }
        }
        same("no scope")
        assertEquals(200, unlock(c, "9999").code)
        assertEquals(ScopeState.DECOY, state())
        same("decoy")
        assertEquals(0, c.request("GET", "/v1/library?area=private").json.getJSONArray("videos").length())
        lock(c)
        assertEquals(200, unlock(c, "1234").code)
        assertEquals(200, c.request("GET", "/v1/media/${midOf(priv)}").code)
        c.close()
    }

    @Test fun aWrongPinIsCountedLoggedAndAnsweredAfterASecond() {
        val c = paired()
        val t0 = System.currentTimeMillis()
        val r = unlock(c, "5555")
        val took = System.currentTimeMillis() - t0
        assertEquals(403, r.code)
        assertEquals("wrong_pin", r.json.getJSONObject("error").getString("code"))
        assertEquals("Wrong PIN", r.json.getJSONObject("error").getString("message"))
        assertTrue("1 s to 3 s: $took", took in 1000..3000)
        assertFalse(r.headers.containsKey("retry-after"))
        assertEquals(1, PinAttempts.count())
        assertEquals(1, Prefs.wrongPinTimes.size)
        val from = Prefs.wrongPinFrom.single()
        assertEquals("${Prefs.wrongPinTimes.single()}\tPC VB Desk on DESKTOP-1", from)
        val line = app.videobrowser.player.data.BreakInLog.line(Prefs.wrongPinTimes.single(), "20 Dec", "14:03", app.videobrowser.player.data.BreakInLog.from(Prefs.wrongPinFrom))
        assertEquals("• 20 Dec 14:03 · PC VB Desk on DESKTOP-1: wrong PIN", line)
        assertTrue("nobody was asked", tapper.asked.isEmpty())
        // A wrong PIN ends an open scope.
        assertEquals(200, unlock(c, "1234").code)
        assertEquals(ScopeState.REAL, state())
        assertEquals(0, PinAttempts.count())
        assertEquals(403, unlock(c, "5556").code)
        assertEquals(ScopeState.NONE, state())
        untouched()
        c.close()
    }

    @Test fun afterThreeWrongPinsTheNextTryWaitsAndIsNeverLookedAt() {
        val c = paired()
        repeat(2) { assertFalse(unlock(c, "5555").headers.containsKey("retry-after")) }
        val third = unlock(c, "5555")
        assertEquals(403, third.code)
        assertTrue("the wait comes with the third", third.headers["retry-after"]!!.toInt() in 1..5)
        val looked = pins.classified.get()
        val hashes = Privacy.hashCount
        val logged = Prefs.wrongPinTimes.size
        val r = unlock(c, "1234")
        assertEquals(429, r.code)
        assertTrue(r.headers["retry-after"]!!.toInt() in 1..5)
        assertEquals("the PIN wasn't classified", looked, pins.classified.get())
        assertEquals(hashes, Privacy.hashCount)
        assertEquals("not logged", logged, Prefs.wrongPinTimes.size)
        assertEquals("not counted", 3, PinAttempts.count())
        // The phone's own right PIN lets devices try again at once.
        PinAttempts.succeeded()
        assertEquals(0, PinAttempts.waitMs(System.currentTimeMillis()))
        c.close()
    }

    @Test fun aDecoyPinSentAndCancelledNeverClearsTheBackoff() {
        val c = paired()
        repeat(2) { assertEquals(403, unlock(c, "5555").code) }
        assertEquals(2, PinAttempts.count())
        // The decoy PIN (the one a snoop may well have), then cancelled before anyone taps.
        tapper.answer = "none"
        server.confirmWaitMs = 10_000
        var waiting: Response? = null
        val t = Thread { waiting = runCatching { unlock(Client(desktop), "9999") }.getOrNull() }.apply { start() }
        val until = System.currentTimeMillis() + 5000
        while (state() != ScopeState.PENDING && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(ScopeState.PENDING, state())
        assertEquals("a right PIN alone resets nothing", 2, PinAttempts.count())
        assertEquals(204, lock(c, "{\"reason\":\"cancel\"}").code)
        t.join(5000)
        assertEquals(403, waiting!!.code)
        assertEquals("cancelled: still not reset", 2, PinAttempts.count())
        // So the next wrong one is the third in a row, and the wait comes with it.
        val third = unlock(c, "5556")
        assertEquals(403, third.code)
        assertEquals(3, PinAttempts.count())
        assertTrue(third.headers.containsKey("retry-after"))
        c.close()
    }

    @Test fun triesSentAtOnceAreLookedAtOneByOne() {
        // Ten wrong PINs in a row, the last long ago: the next try may come now, and only one.
        val past = android.os.SystemClock.elapsedRealtime() - 400_000
        repeat(10) { PinAttempts.failed(past) }
        assertEquals(0L, PinAttempts.waitMs(android.os.SystemClock.elapsedRealtime()))
        paired().close()
        val clients = (0 until 5).map { Client(desktop) }
        val go = CountDownLatch(1)
        val codes = CopyOnWriteArrayList<Int>()
        val looked = pins.classified.get()
        val threads = clients.mapIndexed { i, cl ->
            Thread { go.await(); codes += runCatching { unlock(cl, "5${i}55").code }.getOrDefault(-1) }.apply { start() }
        }
        go.countDown()
        threads.forEach { it.join(15_000) }
        assertEquals("one PIN looked at: $codes", looked + 1, pins.classified.get())
        assertEquals(listOf(403, 429, 429, 429, 429), codes.sorted())
        assertEquals(11, PinAttempts.count())
        clients.forEach { it.close() }
    }

    @Test fun underDecoyAnUnknownMidCostsWhatItDoesUnderAnEmptyRealArea() {
        lib.privateVideos = emptyList(); lib.folders = emptyList()
        val c = paired()
        c.request("GET", "/v1/library?area=public")
        val unknownMedia = c.request("GET", "/v1/media/$unknown").bytes
        val unknownThumb = c.request("GET", "/v1/thumb/$unknown").bytes
        fun round(pin: String, viewer: Store.Viewer): List<String> {
            assertEquals(200, unlock(c, pin).code)
            val before = lib.privateBuilds.get()
            // Before any private library: the lookup builds the private view, for either PIN.
            val media = c.request("GET", "/v1/media/$unknown").bytes
            assertEquals("built on the first lookup", before + 1, lib.privateBuilds.get())
            assertEquals(viewer, lib.viewers.last())
            val thumb = c.request("GET", "/v1/thumb/$unknown").bytes
            assertEquals("and kept for this scope", before + 1, lib.privateBuilds.get())
            assertEquals(204, lock(c).code)
            return listOf(media, thumb)
        }
        val real = round("1234", Store.Viewer(private = true, decoy = false))
        val decoy = round("9999", Store.Viewer(private = true, decoy = true))
        assertEquals(listOf(unknownMedia, unknownThumb), real)
        assertEquals(real, decoy)
        c.close()
    }

    @Test fun malformedTriesAreRefusedUnlookedAtAndThenRateLimited() {
        val c = paired()
        for (b in listOf("{\"v\":1,\"pin\":\"12\"}", "not json", "{\"v\":2,\"pin\":\"1234\"}", "{\"v\":1,\"pin\":1234}", "{\"v\":1,\"pin\":\"12a4\"}"))
            assertEquals(b, 400, c.request("POST", "/v1/unlock", json, b.toByteArray()).code)
        val over = unlock(c, "1234")
        assertEquals("5 a minute from one device", 429, over.code)
        assertTrue(over.headers["retry-after"]!!.toLong() in 1..60)
        assertEquals(0, pins.classified.get())
        assertTrue("nothing logged", Prefs.wrongPinTimes.isEmpty() && Prefs.wrongPinFrom.isEmpty())
        assertEquals(0, PinAttempts.count())
        c.close()
    }

    @Test fun unlockAndLockKeepTheFramingRules() {
        val s = Client(stranger)
        assertEquals(401, s.request("POST", "/v1/unlock", json, unlockBody("1234")).code)
        s.close()
        val c = paired()
        for (p in listOf("/v1/unlock", "/v1/lock")) {
            val r = c.request("GET", p)
            assertEquals(405, r.code); assertEquals("POST", r.headers["allow"])
        }
        assertEquals(405, c.request("HEAD", "/v1/changes").code)
        assertEquals(411, c.request("POST", "/v1/unlock", json).code)
        val c2 = Client(desktop)
        assertEquals(413, c2.request("POST", "/v1/unlock", json, ByteArray(5000)).code)
        val c3 = Client(desktop)
        pins.ready = false
        val busy = unlock(c3, "1234")
        assertEquals(503, busy.code); assertEquals("5", busy.headers["retry-after"])
        pins.ready = true
        assertEquals(411, c3.request("POST", "/v1/lock", json).code)
        val c4 = Client(desktop)
        assertEquals(413, c4.request("POST", "/v1/lock", json, ByteArray(5000)).code)
        assertEquals(0, pins.classified.get())
        c4.close()
    }

    @Test fun aRequestNotAllowedOnThePhoneIsNotConfirmed() {
        val c = paired()
        c.request("GET", "/v1/library?area=public")
        tapper.answer = "deny"
        val denied = unlock(c, "1234")
        assertEquals(403, denied.code)
        assertEquals("not_confirmed", denied.json.getJSONObject("error").getString("code"))
        assertEquals(ScopeState.NONE, state())
        tapper.answer = "none"
        server.confirmWaitMs = 800
        assertEquals("no answer in time", 403, unlock(c, "9999").code)
        assertEquals(ScopeState.NONE, state())
        // Waiting for the tap: a second try is told so, and nothing private shows meanwhile.
        server.confirmWaitMs = 10_000
        var waiting: Response? = null
        val t = Thread { waiting = runCatching { unlock(c, "1234") }.getOrNull() }.apply { start() }
        val until = System.currentTimeMillis() + 5000
        while (state() != ScopeState.PENDING && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(ScopeState.PENDING, state())
        val c2 = Client(desktop)
        val again = unlock(c2, "1234")
        assertEquals(409, again.code)
        assertEquals("unlock_pending", again.json.getJSONObject("error").getString("code"))
        assertEquals(c2.request("GET", "/v1/library?area=bogus").bytes, c2.request("GET", "/v1/library?area=private").bytes)
        assertEquals(c2.request("GET", "/v1/media/$unknown").bytes, c2.request("GET", "/v1/media/${midOf(priv)}").bytes)
        assertTrue(c2.request("GET", "/v1/changes?since=&open=1").json.getBoolean("locked"))
        // Cancelled from the device: the waiting request ends at once.
        val t0 = System.currentTimeMillis()
        assertEquals(204, lock(c2, "{\"reason\":\"cancel\"}").code)
        t.join(5000)
        assertEquals(403, waiting!!.code)
        assertTrue(System.currentTimeMillis() - t0 < 2000)
        assertEquals(ScopeState.NONE, state())
        untouched()
        c2.close()
    }

    @Test fun lockAlwaysAnswers204() {
        val c = paired()
        val none = lock(c)
        assertEquals(204, none.code); assertEquals("0", none.headers["content-length"])
        assertEquals("a bad body locks too", 204, lock(c, "garbage{").code)
        assertEquals(200, unlock(c, "1234").code)
        val real = lock(c, "{\"reason\":\"user\"}")
        assertEquals(none.bytes, real.bytes)
        assertEquals(ScopeState.NONE, state())
        assertEquals(c.request("GET", "/v1/library?area=bogus").bytes, c.request("GET", "/v1/library?area=private").bytes)
        assertEquals(204, lock(c, "{\"reason\":\"something new\"}").code)
        c.close()
    }

    /** Streams [m] on [c] until its first read, runs [cut], and lets it go: the stream stops short and the connection closes. */
    private fun cutShort(c: Client, cut: () -> Unit) {
        val gate = CountDownLatch(1)
        lib.firstRead = CountDownLatch(1)
        lib.readGate = gate
        var got: Response? = null
        val t = Thread { got = runCatching { c.request("GET", "/v1/media/${midOf(priv)}") }.getOrNull() }.apply { start() }
        assertTrue(lib.firstRead.await(10, TimeUnit.SECONDS))
        cut()
        gate.countDown()
        t.join(10_000)
        lib.readGate = null
        assertTrue("cut short", got == null || got!!.body.size < privData.size)
        assertTrue(c.closedByServer())
    }

    @Test fun privateStreamsAreCutWhenTheScopeEnds() {
        Privacy.lockHooks += DeskScopes.phoneLockHook(scopes) { false }
        val c = paired()
        val other = Client(desktop)
        assertEquals(200, unlock(other, "1234").code)
        cutShort(Client(desktop)) { assertEquals(204, lock(other).code) }

        assertEquals(200, unlock(other, "1234").code)
        // Leaving the phone's private screens, or its screen turning off (setting off), ends nothing.
        Privacy.lock()
        Privacy.lock(LockCause.SCREEN_OFF)
        assertEquals(ScopeState.REAL, state())
        cutShort(Client(desktop)) { Privacy.lock(LockCause.MANUAL) }
        assertEquals(ScopeState.NONE, state())

        assertEquals(200, unlock(other, "1234").code)
        cutShort(Client(desktop)) { skew += 61_000 }
        assertEquals("idle", ScopeState.NONE, state())

        assertEquals(200, unlock(other, "1234").code)
        cutShort(Client(desktop)) { Thread { server.stop() }.start(); Thread.sleep(300) }
        assertEquals(ScopeState.NONE, scopes.state(pairing.devices().single().fp, pairing.devices().single().id))
        untouched()
        c.close()
    }

    @Test fun thePublicLibraryNeverMovesWithThePrivateArea() {
        val c = paired()
        fun pub() = c.request("GET", "/v1/library?area=public").let { it.json.getString("rev") to noTimes(it) }
        val before = pub()
        assertEquals(200, unlock(c, "1234").code)
        val during = pub()
        lib.privateVideos = listOf(priv)
        lib.changed()
        val afterPrivateChange = pub()
        lock(c)
        assertEquals(200, unlock(c, "9999").code)
        val decoy = pub()
        lock(c)
        assertEquals(before, during)
        assertEquals(before, afterPrivateChange)
        assertEquals(before, decoy)
        assertEquals(before, pub())
        c.close()
    }

    @Test fun changesAnswersOnWhatTheDeviceMaySeeOnly() {
        val c = paired()
        val rev = c.request("GET", "/v1/library?area=public").json.getString("rev")
        assertEquals(400, c.request("GET", "/v1/changes").code)
        assertEquals(400, c.request("GET", "/v1/changes?since=!!").code)
        assertEquals(400, c.request("GET", "/v1/changes?since=$rev&open=2").code)
        val first = c.request("GET", "/v1/changes?since=")
        assertEquals(listOf("rev", "privateRev", "locked"), keys(first.json))
        assertEquals(rev, first.json.getString("rev")); assertEquals("", first.json.getString("privateRev")); assertTrue(first.json.getBoolean("locked"))
        // Nothing changes: it waits to the cap.
        var t0 = System.currentTimeMillis()
        assertEquals(rev, c.request("GET", "/v1/changes?since=$rev").json.getString("rev"))
        assertTrue(System.currentTimeMillis() - t0 >= 1400)
        // A public change wakes it.
        fun later(path: String, after: Long = 300, action: () -> Unit): Pair<Response, Long> {
            val w = Client(desktop)
            var r: Response? = null
            val start = System.currentTimeMillis()
            val t = Thread { r = w.request("GET", path) }.apply { start() }
            Thread.sleep(after); action()
            t.join(5000)
            w.close()
            return r!! to System.currentTimeMillis() - start
        }
        val (woke, took) = later("/v1/changes?since=$rev") { lib.views = 2; lib.changed() }
        assertNotEquals(rev, woke.json.getString("rev"))
        assertTrue(took < 1200)
        val rev2 = woke.json.getString("rev")
        // Thinks it's open while it isn't: at once.
        t0 = System.currentTimeMillis()
        assertTrue(c.request("GET", "/v1/changes?since=$rev2&open=1").json.getBoolean("locked"))
        assertTrue(System.currentTimeMillis() - t0 < 1000)

        // REAL: a private change wakes it.
        assertEquals(200, unlock(c, "1234").code)
        val p1 = c.request("GET", "/v1/changes?since=$rev2&open=1").json
        assertFalse(p1.getBoolean("locked"))
        val prev = p1.getString("privateRev")
        assertEquals(c.request("GET", "/v1/library?area=private").json.getString("rev"), prev)
        val (privWoke, privTook) = later("/v1/changes?since=$rev2&privateSince=$prev&open=1") { lib.privateVideos = listOf(priv); lib.changed() }
        assertNotEquals(prev, privWoke.json.getString("privateRev"))
        assertTrue(privTook < 1200)
        // And a lock wakes it with locked:true.
        val nowPrev = privWoke.json.getString("privateRev")
        val (locked, lockTook) = later("/v1/changes?since=$rev2&privateSince=$nowPrev&open=1") { scopes.endAll(EndReason.PHONE_LOCK) }
        assertTrue(locked.json.getBoolean("locked")); assertEquals("", locked.json.getString("privateRev"))
        assertTrue(lockTook < 1200)

        // DECOY: a private change wakes nobody, and its rev never moves.
        assertEquals(200, unlock(c, "9999").code)
        val d = c.request("GET", "/v1/changes?since=$rev2&open=1").json.getString("privateRev")
        val (still, stillTook) = later("/v1/changes?since=$rev2&privateSince=$d&open=1") { lib.privateVideos = listOf(priv, vaulted); lib.changed() }
        assertEquals(d, still.json.getString("privateRev"))
        assertTrue("waited to the cap: $stillTook", stillTook >= 1400)
        lock(c)

        // A second wait lets the first go at once.
        val w1 = Client(desktop)
        var r1: Response? = null
        val start = System.currentTimeMillis()
        val t1 = Thread { r1 = w1.request("GET", "/v1/changes?since=$rev2") }.apply { start() }
        Thread.sleep(300)
        val t2 = Thread { c.request("GET", "/v1/changes?since=$rev2") }.apply { start() }
        t1.join(5000)
        assertEquals(200, r1!!.code)
        assertTrue(System.currentTimeMillis() - start < 1200)
        t2.join(5000)
        // Never counted as use.
        untouched()
        w1.close()
    }

    @Test fun forgettingOrPairingAgainEndsTheScopeAndATvIsNamedAsOne() {
        val c = paired()
        assertEquals(200, unlock(c, "1234").code)
        val old = device()
        assertEquals(ScopeState.REAL, state())
        // Paired again (as VB TV): the reply still gets through, and the old scope is gone.
        val c2 = Client(desktop)
        val code = pairing.newCode()
        val r = c2.request("POST", "/v1/pair", json, pairBody(code, c2, "VB TV 1A2B", "tv"))
        assertEquals(200, r.code)
        assertEquals(ScopeState.NONE, scopes.state(old.fp, old.id))
        assertEquals(ScopeState.NONE, state())
        assertEquals("tv", device().kind)
        assertTrue("its old connection is closed", c.closedByServer())
        assertEquals(403, unlock(c2, "4321").code)
        assertTrue(Prefs.wrongPinFrom.last().endsWith("\tTV VB TV 1A2B"))
        assertEquals(200, unlock(c2, "1234").code)
        assertEquals(listOf("PC VB Desk on DESKTOP-1", "TV VB TV 1A2B"), tapper.asked.toList())
        val fp = device().fp
        pairing.forget(device().id)
        assertEquals(ScopeState.NONE, scopes.state(fp, old.id))
        assertTrue(scopes.open().isEmpty())
    }

    @Test fun nothingOfThePrivateAreaLandsOnThePhonesDisk() {
        val c = paired()
        fun listing() = listOf(tmp.root, ctx.filesDir, ctx.cacheDir, ctx.noBackupFilesDir)
            .flatMap { d -> d.walkTopDown().filter { it.isFile }.map { it.path + ":" + it.length() }.toList() }.sorted()
        val before = listing()
        assertEquals(200, unlock(c, "1234").code)
        c.request("GET", "/v1/library?area=private")
        c.request("GET", "/v1/media/${midOf(priv)}")
        c.request("GET", "/v1/thumb/${midOf(priv)}")
        c.request("GET", "/v1/changes?since=&open=1")
        lock(c)
        assertEquals(before, listing())
        assertEquals(listOf("devices.bin"), tmp.root.list()!!.toList())
        c.close()
    }
}
