package app.videobrowser.desk

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/** 🔁 The loopback links: the token, Range passed both ways, HEAD, and refusals. */
class LoopbackProxyTest {
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val data = ByteArray(5000) { (it % 251).toByte() }
    private val calls = CopyOnWriteArrayList<String>()

    /** A phone stand-in that answers ranges itself, as the phone does. */
    private val upstream = LoopbackProxy.Upstream { m, range, head ->
        calls += "$m $range $head"
        when (m) {
            mid -> {
                val r = app.videobrowser.player.net.BridgeMath.range(range, data.size.toLong())
                when {
                    r == null -> LoopbackProxy.Answer(416, listOf("Content-Range" to "bytes */${data.size}", "Content-Length" to "0"), ByteArrayInputStream(ByteArray(0)))
                    range == null -> LoopbackProxy.Answer(200, listOf("Content-Type" to "video/mp4", "Content-Length" to "${data.size}", "Accept-Ranges" to "bytes", "X-Name" to "secret.mp4"), ByteArrayInputStream(if (head) ByteArray(0) else data))
                    else -> {
                        val (a, b) = r
                        LoopbackProxy.Answer(206, listOf("Content-Type" to "video/mp4", "Content-Length" to "${b - a + 1}", "Content-Range" to "bytes $a-$b/${data.size}"),
                            ByteArrayInputStream(if (head) ByteArray(0) else data.copyOfRange(a.toInt(), b.toInt() + 1)))
                    }
                }
            }
            "BBBBBBBBBBBBBBBBBBBBBB" -> throw java.io.IOException("phone gone")
            else -> null
        }
    }
    private val proxy = LoopbackProxy(upstream).also { it.start() }

    @After fun tearDown() = proxy.close()

    private fun get(url: String, method: String = "GET", range: String? = null): HttpURLConnection =
        (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = method
            range?.let { setRequestProperty("Range", it) }
            connectTimeout = 5000; readTimeout = 5000
        }

    @Test fun `links are on 127 0 0 1 with a long random token`() {
        val u = proxy.url(mid)
        assertTrue(u.startsWith("http://127.0.0.1:${proxy.port}/"))
        assertEquals(22, proxy.token.length)
        assertNotEquals(proxy.token, LoopbackProxy(upstream).token)
        try { proxy.url("../x"); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun `the whole file with the right token`() {
        val c = get(proxy.url(mid))
        assertEquals(200, c.responseCode)
        assertArrayEquals(data, c.inputStream.readBytes())
        assertEquals("no-store", c.getHeaderField("Cache-Control"))
        assertEquals("only the headers worth passing", null, c.getHeaderField("X-Name"))
    }

    @Test fun `a Range goes to the phone as it came, and 206 comes back`() {
        val c = get(proxy.url(mid), range = "bytes=100-199")
        assertEquals(206, c.responseCode)
        assertEquals("bytes 100-199/5000", c.getHeaderField("Content-Range"))
        assertArrayEquals(data.copyOfRange(100, 200), c.inputStream.readBytes())
        assertTrue(calls.contains("$mid bytes=100-199 false"))
    }

    @Test fun `416 and HEAD pass through without a body`() {
        val c = get(proxy.url(mid), range = "bytes=9000-")
        assertEquals(416, c.responseCode)
        assertEquals("bytes */5000", c.getHeaderField("Content-Range"))
        val h = get(proxy.url(mid), "HEAD")
        assertEquals(200, h.responseCode)
        assertEquals("5000", h.getHeaderField("Content-Length"))
        assertTrue(calls.contains("$mid null true"))
    }

    @Test fun `a wrong or missing token gets 404 and never reaches the phone`() {
        val base = "http://127.0.0.1:${proxy.port}"
        val wrong = proxy.token.dropLast(1) + (if (proxy.token.last() == 'A') 'B' else 'A')
        for (path in listOf("/$wrong/$mid", "/$mid", "/${proxy.token}", "/${proxy.token}/$mid/x", "/${proxy.token}/short", "//${proxy.token}/$mid")) {
            assertEquals(path, 404, get(base + path).responseCode)
        }
        assertEquals(405, get(proxy.url(mid), "POST").also { it.doOutput = true; it.outputStream.close() }.responseCode)
        assertTrue(calls.isEmpty())
    }

    @Test fun `an unknown mid is 404 and a phone failure is 502`() {
        assertEquals(404, get(proxy.url("AAAAAAAAAAAAAAAAAAAAAA")).responseCode)
        assertEquals(502, get(proxy.url("BBBBBBBBBBBBBBBBBBBBBB")).responseCode)
    }

    @Test fun `only loopback peers are served`() {
        assertTrue(LoopbackProxy.accepts(InetAddress.getByName("127.0.0.1")))
        assertTrue(LoopbackProxy.accepts(InetAddress.getByName("::1")))
        assertFalse(LoopbackProxy.accepts(InetAddress.getByName("192.168.1.20")))
        assertFalse(LoopbackProxy.accepts(InetAddress.getByName("10.0.0.2")))
        // And the listener isn't reachable on this machine's other addresses at all.
        val other = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        if (other != null) {
            val r = runCatching { Socket().use { it.connect(InetSocketAddress(other, proxy.port), 1000) } }
            assertTrue("not listening on $other", r.isFailure)
        }
    }

    @Test fun `close cuts a stream that is still being read`() {
        val endless = LoopbackProxy.Upstream { _, _, _ ->
            LoopbackProxy.Answer(200, listOf("Content-Length" to "${Long.MAX_VALUE / 2}"), object : InputStream() {
                override fun read() = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(1); java.util.Arrays.fill(b, off, off + len, 1); return len }
            })
        }
        val p = LoopbackProxy(endless).also { it.start() }
        val c = get(p.url(mid))
        val input = c.inputStream
        assertTrue(input.read(ByteArray(4096)) > 0)
        p.close()
        val start = System.currentTimeMillis()
        val r = runCatching { val buf = ByteArray(65536); while (input.read(buf) >= 0) { if (System.currentTimeMillis() - start > 4000) error("still streaming") } }
        assertTrue("ended after close: $r", r.isSuccess || r.exceptionOrNull() is java.io.IOException)
        try { p.start(); fail() } catch (_: IllegalStateException) {}
    }

    /* ---------- links that don't hold a mid (ROADMAP-5 §1.8) ---------- */

    @Test fun `an alias link reads the video without its mid, and each alias is new`() {
        val a = proxy.alias(mid)
        val b = proxy.alias(mid)
        assertNotEquals(a, b)
        assertFalse("no mid in the link", a.contains(mid))
        assertTrue(a.startsWith("http://127.0.0.1:${proxy.port}/${proxy.token}/~"))
        assertTrue("128 random bits", a.substringAfterLast("/~").length >= 22)
        val c = get(a, range = "bytes=10-19")
        assertEquals(206, c.responseCode)
        assertArrayEquals(data.copyOfRange(10, 20), c.inputStream.readBytes())
        assertEquals("$mid bytes=10-19 false", calls.last())
        // An unknown alias, or one with another proxy's token, is a plain 404 that never asks upstream.
        val n = calls.size
        assertEquals(404, get(a.substringBeforeLast("/~") + "/~AAAAAAAAAAAAAAAAAAAAAA").responseCode)
        assertEquals(404, get(a.replace(proxy.token, "x".repeat(proxy.token.length))).responseCode)
        assertEquals(n, calls.size)
    }

    @Test fun `a revoked alias stops working, the others keep going`() {
        val a = proxy.alias(mid)
        val b = proxy.alias(mid)
        proxy.revoke(a)
        assertEquals(404, get(a).responseCode)
        assertEquals(200, get(b).responseCode)
        assertEquals(1, proxy.aliasCount)
    }

    @Test fun `an opaque proxy serves alias links only, never a mid`() {
        val p = LoopbackProxy(upstream, opaque = true).also { it.start() }
        try {
            try { p.url(mid); fail("no mid links on an opaque proxy") } catch (_: IllegalStateException) {}
            val n = calls.size
            assertEquals(404, get("http://127.0.0.1:${p.port}/${p.token}/$mid").responseCode)
            assertEquals("a mid never reaches upstream", n, calls.size)
            val a = p.alias(mid)
            assertEquals(200, get(a, "HEAD").responseCode)
            assertEquals("$mid null true", calls.last())
        } finally { p.close() }
        assertEquals("closing forgets every alias", 0, p.aliasCount)
        // A worker that still holds the closed proxy stops the way every private request does.
        try { p.alias(mid); fail() } catch (_: PrivateClient.Locked) {}
        try { proxy.also { it.close() }.alias(mid); fail() } catch (_: java.io.IOException) {}
    }

    @Test fun `aliases are only made for real mids`() {
        try { proxy.alias("../etc/passwd"); fail() } catch (_: IllegalArgumentException) {}
        try { proxy.alias("~" + mid); fail() } catch (_: IllegalArgumentException) {}
    }
}
