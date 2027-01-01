package app.videobrowser.player.desk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * 🪪 Who this phone is to VB Desk: an EC P-256 key held in Android's Keystore (it never leaves it)
 * and a self-signed certificate for it. PCs pin its [fingerprint] when they pair. The name is a
 * generic `VB-xxxx`, never the phone's or its owner's.
 */
class DeskIdentity(val cert: X509Certificate, val key: PrivateKey, val name: String) {
    /** Exactly the bytes TLS hands out, so the fingerprint is over what the PC sees. */
    val der: ByteArray = cert.encoded
    val fingerprint: ByteArray = DeskMath.fingerprint(der)
    val fingerprintHex: String = DeskMath.hex(fingerprint)

    /** Gives TLS this key and this one certificate. */
    fun keyManager(): X509ExtendedKeyManager = object : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
    }

    companion object {
        const val ALIAS = "vb_desk_identity"
        private const val CRT = "identity.crt"

        /** How the identity is made: the Keystore on a phone; tests (which have none) swap in [software]. */
        @Volatile var source: (Context) -> DeskIdentity = ::keystore
        @Volatile private var cached: DeskIdentity? = null

        /** This phone's identity, made the first time. Slow the first time: call off the main thread. */
        fun get(context: Context): DeskIdentity = cached ?: synchronized(this) {
            cached ?: source(context.applicationContext).also { cached = it }
        }

        fun prefs(context: Context) = context.getSharedPreferences("desk", 0)

        /** `VB-xxxx`, the same until the key is remade. */
        fun phoneName(context: Context): String {
            val sp = prefs(context)
            val have = sp.getString("cn", null)
            if (have != null) return have
            val n = "VB-" + DeskMath.newCode().take(4)
            sp.edit().putString("cn", n).apply()
            return n
        }

        /** Good enough to hand out: P-256, and its signature checks with its own key. */
        fun usable(c: X509Certificate?): Boolean =
            c != null && DeskMath.isP256(c.publicKey) && runCatching { c.verify(c.publicKey); true }.getOrDefault(false)

        /** A key made in memory (for tests, and the desktop's own build of this rule). */
        fun software(name: String): DeskIdentity {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val der = DerCert.build(kp.public.encoded, name, DerCert.serial(), System.currentTimeMillis() - DerCert.DAY) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
            }
            return DeskIdentity(parse(der), kp.private, name)
        }

        fun parse(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        private fun dir(context: Context) = File(context.noBackupFilesDir, "desk")

        private fun keystore(context: Context): DeskIdentity {
            val name = phoneName(context)
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(ALIAS)) {
                val now = System.currentTimeMillis()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            // NONE too: TLS signs a hash it has already made (Conscrypt asks for NONEwithECDSA).
                            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                            .setCertificateSubject(X500Principal("CN=$name"))
                            .setCertificateSerialNumber(DerCert.serial())
                            .setCertificateNotBefore(Date(now - DerCert.DAY))
                            .setCertificateNotAfter(Date(DerCert.NOT_AFTER))
                            .build(),
                    )
                }.generateKeyPair()
                File(dir(context), CRT).delete()
            }
            val key = ks.getKey(ALIAS, null) as PrivateKey
            val made = ks.getCertificate(ALIAS) as? X509Certificate
            if (usable(made)) return DeskIdentity(made!!, key, name)
            // Some Keystores put in a placeholder signature: one made here instead, signed by the Keystore key.
            val file = File(dir(context), CRT)
            runCatching { parse(file.readBytes()) }.getOrNull()
                ?.takeIf { usable(it) && it.publicKey == made?.publicKey }?.let { return DeskIdentity(it, key, name) }
            val pub = made?.publicKey ?: error("no public key")
            val der = DerCert.build(pub.encoded, name, DerCert.serial(SecureRandom()), System.currentTimeMillis() - DerCert.DAY) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(key); update(tbs); sign() }
            }
            val cert = parse(der)
            val installed = runCatching {
                ks.setKeyEntry(ALIAS, key, null, arrayOf(cert))
                ks.getCertificate(ALIAS)?.encoded?.contentEquals(der) == true
            }.getOrDefault(false)
            if (!installed) {
                dir(context).mkdirs()
                file.writeBytes(der)
            }
            return DeskIdentity(cert, key, name)
        }

        /** 🧹 Forget all PCs and make a new key: the next [get] makes a new identity (and fingerprint). */
        fun forget(context: Context) = synchronized(this) {
            cached = null
            runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
            File(dir(context), CRT).delete()
            prefs(context).edit().remove("cn").apply()
        }

        internal fun resetForTest() { cached = null; source = ::keystore }
    }
}
