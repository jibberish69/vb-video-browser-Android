package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import java.net.Socket
import java.security.Principal
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🔒 The PC's side of the phone's mutual TLS (docs/DESK.md §4.1): this PC's certificate goes to
 * the phone, and the phone's is taken only when its fingerprint is the one pinned at pairing.
 * TLS 1.3 or 1.2 (with only the three ECDHE-ECDSA AEAD suites), nothing older.
 */
object DeskTls {
    val PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")
    val SUITES = arrayOf(
        "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
    )

    /** The phone's certificate isn't the one we expect, or isn't one at all. */
    class NotYourPhone(msg: String) : CertificateException(msg)

    /** Hands TLS this PC's one key and certificate. */
    class Keys(private val id: DesktopIdentity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
        override fun getPrivateKey(alias: String?) = id.key
        private companion object { const val ALIAS = "vbdesk" }
    }

    /**
     * Takes the phone's certificate only when it is one self-signed P-256 certificate and, with
     * [pinned] set, its fingerprint is that one. The *extended* kind, so Java adds no host-name
     * check (the phone's certificate names no host: pinning replaces that). [seen] is told the
     * fingerprint of every certificate that passes.
     */
    class Pinned(private val pinned: ByteArray?, private val seen: (ByteArray) -> Unit = {}) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val cert = chain?.singleOrNull() ?: throw NotYourPhone("Expected exactly one certificate")
            if (!DeskMath.isP256(cert.publicKey)) throw NotYourPhone("Not a P-256 key")
            runCatching { cert.verify(cert.publicKey) }.onFailure { throw NotYourPhone("Not self-signed") }
            val fp = DeskMath.fingerprint(cert.encoded)
            if (pinned != null && !DeskMath.same(fp, pinned)) throw NotYourPhone("Fingerprint mismatch")
            seen(fp)
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Client side only")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    fun context(id: DesktopIdentity, trust: Pinned): SSLContext =
        SSLContext.getInstance("TLS").apply { init(arrayOf(Keys(id)), arrayOf(trust), SecureRandom()) }

    /** The versions and suites above (those this Java has), and no host-name check. */
    fun parameters(ctx: SSLContext): SSLParameters {
        val supported = ctx.supportedSSLParameters
        return SSLParameters().apply {
            protocols = PROTOCOLS.filter { it in supported.protocols }.toTypedArray()
            cipherSuites = SUITES.filter { it in supported.cipherSuites }.toTypedArray()
            endpointIdentificationAlgorithm = null
        }
    }
}
