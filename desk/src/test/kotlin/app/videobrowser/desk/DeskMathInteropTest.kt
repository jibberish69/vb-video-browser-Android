package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🤝 The desktop computes pairing proofs with the phone's own DeskMath file (compiled into this
 * build), checked against docs/DESK.md §5.2's test vector, and in both directions.
 */
class DeskMathInteropTest {
    private val code = "7Q2K9M4XHT"
    private val phoneFp = DeskMath.sha256("phone".toByteArray(Charsets.US_ASCII))
    private val desktopFp = DeskMath.sha256("desktop".toByteArray(Charsets.US_ASCII))

    @Test fun `the fingerprints of the vector`() {
        assertEquals("45569da57f4b7bf472d7a864ef4781451cae6383fee9fb0ae40c59aa1ce475b7", DeskMath.hex(phoneFp))
        assertEquals("68693d02ab4fbb2331b8cc39915322e48e61f06d4d1b31e7d19913202857bc8a", DeskMath.hex(desktopFp))
    }

    @Test fun `the desktop and phone proofs of the vector`() {
        assertEquals("83mM3StyC0-uP9ywP4Pqx--s0XgUG0tXUbDFp27Pe98", DeskMath.b64u(DeskMath.desktopProof(code, phoneFp, desktopFp)))
        assertEquals("QRhYaH4Gcgz8Q9cVpyXU9lc5wjIdtocpFT58rq2GwZc", DeskMath.b64u(DeskMath.phoneProof(code, phoneFp, desktopFp)))
    }

    @Test fun `codes as typed on the PC`() {
        assertEquals(code, DeskMath.normalizeCode("7q2k9-m4xht"))
        assertEquals(code, DeskMath.normalizeCode(" 7Q2K9 M4XHT "))
        assertEquals("0110000000", DeskMath.normalizeCode("OIL0000000"))
        assertNull(DeskMath.normalizeCode("7Q2K9M4XH"))
        assertNull(DeskMath.normalizeCode("7Q2K9M4XHU"))
    }

    @Test fun `the phone accepts the PC's proof, and a relay's fails`() {
        val sent = DeskMath.b64u(DeskMath.desktopProof(code, phoneFp, desktopFp))
        assertTrue(DeskMath.checkDesktopProof(sent, code, phoneFp, desktopFp))
        // A relay ends TLS with its own key: the PC sees the relay's fp, the phone sees the relay's too.
        val relayFp = DeskMath.sha256("relay".toByteArray())
        val viaRelay = DeskMath.b64u(DeskMath.desktopProof(code, relayFp, desktopFp))
        assertFalse(DeskMath.checkDesktopProof(viaRelay, code, phoneFp, relayFp))
        assertFalse(DeskMath.checkDesktopProof(viaRelay, code, phoneFp, desktopFp))
        // Neither proof can be sent back as the other.
        assertFalse(DeskMath.checkDesktopProof(DeskMath.b64u(DeskMath.phoneProof(code, phoneFp, desktopFp)), code, phoneFp, desktopFp))
        assertFalse(DeskMath.checkDesktopProof(sent, "7Q2K9M4XHV", phoneFp, desktopFp))
    }

    @Test fun `the mid vector`() {
        assertEquals("Qn3bxyE-wyekfeUpTkrqRB", DeskMath.mid(ByteArray(32) { it.toByte() }, "holiday.mp4|1048576"))
    }

    @Test fun `this PC's certificate is one the phone takes`() {
        val id = DesktopIdentity.create()
        assertTrue(DeskMath.isP256(id.cert.publicKey))
        id.cert.verify(id.cert.publicKey)
        assertTrue(id.name.matches(Regex("VB Desk [0-9A-Z]{4}")))
        assertEquals(64, id.fingerprintHex.length)
        assertEquals(id.fingerprintHex, DeskMath.hex(DeskMath.sha256(id.cert.encoded)))
    }
}
