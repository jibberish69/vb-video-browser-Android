package app.videobrowser.player

import app.videobrowser.player.transfer.core.TransferMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Random

/**
 * 💾 The pure arithmetic of whole-file transfers (docs/ROADMAP-5.md §1.5). Plain JVM, JDK only,
 * so VB Desk can run this very file too.
 */
class TransferMathTest {
    private val mib = TransferMath.SLICE

    @Test fun constantsAreTheSpecs() {
        assertEquals(1L shl 20, TransferMath.SLICE)
        assertEquals(8L shl 20, TransferMath.CHUNK_REQ)
        assertEquals(8, TransferMath.CHALLENGES)
        assertEquals(28, TransferMath.VBV_HEADER)
    }

    @Test fun chunkRangesOfAnEmptyVideo() {
        val r = TransferMath.sealedRange(0, 100)
        assertEquals(1L, r.chunks)
        assertEquals(128L, r.dataStart)
        assertEquals(0, r.plainLen(0))
        assertEquals(128L, r.start(0))
        assertEquals(128L + 15, r.end(0))
        assertEquals(144L, r.total)
        assertTrue(r.last(0))
        assertEquals(-1L, r.chunkOf(0)); assertEquals(-1L, r.chunkOf(127))
        assertEquals(0L, r.chunkOf(128)); assertEquals(0L, r.chunkOf(143))
    }

    @Test fun chunkRangesOfOneByteOneChunkAndMany() {
        val one = TransferMath.sealedRange(1, 16)
        assertEquals(1L, one.chunks); assertEquals(1, one.plainLen(0)); assertEquals(28L + 16 + 1 + 16, one.total)
        val exact = TransferMath.sealedRange(mib, 16)
        assertEquals(1L, exact.chunks); assertEquals(mib.toInt(), exact.plainLen(0))
        assertEquals(exact.total - 1, exact.end(0))
        val plus = TransferMath.sealedRange(mib + 1, 16)
        assertEquals(2L, plus.chunks); assertEquals(1, plus.plainLen(1)); assertTrue(plus.last(1)); assertFalse(plus.last(0))
        val many = TransferMath.sealedRange(10 * mib + 12345, 300)
        assertEquals(11L, many.chunks)
        var at = many.dataStart
        for (i in 0 until many.chunks) {
            assertEquals(at, many.start(i))
            assertEquals(i * mib, many.plainStart(i))
            assertEquals(i, many.chunkOf(many.start(i)))
            assertEquals(i, many.chunkOf(many.end(i)))
            at = many.end(i) + 1
        }
        assertEquals(many.total, at)
        assertTrue(runCatching { many.chunkOf(many.total) }.isFailure)
        assertTrue(runCatching { many.plainLen(11) }.isFailure)
    }

    @Test fun slicesAndResumeOffsets() {
        assertEquals(0L, TransferMath.slices(0))
        assertEquals(1L, TransferMath.slices(1))
        assertEquals(1L, TransferMath.slices(mib))
        assertEquals(2L, TransferMath.slices(mib + 1))
        assertEquals(0L..(mib - 1), TransferMath.slice(0, 3 * mib))
        assertEquals((2 * mib)..(2 * mib + 9), TransferMath.slice(2, 2 * mib + 10))
        assertEquals(2L, TransferMath.sliceOf(2 * mib + 5))
        assertTrue(TransferMath.resumable(0, 10)); assertTrue(TransferMath.resumable(3 * mib, 3 * mib + 1))
        assertFalse(TransferMath.resumable(3 * mib, 3 * mib)); assertFalse(TransferMath.resumable(mib + 1, 5 * mib)); assertFalse(TransferMath.resumable(-1, 5))
    }

    @Test fun challengePicksAreInRangeAndDistinct() {
        val rnd = Random(7)
        // Small: every slice.
        assertEquals(listOf(0L..(mib - 1), mib..(mib + 99)), TransferMath.pickChallenges(mib + 100, rnd, aligned = true))
        assertEquals(TransferMath.slices(5 * mib), TransferMath.pickChallenges(5 * mib, rnd, aligned = false).size.toLong())
        assertEquals(emptyList<LongRange>(), TransferMath.pickChallenges(0, rnd, aligned = true))
        assertEquals(listOf(0L..9L), TransferMath.pickChallenges(10, rnd, aligned = false))
        repeat(200) {
            val size = 9 * mib + rnd.nextInt(1000 * mib.toInt() / 10)
            val a = TransferMath.pickChallenges(size, rnd, aligned = true)
            assertEquals(8, a.size)
            assertEquals(a.size, a.map { it.first }.toSet().size)
            assertEquals(a.sortedBy { it.first }, a)
            a.forEach { r -> assertEquals(0L, r.first % mib); assertTrue(r.last < size); assertTrue(r.last - r.first + 1 <= mib) }
            val p = TransferMath.pickChallenges(size, rnd, aligned = false)
            assertEquals(8, p.size)
            assertEquals(8, p.map { it.first }.toSet().size)
            p.forEach { r -> assertTrue(r.first >= 0); assertTrue(r.last < size); assertEquals(mib, r.last - r.first + 1) }
        }
        // Two ranges a reused segment gets.
        assertEquals(2, TransferMath.pickChallenges(256 * mib, rnd, aligned = true, count = 2).size)
    }

    @Test fun plainPicksAreNotStuckOnTheGrid() {
        val rnd = Random(1)
        val starts = (1..50).flatMap { TransferMath.pickChallenges(100 * mib, rnd, aligned = false) }.map { it.first }
        assertTrue(starts.any { it % mib != 0L })
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    @Test fun challengeHashIsShaOfNonceThenBytes() {
        val nonce = ByteArray(16) { it.toByte() }
        val bytes = ByteArray(1000) { (it * 3).toByte() }
        assertEquals(TransferMath.hex(sha(nonce + bytes)), TransferMath.challengeHash(nonce, bytes))
        assertEquals(TransferMath.hex(sha(nonce + bytes.copyOfRange(10, 20))), TransferMath.challengeHash(nonce, bytes, 10, 10))
        assertNotEquals(TransferMath.challengeHash(nonce, bytes), TransferMath.challengeHash(ByteArray(16), bytes))
    }

    @Test fun listHashOfAResumedSendEqualsAWholeOne() {
        val rnd = Random(3)
        val file = ByteArray((5 * mib + 777).toInt()).also { rnd.nextBytes(it) }
        val expected = (0 until TransferMath.slices(file.size.toLong())).map { i ->
            val r = TransferMath.slice(i, file.size.toLong()); sha(file.copyOfRange(r.first.toInt(), r.last.toInt() + 1))
        }
        val whole = ArrayList<ByteArray>()
        TransferMath.SliceHasher { _, h -> whole += h }.apply {
            var at = 0
            while (at < file.size) { val n = minOf(rnd.nextInt(300_000) + 1, file.size - at); update(file, at, n); at += n }
            finish()
        }
        assertEquals(expected.size, whole.size)
        expected.indices.forEach { assertArrayEquals(expected[it], whole[it]) }
        // Sent to 2 MiB, cut, then resumed from slice 2: the slices already sent are kept, not re-read.
        val resumed = ArrayList<ByteArray>()
        TransferMath.SliceHasher { i, h -> assertEquals(resumed.size.toLong(), i); resumed += h }.apply { update(file, 0, (2 * mib + 500).toInt()) }
        assertEquals(2, resumed.size)
        TransferMath.SliceHasher(firstSlice = 2) { i, h -> assertEquals(resumed.size.toLong(), i); resumed += h }.apply {
            update(file, (2 * mib).toInt(), file.size - (2 * mib).toInt()); finish()
        }
        assertEquals(TransferMath.listHashHex(whole), TransferMath.listHashHex(resumed))
        val md = MessageDigest.getInstance("SHA-256"); expected.forEach { md.update(it) }
        assertEquals(TransferMath.hex(md.digest()), TransferMath.listHashHex(resumed))
        assertEquals(TransferMath.hex(sha(ByteArray(0))), TransferMath.listHashHex(emptyList()))
    }

    @Test fun hexComparisonAndIds() {
        assertTrue(TransferMath.sameHex("00ab", "00AB"))
        assertFalse(TransferMath.sameHex("00ab", "00ac"))
        assertFalse(TransferMath.sameHex("00ab", "00ab00"))
        assertFalse(TransferMath.sameHex(null, "00"))
        assertTrue(TransferMath.validId("0123456789abcdef0123456789abcdef"))
        assertFalse(TransferMath.validId("0123456789ABCDEF0123456789abcdef"))
        assertFalse(TransferMath.validId("0123"))
        assertFalse(TransferMath.validId(null))
        val b = ByteArray(40) { (it * 37).toByte() }
        assertArrayEquals(b, TransferMath.unhex(TransferMath.hex(b)))
        assertEquals(null, TransferMath.unhex("0g"))
    }
}
