package app.videobrowser.player

import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 💾 Segments (docs/ROADMAP-5.md §1.5.2). Plain JVM, JDK only, so VB Desk can run this very file too. */
class PackMathTest {
    private var n = 0
    private fun id(): String = TransferMath.hex(ByteArray(16).also { Random(++n * 7919L).nextBytes(it) })

    @Test fun aSegmentIs256MiB() {
        assertEquals(256L shl 20, PackMath.SEGMENT)
    }

    @Test fun manySmallFilesAndOneHugeFillSegmentsExactly() {
        val seg = 1000L
        val items = (1..37).map { PackMath.Item(id(), 10L + it) } + PackMath.Item(id(), 4321) + (1..5).map { PackMath.Item(id(), 3L) }
        val p = PackMath.pack(items, { id() }, seg)
        val total = items.sumOf { it.size }
        assertEquals((total + seg - 1) / seg, p.segments.size.toLong())
        // Every segment but the last is full; the last holds the rest.
        p.segments.dropLast(1).forEach { assertEquals(seg, it.used) }
        assertEquals(total - (p.segments.size - 1) * seg, p.segments.last().used)
        // Each file's pieces add up to it, in order, and lie end to end with the files around it.
        var stream = 0L
        for (item in items) {
            val ps = p.pieces[item.fileId]!!
            assertEquals(item.size, ps.sumOf { it.length })
            var fo = 0L
            for (piece in ps) {
                assertEquals(fo, piece.fileOffset)
                val segIndex = p.segments.indexOfFirst { it.segId == piece.segId }
                assertEquals(stream, segIndex * seg + piece.offset)
                fo += piece.length; stream += piece.length
            }
        }
        // The huge one spans several segments.
        assertTrue(p.pieces[items[37].fileId]!!.size >= 5)
        // Layouts: pieces, then padding to the end.
        for (s in p.segments) {
            val l = PackMath.layout(s.segId, p.pieces, seg)
            assertEquals(0L, l.first().offset)
            assertEquals(seg, l.last().offset + l.last().length)
            l.zipWithNext().forEach { (a, b) -> assertEquals(a.offset + a.length, b.offset) }
            assertEquals(s.used, l.filter { it.fileId != null }.sumOf { it.length })
            if (s.used < seg) assertEquals(null, l.last().fileId)
        }
    }

    @Test fun aFileExactlyASegmentAndNothing() {
        val p = PackMath.pack(listOf(PackMath.Item(id(), 1000)), { id() }, 1000)
        assertEquals(1, p.segments.size); assertEquals(1000L, p.segments[0].used)
        assertEquals(0, PackMath.pack(emptyList(), { id() }, 1000).segments.size)
        assertTrue(runCatching { val x = id(); PackMath.pack(listOf(PackMath.Item(x, 5), PackMath.Item(x, 6)), { id() }, 1000) }.isFailure)
        val same = id()
        assertTrue("a segment id is never used twice", runCatching { PackMath.pack(listOf(PackMath.Item(id(), 1500)), { same }, 1000) }.isFailure)
    }

    @Test fun overlappingPiecesAreRefused() {
        val s = id()
        val bad = mapOf(id() to listOf(PackMath.Piece(s, 0, 600, 0)), id() to listOf(PackMath.Piece(s, 500, 100, 0)))
        assertTrue(runCatching { PackMath.layout(s, bad, 1000) }.isFailure)
        val past = mapOf(id() to listOf(PackMath.Piece(s, 900, 200, 0)))
        assertTrue(runCatching { PackMath.layout(s, past, 1000) }.isFailure)
    }

    private fun hkdf(key: ByteArray, salt: ByteArray, info: String): ByteArray {
        fun mac(k: ByteArray, vararg d: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")); d.forEach { update(it) } }.doFinal()
        return mac(mac(salt, key), info.toByteArray(), byteArrayOf(1))
    }

    @Test fun paddingRecomputesByteIdenticallyFromAnyOffset() {
        val k = ByteArray(32) { (it + 1).toByte() }
        val seg = ByteArray(16) { (it * 5).toByte() }
        val pk = PackMath.padKey(k, seg)
        assertArrayEquals("HKDF(K, segId, \"vbv1 pad\")", hkdf(k, seg, "vbv1 pad"), pk)
        val whole = PackMath.padding(pk, 0, 300_000)
        for (at in listOf(0, 1, 15, 16, 17, 4095, 65_537, 200_003)) {
            val part = PackMath.padding(pk, at.toLong(), 1000)
            assertArrayEquals("at $at", whole.copyOfRange(at, at + 1000), part)
        }
        assertArrayEquals(whole, PackMath.padding(pk, 0, 300_000))
        // Another segment, another stream; and it isn't zeros.
        assertFalse(whole.copyOf(64).contentEquals(PackMath.padding(PackMath.padKey(k, ByteArray(16)), 0, 64)))
        assertNotEquals(0, whole.count { it != 0.toByte() })
        // Far into a 256 MiB segment.
        val far = PackMath.SEGMENT - 100
        assertEquals(100, PackMath.padding(pk, far, 100).size)
    }

    @Test fun theMaskIsItsOwnStreamAndComesOffFromAnyOffset() {
        val k = ByteArray(32) { (it + 1).toByte() }
        val seg = ByteArray(16) { (it * 5).toByte() }
        val mk = PackMath.maskKey(k, seg)
        assertArrayEquals("HKDF(K, segId, \"vbv1 mask\")", hkdf(k, seg, "vbv1 mask"), mk)
        assertFalse("not the padding's", mk.contentEquals(PackMath.padKey(k, seg)))
        assertFalse("nor another segment's", mk.contentEquals(PackMath.maskKey(k, ByteArray(16))))
        val plain = ByteArray(200_000) { (it * 7).toByte() }
        val whole = plain.copyOf().also { PackMath.mask(mk, 0, it) }
        assertFalse(plain.copyOf(16).contentEquals(whole.copyOf(16)))
        for (at in listOf(0, 1, 15, 16, 17, 65_535, 131_073)) for (n in listOf(0, 1, 16, 33, 66_000)) {
            // Masked from there on: the same bytes. Unmasked from there on: the plain ones, and nothing outside is touched.
            val a = plain.copyOf().also { PackMath.mask(mk, at.toLong(), it, at, n) }
            assertArrayEquals("$at+$n", plain.copyOf(at) + whole.copyOfRange(at, at + n) + plain.copyOfRange(at + n, plain.size), a)
            assertArrayEquals("$at+$n", plain, a.also { PackMath.mask(mk, at.toLong(), it, at, n) })
        }
    }

    @Test fun repackAndBuckets() {
        assertTrue(PackMath.needsRepack(PackMath.SEGMENT / 2 - 1))
        assertFalse(PackMath.needsRepack(PackMath.SEGMENT / 2))
        assertEquals(0.5, PackMath.liveShare(PackMath.SEGMENT / 2), 1e-9)
        assertEquals(4L shl 20, PackMath.bucket(0))
        assertEquals(4L shl 20, PackMath.bucket(48_211))
        assertEquals(4L shl 20, PackMath.bucket(4L shl 20))
        assertEquals(8L shl 20, PackMath.bucket((4L shl 20) + 1))
        assertEquals(16L shl 20, PackMath.bucket(9L shl 20))
    }
}
