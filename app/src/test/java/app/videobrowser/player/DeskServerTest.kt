package app.videobrowser.player

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Playlist
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskIdentity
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
    private val priv = VideoRef("content://media/external/video/media/2", "secret.mp4", 1000, 5000)
    private val data = ByteArray(300_000) { (it * 7).toByte() }

    /** A library with one public video ([hidden] hides it); [priv] is known to the phone but never public. */
    private inner class Fake : DeskServer.Library {
        @Volatile var hidden = false
        val listeners = CopyOnWriteArrayList<() -> Unit>()
        /** How many times the public view was built. */
        val builds = AtomicInteger()
        /** When set, the first read of a video waits for it ([firstRead] says it got there). */
        @Volatile var readGate: CountDownLatch? = null
        val firstRead = CountDownLatch(1)
        /** When set, every picture waits for it ([thumbsIn] counts them in). */
        @Volatile var thumbGate: CountDownLatch? = null
        val thumbsIn = CountDownLatch(DeskMath.MAX_THUMBS)
        fun changed() = listeners.forEach { it() }
        override fun snapshot() = builds.incrementAndGet().let { DeskSnapshot.Public(
            listOf(DeskSnapshot.Video(pub, false, 0, 1, 0, 0f, emptyList(), app.videobrowser.player.data.Look(), emptyList(), emptyList(), emptyList())),
            listOf(Playlist("pl000001", "Summer", listOf(pub), created = 1, updated = 1)),
            listOf(Edit("ed000001", "Best", listOf(EditPart(pub, 0, 1000)), created = 1, updated = 1)),
        ) }
        override fun isPublic(ref: VideoRef) = ref.key == pub.key && !hidden
        override fun open(ref: VideoRef): HttpCore.Source? = if (ref.key != pub.key) null else object : HttpCore.Source {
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

    @Before fun setUp() {
        pairing = DeskPairing(tmp.newFile("devices.bin").also { it.delete() }, plain)
        lib = Fake()
        server = DeskServer(phone, pairing, lib)
        server.peerCheck = { _, _ -> true }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After fun tearDown() = server.stop()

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

    private fun pairBody(code: String, c: Client, name: String = "VB Desk on DESKTOP-1") =
        JSONObject().put("v", 1).put("name", name)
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
}
