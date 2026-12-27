package app.videobrowser.player.transfer.core

import java.security.MessageDigest
import java.util.Random

/**
 * 💾 The arithmetic of moving whole files between the phone and the store PC
 * (docs/ROADMAP-5.md §1.5): where each chunk of a sealed `.vbv` lies, the 1 MiB slice grid every
 * file is hashed on, the whole-file hash (`listHash`), which ranges a challenge asks for, and how
 * an answer is compared. Plain Kotlin and the JDK only (no Android, no org.json): VB Desk compiles
 * this very file, so both ends agree byte for byte.
 */
object TransferMath {
    /** The grid every stored file is hashed and resumed on: 1 MiB. */
    const val SLICE = 1L shl 20
    /** The most bytes the phone asks a PC for in one `fetch` (§1.4). */
    const val CHUNK_REQ = 8L shl 20
    /** How many ranges a challenge asks for (all of them when there are this few or fewer). */
    const val CHALLENGES = 8

    /** A `.vbv`'s fixed head: "VBV1" · fileId (16) · chunkSize (4) · metaLen (4). The same as `VaultCrypto.HEADER_BYTES`. */
    const val VBV_HEADER = 4 + 16 + 4 + 4
    /** An AES-GCM tag, after the meta and after every chunk. */
    const val TAG = 16
    /** The chunk size the phone seals with (`VaultCrypto.CHUNK`). */
    const val VBV_CHUNK = 1 shl 20

    /**
     * Where everything of a sealed file lies, for a video [plainSize] bytes long whose sealed meta
     * is [metaLen] bytes (with its tag), sealed in chunks of [chunkSize] plain bytes. There is
     * always at least one chunk: the last is written even when it's empty.
     */
    class SealedRange(val plainSize: Long, val metaLen: Int, val chunkSize: Int = VBV_CHUNK) {
        init { require(plainSize >= 0 && metaLen >= TAG && chunkSize > 0) }

        /** How many chunks: one for an empty video. */
        val chunks: Long = if (plainSize == 0L) 1 else (plainSize + chunkSize - 1) / chunkSize
        /** Where chunk 0 starts: after the head and the sealed meta. */
        val dataStart: Long = VBV_HEADER.toLong() + metaLen
        /** The whole sealed file's size (what `VaultCrypto.sealedSize` gives). */
        val total: Long = dataStart + plainSize + chunks * TAG

        private fun checkIndex(i: Long) = require(i in 0 until chunks) { "no chunk $i" }

        /** How many plain bytes chunk [i] holds: [chunkSize] for all but the last. */
        fun plainLen(i: Long): Int { checkIndex(i); return if (i < chunks - 1) chunkSize else (plainSize - i * chunkSize).toInt() }
        /** Where chunk [i]'s plain bytes start in the video. */
        fun plainStart(i: Long): Long { checkIndex(i); return i * chunkSize }
        /** Where chunk [i] starts in the sealed file. */
        fun start(i: Long): Long { checkIndex(i); return dataStart + i * (chunkSize.toLong() + TAG) }
        /** Where chunk [i] ends in the sealed file (inclusive). */
        fun end(i: Long): Long = start(i) + plainLen(i) + TAG - 1
        /** Is chunk [i] the last (sealed as such)? */
        fun last(i: Long): Boolean { checkIndex(i); return i == chunks - 1 }

        /** The chunk the sealed file's byte at [offset] belongs to; -1 for the head and the meta. */
        fun chunkOf(offset: Long): Long {
            require(offset in 0 until total) { "offset $offset not in the file" }
            if (offset < dataStart) return -1
            return minOf((offset - dataStart) / (chunkSize.toLong() + TAG), chunks - 1)
        }
    }

    /** [SealedRange] for a `.vbv` as the phone seals it. */
    fun sealedRange(plainSize: Long, metaLen: Int, chunkSize: Int = VBV_CHUNK) = SealedRange(plainSize, metaLen, chunkSize)

    /** How many 1 MiB slices a file of [size] bytes has (the last one may be shorter); none for an empty file. */
    fun slices(size: Long): Long { require(size >= 0); return (size + SLICE - 1) / SLICE }

    /** The slice the byte at [offset] is in: a pull resumes from that slice's start. */
    fun sliceOf(offset: Long): Long { require(offset >= 0); return offset / SLICE }

    /** Slice [i] of a file of [size] bytes, as an inclusive range. */
    fun slice(i: Long, size: Long): LongRange {
        require(i in 0 until slices(size)) { "no slice $i" }
        return (i * SLICE)..(minOf(size, (i + 1) * SLICE) - 1)
    }

    /** Is [offset] where a resumed pull of a file of [size] bytes may start (a slice boundary inside it)? */
    fun resumable(offset: Long, size: Long): Boolean = offset >= 0 && offset < size && offset % SLICE == 0L

    /**
     * The ranges a challenge asks for (inclusive, sorted, distinct): [count] of them, or every
     * slice when the file has that many or fewer. [aligned] (sealed data, or a file the phone only
     * has slice hashes of): whole slices on the 1 MiB grid. Otherwise (a plain file the phone can
     * read): [count] 1 MiB ranges starting anywhere. Nothing for an empty file.
     */
    fun pickChallenges(size: Long, random: Random, aligned: Boolean, count: Int = CHALLENGES): List<LongRange> {
        require(size >= 0 && count > 0)
        val n = slices(size)
        if (n == 0L) return emptyList()
        if (n <= count) return (0 until n).map { slice(it, size) }
        val picked = sortedSetOf<Long>()
        if (aligned) {
            while (picked.size < count) picked += (random.nextDouble() * n).toLong().coerceIn(0, n - 1)
            return picked.map { slice(it, size) }
        }
        // A plain file over [count] slices is longer than [count] MiB: every start fits a whole MiB.
        val starts = size - SLICE + 1
        while (picked.size < count) picked += (random.nextDouble() * starts).toLong().coerceIn(0, starts - 1)
        return picked.map { it..(it + SLICE - 1) }
    }

    /** What a challenge range is answered with: SHA-256(nonce ‖ bytes), hex. */
    fun challengeHash(nonce: ByteArray, bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(nonce)
        md.update(bytes, off, len)
        return hex(md.digest())
    }

    /** The hash of one slice: SHA-256 of its bytes. */
    fun sliceHash(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update(bytes, off, len) }.digest()

    /**
     * The whole-file hash used everywhere (`sentSha`, `/stored`, bring-back): SHA-256 of the
     * slices' own SHA-256s in order. A resumed send needs only the hashes of the slices already
     * sent, never a re-read of them.
     */
    fun listHash(sliceHashes: List<ByteArray>): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        sliceHashes.forEach { require(it.size == 32) { "a slice hash is 32 bytes" }; md.update(it) }
        return md.digest()
    }

    fun listHashHex(sliceHashes: List<ByteArray>): String = hex(listHash(sliceHashes))

    /**
     * Hashes a stream on the slice grid as it goes: [update] with the bytes from slice
     * [firstSlice]'s start on, and each finished slice goes to [onSlice] with its index; [finish]
     * gives the last, shorter one (call it only at the file's end).
     */
    class SliceHasher(firstSlice: Long = 0, private val onSlice: (index: Long, hash: ByteArray) -> Unit) {
        private var index = firstSlice
        private var md = MessageDigest.getInstance("SHA-256")
        private var inSlice = 0L

        fun update(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
            var o = off; var left = len
            while (left > 0) {
                val n = minOf(left.toLong(), SLICE - inSlice).toInt()
                md.update(b, o, n)
                inSlice += n; o += n; left -= n
                if (inSlice == SLICE) emit()
            }
        }

        /** The file ended here: a part-filled slice is its last. */
        fun finish() { if (inSlice > 0) emit() }

        /** The next slice to finish. */
        val next: Long get() = index

        private fun emit() {
            onSlice(index, md.digest())
            index++; inSlice = 0
            md = MessageDigest.getInstance("SHA-256")
        }
    }

    /** Two hex hashes compared in constant time (for equal lengths), case-insensitive. Null never matches. */
    fun sameHex(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(a.lowercase().toByteArray(Charsets.US_ASCII), b.lowercase().toByteArray(Charsets.US_ASCII))
    }

    /** Is [s] a 16-byte id in hex (a `fileId` or `segId`): 32 lowercase hex digits. */
    fun validId(s: String?): Boolean = s != null && s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' }

    fun hex(b: ByteArray): String {
        val d = "0123456789abcdef"
        val sb = StringBuilder(b.size * 2)
        for (x in b) { val v = x.toInt() and 0xff; sb.append(d[v ushr 4]).append(d[v and 15]) }
        return sb.toString()
    }

    fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val h = Character.digit(s[2 * i], 16); val l = Character.digit(s[2 * i + 1], 16)
            if (h < 0 || l < 0) return null
            out[i] = ((h shl 4) or l).toByte()
        }
        return out
    }
}
