package app.videobrowser.tv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.videobrowser.player.desk.DerCert
import app.videobrowser.player.desk.DeskMath
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * 🪪 Who this TV is to the phone (docs/DESK.md §3): an EC P-256 key in the TV's Keystore (it never
 * leaves it) and a self-signed certificate. The phone pins its fingerprint when they pair. The
 * name is a generic `VB TV xxxx`, never the TV's or its owner's.
 */
class TvIdentity(val cert: X509Certificate, val key: PrivateKey) {
    val fingerprint: ByteArray = DeskMath.fingerprint(cert.encoded)
    val name: String = "VB TV " + DeskMath.hex(fingerprint).take(4).uppercase()

    companion object {
        const val ALIAS = "vb_tv_identity"
        private const val CRT = "identity.crt"

        /** How the identity is made: the Keystore on a TV; tests (which have none) swap in [software]. */
        @Volatile var source: (Context) -> TvIdentity = ::keystore
        @Volatile private var cached: TvIdentity? = null

        /** This TV's identity, made the first time. Slow the first time: call off the main thread. */
        fun get(context: Context): TvIdentity = cached ?: synchronized(this) {
            cached ?: source(context.applicationContext).also { cached = it }
        }

        fun usable(c: X509Certificate?): Boolean =
            c != null && DeskMath.isP256(c.publicKey) && runCatching { c.verify(c.publicKey); true }.getOrDefault(false)

        /** A key made in memory, for tests. */
        fun software(): TvIdentity {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val der = DerCert.build(kp.public.encoded, "VB TV", DerCert.serial(), System.currentTimeMillis() - DerCert.DAY) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
            }
            return TvIdentity(parse(der), kp.private)
        }

        fun parse(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        private fun keystore(context: Context): TvIdentity {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val file = File(context.noBackupFilesDir, CRT)
            if (!ks.containsAlias(ALIAS)) {
                val now = System.currentTimeMillis()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            // NONE too: TLS signs a hash it has already made (Conscrypt asks for NONEwithECDSA).
                            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                            .setCertificateSubject(X500Principal("CN=VB TV"))
                            .setCertificateSerialNumber(DerCert.serial())
                            .setCertificateNotBefore(Date(now - DerCert.DAY))
                            .setCertificateNotAfter(Date(DerCert.NOT_AFTER))
                            .build(),
                    )
                }.generateKeyPair()
                file.delete()
            }
            val key = ks.getKey(ALIAS, null) as PrivateKey
            val made = ks.getCertificate(ALIAS) as? X509Certificate
            if (usable(made)) return TvIdentity(made!!, key)
            // Some Keystores put in a placeholder signature: one made here instead, signed by the Keystore key.
            runCatching { parse(file.readBytes()) }.getOrNull()
                ?.takeIf { usable(it) && it.publicKey == made?.publicKey }?.let { return TvIdentity(it, key) }
            val pub = made?.publicKey ?: error("no public key")
            val der = DerCert.build(pub.encoded, "VB TV", DerCert.serial(), System.currentTimeMillis() - DerCert.DAY) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(key); update(tbs); sign() }
            }
            val cert = parse(der)
            val installed = runCatching {
                ks.setKeyEntry(ALIAS, key, null, arrayOf(cert))
                ks.getCertificate(ALIAS)?.encoded?.contentEquals(der) == true
            }.getOrDefault(false)
            // A public certificate only (the key stays in the Keystore), in no-backup storage.
            if (!installed) file.writeBytes(der)
            return TvIdentity(cert, key)
        }
    }
}
