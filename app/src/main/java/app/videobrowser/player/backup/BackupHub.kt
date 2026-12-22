package app.videobrowser.player.backup

import android.content.Context
import android.net.Uri
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.pcvault.KeyDependents
import app.videobrowser.player.pcvault.PcVaultExport
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.Verifier
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * 💾 The phone's side of a backup window (docs/ROADMAP-5.md §3): it makes the plans, hands their
 * files to `/v1/sealed`, checks each one the PC reports with a challenge, and answers the PC's
 * commits. The PC does the fetching; this only waits for it, on a task's thread.
 *
 * **The public part goes first, in a plan of its own**, and never waits for anything private. The
 * private chain follows in batches of about [batch] segments, each a whole chain that is committed
 * as it's done, so a big private area is backed up a bit further every night and a set's sealed
 * records always list videos that are all there. (The fixed 20 GiB of filler on the PC's disk is
 * made by VB Desk itself.)
 *
 * One session at a time. **Back up now** and a restore don't wait for the private chain: it stops
 * at its next check, and goes on later, so how long they take says nothing about it.
 *
 * Nothing sent depends on whether the private area is open, or needs its PIN (a backup made while a
 * decoy session is open is noted in that session's memory, for its restores). The vault key is read for
 * one session and zeroed when it ends; a stream still open then fails.
 */
class BackupHub(
    private val c: Context,
    val events: DeskEvents,
    val sealed: DeskSealed,
    val upload: DeskUpload,
    /** The store PC, or null. */
    private val pc: () -> DeskPairing.Device? = { BackupStatus.storePc(c) },
    val segment: Long = PackMath.SEGMENT,
    private val batch: Int = BATCH,
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wall: () -> Long = System::currentTimeMillis,
    /** How long the PC may take to come, and to do nothing at all with a plan. */
    private val comeMs: Long = COME_MS,
    private val idleMs: Long = IDLE_MS,
    private val tickMs: Long = 250,
) {
    /** How a session went. */
    enum class End {
        /** Nothing more to do now. */
        DONE,
        /** Stopped (or another session was more urgent) with more to do. */
        STOPPED,
        /** The PC didn't come, or left. */
        UNREACHABLE,
        PC_FULL,
        FAILED,
    }

    fun storePcId(): String? = pc()?.id
    fun device(): DeskPairing.Device? = pc()
    fun keep(): Int = BackupStatus.keep(c)

    /* ---------- one session at a time ---------- */

    private val turn = ReentrantLock()
    private val urgent = AtomicInteger()

    private class Halted : Exception("halted")

    /**
     * Runs [work] with the PC there and nothing else going on. An [urgent] session makes one that
     * isn't stop at its next check. [work] gets the PC, and what to ask whether to stop.
     */
    fun session(urgent: Boolean, stop: () -> Boolean, work: (DeskPairing.Device, () -> Boolean) -> End): End {
        if (urgent) this.urgent.incrementAndGet()
        try {
            while (!turn.tryLock(tickMs, java.util.concurrent.TimeUnit.MILLISECONDS)) if (stop()) return End.STOPPED
        } finally { if (urgent) this.urgent.decrementAndGet() }
        try {
            val d = pc() ?: return End.FAILED
            // Another store PC picked, or none: this one is no longer it.
            val halt = { stop() || (!urgent && this.urgent.get() > 0) || !still(d) }
            val until = mono() + comeMs
            while (!events.online(d.id)) {
                if (halt()) return End.STOPPED
                if (mono() >= until) return End.UNREACHABLE
                Thread.sleep(tickMs)
            }
            return work(d, halt)
        } finally { endedAt = mono(); turn.unlock() }
    }

    /** Is [d] still the store PC? */
    private fun still(d: DeskPairing.Device) = pc()?.id == d.id

    /** Changes the private chain's state, unless it is another PC's by now. */
    private fun state(d: DeskPairing.Device, f: (PrivateState) -> Unit) = PrivateState.edit(c) { if (still(d)) f(it) }

    /* ---------- 🔑 the key of a session ---------- */

    /** A key held for one session: copies are handed out until it's zeroed, none after. */
    private class Held(private val k: ByteArray) : AutoCloseable {
        private var gone = false
        @Synchronized fun copy(): ByteArray { if (gone) throw IOException("the window is over"); return k.copyOf() }
        @Synchronized override fun close() { gone = true; k.fill(0) }
    }

    /* ---------- the sessions ---------- */

    /**
     * Backs up: the public part when [public], then the private chain when [chain]. [urgent] for
     * the owner's own Back up now. 🎭 [decoy]: the chain is that of an area with nothing in it, and
     * what is said of it goes to the decoy session; the real one is neither read nor sent.
     */
    fun backUp(public: Boolean, chain: Boolean, urgent: Boolean, decoy: Boolean = false, stop: () -> Boolean): End {
        var met = false
        val end = session(urgent, stop) { d, halt -> met = true; run(d, public, chain, decoy, halt) }
        if (!met && end == End.UNREACHABLE) {
            if (public) BackupStatus.bad(c, BackupStatus.Failure.UNREACHABLE)
            else if (decoy) BackupRestore.decoyFailed("unreachable") else PrivateState.edit(c) { it.failure = "unreachable" }
        }
        return end
    }

    /** How many sets were committed in this process. */
    private val setsMade = AtomicInteger()

    /**
     * 🔒 **Back up the private area now**: the whole chain, then a set that lists it, as what was
     * sent can be restored from then on. With no backup on the PC the chain's session makes a set
     * first; when nothing private came after it, that set says it all, and there is no second one.
     *
     * 🎭 [decoy]: the very same steps for an area with nothing in it, so one tap leaves one more
     * backup in the PC's list, as it does there. It doesn't wait for a real chain on its way ([decoys]):
     * such an area has none, and a long wait would say there is one.
     */
    fun backUpPrivate(decoy: Boolean, stop: () -> Boolean): End {
        if (decoy) decoys.incrementAndGet()
        try {
            val before = setsMade.get()
            val end = backUp(public = false, chain = true, urgent = false, decoy = decoy, stop = stop)
            if (end != End.DONE) return end
            if (setsMade.get() != before && (decoy || listed())) return end
            return backUp(public = true, chain = false, urgent = false, stop = stop)
        } finally { if (decoy) decoys.decrementAndGet() }
    }

    /** 🎭 A decoy session's Back up now is under way: the real chain stops at its next check, and goes on later. */
    private val decoys = AtomicInteger()

    /** Does the newest set list every private video that is on the PC? */
    private fun listed(): Boolean {
        val ix = index(pc() ?: return false) ?: return false
        return synchronized(ix) {
            val done = ix.committed ?: return true
            done.files.isEmpty() || ix.lastSet?.let { ix.sets[it.setId] } == done.chain.id
        }
    }

    private fun run(d: DeskPairing.Device, public: Boolean, chain: Boolean, decoy: Boolean, halt: () -> Boolean): End {
        // It can't be unlocked just now: nothing is sent as if there were none.
        val ix = index(d) ?: return failedPublic(public).also { if (!public) { if (decoy) BackupRestore.decoyFailed("failed") else state(d) { it.failure = "failed" } } }
        return try { run(d, ix, public, chain, decoy) { halt() || !ix.current() } } finally { BackupIndex.leave(c, ix) }
    }

    /** The index for [d], or null when it can't be read now. */
    private fun index(d: DeskPairing.Device): BackupIndex? = runCatching { BackupIndex.get(c, d.fp) }.getOrNull()

    private fun run(d: DeskPairing.Device, ix: BackupIndex, public: Boolean, chain: Boolean, decoy: Boolean, halt: () -> Boolean): End {
        val hashes = BackupKeys.hashes(c) ?: return failedPublic(public)
        tidy(ix, hashes)
        // The PC lost (or was told to delete) the newest set: a new one, whatever the hour.
        val lost = !public && chain && ix.lastSet.let { l -> l == null || own?.takeIf { it.there }?.let { o -> o.sets.none { it.setId == l.setId } } == true }
        if (public || lost) {
            val end = try { publicPart(d, ix, hashes, halt) } catch (_: Exception) { if (halt()) End.STOPPED else failedPublic(true) }
            if (end != End.DONE) { if (!chain || halt() || end == End.UNREACHABLE || ix.lastSet == null) return end }
        }
        if (!chain) return End.DONE
        if (decoy) return if (halt()) End.STOPPED else { BackupRestore.decoyFailed(null); End.DONE }
        val off = { halt() || decoys.get() > 0 }
        return try { privatePart(d, ix, hashes, off) } catch (_: Halted) { End.STOPPED } catch (_: Exception) {
            if (off()) End.STOPPED else { state(d) { it.failure = "failed" }; End.FAILED }
        }
    }

    private fun failedPublic(public: Boolean): End {
        if (public) BackupStatus.bad(c, BackupStatus.Failure.FAILED)
        return End.FAILED
    }

    /** When the last session ended (0: none has in this process). */
    @Volatile private var endedAt = 0L

    /**
     * Deletes the records of ids that went away in an earlier session, once no stream can still be
     * sealing under them: a record gone while one is would let changed bytes be sealed under its id (§1.5.1).
     */
    private fun tidy(ix: BackupIndex, hashes: ChunkHashes) {
        if (endedAt != 0L && mono() - endedAt < QUIET_MS) return
        val old = synchronized(ix) { ix.trash.toList() }
        if (old.isEmpty()) return
        for (id in old) TransferMath.unhex(id)?.let { hashes.delete(it); BackupKeys.dropMeta(c, it) }
        synchronized(ix) { ix.trash -= old.toSet() }
        ix.save(c)
    }

    /* ---------- the public part ---------- */

    private fun publicPart(d: DeskPairing.Device, ix: BackupIndex, hashes: ChunkHashes, halt: () -> Boolean): End {
        val now = wall()
        val include = BackupStatus.include(c)
        val decoy = BackupRestore.decoyNow()
        val vault = VaultKey.get(c)
        val gen = vault?.let(VaultKey::generationOf)
        val withPrivate = include == BackupStatus.Include.ON && vault != null
        // Everything read under one hold of the Store: the same moment.
        class Read(val text: String, val private: String?, val videos: List<SealedRecords.Video>, val known: Set<String>, val whole: Boolean)
        val r = synchronized(Store) {
            val there = ix.committed?.files.orEmpty()
            val mine = if (withPrivate) Store.all(Store.Viewer(private = true, decoy = false)).filter { !it.ref.isRemote } else emptyList()
            var whole = withPrivate
            val videos = mine.mapNotNull { v ->
                val h = DerivedKey.name(c, v.ref.key)
                val sent = there[h]
                // Nor does one whose copy on the PC failed a check count.
                // One kept only on the PC can't be sent: it is there already. A copy the backup has stays listed.
                if (!v.ref.isStored && (sent == null || h == null || !ix.copied(h))) whole = false
                sent?.let { SealedRecords.Video(v.ref.key, it) }
            }
            Read(Store.backupText(withPrivate = false), if (withPrivate) Store.privateBackupText() else null, videos, BackupPrivacyStep.knownNow(c), whole)
        }
        val records = r.text.toByteArray(Charsets.UTF_8)
        check(records.size <= BackupPlan.MAX_RECORDS) { "too many records" }
        val plain = SealedRecords.plain(SealedRecords.Contents(now, r.text, r.private, gen.takeIf { withPrivate }, r.videos))
        Held(vault ?: BackupKeys.bkOrMake(c)).use { key ->
            val id = VaultCrypto.randomBytes(16)
            val file = SealedSource.SealedFile(id, SealedRecords.META, plain.size.toLong()) { from -> ByteArrayInputStream(plain, from.toInt(), plain.size - from.toInt()) }
            file.recordAll(hashes)
            val public = BackupPlan.Public(records, BackupPlan.newId(), file.idHex, file.size)
            val plan = BackupPlan(d.id, BackupPlan.newSetId(), now, keep(), public, null, null)
            val items = listOf(
                Item(DeskSealed.Offer(public.sealedId, STORE, file.size, source = SealedSource.single(file, key::copy, hashes), onChange = { plan.touched = mono() })),
                Item(DeskSealed.Offer(public.recordsId, STORE, records.size.toLong(), sha256 = public.sha,
                    check = Verifier.plain(records.size.toLong()) { pos, len -> records.copyOfRange(pos.toInt(), pos.toInt() + len) }, onChange = { plan.touched = mono() })),
            )
            onPublic = {
                ix.addSet(plan.lastSet(), keep())
                ix.save(c)
                setsMade.incrementAndGet()
                BackupStatus.good(c, wall())
                BackupNow.forgetEnd(BackupNow.Ask.Public)
                PrivateState.edit(c) { s -> s.known = r.known; s.stale = (BackupPrivacyStep.knownNow(c) - r.known).isNotEmpty(); if (r.whole) s.last = now }
                decoy?.let { BackupRestore.decoyMade(plan.setId, it, now) }
                // The PC says again what it has, now with this one.
                own = null
                BackupStatus.notice(c, wall())
            }
            val end = drive(d, plan, items, halt)
            synchronized(ix) { ix.trash += public.sealedId }
            when (end) {
                End.PC_FULL -> BackupStatus.bad(c, BackupStatus.Failure.PC_FULL)
                End.FAILED -> BackupStatus.bad(c, BackupStatus.Failure.FAILED)
                End.UNREACHABLE -> BackupStatus.bad(c, BackupStatus.Failure.UNREACHABLE)
                else -> {}
            }
            return end
        }
    }

    /* ---------- 🔒 the private chain ---------- */

    /** A private video as it is now. */
    private class Seen(val ref: VideoRef, val size: Long, val mod: Long)

    private fun privatePart(d: DeskPairing.Device, ix: BackupIndex, hashes: ChunkHashes, halt: () -> Boolean): End {
        val last = ix.lastSet ?: return End.FAILED
        var key: Held? = null
        /** Names [key]: what is laid out is recorded under the key it is sealed with, whichever is installed by then. */
        var held: String? = null
        try {
            var again = 0
            /** The PC had no room for moves: one segment at a time then, and none when that doesn't fit either. */
            var tight = false; var enough = false
            // Each turn from what the owner has chosen by now, and with the key there now.
            while (true) {
                if (halt()) return End.STOPPED
                val include = BackupStatus.include(c)
                val on = include == BackupStatus.Include.ON
                if (!on || held != VaultKey.generation(c)) { key?.close(); key = null; held = null }
                if (on && key == null) {
                    val k = VaultKey.get(c) ?: return End.DONE
                    held = VaultKey.generationOf(k); key = Held(k)
                }
                val gen = held
                val turned = { BackupStatus.include(c) != include || (on && VaultKey.generation(c) != gen) }
                val stop = { halt() || turned() }
                try {
                    if (include == BackupStatus.Include.PAUSED) {
                        state(d) { if (!turned()) it.pending = false }
                        if (turned()) continue
                        return End.DONE
                    }
                    val seen = if (on) look() else emptyMap()
                    val files = HashMap<String, SealedSource.SealedFile>()
                    val chain = nextChain(d, ix, hashes, seen, gen, files, if (enough) 0L else if (tight) segment else batch * segment, stop)
                    // A choice made meanwhile stays marked as one still to be carried out.
                    state(d) { if (!turned()) it.pending = chain != null }
                    if (turned()) { if (++again > MAX_CHANGED) return End.FAILED; continue }
                    if (chain == null) {
                        state(d) { it.failure = null }
                        if (!on) return End.DONE
                        val end = roll(d, ix, hashes, seen, files, key!!, stop)
                        if (!halt() && turned()) continue
                        return end
                    }
                    val can = ix.servable(seen.filterValues { it != null }.keys)
                    val fresh = ix.unverified()
                    val moves = fresh.isNotEmpty() && ix.chores().containsAll(fresh)
                    val plan = BackupPlan(d.id, last.setId, last.created, keep(), null, last,
                        BackupPlan.Chain(chain.id, chain.segs.map { BackupPlan.Segment(it, it !in fresh, masked = !ix.clear(it)) }))
                    val items = chain.segs.map { s ->
                        Item(offer(ix, hashes, s, s in can, files, key) { st ->
                            plan.touched = mono()
                            if (st.stored && st.verified) { ix.verified(s, wall()); runCatching { ix.save(c) }; progress(d, ix) }
                        }, reuse = s !in fresh)
                    }
                    onChain = {
                        ix.commit(chain.id) { f -> plainHash(hashes, f) }.also { ok ->
                            if (ok) { ix.save(c); state(d) { it.failure = null; it.sentAt = wall() }; progress(d, ix) }
                        }
                    }
                    val end = drive(d, plan, items, stop)
                    val changed = items.firstNotNullOfOrNull { i -> sealed.state(d.id, STORE, i.offer.id)?.changed } ?: changedNow
                    if (changed != null) {
                        lose(ix, changed)
                        if (++again > MAX_CHANGED) { state(d) { it.failure = "failed" }; return End.FAILED }
                        continue
                    }
                    val gone = goneNow
                    if (gone != null) { ix.lost(gone); ix.prune(); ix.save(c); continue }
                    if (!halt() && turned()) continue
                    if (end == End.PC_FULL && moves) {
                        // Every video is on the PC already. What landed is committed; the rest waits for room.
                        ix.unverified().forEach(ix::unsend); ix.prune(); ix.save(c)
                        enough = tight; tight = true
                        continue
                    }
                    if (end != End.DONE) {
                        state(d) { it.failure = when (end) { End.PC_FULL -> "pc_full"; End.UNREACHABLE -> "unreachable"; End.FAILED -> "failed"; else -> it.failure } }
                        return end
                    }
                } catch (e: Exception) { if (halt() || !turned()) throw e }
            }
        } finally { key?.close() }
    }

    /** Videos kept only on the PC the backup has no good copy of: they aren't waited for. */
    @Volatile private var never: Set<String> = emptySet()

    private fun progress(d: DeskPairing.Device, ix: BackupIndex) { val n = ix.sentBytes(never); state(d) { it.sent = minOf(n, it.total) } }

    /** The file (or segment) [id] can't be sealed again under its id: what it was in is sent again. */
    private fun lose(ix: BackupIndex, id: String) {
        synchronized(ix) {
            val h = ix.files.entries.firstOrNull { it.value.id == id }?.key
            if (h != null) ix.drop(h) else ix.doubt(id)
            ix.prune()
        }
        ix.save(c)
    }

    /** Every private video by its hash; null for one that can't be read now, or whose file is only on the PC: what the backup has of it stays. */
    private fun look(): Map<String, Seen?> {
        val out = LinkedHashMap<String, Seen?>()
        for (r in Store.all(Store.Viewer(private = true, decoy = false))) {
            if (r.ref.isRemote) continue
            val h = DerivedKey.name(c, r.ref.key) ?: throw IOException("no key to name things with")
            out[h] = Sources.measure(c, r.ref)?.let { (size, mod) -> Seen(r.ref, size, mod) }
        }
        return out
    }

    private fun sealedFile(f: BackupIndex.FileRec, s: Seen): SealedSource.SealedFile? {
        val id = TransferMath.unhex(f.id) ?: return null
        val meta = BackupKeys.meta(c, id)?.takeIf { it.size == f.metaLen } ?: return null
        return SealedSource.SealedFile(id, meta, f.size) { from -> Sources.open(c, s.ref, from) }
    }

    /** [f] reading each chunk through [halt], so a stop doesn't wait for a long video. */
    private fun recorded(f: SealedSource.SealedFile, hashes: ChunkHashes, halt: () -> Boolean) {
        SealedSource.SealedFile(f.fileId, f.meta, f.plainSize) { from ->
            object : InputStream() {
                val i = f.openPlain(from)
                override fun read() = i.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int { if (halt()) throw Halted(); return i.read(b, off, len) }
                override fun close() = i.close()
            }
        }.recordAll(hashes)
    }

    /**
     * Brings [ix] in line with the private area ([seen]) and gives the chain to send, or null when
     * the PC has it all. [gen]: the name of the key it is sealed with (null: nothing private goes).
     * [files] is filled with every video that may be sealed, by its file id. What the PC doesn't have
     * goes first; only without any do videos move to other segments, up to [most] bytes (0: none do).
     */
    private fun nextChain(d: DeskPairing.Device, ix: BackupIndex, hashes: ChunkHashes, seen: Map<String, Seen?>, gen: String?,
                          files: MutableMap<String, SealedSource.SealedFile>, most: Long, halt: () -> Boolean): BackupIndex.Chain? {
        val readable = seen.filterValues { it != null }.keys.toMutableSet()
        ix.reconcile(seen.keys, gen)
        for ((h, f) in synchronized(ix) { ix.files.toMap() }) {
            val s = seen[h] ?: continue
            val id = TransferMath.unhex(f.id)!!
            val file = sealedFile(f, s)
            // Another size, or nothing left to compare it with: never sealed again under that id.
            if (s.size != f.size || file == null || !hashes.has(id) || hashes.log(id).damaged) { ix.drop(h); continue }
            if (s.mod != f.mod) {
                // Another time on the same size: the same video if every chunk still is (moved into the vault, say).
                try { recorded(file, hashes, halt); f.mod = s.mod }
                catch (_: ChunkHashes.Changed) { ix.drop(h); continue }
                catch (_: IOException) { readable -= h; continue }
            }
            files[f.id] = file
        }
        // Begun unmasked by 4.22.0 and never finished: it can't go on under that id, so its videos go in new ones.
        ix.unverified().filter(ix::clear).forEach(ix::unsend)
        (ix.unverified() - ix.servable(readable)).forEach(ix::unsend)
        // Segments under way make room for what matters more: a video the PC has no copy of, then one whose copy is damaged, then moves.
        synchronized(ix) {
            fun lacks(h: String) = ix.files[h].let { it == null || it.missing > 0 }
            if (readable.any { lacks(it) && !ix.listed(it) }) ix.second().forEach(ix::unsend)
            else if (readable.any(::lacks)) ix.chores().forEach(ix::unsend)
        }
        ix.prune()
        if (gen != null && ix.unverified().isEmpty()) {
            val (again, todo) = synchronized(ix) { ix.files.filter { (h, f) -> h in readable && f.missing > 0 }.entries.sortedBy { it.value.missing }.map { it.key }.partition(ix::listed) }
            var bytes = 0L
            val take = ArrayList<String>()
            for (h in todo) { if (bytes >= batch * segment) break; take += h; bytes += ix.files.getValue(h).missing }
            for (h in readable.filter { it !in ix.files }.sortedBy { seen.getValue(it)!!.size }) {
                if (bytes >= batch * segment) break
                val s = seen.getValue(h)!!
                val f = mint(s, gen, hashes, halt) ?: continue
                files[f.first.id] = f.second
                synchronized(ix) { ix.files[h] = f.first }
                take += h; bytes += f.first.sealed
            }
            // Copies that didn't hold: in a chain of their own, so on a full PC they don't keep a new video waiting.
            if (take.isEmpty()) for (h in again) { if (bytes >= batch * segment) break; take += h; bytes += ix.files.getValue(h).missing }
            if ((take.isNotEmpty() || most > 0) &&
                !KeyDependents.whileInstalled(c, gen) { ix.lay(take, readable, gen, segment, most, BackupPlan::newId); ix.save(c) }) return null
        }
        val chain = ix.chain(BackupPlan::newSetId)
        ix.save(c)
        // Half of a video that is kept only on the PC now is never finished, so it isn't waited for.
        never = Store.all(Store.Viewer(private = true, decoy = false)).filter { it.ref.isStored }.mapNotNullTo(HashSet()) { DerivedKey.name(c, it.ref.key) }.filterTo(HashSet()) { !ix.copied(it) }
        val total = seen.entries.sumOf { (h, s) -> synchronized(ix) { if (h in never) 0L else ix.files[h]?.sealed } ?: s?.size ?: 0L }
        val damaged = seen.count { (h, s) -> s == null && ix.damaged(h) }
        state(d) { it.total = total; it.sent = minOf(ix.sentBytes(never), total); it.damaged = damaged }
        return chain
    }

    /** A new file id for the video [s], with every chunk of it recorded before any is sealed (§1.5.1); null when it can't be read whole. */
    private fun mint(s: Seen, gen: String, hashes: ChunkHashes, halt: () -> Boolean): Pair<BackupIndex.FileRec, SealedSource.SealedFile>? {
        val id = VaultCrypto.randomBytes(16)
        val meta = PcVaultExport.meta(s.ref, s.size)
        val file = SealedSource.SealedFile(id, meta, s.size) { from -> Sources.open(c, s.ref, from) }
        try {
            BackupKeys.saveMeta(c, id, meta)
            recorded(file, hashes, halt)
        } catch (e: Exception) {
            hashes.delete(id); BackupKeys.dropMeta(c, id)
            // It is changing right now, or can't be read: next time. Anything else is this session's trouble.
            if (e is ChunkHashes.Changed || e is IOException) return null
            throw e
        }
        return BackupIndex.FileRec(file.idHex, s.size, s.mod, meta.size, gen) to file
    }

    private fun offer(ix: BackupIndex, hashes: ChunkHashes, seg: String, can: Boolean, files: Map<String, SealedSource.SealedFile>, key: Held?,
                      onChange: (DeskSealed.State) -> Unit): DeskSealed.Offer {
        val id = TransferMath.unhex(seg)!!
        if (can && key != null) {
            val pieces = ix.piecesIn(seg)
            val src = SealedSource.segment(id, pieces, files, key::copy, hashes, segment = segment)
            return DeskSealed.Offer(seg, STORE, segment, source = src, onChange = onChange)
        }
        // It can't be made again now: what the PC has is only named, not sent or checked again. With its
        // own record damaged, no hash the PC could tell is taken for the right one.
        val sha = hashes.log(id).sentSha(TransferMath.slices(segment)) ?: "0".repeat(64)
        return DeskSealed.Offer(seg, STORE, segment, sha256 = sha, check = null, kind = DeskEvents.Kind.SEALED, onChange = onChange)
    }

    /** The whole-file hash of a video's plain bytes, from the hashes recorded before it was sealed. */
    private fun plainHash(hashes: ChunkHashes, f: BackupIndex.FileRec): String? {
        val log = hashes.log(TransferMath.unhex(f.id)!!)
        val n = TransferMath.sealedRange(f.size, f.metaLen + TransferMath.TAG).chunks
        if (log.damaged || log.plainCount != n) return null
        return TransferMath.listHashHex((0 until n).map { log.plain(it)!! })
    }

    /**
     * Segments sent on earlier nights are checked again in turn (§3.3): [ROLL] a night at most, two
     * ranges each, so over a few weeks every one is. One that doesn't hold is sent again as a new one.
     */
    private fun roll(d: DeskPairing.Device, ix: BackupIndex, hashes: ChunkHashes, seen: Map<String, Seen?>, files: Map<String, SealedSource.SealedFile>, key: Held, halt: () -> Boolean): End {
        val now = wall()
        if (ix.rolledAt in 1..now && now - ix.rolledAt < BackupStatus.DUE_MS) return End.DONE
        val can = ix.servable(seen.filterValues { it != null }.keys)
        val turn = synchronized(ix) { ix.segs.filterKeys { it in can }.entries.sortedBy { it.value.checked }.take(ROLL).map { it.key } }
        var bad = false
        for (s in turn) {
            if (halt()) return End.STOPPED
            sealed.offer(d, offer(ix, hashes, s, true, files, key) {})
            try {
                if (sealed.challenge(d, STORE, s, ROLL_RANGES)) {
                    val until = mono() + DeskSealed.verifyMs(segment)
                    while (mono() < until && !halt()) { val st = sealed.state(d.id, STORE, s) ?: break; if (st.verified || st.failure != null) break; Thread.sleep(tickMs) }
                }
                val st = sealed.state(d.id, STORE, s) ?: continue
                when {
                    st.verified -> { ix.verified(s, wall()); ix.save(c) }
                    st.failure == "changed" -> { lose(ix, st.changed!!); bad = true }
                    st.failure == "challenge" -> { synchronized(ix) { ix.failed(s); ix.prune() }; ix.save(c); bad = true }
                }
            } finally { sealed.withdraw(d.id, STORE, s) }
        }
        ix.rolledAt = now
        ix.save(c)
        if (bad) state(d) { it.pending = true }
        return if (bad) End.STOPPED else End.DONE
    }

    /* ---------- a plan, driven ---------- */

    /** A file of the plan and how its check stands. */
    private class Item(val offer: DeskSealed.Offer, val reuse: Boolean = false) {
        /** When its open challenge runs out (0: none is open). */
        @Volatile var asked = 0L
        var wrong = 0
        var wasWrong = false
        fun ok(st: DeskSealed.State?): Boolean = st != null && st.failure == null && (if (st.stored || !reuse) st.stored && st.verified else true)
    }

    @Volatile private var current: Pair<BackupPlan, List<Item>>? = null
    /** What a commit does once every file of its part is checked (true: done). */
    @Volatile private var onPublic: () -> Unit = {}
    @Volatile private var onChain: () -> Boolean = { false }
    /** The file that changed in place under the plan just driven, if one did. */
    private var changedNow: String? = null
    /** The segment the PC asked for because it has it no more, and which can't be made again. */
    private var goneNow: String? = null

    /** Offers [plan]'s files, tells the PC, and checks what it reports until every part is committed or can't be now. */
    private fun drive(d: DeskPairing.Device, plan: BackupPlan, items: List<Item>, halt: () -> Boolean): End {
        changedNow = null; goneNow = null
        plan.touched = mono()
        items.forEach { sealed.offer(d, it.offer) }
        current = plan to items
        events.post(d, "backup.due", JSONObject().put("setId", plan.setId).put("keep", plan.keep), DeskEvents.Kind.PUBLIC, key = DUE)
        try {
            var away = 0L
            while (true) {
                if (synchronized(plan) { plan.over }) return End.DONE
                if (halt()) return End.STOPPED
                val now = mono()
                if (events.online(d.id)) away = 0L else if (away == 0L) away = now else if (now - away >= AWAY_MS) return End.UNREACHABLE
                var full = false
                /** One the PC has, whose check is still to end. */
                var ending = false
                if (now - plan.touched >= idleMs) return if (items.any { sealed.state(d.id, STORE, it.offer.id)?.failure == "pc_full" }) End.PC_FULL else End.FAILED
                for (i in items) {
                    val st = sealed.state(d.id, STORE, i.offer.id) ?: continue
                    when (st.failure) {
                        null -> {}
                        "changed" -> { changedNow = st.changed; return End.FAILED }
                        "gone" -> { goneNow = i.offer.id; return End.FAILED }
                        "pc_full" -> { full = true; continue }
                        // A wrong answer: the PC drops the file and sends for it again, a few times.
                        "challenge" -> { if (!i.wasWrong) { i.wasWrong = true; if (++i.wrong >= DeskSealed.MAX_TRIES) return End.FAILED }; continue }
                        else -> return End.FAILED
                    }
                    i.wasWrong = false
                    if (st.stored && !st.verified) ending = true
                    if (st.stored && !st.verified && now >= i.asked) {
                        i.asked = now + DeskSealed.verifyMs(i.offer.size)
                        // It may take a while, sealing again up to 8 MiB; its state says how it went.
                        sealed.challenge(d, STORE, i.offer.id)
                        break
                    }
                    if (!st.stored || st.verified) i.asked = 0L
                }
                // What it did take counts, so it isn't sent again.
                if (full && !ending) return End.PC_FULL
                Thread.sleep(tickMs)
            }
        } finally {
            current = null
            events.cancel(d.id, DUE)
            items.forEach { i -> if (changedNow == null) changedNow = sealed.state(d.id, STORE, i.offer.id)?.changed; sealed.withdraw(d.id, STORE, i.offer.id) }
        }
    }

    /* ---------- what the routes ask ---------- */

    fun planFor(deviceId: String, setId: String): BackupPlan? =
        current?.first?.takeIf { it.deviceId == deviceId && it.setId == setId }?.also { it.touched = mono() }

    /** The PC commits [setId]'s public part. True: it's committed; false: not all checked yet; null: no such set. */
    fun commitPublic(d: DeskPairing.Device, setId: String): Boolean? {
        val (plan, items) = current ?: return known(d, setId)
        if (plan.setId != setId || plan.deviceId != d.id || plan.public == null) return known(d, setId)
        synchronized(plan) {
            plan.touched = mono()
            if (plan.publicDone) return true
            if (!items.filter { it.offer.id == plan.public.recordsId || it.offer.id == plan.public.sealedId }.all { it.ok(sealed.state(d.id, STORE, it.offer.id)) }) return false
            if (runCatching { onPublic() }.isFailure) return false
            plan.publicDone = true
            return true
        }
    }

    /** A set committed before, whose answer the PC never got. */
    private fun known(d: DeskPairing.Device, setId: String): Boolean? {
        val ix = index(d) ?: return false
        return if (synchronized(ix) { setId in ix.sets }) true else null
    }

    /** The PC commits the chain [chainId], as [commitPublic]. */
    fun commitChain(d: DeskPairing.Device, chainId: String): Boolean? {
        if ((index(d) ?: return false).committed?.chain?.id == chainId) return true
        val (plan, items) = current ?: return null
        if (plan.deviceId != d.id || plan.chain?.chainId != chainId) return null
        synchronized(plan) {
            plan.touched = mono()
            if (plan.chainDone) return true
            val mine = plan.chain.segments.mapTo(HashSet()) { it.segId }
            if (!items.filter { it.offer.id in mine }.all { it.ok(sealed.state(d.id, STORE, it.offer.id)) }) return false
            if (!runCatching { onChain() }.getOrDefault(false)) return false
            plan.chainDone = true
            return true
        }
    }

    /* ---------- what the PC has ---------- */

    /** A backup on the PC: its date, its plain records when they're there ([recordsId]), and its sealed records file. */
    data class SetLine(val setId: String, val created: Long, val recordsId: String?, val recordsSize: Long, val recordsSha: String?, val sealedId: String)
    /** What `/v1/backup/inventory` says; [adopted]: another phone's backups, by its name. Newest first. */
    data class Inventory(val sets: List<SetLine>, val freeBytes: Long, val adopted: String?) {
        /** Could the PC look? It leaves the free space out when its backups folder can't be opened (a disk unplugged, say): then no set in the list means nothing. */
        val there: Boolean get() = freeBytes >= 0

        companion object {
            fun parse(o: JSONObject): Inventory {
                val a = o.getJSONArray("sets")
                val sets = List(a.length()) { i ->
                    val s = a.getJSONObject(i)
                    val r = s.optJSONObject("records")
                    val sealed = s.getString("sealedRecords")
                    require(TransferMath.validId(sealed) && (r == null || TransferMath.validId(r.getString("fileId"))))
                    SetLine(s.getString("setId").take(64), s.getLong("created"), r?.getString("fileId"), r?.getLong("size") ?: 0, r?.getString("sha256"), sealed)
                }
                return Inventory(sets, o.optLong("freeBytes", -1), o.optJSONObject("adopted")?.optString("label")?.let(app.videobrowser.player.desk.DeskMath::cleanName))
            }
        }
    }

    /** This phone's own backups on the PC, and another phone's it lets this one read. As last told. */
    @Volatile var own: Inventory? = null; private set
    @Volatile var other: Inventory? = null; private set

    fun inventory(d: DeskPairing.Device, v: Inventory) {
        if (v.adopted != null) { other = v; return }
        own = v
        if (!v.there) return
        BackupStatus.setDates(c, v.sets.map { it.created })
        val ix = index(d) ?: return
        BackupIndex.kept(c, ix, v.sets.mapTo(HashSet()) { it.setId })
        runCatching { ix.save(c) }
    }

    /** Asks the PC what it has, and waits for it: false when it doesn't say. */
    fun ask(d: DeskPairing.Device, halt: () -> Boolean): Boolean {
        own = null; other = null
        events.post(d, "backup.list", JSONObject(), DeskEvents.Kind.PUBLIC, key = "backup.list")
        val until = mono() + ASK_MS
        while (own == null) { if (halt() || mono() >= until) return false; Thread.sleep(tickMs) }
        // Another phone's, when the owner said so on the PC, come right after.
        val more = mono() + OTHER_MS
        while (other == null && mono() < more && !halt()) Thread.sleep(minOf(tickMs, 100))
        return true
    }

    companion object {
        const val STORE = "backup"
        private const val DUE = "backup.due"
        /** About this many segments (2 GiB) make one chain, so most windows commit something. */
        const val BATCH = 8
        /** The PC looks for the phone once a minute. */
        const val COME_MS = 3L * 60_000
        /** A 256 MiB segment over slow Wi-Fi, read back and hashed, is well inside this. */
        const val IDLE_MS = 6L * 60_000
        const val AWAY_MS = 60_000L
        private const val QUIET_MS = 10L * 60_000
        const val ASK_MS = 60_000L
        private const val OTHER_MS = 2_000L
        const val ROLL = 16
        const val ROLL_RANGES = 2
        private const val MAX_CHANGED = 5

        @Volatile private var made: BackupHub? = null
        /** The phone's one, for the registry and the tasks. */
        fun get(c: Context): BackupHub = made ?: synchronized(this) {
            made ?: BackupHub(c.applicationContext, DeskEvents.shared, DeskSealed.shared, DeskUpload.shared).also { made = it }
        }
        internal fun installForTest(h: BackupHub?) { made = h }
    }
}

/** 📼 Private videos as the backups read them: the file itself, from any offset. */
internal object Sources {
    /** How many bytes [ref] has now and when it last changed, or null when it can't be read. */
    fun measure(c: Context, ref: VideoRef): Pair<Long, Long>? = runCatching {
        val u = Uri.parse(ref.uri)
        if (u.scheme == "file") {
            val f = File(u.path!!)
            return if (f.isFile && f.canRead()) f.length() to f.lastModified() else null
        }
        val size = c.contentResolver.openFileDescriptor(u, "r")!!.use { it.statSize }
        if (size < 0) return null
        // The gallery tells seconds, a document milliseconds; whatever it is, a new value means "look again".
        val mod = runCatching {
            val col = if (u.authority == "media") "date_modified" else "last_modified"
            c.contentResolver.query(u, arrayOf(col), null, null, null)?.use { q -> if (q.moveToFirst() && !q.isNull(0)) q.getLong(0) else null }
        }.getOrNull() ?: ref.modified
        size to mod
    }.getOrNull()

    fun open(c: Context, ref: VideoRef, from: Long): InputStream {
        val u = Uri.parse(ref.uri)
        val i: FileInputStream = if (u.scheme == "file") FileInputStream(File(u.path!!)) else
            android.os.ParcelFileDescriptor.AutoCloseInputStream(c.contentResolver.openFileDescriptor(u, "r") ?: throw IOException("can't be read"))
        try { if (from > 0) i.channel.position(from) } catch (e: IOException) { i.close(); throw e }
        return i
    }
}
