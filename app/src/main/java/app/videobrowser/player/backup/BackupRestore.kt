package app.videobrowser.player.backup

import android.content.Context
import android.net.Uri
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.pcvault.DecoyKeyBox
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import app.videobrowser.player.ui.PrivateBackupDialog
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 📂 Putting a PC backup back (docs/ROADMAP-5.md §3.3): the phone fetches what it needs from the
 * store PC (`fetch` events, `POST /v1/put`), checks it, and adds it to what is here.
 *
 * - **From Settings:** public records only. The newest set's plain file, checked against the
 *   hash the PC gave; an older one (or when the plain file isn't there) from its sealed records
 *   file, opened with the vault key or `Bk`. A private part in it is left untouched, and nothing
 *   said here depends on there being one.
 * - **From the REAL private area:** the sealed records opened with the vault key, then the private
 *   videos themselves, each decrypted as it comes out of its segments and kept only when every
 *   byte checked out. One that is on the phone already is left as it is, so a restore cut short
 *   goes on where it was when tapped again.
 *
 * Another phone's backups, when the owner let this phone read them on the PC, are restored in just the same way.
 */
object BackupRestore {
    /** How a restore went, in the owner's words. */
    class Outcome(val ok: Boolean, val text: String)

    const val NEEDS_KEY = "This backup needs the PC-vault key"
    const val NOT_IN = "The private area isn't in this backup"
    const val NO_SPACE = "Not enough space"
    const val UNREACHABLE = "Your PC wasn't reachable"
    const val DAMAGED = "This backup on the PC is damaged, or isn't all there"
    /** Left free on the phone, whatever is restored. */
    const val ROOM = 500L shl 20

    @Volatile var public: Outcome? = null; private set
    /** 🔒 Read only inside the REAL private area. */
    @Volatile var private: Outcome? = null; private set
    /** 🔒 How many of the private videos are back, of how many; null while nothing private is restored. */
    @Volatile var progress: Pair<Int, Int>? = null; private set

    /** 🎭 How a decoy session's restore went: gone when it locks. */
    val DECOY = DecoyMemory.Slot("backupRestore", { Outcome(true, "") })

    /**
     * 🎭 What a backup made while a decoy session is open holds, as far as that session can tell: were
     * its area a real one with nothing in it, the records would be sealed with its key ([gen]) and
     * list an empty private area ([included]).
     */
    internal class Made(val gen: String, val included: Boolean)
    private val MADE = DecoyMemory.Slot("backupMade", { emptyMap<String, Made>() })

    /** [Made] for a backup begun now; null outside a decoy session, or in one without a key. */
    internal fun decoyNow(): Made? {
        if (!Privacy.decoy) return null
        val gen = decoyGen() ?: return null
        return Made(gen, DecoyMemory.get(PrivateBackupDialog.DECOY).included && DecoyKeyBox.backedUp())
    }
    private fun decoyGen(): String? = DecoyKeyBox.get()?.let { k -> try { VaultKey.generationOf(k) } finally { k.fill(0) } }

    /** 🎭 The backup [setId], begun at [at] as [m] says, is on the PC. */
    internal fun decoyMade(setId: String, m: Made, at: Long) {
        DecoyMemory.update(MADE) { it + (setId to m) }
        if (m.included) DecoyMemory.update(PrivateBackupDialog.DECOY) { it.copy(last = at) }
    }

    /** 🎭 Why a decoy session's Back up now failed, or null: said there as the real area's is. */
    internal fun decoyFailed(why: String?) { DecoyMemory.update(PrivateBackupDialog.DECOY) { it.copy(failure = why) } }

    fun forget(private: Boolean) { if (private) this.private = null else public = null }

    private fun say(a: BackupNow.Ask.Restore, o: Outcome) { when { a.decoy -> DecoyMemory.set(DECOY, o); a.private -> private = o; else -> public = o } }

    /** [a] never ran: the transfer couldn't reach the PC. */
    internal fun unreachable(a: BackupNow.Ask.Restore) = say(a, Outcome(false, UNREACHABLE))

    /** Android or the owner stopped [a] before its end. */
    internal fun stopped(a: BackupNow.Ask.Restore) = say(a, Outcome(false, "Stopped before the end. Restore again to go on."))

    /** For tests: the room left for private videos. */
    @Volatile internal var free: (Context) -> Long = Vault::freeBytes

    private class Fail(val why: String, val end: BackupHub.End = BackupHub.End.FAILED) : Exception(why)

    fun run(c: Context, hub: BackupHub, ask: BackupNow.Ask.Restore, stop: () -> Boolean): BackupHub.End {
        val setId = ask.setId; val private = ask.private
        var told = false
        fun said(o: Outcome) { told = true; say(ask, o) }
        if (!ask.decoy) forget(private)
        val end = hub.session(urgent = true, stop = stop) { d, halt ->
            try {
                if (!hub.ask(d, halt)) throw Fail(UNREACHABLE, BackupHub.End.UNREACHABLE)
                val pc = Pc(hub, d, halt)
                val lists = listOfNotNull(hub.own, hub.other)
                val list = lists.firstOrNull { l -> l.sets.any { it.setId == setId } } ?: throw Fail(DAMAGED)
                val set = list.sets.first { it.setId == setId }
                said(if (ask.decoy) decoyOf(c, pc, set, theirs = list === hub.other) else if (private) privateOf(c, pc, set, halt) else publicOf(c, pc, set, newest = list.sets.first() === set))
                BackupHub.End.DONE
            } catch (e: Fail) { said(Outcome(false, e.why)); e.end } catch (_: Stopped) { BackupHub.End.STOPPED } catch (_: Exception) { said(Outcome(false, DAMAGED)); BackupHub.End.FAILED } finally { progress = null }
        }
        if (end == BackupHub.End.UNREACHABLE && !told) said(Outcome(false, UNREACHABLE))
        return end
    }

    /* ---------- the public part ---------- */

    private fun publicOf(c: Context, pc: Pc, set: BackupHub.SetLine, newest: Boolean): Outcome {
        val text = (if (newest) plainOf(pc, set) else null) ?: opened(c, pc, set)?.public ?: throw Fail(NEEDS_KEY)
        // Told to the screens once, on the main thread, when all of it is in.
        val got = Store.batch { Store.restore(text) }
        Store.flush()
        return if (got == null) Outcome(true, "There was nothing in this backup to restore")
        else Outcome(true, "Restored: ${got.videos} videos' clips and history, ${got.edits} new edits, ${got.playlists} new playlists")
    }

    /** The newest set's plain records, when they're there and hash as the PC said. */
    private fun plainOf(pc: Pc, set: BackupHub.SetLine): String? {
        val id = set.recordsId ?: return null
        if (set.recordsSize !in 1..BackupPlan.MAX_RECORDS) return null
        val b = pc.whole(id, BackupPlan.MAX_RECORDS, DeskEvents.Kind.PUBLIC) ?: return null
        val sha = BackupPlan.Public(b, id, id, 0).sha
        return if (b.size.toLong() == set.recordsSize && TransferMath.sameHex(sha, set.recordsSha)) String(b, Charsets.UTF_8) else null
    }

    /** The set's sealed records, opened with the vault key or `Bk`; null when neither opens it. */
    private fun opened(c: Context, pc: Pc, set: BackupHub.SetLine): SealedRecords.Contents? {
        val b = pc.whole(set.sealedId, BackupPlan.MAX_SEALED, DeskEvents.Kind.SEALED) ?: throw Fail(DAMAGED)
        return open(VaultKey.get(c), set, b) ?: open(BackupKeys.bk(c), set, b)
    }

    private fun open(key: ByteArray?, set: BackupHub.SetLine, sealed: ByteArray): SealedRecords.Contents? {
        key ?: return null
        try {
            val out = ByteArrayOutputStream(sealed.size)
            val o = try { VaultCrypto.open(key, ByteArrayInputStream(sealed), out, maxChunkBytes = VaultCrypto.CHUNK) } catch (_: VaultCrypto.Damaged) { return null }
            if (TransferMath.hex(o.fileId) != set.sealedId) throw Fail(DAMAGED)
            return SealedRecords.parse(o.meta, out.toByteArray())
        } finally { key.fill(0) }
    }

    /* ---------- 🔒 the private part ---------- */

    /**
     * 🎭 As [privateOf] for a real area with nothing in it and this session's key: the same fetch, and
     * the same answer. A backup from before the session ([MADE] has none of it) was made without a key.
     * [theirs]: another phone's, which this session's key doesn't open. Nothing is opened.
     */
    private fun decoyOf(c: Context, pc: Pc, set: BackupHub.SetLine, theirs: Boolean): Outcome {
        pc.whole(set.sealedId, BackupPlan.MAX_SEALED, DeskEvents.Kind.SEALED) ?: throw Fail(DAMAGED)
        val m = DecoyMemory.get(MADE)[set.setId]
        if (theirs || (m != null && m.gen != decoyGen())) throw Fail(NEEDS_KEY)
        if (m == null || !m.included) return Outcome(false, NOT_IN)
        if (ROOM > free(c)) throw Fail(NO_SPACE)
        return Outcome(true, words(0, 0))
    }

    private fun words(back: Int, here: Int) =
        "Restored the private area: $back ${if (back == 1) "video" else "videos"} back" + (if (here > 0) ", $here already here" else "")

    private fun privateOf(c: Context, pc: Pc, set: BackupHub.SetLine, halt: () -> Boolean): Outcome {
        val sealed = pc.whole(set.sealedId, BackupPlan.MAX_SEALED, DeskEvents.Kind.SEALED) ?: throw Fail(DAMAGED)
        val it = open(VaultKey.get(c), set, sealed)
            ?: return if (open(BackupKeys.bk(c), set, sealed) != null) Outcome(false, NOT_IN) else throw Fail(NEEDS_KEY)
        val text = it.private ?: return Outcome(false, NOT_IN)
        // What is private there is private here before any of its files is.
        Store.batch { Store.restore(text) }
        Store.flush()
        val todo = it.videos.filter { v -> missing(c, v) }
        if (todo.sumOf { v -> v.sent.size } + ROOM > free(c)) throw Fail(NO_SPACE)
        var back = 0; var bad = 0
        progress = 0 to todo.size
        for (v in todo) {
            if (halt()) throw Stopped()
            // Read for each video and zeroed after it.
            val key = VaultKey.get(c) ?: throw Fail(NEEDS_KEY)
            try { bring(c, pc, v, key); back++ } catch (e: Stopped) { throw e } catch (e: Fail) { throw e } catch (_: Exception) { bad++ } finally { key.fill(0) }
            progress = back + bad to todo.size
        }
        Store.flush()
        val words = words(back, here = it.videos.size - todo.size)
        return if (bad == 0) Outcome(true, words) else Outcome(false, "$words, $bad couldn't be restored: their copy on the PC is damaged")
    }

    /** Not on the phone (as its record says where it is), or not all of it; for one kept only on the PC, that its copy there isn't known. */
    private fun missing(c: Context, v: SealedRecords.Video): Boolean {
        val ref = Store.get(v.key)?.ref ?: return true
        if (ref.isStored) return ref.storedId?.let { StoredRepo.index.holds(it) } != true
        return Sources.measure(c, ref)?.first != v.sent.size
    }

    /** Video [v] decrypted into the vault, its record pointed at it. Throws, and leaves nothing, when anything of it is wrong. */
    private fun bring(c: Context, pc: Pc, v: SealedRecords.Video, key: ByteArray) {
        val old = Store.get(v.key)?.ref ?: throw IOException("no record")
        val folder = File(Vault.dir(c), UUID.randomUUID().toString().substring(0, 12))
        try {
            check(folder.mkdirs())
            val part = File(folder, ".part")
            val hasher = Hashing(FileOutputStream(part))
            val opened = hasher.use { out -> Pieces(pc, v.sent, key).use { VaultCrypto.open(key, it, out, maxChunkBytes = VaultCrypto.CHUNK) }.also { out.sync() } }
            if (TransferMath.hex(opened.fileId) != v.sent.id || part.length() != v.sent.size || !TransferMath.sameHex(hasher.sha(), v.sent.sha)) throw IOException("not the video that was sent")
            val name = VideoFiles.safeName(old.name, null)
            val f = File(folder, name)
            check(part.renameTo(f))
            val modified = if (old.modified > 0) old.modified else System.currentTimeMillis()
            f.setLastModified(modified)
            // The vault's own note, written last and in one step: without it the folder counts as nothing.
            val note = JSONObject().put("file", f.name).put("bytes", f.length()).put("name", old.name).put("size", old.size)
                .put("durationMs", old.durationMs).put("width", old.width).put("height", old.height).put("modified", modified)
            val tmp = File(folder, "info.json.tmp").apply { writeText(note.toString()) }
            check(tmp.renameTo(File(folder, "info.json")))
            val now: VideoRef = Vault.entryAt(c, Uri.fromFile(f).toString())?.ref ?: throw IOException("the vault didn't take it")
            Store.batch { Store.relocate(old, now, private = true) }
        } catch (e: Exception) { folder.deleteRecursively(); throw e }
    }

    /** Writes on and keeps the `listHash` of what went. */
    private class Hashing(private val out: FileOutputStream) : OutputStream() {
        private val slices = ArrayList<ByteArray>()
        private val h = TransferMath.SliceHasher { _, b -> slices += b }
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) { h.update(b, off, len); out.write(b, off, len) }
        fun sync() = out.fd.sync()
        override fun close() = out.close()
        fun sha(): String { h.finish(); return if (slices.isEmpty()) TransferMath.listHashHex(listOf(TransferMath.sliceHash(ByteArray(0)))) else TransferMath.listHashHex(slices) }
    }

    /* ---------- bytes from the PC ---------- */

    private class Stopped : IOException("stopped")

    /** The store PC as this reads it: ranges of its files, a few times each when one doesn't come. */
    private class Pc(private val hub: BackupHub, private val d: DeskPairing.Device, private val halt: () -> Boolean) {
        /** The size of the file last read, as the PC said. */
        var total = -1L
            private set

        /** Bytes [from]..[to] of [id], or as many as there are; null when the PC doesn't have it. */
        fun range(id: String, from: Long, to: Long, kind: DeskEvents.Kind): ByteArray? {
            repeat(TRIES) {
                if (halt()) throw Stopped()
                val f = hub.upload.fetch(d, id, from, to, BackupHub.STORE, kind) ?: throw Fail(UNREACHABLE, BackupHub.End.UNREACHABLE)
                val s = f.take(TAKE_MS)
                if (f.failure == "missing") return null
                val b = s?.let { i -> runCatching { i.readBytes() }.getOrNull() }
                // The route let through only what was asked for, or what is left of the file.
                if (b != null && b.size.toLong() == f.length && f.done()) { total = f.total; return b }
                f.giveUp()
            }
            throw Fail(UNREACHABLE, BackupHub.End.UNREACHABLE)
        }

        /** All of file [id], or null when it isn't there or is over [most]. */
        fun whole(id: String, most: Long, kind: DeskEvents.Kind): ByteArray? {
            val out = ByteArrayOutputStream()
            do {
                val b = range(id, out.size().toLong(), out.size() + TransferMath.CHUNK_REQ - 1, kind) ?: return null
                out.write(b)
                if (total > most) return null
            } while (out.size() < total && b.isNotEmpty())
            return out.toByteArray().takeIf { it.size.toLong() == total }
        }
    }

    /** A sealed video put together from its pieces, fetched as it's read, each unmasked with the vault key [key] when its segment went masked. */
    private class Pieces(private val pc: Pc, v: BackupIndex.Sent, private val key: ByteArray) : InputStream() {
        private var mask: ByteArray? = null
        private val pieces = v.pieces.sortedBy { it.fileOffset }
        private var i = 0
        private var at = 0L
        private var buf = ByteArray(0)
        private var pos = 0

        init {
            var end = 0L
            for (p in pieces) { if (p.fileOffset != end) throw IOException("a piece is missing"); end += p.length }
            if (end != v.sealed) throw IOException("a piece is missing")
        }

        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= buf.size) {
                if (i >= pieces.size) return -1
                val p = pieces[i]
                val n = minOf(TransferMath.CHUNK_REQ, p.length - at)
                buf = pc.range(p.segId, p.offset + at, p.offset + at + n - 1, DeskEvents.Kind.SEALED)?.takeIf { it.size.toLong() == n } ?: throw IOException("a segment isn't there")
                if (p.masked) PackMath.mask(mask ?: PackMath.maskKey(key, TransferMath.unhex(p.segId)!!).also { mask = it }, p.offset + at, buf)
                pos = 0; at += n
                if (at == p.length) { i++; at = 0; close() }
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }
        override fun close() { mask?.fill(0); mask = null }
    }

    private const val TRIES = 3
    private const val TAKE_MS = 60_000L

    internal fun resetForTest() { public = null; private = null; progress = null; free = Vault::freeBytes }
}
