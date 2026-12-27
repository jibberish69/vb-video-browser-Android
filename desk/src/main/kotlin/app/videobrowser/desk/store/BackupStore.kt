package app.videobrowser.desk.store

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.desk.Sealer
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.FileTime
import java.security.SecureRandom

/** What the phone asked to have backed up (`GET /v1/backup/plan`, ROADMAP-5 §3.3), checked. */
class BackupPlan(
    val setId: String,
    val created: Long,
    val keep: Int,
    val recordsId: String,
    val recordsSize: Long,
    val recordsSha: String,
    val sealedId: String,
    val sealedSize: Long,
    val chain: Chain?,
    /** The phone masks what it sends. VB Player 4.22.0 didn't, and doesn't say. */
    val masks: Boolean = false,
) {
    /** [masked]: nothing in it shows without the phone's key; else it has clear headers. */
    class Segment(val segId: String, val reuse: Boolean, val masked: Boolean = false)
    class Chain(val chainId: String, val segments: List<Segment>)

    companion object {
        /** The public records file is at most 32 MiB (§3.3). */
        const val MAX_RECORDS = 32L shl 20
        /** "Keep the last 3 / 7 / 14 / 30 backups" (§3.1). */
        const val MAX_KEEP = 30
        const val MAX_SEALED = 1L shl 30
        private val ID = Regex("^[A-Za-z0-9_-]{8,64}$")

        /** A set's or chain's id: `b64u`, safe as a file name and in a path. */
        fun validId(s: String): Boolean = ID.matches(s)

        /** The plan in [o], or null when anything in it isn't as §3.3 says. */
        fun parse(o: JsonObject): BackupPlan? {
            val setId = o.str("setId")
            val r = o.obj("records") ?: return null
            val s = o.obj("sealedRecords") ?: return null
            if (!validId(setId) || !TransferMath.validId(r.str("fileId")) || !TransferMath.validId(s.str("fileId"))) return null
            if (r.long("size", -1) !in 1..MAX_RECORDS || s.long("size", -1) !in 1..MAX_SEALED) return null
            val chain = o.obj("chain")?.let { c ->
                val segs = c.arr("segments").map { e ->
                    val x = e as? JsonObject ?: return null
                    if (!TransferMath.validId(x.str("segId"))) return null
                    Segment(x.str("segId"), x.bool("reuse"), x.bool("masked"))
                }
                if (!validId(c.str("chainId")) || segs.map { it.segId }.toSet().size != segs.size) return null
                Chain(c.str("chainId"), segs)
            }
            return BackupPlan(
                setId, o.long("created"), o.int("keep", BackupStore.KEEP).coerceIn(1, MAX_KEEP),
                r.str("fileId"), r.long("size"), r.str("sha256"), s.str("fileId"), s.long("size"), chain, o.bool("masks"),
            )
        }
    }
}

/**
 * 💾 One phone's backups on this PC (ROADMAP-5 §3.4), in [blob]'s folder:
 *
 * - `backup/records/latest.json`: the newest public records, the only plain file; replaced at each
 *   commit, never kept in versions. (While a set is being fetched its records wait beside it as
 *   `next-<id>.json`, and go when that set is dropped.)
 * - `backup/sealed/<fileId>.vbv`: each set's sealed records.
 * - `backup/seg/<segId>.seg`: 256 MiB segments, the phone's and **filler**.
 * - `backup/sets/set-<setId>.json` (an id may start with `-`): what a committed set is (its dates, hash and ids; nothing about
 *   private things, not even whether there are any).
 * - `backup/index.bin`: the chains (which segments each lists), which chain each set needs, and
 *   which segments are filler. Sealed for this Windows user, always there from the first plan
 *   and of a rounded size, because a plain chain file would say what the filler is there to hide.
 *   Whoever uses this Windows account can open it, and so tell filler from the phone's segments:
 *   filler hides the total from others with this disk, not from them.
 *
 * **Filler (§3.5, the owner's decision):** from the first plan on there are always
 * [fillerSegments] segments (20 GiB) here. What the phone hasn't sent is made on this PC: AES-CTR
 * under a random key that is thrown away. A segment of the phone's is masked as a whole
 * ([PackMath.mask]), so without the phone's key both are just random bytes. VB Player 4.22.0 didn't
 * mask, and its segments show clear headers: in a folder that ever had such a phone, some or all of the
 * filler has made-up ones ([headed]). Each segment from the phone takes the place of one of filler
 * that looks like it, and one that goes is replaced, so the folder's size and look are the same
 * until private video passes 20 GiB. Every segment has the same fixed file times, so those don't tell them apart.
 *
 * **Retention** ([gc]): the newest `keep` sets, the chains they need, the last committed chain,
 * and whatever isn't committed yet for up to [REAP_MS]; then only the segments those list. A
 * chain whose commit was sent but never answered counts as committed (the phone may rely on it).
 * An index that can't be read never leads to a deletion: see [orphans]. `offload/` is never touched.
 *
 * Nothing here is logged. Safe to call from several threads.
 */
class BackupStore(
    val blob: BlobStore,
    private val sealer: Sealer,
    private val now: () -> Long = System::currentTimeMillis,
    /** A segment's size and how many are always here (smaller in tests). */
    val segment: Long = PackMath.SEGMENT,
    val fillerSegments: Int = FILLER_SEGMENTS,
    private val random: SecureRandom = SecureRandom(),
) : Closeable {
    /** A committed set. [n] orders them (the last committed is the highest). [sha256] is the hash as the phone gave it. */
    data class BackupSet(
        val setId: String, val created: Long, val keep: Int, val n: Long, val stored: Long,
        val recordsId: String, val recordsSize: Long, val sha256: String, val sealedId: String,
    )

    private enum class State { OPEN, ASKED, DONE }
    private class Chain(val id: String, var segs: List<String>, var touched: Long, var state: State)
    private class OpenSet(val set: BackupSet, val at: Long, val chains: MutableSet<String>, var asked: Boolean)

    private val chains = LinkedHashMap<String, Chain>()
    private var lastChain: String? = null
    private val openSets = LinkedHashMap<String, OpenSet>()
    private val setChains = HashMap<String, Set<String>>()
    private val filler = LinkedHashSet<String>()
    /** Those of [filler] with made-up clear headers, like the ones segments from 4.22.0 show. */
    private val headFiller = HashSet<String>()
    /** Segments the phone said it masked. */
    private val masked = HashSet<String>()
    /** The phone's last plan said it masks (from VB Player 4.22.0 none does). */
    private var masks = false
    /**
     * Clear headers may have been here once: a phone that didn't mask sent backups, or VB Desk 1.2.0
     * made the filler, or that isn't known. It never goes back, as some segments may keep theirs for good.
     */
    private var mixed = false
    /** Segments that were here when the index was found lost: kept until no set from before is left ([orphanSets]). */
    private val orphans = HashSet<String>()
    private val orphanSets = HashSet<String>()
    /** A move into this folder isn't finished: nothing is deleted meanwhile. */
    private var hold = false
    private var closed = false

    /** The first plan came: from then on the filler is kept up. */
    @get:Synchronized val setUp: Boolean get() = Files.isRegularFile(indexFile())

    init {
        if (Files.isDirectory(blob.path(DIR))) recover()
    }

    /* ---------- reading ---------- */

    /** The committed sets, the newest (last committed) first. */
    @Synchronized fun sets(): List<BackupSet> = readSets().first

    /** Where the file the phone calls [id] is, or null: a segment, a sealed records file, or the newest plain records. */
    @Synchronized fun locate(id: String): String? {
        if (!TransferMath.validId(id)) return null
        for (rel in listOf(seg(id), sealed(id), next(id))) if (blob.exists(rel)) return rel
        return LATEST.takeIf { sets().firstOrNull()?.recordsId == id && blob.exists(it) }
    }

    /** The newest set's plain records are here (not so once the owner deleted the set they came with). */
    @Synchronized fun hasLatest(): Boolean = blob.exists(LATEST)

    @Synchronized fun committed(setId: String): Boolean = Files.isRegularFile(blob.path(desc(setId)))

    fun hasSegment(segId: String): Boolean = blob.size(seg(segId)) == segment

    /* ---------- a window ---------- */

    /**
     * The phone's plan is taken up: written down before anything is fetched, so nothing fetched is
     * ever unaccounted for. An earlier set that never got as far as its commit goes (the phone
     * made a new plan, §3.6), with its plain records.
     */
    @Synchronized fun begin(plan: BackupPlan) {
        Files.createDirectories(blob.path(DIR))
        val t = now()
        masks = plan.masks
        if (!masks || plan.chain?.segments.orEmpty().any { !it.masked }) mixed = true
        for (o in openSets.values.toList()) if (!o.asked && o.set.setId != plan.setId) dropOpen(o, plan)
        if (!committed(plan.setId)) {
            // Its sealed records list pieces of the chain the phone committed last: the last one
            // here, or one whose commit was never answered.
            val refs = listOfNotNull(lastChain) + chains.values.filter { it.state == State.ASKED }.map { it.id }
            val was = openSets[plan.setId]
            openSets[plan.setId] = OpenSet(
                BackupSet(plan.setId, plan.created, plan.keep, 0, 0, plan.recordsId, plan.recordsSize, plan.recordsSha, plan.sealedId),
                was?.at ?: t, (was?.chains.orEmpty() + refs).toMutableSet(), was?.asked ?: false,
            )
        }
        plan.chain?.let { c ->
            val ids = c.segments.map { it.segId }
            val was = chains[c.chainId]
            if (was == null) chains[c.chainId] = Chain(c.chainId, ids, t, State.OPEN)
            else {
                // A committed (or perhaps committed) chain never loses a segment.
                was.segs = if (was.state == State.OPEN) ids else (was.segs + ids).distinct()
                was.touched = t
            }
            filler -= ids.toSet()
            masked += c.segments.filter { it.masked }.map { it.segId }
        }
        save()
    }

    /** A commit of this set's public part, or of a chain, is about to be sent ([asked]), or was refused. */
    @Synchronized fun askedPublic(setId: String, asked: Boolean) { openSets[setId]?.let { if (it.asked != asked) { it.asked = asked; save() } } }
    @Synchronized fun askedPrivate(chainId: String, asked: Boolean) {
        val c = chains[chainId] ?: return
        if (c.state == State.DONE) return
        val to = if (asked) State.ASKED else State.OPEN
        if (c.state != to) { c.state = to; save() }
    }

    /** Sets whose commit was sent and never answered: asked again in the next window. */
    @Synchronized fun unanswered(): List<String> = openSets.values.filter { it.asked }.map { it.set.setId }

    /** The phone committed the set's public part: `latest.json` is replaced, the set is written down, old ones go. */
    @Synchronized fun commitPublic(setId: String, keep: Int? = null) {
        val o = openSets[setId] ?: return
        val records = blob.hashOf(next(o.set.recordsId))
        val s = o.set.copy(
            n = (sets().maxOfOrNull { it.n } ?: 0) + 1, stored = now(), keep = keep ?: o.set.keep,
            recordsSize = records.size, sha256 = o.set.sha256.ifEmpty { records.sha256 },
        )
        // Which chains it needs is on disk before the set is, and the set before its plain
        // records take over (a crash in between: [recover] finishes it).
        setChains[setId] = o.chains.toSet()
        save()
        writeSet(s)
        promote(s.recordsId)
        openSets -= setId
        gc(s.keep)
    }

    /** The phone committed the chain. */
    @Synchronized fun commitPrivate(chainId: String) {
        val c = chains[chainId] ?: return
        c.state = State.DONE
        lastChain = chainId
        gc()
    }

    /** A segment from the phone is in place: the fixed times, and one of filler goes for it. */
    @Synchronized fun landed(segId: String) {
        plainTimes(seg(segId))
        if (filler.remove(segId)) save()
        trimFiller()
    }

    /** A file the phone says isn't what it sent goes, to be fetched again; only one of the plan at hand. */
    @Synchronized fun bad(id: String) {
        for (rel in listOf(seg(id), sealed(id), next(id))) blob.delete(rel)
    }

    /* ---------- retention ---------- */

    /** 🗑 The owner deletes a set. The newest takes the plain records with it. */
    @Synchronized fun delete(setId: String) {
        val all = sets()
        val s = all.firstOrNull { it.setId == setId } ?: return
        if (all.first().setId == setId) blob.delete(LATEST)
        blob.delete(desc(setId))
        gc()
    }

    /**
     * Deletes what isn't kept: sets past the newest [keep] (all of them stay with null), sets and
     * chains not committed for [REAP_MS], chains nothing needs, then the files nothing lists.
     */
    @Synchronized fun gc(keep: Int? = null) {
        if (hold) { save(); return }
        val (all, broken) = readSets()
        // A set that can't be read may need anything: nothing is deleted until it's gone.
        if (broken) { save(); return }
        val kept = if (keep == null) all else all.take(keep.coerceAtLeast(1))
        for (s in all.drop(kept.size)) blob.delete(desc(s.setId))
        val t = now()
        for (o in openSets.values.toList()) if (t - o.at >= REAP_MS) dropOpen(o)
        val ids = kept.map { it.setId }.toSet()
        setChains.keys.retainAll(ids)
        orphanSets.retainAll(ids)
        if (orphanSets.isEmpty() && lastChain != null) orphans.clear()
        val needed = setChains.values.flatten().toSet() + openSets.values.flatMap { it.chains } + listOfNotNull(lastChain)
        val lastAt = lastChain?.let { chains.keys.indexOf(it) } ?: -1
        val order = chains.keys.toList()
        chains.values.removeIf { c ->
            when {
                c.id in needed -> false
                c.state == State.OPEN -> t - c.touched >= REAP_MS
                // Never answered: kept until a later chain is committed.
                c.state == State.ASKED -> order.indexOf(c.id) < lastAt
                else -> true
            }
        }
        // Written down first: a file still listed is never one already deleted by a crash here.
        save()
        val sealedKept = (kept + openSets.values.map { it.set }).map { "${it.sealedId}.vbv" }.toSet()
        for (n in names(SEALED)) if (n.removeSuffix(BlobStore.PART) !in sealedKept) Files.deleteIfExists(blob.path(SEALED).resolve(n))
        val segsKept = (chains.values.flatMap { it.segs } + filler + orphans).map { "$it.seg" }.toSet()
        for (n in names(SEG)) if (n.removeSuffix(BlobStore.PART) !in segsKept) Files.deleteIfExists(blob.path(SEG).resolve(n))
        trimFiller()
    }

    /* ---------- filler ---------- */

    private fun segments(): Set<String> = names(SEG).filter { it.endsWith(".seg") }.map { it.removeSuffix(".seg") }.toSet()

    /** Segments here from the phone that may show clear headers: every one it didn't say it masked. */
    private fun clear(have: Set<String>): Set<String> = have.filterTo(HashSet()) { it !in filler && it !in masked }

    /**
     * How many segments are to show clear headers. All, with a phone that doesn't mask: its own
     * would stand out among others. None where there never were any. Else half, for good: a video
     * that can't be read, or is only on this PC, keeps its unmasked segment, so if the others ever went
     * the rest would give it away. Half is always right for either kind of the phone's
     * segments up to half of all, however fast it masks the old ones, and as it is the same for
     * everybody it says nothing.
     */
    private fun headed(): Int = if (!masks) fillerSegments else if (mixed) fillerSegments / 2 else 0

    /** By how many too many (or, below 0, too few) segments of [have] show headers now. */
    private fun headsOver(have: Set<String>): Int = clear(have).size + headFiller.count { it in filler && it in have } - headed()

    /** How many of [have] show headers, as this knows. */
    @Synchronized internal fun headsForTest(have: Set<String>): Int = clear(have).size + headFiller.count { it in filler && it in have }

    /** The one of filler in [have] that goes first: of the look there is too much of. */
    private fun spare(have: Set<String>): String? {
        val here = filler.filter { it in have }
        val heads = headsOver(have) > 0
        return here.firstOrNull { (it in headFiller) == heads } ?: here.firstOrNull()
    }

    /** How many segments of filler are to be made (0 before backups are set up): those missing, and those to be replaced by some that look otherwise. */
    @Synchronized fun fillerMissing(): Int {
        if (!setUp || closed) return 0
        val have = segments()
        val missing = (fillerSegments - have.size).coerceAtLeast(0)
        val heads = headFiller.count { it in filler && it in have }
        val over = headsOver(have)
        return missing + if (over >= 0) minOf(over, heads) else (minOf(-over, fillerSegments) - missing).coerceIn(0, filler.count { it in have } - heads)
    }

    /** Over the fixed amount: filler goes, never anything else. */
    @Synchronized fun trimFiller() {
        val have = segments()
        var over = have.size - fillerSegments
        var changed = false
        for (id in filler.toList()) {
            if (id !in have && !beingMade.contains(id)) { filler -= id; changed = true }
        }
        val left = have.toMutableSet()
        while (over-- > 0) { val id = spare(left) ?: break; blob.delete(seg(id)); filler -= id; left -= id; changed = true }
        if (changed) save()
    }

    /** The disk can't take a segment from the phone: one of filler makes room first. False when there's none. */
    @Synchronized fun giveUpFiller(): Boolean {
        val id = spare(segments()) ?: return false
        blob.delete(seg(id)); filler -= id; save()
        return true
    }

    private val beingMade = HashSet<String>()

    /**
     * Makes one segment of filler if one is missing; true while more are. [BlobStore.Full] when the
     * disk can't take it. [go] is asked as it's written: false leaves it unmade.
     */
    fun makeFiller(go: () -> Boolean = { true }): Boolean {
        if (fillerMissing() == 0) return false
        val id = TransferMath.hex(ByteArray(16).also(random::nextBytes))
        val heads = synchronized(this) {
            val have = segments()
            // One of the other look goes first, so the disk never needs room for both.
            val show = headsOver(have) < 0
            if (have.size >= fillerSegments) filler.firstOrNull { it in have && (it in headFiller) != show }?.let { blob.delete(seg(it)); filler -= it }
            // Written down as filler first, so a crash never leaves one that looks like the phone's.
            filler += id; beingMade += id
            if (show) headFiller += id
            save()
            if (show) fakeHeads() else emptyList()
        }
        try {
            val key = ByteArray(32).also(random::nextBytes)
            blob.writer(seg(id), segment).use { w ->
                try {
                    val buf = ByteArray(1 shl 20)
                    var at = 0L
                    while (at < segment) {
                        if (!go()) { w.abort(); return false }
                        val n = minOf(buf.size.toLong(), segment - at).toInt()
                        PackMath.padding(key, at, buf, 0, n)
                        for ((p, h) in heads) for (i in h.indices) if (p + i in at until at + n) buf[(p + i - at).toInt()] = h[i]
                        w.write(buf, 0, n)
                        at += n
                    }
                    key.fill(0)
                    w.commit()
                } catch (e: IOException) { w.abort(); throw e }
            }
            plainTimes(seg(id))
        } finally {
            synchronized(this) { beingMade -= id; if (!closed) trimFiller() }
        }
        return fillerMissing() > 0
    }

    /**
     * Where a made-up segment's `.vbv` files begin, with their headers. A segment from VB Player 4.22.0 is
     * whole `.vbv` files end to end, each with 28 clear bytes at its start (`VBV1`, its id, the
     * chunk size, its description's size); without them here, a search for those bytes would tell
     * the two apart. Laid out as the phone packs: a night's first segment starts with a file,
     * another goes on with one begun before, files are of the exact sizes sealing gives, and now
     * and then the end is padding. Sizes run evenly in their logarithm from a 64th of a segment to
     * eight of them (4 MiB to 2 GiB).
     */
    private fun fakeHeads(): List<Pair<Long, ByteArray>> {
        fun plain(): Long = (segment / 64.0 * Math.pow(512.0, random.nextDouble())).toLong().coerceAtLeast(1)
        // The rest of a file begun in the segment before, unless this one starts a night's.
        var at = if (random.nextInt(3) == 0) 0L else (plain() * random.nextDouble()).toLong()
        val end = if (random.nextInt(4) == 0) (segment * random.nextDouble()).toLong() else segment
        val out = ArrayList<Pair<Long, ByteArray>>()
        while (at < end || at == 0L) {
            // Its description, sealed: a name, sizes and dates, perhaps some clips.
            val meta = 110 + random.nextInt(140) + if (random.nextInt(5) == 0) random.nextInt(900) else 0
            out += at to VaultCrypto.header(ByteArray(16).also(random::nextBytes), meta + VaultCrypto.TAG_BYTES)
            at += VaultCrypto.sealedSize(plain(), meta)
        }
        return out
    }

    /** Every segment has the same times, so they don't tell when private video was added or what is filler. */
    private fun plainTimes(rel: String) {
        val t = FileTime.fromMillis(SEGMENT_TIME)
        runCatching { Files.getFileAttributeView(blob.path(rel), BasicFileAttributeView::class.java).setTimes(t, t, t) }
    }

    /* ---------- another folder's backups move in (AdoptFolder) ---------- */

    /**
     * Takes in everything of [from] (the same phone's owner, an older phone; the same disk): its
     * sets as older than any here, their files, its chains, and videos moved off that phone. Its
     * plain records come only when none are here. Done again after a crash, it carries on; until
     * it's done nothing here is deleted. [from] is left with nothing of value.
     */
    @Synchronized fun absorb(from: BackupStore) {
        val (theirs, broken) = synchronized(from) { from.readSets() }
        if (broken) throw IOException("A backup in the old folder can't be read")
        hold = true
        val mine = sets()
        for (c in from.chains.values) if (c.state != State.OPEN) chains.getOrPut(c.id) { Chain(c.id, c.segs, c.touched, State.DONE) }
        if (lastChain == null) lastChain = from.lastChain
        orphans += from.orphans
        orphanSets += from.orphanSets
        masked += from.masked
        mixed = mixed || from.mixed
        for (s in theirs) setChains[s.setId] = from.setChains[s.setId].orEmpty() + listOfNotNull(from.lastChain)
        save()
        for (id in from.segments()) if (id !in from.filler) move(from, seg(id))
        for (n in from.names(SEALED)) if (!n.endsWith(BlobStore.PART)) move(from, "$SEALED/$n")
        moveTree(from.blob.root.resolve(OFFLOAD), blob.root.resolve(OFFLOAD))
        if (mine.isEmpty() && !blob.exists(LATEST)) move(from, LATEST)
        var n = (sets().minOfOrNull { it.n } ?: 1) - 1
        for (s in theirs) { writeSet(s.copy(n = n--)); from.blob.delete(desc(s.setId)) }
        hold = false
        save()
        trimFiller()
    }

    private fun move(from: BackupStore, rel: String) {
        val src = from.blob.path(rel)
        if (!Files.isRegularFile(src)) return
        val dst = blob.path(rel)
        Files.createDirectories(dst.parent)
        if (Files.exists(dst)) return
        Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun moveTree(src: Path, dst: Path) {
        if (!Files.isDirectory(src)) return
        Files.walk(src).use { all ->
            for (f in all.filter(Files::isRegularFile).toList()) {
                var to = dst.resolve(src.relativize(f).toString())
                if (Files.exists(to)) {
                    // [from] is deleted afterwards: a video that isn't the very same one comes along
                    // under another name (records and notes don't matter, a video has its own).
                    if (f.parent != src || Files.mismatch(f, to) == -1L || Regex(".*\\.(txt|part)").matches(f.fileName.toString())) continue
                    var n = 1
                    val name = f.fileName.toString()
                    while (Files.exists(to)) to = to.resolveSibling("${name.substringBeforeLast('.')}.other-${n++}.${name.substringAfterLast('.')}")
                }
                Files.createDirectories(to.parent)
                Files.move(f, to, StandardCopyOption.ATOMIC_MOVE)
            }
        }
    }

    /* ---------- on disk ---------- */

    private fun indexFile(): Path = blob.root.resolve(DIR).resolve(INDEX + sealer.suffix)

    /** Puts right what a crash left: reads the index, finishes a commit cut short, drops stale plain records. */
    @Synchronized private fun recover() {
        load()
        val all = sets()
        for (s in all) openSets -= s.setId
        all.firstOrNull()?.let { if (blob.exists(next(it.recordsId))) promote(it.recordsId) }
        // One that landed just before a crash still has the time it came.
        for (id in segments()) plainTimes(seg(id))
        val waiting = openSets.values.map { "next-${it.set.recordsId}.json" }.toSet()
        for (n in names(RECORDS)) if (n.startsWith("next-") && n.removeSuffix(BlobStore.PART) !in waiting) Files.deleteIfExists(blob.path(RECORDS).resolve(n))
    }

    private fun load() {
        val f = indexFile()
        if (!Files.exists(f)) { if (segments().isNotEmpty() || sets().isNotEmpty()) lost(); return }
        val bytes = try { sealer.open(Files.readAllBytes(f)) } catch (e: Exception) {
            // Windows can't open anything now: not lost, so nothing may be done with this folder yet.
            if (sealer is Sealer.Unavailable || !Sealer.works(sealer)) throw IOException("The backups' index can't be opened now", e)
            null
        }
        val o = bytes?.let { J.parse(String(it, Charsets.UTF_8).trim()) }?.takeIf { it.int("v") == 1 }
        if (o == null) { lost(); return }
        for (e in o.arr("chains")) (e as? JsonObject)?.let { c ->
            val st = State.entries.firstOrNull { it.name == c.str("state") } ?: State.DONE
            chains[c.str("id")] = Chain(c.str("id"), c.strings("segs"), c.long("touched"), st)
        }
        lastChain = o.str("last").ifEmpty { null }
        for (e in o.arr("open")) (e as? JsonObject)?.let { x ->
            val s = x.obj("set")?.let(::parseSet) ?: return@let
            openSets[s.setId] = OpenSet(s, x.long("at"), x.strings("chains").toMutableSet(), x.bool("asked"))
        }
        o.obj("sets")?.let { m -> for (k in m.keys) setChains[k] = m.strings(k).toSet() }
        filler += o.strings("filler")
        // All VB Desk 1.2.0 made had headers.
        headFiller += if (o.int("fv") == FILLER_FORMAT) o.strings("heads") else o.strings("filler")
        masks = o.bool("masks")
        masked += o.strings("masked")
        // Not said by an index from before: then as it looks.
        mixed = if ("mixed" in o) o.bool("mixed") else !masks || headFiller.isNotEmpty()
        orphans += o.strings("orphans")
        orphanSets += o.strings("orphanSets")
        hold = o.bool("hold")
    }

    /**
     * The index is gone or can't be read: what each segment is isn't known, so every one here stays
     * until the sets from before are gone and the phone has committed a chain since.
     */
    private fun lost() {
        orphans += segments()
        orphanSets += sets().map { it.setId }
        mixed = true
        save()
    }

    private fun save() {
        headFiller.retainAll(filler)
        val listed = chains.values.flatMapTo(HashSet()) { it.segs } + orphans
        masked.retainAll(listed)
        val o = J.obj(
            "v" to 1, "last" to lastChain.orEmpty(), "hold" to hold,
            "chains" to chains.values.map { J.obj("id" to it.id, "segs" to it.segs, "touched" to it.touched, "state" to it.state.name) },
            "open" to openSets.values.map { J.obj("set" to setJson(it.set), "at" to it.at, "chains" to it.chains.toList(), "asked" to it.asked) },
            "sets" to JsonObject(setChains.mapValues { (_, v) -> J.obj("x" to v.toList())["x"]!! }),
            "filler" to filler.toList(), "fv" to FILLER_FORMAT, "heads" to headFiller.toList(), "masks" to masks, "masked" to masked.toList(),
            "mixed" to mixed, "orphans" to orphans.toList(), "orphanSets" to orphanSets.toList(),
        ).toString().toByteArray(Charsets.UTF_8)
        // Padded with spaces to 1 MiB × 2ⁿ, so its size doesn't count the segments.
        var size = INDEX_BUCKET
        while (size < o.size) size *= 2
        val padded = o.copyOf(size).also { it.fill(' '.code.toByte(), o.size, size) }
        writeDurable(indexFile(), sealer.seal(padded))
    }

    private fun setJson(s: BackupSet) = J.obj(
        "v" to 1, "setId" to s.setId, "created" to s.created, "keep" to s.keep, "n" to s.n, "stored" to s.stored,
        "records" to J.obj("fileId" to s.recordsId, "size" to s.recordsSize, "sha256" to s.sha256), "sealedRecords" to s.sealedId,
    )

    private fun parseSet(o: JsonObject): BackupSet? {
        val r = o.obj("records") ?: return null
        if (o.int("v") != 1 || !BackupPlan.validId(o.str("setId"))) return null
        return BackupSet(
            o.str("setId"), o.long("created"), o.int("keep", KEEP), o.long("n"), o.long("stored"),
            r.str("fileId"), r.long("size"), r.str("sha256"), o.str("sealedRecords"),
        )
    }

    private fun writeSet(s: BackupSet) = writeDurable(blob.path(desc(s.setId)), setJson(s).toString().toByteArray(Charsets.UTF_8))

    /** The committed sets, and whether one of them couldn't be read. */
    private fun readSets(): Pair<List<BackupSet>, Boolean> {
        var broken = false
        val out = names(SETS).filter { it.endsWith(".json") }.mapNotNull { n ->
            val s = runCatching { J.parse(Files.readString(blob.path(SETS).resolve(n)))?.let(::parseSet) }.getOrNull()
            if (s == null || "set-${s.setId}.json" != n) { broken = true; null } else s
        }
        return out.sortedByDescending { it.n } to broken
    }

    private fun promote(recordsId: String) {
        Files.move(blob.path(next(recordsId)), blob.path(LATEST), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** [o] goes with its files, but for those [plan] names again. */
    private fun dropOpen(o: OpenSet, plan: BackupPlan? = null) {
        openSets -= o.set.setId
        if (o.set.recordsId != plan?.recordsId) blob.delete(next(o.set.recordsId))
        if (o.set.sealedId != plan?.sealedId) blob.delete(sealed(o.set.sealedId))
    }

    private fun names(rel: String): List<String> {
        val d = blob.path(rel)
        if (!Files.isDirectory(d)) return emptyList()
        return Files.list(d).use { s -> s.map { it.fileName.toString() }.toList() }
    }

    override fun close() { synchronized(this) { closed = true }; blob.close() }

    companion object {
        /** 20 GiB of 256 MiB segments, always (ROADMAP-5 §3.5). */
        const val FILLER_SEGMENTS = 80
        const val KEEP = 7
        /** The index says which filler has made-up headers ("heads"). Without it all has: VB Desk 1.2.0 knew no other. */
        private const val FILLER_FORMAT = 2
        /** What was never committed goes after 48 h without a plan that names it. */
        const val REAP_MS = 48L * 3_600_000
        const val OFFLOAD = "offload"
        private const val DIR = "backup"
        private const val RECORDS = "$DIR/records"
        const val LATEST = "$RECORDS/latest.json"
        private const val SEALED = "$DIR/sealed"
        private const val SEG = "$DIR/seg"
        private const val SETS = "$DIR/sets"
        private const val INDEX = "index.bin"
        private const val INDEX_BUCKET = 1 shl 20
        /** Every segment's file times: 1 January 2024. */
        const val SEGMENT_TIME = 1_704_067_200_000L

        fun seg(id: String) = "$SEG/$id.seg"
        fun sealed(id: String) = "$SEALED/$id.vbv"
        /** Where a set's plain records wait for its commit. */
        fun next(id: String) = "$RECORDS/next-$id.json"
        private fun desc(setId: String): String { require(BackupPlan.validId(setId)); return "$SETS/set-$setId.json" }

        /** [bytes] in [file] all at once and on the disk itself before it takes the old one's place. */
        internal fun writeDurable(file: Path, bytes: ByteArray) {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
            FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { ch ->
                val b = ByteBuffer.wrap(bytes)
                while (b.hasRemaining()) ch.write(b)
                ch.force(true)
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}

/**
 * 📂 Where the store is (`store.json`): one folder on this PC, with a folder per phone in it named
 * by the first 16 hex digits of the phone's fingerprint. `%LOCALAPPDATA%\VB Desk\Store` unless the
 * owner picked another (never a synced one: [SyncFolders]).
 */
class StoreSettings(private val home: Path, private val default: Path = defaultBase(home)) {
    @Volatile var base: Path = load(); private set

    fun phoneDir(fp: String): Path = base.resolve(phoneName(fp))

    fun moveTo(folder: Path) {
        DeskFiles.writePrivate(home.resolve(FILE), J.obj("v" to 1, "base" to folder.toString()).toString().toByteArray(Charsets.UTF_8))
        base = folder
    }

    private fun load(): Path = runCatching {
        J.parse(Files.readString(home.resolve(FILE)))?.takeIf { it.int("v") == 1 }?.str("base")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    }.getOrNull() ?: default

    companion object {
        const val FILE = "store.json"
        fun phoneName(fp: String): String = fp.take(16).lowercase().also { require(NAME.matches(it)) { "Not a fingerprint" } }
        val NAME = Regex("^[0-9a-f]{16}$")

        fun defaultBase(home: Path, env: (String) -> String? = System::getenv, windows: Boolean = DeskFiles.isWindows): Path {
            val local = env("LOCALAPPDATA")
            return if (windows && !local.isNullOrBlank()) Path.of(local, "VB Desk", "Store") else home.resolve("Store")
        }
    }
}
