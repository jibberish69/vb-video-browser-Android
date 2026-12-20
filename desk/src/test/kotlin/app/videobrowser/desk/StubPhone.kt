package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.net.HttpCore
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.Principal
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 📱 A stand-in for the phone's desk server (docs/DESK.md §4-§8) on 127.0.0.1: mutual TLS with
 * its own P-256 certificate, the client certificate required (any well-formed self-signed P-256
 * one, as the phone takes it), and `hello`, `pair`, `library`, `media` and `thumb`.
 */
class StubPhone(val code: String = "7Q2K9M4XHT") : Closeable {
    enum class Lie { NONE, BAD_PROOF, OTHER_FP_IN_HELLO, OTHER_FP_IN_PAIR }

    val id: DesktopIdentity = DesktopIdentity.create()
    val fp: ByteArray get() = id.fingerprint
    @Volatile var lie = Lie.NONE
    val paired: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    @Volatile var library = """{"area":"public","rev":"r1","videos":[]}"""
    @Volatile var rev = "r1"
    /**
     * When set, the next `/v1/library` request takes it, and waits for it before answering with
     * the library as it was when the request came (an answer still on its way).
     */
    val libraryGate = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
    /** When 0 or more, `/v1/media` sends that many bytes of a file and then nothing more (a phone gone quiet). */
    @Volatile var stallAfter = -1
    /** "METHOD target range" for each request. */
    val requests = CopyOnWriteArrayList<String>()
    /** The proofs the PCs sent (b64u). */
    val proofs = CopyOnWriteArrayList<String>()

    private val server: SSLServerSocket
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "stub-phone").apply { isDaemon = true } }
    val port: Int get() = server.localPort

    init {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(ServerKeys(id)), arrayOf(AnyP256()), SecureRandom())
        server = (ctx.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
        }
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                pool.execute { runCatching { serve(s as SSLSocket) }; runCatching { s.close() } }
            }
        }, "stub-phone-accept").apply { isDaemon = true }.start()
    }

    fun phone(pinned: ByteArray = fp) = PairedPhone(DeskMath.hex(pinned), "VB-TEST", "127.0.0.1", port)

    private fun serve(s: SSLSocket) {
        s.soTimeout = 10_000
        s.startHandshake()
        val clientFp = DeskMath.fingerprint(s.session.peerCertificates[0].encoded)
        val input = BufferedInputStream(s.inputStream)
        val out = s.outputStream
        while (true) {
            val req = HttpCore.readRequest(input) ?: return
            requests += "${req.method} ${req.target} ${req.header("Range") ?: "-"}"
            val len = req.header("Content-Length")?.toIntOrNull() ?: 0
            val body = ByteArray(len).also { var o = 0; while (o < len) { val n = input.read(it, o, len - o); if (n < 0) return; o += n } }
            route(req, String(body, Charsets.UTF_8), DeskMath.hex(clientFp), clientFp, out)
            out.flush()
        }
    }

    private fun route(req: HttpCore.Request, body: String, clientHex: String, clientFp: ByteArray, out: OutputStream) {
        val isPaired = clientHex in paired
        val path = req.path
        when {
            path == "/v1/hello" -> {
                val shownFp = if (lie == Lie.OTHER_FP_IN_HELLO) DeskMath.hex(DeskMath.sha256("other".toByteArray())) else DeskMath.hex(fp)
                json(out, 200, if (isPaired) """{"api":1,"app":"VB Player","phone":{"name":"VB-TEST","fp":"$shownFp"},"paired":true,"features":["library","media","thumb"]}"""
                else """{"api":1,"phone":{"name":"VB-TEST","fp":"$shownFp"},"paired":false,"features":[]}""")
            }
            path == "/v1/pair" && req.method == "POST" -> {
                val proof = J.parse(body)?.get("proof")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                proofs += proof.orEmpty()
                if (!DeskMath.checkDesktopProof(proof, code, fp, clientFp)) return json(out, 403, """{"error":{"code":"pair_failed","message":"Pairing failed"}}""")
                paired += clientHex
                val back = if (lie == Lie.BAD_PROOF) ByteArray(32) else DeskMath.phoneProof(code, fp, clientFp)
                val shownFp = if (lie == Lie.OTHER_FP_IN_PAIR) DeskMath.hex(DeskMath.sha256("other".toByteArray())) else DeskMath.hex(fp)
                json(out, 200, """{"v":1,"proof":"${DeskMath.b64u(back)}","phone":{"name":"VB-TEST","fp":"$shownFp"},"device":{"id":"dev1"}}""")
            }
            !isPaired -> json(out, 401, """{"error":{"code":"not_paired","message":"Not paired"}}""")
            path == "/v1/library" -> {
                val heldRev = rev
                val held = library
                libraryGate.getAndSet(null)?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                if (req.query != "area=public") return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                if (req.header("If-None-Match") == "\"$heldRev\"") {
                    out.write(HttpCore.head(304, "Not Modified", listOf("ETag" to "\"$heldRev\"", "Content-Length" to "0")))
                } else json(out, 200, held)
            }
            path.startsWith("/v1/media/") -> {
                val data = files[path.removePrefix("/v1/media/")] ?: return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                val quiet = stallAfter
                if (quiet >= 0 && req.method != "HEAD") {
                    out.write(HttpCore.head(200, "OK", listOf("Content-Type" to "video/mp4", "Content-Length" to "${data.size}")))
                    out.write(data, 0, minOf(quiet, data.size))
                    out.flush()
                    Thread.sleep(30_000)
                    return
                }
                val src = object : HttpCore.Source {
                    override val size = data.size.toLong()
                    override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                        if (pos >= data.size) return -1
                        val n = minOf(len.toLong(), data.size - pos).toInt()
                        System.arraycopy(data, pos.toInt(), buf, 0, n)
                        return n
                    }
                    override fun close() {}
                }
                HttpCore.serveRange(out, src, req.header("Range"), "video/mp4", req.method == "HEAD")
            }
            path.startsWith("/v1/thumb/") -> {
                if (files[path.removePrefix("/v1/thumb/")] == null) return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
                out.write(HttpCore.head(200, "OK", listOf("Content-Type" to "image/jpeg", "Content-Length" to "${jpeg.size}")))
                out.write(jpeg)
            }
            else -> json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
        }
    }

    private fun json(out: OutputStream, code: Int, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        out.write(HttpCore.head(code, "S", listOf("Content-Type" to "application/json; charset=utf-8", "Content-Length" to "${b.size}", "Cache-Control" to "no-store")))
        out.write(b)
    }

    override fun close() { runCatching { server.close() }; pool.shutdownNow() }

    private class ServerKeys(private val id: DesktopIdentity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("phone")
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = if (keyType == null || keyType.startsWith("EC")) "phone" else null
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = chooseServerAlias(keyType, issuers, null)
        override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
        override fun getPrivateKey(alias: String?) = id.key
    }

    /** The phone's client check (§4.1): one self-signed P-256 certificate; who it is is decided per request. */
    private class AnyP256 : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val c = chain?.singleOrNull() ?: throw CertificateException("one")
            if (!DeskMath.isP256(c.publicKey)) throw CertificateException("p256")
            c.verify(c.publicKey)
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw CertificateException("server only")
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
}
