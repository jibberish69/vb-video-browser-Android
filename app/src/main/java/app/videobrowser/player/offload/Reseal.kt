package app.videobrowser.player.offload

import app.videobrowser.player.pcvault.KeyDependents
import app.videobrowser.player.pcvault.VaultCrypto
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer

/**
 * 🔑 **Move to a new key** (docs/ROADMAP-5.md §16, decision 2): what doesn't depend on where the keys
 * are kept ([app.videobrowser.player.pcvault.VaultKey] for those) or on what is sealed.
 *
 * The new key takes over once its backup was checked; the earlier one stays beside it. Everything on
 * the store PC that opens only with the earlier one is sealed again from the phone's own file, and
 * its old copy stays listed until the new one is committed there (the backups' chain, `BackupIndex`).
 * So at any moment each file opens with one of the two, and whoever opens one asks [pick].
 *
 * Private videos kept only on the PC ([KeyDependents.What.STORED_VIDEOS]) aren't built. Whoever adds them
 * registers a source that doesn't say [KeyDependents.Source.moves] until its files are fetched, sealed
 * again, verified and only then deleted: while one doesn't, no move can begin.
 */
object Reseal {
    const val TITLE = "Move to a new vault key?"
    const val WHAT = "VB Player makes a new key. Nothing changes until you have backed it up and checked that backup here.\n\n" +
        "From then on new files are locked with it, and the private videos in your PC backups are sent again a part at a time, at night, until the new key opens them all. " +
        "The PC needs room for both copies for a while.\n\n" +
        "Your current key stays on this phone until you choose to forget it. Keep the backups of both keys: until everything has moved, a restore on another phone may need either.\n\n" +
        "Videos you sent to the PC vault or saved to a folder stay locked with the current key. The PC vault program needs the new key before you can send to it again."
    const val EARLIER = "The key you had before is still on this phone. It opens what hasn't been locked with the new key yet, and videos you sent or saved with it."

    /** What to say before the earlier key goes: the title, the words, and whether it may go at all. */
    class Words(val title: String, val message: String, val may: Boolean)

    fun words(why: KeyDependents.Refusal?): Words = when {
        why == null -> Words("Forget the earlier key?", "Nothing this phone knows of needs it any more. Files you locked with it and kept elsewhere open only with a backup of it.", true)
        why.canGoOn -> Words("Forget the earlier key?", "Videos you sent to the PC vault or saved to a folder before the change open only with it. Keep a backup of it, or nobody can open them again.", true)
        else -> Words("The earlier key is still needed", "It opens " + why.neededBy.joinToString(" and ") { it.words } +
            ". They are locked with the new key a part at a time, and older backups go as newer ones take their place. Try again in a few days.", false)
    }

    /** Which of [keys] opens the sealed file that begins with [head] (its header and description), or null for none of them. */
    private fun which(keys: List<ByteArray>, head: ByteArray): ByteArray? = keys.firstOrNull { key ->
        var past = false
        // The description is checked with the key before anything after it is read.
        val after = object : InputStream() { override fun read(): Int { past = true; return -1 } }
        runCatching { VaultCrypto.open(key, SequenceInputStream(ByteArrayInputStream(head), after), Nowhere) }
        past
    }

    private object Nowhere : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }

    /**
     * The one of [keys] that opens the file read from [input], and that file from its start again. When none
     * does, the first of them: opening it then says what is wrong. The file is never asked for twice, so
     * whoever sends it can't tell how many keys there are.
     */
    fun pick(keys: List<ByteArray>, input: InputStream): Pair<ByteArray, InputStream> {
        require(keys.isNotEmpty())
        if (keys.size == 1) return keys[0] to input
        val (head, whole) = head(input)
        return ((if (whole) which(keys, head) else null) ?: keys[0]) to SequenceInputStream(ByteArrayInputStream(head), input)
    }

    /** Does [key] open the sealed file read from [input]? */
    fun opens(key: ByteArray, input: InputStream): Boolean = head(input).let { (head, whole) -> whole && which(listOf(key), head) != null }

    /** The header and the description, and whether all of both is there. */
    private fun head(input: InputStream): Pair<ByteArray, Boolean> {
        val fixed = full(input, VaultCrypto.HEADER_BYTES)
        if (fixed.size < VaultCrypto.HEADER_BYTES) return fixed to false
        val n = ByteBuffer.wrap(fixed).getInt(VaultCrypto.HEADER_BYTES - 4)
        if (n !in VaultCrypto.TAG_BYTES..VaultCrypto.MAX_META) return fixed to false
        val meta = full(input, n)
        return fixed + meta to (meta.size == n)
    }

    private fun full(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n); var at = 0
        while (at < n) { val r = input.read(out, at, n - at); if (r < 0) break; at += r }
        return if (at == n) out else out.copyOf(at)
    }
}
