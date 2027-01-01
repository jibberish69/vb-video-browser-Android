package app.videobrowser.player

import app.videobrowser.player.desk.DerCert
import app.videobrowser.player.desk.DeskMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

/** 🪪 The hand-written certificate is one Java (and so Android's TLS) reads and checks as it is. */
class DerCertTest {
    @Test fun aSelfSignedCertificateParsesVerifiesAndReadsBack() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val serial = DerCert.serial()
        val notBefore = 1_765_800_000_000L - DerCert.DAY
        val der = DerCert.build(kp.public.encoded, "VB-7Q2K", serial, notBefore) { tbs ->
            Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
        }
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        cert.verify(kp.public)
        cert.verify(cert.publicKey)
        assertArrayEquals("written exactly as built", der, cert.encoded)
        assertEquals(3, cert.version)
        assertEquals("CN=VB-7Q2K", cert.subjectX500Principal.name)
        assertEquals(cert.subjectX500Principal, cert.issuerX500Principal)
        assertEquals(serial, cert.serialNumber)
        assertTrue(serial.signum() > 0 && serial.bitLength() <= 127)
        assertEquals(Date(notBefore / 1000 * 1000), cert.notBefore)
        assertEquals(Date(DerCert.NOT_AFTER), cert.notAfter)
        assertEquals("1.2.840.10045.4.3.2", cert.sigAlgOID)
        assertEquals(setOf("2.5.29.19", "2.5.29.15"), cert.criticalExtensionOIDs)
        assertEquals(setOf("2.5.29.37"), cert.nonCriticalExtensionOIDs)
        assertEquals("not a CA", -1, cert.basicConstraints)
        assertTrue("digitalSignature only", cert.keyUsage[0] && cert.keyUsage.drop(1).none { it })
        assertEquals(listOf("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2"), cert.extendedKeyUsage)
        assertTrue(cert.subjectAlternativeNames.isNullOrEmpty())
        assertTrue(DeskMath.isP256(cert.publicKey))
        assertEquals(64, DeskMath.hex(DeskMath.fingerprint(der)).length)
    }

    @Test fun anotherKeysSignatureDoesNotVerify() {
        val gen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val a = gen.generateKeyPair(); val b = gen.generateKeyPair()
        val der = DerCert.build(a.public.encoded, "VB Desk ABCD", BigInteger.ONE, 0L) { tbs ->
            Signature.getInstance("SHA256withECDSA").run { initSign(b.private); update(tbs); sign() }
        }
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        assertFalse(runCatching { cert.verify(cert.publicKey); true }.getOrDefault(false))
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        assertFalse("only P-256", DeskMath.isP256(p384.public))
    }

    @Test fun derPiecesAreMinimal() {
        assertArrayEquals(byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02), DerCert.oid("1.2.840.10045.4.3.2"))
        assertEquals(2, DerCert.tlv(0x04, ByteArray(127)).size - 127)
        assertEquals(3, DerCert.tlv(0x04, ByteArray(128)).size - 128)
        assertEquals(4, DerCert.tlv(0x04, ByteArray(300)).size - 300)
    }
}
