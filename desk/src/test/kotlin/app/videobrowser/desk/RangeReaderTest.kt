package app.videobrowser.desk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** 📥 What libVLC's callbacks read: in order, after seeks, and to the end. */
class RangeReaderTest {
    private val data = ByteArray(1_000_000) { (it * 7).toByte() }
    private val asked = ArrayList<String?>()
    private val up = LoopbackProxy.Upstream { _, range, head ->
        asked += if (head) "HEAD" else range
        if (head) return@Upstream LoopbackProxy.Answer(200, listOf("Content-Length" to "${data.size}"), ByteArrayInputStream(ByteArray(0)))
        val from = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
        if (from >= data.size) LoopbackProxy.Answer(416, emptyList(), ByteArrayInputStream(ByteArray(0)))
        else LoopbackProxy.Answer(206, emptyList(), ByteArrayInputStream(data, from, data.size - from))
    }

    private fun drain(r: RangeReader): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        while (true) { val n = r.read(buf, buf.size); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    @Test fun `reads the whole file over one request`() {
        val r = RangeReader(up, "m", data.size.toLong())
        assertArrayEquals(data, drain(r))
        assertEquals(listOf<String?>("bytes=0-"), asked)
    }

    @Test fun `a seek back asks again from there, a short skip ahead reads through`() {
        val r = RangeReader(up, "m", data.size.toLong())
        val buf = ByteArray(1000)
        r.read(buf, 1000)
        r.seek(1000 + 50_000)
        r.read(buf, 1000)
        assertArrayEquals(data.copyOfRange(51_000, 52_000), buf)
        assertEquals(1, asked.size)
        r.seek(10)
        r.read(buf, 1000)
        assertArrayEquals(data.copyOfRange(10, 1010), buf)
        r.seek(900_000)
        r.read(buf, 1000)
        assertArrayEquals(data.copyOfRange(900_000, 901_000), buf)
        assertEquals(listOf<String?>("bytes=0-", "bytes=10-", "bytes=900000-"), asked)
    }

    @Test fun `the end, out of range seeks and an unknown size`() {
        val r = RangeReader(up, "m", -1)
        assertEquals(data.size.toLong(), r.size())
        assertFalse(r.seek(data.size + 1L))
        r.seek(data.size.toLong())
        assertEquals(-1, r.read(ByteArray(10), 10))
        r.rewind()
        assertEquals(10, r.read(ByteArray(10), 10))
        r.close()
        try { r.read(ByteArray(1), 1); org.junit.Assert.fail() } catch (_: java.io.IOException) {}
    }
}
