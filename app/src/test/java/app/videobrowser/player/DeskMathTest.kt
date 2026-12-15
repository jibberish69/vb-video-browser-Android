package app.videobrowser.player

import app.videobrowser.player.desk.DeskMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.SecureRandom

/** 🖥 VB Desk's plain rules, with the test vectors from docs/DESK.md (the desktop checks the same ones). */
class DeskMathTest {
    private val phoneFp = DeskMath.sha256("phone".toByteArray())
    private val desktopFp = DeskMath.sha256("desktop".toByteArray())
    private val code = "7Q2K9M4XHT"

    @Test fun theFingerprintsOfTheVectorsAreAsWritten() {
        assertEquals("45569da57f4b7bf472d7a864ef4781451cae6383fee9fb0ae40c59aa1ce475b7", DeskMath.hex(phoneFp))
        assertEquals("68693d02ab4fbb2331b8cc39915322e48e61f06d4d1b31e7d19913202857bc8a", DeskMath.hex(desktopFp))
        assertEquals("4556 9DA5 7F4B 7BF4 72D7 A864 EF47 8145\n1CAE 6383 FEE9 FB0A E40C 59AA 1CE4 75B7", DeskMath.showFingerprint(phoneFp))
        assertArrayEquals(phoneFp, DeskMath.unhex(DeskMath.hex(phoneFp)))
        assertNull(DeskMath.unhex("ABCD"))
        assertEquals("45569da5", DeskMath.logFingerprint(DeskMath.hex(phoneFp)))
    }

    @Test fun bothPairingProofsMatchTheVectors() {
        assertEquals("83mM3StyC0-uP9ywP4Pqx--s0XgUG0tXUbDFp27Pe98", DeskMath.b64u(DeskMath.desktopProof(code, phoneFp, desktopFp)))
        assertEquals("QRhYaH4Gcgz8Q9cVpyXU9lc5wjIdtocpFT58rq2GwZc", DeskMath.b64u(DeskMath.phoneProof(code, phoneFp, desktopFp)))
    }

    @Test fun aProofIsAcceptedOnlyForTheSameCodeAndTheSameFingerprintsInOrder() {
        val proof = "83mM3StyC0-uP9ywP4Pqx--s0XgUG0tXUbDFp27Pe98"
        assertTrue(DeskMath.checkDesktopProof(proof, code, phoneFp, desktopFp))
        assertFalse("swapped fingerprints", DeskMath.checkDesktopProof(proof, code, desktopFp, phoneFp))
        assertFalse("another code", DeskMath.checkDesktopProof(proof, "7Q2K9M4XHV", phoneFp, desktopFp))
        // A relay ends TLS with its own key: the phone sees the relay's fingerprint, not the desktop's.
        val relayFp = DeskMath.sha256("relay".toByteArray())
        assertFalse("relayed", DeskMath.checkDesktopProof(proof, code, phoneFp, relayFp))
        assertFalse("relayed the other way", DeskMath.checkDesktopProof(proof, code, relayFp, desktopFp))
        // The phone's answer can't be sent back as the desktop's proof.
        assertFalse("reflected", DeskMath.checkDesktopProof(DeskMath.b64u(DeskMath.phoneProof(code, phoneFp, desktopFp)), code, phoneFp, desktopFp))
        assertFalse(DeskMath.checkDesktopProof(null, code, phoneFp, desktopFp))
        assertFalse(DeskMath.checkDesktopProof("not base64!", code, phoneFp, desktopFp))
        assertFalse("short", DeskMath.checkDesktopProof(proof.take(20), code, phoneFp, desktopFp))
    }

    @Test fun equalityIsTheConstantTimeKind() {
        val a = ByteArray(32) { it.toByte() }
        assertTrue(DeskMath.same(a, a.copyOf()))
        assertFalse(DeskMath.same(a, a.copyOf().also { it[31] = 99 }))
        assertFalse(DeskMath.same(a, a.copyOf(31)))
        assertFalse(DeskMath.same(null, a))
        // Built on MessageDigest.isEqual, which compares every byte whatever the first difference.
        val src = java.io.File(System.getProperty("user.dir"), "src/main/java/app/videobrowser/player/desk/core/DeskMath.kt").readText()
        assertTrue(src.contains("MessageDigest.isEqual(a, b)"))
        assertTrue("the proof check uses it", Regex("fun checkDesktopProof[\\s\\S]*?same\\(").containsMatchIn(src))
    }

    @Test fun midsAreStableShortAndPerPairing() {
        val key = ByteArray(32) { it.toByte() }
        assertEquals("Qn3bxyE-wyekfeUpTkrqRB", DeskMath.mid(key, "holiday.mp4|1048576"))
        assertEquals(DeskMath.mid(key, "holiday.mp4|1048576"), DeskMath.mid(key.copyOf(), "holiday.mp4|1048576"))
        assertTrue(DeskMath.mid(ByteArray(32) { 7 }, "holiday.mp4|1048576") != DeskMath.mid(key, "holiday.mp4|1048576"))
        assertTrue(DeskMath.mid(key, "holiday.mp4|1048577") != DeskMath.mid(key, "holiday.mp4|1048576"))
        assertTrue(DeskMath.validMid("Qn3bxyE-wyekfeUpTkrqRB"))
        assertFalse(DeskMath.validMid("Qn3bxyE-wyekfeUpTkrqR"))
        assertFalse(DeskMath.validMid("Qn3bxyE+wyekfeUpTkrqRB"))
        assertFalse(DeskMath.validMid("../bxyE-wyekfeUpTkrqRB"))
        assertEquals(22, DeskMath.rev(key, "[]").length)
        assertEquals(DeskMath.rev(key, "[1]"), DeskMath.rev(key, "[1]"))
        assertTrue(DeskMath.rev(key, "[1]") != DeskMath.rev(key, "[2]"))
    }

    @Test fun codesUseTheCrockfordAlphabetAndAreReadForgivingly() {
        val c = DeskMath.newCode(SecureRandom())
        assertEquals(10, c.length)
        assertTrue(c.all { it in DeskMath.CODE_ALPHABET })
        assertEquals("7Q2K9-M4XHT", DeskMath.showCode(code))
        assertEquals(code, DeskMath.normalizeCode("7q2k9-m4xht"))
        assertEquals(code, DeskMath.normalizeCode(" 7Q2K9 M4XHT "))
        assertEquals("1000011111", DeskMath.normalizeCode("IOOOOLlLiI"))
        assertNull("U isn't in it", DeskMath.normalizeCode("7Q2K9M4XHU"))
        assertNull("too short", DeskMath.normalizeCode("7Q2K9M4XH"))
        assertNull("too long", DeskMath.normalizeCode("7Q2K9M4XHTT"))
        assertEquals("VB Desk on PC", DeskMath.cleanName("VB Desk\u0007 on PC\u202e"))
        assertEquals(64, DeskMath.cleanName("x".repeat(100)).length)
        assertEquals("VB Desk", DeskMath.cleanName(null))
    }

    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun onlyTheHomeNetworkMayConnectAndNeverThePhoneItself() {
        val self = ip("192.168.1.20")
        for (ok in listOf("10.0.0.5", "172.16.0.1", "172.31.255.254", "192.168.1.21", "169.254.10.10", "::ffff:192.168.1.30"))
            assertTrue(ok, DeskMath.peerAllowed(ip(ok), self))
        for (no in listOf("192.168.1.20", "::ffff:192.168.1.20", "127.0.0.1", "100.64.0.1", "100.127.255.1", "8.8.8.8", "172.32.0.1",
            "172.15.0.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "2001:db8::1"))
            assertFalse(no, DeskMath.peerAllowed(ip(no), self))
        assertTrue(DeskMath.bindable(ip("192.168.1.20")))
        assertTrue(DeskMath.bindable(ip("10.1.2.3")))
        assertFalse("link-local isn't served on", DeskMath.bindable(ip("169.254.1.1")))
        assertFalse(DeskMath.bindable(ip("100.64.1.1")))
        assertFalse(DeskMath.bindable(ip("127.0.0.1")))
        assertFalse(DeskMath.bindable(ip("0.0.0.0")))
    }

    @Test fun onlyTheWiFisOwnSubnetAndNoneOfThePhonesOwnAddresses() {
        val self = ip("192.168.1.20")
        val own = listOf(self, ip("10.8.0.2"), ip("192.168.43.1"), ip("127.0.0.1"))
        assertTrue(DeskMath.peerAllowed(ip("192.168.1.30"), self, 24, own))
        assertFalse("a hotspot's client", DeskMath.peerAllowed(ip("192.168.43.5"), self, 24, own))
        assertFalse("from the phone's own VPN address", DeskMath.peerAllowed(ip("10.8.0.2"), ip("10.8.0.9"), 8, own))
        assertFalse("link-local", DeskMath.peerAllowed(ip("169.254.1.1"), self, 24, own))
        assertFalse("the phone itself", DeskMath.peerAllowed(self, self, 24, own))
        assertFalse("public, whatever the prefix", DeskMath.peerAllowed(ip("8.8.8.8"), self, 8, own))
        assertTrue(DeskMath.peerAllowed(ip("10.1.200.3"), ip("10.1.2.3"), 16, emptyList()))
        assertFalse(DeskMath.peerAllowed(ip("10.2.0.3"), ip("10.1.2.3"), 16, emptyList()))
        assertFalse("no subnet that wide", DeskMath.peerAllowed(ip("10.2.0.3"), ip("10.1.2.3"), 4, emptyList()))
        assertTrue(DeskMath.sameSubnet(ip("192.168.1.255").address, ip("192.168.1.0").address, 24))
        assertFalse(DeskMath.sameSubnet(ip("192.168.1.21").address, ip("192.168.1.20").address, 32))
        assertTrue(DeskMath.sameSubnet(ip("172.16.5.1").address, ip("172.31.0.1").address, 12))
    }

    @Test fun rateWindowsCountPerKeyAndForget() {
        var now = 0L
        val w = DeskMath.Window(5, 60_000) { now }
        repeat(5) { assertEquals(0, w.take("a")) }
        assertTrue(w.take("a") > 0)
        assertEquals("another peer has its own", 0, w.take("b"))
        now = 60_001
        assertEquals(0, w.take("a"))
    }
}
