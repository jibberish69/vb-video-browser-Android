package app.videobrowser.desk

import app.videobrowser.desk.media.FakePhone
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** 🔁 The links for ffmpeg (ROADMAP-5 §1.8, §9.3): videos in pieces, documents from memory, and files on this PC. */
class LoopbackLinksTest {
    @get:Rule val tmp = TemporaryFolder()
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val data = ByteArray((LoopbackProxy.PIECE * 2 + 1234).toInt()) { (it * 31 % 251).toByte() }
    private val phone = FakePhone(mapOf(mid to data))
    private val proxy = LoopbackProxy(phone, opaque = true).also { it.start() }
    @After fun tearDown() = proxy.close()

    private fun get(u: String, range: String? = null, p: Int? = null) = (URL(u).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
        range?.let { setRequestProperty("Range", it) }; p?.let { readTimeout = it }
    }

    @Test fun `a steady link gives the video in pieces, each held by no connection to the phone`() {
        val u = proxy.steady(mid)
        assertFalse(mid in u)
        assertArrayEquals(data, get(u).inputStream.readBytes())
        val n = LoopbackProxy.PIECE
        assertEquals(listOf("$mid null true", "$mid bytes=0-${n - 1} false", "$mid bytes=$n-${2 * n - 1} false", "$mid bytes=${2 * n}-${data.size - 1} false"), phone.calls)
        val c = get(u, "bytes=$n-${n + 9}")
        assertEquals(206, c.responseCode)
        assertArrayEquals(data.copyOfRange(n.toInt(), n.toInt() + 10), c.inputStream.readBytes())
        assertEquals("the piece was still here", 4, phone.calls.size)
        assertEquals(416, get(u, "bytes=${data.size}-").responseCode)
    }

    @Test fun `reading in pieces keeps to a few connections to the phone`() {
        val stub = StubPhone().apply { files[mid] = data }
        // Counts what the phone is asked to accept.
        val accepted = AtomicInteger()
        java.net.ServerSocket(0).use { relay ->
            Thread {
                while (!relay.isClosed) {
                    val a = runCatching { relay.accept() }.getOrNull() ?: break
                    accepted.incrementAndGet()
                    val b = java.net.Socket("127.0.0.1", stub.port)
                    for ((x, y) in listOf(a to b, b to a)) Thread { runCatching { x.getInputStream().copyTo(y.getOutputStream()) }; runCatching { y.close() } }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
            val me = DesktopIdentity.create()
            val any: (java.net.InetAddress) -> Boolean = { true }
            val pairing = PhoneClient.Pairing(me, "127.0.0.1", relay.localPort, any)
            PhoneClient(me, pairing.pair(pairing.look(), stub.code, "PC"), any).use { c ->
                val before = accepted.get()
                LoopbackProxy(c, opaque = true).use { p ->
                    p.start()
                    repeat(20) { assertArrayEquals(data, get(p.steady(mid)).inputStream.readBytes()) }
                }
                // One now and then isn't back in the client's pool in time on a busy PC; closed unread, every second piece took a new one.
                assertTrue("${accepted.get() - before} connections for 60 pieces", accepted.get() - before <= 12)
            }
        }
        stub.close()
    }

    @Test fun `a phone that stumbles is asked again, one that is gone is told of`() {
        val fails = AtomicInteger(2)
        val lost = AtomicInteger()
        LoopbackProxy({ m, r, h -> if (!h && fails.getAndDecrement() > 0) throw IOException("x") else phone.open(m, r, h) }, opaque = true).use { p ->
            p.start()
            assertArrayEquals(data, get(p.steady(mid) { lost.incrementAndGet() }).inputStream.readBytes())
            assertEquals(0, lost.get())
            fails.set(Int.MAX_VALUE)
            runCatching { get(p.steady(mid) { lost.incrementAndGet() }).inputStream.readBytes() }
            assertTrue(lost.get() > 0)
        }
    }

    @Test fun `a document is served from memory and zeroed when it goes`() {
        val text = "secret caption".toByteArray()
        val copy = text.copyOf()
        val u = proxy.document(text)
        assertArrayEquals(copy, get(u).inputStream.readBytes())
        proxy.revoke(u)
        assertTrue(text.all { it == 0.toByte() })
        assertEquals(404, get(u).responseCode)
        val other = copy.copyOf()
        proxy.document(other)
        proxy.close()
        assertTrue(other.all { it == 0.toByte() })
        try { proxy.document(copy.copyOf()); fail() } catch (_: IOException) {}
        assertEquals(0, proxy.aliasCount)
    }

    @Test fun `a file on this PC is served in ranges without its name`() {
        val f = tmp.newFile("my trip.mp4").toPath().also { Files.write(it, data) }
        val u = proxy.file(f)
        assertFalse("trip" in u)
        assertArrayEquals(data.copyOfRange(100, 200), get(u, "bytes=100-199").inputStream.readBytes())
        assertArrayEquals(data, get(u).inputStream.readBytes())
        Files.delete(f)
        assertEquals(502, get(u).responseCode)
        assertTrue(phone.calls.isEmpty())
    }
}
