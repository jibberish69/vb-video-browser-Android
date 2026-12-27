package app.videobrowser.player

import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONObject
import org.junit.Assert.assertEquals
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🖥 A desk server on this computer over real TLS with the routes a test gives it, an empty
 * library, and PCs that pair with it: what `DeskRoutesTest` and `DeskCallTest` run against.
 */
class DeskRig(dir: File, routes: List<DeskRoute>?, library: DeskServer.Library = NoLibrary) {
    private val plain = object : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }

    /** Nothing in it: the routes under test bring their own data. */
    private object NoLibrary : DeskServer.Library {
        override fun snapshot() = DeskSnapshot.Public(emptyList(), emptyList(), emptyList())
        override fun isPublic(ref: VideoRef) = false
        override fun privateSnapshot(viewer: Store.Viewer) = DeskSnapshot.Private(emptyList(), emptyList(), emptyList(), emptyList())
        override fun isPrivateNow(ref: VideoRef) = false
        override fun open(ref: VideoRef): HttpCore.Source? = null
        override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? = null
        override fun addListener(l: () -> Unit) {}
        override fun removeListener(l: () -> Unit) {}
    }

    val phone = DeskIdentity.software("VB-TEST")
    val desktop = DeskIdentity.software("VB Desk TEST")
    val tv = DeskIdentity.software("VB TV TEST")
    val stranger = DeskIdentity.software("VB Desk OTHER")
    val pairing = DeskPairing(File(dir, "devices.bin").also { it.delete() }, plain)
    private val mono = { System.nanoTime() / 1_000_000 }
    val scopes = DeskScopes(mono)
    val server = if (routes == null) DeskServer(phone, pairing, library, mono = mono, scopes = scopes)
        else DeskServer(phone, pairing, library, mono = mono, scopes = scopes, routes = routes)

    init {
        server.peerCheck = { _, _ -> true }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun stop() = server.stop()

    /** A new connection as [id] (the PC by default), paired first when it isn't yet. */
    fun conn(id: DeskIdentity = desktop): Conn {
        if (pairing.byFingerprint(id.fingerprintHex) == null && id !== stranger) {
            val c = Conn(id)
            val code = pairing.newCode()
            val kind = if (id === tv) "tv" else null
            val body = JSONObject().put("v", 1).put("name", if (id === tv) "VB TV 1A2B" else "VB Desk on DESKTOP-1").apply { if (kind != null) put("kind", kind) }
                .put("proof", DeskMath.b64u(DeskMath.desktopProof(code, c.seenPhoneFp!!, id.fingerprint))).toString().toByteArray()
            assertEquals(200, c.request("POST", "/v1/pair", mapOf("Content-Type" to "application/json"), body).code)
            c.close()
        }
        return Conn(id)
    }

    fun device(id: DeskIdentity = desktop): DeskPairing.Device = pairing.byFingerprint(id.fingerprintHex)!!

    inner class Conn(val id: DeskIdentity) {
        var seenPhoneFp: ByteArray? = null
        val socket: SSLSocket
        private val input: InputStream
        val out: OutputStream get() = socket.outputStream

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

        /** Sends a request's line and headers ([headers] as given, nothing added but Host). */
        fun head(method: String, path: String, headers: Map<String, String> = emptyMap()) {
            val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: phone\r\n")
            headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray()); out.flush()
        }

        fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): Response {
            head(method, path, if (body != null) headers + ("Content-Length" to "${body.size}") else headers)
            body?.let { out.write(it); out.flush() }
            return response(method)
        }

        /** The next answer on this connection. */
        fun response(method: String = "GET"): Response {
            val status = HttpCore.readLine(input) ?: throw java.io.EOFException("closed")
            val h = LinkedHashMap<String, String>()
            while (true) { val l = HttpCore.readLine(input)!!; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val n = if (method == "HEAD" || status.contains(" 304 ")) 0 else h["content-length"]!!.toInt()
            val b = ByteArray(n); var got = 0
            while (got < n) { val r = input.read(b, got, n - got); if (r < 0) break; got += r }
            return Response(status.split(' ')[1].toInt(), h, if (got < n) b.copyOf(got) else b)
        }

        fun close() = runCatching { socket.close() }

        /** Has the server closed this connection? (The next request gets nothing.) */
        fun closedByServer(): Boolean = runCatching { request("GET", "/v1/hello"); false }.getOrDefault(true)
    }

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val json: JSONObject get() = JSONObject(String(body))
        /** Everything as bytes (no Date is ever sent). */
        val bytes: String get() = "$code\n" + headers.entries.joinToString("\n") + "\n" + String(body)
    }
}
