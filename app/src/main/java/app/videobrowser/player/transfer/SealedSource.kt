package app.videobrowser.player.transfer

import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * 💾 Sealed bytes made as they're sent (docs/ROADMAP-5.md §1.5.2): a segment of whole `.vbv`
 * files laid end to end and padded to its size, or one sealed file on its own, built on the fly
 * from each video's plaintext, `VaultCrypto` chunks and `PackMath` padding. Nothing sealed is ever
 * written on the phone. A segment is [masked] as a whole (`PackMath.mask`), so nothing in it shows
 * without the vault key; everything the PC is asked about or hashes is the masked bytes, as it holds them.
 *
 * Every chunk's plaintext is hashed and checked against [ChunkHashes] **before** it is sealed
 * (§1.5.1): a file changed in place stops the stream before any byte of the changed chunk goes out
 * ([ChunkHashes.Changed]). As the bytes go, each 1 MiB slice of the output is recorded too, so
 * [sentSha] is known once all of it has gone once, whatever resumes it took.
 *
 * A video bigger than what is left of a segment spans several (§1.5.2), and the PC may pull them
 * in any order, at once, or again. A chunk can only be checked against a record that holds it, so
 * whoever mints a fresh `fileId` records the whole file first ([SealedFile.recordAll]), before any
 * of its bytes are sealed; every seal after that, from any segment, only compares. A chunk past
 * what is recorded is still refused ([ChunkHashes.Changed]): that is a record that was lost.
 */
class SealedSource(
    /** What it is served as: a `segId`, or the `fileId` of a single sealed file. */
    val id: ByteArray,
    /** How many bytes it is. */
    val size: Long,
    /** What lies where, from 0 to [size], in order and without gaps. */
    val stretches: List<Stretch>,
    /** The vault key (`K`, or the records key `Bk`); a fresh copy each time, zeroed here after use. */
    private val vaultKey: () -> ByteArray,
    private val hashes: ChunkHashes,
    private val sealer: Sealer = Sealer.Vault,
    /** Masked under its id. An id sent one way is never sent the other. */
    val masked: Boolean = false,
) {
    init {
        require(id.size == 16 && size >= 0)
        var at = 0L
        stretches.forEach { s -> require(s.offset == at && s.length > 0) { "stretches in order, without gaps" }; at += s.length }
        require(at == size) { "stretches cover the whole" }
        stretches.filterIsInstance<Stretch.Vbv>().forEach { require(it.fileOffset + it.length <= it.file.size) { "a piece past its file's end" } }
    }

    /** One video to seal: its id, its plain meta (JSON), its size, and its plaintext from any offset. */
    class SealedFile(val fileId: ByteArray, val meta: ByteArray, val plainSize: Long, val openPlain: (from: Long) -> InputStream) {
        init { require(fileId.size == 16 && meta.size <= VaultCrypto.MAX_META - VaultCrypto.TAG_BYTES && plainSize >= 0) }
        val range = TransferMath.sealedRange(plainSize, meta.size + VaultCrypto.TAG_BYTES)
        /** Its whole `.vbv` size. */
        val size: Long get() = range.total
        val idHex: String get() = TransferMath.hex(fileId)

        /**
         * Records the hash of its meta and of every plain chunk, in order, reading the plaintext
         * once from the start: done when its `fileId` is minted (at plan time), before any of
         * its bytes are sealed, so any segment holding any part of it can be served first. Chunks
         * recorded already are compared, so it may be called again. All of it is on the disk
         * before this returns. Throws [ChunkHashes.Changed] when the plaintext isn't what was
         * recorded or isn't [plainSize] bytes long (then the file needs a new `fileId`), and
         * [IOException] when it can't be read or the record can't be written.
         */
        fun recordAll(hashes: ChunkHashes) {
            val log = hashes.log(fileId)
            log.checkMeta(sha(meta, meta.size), sync = false)
            val buf = ByteArray(TransferMath.VBV_CHUNK)
            openPlain(0).use { p ->
                for (i in 0 until range.chunks) {
                    val n = range.plainLen(i)
                    var got = 0
                    while (got < n) { val r = p.read(buf, got, n - got); if (r < 0) break; got += r }
                    if (got < n) throw ChunkHashes.Changed(fileId, i)
                    if (range.last(i) && p.read() >= 0) throw ChunkHashes.Changed(fileId, i)
                    log.checkPlain(i, sha(buf, n), sync = false)
                }
            }
            log.sync()
        }
    }

    sealed class Stretch(val offset: Long, val length: Long) {
        /** Bytes [fileOffset] on of [file] sealed. */
        class Vbv(offset: Long, length: Long, val file: SealedFile, val fileOffset: Long) : Stretch(offset, length)
        /** Padding made with the segment's pad key. */
        class Pad(offset: Long, length: Long) : Stretch(offset, length)
        /**
         * Ciphertext the phone only relays (an offloaded file being re-packed): bytes [rawOffset]
         * on of what was sent before as [source] (a `segId` or `fileId`, [sourceSize] bytes),
         * which only the PC holds now. [open] gives that from a 1 MiB boundary on. Each whole
         * slice is checked against the slice hash recorded when [source] went
         * ([ChunkHashes.Log.slice]) before any byte of it is handed on, so a copy that rotted, or
         * a PC that lies, can't pass its bytes into a new segment ([IOException] stops it).
         * With [sourceMasked] the PC's copy is a masked segment: once checked, that mask comes off.
         */
        class Raw(offset: Long, length: Long, val source: ByteArray, val sourceSize: Long, val rawOffset: Long, val sourceMasked: Boolean,
                  val open: (from: Long) -> InputStream) : Stretch(offset, length) {
            init { require(source.size == 16 && rawOffset >= 0 && rawOffset + length <= sourceSize) { "a stretch inside its source" } }
        }
    }

    /** How sealing is done (a test swaps in one that watches every nonce). */
    interface Sealer {
        fun meta(fileKey: ByteArray, fileId: ByteArray, meta: ByteArray): ByteArray
        fun chunk(fileKey: ByteArray, fileId: ByteArray, counter: Int, last: Boolean, bytes: ByteArray, len: Int): ByteArray

        object Vault : Sealer {
            override fun meta(fileKey: ByteArray, fileId: ByteArray, meta: ByteArray) = VaultCrypto.sealMeta(fileKey, fileId, meta)
            override fun chunk(fileKey: ByteArray, fileId: ByteArray, counter: Int, last: Boolean, bytes: ByteArray, len: Int) =
                VaultCrypto.sealChunk(fileKey, fileId, counter, last, bytes, 0, len)
        }
    }

    val idHex: String get() = TransferMath.hex(id)

    /** The whole hash of what was sent (`listHash` of its slices), once every slice has gone; null before. */
    fun sentSha(): String? = hashes.log(id).sentSha(TransferMath.slices(size))

    /**
     * May a pull resume from [from]? Only from a slice boundary, and no further than the slices
     * recorded as sent: past them, the slices between couldn't be recorded, so [sentSha] could
     * never be known (a lost record after a power cut, as slice entries are synced now and then).
     * Never while [damaged]. The route answers anything else `416`, and the PC pulls from 0.
     */
    fun resumable(from: Long): Boolean {
        if (from < 0 || from > size || from % TransferMath.SLICE != 0L) return false
        val log = hashes.log(id)
        return !log.damaged && from / TransferMath.SLICE <= log.sliceCount
    }

    /** Its own record doesn't open: nothing may be served or sealed again under this id (§1.5.1); it needs a new one. */
    val damaged: Boolean get() = hashes.log(id).damaged

    /**
     * Its bytes from [from] on. With [record] (and [from] on a slice boundary), each slice that
     * goes is recorded, before its last byte is handed out. Reads throw [ChunkHashes.Changed] when
     * a file changed in place, and [IOException] when a plaintext can't be read.
     */
    fun open(from: Long, record: Boolean = true): InputStream {
        require(from in 0..size)
        return Out(from, record && from % TransferMath.SLICE == 0L)
    }

    private inner class Out(start: Long, record: Boolean) : InputStream() {
        private var at = start
        private var buf = ByteArray(0)
        private var pos = 0
        private var cursor: VbvCursor? = null
        private var rawIn: InputStream? = null
        private var rawFrom: Stretch.Raw? = null
        private var rawAt = -1L
        private var rawIndex = -1L
        private var rawBytes = ByteArray(0)
        private var closed = false
        private val log = hashes.log(id)
        private val hasher = if (record) TransferMath.SliceHasher(start / TransferMath.SLICE) { i, h ->
            if (!log.recordSlice(i, h)) throw IOException("slice $i differs from what was sent")
        } else null
        private val key: ByteArray = vaultKey()
        private var padKey: ByteArray? = null
        private val maskKey: ByteArray? = if (masked) PackMath.maskKey(key, id) else null
        private val fileKeys = HashMap<String, ByteArray>()

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("closed")
            if (len == 0) return 0
            if (pos >= buf.size) { if (!fill()) return -1 }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            hasher?.update(buf, pos, n)
            pos += n
            if (pos >= buf.size && at >= size) hasher?.finish()
            return n
        }

        /** The next bytes from [at] into [buf]. False at the end. */
        private fun fill(): Boolean {
            if (at >= size) return false
            val s = stretches.first { at >= it.offset && at < it.offset + it.length }
            val inStretch = at - s.offset
            val left = s.length - inStretch
            val next: ByteArray = when (s) {
                is Stretch.Pad -> PackMath.padding(padKey ?: PackMath.padKey(key, id).also { padKey = it }, at, minOf(left, PIECE).toInt())
                is Stretch.Raw -> {
                    val want = s.rawOffset + inStretch
                    val i = TransferMath.sliceOf(want)
                    val slice = rawSlice(s, i)
                    val from = (want - i * TransferMath.SLICE).toInt()
                    slice.copyOfRange(from, from + minOf(left, (slice.size - from).toLong()).toInt()).also { b ->
                        if (s.sourceMasked) PackMath.maskKey(key, s.source).let { k -> PackMath.mask(k, want, b); k.fill(0) }
                    }
                }
                is Stretch.Vbv -> {
                    val fo = s.fileOffset + inStretch
                    val c = cursor?.takeIf { it.file === s.file && it.at == fo } ?: run {
                        cursor?.close()
                        VbvCursor(s.file, fo, fileKeys.getOrPut(s.file.idHex) { VaultCrypto.fileKey(key, s.file.fileId) }).also { cursor = it }
                    }
                    val piece = c.next()
                    if (piece.size > left) piece.copyOf(left.toInt()) else piece
                }
            }
            // Always an array of its own, never the plaintext's or a kept one.
            maskKey?.let { PackMath.mask(it, at, next) }
            buf = next; pos = 0
            at += next.size
            if (s is Stretch.Vbv && at == s.offset + s.length) { cursor?.close(); cursor = null }
            return true
        }

        /** Slice [i] of [s]'s source, read whole from the PC and checked against its recorded hash. */
        private fun rawSlice(s: Stretch.Raw, i: Long): ByteArray {
            if (rawFrom === s && rawIndex == i) return rawBytes
            val r = TransferMath.slice(i, s.sourceSize)
            val n = (r.last - r.first + 1).toInt()
            if (rawIn == null || rawFrom !== s || rawAt != r.first) {
                runCatching { rawIn?.close() }
                rawIn = null
                rawIn = s.open(r.first); rawFrom = s; rawAt = r.first
            }
            rawIndex = -1
            val b = ByteArray(n)
            var got = 0
            while (got < n) { val k = rawIn!!.read(b, got, n - got); if (k < 0) throw IOException("cut short"); got += k }
            rawAt += n
            val log = hashes.log(s.source)
            val recorded = if (log.damaged) null else log.slice(i)
            if (recorded == null || !MessageDigest.isEqual(recorded, TransferMath.sliceHash(b))) {
                throw IOException("slice $i of the relayed source isn't what was sent")
            }
            rawIndex = i; rawBytes = b
            return b
        }

        override fun close() {
            if (closed) return
            closed = true
            cursor?.close()
            runCatching { rawIn?.close() }
            key.fill(0)
            padKey?.fill(0)
            maskKey?.fill(0)
            fileKeys.values.forEach { it.fill(0) }
        }
    }

    /** One `.vbv` sealed from its file offset [from] on, a piece at a time. */
    private inner class VbvCursor(val file: SealedFile, from: Long, private val fileKey: ByteArray) {
        /** The file offset of the next byte [next] gives. */
        var at = from
            private set
        private val range = file.range
        private val log = hashes.log(file.fileId)
        private var chunk: Long = if (from < range.dataStart) -1 else range.chunkOf(from)
        private var plain: InputStream? = null
        private val pbuf = ByteArray(TransferMath.VBV_CHUNK)

        fun next(): ByteArray {
            check(at < range.total) { "past the end" }
            if (chunk < 0) {
                log.checkMeta(sha(file.meta, file.meta.size))
                val head = VaultCrypto.header(file.fileId, range.metaLen) + sealer.meta(fileKey, file.fileId, file.meta)
                check(head.size.toLong() == range.dataStart)
                val out = head.copyOfRange(at.toInt(), head.size)
                at = range.dataStart
                chunk = 0
                return out
            }
            val i = chunk
            val n = range.plainLen(i)
            val p = plain ?: file.openPlain(range.plainStart(i)).also { plain = it }
            var got = 0
            while (got < n) { val r = p.read(pbuf, got, n - got); if (r < 0) break; got += r }
            // Shorter or longer than it was: changed in place.
            if (got < n) throw ChunkHashes.Changed(file.fileId, i)
            if (range.last(i) && p.read() >= 0) throw ChunkHashes.Changed(file.fileId, i)
            // Hashed and compared before it is sealed: a changed chunk is never sealed under this id.
            log.checkPlain(i, sha(pbuf, n))
            val ct = sealer.chunk(fileKey, file.fileId, i.toInt(), range.last(i), pbuf, n)
            val skip = (at - range.start(i)).toInt()
            at = range.end(i) + 1
            chunk = i + 1
            return if (skip == 0) ct else ct.copyOfRange(skip, ct.size)
        }

        fun close() { runCatching { plain?.close() }; plain = null }
    }

    companion object {
        /** How much padding is made at a time. */
        private const val PIECE = 256L * 1024

        private fun sha(b: ByteArray, n: Int): ByteArray = MessageDigest.getInstance("SHA-256").apply { update(b, 0, n) }.digest()

        /** One sealed file on its own (a sealed records file, §3.2), served as its own `fileId`. */
        fun single(file: SealedFile, vaultKey: () -> ByteArray, hashes: ChunkHashes, sealer: Sealer = Sealer.Vault): SealedSource =
            SealedSource(file.fileId, file.size, listOf(Stretch.Vbv(0, file.size, file, 0)), vaultKey, hashes, sealer)

        /**
         * Segment [segId] of [segment] bytes as `PackMath` laid it out ([pieces] of every file in
         * it), with the files it holds in [files] by their hex id. Gaps and its end are padding.
         * Masked, unless its pieces say it is one of 4.22.0's.
         */
        fun segment(segId: ByteArray, pieces: Map<String, List<PackMath.Piece>>, files: Map<String, SealedFile>,
                    vaultKey: () -> ByteArray, hashes: ChunkHashes, sealer: Sealer = Sealer.Vault,
                    segment: Long = PackMath.SEGMENT): SealedSource {
            val stretches = PackMath.layout(TransferMath.hex(segId), pieces, segment).map { s ->
                if (s.fileId == null) Stretch.Pad(s.offset, s.length)
                else Stretch.Vbv(s.offset, s.length, requireNotNull(files[s.fileId]) { "a file of the segment is missing" }, s.fileOffset)
            }
            val how = pieces.values.flatten().filter { it.segId == TransferMath.hex(segId) }.mapTo(HashSet()) { it.masked }
            require(how.size < 2) { "a segment is masked, or it isn't" }
            return SealedSource(segId, segment, stretches, vaultKey, hashes, sealer, masked = how.firstOrNull() ?: true)
        }
    }
}
