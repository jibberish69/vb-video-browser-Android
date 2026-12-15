package app.videobrowser.tv

import app.videobrowser.player.desk.DerCert
import app.videobrowser.player.desk.DeskMath
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🧪 A stand-in for the phone's desk server on 127.0.0.1: mutual TLS with its own P-256
 * certificate (client certificate required), one request per connection, answers from [answer].
 */
class FakePhone(private val answer: (Request) -> Response) : AutoCloseable {
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val clientFp: String?)
    class Response(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
        constructor(status: Int, text: String, type: String = "application/json; charset=utf-8") :
            this(status, text.toByteArray(), mapOf("Content-Type" to type))
    }

    val requests = CopyOnWriteArrayList<Request>()
    private val cert: X509Certificate
    private val server: ServerSocket
    private val ctx: SSLContext
    val fp: ByteArray
    val port: Int get() = server.localPort

    init {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val der = DerCert.build(kp.public.encoded, "VB-TEST", DerCert.serial(), System.currentTimeMillis() - DerCert.DAY) { tbs ->
            Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
        }
        cert = TvIdentity.parse(der)
        fp = DeskMath.fingerprint(der)
        val keys = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("p")
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = "p"
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = "p"
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = kp.private
        }
        // As the phone: any one self-signed P-256 client certificate finishes the handshake.
        val trust = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val c = chain?.singleOrNull() ?: throw java.security.cert.CertificateException("one")
                if (!DeskMath.isP256(c.publicKey)) throw java.security.cert.CertificateException("p256")
                c.verify(c.publicKey)
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw java.security.cert.CertificateException()
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(trust), SecureRandom()) }
        // A plain listener, each socket wrapped in TLS after accept() (as the phone's DeskServer does).
        server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        Thread({ loop() }, "fake-phone").apply { isDaemon = true }.start()
    }

    private fun loop() {
        while (!server.isClosed) {
            val raw = try { server.accept() } catch (_: SocketException) { return }
            val s = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
            s.useClientMode = false
            s.needClientAuth = true
            Thread({ serve(s) }, "fake-phone-conn").apply { isDaemon = true }.start()
        }
    }

    private fun serve(s: SSLSocket) = s.use {
        runCatching {
            s.startHandshake()
            val clientFp = runCatching { DeskMath.hex(DeskMath.fingerprint((s.session.peerCertificates.single() as X509Certificate).encoded)) }.getOrNull()
            val input = BufferedInputStream(s.inputStream)
            val lines = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return@use
            val (method, path) = lines[0].split(' ').let { it[0] to it[1] }
            val headers = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            headers["content-length"]?.toIntOrNull()?.let { n -> input.readNBytes(n) }
            val req = Request(method, path, headers, clientFp)
            requests += req
            val r = answer(req)
            val out = s.outputStream
            val head = StringBuilder("HTTP/1.1 ${r.status} X\r\n")
            r.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
            head.append("Cache-Control: no-store\r\nContent-Length: ${r.body.size}\r\nConnection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            if (method != "HEAD") out.write(r.body)
            out.flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8.name())
            if (c == '\n'.code) return b.toString(Charsets.UTF_8.name()).trimEnd('\r')
            b.write(c)
        }
    }

    /** A paired phone record for this server, pinned to [pin] (its own fingerprint unless given). */
    fun phone(pin: ByteArray = fp) = PairedPhone(DeskMath.hex(pin), "VB-TEST", "127.0.0.1", port)

    override fun close() { server.close() }

    companion object {
        /** Tests talk to loopback; the real app allows only home-network addresses. */
        val loopbackOk: (InetAddress) -> Boolean = { it.isLoopbackAddress }

        fun hello(fp: ByteArray) =
            """{"api":1,"app":"VB Player","phone":{"name":"VB-TEST","fp":"${DeskMath.hex(fp)}"},"paired":true,"features":["library","media","thumb"]}"""
    }
}
