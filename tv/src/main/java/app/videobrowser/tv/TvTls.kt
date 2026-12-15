package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import java.net.InetAddress
import java.net.Socket
import java.security.Principal
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🔒 The TV's side of the phone's mutual TLS (docs/DESK.md §4.1): the TV's certificate goes to
 * the phone, and the phone's is taken only when its fingerprint is the one pinned at pairing.
 * TLS 1.3 or 1.2 (with only the three ECDHE-ECDSA AEAD suites), nothing older.
 */
object TvTls {
    val PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")
    val SUITES = arrayOf(
        "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
    )

    /** The phone's certificate isn't the one we expect, or isn't one at all. */
    class NotYourPhone(msg: String) : CertificateException(msg)

    /** Hands TLS this TV's one key and certificate. */
    class Keys(private val id: TvIdentity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
        override fun getPrivateKey(alias: String?) = id.key
        private companion object { const val ALIAS = "vbtv" }
    }

    /**
     * Takes the phone's certificate only when it is one self-signed P-256 certificate and, with
     * [pinned] set, its fingerprint is that one. The *extended* kind, so no host-name check is
     * added (the phone's certificate names no host: pinning replaces that).
     */
    class Pinned(private val pinned: ByteArray?) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val cert = chain?.singleOrNull() ?: throw NotYourPhone("Expected exactly one certificate")
            if (!DeskMath.isP256(cert.publicKey)) throw NotYourPhone("Not a P-256 key")
            runCatching { cert.verify(cert.publicKey) }.onFailure { throw NotYourPhone("Not self-signed") }
            if (pinned != null && !DeskMath.same(DeskMath.fingerprint(cert.encoded), pinned)) throw NotYourPhone("Fingerprint mismatch")
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Client side only")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    /** Sockets with this TV's key, [trust] for the phone, and only the versions and suites above. */
    fun socketFactory(id: TvIdentity, trust: Pinned): SSLSocketFactory {
        val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(Keys(id)), arrayOf(trust), SecureRandom()) }
        return Restricted(ctx.socketFactory)
    }

    /**
     * The phone's certificate has no host name in it, so the usual host-name check can't pass. This
     * one stands in for it, checking the pin once more on the finished session (null: pairing, when
     * [Pinned] has already checked the certificate's shape).
     */
    fun hostnameVerifier(pinned: ByteArray?) = HostnameVerifier { _, session ->
        val cert = runCatching { session.peerCertificates.singleOrNull() as? X509Certificate }.getOrNull()
        cert != null && (pinned == null || DeskMath.same(DeskMath.fingerprint(cert.encoded), pinned))
    }

    private class Restricted(private val base: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = SUITES.filter { it in base.defaultCipherSuites }.toTypedArray()
        override fun getSupportedCipherSuites(): Array<String> = SUITES.filter { it in base.supportedCipherSuites }.toTypedArray()
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket = tune(base.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = tune(base.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = tune(base.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = tune(base.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = tune(base.createSocket(address, port, localAddress, localPort))
        override fun createSocket(): Socket = tune(base.createSocket())

        private fun tune(s: Socket): Socket {
            if (s is SSLSocket) {
                s.enabledProtocols = PROTOCOLS.filter { it in s.supportedProtocols }.toTypedArray()
                s.enabledCipherSuites = SUITES.filter { it in s.supportedCipherSuites }.toTypedArray()
            }
            return s
        }
    }
}
