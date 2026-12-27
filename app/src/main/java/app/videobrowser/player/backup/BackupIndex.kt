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
 * **A copy the PC has committed is never let go before another has taken its place.** A segment is
 * live while anything needs it: where a video is laid now, or where the committed chain has it. So
 * when a video must be sent again (another in its segment was deleted, it is masked now, its old id
 * can't be used), the old segment stays in every chain until one with the new copy whole is
 * committed, however long that takes and whether or not the video can be read meanwhile. The one
 * exception is a changed vault key: copies under the old one leave the committed chain at once, and
 * only the sets from before still have them.
 *
 * The phone must be able to make every byte of a segment again to send it once more or to answer a
 * challenge. One it can't ([SegRec.holed]) is only named in the plan, and the videos in it move to
 * new ones, under the same file ids. What was deleted leaves the PC with the backups that knew it.
 *
 * VB Player 4.22.0 sent its segments unmasked ([clear]): the clear headers in them tell someone at
 * the PC how many videos there are. They stay restorable, and their videos move as well. New videos
 * go first, in a chain of their own; the moves ([chores]) come when nothing else is to be sent.
 *
 * A segment whose copy on the PC failed a check ([SegRec.bad]) stays too, as most of it may be good, but
 * its videos don't count as backed up: they are sent again right after the new ones, before any move.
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
        /** The phone can't make all of it again (a video in it is gone, changed, or moves to another): it stays as it is until nothing needs it. */
        var holed = false
        /** The PC's copy failed a check: it's no backup of what is in it. (No index before this one says so.) */
        var bad = false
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

    /** The committed copy of video [h], when it is of the file it is sealed as now. */
    private fun copy(h: String): Sent? = committed?.files?.get(h)?.takeIf { it.id == files[h]?.id }

    /** The committed copy of video [h] lies in a segment that failed a check. */
    @Synchronized
    fun damaged(h: String): Boolean = committed?.files?.get(h)?.pieces.orEmpty().any { segs[it.segId]?.bad == true }

    /** The PC has video [h] as it is sealed now, and as far as is known it is good. */
    @Synchronized
    fun copied(h: String): Boolean = copy(h) != null && !damaged(h)

    /** What was sealed as video [h] can't be any more: it's sent again whole, under another id. Its committed copy stays until then. */
    @Synchronized
    fun drop(h: String) {
        val f = files.remove(h) ?: return
        trash += f.id
        f.pieces.map { it.segId }.distinct().filter { segs[it]?.at == 0L }.forEach(::unsend)
        settle()
    }

    /** Segment [seg], not on the PC yet, won't be sent. What the committed chain has of its videos counts again; the rest is a gap. */
    @Synchronized
    fun unsend(seg: String) {
        if (segs[seg]?.at != 0L) return
        for ((h, f) in files) if (f.pieces.any { it.segId == seg }) { f.pieces = f.pieces.filter { it.segId != seg }; patch(h, f) }
        settle()
    }

    /** The PC doesn't have segment [seg] any more, and the phone can't make it again: there is no copy to keep. */
    @Synchronized
    fun lost(seg: String) {
        committed = committed?.let { c -> Committed(c.chain, c.files.filterValues { s -> s.pieces.none { it.segId == seg } }) }
        for (f in files.values) f.pieces = f.pieces.filter { it.segId != seg }
        settle()
    }

    /** The PC's copy of segment [seg] failed a check: what is in it is to be sent again, and isn't backed up until it is. */
    @Synchronized
    fun failed(seg: String) {
        val s = segs[seg] ?: return
        if (s.at == 0L) return unsend(seg)
        s.bad = true
        for (f in files.values) f.pieces = f.pieces.filter { it.segId != seg }
        settle()
    }

    /** Segment [seg] can't be made again: its videos move to a new one. */
    @Synchronized
    fun doubt(seg: String) {
        val s = segs[seg] ?: return
        if (s.at == 0L) unsend(seg) else s.holed = true
    }

    /** Fills the gaps of [f] with what the committed chain has of it, as far as that is good. */
    private fun patch(h: String, f: FileRec) {
        val old = copy(h) ?: return
        val back = f.gaps().flatMap { (from, n) -> old.pieces.mapNotNull { p ->
            val a = maxOf(from, p.fileOffset); val b = minOf(from + n, p.fileOffset + p.length)
            if (a < b && segs[p.segId]?.let { it.at > 0 && !it.bad } == true) p.copy(offset = p.offset + a - p.fileOffset, length = b - a, fileOffset = a) else null
        } }
        f.pieces = (f.pieces + back).sortedBy { it.fileOffset }
    }

    /** Puts right which segments are live, and which can't be made again. */
    private fun settle() {
        val laid = HashMap<String, Long>()
        for (f in files.values) for (p in f.pieces) laid.merge(p.segId, p.length, Long::plus)
        val old = committed?.files?.values.orEmpty().flatMapTo(HashSet()) { f -> f.pieces.map { it.segId } }
        for ((id, s) in segs) {
            s.live = id in laid || id in old
            if (s.at > 0 && laid[id] != s.used) s.holed = true
        }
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
     * [gen] the key now. One gone, or sealed under another key, leaves, its copy too.
     */
    @Synchronized
    fun reconcile(present: Set<String>, gen: String?) {
        val gone = files.filter { (h, f) -> h !in present || f.gen != gen }.keys.toSet()
        committed = committed?.let { c -> Committed(c.chain, c.files.filter { (h, s) -> h in present && h !in gone && s.pieces.all { segs[it.segId]?.gen == gen } }) }
        gone.forEach(::drop)
        // Gaps with a copy on the PC: 4.22.0 left some.
        for ((h, f) in files) if (f.missing > 0) patch(h, f)
        settle()
        open?.let { o -> if (o.segs.any { segs[it]?.live != true }) open = null }
        prune()
    }

    /** Did segment [seg] go unmasked (VB Player 4.22.0)? */
    @Synchronized
    fun clear(seg: String): Boolean =
        (files.values.map { it.pieces } + committed?.files?.values.orEmpty().map { it.pieces }).any { ps -> ps.any { it.segId == seg && !it.masked } }

    /** Unsent segments with nothing in them the PC doesn't have: moves, which wait for whatever else there is. */
    @Synchronized
    fun chores(): Set<String> {
        val first = files.filterKeys { !copied(it) }.values.flatMapTo(HashSet()) { f -> f.pieces.map { it.segId } }
        return unverified() - first
    }

    /** Unsent segments that wait for a video the PC has no copy of: [chores], and those that take the place of damaged copies. */
    @Synchronized
    fun second(): Set<String> {
        val first = files.filterKeys { copy(it) == null }.values.flatMapTo(HashSet()) { f -> f.pieces.map { it.segId } }
        return unverified() - first
    }

    /** There is a copy of video [h] as it is sealed now, good or not. */
    @Synchronized
    fun listed(h: String): Boolean = copy(h) != null

    /**
     * Takes videos out of segments they should leave, up to [most] bytes, for [lay] to lay them in
     * new ones: those that can't be made again, those under half full when sharing makes fewer, and those that
     * went unmasked. Only from the committed chain, which keeps every one until its new copy is committed.
     * In the order of those segments, so on a nearly full PC the first new one to land already empties one.
     */
    private fun move(readable: Set<String>, segment: Long, most: Long): List<Part> {
        val c = committed ?: return emptyList()
        val stay = files.filterKeys { it !in readable || !copied(it) }.values.flatMapTo(HashSet()) { f -> f.pieces.map { it.segId } }
        val laid = LinkedHashMap<String, Long>()
        for (f in files.values) for (p in f.pieces) laid.merge(p.segId, p.length, Long::plus)
        val can = segs.filter { (id, s) -> s.live && s.at > 0 && id in c.chain.segs && id in laid && id !in stay }
        val pick = LinkedHashSet<String>()
        var n = 0L
        fun take(id: String) { val b = laid.getValue(id); if (n == 0L || n + b <= most) { pick += id; n += b } }
        can.filterValues { it.holed }.keys.forEach(::take)
        val low = ArrayList<String>()
        var more = 0L
        for ((id, s) in can.entries.filter { !it.value.holed && PackMath.needsRepack(it.value.used, segment) }.sortedBy { it.value.used }) {
            if (n + more + s.used > most) break
            low += id; more += s.used
        }
        fun count(x: Long) = (x + segment - 1) / segment
        if (low.isNotEmpty() && count(n + more) < count(n) + low.size) { pick += low; n += more }
        can.keys.filter { it !in pick && clear(it) }.forEach(::take)
        val from = files.values.flatMap { f -> f.pieces.map { f to it } }.groupBy { it.second.segId }
        val out = pick.flatMap { id -> from.getValue(id).sortedBy { it.second.offset }.map { (f, p) -> Part(f, p.fileOffset, p.length) } }
        for (f in files.values) f.pieces = f.pieces.filter { it.segId !in pick }
        return out
    }

    /** [length] bytes of a sealed file from [from], to be laid. */
    private class Part(val f: FileRec, val from: Long, val length: Long)

    /**
     * The next segments: the gaps of [todo] (hashes of videos in [files], readable) laid end to end
     * in new ones. With nothing to do, videos that should be elsewhere are ([move]), as far as [most] goes.
     */
    @Synchronized
    fun lay(todo: List<String>, readable: Set<String>, gen: String, segment: Long, most: Long, newId: () -> String): Set<String> {
        val parts = LinkedHashMap<String, Part>()
        val items = ArrayList<PackMath.Item>()
        val all = if (todo.isEmpty()) move(readable, segment, most) else todo.distinct().map(files::getValue).flatMap { f -> f.gaps().map { (from, n) -> Part(f, from, n) } }
        for (part in all) { val id = newId(); parts[id] = part; items += PackMath.Item(id, part.length) }
        if (items.isEmpty()) return emptySet()
        val p = PackMath.pack(items, newId, segment)
        for (s in p.segments) segs[s.segId] = SegRec(s.used, gen)
        for ((id, ps) in p.pieces) {
            val part = parts.getValue(id)
            part.f.pieces = (part.f.pieces + ps.map { it.copy(fileOffset = it.fileOffset + part.from) }).sortedBy { it.fileOffset }
        }
        settle()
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
            if (f.pieces.any { it.segId !in o.segs }) continue
            val s = sha(f) ?: copy(h)?.sha ?: continue
            whole[h] = Sent(f.id, f.size, f.sealed, s, f.pieces)
        }
        // One whose new copy isn't whole yet keeps the old one, which is in this chain too.
        committed?.files?.forEach { (h, s) -> if (h !in whole && s.pieces.all { it.segId in o.segs }) whole[h] = s }
        committed = Committed(o, whole)
        chains[o.id] = o.segs
        open = null
        settle()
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

    /** How many sealed bytes of private video are proved to be on the PC, without the videos in [but]. */
    @Synchronized
    fun sentBytes(but: Set<String> = emptySet()): Long = files.entries.filter { it.key !in but }.sumOf { (h, f) -> if (copied(h)) f.sealed else f.pieces.filter { (segs[it.segId]?.at ?: 0) > 0 }.sumOf { it.length } }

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
            put(id, JSONObject().put("used", s.used).put("gen", s.gen).put("live", s.live).put("at", s.at).put("chk", s.checked).put("holed", s.holed).put("bad", s.bad))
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
                segs[id] = SegRec(s.getLong("used"), s.getString("gen"), s.getBoolean("live"), s.getLong("at"), s.getLong("chk")).also { it.holed = s.optBoolean("holed"); it.bad = s.optBoolean("bad") }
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
