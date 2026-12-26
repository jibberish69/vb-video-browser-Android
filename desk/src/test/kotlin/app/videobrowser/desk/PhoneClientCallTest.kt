package app.videobrowser.desk

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress

/** 🧰 PhoneClient's generic [PhoneClient.call], [PhoneClient.stream] and [PhoneClient.upload], against [StubPhone]. */
class PhoneClientCallTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }

    @After fun tearDown() = phone.close()

    private fun client(): PhoneClient {
        phone.paired += me.fingerprintHex
        return PhoneClient(me, phone.phone(), anyAddress)
    }

    @Test fun `call sends the method, body and headers, and hands back every status`() {
        phone.extra += { c -> if (c.path == "/v1/echo") StubPhone.Reply.json(418, """{"got":"${c.method} ${c.text}","bg":"${c.header("X-VB-Bg")}"}""") else null }
        client().use { c ->
            val a = c.call("POST", "/v1/echo", """{"x":1}""".toByteArray(), headers = listOf("X-Test" to "t"))
            assertEquals(418, a.status)
            assertEquals("""{"got":"POST {"x":1}","bg":"null"}""", a.text)
            val call = phone.calls.single()
            assertEquals("application/json", call.header("Content-Type"))
            assertEquals("7", call.header("Content-Length"))
            assertEquals("t", call.header("X-Test"))
        }
    }

    @Test fun `background calls carry X-VB-Bg, others never do`() {
        phone.extra += { c -> StubPhone.Reply.json(200, """{"bg":"${c.header("X-VB-Bg")}"}""") }
        client().use { c ->
            assertEquals("""{"bg":"1"}""", c.call("GET", "/v1/anything", background = true).text)
            assertEquals("""{"bg":"null"}""", c.call("GET", "/v1/anything").text)
        }
    }

    @Test fun `error answers keep their code`() {
        client().use { c ->
            val a = c.call("GET", "/v1/nothing-here")
            assertEquals(404, a.status)
            assertEquals("not_found", a.code)
            assertEquals("not_found", a.error().code)
        }
    }

    @Test fun `only phone routes and plain methods are called`() {
        client().use { c ->
            for (p in listOf("/v2/x", "x", "/v1/a b", "/v1/a\nb")) {
                try { c.call("GET", p); fail(p) } catch (_: IllegalArgumentException) {}
            }
            try { c.call("get", "/v1/x"); fail() } catch (_: IllegalArgumentException) {}
            assertTrue(phone.calls.isEmpty())
        }
    }

    @Test fun `an answer over the cap fails instead of filling memory`() {
        phone.extra += { StubPhone.Reply(200, ByteArray(70_000)) }
        client().use { c ->
            try { c.call("GET", "/v1/big", maxAnswer = 65_536); fail() } catch (_: IOException) {}
            assertEquals(70_000, c.call("GET", "/v1/big").body.size)
        }
    }

    @Test fun `stream reads a body with its range`() {
        val data = ByteArray(5000) { it.toByte() }
        phone.extra += { c ->
            if (!c.path.startsWith("/v1/sealed/")) null
            else {
                val from = c.header("Range")!!.removePrefix("bytes=").removeSuffix("-").toInt()
                StubPhone.Reply(206, data.copyOfRange(from, data.size), listOf("Content-Range" to "bytes $from-4999/5000", "Content-Type" to "application/octet-stream"))
            }
        }
        client().use { c ->
            c.stream("/v1/sealed/abc", range = "bytes=1000-").use { s ->
                assertEquals(206, s.status)
                assertEquals("bytes 1000-4999/5000", s.header("Content-Range"))
                assertArrayEquals(data.copyOfRange(1000, 5000), s.body.readBytes())
            }
            assertEquals("1", phone.calls.single().header("X-VB-Bg"))
        }
    }

    @Test fun `upload sends exactly its length, never chunked`() {
        phone.extra += { c -> if (c.path.startsWith("/v1/put/")) StubPhone.Reply(204) else null }
        val data = ByteArray(300_000) { (it * 7).toByte() }
        client().use { c ->
            val a = c.upload("/v1/put/req1", data.size.toLong(), { ByteArrayInputStream(data) }, listOf("X-VB-Total" to "900000"))
            assertEquals(204, a.status)
            val call = phone.calls.single()
            assertEquals("300000", call.header("Content-Length"))
            assertNull(call.header("Transfer-Encoding"))
            assertEquals("900000", call.header("X-VB-Total"))
            assertArrayEquals(data, call.body)
        }
    }

    @Test fun `a route that answers from the headers is seen without the body`() {
        phone.early += { req, _ -> if (req.path == "/v1/put/unknown") StubPhone.Reply.error(404, "not_found", close = true) else null }
        client().use { c ->
            // The phone may close before the body went: either a 404 comes back or the send fails.
            val r = runCatching { c.upload("/v1/put/unknown", 8L * 1024 * 1024, { ByteArrayInputStream(ByteArray(8 * 1024 * 1024)) }) }
            r.onSuccess { assertEquals(404, it.status) }
            assertTrue(phone.calls.isEmpty())
        }
    }

    @Test fun `long waits use the wait lane`() {
        phone.extra += { c -> if (c.path == "/v1/slow") { Thread.sleep(300); StubPhone.Reply.json(200, "{}") } else null }
        client().use { c ->
            // Two long waits and a normal call at once: the normal one isn't held behind them.
            val t1 = Thread { c.call("GET", "/v1/slow", lane = PhoneClient.Lane.WAIT) }.apply { start() }
            val t2 = Thread { c.call("GET", "/v1/slow", lane = PhoneClient.Lane.WAIT) }.apply { start() }
            Thread.sleep(50)
            val t0 = System.nanoTime()
            assertEquals(404, c.call("GET", "/v1/quick").status)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 250)
            t1.join(); t2.join()
        }
    }

    @Test fun `an answer whose body goes quiet is cut after the stall limit`() {
        phone.paired += me.fingerprintHex
        phone.stallPaths += "/v1/quiet"
        PhoneClient(me, phone.phone(), anyAddress, stallMs = 400).use { c ->
            for (lane in PhoneClient.Lane.values()) {
                val t0 = System.nanoTime()
                try { c.call("GET", "/v1/quiet", lane = lane); fail() } catch (_: IOException) {}
                val took = (System.nanoTime() - t0) / 1_000_000
                assertTrue("$lane took $took ms", took < 3_000)
            }
            val t0 = System.nanoTime()
            try { c.upload("/v1/quiet", 3, { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }); fail() } catch (_: IOException) {}
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3_000)
        }
    }

    @Test fun `a shut gate sends nothing, and every answer is heard`() {
        phone.paired += me.fingerprintHex
        var open = false
        val heard = java.util.concurrent.atomic.AtomicInteger()
        PhoneClient(me, phone.phone(), anyAddress, gate = { open }, onAnswer = { heard.incrementAndGet() }).use { c ->
            try { c.call("GET", "/v1/hello"); fail() } catch (_: PhoneClient.Away) {}
            try { c.call("GET", "/v1/events", lane = PhoneClient.Lane.WAIT); fail() } catch (_: PhoneClient.Away) {}
            try { c.hello(); fail() } catch (_: PhoneClient.Away) {}
            try { c.upload("/v1/put/x", 1, { ByteArrayInputStream(byteArrayOf(1)) }); fail() } catch (_: PhoneClient.Away) {}
            try { c.changes("", "", false); fail() } catch (_: PhoneClient.Away) {}
            assertTrue(!c.lock("user"))
            assertEquals(PhoneClient.Unlock.NoAnswer, c.unlock("1234".toCharArray()))
            assertTrue(phone.requests.isEmpty())
            assertEquals(0, heard.get())
            assertEquals("Away from home: VB Desk talks to the phone only on your home network.", phoneTrouble(PhoneClient.Away()))
            open = true
            c.hello()
            assertEquals(1, phone.requests.size)
            assertEquals(1, heard.get())
        }
    }

    @Test fun `a closed client sends nothing`() {
        val c = client()
        c.close()
        try { c.call("GET", "/v1/hello"); fail() } catch (_: IOException) {}
        try { c.call("GET", "/v1/hello", lane = PhoneClient.Lane.WAIT); fail() } catch (_: IOException) {}
    }
}
