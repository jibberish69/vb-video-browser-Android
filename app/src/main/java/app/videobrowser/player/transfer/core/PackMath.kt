package app.videobrowser.player.transfer.core

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 💾 Sealed private data stored in fixed-size pieces (docs/ROADMAP-5.md §1.5.2): whole `.vbv`
 * files laid end to end across **segments** of exactly [SEGMENT] bytes, so the store PC's disk
 * shows only a rounded total, never how many private videos there are or how big each is. A big
 * file spans several segments, small ones share one, and whatever is left of a segment is
 * **padding**: AES-CTR under `HKDF(K, segId, "vbv1 pad")`, which looks like ciphertext and which
 * the phone can make again, byte for byte, to answer a challenge.
 *
 * Plain Kotlin and the JDK only: VB Desk compiles this very file.
 */
object PackMath {
    /** A segment: exactly 256 MiB. */
    const val SEGMENT = 256L shl 20
    /** The smallest size bucket of a sealed records file (§3.2): 256 KiB × 2ⁿ. */
    const val BUCKET = 256L shl 10

    /** One sealed file to pack: its id (32 hex) and its whole `.vbv` size. */
    class Item(val fileId: String, val size: Long) {
        init { require(TransferMath.validId(fileId) && size > 0) { "a file id in hex and a size" } }
    }

    /**
     * Part of a sealed file in a segment: [length] bytes of the file from [fileOffset] lie at
     * [offset] in segment [segId].
     */
    data class Piece(val segId: String, val offset: Long, val length: Long, val fileOffset: Long)

    /** A segment made by [pack]: [used] bytes of files from its start, padding after them. */
    data class Segment(val segId: String, val used: Long)

    /** What [pack] made: the new segments in order, and where each file's pieces are, in file order. */
    class Packing(val segments: List<Segment>, val pieces: Map<String, List<Piece>>)

    /**
     * Lays [items] end to end, in the order given, across new segments of [segment] bytes whose
     * ids [newSegId] makes (16 random bytes in hex; never reused). The last segment is padded.
     * The same file may not come twice.
     */
    fun pack(items: List<Item>, newSegId: () -> String, segment: Long = SEGMENT): Packing {
        require(segment > 0)
        require(items.map { it.fileId }.toSet().size == items.size) { "a file packed twice" }
        val segments = ArrayList<Segment>()
        val pieces = LinkedHashMap<String, List<Piece>>()
        var seg: String? = null
        var used = 0L
        val seen = HashSet<String>()
        fun close() { seg?.let { segments += Segment(it, used) }; seg = null; used = 0 }
        for (item in items) {
            val mine = ArrayList<Piece>()
            var done = 0L
            while (done < item.size) {
                if (seg == null) seg = newSegId().also { require(TransferMath.validId(it) && seen.add(it)) { "a new segment id each time" } }
                val n = minOf(item.size - done, segment - used)
                mine += Piece(seg!!, used, n, done)
                used += n; done += n
                if (used == segment) close()
            }
            pieces[item.fileId] = mine
        }
        close()
        return Packing(segments, pieces)
    }

    /** One stretch of a segment: a piece of a file, or padding ([fileId] null). */
    data class Stretch(val offset: Long, val length: Long, val fileId: String?, val fileOffset: Long)

    /**
     * What segment [segId] of [segment] bytes holds, from its start to its end, given the pieces
     * of every file in it (any order; pieces of other segments are left out): file pieces where
     * they are, padding in every gap and at the end. Pieces that overlap or run past the end are
     * refused.
     */
    fun layout(segId: String, pieces: Map<String, List<Piece>>, segment: Long = SEGMENT): List<Stretch> {
        val mine = pieces.flatMap { (f, ps) -> ps.filter { it.segId == segId }.map { f to it } }.sortedBy { it.second.offset }
        val out = ArrayList<Stretch>()
        var at = 0L
        for ((f, p) in mine) {
            require(p.offset >= at && p.length > 0 && p.offset + p.length <= segment) { "pieces overlap or run past the segment" }
            if (p.offset > at) out += Stretch(at, p.offset - at, null, 0)
            out += Stretch(p.offset, p.length, f, p.fileOffset)
            at = p.offset + p.length
        }
        if (at < segment) out += Stretch(at, segment - at, null, 0)
        return out
    }

    /** How much of a segment is still in use, 0..1, from the bytes of files still kept in it. */
    fun liveShare(liveBytes: Long, segment: Long = SEGMENT): Double = liveBytes.coerceIn(0, segment).toDouble() / segment

    /** Under half of it still in use: its live pieces go into new segments in a later window. */
    fun needsRepack(liveBytes: Long, segment: Long = SEGMENT): Boolean = liveBytes * 2 < segment

    /** The size bucket of a sealed records file of [size] bytes: the smallest 256 KiB × 2ⁿ that holds it. */
    fun bucket(size: Long): Long {
        require(size >= 0)
        var b = BUCKET
        while (b < size) b = b shl 1
        return b
    }

    /* ---------- padding ---------- */

    /** The key segment [segId]'s padding is made with: HKDF-SHA256(K, salt = segId, info = "vbv1 pad"). */
    fun padKey(vaultKey: ByteArray, segId: ByteArray): ByteArray {
        require(vaultKey.size == 32 && segId.size == 16)
        val prk = hmac(segId, vaultKey)
        return hmac(prk, "vbv1 pad".toByteArray(Charsets.UTF_8), byteArrayOf(1))
    }

    /**
     * The padding bytes at [at] in a segment (its keystream from that offset on, whatever is
     * before it), [len] of them into [out] from [off]. The same bytes every time for the same key
     * and offset.
     */
    fun padding(padKey: ByteArray, at: Long, out: ByteArray, off: Int = 0, len: Int = out.size - off) {
        require(padKey.size == 32 && at >= 0 && len >= 0)
        if (len == 0) return
        val block = at / 16
        val skip = (at % 16).toInt()
        val iv = ByteArray(16)
        var v = block
        for (i in 15 downTo 8) { iv[i] = (v and 0xff).toByte(); v = v ushr 8 }
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(padKey, "AES"), IvParameterSpec(iv))
        if (skip > 0) c.update(ByteArray(skip))
        val zeros = ByteArray(minOf(len, 64 * 1024))
        var done = 0
        while (done < len) {
            val n = minOf(zeros.size, len - done)
            val k = c.update(zeros, 0, n, out, off + done)
            check(k == n)
            done += n
        }
    }

    fun padding(padKey: ByteArray, at: Long, len: Int): ByteArray = ByteArray(len).also { padding(padKey, at, it) }

    private fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        data.forEach { m.update(it) }
        return m.doFinal()
    }
}
