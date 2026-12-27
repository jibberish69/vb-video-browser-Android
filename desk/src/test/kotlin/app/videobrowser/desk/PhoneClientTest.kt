package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

/** 📡 PhoneClient and pairing over real mutual TLS, against [StubPhone] on 127.0.0.1. */
class PhoneClientTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }

    @After fun tearDown() = phone.close()

    private fun pairing() = PhoneClient.Pairing(me, "127.0.0.1", phone.port, anyAddress)

    private fun pairedClient(): PhoneClient {
        val p = pairing()
        val paired = p.pair(p.look(), phone.code, "VB Desk on TEST")
        return PhoneClient(me, paired, anyAddress)
    }

    @Test fun `look shows the fingerprint seen in TLS`() {
        val seen = pairing().look()
        assertArrayEquals(phone.fp, seen.phoneFp)
        assertFalse(seen.hello.paired)
        assertEquals("VB-TEST", seen.hello.phoneName)
    }

    @Test fun `pairing proves the code over both fingerprints, and pins the phone`() {
        val p = pairing()
        val paired = p.pair(p.look(), "7q2k9-m4xht", "VB Desk on TEST")
        assertEquals(DeskMath.hex(phone.fp), paired.fp)
        assertEquals("dev1", paired.deviceId)
        assertEquals("127.0.0.1", paired.host)
        // What went on the wire is DeskMath's own proof over the fingerprints of that very session.
        assertEquals(DeskMath.b64u(DeskMath.desktopProof(phone.code, phone.fp, me.fingerprint)), phone.proofs.single())
        assertTrue(me.fingerprintHex in phone.paired)
    }

    @Test fun `a wrong code is refused by the phone`() {
        val p = pairing()
        try {
            p.pair(p.look(), "0000000000", "x"); fail()
        } catch (e: PhoneClient.PhoneError) {
            assertEquals(403, e.status)
            assertEquals("pair_failed", e.code)
            assertTrue(phoneTrouble(e).contains("code isn't right"))
        }
    }

    @Test fun `a malformed code never leaves the PC`() {
        val p = pairing()
        val seen = p.look()
        try { p.pair(seen, "SHORT", "x"); fail() } catch (_: IllegalArgumentException) {}
        assertTrue(phone.proofs.isEmpty())
    }

    @Test fun `a phone whose proof is wrong is not kept`() {
        phone.lie = StubPhone.Lie.BAD_PROOF
        val p = pairing()
        try { p.pair(p.look(), phone.code, "x"); fail() } catch (e: DeskTls.NotYourPhone) {
            assertTrue(phoneTrouble(e).contains("may not be your phone"))
        }
    }

    @Test fun `a pairing answer naming another certificate is not kept`() {
        phone.lie = StubPhone.Lie.OTHER_FP_IN_PAIR
        val p = pairing()
        try { p.pair(p.look(), phone.code, "x"); fail() } catch (_: DeskTls.NotYourPhone) {}
    }

    @Test fun `hello naming another certificate than the one in TLS is refused`() {
        phone.lie = StubPhone.Lie.OTHER_FP_IN_HELLO
        try { pairing().look(); fail() } catch (_: DeskTls.NotYourPhone) {}
    }

    @Test fun `pairing against a phone that changed its key fails before the proof is sent`() {
        val p = pairing()
        val seen = p.look()
        val other = PhoneClient.Pairing.Seen(DeskMath.sha256("someone else".toByteArray()), seen.hello)
        try { p.pair(other, phone.code, "x"); fail() } catch (e: IOException) {
            assertTrue(phoneTrouble(e).contains("may not be your phone"))
        }
        assertTrue(phone.proofs.isEmpty())
    }

    @Test fun `a pinned client reads hello and the library, and honours the rev`() {
        phone.library = """{"area":"public","rev":"r1","generated":5,"videos":[
            {"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"holiday.mp4","size":10,"durationMs":93000,
             "clips":[{"id":"a","start":1000,"end":5000,"repeat":2,"on":true,"created":3}]}]}"""
        pairedClient().use { c ->
            val h = c.checkHello()
            assertTrue(h.paired)
            val lib = (c.library(null) as PhoneClient.LibraryAnswer.Changed).library
            assertEquals("r1", lib.rev)
            assertEquals("holiday.mp4", lib.videos.single().ref.name)
            assertEquals(PhoneClient.LibraryAnswer.Same, c.library("r1"))
            assertTrue(phone.requests.any { it.startsWith("GET /v1/library?area=public") })
        }
    }

    @Test fun `a pinned client refuses a phone with another fingerprint`() {
        val p = pairing()
        p.pair(p.look(), phone.code, "x")
        val wrongPin = phone.phone(DeskMath.sha256("not the phone".toByteArray()))
        val before = phone.requests.size
        PhoneClient(me, wrongPin, anyAddress).use { c ->
            try { c.hello(); fail() } catch (e: IOException) {
                assertTrue(phoneTrouble(e).contains("may not be your phone"))
            }
        }
        assertEquals("no request got through", before, phone.requests.size)
    }

    @Test fun `an unpaired certificate gets not_paired`() {
        val stranger = PhoneClient(DesktopIdentity.create(), phone.phone(), anyAddress)
        stranger.use { c ->
            try { c.library(null); fail() } catch (e: PhoneClient.PhoneError) { assertEquals("not_paired", e.code) }
            try { c.checkHello(); fail() } catch (e: PhoneClient.PhoneError) { assertEquals("not_paired", e.code) }
        }
    }

    @Test fun `media ranges pass through, and unknown mids are null`() {
        val mid = "Qn3bxyE-wyekfeUpTkrqRB"
        phone.files[mid] = ByteArray(1000) { it.toByte() }
        pairedClient().use { c ->
            val a = c.open(mid, "bytes=10-19", false)!!
            a.use {
                assertEquals(206, a.status)
                assertEquals("bytes 10-19/1000", a.headers.toMap()["Content-Range"])
                assertArrayEquals(ByteArray(10) { (it + 10).toByte() }, a.body.readBytes())
            }
            assertTrue(phone.requests.any { it == "GET /v1/media/$mid bytes=10-19" })
            assertNull(c.open("AAAAAAAAAAAAAAAAAAAAAA", null, false))
            assertNull(c.open("../etc", null, false))
            assertEquals(1000, RangeReader(c, mid, -1).size())
            assertEquals(4, c.thumb(mid)!!.size)
        }
    }

    @Test fun `close cuts a stream that is still open`() {
        val mid = "Qn3bxyE-wyekfeUpTkrqRB"
        phone.files[mid] = ByteArray(16 * 1024 * 1024)
        val c = pairedClient()
        val a = c.open(mid, null, false)!!
        assertTrue(a.body.read(ByteArray(1024)) > 0)
        c.close()
        val left = runCatching {
            var total = 0L
            val buf = ByteArray(64 * 1024)
            while (true) { val n = a.body.read(buf); if (n < 0) break; total += n }
            total
        }
        assertTrue("the rest of the file isn't read after close", left.isFailure || left.getOrThrow() < 15L * 1024 * 1024)
        try { c.hello(); fail() } catch (_: IOException) {}
    }

    @Test fun `a media read that gets no bytes is cut, and a waiting reader ends`() {
        val mid = "Qn3bxyE-wyekfeUpTkrqRB"
        phone.files[mid] = ByteArray(100_000) { it.toByte() }
        phone.stallAfter = 1000
        val p = pairing()
        val c = PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), anyAddress, stallMs = 400)
        c.use {
            val r = RangeReader(c, mid, 100_000)
            val buf = ByteArray(4096)
            var got = 0
            val t0 = System.nanoTime()
            val e = runCatching { while (true) { val n = r.read(buf, buf.size); if (n < 0) break; got += n } }.exceptionOrNull()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("the stalled read failed ($e)", e is IOException)
            assertEquals(1000, got)
            assertTrue("cut within a few seconds, not ${ms}ms", ms < 5_000)
            // libVLC's side: an error, so the player moves on.
            val m = PhoneMedia(c, mid, 100_000)
            var total = 0
            var n: Int
            while (true) { n = m.readForVlc(buf, buf.size); if (n <= 0) break; total += n }
            assertEquals(-1, n)
            assertEquals(1000, total)
            m.close()
        }
    }

    @Test fun `a slow but steady stream is never cut, nor one nobody reads`() {
        val mid = "Qn3bxyE-wyekfeUpTkrqRB"
        phone.files[mid] = ByteArray(5000) { it.toByte() }
        val p = pairing()
        val c = PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), anyAddress, stallMs = 300)
        c.use {
            val a = c.open(mid, null, false)!!
            val buf = ByteArray(1000)
            assertEquals(1000, a.body.readNBytes(buf, 0, 1000))
            Thread.sleep(900) // paused: no read is waiting, so nothing is cut
            assertEquals(4000, a.body.readAllBytes().size)
            a.body.close()
        }
    }

    @Test fun `only typed private home addresses are called`() {
        val home = app.videobrowser.player.desk.DeskMath::bindable
        assertEquals("https://192.168.1.20:39418", PhoneClient.baseUrl("192.168.1.20", 39418, home))
        assertEquals("https://10.0.0.7:39418", PhoneClient.baseUrl("10.0.0.7", 39418, home))
        for (bad in listOf("8.8.8.8", "127.0.0.1", "100.64.1.1", "169.254.1.1", "phone.local", "192.168.1", "192.168.1.300", "")) {
            try { PhoneClient.baseUrl(bad, 39418, home); fail(bad) } catch (_: IllegalArgumentException) {}
        }
        try { PhoneClient.baseUrl("192.168.1.20", 0, home); fail() } catch (_: IllegalArgumentException) {}
    }
}
