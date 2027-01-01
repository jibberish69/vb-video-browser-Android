package app.videobrowser.player.transfer

import app.videobrowser.player.transfer.core.TransferMath
import java.io.IOException
import java.security.MessageDigest
import java.util.Random

/**
 * 🔎 The challenge (docs/ROADMAP-5.md §1.5, step 3): so a PC can't pass by remembering a hash, the
 * phone asks for SHA-256(nonce ‖ bytes) of a few ranges it picks, read again from the PC's disk,
 * and compares each with what **its own source** says those bytes are:
 *
 * - a plain file the phone still has: those bytes, read ([plain]), at any offset;
 * - sealed data: the chunks those ranges cover sealed again (deterministic) and the padding made
 *   again ([sealed]); a file changed in place stops this before anything is sealed, and only marks
 *   it changed (nothing is sent);
 * - a file the phone no longer has (offloaded): the PC's own slices, fetched, and each checked
 *   against the slice hash recorded when it was sent ([recorded]).
 *
 * Everything the PC will be asked for is worked out before the `verify` event goes ([prepare]),
 * so the answer is compared at once ([check]), in constant time.
 */
object Verifier {
    /** Where the phone gets the bytes a challenge's ranges must hold. */
    interface Source {
        val size: Long
        /** Whole slices on the 1 MiB grid only (sealed data, or slice hashes only). */
        val aligned: Boolean
        /**
         * The bytes of [range] as they must be on the PC. Null when they can't be had, or aren't
         * what was sent. Throws [ChunkHashes.Changed] for a file changed in place.
         */
        fun bytes(range: LongRange): ByteArray?
    }

    /** What the PC is asked, and what its answers must be. */
    class Challenge(val nonce: ByteArray, val ranges: List<LongRange>, val expected: List<String>, val sha256: String)

    sealed interface Prepared {
        class Ready(val challenge: Challenge) : Prepared
        /**
         * It can't be asked: `changed` (a file changed in place: [changed] is its `fileId` in hex,
         * so the caller knows which file of a segment needs a new id), `unreadable` (the phone
         * can't read its own source), `unreachable` (an offloaded file's slice didn't come from
         * the PC: offline, timed out, refused; nothing is known about its copy, so ask again
         * later), or `mismatch` (a slice came from the PC and isn't what was sent: its copy is bad).
         */
        class Failed(val why: String, val changed: String? = null) : Prepared
    }

    /**
     * The challenge for a file whose whole hash must be [sha256]: [count] ranges (all of them for
     * a small file) with a fresh 16-byte [nonce] and the answer each must get.
     */
    fun prepare(source: Source, sha256: String, nonce: ByteArray, random: Random, count: Int = TransferMath.CHALLENGES): Prepared {
        require(nonce.size == 16)
        val ranges = TransferMath.pickChallenges(source.size, random, source.aligned, count)
        val expected = ArrayList<String>()
        for (r in ranges) {
            val b = (try { source.bytes(r) } catch (x: ChunkHashes.Changed) { return Prepared.Failed("changed", TransferMath.hex(x.id)) }
                catch (_: Mismatch) { return Prepared.Failed("mismatch") } catch (_: IOException) { null })
                ?: return Prepared.Failed(if (source is Recorded) "unreachable" else "unreadable")
            if (b.size.toLong() != r.last - r.first + 1) return Prepared.Failed("unreadable")
            expected += TransferMath.challengeHash(nonce, b)
        }
        return Prepared.Ready(Challenge(nonce.copyOf(), ranges, expected, sha256))
    }

    /**
     * Does the PC's answer hold: its whole hash [sha256] (read again) and one hash per range, in
     * order, all equal? Every one is compared, whatever the first gives.
     */
    fun check(c: Challenge, sha256: String?, answers: List<String>?): Boolean {
        var ok = TransferMath.sameHex(sha256, c.sha256)
        if (answers == null || answers.size != c.expected.size) return false
        for (i in answers.indices) ok = TransferMath.sameHex(answers[i], c.expected[i]) and ok
        return ok
    }

    /** A plain file the phone can read: [read] gives [len] bytes from [pos] (null when it can't). */
    fun plain(size: Long, read: (pos: Long, len: Int) -> ByteArray?): Source = object : Source {
        override val size = size
        override val aligned = false
        override fun bytes(range: LongRange) = read(range.first, (range.last - range.first + 1).toInt())
    }

    /** Sealed data the phone makes again: the ranges are slices, made from their start, sent nowhere. */
    fun sealed(src: SealedSource): Source = object : Source {
        override val size = src.size
        override val aligned = true
        override fun bytes(range: LongRange): ByteArray? {
            val n = (range.last - range.first + 1).toInt()
            val out = ByteArray(n)
            src.open(range.first, record = false).use { s ->
                var got = 0
                while (got < n) { val r = s.read(out, got, n - got); if (r < 0) return null; got += r }
            }
            return out
        }
    }

    /**
     * A file only the PC has now, of [size] bytes, whose slices hashed to [sliceHashes] when they
     * were sent: [pull] fetches a slice from the PC (null, or an [IOException], when it didn't
     * come: `unreachable`), and it counts only if it hashes the same (else `mismatch`).
     */
    fun recorded(size: Long, sliceHashes: List<ByteArray>, pull: (LongRange) -> ByteArray?): Source =
        Recorded(size, sliceHashes.map { it.copyOf() }, pull)

    private class Recorded(override val size: Long, val hashes: List<ByteArray>, val pull: (LongRange) -> ByteArray?) : Source {
        init { require(hashes.size.toLong() == TransferMath.slices(size)) { "a hash for every slice" } }
        override val aligned = true
        override fun bytes(range: LongRange): ByteArray? {
            val i = TransferMath.sliceOf(range.first)
            val b = pull(range) ?: return null
            if (!MessageDigest.isEqual(TransferMath.sliceHash(b), hashes[i.toInt()])) throw Mismatch()
            return b
        }
    }

    /** Bytes came from the PC and aren't what was sent (not: they didn't come). */
    private class Mismatch : Exception("mismatch")
}
