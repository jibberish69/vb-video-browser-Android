package app.videobrowser.player

import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Random

/**
 * 💾 Sealed bytes made on the fly (docs/ROADMAP-5.md §1.5, §1.5.1, §1.5.2): the same bytes as
 * `VaultCrypto.seal` would write, packed end to end and padded, resumable from any slice, and never
 * sealing a changed chunk under the same id.
 */
class SealedSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = ByteArray(32) { (it * 3 + 7).toByte() }
    private val mib = TransferMath.SLICE.toInt()
    private fun hashes() = ChunkHashes(tmp.root, ByteArray(32) { 9 })

    private fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }
    private fun fid(seed: Int) = ByteArray(16) { (it * seed + 1).toByte() }

    /** A video whose plaintext lives in [plain] (changeable by a test). */
    private class Video(val id: ByteArray, var plain: ByteArray, val meta: ByteArray = """{"name":"A.mp4"}""".toByteArray()) {
        val opened = ArrayList<Long>()
        fun file() = SealedSource.SealedFile(id, meta, plain.size.toLong()) { from -> opened += from; ByteArrayInputStream(plain, from.toInt(), plain.size - from.toInt()) }
        fun sealed(key: ByteArray): ByteArray =
            ByteArrayOutputStream().also { VaultCrypto.seal(key, meta, ByteArrayInputStream(plain), it, id.copyOf()) }.toByteArray()
    }

    private fun InputStream.all(): ByteArray = use { it.readBytes() }

    @Test fun aSingleSealedFileIsWhatVaultCryptoWrites() {
        for ((i, n) in listOf(0, 1, mib, mib + 1, 3 * mib + 17).withIndex()) {
            val v = Video(fid(i + 20), bytes(n, n.toLong()))
            val src = SealedSource.single(v.file(), { key.copyOf() }, hashes())
            val want = v.sealed(key)
            assertEquals(want.size.toLong(), src.size)
            assertArrayEquals("size $n", want, src.open(0).all())
            val out = ByteArrayOutputStream()
            VaultCrypto.open(key, ByteArrayInputStream(src.open(0).all()), out)
            assertArrayEquals(v.plain, out.toByteArray())
        }
    }

    private fun segment(videos: List<Video>, segBytes: Long, segId: ByteArray, h: ChunkHashes = hashes(), sealer: SealedSource.Sealer = SealedSource.Sealer.Vault): Pair<SealedSource, ByteArray> {
        val files = videos.associate { it.file().let { f -> f.idHex to f } }
        val p = PackMath.pack(videos.map { PackMath.Item(TransferMath.hex(it.id), it.file().size) }, { TransferMath.hex(segId) }, segBytes)
        assertEquals(1, p.segments.size)
        val src = SealedSource.segment(segId, p.pieces, files, { key.copyOf() }, h, sealer, segBytes)
        val sealedAll = videos.flatMap { it.sealed(key).toList() }.toByteArray()
        val pad = PackMath.padding(PackMath.padKey(key, segId), sealedAll.size.toLong(), (segBytes - sealedAll.size).toInt())
        return src to (sealedAll + pad)
    }

    @Test fun aSegmentIsItsFilesEndToEndThenPadding() {
        val vs = listOf(Video(fid(1), bytes(2 * mib + 5, 1)), Video(fid(2), bytes(100, 2)), Video(fid(3), bytes(mib, 3)))
        val segBytes = 6L * mib
        val (src, want) = segment(vs, segBytes, fid(77))
        val got = src.open(0).all()
        assertArrayEquals(want, got)
        // Each video comes out of the segment whole, and opens with K.
        var at = 0
        for (v in vs) {
            val n = v.file().size.toInt()
            val out = ByteArrayOutputStream()
            val opened = VaultCrypto.open(key, ByteArrayInputStream(got, at, n), out)
            assertArrayEquals(v.plain, out.toByteArray())
            assertArrayEquals(v.id, opened.fileId)
            at += n
        }
        // The whole hash of what was sent.
        val slices = (0 until TransferMath.slices(segBytes)).map { i -> TransferMath.slice(i, segBytes).let { r -> TransferMath.sliceHash(got, r.first.toInt(), (r.last - r.first + 1).toInt()) } }
        assertEquals(TransferMath.listHashHex(slices), src.sentSha())
    }

    @Test fun aResumedPullGivesTheSameBytesAsAWholeOne() {
        val vs = listOf(Video(fid(4), bytes(3 * mib + 999, 4)), Video(fid(5), bytes(700_000, 5)))
        val segBytes = 6L * mib
        val h = hashes()
        val (src, want) = segment(vs, segBytes, fid(78), h)
        // Two slices sent, then cut.
        val first = ByteArray(2 * mib + 1234)
        src.open(0).use { s -> var got = 0; while (got < first.size) got += s.read(first, got, first.size - got) }
        assertNull("not all of it has gone", src.sentSha())
        // Resumed from the last whole slice: the slices already sent are kept, not re-read.
        val rest = src.open(2L * mib).all()
        val joined = first.copyOf(2 * mib) + rest
        assertArrayEquals(want, joined)
        assertEquals(TransferMath.listHashHex((0 until 6L).map { TransferMath.slice(it, segBytes).let { r -> TransferMath.sliceHash(want, r.first.toInt(), mib) } }), src.sentSha())
        // From any slice, and from the very end.
        for (s in 0..6) assertArrayEquals("slice $s", want.copyOfRange(s * mib, want.size), src.open(s.toLong() * mib, record = false).all())
    }

    /** Watches every (file key, nonce) sealed: one plaintext each, ever. */
    private class Watching : SealedSource.Sealer {
        val seen = HashMap<String, String>()
        var clashes = 0
        var chunks = 0
        private fun note(fk: ByteArray, fid: ByteArray, counter: Int, plain: ByteArray) {
            val k = TransferMath.hex(fk) + TransferMath.hex(fid.copyOf(8)) + counter
            val h = TransferMath.hex(MessageDigest.getInstance("SHA-256").digest(plain))
            val old = seen.put(k, h)
            if (old != null && old != h) clashes++
        }
        override fun meta(fileKey: ByteArray, fileId: ByteArray, meta: ByteArray): ByteArray {
            note(fileKey, fileId, -1, meta); return SealedSource.Sealer.Vault.meta(fileKey, fileId, meta)
        }
        override fun chunk(fileKey: ByteArray, fileId: ByteArray, counter: Int, last: Boolean, bytes: ByteArray, len: Int): ByteArray {
            chunks++
            note(fileKey, fileId, counter, bytes.copyOf(len)); return SealedSource.Sealer.Vault.chunk(fileKey, fileId, counter, last, bytes, len)
        }
    }

    @Test fun aFileChangedInPlaceStopsBeforeTheChangedChunkIsSealed() {
        val v = Video(fid(6), bytes(4 * mib, 6))
        val other = Video(fid(7), bytes(mib, 7))
        val segBytes = 6L * mib
        val h = hashes()
        val watch = Watching()
        val (src, want) = segment(listOf(v, other), segBytes, fid(79), h, watch)
        // A little over two MiB go (chunk 2 was sealed and partly sent), then the connection drops.
        val first = ByteArray(2 * mib + 300)
        src.open(0).use { s -> var got = 0; while (got < first.size) got += s.read(first, got, first.size - got) }
        assertArrayEquals(want.copyOf(first.size), first)
        // Same size, same time, different bytes in chunk 2 (an app that keeps the time).
        val orig = v.plain
        v.plain = orig.copyOf().also { it[2 * mib + 10] = (it[2 * mib + 10].toInt() xor 0x55).toByte() }
        val before = watch.chunks
        val out = ByteArrayOutputStream()
        val e = runCatching {
            src.open(2L * mib).use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; out.write(b, 0, n) } }
        }.exceptionOrNull()
        assertTrue("stopped: $e", e is ChunkHashes.Changed)
        assertEquals(2L, (e as ChunkHashes.Changed).chunk)
        assertArrayEquals(v.id, e.id)
        assertEquals("no (key, nonce) ever sealed two plaintexts", 0, watch.clashes)
        // Nothing of chunk 2 went out: what came is chunk 1's tail at most.
        val chunk2 = TransferMath.sealedRange(v.plain.size.toLong(), v.meta.size + 16).start(2)
        assertTrue("${out.size()} bytes went", 2L * mib + out.size() <= chunk2)
        assertEquals("only the chunk before it was sealed again", 1, watch.chunks - before)
        // A verify challenge over that range is stopped the same way (it only hashes).
        assertTrue(runCatching { src.open(2L * mib, record = false).all() }.exceptionOrNull() is ChunkHashes.Changed)
        // Put back as it was, it goes again; one that grew or shrank is changed too.
        v.plain = orig
        assertArrayEquals(want.copyOfRange(2 * mib, want.size), src.open(2L * mib).all())
        v.plain = orig.copyOf(orig.size - 1)
        assertEquals(3L, (runCatching { src.open(2L * mib, record = false).all() }.exceptionOrNull() as ChunkHashes.Changed).chunk)
        v.plain = orig + byteArrayOf(1)
        assertEquals(3L, (runCatching { src.open(2L * mib, record = false).all() }.exceptionOrNull() as ChunkHashes.Changed).chunk)
        // A changed name (meta) under the same id is refused too.
        val renamed = Video(fid(6), bytes(4 * mib, 6), """{"name":"B.mp4"}""".toByteArray())
        val again = SealedSource.single(renamed.file(), { key.copyOf() }, h, watch)
        assertTrue(runCatching { again.open(0).all() }.exceptionOrNull() is ChunkHashes.Changed)
        assertEquals(0, watch.clashes)
    }

    @Test fun aChunkPastWhatWasRecordedIsNotSealed() {
        // The record was lost: a resume half-way can't know chunk 2 is what went before.
        val v = Video(fid(8), bytes(4 * mib, 8))
        val src = SealedSource.single(v.file(), { key.copyOf() }, hashes())
        val start = TransferMath.sealedRange(v.plain.size.toLong(), v.meta.size + 16).start(2)
        assertTrue(runCatching { src.open(start, record = false).all() }.exceptionOrNull() is ChunkHashes.Changed)
    }

    @Test fun theKeysAreZeroedWhenAStreamCloses() {
        val copies = ArrayList<ByteArray>()
        val v = Video(fid(9), bytes(10, 9))
        val src = SealedSource.single(v.file(), { key.copyOf().also { copies += it } }, hashes())
        src.open(0).all()
        assertEquals(1, copies.size)
        assertTrue(copies[0].all { it == 0.toByte() })
        assertFalse(key.all { it == 0.toByte() })
    }

    @Test fun relayedCiphertextIsPassedOnUnchanged() {
        val raw = bytes(3 * mib + 11, 10)
        val id = fid(11)
        val src = SealedSource(id, raw.size.toLong(), listOf(SealedSource.Stretch.Raw(0, raw.size.toLong(), 0) { from -> ByteArrayInputStream(raw, from.toInt(), raw.size - from.toInt()) }), { key.copyOf() }, hashes())
        assertArrayEquals(raw, src.open(0).all())
        assertArrayEquals(raw.copyOfRange(2 * mib, raw.size), src.open(2L * mib).all())
    }
}
