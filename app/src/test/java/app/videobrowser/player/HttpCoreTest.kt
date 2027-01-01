package app.videobrowser.player

import app.videobrowser.player.net.HttpCore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** 🔌 The shared web server pieces: reading a request, and whole files, parts, 416 and HEAD. */
class HttpCoreTest {
    private class Bytes(val data: ByteArray, val shortBy: Int = 0) : HttpCore.Source {
        override val size = data.size.toLong()
        override fun read(pos: Long, buf: ByteArray, len: Int): Int {
            val end = data.size - shortBy
            if (pos >= end) return -1
            val n = minOf(len.toLong(), end - pos).toInt()
            System.arraycopy(data, pos.toInt(), buf, 0, n); return n
        }
        override fun close() {}
    }

    /** Status line, headers, body. */
    private fun serve(src: HttpCore.Source, range: String?, head: Boolean = false, keepGoing: () -> Boolean = { true }): Triple<String, Map<String, String>, ByteArray> {
        val out = ByteArrayOutputStream()
        HttpCore.serveRange(out, src, range, "video/mp4", head, listOf("Cache-Control" to "no-store"), keepGoing)
        val all = out.toByteArray()
        val split = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        val lines = String(all, 0, split, Charsets.ISO_8859_1).split("\r\n")
        val headers = lines.drop(1).associate { it.substringBefore(": ") to it.substringAfter(": ") }
        return Triple(lines[0], headers, all.copyOfRange(split + 4, all.size))
    }

    private val data = ByteArray(1000) { (it * 13).toByte() }

    @Test fun wholeFilesPartsAndHead() {
        serve(Bytes(data), null).let { (status, h, body) ->
            assertEquals("HTTP/1.1 200 OK", status)
            assertEquals("1000", h["Content-Length"]); assertEquals("bytes", h["Accept-Ranges"]); assertEquals("no-store", h["Cache-Control"])
            assertNull(h["Content-Range"]); assertArrayEquals(data, body)
        }
        serve(Bytes(data), "bytes=100-199").let { (status, h, body) ->
            assertEquals("HTTP/1.1 206 Partial Content", status)
            assertEquals("bytes 100-199/1000", h["Content-Range"]); assertEquals("100", h["Content-Length"])
            assertArrayEquals(data.copyOfRange(100, 200), body)
        }
        serve(Bytes(data), "bytes=0-").let { (status, h, _) -> assertTrue(status.contains("206")); assertEquals("bytes 0-999/1000", h["Content-Range"]) }
        serve(Bytes(data), "bytes=-10").let { (_, h, body) -> assertEquals("bytes 990-999/1000", h["Content-Range"]); assertEquals(10, body.size) }
        serve(Bytes(data), "bytes=990-5000").let { (_, h, _) -> assertEquals("bytes 990-999/1000", h["Content-Range"]) }
        serve(Bytes(data), "bytes=5-9,20-30").let { (_, h, _) -> assertEquals("only the first range", "bytes 5-9/1000", h["Content-Range"]) }
        serve(Bytes(data), "bytes=100-199", head = true).let { (status, h, body) ->
            assertTrue(status.contains("206")); assertEquals("100", h["Content-Length"]); assertEquals(0, body.size)
        }
    }

    @Test fun partsThatCantBeGivenAre416() {
        for (r in listOf("bytes=1000-", "bytes=500-100", "bytes=-0", "bytes=x-y")) {
            val (status, h, body) = serve(Bytes(data), r)
            assertEquals(r, "HTTP/1.1 416 Range Not Satisfiable", status)
            assertEquals("bytes */1000", h["Content-Range"]); assertEquals("0", h["Content-Length"]); assertEquals(0, body.size)
        }
        serve(Bytes(ByteArray(0)), "bytes=0-").let { (status, _, _) -> assertTrue("any range on an empty file", status.contains("416")) }
        serve(Bytes(ByteArray(0)), null).let { (status, h, _) -> assertEquals("HTTP/1.1 200 OK", status); assertEquals("0", h["Content-Length"]) }
    }

    @Test fun aFileThatEndsEarlyOrIsStoppedIsNotPadded() {
        val out = ByteArrayOutputStream()
        assertFalse(HttpCore.serveRange(out, Bytes(data, shortBy = 100), null, "video/mp4", false))
        assertTrue(HttpCore.serveRange(ByteArrayOutputStream(), Bytes(data), null, "video/mp4", false))
        val (_, _, body) = serve(Bytes(data, shortBy = 100), null)
        assertEquals(900, body.size)
        assertFalse(HttpCore.serveRange(ByteArrayOutputStream(), Bytes(data), null, "video/mp4", false) { false })
    }

    @Test fun requestsAreReadWithinTheirLimits() {
        fun read(s: String, total: Int = Int.MAX_VALUE) = HttpCore.readRequest(ByteArrayInputStream(s.toByteArray()), maxTotal = total)
        val r = read("GET /v1/thumb/abc?atMs=5&w=100 HTTP/1.1\r\nHost: x\r\nrange: bytes=0-1\r\n\r\n")!!
        assertEquals("GET", r.method); assertEquals("/v1/thumb/abc", r.path); assertEquals("atMs=5&w=100", r.query)
        assertEquals("bytes=0-1", r.header("Range")); assertNull(r.header("Cookie"))
        assertNull("too many lines", read("GET / HTTP/1.1\r\n" + "A: b\r\n".repeat(100) + "\r\n"))
        assertTrue(read("GET / HTTP/1.1\r\n" + "A: b\r\n".repeat(99) + "\r\n") != null)
        assertNull("a line too long", read("GET / HTTP/1.1\r\nA: " + "x".repeat(9000) + "\r\n\r\n"))
        assertNull("too much in all", read("GET / HTTP/1.1\r\n" + "A: ${"x".repeat(1000)}\r\n".repeat(20) + "\r\n", 16 * 1024))
        assertNull("closed early", read("GET / HTTP/1.1\r\nHost: x\r\n"))
        assertNull("not a request", read("HELLO\r\n\r\n"))
        assertNull(read(""))
        assertEquals("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n", String(HttpCore.head(404, "Not Found", listOf("Content-Length" to "0"))))
    }
}
