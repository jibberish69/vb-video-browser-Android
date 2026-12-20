package app.videobrowser.desk

import app.videobrowser.player.desk.DerCert
import app.videobrowser.player.desk.DeskMath
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

/**
 * 🪪 This PC's own key and certificate (docs/DESK.md §3.4): an EC P-256 key with a self-signed
 * certificate from the phone's own [DerCert], named "VB Desk xxxx" (4 random letters, never the
 * PC's or a person's name). The phone knows this PC by its fingerprint once they've paired.
 *
 * Kept as `identity.p12` (PKCS12) with a 32-byte random password in `identity.pw` (sealed by
 * DPAPI on Windows: `identity.pw.dpapi`; see [Sealer]).
 */
class DesktopIdentity(val key: PrivateKey, val certDer: ByteArray) {
    val cert: X509Certificate = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    val fingerprint: ByteArray = DeskMath.fingerprint(certDer)
    val fingerprintHex: String = DeskMath.hex(fingerprint)
    val name: String get() = cert.subjectX500Principal.name.substringAfter("CN=").substringBefore(',')

    /** The identity couldn't be read back (moved from another Windows user, say). */
    class Unreadable(cause: Throwable) : Exception("This PC's VB Desk key can't be read", cause)

    companion object {
        private const val ALIAS = "vbdesk"
        const val P12 = "identity.p12"
        const val PW = "identity.pw"

        /** A new key and certificate (not saved). */
        fun create(random: SecureRandom = SecureRandom()): DesktopIdentity {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()
            val suffix = String(CharArray(4) { DeskMath.CODE_ALPHABET[random.nextInt(DeskMath.CODE_ALPHABET.length)] })
            val der = DerCert.build(kp.public.encoded, "VB Desk $suffix", DerCert.serial(random), System.currentTimeMillis() - DerCert.DAY) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
            }
            return DesktopIdentity(kp.private, der)
        }

        /**
         * The identity saved in [dir], or a new one saved there when there's none yet. A key whose
         * password can't be opened throws [Unreadable]; a [Sealer] that doesn't work now throws
         * [Sealer.Broken], and then nothing is made, changed or deleted.
         */
        fun loadOrCreate(dir: Path, sealer: Sealer = Sealer.forThisPc()): DesktopIdentity {
            if (sealer is Sealer.Unavailable) throw Sealer.Broken(sealer.reason)
            val p12 = dir.resolve(P12)
            val pw = dir.resolve(PW + sealer.suffix)
            if (Files.exists(p12)) {
                adoptPlain(dir.resolve(PW), pw, sealer)
                return load(p12, pw, sealer)
            }
            val id = create()
            save(id, p12, pw, sealer)
            return id
        }

        /**
         * An unsealed file left by an older run (written when sealing wasn't used) is sealed now
         * and the plain copy deleted, so a secret never stays readable next to its key.
         */
        internal fun adoptPlain(plain: Path, sealed: Path, sealer: Sealer) {
            if (sealer.suffix.isEmpty() || plain == sealed || Files.exists(sealed) || !Files.exists(plain)) return
            DeskFiles.writePrivate(sealed, sealer.seal(Files.readAllBytes(plain)))
            Files.delete(plain)
        }

        /** 🗑 Forgets this PC's key, under every name it may have been kept: every phone must pair again. */
        fun forget(dir: Path) {
            for (n in listOf(P12, PW, PW + Sealer.Dpapi.suffix)) Files.deleteIfExists(dir.resolve(n))
        }

        private fun load(p12: Path, pw: Path, sealer: Sealer): DesktopIdentity = try {
            val password = String(sealer.open(Files.readAllBytes(pw)), Charsets.US_ASCII).toCharArray()
            val ks = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(p12).use { load(it, password) } }
            val key = ks.getKey(ALIAS, password) as PrivateKey
            val cert = ks.getCertificate(ALIAS) as X509Certificate
            password.fill('\u0000')
            DesktopIdentity(key, cert.encoded).also { check(DeskMath.isP256(it.cert.publicKey)) }
        } catch (e: Sealer.Broken) {
            throw e
        } catch (e: Exception) {
            throw Unreadable(e)
        }

        private fun save(id: DesktopIdentity, p12: Path, pw: Path, sealer: Sealer) {
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val password = DeskMath.b64u(secret)
            val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            ks.setKeyEntry(ALIAS, id.key, password.toCharArray(), arrayOf(id.cert))
            val bytes = ByteArrayOutputStream().also { ks.store(it, password.toCharArray()) }.toByteArray()
            // The password first: a key file without its password would be useless.
            DeskFiles.writePrivate(pw, sealer.seal(password.toByteArray(Charsets.US_ASCII)))
            DeskFiles.writePrivate(p12, bytes)
        }
    }
}
