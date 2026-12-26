package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** 🔒 The TV talks only to the phone it pinned, over mutual TLS, and pairing proves both sides. */
@RunWith(RobolectricTestRunner::class)
class PinnedLinkTest {
    private val id = TvIdentity.software()

    @Test fun acceptsThePinnedPhoneAndShowsItsOwnCertificate() {
        lateinit var phone: FakePhone
        phone = FakePhone { FakePhone.Response(200, FakePhone.hello(phone.fp)) }
        phone.use {
            val hello = PhoneLink(id, it.phone(), FakePhone.loopbackOk).hello()
            assertTrue(hello.paired)
            assertEquals(1, hello.api)
            // Mutual: the phone saw this TV's certificate.
            assertEquals(DeskMath.hex(id.fingerprint), it.requests.single().clientFp)
        }
    }

    @Test fun refusesAPhoneWithAnotherFingerprint() {
        lateinit var phone: FakePhone
        phone = FakePhone { FakePhone.Response(200, FakePhone.hello(phone.fp)) }
        phone.use {
            val wrong = DeskMath.sha256("someone else".toByteArray())
            try {
                PhoneLink(id, it.phone(pin = wrong), FakePhone.loopbackOk).hello()
                fail("a wrong fingerprint must not connect")
            } catch (_: IOException) { }
            assertTrue("no request may reach a phone that isn't the pinned one", it.requests.isEmpty())
        }
    }

    @Test fun pairsWhenBothProofsCheckOut() {
        val code = "7Q2K9M4XHT"
        lateinit var phone: FakePhone
        phone = FakePhone { r ->
            when (r.path) {
                "/v1/hello" -> FakePhone.Response(200, FakePhone.hello(phone.fp))
                "/v1/pair" -> {
                    val proof = DeskMath.phoneProof(code, phone.fp, DeskMath.unhex(r.clientFp!!)!!)
                    FakePhone.Response(200, """{"v":1,"proof":"${DeskMath.b64u(proof)}","phone":{"name":"VB-TEST","fp":"${DeskMath.hex(phone.fp)}"},"device":{"id":"x"}}""")
                }
                else -> FakePhone.Response(404, """{"error":{"code":"not_found"}}""")
            }
        }
        phone.use {
            val p = PhoneLink.Pairing(id, "127.0.0.1", it.port, FakePhone.loopbackOk)
            val seen = p.look()
            assertTrue(DeskMath.same(seen.phoneFp, it.fp))
            val paired = p.pair(seen, "7q2k9-m4xht")
            assertEquals(DeskMath.hex(it.fp), paired.fp)
        }
    }

    @Test fun refusesAPhoneWhoseProofIsWrong() {
        lateinit var phone: FakePhone
        phone = FakePhone { r ->
            if (r.path == "/v1/hello") FakePhone.Response(200, FakePhone.hello(phone.fp))
            else FakePhone.Response(200, """{"v":1,"proof":"${DeskMath.b64u(ByteArray(32))}","phone":{"name":"VB-TEST","fp":"${DeskMath.hex(phone.fp)}"}}""")
        }
        phone.use {
            val p = PhoneLink.Pairing(id, "127.0.0.1", it.port, FakePhone.loopbackOk)
            try { p.pair(p.look(), "7Q2K9M4XHT"); fail("a wrong phone proof must not pair") } catch (_: TvTls.NotYourPhone) { }
        }
    }

    @Test fun callsOnlyHomeNetworkAddressesTypedAsNumbers() {
        val home: (java.net.InetAddress) -> Boolean = DeskMath::bindable
        assertEquals("https://192.168.1.20:39418", PhoneLink.baseUrl("192.168.1.20", 39418, home))
        for (bad in listOf("8.8.8.8", "127.0.0.1", "100.64.0.1", "phone.example.com")) {
            try { PhoneLink.baseUrl(bad, 39418, home); fail(bad) } catch (_: IllegalArgumentException) { }
        }
        assertEquals("10.0.0.5" to 39418, PhoneLink.splitAddress(" 10.0.0.5 "))
        assertEquals("10.0.0.5" to 4000, PhoneLink.splitAddress("10.0.0.5:4000"))
        assertFalse(PhoneLink.splitAddress("10.0.0.5:x") != null)
    }
}
