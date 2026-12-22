package app.videobrowser.player.backup

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.pcvault.KeyDependents
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException

/**
 * 💾 What of the private area is on the store PC (docs/ROADMAP-5.md §3.4), kept in
 * `noBackupFilesDir/backup/index.bin`, wrapped ([BackupKeys]). Holds no names: a video goes by
 * `HMAC(Dk, VideoRef.key)`.
 *
 * - [files]: each private video's sealed file ([FileRec]: its id, what it was sealed from, and
 *   where its pieces lie). A stretch with no piece yet is a gap, still to be sent.
 * - [segs]: the 256 MiB segments. **Live** ones make up the next chain; the others are there only
 *   because an older backup still kept on the PC needs them.
 * - [open]: the chain being sent (its id lasts across windows). [committed]: the last whole one,
 *   with where every video lay in it: that is what each set's sealed records list, so a set never
 *   points to a segment that isn't checked.
 *
 * A segment is only ever live while the phone can make every byte of it again (to send it once
 * more, or to answer a challenge). So when a video in it is deleted or changed, the whole segment
 * leaves the next chain, and the other videos' pieces that were in it are sent again in a new
 * one, under the same file ids. What was deleted leaves the PC with the backups that knew it.
 *
 * VB Player 4.22.0 sent its segments unmasked ([clear]): the clear headers in them tell someone at
 * the PC how many videos there are. They stay restorable, and are sent again masked under new ids,
 * as many at a time as go in one chain ([lay]), so no video is ever without a whole copy.
 *
 * No I/O but [load] and [save]: the arithmetic is tested on its own. Guarded by itself: hold it
 * for anything that reads or changes more than one thing.
 */
class BackupIndex {
    /** A private video sealed as [id]: [size] plain bytes, last changed at [mod], with [metaLen] bytes of meta, under the vault key [gen]. */
    class FileRec(val id: String, val size: Long, var mod: Long, val metaLen: Int, val gen: String, var pieces: List<PackMath.Piece> = emptyList()) {
        /** Its whole `.vbv` size. */
        val sealed: Long = TransferMath.sealedRange(size, metaLen + TransferMath.TAG).total

        /** The stretches of the sealed file not in any segment: (from, length). */
        fun gaps(): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>()
            var at = 0L
            for (p in pieces.sortedBy { it.fileOffset }) {
                if (p.fileOffset > at) out += at to p.fileOffset - at
                at = maxOf(at, p.fileOffset + p.length)
            }
            if (at < sealed) out += at to sealed - at
            return out
        }
        val missing: Long get() = gaps().sumOf { it.second }
    }

    /** A segment: [at] is when the PC proved it holds it (0: not yet), [checked] when it last did again. */
    class SegRec(val used: Long, val gen: String, var live: Boolean = true, var at: Long = 0, var checked: Long = 0) {
        /** Part of it was a video that's gone, but one in it can't be read now: it stays as it is for that one. */
        var holed = false
    }

    /** A video as the committed chain holds it; [sha] is the `listHash` of its plain bytes. */
    class Sent(val id: String, val size: Long, val sealed: Long, val sha: String, val pieces: List<PackMath.Piece>)
    class Chain(val id: String, val segs: Set<String>)
    class Committed(val chain: Chain, val files: Map<String, Sent>)

    /** The last committed set, as its plan told the PC: a plan for the chain alone names it again. */
    class LastSet(val setId: String, val created: Long, val recordsId: String, val recordsSize: Long, val recordsSha: String, val sealedId: String, val sealedSize: Long)

    /** The PC this is about, by its fingerprint. */
    var pc: String = ""
    val files = LinkedHashMap<String, FileRec>()
    val segs = LinkedHashMap<String, SegRec>()
    var open: Chain? = null
    var committed: Committed? = null
    /** Every committed chain a set kept on the PC may need. */
    val chains = LinkedHashMap<String, Set<String>>()
    /** The committed sets the PC keeps, oldest first, with the chain committed before each ("" for none). */
    val sets = LinkedHashMap<String, String>()
    var lastSet: LastSet? = null
    /** When segments were last checked again in turn. */
    var rolledAt = 0L
    /** File ids and segment ids whose records are no longer needed: deleted before the next window sends anything. */
    val trash = LinkedHashSet<String>()

    /* ---------- what changed ---------- */

    /** Which segments may be sent or checked now: whole, and every video in them in [readable]. */
    @Synchronized
    fun servable(readable: Set<String>): Set<String> {
        val bad = files.filterKeys { it !in readable }.values.flatMapTo(HashSet()) { f -> f.pieces.map { it.segId } }
        return segs.filter { (id, s) -> s.live && !s.holed && id !in bad }.keys.toSet()
    }

    /** The video [h] is gone, or isn't what was sealed: what it was in is sent again without it. */
    @Synchronized
    fun drop(h: String, readable: Set<String>) {
        val f = files.remove(h) ?: return
        trash += f.id
        f.pieces.map { it.segId }.distinct().forEach { breakSeg(it, readable) }
    }

    /**
     * Segment [seg] leaves the next chain, unless a video in it can't be read now (it can't be
     * sent again then) and the PC does have it ([force] false).
     */
    @Synchronized
    fun breakSeg(seg: String, readable: Set<String>, force: Boolean = false) {
        val s = segs[seg] ?: return
        val stuck = !force && s.at > 0 && files.any { (h, f) -> h !in readable && f.pieces.any { it.segId == seg } }
        if (stuck) { s.holed = true; return }
        s.live = false
        for (f in files.values) if (f.pieces.any { it.segId == seg }) f.pieces = f.pieces.filter { it.segId != seg }
    }

    /**
     * The owner gives up every private backup on the PC (its key may be lost): nothing here needs
     * the vault key any more, and the next window tells the PC with an empty chain.
     */
    @Synchronized
    fun giveUp() {
        trash += files.values.map { it.id } + segs.keys
        files.clear(); segs.clear(); chains.clear(); open = null
        sets.keys.forEach { sets[it] = "" }
        committed = committed?.let { Committed(it.chain, emptyMap()) }
    }

    /**
     * No video in it can be found again (it was named with another `Dk`): every one is sent anew.
     * What the kept backups on the PC need stays recorded, with the vault key it was sealed under.
     */
    @Synchronized
    private fun unname() {
        trash += files.values.map { it.id }
        files.clear(); open = null
        segs.values.forEach { it.live = false }
        committed = committed?.let { Committed(it.chain, emptyMap()) }
        prune()
    }

    /** Every file id and segment id in it, [trash] too: whatever may have a hash record or a meta on the phone. */
    @Synchronized
    fun ids(): Set<String> = files.values.mapTo(LinkedHashSet()) { it.id } + committed?.files?.values.orEmpty().map { it.id } +
        segs.keys + chains.values.flatten() + trash

    /**
     * Brings this in line with the private area now: [present] is every private video still there,
     * [readable] those that can be read. One gone, or sealed under another key than [gen], leaves.
     */
    @Synchronized
    fun reconcile(present: Set<String>, readable: Set<String>, gen: String?) {
        files.filter { (h, f) -> h !in present || f.gen != gen }.keys.toList().forEach { drop(it, readable) }
        for ((id, s) in segs) if (s.holed && s.live) breakSeg(id, readable)
        segs.filterValues { !it.live }.keys.forEach { id -> open?.let { if (id in it.segs) open = null } }
        prune()
    }

    /** Did segment [seg] go unmasked (VB Player 4.22.0)? */
    @Synchronized
    fun clear(seg: String): Boolean = files.values.any { f -> f.pieces.any { it.segId == seg && !it.masked } }

    /** Segments that went unmasked and are on the PC: they leave the chain, their videos with new ones, up to [most] bytes with [bytes] others. */
    @Synchronized
    private fun remask(bytes: Long, readable: Set<String>, most: Long): Set<String> {
        val can = servable(readable)
        val old = LinkedHashSet<String>()
        var n = bytes
        for ((id, s) in segs) {
            if (id !in can || s.at == 0L || !clear(id)) continue
            if (n > 0 && n + s.used > most) break
            old += id; n += s.used
        }
        val moving = files.filterValues { f -> f.pieces.any { it.segId in old } }.keys.toSet()
        old.forEach { breakSeg(it, readable) }
        return moving
    }

    /** Live segments under half full whose videos could share: they leave the chain when that makes fewer segments, given [bytes] more to send. */
    @Synchronized
    private fun merge(bytes: Long, readable: Set<String>, segment: Long, most: Long): Set<String> {
        val can = servable(readable)
        val low = ArrayList<Pair<String, Long>>()
        var moved = 0L
        for ((id, s) in segs.entries.filter { it.key in can && it.value.at > 0 && PackMath.needsRepack(it.value.used, segment) }.sortedBy { it.value.used }) {
            if (moved + s.used > most) break
            low += id to s.used; moved += s.used
        }
        fun count(n: Long) = (n + segment - 1) / segment
        if (low.isEmpty() || count(bytes + moved) >= count(bytes) + low.size) return emptySet()
        val ids = low.map { it.first }.toSet()
        val moving = files.filterValues { f -> f.pieces.any { it.segId in ids } }.keys.toSet()
        ids.forEach { breakSeg(it, readable) }
        return moving
    }

    /**
     * The next segments: the gaps of [todo] (hashes of videos in [files], readable) laid end to end
     * in new ones, those of nearly empty segments with them when that saves some, and those of segments that went
     * unmasked, as far as [most] goes. Nothing when all is there.
     */
    @Synchronized
    fun lay(todo: List<String>, readable: Set<String>, gen: String, segment: Long, most: Long, newId: () -> String): Set<String> {
        val low = merge(todo.sumOf { files.getValue(it).missing }, readable, segment, most)
        val moving = low + remask((todo.toSet() + low).sumOf { files.getValue(it).missing }, readable, most)
        class Part(val f: FileRec, val from: Long)
        val parts = LinkedHashMap<String, Part>()
        val items = ArrayList<PackMath.Item>()
        for (h in LinkedHashSet(todo) + moving) {
            val f = files.getValue(h)
            for ((from, n) in f.gaps()) { val id = newId(); parts[id] = Part(f, from); items += PackMath.Item(id, n) }
        }
        if (items.isEmpty()) return emptySet()
        val p = PackMath.pack(items, newId, segment)
        for (s in p.segments) segs[s.segId] = SegRec(s.used, gen)
        for ((id, ps) in p.pieces) {
            val part = parts.getValue(id)
            part.f.pieces = (part.f.pieces + ps.map { it.copy(fileOffset = it.fileOffset + part.from) }).sortedBy { it.fileOffset }
        }
        return p.segments.mapTo(LinkedHashSet()) { it.segId }
    }

    /** The chain to send now: the open one while it still is what's live, else a new one; null when the last committed one says it all. */
    @Synchronized
    fun chain(newId: () -> String): Chain? {
        val live = segs.filterValues { it.live }.keys.toSet()
        open?.let { if (it.segs == live) return it }
        open = if (live == committed?.chain?.segs.orEmpty()) null else Chain(newId(), live)
        return open
    }

    /** Segments of the next chain not yet proved to be on the PC. */
    @Synchronized fun unverified(): Set<String> = segs.filterValues { it.live && it.at == 0L }.keys.toSet()

    @Synchronized fun verified(seg: String, now: Long) { segs[seg]?.let { if (it.at == 0L) it.at = now; it.checked = now } }

    /** The open chain [id] is whole on the PC: it becomes the committed one. False when it isn't the open one, or not all there. */
    @Synchronized
    fun commit(id: String, sha: (FileRec) -> String?): Boolean {
        val o = open ?: return false
        if (o.id != id || o.segs.any { segs[it]?.at == 0L || segs[it] == null }) return false
        val whole = LinkedHashMap<String, Sent>()
        for ((h, f) in files) if (f.pieces.isNotEmpty() && f.gaps().isEmpty()) {
            val s = sha(f) ?: committed?.files?.get(h)?.takeIf { it.id == f.id }?.sha ?: continue
            whole[h] = Sent(f.id, f.size, f.sealed, s, f.pieces)
        }
        committed = Committed(o, whole)
        chains[o.id] = o.segs
        open = null
        prune()
        return true
    }

    /** The public part of [set] is committed; the PC keeps the newest [keep]. */
    @Synchronized
    fun addSet(set: LastSet, keep: Int) {
        lastSet = set
        sets.remove(set.setId)
        sets[set.setId] = committed?.chain?.id.orEmpty()
        while (sets.size > keep.coerceAtLeast(1)) sets.remove(sets.keys.first())
        prune()
    }

    /** The PC's own list of the sets it keeps ([ids]): the others are gone, with what only they needed. */
    @Synchronized
    fun kept(ids: Set<String>) {
        if (sets.keys.retainAll(ids)) prune()
    }

    /** Forgets chains and segments nothing needs any more. */
    @Synchronized
    fun prune() {
        val need = sets.values.toSet() + listOfNotNull(committed?.chain?.id)
        chains.keys.retainAll(need)
        val held = chains.values.flatten().toSet()
        val gone = segs.filter { (id, s) -> !s.live && id !in held }.keys.toList()
        gone.forEach { segs.remove(it) }
        trash += gone
    }

    /** How many sealed bytes of private video are proved to be on the PC, and how many there are in [files]. */
    @Synchronized
    fun sentBytes(): Long = files.values.sumOf { f -> f.pieces.filter { (segs[it.segId]?.at ?: 0) > 0 }.sumOf { it.length } }

    /** Every vault key ([app.videobrowser.player.pcvault.VaultKey.generation]) some segment on the PC needs. */
    @Synchronized fun generations(): Set<String> = segs.values.mapTo(HashSet()) { it.gen }

    /** The pieces of every video, by file id, that lie in segment [seg]. */
    @Synchronized
    fun piecesIn(seg: String): Map<String, List<PackMath.Piece>> =
        files.values.associate { f -> f.id to f.pieces.filter { it.segId == seg } }.filterValues { it.isNotEmpty() }

    /* ---------- on disk ---------- */

    @Synchronized
    fun json(dk: String): JSONObject = JSONObject().put("v", 1).put("dk", dk).put("pc", pc).put("rolled", rolledAt)
        .put("files", JSONObject().apply { files.forEach { (h, f) ->
            put(h, JSONObject().put("id", f.id).put("size", f.size).put("mod", f.mod).put("meta", f.metaLen).put("gen", f.gen).put("p", pieces(f.pieces)))
        } })
        .put("segs", JSONObject().apply { segs.forEach { (id, s) ->
            put(id, JSONObject().put("used", s.used).put("gen", s.gen).put("live", s.live).put("at", s.at).put("chk", s.checked).put("holed", s.holed))
        } })
        .apply { open?.let { put("open", chainJson(it)) } }
        .apply { committed?.let { c -> put("committed", chainJson(c.chain).put("files", JSONObject().apply { c.files.forEach { (h, f) ->
            put(h, JSONObject().put("id", f.id).put("size", f.size).put("sealed", f.sealed).put("sha", f.sha).put("p", pieces(f.pieces)))
        } })) } }
        .put("chains", JSONObject().apply { chains.forEach { (id, s) -> put(id, JSONArray(s.toList())) } })
        .put("sets", JSONArray().apply { sets.forEach { (id, ch) -> put(JSONArray().put(id).put(ch)) } })
        .apply { lastSet?.let { s -> put("last", JSONObject().put("setId", s.setId).put("created", s.created).put("rid", s.recordsId).put("rsize", s.recordsSize)
            .put("rsha", s.recordsSha).put("sid", s.sealedId).put("ssize", s.sealedSize)) } }
        .put("trash", JSONArray(trash.toList()))

    private fun chainJson(c: Chain) = JSONObject().put("id", c.id).put("segs", JSONArray(c.segs.toList()))

    /** The store PC was changed since this was got: what it says holds for nothing now, and is never written. */
    class Dropped : IOException("the store PC was changed")

    /** Is this still the phone's one index ([get])? */
    fun current(): Boolean = synchronized(BackupIndex) { shared === this }

    /** Keeps it: one save at a time, so what is on the disk is never older than what was saved last. Throws [Dropped] when it isn't [current]. */
    fun save(c: Context) = synchronized(BackupIndex) {
        if (shared !== this) throw Dropped()
        write(c)
    }

    /** Hold the companion. */
    private fun write(c: Context) {
        val dk = DerivedKey.id(c) ?: throw IOException("no key to name things with")
        BackupKeys.write(file(c), json(dk).toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun file(c: Context) = File(BackupKeys.dir(c), "index.bin")

        /** Five numbers a piece; 4.22.0 wrote four, for segments it sent unmasked. */
        internal fun pieces(ps: List<PackMath.Piece>) = JSONArray().apply { ps.forEach { put(JSONArray().put(it.segId).put(it.offset).put(it.length).put(it.fileOffset).put(if (it.masked) 1 else 0)) } }
        internal fun pieces(a: JSONArray) = List(a.length()) { i -> a.getJSONArray(i).let { PackMath.Piece(it.getString(0), it.getLong(1), it.getLong(2), it.getLong(3), masked = it.optInt(4) == 1) } }
        private fun strings(a: JSONArray) = List(a.length()) { a.getString(it) }

        fun parse(o: JSONObject): BackupIndex = BackupIndex().apply {
            require(o.getInt("v") == 1)
            pc = o.getString("pc"); rolledAt = o.optLong("rolled")
            o.getJSONObject("files").let { m -> for (h in m.keys()) m.getJSONObject(h).let { f ->
                files[h] = FileRec(f.getString("id"), f.getLong("size"), f.getLong("mod"), f.getInt("meta"), f.getString("gen"), pieces(f.getJSONArray("p")))
            } }
            o.getJSONObject("segs").let { m -> for (id in m.keys()) m.getJSONObject(id).let { s ->
                segs[id] = SegRec(s.getLong("used"), s.getString("gen"), s.getBoolean("live"), s.getLong("at"), s.getLong("chk")).also { it.holed = s.optBoolean("holed") }
            } }
            fun chain(x: JSONObject) = Chain(x.getString("id"), strings(x.getJSONArray("segs")).toSet())
            open = o.optJSONObject("open")?.let(::chain)
            committed = o.optJSONObject("committed")?.let { x ->
                val m = x.getJSONObject("files"); val fs = LinkedHashMap<String, Sent>()
                for (h in m.keys()) m.getJSONObject(h).let { f -> fs[h] = Sent(f.getString("id"), f.getLong("size"), f.getLong("sealed"), f.getString("sha"), pieces(f.getJSONArray("p"))) }
                Committed(chain(x), fs)
            }
            o.getJSONObject("chains").let { m -> for (id in m.keys()) chains[id] = strings(m.getJSONArray(id)).toSet() }
            o.getJSONArray("sets").let { a -> for (i in 0 until a.length()) a.getJSONArray(i).let { sets[it.getString(0)] = it.getString(1) } }
            lastSet = o.optJSONObject("last")?.let { LastSet(it.getString("setId"), it.getLong("created"), it.getString("rid"), it.getLong("rsize"), it.getString("rsha"), it.getString("sid"), it.getLong("ssize")) }
            trash += strings(o.getJSONArray("trash"))
        }

        private var shared: BackupIndex? = null

        /** There when an index was lost: older private backups may be on the PC, and nothing says which key they need. */
        private fun lost(c: Context) = File(BackupKeys.dir(c), "index.lost")
        /** Since when (its time) the index can't be unlocked. */
        private fun shut(c: Context) = File(BackupKeys.dir(c), "index.shut")
        /** An index that can't be unlocked for this long is taken for lost. */
        internal const val SHUT_MS = 3L * 24 * 60 * 60_000
        private const val NO_CHAIN = "lost"

        /**
         * The phone's one index, for the PC [fp]. For another PC than before it is an empty one
         * that still lists the old one's ids as [trash]. With another `Dk`, or a file that is lost
         * for good, the next chain starts over. Throws when the file can't be unlocked just now:
         * nothing may go on as if there were none.
         */
        @Synchronized
        fun get(c: Context, fp: String): BackupIndex {
            shared?.let { if (it.pc == fp) return it }
            val old = shared ?: load(c)
            val i = if (old.pc == fp || old.pc.isEmpty()) old else BackupIndex().also { it.trash += old.ids() }
            i.pc = fp
            shared = i
            return i
        }

        /** The index on the disk, or an empty one with no [pc] when there is none. */
        private fun load(c: Context): BackupIndex {
            val f = file(c)
            if (!f.isFile) return fresh(c)
            val dk = DerivedKey.id(c) ?: throw IOException("no key to name things with")
            val plain = try { unlock(f) } catch (e: Exception) {
                if (!forGood(c, e)) throw IOException("the index can't be read now", e)
                return startOver(c)
            }
            shut(c).delete()
            val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)).let { it.getString("dk") to parse(it) } }.getOrNull() ?: return startOver(c)
            return o.second.also { if (o.first != dk) it.unname() }
        }

        /** Tried twice: the Keystore fails now and then. */
        private fun unlock(f: File): ByteArray = runCatching { BackupKeys.open(f) }.getOrElse { BackupKeys.open(f) }

        /** Will the file never open again? Its key is another one now, or it has failed for [SHUT_MS]. */
        private fun forGood(c: Context, e: Exception): Boolean {
            if (generateSequence<Throwable>(e) { it.cause }.take(8).any { it is AEADBadTagException || it is KeyPermanentlyInvalidatedException }) return true
            val s = shut(c)
            if (!s.exists()) { runCatching { s.parentFile?.mkdirs(); s.createNewFile() }; return false }
            return System.currentTimeMillis() - s.lastModified() >= SHUT_MS
        }

        private fun startOver(c: Context): BackupIndex {
            check(file(c).renameTo(lost(c))) { "couldn't set the index aside" }
            shut(c).delete()
            File(BackupKeys.dir(c), "meta").deleteRecursively()
            return fresh(c)
        }

        /** After a lost one, the PC may still have a chain: any other, an empty one too, is news to it. */
        private fun fresh(c: Context) = BackupIndex().also { if (lost(c).exists()) it.committed = Committed(Chain(NO_CHAIN, setOf(NO_CHAIN)), emptyMap()) }

        /**
         * The sets the PC keeps ([ids]), as it says: the others are gone ([kept]). Once only sets made
         * since an index was lost are there, nothing needs a key that isn't known.
         */
        fun kept(c: Context, i: BackupIndex, ids: Set<String>) {
            i.kept(ids)
            synchronized(this) { if (shared === i && synchronized(i) { i.sets.keys.containsAll(ids) }) lost(c).delete() }
        }

        /** [giveUp], now and on the disk, whichever PC it is about, and whether or not it can be read. */
        @Synchronized
        fun giveUp(c: Context) {
            val i = shared ?: runCatching { load(c) }.getOrElse { startOver(c) }
            shared = i.also { it.giveUp() }
            i.write(c)
            lost(c).delete()
        }

        /** The store PC changed: nothing recorded holds for the new one. Only the old ids stay, to delete their hash records by ([trash]). */
        @Synchronized
        fun forget(c: Context) {
            val ids = (shared ?: runCatching { load(c) }.getOrNull())?.ids().orEmpty()
            shared = null
            lost(c).delete(); shut(c).delete()
            File(BackupKeys.dir(c), "meta").deleteRecursively()
            if (ids.isEmpty() || runCatching { BackupIndex().also { it.trash += ids }.write(c) }.isFailure) file(c).delete()
        }

        /** A session with [old] ended after the store PC was changed: what it recorded since goes the same way. */
        @Synchronized
        fun leave(c: Context, old: BackupIndex) {
            if (shared === old) return
            runCatching {
                val i = shared ?: load(c)
                synchronized(i) { i.trash += old.ids() - (i.ids() - i.trash) }
                i.write(c)
            }
        }

        /** 🔑 The private chains on the PC keep the vault key in place (§16, decision 2). Registered as the app starts. */
        val keyDependents = object : KeyDependents.Source {
            override val what = KeyDependents.What.BACKUPS
            override fun generations(context: Context): Set<String> {
                val i = synchronized(BackupIndex) {
                    if (lost(context).exists()) throw IOException("an earlier index is lost")
                    shared ?: run {
                        val f = file(context)
                        if (!f.isFile) return emptySet()
                        parse(JSONObject(String(BackupKeys.read(f) ?: throw IOException("the index can't be read"), Charsets.UTF_8)))
                    }
                }
                return i.generations()
            }
        }

        @Synchronized internal fun resetForTest() { shared = null }
    }
}
