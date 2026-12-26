package app.videobrowser.player

import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.Verifier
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
import java.io.IOException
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

    /** [b] as the segment [segId] is sent; the same again gives it back. */
    private fun masked(b: ByteArray, segId: ByteArray) = b.copyOf().also { PackMath.mask(PackMath.maskKey(key, segId), 0, it) }

    private fun segment(videos: List<Video>, segBytes: Long, segId: ByteArray, h: ChunkHashes = hashes(), sealer: SealedSource.Sealer = SealedSource.Sealer.Vault): Pair<SealedSource, ByteArray> {
        val files = videos.associate { it.file().let { f -> f.idHex to f } }
        val p = PackMath.pack(videos.map { PackMath.Item(TransferMath.hex(it.id), it.file().size) }, { TransferMath.hex(segId) }, segBytes)
        assertEquals(1, p.segments.size)
        val src = SealedSource.segment(segId, p.pieces, files, { key.copyOf() }, h, sealer, segBytes)
        val sealedAll = videos.flatMap { it.sealed(key).toList() }.toByteArray()
        val pad = PackMath.padding(PackMath.padKey(key, segId), sealedAll.size.toLong(), (segBytes - sealedAll.size).toInt())
        return src to masked(sealedAll + pad, segId)
    }

    @Test fun aSegmentIsItsFilesEndToEndThenPadding() {
        val vs = listOf(Video(fid(1), bytes(2 * mib + 5, 1)), Video(fid(2), bytes(100, 2)), Video(fid(3), bytes(mib, 3)))
        val segBytes = 6L * mib
        val (src, want) = segment(vs, segBytes, fid(77))
        val sent = src.open(0).all()
        assertArrayEquals(want, sent)
        assertFalse("no header shows", (0..sent.size - 4).any { at -> VaultCrypto.MAGIC.indices.all { sent[at + it] == VaultCrypto.MAGIC[it] } })
        val got = masked(sent, fid(77))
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
        val slices = (0 until TransferMath.slices(segBytes)).map { i -> TransferMath.slice(i, segBytes).let { r -> TransferMath.sliceHash(sent, r.first.toInt(), (r.last - r.first + 1).toInt()) } }
        assertEquals(TransferMath.listHashHex(slices), src.sentSha())
    }

    /** What `desktop/test_backup.py` opens: made here, so the phone and the Python vault can't drift apart. */
    @Test fun theSegmentsThePythonVaultIsTestedWithAreWhatThePhoneSends() {
        val k = ByteArray(32) { it.toByte() }
        val h = hashes()
        val files = listOf(700, 500).mapIndexed { i, n ->
            val plain = ByteArray(n) { (it * 7 + i).toByte() }
            SealedSource.SealedFile(ByteArray(16) { (it + 96 + 16 * i).toByte() }, """{"name":"v$i.mp4","size":$n}""".toByteArray(), n.toLong()) { from -> ByteArrayInputStream(plain, from.toInt(), n - from.toInt()) }
                .also { it.recordAll(h) }
        }
        val ids = ArrayDeque(listOf("a0".repeat(16), "b1".repeat(16)))
        val p = PackMath.pack(files.map { PackMath.Item(it.idHex, it.size) }, { ids.removeFirst() }, 1024)
        val sent = p.segments.map { SealedSource.segment(TransferMath.unhex(it.segId)!!, p.pieces, files.associateBy { f -> f.idHex }, { k.copyOf() }, h, segment = 1024).open(0).all() }
        assertEquals(listOf(
            "ec4f4e057626b982669e943e15644a3f48ccc0f39855881f060862c86eaa263c",
            "81e1b8adcb737bae2a55ccb63fd5338079e11c75cc423d2a84d2b08615baf1f5"), sent.map { TransferMath.hex(MessageDigest.getInstance("SHA-256").digest(it)) })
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

    /** A segment the PC holds from an earlier night, with its slices recorded as they went. */
    private fun sentBefore(h: ChunkHashes, id: ByteArray, b: ByteArray) {
        val log = h.log(id)
        for (i in 0 until TransferMath.slices(b.size.toLong())) {
            val r = TransferMath.slice(i, b.size.toLong())
            assertTrue(log.recordSlice(i, TransferMath.sliceHash(b, r.first.toInt(), (r.last - r.first + 1).toInt())))
        }
    }

    private fun drain(s: InputStream, out: ByteArrayOutputStream): Throwable? = runCatching {
        s.use { val b = ByteArray(64 * 1024); while (true) { val n = it.read(b); if (n < 0) break; out.write(b, 0, n) } }
    }.exceptionOrNull()

    @Test fun relayedCiphertextIsCheckedAgainstWhatWasSentAndPassedOnUnchanged() {
        val h = hashes()
        val old = bytes(5 * mib + 11, 10)
        val oldId = fid(13)
        sentBefore(h, oldId, old)
        // What the PC sends when asked: its copy of the old segment.
        val pc = old.copyOf()
        val opened = ArrayList<Long>()
        val rawOffset = mib + 1000L
        val n = 3L * mib + 5
        fun relay(id: ByteArray, from: ByteArray = oldId, unmask: Boolean = false) = SealedSource(id, n, listOf(SealedSource.Stretch.Raw(0, n, from, old.size.toLong(), rawOffset, sourceMasked = unmask) { at ->
            opened += at; ByteArrayInputStream(pc, at.toInt(), pc.size - at.toInt())
        }), { key.copyOf() }, h)
        val want = old.copyOfRange(rawOffset.toInt(), (rawOffset + n).toInt())
        assertArrayEquals(want, relay(fid(14)).open(0).all())
        assertArrayEquals(want.copyOfRange(2 * mib, want.size), relay(fid(14)).open(2L * mib).all())
        // From a masked segment: its mask comes off, whatever offset it starts or resumes at.
        val bare = masked(old, oldId).copyOfRange(rawOffset.toInt(), (rawOffset + n).toInt())
        assertArrayEquals(bare, relay(fid(18), unmask = true).open(0).all())
        assertArrayEquals(bare.copyOfRange(mib, bare.size), relay(fid(18), unmask = true).open(mib.toLong()).all())
        assertTrue("whole slices of the source only: $opened", opened.all { it % mib == 0L })
        // A byte rotted in slice 3 of the PC's copy: nothing of that slice is passed on.
        pc[3 * mib + 7] = (pc[3 * mib + 7].toInt() xor 1).toByte()
        val out = ByteArrayOutputStream()
        val e = drain(relay(fid(15)).open(0), out)
        assertTrue("stopped: $e", e is IOException)
        assertTrue("${out.size()} bytes went", rawOffset + out.size() <= 3L * mib)
        assertArrayEquals(want.copyOf(out.size()), out.toByteArray())
        assertNull("never counted as sent", relay(fid(15)).sentSha())
        // A source with nothing recorded is never relayed.
        val none = ByteArrayOutputStream()
        assertTrue(drain(relay(fid(16), from = fid(17)).open(0), none) is IOException)
        assertEquals(0, none.size())
    }

    /** One video across the two segments PackMath lays it out in; each with the bytes it must be. */
    private fun spanning(v: Video, segBytes: Long, h: ChunkHashes, sealer: SealedSource.Sealer): List<Pair<SealedSource, ByteArray>> {
        val f = v.file()
        val ids = ArrayDeque(listOf(fid(90), fid(91)))
        val p = PackMath.pack(listOf(PackMath.Item(f.idHex, f.size)), { TransferMath.hex(ids.removeFirst()) }, segBytes)
        assertEquals(2, p.segments.size)
        val sealedFile = v.sealed(key)
        return p.segments.map { seg ->
            val segId = TransferMath.unhex(seg.segId)!!
            val want = ByteArray(segBytes.toInt())
            PackMath.layout(seg.segId, p.pieces, segBytes).forEach { s ->
                val b = if (s.fileId == null) PackMath.padding(PackMath.padKey(key, segId), s.offset, s.length.toInt())
                    else sealedFile.copyOfRange(s.fileOffset.toInt(), (s.fileOffset + s.length).toInt())
                System.arraycopy(b, 0, want, s.offset.toInt(), b.size)
            }
            SealedSource.segment(segId, p.pieces, mapOf(f.idHex to f), { key.copyOf() }, h, sealer, segBytes) to masked(want, segId)
        }
    }

    @Test fun aFileAcrossTwoSegmentsGoesInAnyOrderOnceRecordedAtPlanTime() {
        val v = Video(fid(12), bytes(3 * mib + 500, 12))
        val segBytes = 2L * mib
        // Not recorded first: the second segment starts past what is recorded, so it can't go first.
        val (late, _) = spanning(v, segBytes, ChunkHashes(tmp.newFolder(), ByteArray(32) { 9 }), SealedSource.Sealer.Vault)[1]
        assertTrue(runCatching { late.open(0).all() }.exceptionOrNull() is ChunkHashes.Changed)
        // Recorded when its fileId was minted: any order, resumed, at once, and checked.
        val h = ChunkHashes(tmp.newFolder(), ByteArray(32) { 9 })
        val watch = Watching()
        val segs = spanning(v, segBytes, h, watch)
        v.file().recordAll(h)
        assertEquals("recording seals nothing", 0, watch.chunks)
        assertEquals(TransferMath.sealedRange(v.plain.size.toLong(), v.meta.size + 16).chunks, h.log(v.id).plainCount)
        val (a, wantA) = segs[0]
        val (b, wantB) = segs[1]
        assertArrayEquals(wantB, b.open(0).all())
        val partA = ByteArray(mib + 10)
        a.open(0).use { s -> var got = 0; while (got < partA.size) got += s.read(partA, got, partA.size - got) }
        assertArrayEquals(wantB.copyOfRange(mib, wantB.size), b.open(mib.toLong()).all())
        assertArrayEquals(wantA.copyOfRange(mib, wantA.size), a.open(mib.toLong()).all())
        assertArrayEquals(wantA, a.open(0).all())
        for ((s, want) in segs) {
            assertEquals(TransferPc.listHash(want), s.sentSha())
            val p = Verifier.prepare(Verifier.sealed(s), s.sentSha()!!, ByteArray(16) { 1 }, Random(5))
            assertTrue("$p", p is Verifier.Prepared.Ready)
            val c = (p as Verifier.Prepared.Ready).challenge
            val answers = c.ranges.map { r -> TransferMath.challengeHash(c.nonce, want, r.first.toInt(), (r.last - r.first + 1).toInt()) }
            assertTrue(Verifier.check(c, TransferPc.listHash(want), answers))
        }
        assertEquals("no (key, nonce) ever sealed two plaintexts", 0, watch.clashes)
        // Joined, the two hold the video, which opens with K.
        val out = ByteArrayOutputStream()
        VaultCrypto.open(key, ByteArrayInputStream((masked(wantA, fid(90)) + masked(wantB, fid(91))).copyOf(v.file().size.toInt())), out)
        assertArrayEquals(v.plain, out.toByteArray())
        // Recorded again: compared only. Changed since: refused, and nothing of it is sealed.
        v.file().recordAll(h)
        val orig = v.plain
        v.plain = orig.copyOf().also { it[3 * mib + 1] = (it[3 * mib + 1].toInt() xor 1).toByte() }
        assertEquals(3L, (runCatching { v.file().recordAll(h) }.exceptionOrNull() as ChunkHashes.Changed).chunk)
        assertTrue(runCatching { b.open(0, record = false).all() }.exceptionOrNull() is ChunkHashes.Changed)
        v.plain = orig.copyOf(orig.size - 1)
        assertTrue("shorter than it was", runCatching { SealedSource.SealedFile(v.id, v.meta, orig.size.toLong()) { ByteArrayInputStream(v.plain) }.recordAll(h) }.exceptionOrNull() is ChunkHashes.Changed)
        assertEquals(0, watch.clashes)
    }

    @Test fun recordingAFileAtPlanTimeSyncsOnce() {
        val h = hashes()
        val v = Video(fid(18), bytes(5 * mib, 18))
        val before = h.syncs
        v.file().recordAll(h)
        assertEquals(1L, h.syncs - before)
        assertEquals(5L, ChunkHashes(tmp.root, ByteArray(32) { 9 }).log(v.id).plainCount)
    }
}
