package app.videobrowser.player.offload

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import app.videobrowser.player.backup.BackupStatus
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.KeepCheck
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.desk.PhoneLibrary
import app.videobrowser.player.offload.OffloadIndex.Entry
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.transfer.Verifier
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * 📦 Keeps videos only on the store PC (docs/ROADMAP-5.md §13): copies them there, has them checked,
 * and follows what the PC says of them. The phone's own file is deleted by [OffloadDelete] alone, and
 * comes back by [BringBack].
 *
 * **Public videos only.** A private one is never in a plan, a count, an answer or a notification; that
 * the PC may see when one is played isn't agreed (ROADMAP-5 §16, Q2). Every way in goes through
 * [isPublic] or `Store.isPrivate`: that is where a sealed kind would join.
 */
class OffloadHub(
    context: Context,
    val events: DeskEvents,
    val sealed: DeskSealed,
    val upload: DeskUpload,
    /** The store PC, while one is picked and paired. */
    val pc: () -> DeskPairing.Device?,
    val index: OffloadIndex,
    private val wall: () -> Long = System::currentTimeMillis,
    /** Milliseconds since the phone started, asleep or not: no clock the owner can set. */
    val mono: () -> Long = android.os.SystemClock::elapsedRealtime,
    /** How long the PC may take to come, and how long nothing may move. */
    private val comeMs: Long = 60_000,
    private val idleMs: Long = 120_000,
    private val tickMs: Long = 200,
    /** How long the PC may read a file of so many bytes before it deletes it (it keeps what it read for 15 minutes). */
    private val readMs: (Long) -> Long = { (it / 10_000).coerceAtMost(15 * 60_000L) },
) {
    val c: Context = context.applicationContext ?: context

    /** How a run ended. */
    enum class End { DONE, STOPPED, UNREACHABLE, PC_FULL, STALLED, FAILED }

    /** Told on any thread when something here changed. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    init { index.changed = { tell() } }
    internal fun tell() = listeners.forEach { runCatching { it() } }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-offload").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    /** Runs [f] later, off the main thread, one at a time. */
    internal fun later(f: () -> Unit) { worker.execute { runCatching(f) } }

    fun now(): Long = wall()

    /** 🗑 What deletes the phone's own files. */
    val delete: OffloadDelete by lazy { OffloadDelete(this) }
    val back: BringBack by lazy { BringBack(this) }

    /* ---------- 🔒 what may go ---------- */

    private val library = PhoneLibrary(c)
    @Volatile private var rev = 0
    private val seen = ConcurrentHashMap<String, Pair<Any, Boolean>>()

    /** Another number whenever the Store changed. */
    internal fun storeChanged() { rev++ }

    /** May the PC have [ref] as it is now? Cheap enough to ask between two pieces of a stream. */
    fun isPublic(ref: VideoRef): Boolean {
        if (Store.isPrivate(ref.key)) return false
        val at = listOf(rev, Prefs.hiddenFolders, ref.folder)
        seen[ref.uri]?.let { (when_, ok) -> if (when_ == at) return ok }
        return library.isPublic(ref).also { if (seen.size > 5_000) seen.clear(); seen[ref.uri] = at to it }
    }

    /** May a screen or notice outside the private area tell of [e]? One kept only on the PC has no file here to look at. */
    fun mayShow(e: Entry): Boolean = if (e.onPcOnly) !Store.isPrivate(e.ref.key) && !(e.ref.folder.isNotEmpty() && e.ref.folder in Prefs.hiddenFolders) else isPublic(e.ref)

    fun shown(): List<Entry> = index.all().filter(::mayShow)

    /** Deletions still to be confirmed that such a screen may tell of: none that is, or could be told to be, a private video's. */
    fun shownDrops(): List<OffloadIndex.Drop> {
        val l = index.drops().filter { !it.quiet }
        if (l.isEmpty()) return l
        val private = Store.all(Store.Viewer(private = true, decoy = false)).filter { Store.isPrivate(it.ref.key) }.mapTo(HashSet()) { it.ref.size }
        return l.filter { it.size !in private }
    }

    /**
     * The owner chose [refs] to be kept only on the PC. Copies nothing by itself. How many were taken:
     * a private video, one from another place than the phone's gallery, or one already on its way isn't.
     */
    fun choose(refs: List<VideoRef>): Int {
        val d = pc() ?: return 0
        var n = 0
        val ok = index.edit {
            n = 0
            for (r in refs) {
                if (!r.onPhone || r.size <= 0 || !OffloadFiles.inGallery(r) || !isPublic(r)) continue
                val e = entries.firstOrNull { it.ref.key == r.key }
                if (e != null) {
                    // 📲 Brought back, and to go again: the PC still has it.
                    if (e.state != State.BACK || e.fp != d.fp) continue
                    // What it answered back then says nothing of now.
                    withdraw(e)
                    // Once it was asked to delete that copy, only a new one counts.
                    if (retired(e.id)) { letGo(e, wall(), chosen = false); put(Entry(index.newId(), r, d.fp, d.name)) }
                    else put(e.copy(ref = r, state = State.OFFERED, proof = "", problem = null, tries = 0))
                } else if (entries.size < OffloadIndex.MAX) put(Entry(index.newId(), r, d.fp, d.name))
                else continue
                n++
            }
        }
        return if (ok) n else 0
    }

    /** The owner changed their mind before the phone's file went: it stays, and the PC's copy goes. */
    fun keepOnPhone(id: String): Boolean {
        val e = index.get(id) ?: return true
        if (e.onPcOnly) return false
        withdraw(e)
        return index.edit { this[id]?.takeIf { !it.onPcOnly }?.let { letGo(it, wall(), chosen = false) } }
    }

    /** After [Entry.problem] `failed` or `changed`: again from the start. [oldGoes]: the owner said the PC's copy of the older file may go. */
    fun again(id: String, oldGoes: Boolean): Boolean {
        val e = index.get(id)?.takeIf { !it.onPcOnly && it.problem != null } ?: return false
        withdraw(e)
        return renew(e, 0, oldGoes)
    }

    private fun withdraw(e: Entry) {
        passed.remove(e.id)
        device(e.fp)?.let { sealed.withdraw(it.id, STORE, e.id) }
    }

    /** [e] under a new id: what the PC has under the old one goes, as long as the phone's file is the same ([askDrops]) or the owner said so. */
    private fun renew(e: Entry, tries: Int, chosen: Boolean, problem: String? = null): Boolean = index.edit {
        val x = this[e.id] ?: return@edit
        if (x.onPcOnly) return@edit
        letGo(x, wall(), chosen)
        val d = pc()
        put(Entry(index.newId(), x.ref, d?.fp ?: x.fp, d?.name ?: x.pc, tries = tries, problem = problem))
    }

    /* ---------- 📋 what the PC asks ---------- */

    /** The paired PC with fingerprint [fp], the store PC or another. */
    fun device(fp: String): DeskPairing.Device? = pc()?.takeIf { it.fp == fp } ?: others().firstOrNull { it.fp == fp }
    /** For tests: the paired PCs. */
    @Volatile internal var others: () -> List<DeskPairing.Device> = { BackupStatus.pcs(c) }

    /** How many lists were taken in, in this run of the app. */
    private val lists = AtomicInteger()
    /** How many had come when the PC last asked for the plan; -1: not since [ask]. */
    @Volatile private var planned = -1
    @Volatile private var heard: Pair<String, OffloadInventory>? = null
    /** What the PC [fp] last listed in this run of the app. */
    fun listed(fp: String): OffloadInventory? = heard?.takeIf { it.first == fp }?.second

    fun plan(d: DeskPairing.Device): JSONObject {
        moving()
        val mine = index.all().filter { it.fp == d.fp }
        val items = mine.filter { it.state == State.OFFERED && it.problem != "changed" && isPublic(it.ref) }.take(OffloadIndex.MAX)
        items.forEach { offer(d, it, again = false) }
        val inv = listed(d.fp)
        planned = lists.get()
        return OffloadPlan.json(items, d.midKey, mine.filter { it.expected }.map { it.id },
            // Heard, written down, and nothing here relies on it.
            inv?.deleted.orEmpty().filter { index.get(it) == null && index.drop(it) == null },
            inv?.forgotten.orEmpty().filter { index.get(it) == null && index.drop(it) == null })
    }

    /** The video the PC may fetch as [id] right now, or null. */
    fun serve(d: DeskPairing.Device, id: String): Entry? =
        index.get(id)?.takeIf { it.fp == d.fp && it.state == State.OFFERED && it.problem != "changed" && isPublic(it.ref) }

    @Volatile private var movedAt = 0L
    /** The PC asked for something, or bytes went. */
    internal fun moving() { movedAt = mono() }

    private fun offer(d: DeskPairing.Device, e: Entry, again: Boolean) {
        if (!again && sealed.state(d.id, STORE, e.id) != null) return
        sealed.offer(d, DeskSealed.Offer(e.id, STORE, e.ref.size, sha256 = e.sha, check = Verifier.plain(e.ref.size) { pos, len ->
            runCatching { OffloadFiles.open(c, e.ref.uri).use { it.bytes(pos, len) } }.getOrNull()
        }, onChange = { moving() }))
    }

    /** Takes what the PC says it has. False when it couldn't be written down. */
    fun inventory(d: DeskPairing.Device, v: OffloadInventory): Boolean = synchronized(hearing) { hear(d, v) }
    private val hearing = Any()

    private fun hear(d: DeskPairing.Device, v: OffloadInventory): Boolean {
        moving()
        var old = false
        val gone = ArrayList<Entry>()
        var adrift = false
        val ok = index.edit {
            old = false; gone.clear(); adrift = false
            val m = mark(d.fp)
            // Sent before one that is here already.
            if (m != null && (v.epoch in m.over || (v.epoch == m.epoch && v.seq <= m.seq))) { old = true; return@edit }
            val name = OffloadIndex.Mark(v.epoch, v.seq, if (m == null || m.epoch == v.epoch) m?.over.orEmpty() else (m.over + m.epoch).takeLast(100))
            mark(d.fp, name)
            var strange = 0
            for (f in v.files) {
                val e = this[f.id]
                if (e == null) {
                    // Not the bytes that were to be deleted: the PC won't, and is asked no more.
                    drop(f.id)?.let { if (it.fp == d.fp) put(it.copy(said = f.state, foreign = if (f.sha != null) !TransferMath.sameHex(f.sha, it.sha) else it.foreign)) }
                    if (drop(f.id) != null) continue
                    // 🖥 A saved video names it and the index doesn't (this phone's list was lost, or a backup was restored).
                    val at = Store.storedAt("${VideoRef.STORED_SCHEME}${f.id}")
                    if (at?.private == true) continue
                    if (at != null && at.ref.size == f.size) put(Entry(f.id, at.ref, d.fp, d.name, State.MOVED, sha = f.sha.orEmpty(), said = f.state, saidIn = name.name))
                    else if (f.state in OffloadInventory.THERE) strange++
                    continue
                }
                if (e.fp != d.fp) continue
                val sha = e.sha.ifEmpty { f.sha?.takeIf { f.state == OffloadInventory.OK }.orEmpty() }
                // Other bytes than the phone sent, whatever it calls them.
                val other = f.sha != null && sha.isNotEmpty() && !TransferMath.sameHex(f.sha, sha)
                val state = if (other && f.state in OffloadInventory.THERE) OffloadInventory.DAMAGED else f.state
                put(e.copy(sha = sha, said = state, saidIn = name.name, foreign = if (f.sha != null) other else e.foreign,
                    // It turned up: the owner gave up something lost, not this.
                    givenUp = e.givenUp && state !in OffloadInventory.THERE && !other))
            }
            strangers = strange
            // Only what the phone let go of: anything else it is said to have deleted was never asked for.
            for (id in v.deleted) if (drop(id) != null) remove(id) else update(id) { it.copy(said = OffloadInventory.MISSING, saidIn = name.name) }
            for (id in v.forgotten) {
                this[id]?.takeIf { it.givenUp }?.let { gone += it; if (it.said == OffloadInventory.AWAY) adrift = true }
                // That is the end of a deletion too: there was nothing to delete, or nobody waits for it any more.
                drop(id)?.takeIf { it.fp == d.fp }?.let { remove(id); if (it.said == OffloadInventory.AWAY && !it.quiet) adrift = true }
            }
        }
        if (!ok) return false
        if (old) return true
        if (adrift) c.getSharedPreferences("offload", Context.MODE_PRIVATE).edit().putBoolean(ADRIFT, true).apply()
        // An event the PC hasn't picked up yet may ask for what isn't wanted any more.
        for (f in v.files) if (index.get(f.id)?.givenUp == false || index.drop(f.id)?.foreign == true) { events.cancel(d.id, "forget:$STORE:${f.id}"); events.cancel(d.id, "delete:$STORE:${f.id}") }
        // Given up, and the PC let go too: what was saved of it goes now, and only then does the PC hear that the phone knows.
        for (e in gone) if (forgetRecord(e)) index.edit { remove(e.id) }
        heard = d.fp to v
        lists.incrementAndGet()
        OffloadNotice.update(c, index)
        tell()
        return true
    }

    /** What was saved of a stored video, dropped for good because the owner said so. True once that is on disk. */
    private fun forgetRecord(e: Entry): Boolean {
        Store.get(e.ref.key)?.ref?.takeIf { it.storedId == e.id }?.let { Store.forget(listOf(it)) }
        return Store.saveNow()
    }

    /** The owner chose, in a dialog of its own, to delete [id] for good: the PC's copy, and what was saved with it. */
    fun deleteForGood(id: String): Boolean {
        val e = index.get(id) ?: return false
        if (e.state == State.LEAVING) return false
        withdraw(e)
        // The PC's copy may go only once that is written down as the owner's choice; the record after it.
        if (!index.edit { this[id]?.let { letGo(it, wall(), chosen = true) } }) return false
        if (e.state == State.MOVED) forgetRecord(e)
        return true
    }

    /** The owner gives up a video the PC can't find. It leaves the library when the PC has heard it. */
    fun giveUp(id: String): Boolean = index.edit { update(id) { if (it.state == State.MOVED && it.said !in OffloadInventory.THERE) it.copy(givenUp = true) else it } }
    /** The owner doesn't wait any longer for the PC to delete [id]: it is asked to let go of it instead, wherever it is. */
    fun stopWaiting(id: String): Boolean = index.drop(id)?.foreign == false && index.edit { drop(id)?.takeIf { !it.foreign }?.let { put(it.copy(quit = true)) } }

    /** The PC has something else under [id], and does nothing it is asked about it: the owner takes it off the phone's list. */
    fun dropForeign(id: String): Boolean {
        val e = index.get(id)
        if (e == null) return index.drop(id)?.foreign == true && index.edit { drop(id)?.takeIf { it.foreign }?.let { remove(id) } }
        if (!e.foreign || e.state != State.MOVED || !forgetRecord(e)) return false
        return index.edit { remove(id) }
    }

    /** A video the PC let go of may still be on a drive that isn't connected: said until the owner has [seenAdrift]. */
    fun adrift(): Boolean = c.getSharedPreferences("offload", Context.MODE_PRIVATE).getBoolean(ADRIFT, false)
    fun seenAdrift() { c.getSharedPreferences("offload", Context.MODE_PRIVATE).edit().remove(ADRIFT).apply(); tell() }

    fun dontGiveUp(id: String): Boolean {
        index.get(id)?.let { e -> device(e.fp)?.let { events.cancel(it.id, "forget:$STORE:$id") } }
        return index.edit { update(id) { it.copy(givenUp = false) } }
    }

    /* ---------- 🧹 keeping up with the phone ---------- */

    private val known = ConcurrentHashMap<String, Pair<String, String>>()

    /** A file on this phone, public or private, that is [sha] byte for byte: read whole, unless it was in this run and hasn't changed since. */
    internal fun twin(first: VideoRef?, size: Long, sha: String, stop: () -> Boolean = { false }): VideoRef? {
        if (sha.isEmpty()) return null
        val leaving = index.all().filter { it.state == State.LEAVING }.mapTo(HashSet()) { it.ref.uri }
        fun good(r: VideoRef): Boolean {
            // On its way out itself.
            if (r.uri in leaving || OffloadGuard.going(c, r.uri)) return false
            if (KeepCheck.fileProblem(c, r) != null) return false
            if (OffloadFiles.stampTells(r)) known[r.uri]?.let { (stamp, s) -> if (s == sha && stamp == OffloadFiles.stamp(c, r)) return true }
            val stamp = OffloadFiles.same(c, r, sha, stop) ?: return false
            known[r.uri] = stamp to sha
            return true
        }
        val tried = HashSet<String>()
        fun look(l: Sequence<VideoRef>) = l.filter { it.onPhone && it.size == size && tried.add(it.uri) }.firstOrNull { !stop() && good(it) }
        return look(listOfNotNull(first).asSequence())
            ?: look((Store.all(Store.Viewer(private = false, decoy = false)) + Store.all(Store.Viewer(private = true, decoy = false))).asSequence().map { it.ref })
            ?: look(MediaRepo.load(c).asSequence())
    }

    /** What changed on the phone meanwhile: videos hidden, files changed, saved data put back. Off the main thread. */
    fun tidy(stop: () -> Boolean = { false }) {
        if (!Store.loaded) return
        // 🔒 Of a video that became private nothing stays by name.
        if (index.drops().any { it.ref != null && Store.isPrivate(it.ref.key) }) index.edit { drops.forEach { x -> if (x.ref != null && Store.isPrivate(x.ref.key)) put(x.copy(ref = null, quiet = true)) } }
        for (e in index.all()) {
            if (stop()) return
            when {
                e.state == State.LEAVING -> Unit // [OffloadDelete.settle]
                e.state == State.MOVED -> relink(e)
                // 🔒 Hidden: out of the plan already ([serve]). The PC's copy goes only because the phone has the video itself.
                !isPublic(e.ref) -> {
                    withdraw(e)
                    if (e.sha.isEmpty()) index.edit { if (this[e.id]?.state == e.state) remove(e.id) }
                    else if (twin(e.ref, e.ref.size, e.sha, stop) != null && !isPublic(e.ref)) index.edit { this[e.id]?.takeIf { !it.onPcOnly }?.let { letGo(it, wall(), chosen = false, quiet = true) } }
                }
                e.state == State.WAITING || e.problem == "changed" -> Unit
                else -> {
                    val now = OffloadFiles.stamp(c, e.ref)
                    if (now.isEmpty() || now == e.stamp || now == e.proof) Unit
                    else {
                        val same = OffloadFiles.same(c, e.ref, e.sha, stop)
                        if (stop()) return
                        if (same != null) index.edit { update(e.id) { it.copy(stamp = same) } }
                        else if (KeepCheck.fileProblem(c, e.ref) == null || OffloadFiles.row(c, e.ref.uri).where == OffloadFiles.Where.PRESENT) {
                            // The PC's copy is of the file as it was: the owner decides about it.
                            withdraw(e)
                            index.edit { update(e.id) { it.copy(problem = "changed", proof = "") } }
                        }
                    }
                    // The PC's copy went bad or missing while the phone has the video: sent again.
                    if (e.state == State.CHECKED && (e.said == OffloadInventory.DAMAGED || e.said == OffloadInventory.MISSING) && index.get(e.id)?.problem == null) { withdraw(e); renew(e, e.tries + 1, false) }
                }
            }
        }
    }

    /** A video kept only on the PC is in the library, at its address there (a backup restored since may not know). */
    private fun relink(e: Entry) {
        // Back out of Recently deleted.
        if (e.sha.isNotEmpty() && !Store.isPrivate(e.ref.key) && e.ref.onPhone && OffloadFiles.row(c, e.ref.uri).where == OffloadFiles.Where.PRESENT && returned(e, e.ref)) return
        val at = e.ref.asStored(e.id)
        val r = Store.get(e.ref.key)
        if (r != null && (r.ref.uri == at.uri || Store.isPrivate(e.ref.key))) return
        if (r != null && r.ref.isStored) return
        if (Store.inBin(e.ref.key)) return
        // Its file is on the phone after all (back from Recently deleted, or copied there): see [returned].
        if (r != null && KeepCheck.fileProblem(c, r.ref) == null) { returned(e, r.ref); return }
        if (r != null && OffloadFiles.row(c, r.ref.uri).where.let { it != OffloadFiles.Where.GONE && it != OffloadFiles.Where.TRASHED }) return
        Store.batch {
            if (!Store.isPrivate(e.ref.key)) { if (r == null) Store.touch(at) else Store.relocate(r.ref, at, private = false) }
        }
        if (r == null) runCatching { Store.saveNow() }
    }

    /** [file] on the phone is the video kept on the PC: it plays from here again, and the PC's copy stays until the owner says. */
    internal fun returned(e: Entry, file: VideoRef): Boolean {
        val stamp = OffloadFiles.same(c, file, e.sha) ?: return false
        var done = false
        Store.batch {
            val r = Store.get(e.ref.key)?.ref
            if (!Store.isPrivate(e.ref.key) && (r == null || r.storedId == e.id || r.uri == file.uri)) {
                if (r?.uri != file.uri) Store.relocate(e.ref.asStored(e.id), file, private = false)
                done = true
            }
        }
        return done && Store.saveNow() && index.edit { update(e.id) { it.copy(ref = file, state = State.BACK, stamp = stamp, proof = "", into = "") } }
    }

    /** A video renamed or moved on the phone: the index follows. */
    internal fun relocated(from: VideoRef, to: VideoRef) {
        if (to.isStored && !from.isStored) return
        index.edit {
            entries.firstOrNull { e -> if (from.isStored) from.storedId == e.id && to.isStored else local(e, from) }?.let { e ->
                put(e.copy(ref = if (to.isStored) e.ref.copy(name = to.name) else to))
            }
            if (!to.isStored) drops.firstOrNull { it.ref?.uri == from.uri }?.let { put(it.copy(ref = to)) }
        }
    }
    private fun local(e: Entry, from: VideoRef) = !e.onPcOnly && e.ref.uri == from.uri

    /**
     * Asks the PC to delete what is to go (offload-rules D1 to D4): again and again until an inventory
     * says it is deleted, and each time only if that is still right. A mailbox drops what was picked up,
     * so nothing asked for now is left lying there to be done later. Which deletions it asked for.
     *
     * Before each question it is on disk that the id is retired, and that VB Player leaves the phone's file
     * alone for a while ([OffloadGuard]): closing the app in between changes nothing.
     */
    fun askDrops(d: DeskPairing.Device, stop: () -> Boolean = { false }): Set<String> {
        // Nobody there to hear it: said when the PC comes, if it is right then.
        if (!events.online(d.id)) return emptySet()
        var n = 0
        val asked = HashSet<String>()
        for (x in index.drops()) {
            if (x.fp != d.fp || stop()) continue
            val key = "delete:$STORE:${x.id}"
            if (x.foreign || x.quit) events.cancel(d.id, key)
            if (x.foreign) continue
            if (x.quit) {
                if (n++ < AT_ONCE) { asked += x.id; events.post(d, "store.forget", body(x.id, x.sha), DeskEvents.Kind.PUBLIC, ASK_MS, key = "forget:$STORE:${x.id}") }
                continue
            }
            // 🔒 Being moved into the vault: its file there is the reason, once it's there.
            if (n >= AT_ONCE || (x.quiet && Vault.busy())) { events.cancel(d.id, key); continue }
            val file = if (x.chosen) null else twin(null, x.size, x.sha, stop)
            if (!x.chosen && (if (file != null) !OffloadGuard.hold(c, file.uri) else !newer(d, x))) {
                events.cancel(d.id, key); if (!stop() && file == null) revive(d, x); continue
            }
            if (!index.edit { retire(x.id) } || index.drop(x.id) == null) { events.cancel(d.id, key); continue }
            n++
            asked += x.id
            if (file != null) watch(d, x.id, file) else watched.remove(x.id)
            events.post(d, "store.delete", body(x.id, x.sha), DeskEvents.Kind.PUBLIC, ASK_MS, key = key)
        }
        for (e in index.all()) if (e.givenUp && e.fp == d.fp && n++ < AT_ONCE) events.post(d, "store.forget", body(e.id, e.sha), DeskEvents.Kind.PUBLIC, ASK_MS, key = "forget:$STORE:${e.id}")
        return asked
    }

    /** The PC has the same video under a newer id too, that it proved to have when the phone's file went, and says now that it is good (offload-rules S12, d). */
    private fun newer(d: DeskPairing.Device, x: OffloadIndex.Drop): Boolean {
        val last = listed(d.fp) ?: return false
        val m = index.mark(d.fp)?.takeIf { it.epoch == last.epoch && it.seq == last.seq } ?: return false
        return index.all().any { e ->
            e.fp == d.fp && e.state == State.MOVED && e.checkedAt > 0 && !index.retired(e.id) && !e.foreign && !e.givenUp && TransferMath.sameHex(e.sha, x.sha) &&
                e.said == OffloadInventory.OK && e.saidIn == m.name && last.files.any { it.id == e.id && it.state == OffloadInventory.OK && TransferMath.sameHex(it.sha, x.sha) }
        }
    }

    /**
     * No file on the phone is [x]'s video any more, and the PC still has it: that copy is relied on again, whether or not
     * it was asked to delete it. The owner is then asked whether to keep it there ([OffloadDelete.keepOnPc]). Not when they
     * deleted the video themselves in VB Player.
     */
    private fun revive(d: DeskPairing.Device, x: OffloadIndex.Drop) {
        val v = x.ref ?: return
        if (x.quiet || x.said.isEmpty() || x.said == OffloadInventory.MISSING || Store.get(v.key) == null || Store.inBin(v.key) || Store.isPrivate(v.key)) return
        if (OffloadGuard.going(c, v.uri)) return
        if (OffloadFiles.row(c, v.uri).where.let { it != OffloadFiles.Where.GONE && it != OffloadFiles.Where.TRASHED }) return
        val done = index.edit {
            if (drop(x.id) == null) return@edit
            val other = entries.firstOrNull { it.ref.key == v.key }
            if (other != null && (other.expected || other.onPcOnly)) return@edit
            // Chosen again meanwhile, and its file is gone before it was copied.
            other?.let { withdraw(it); letGo(it, wall(), chosen = false) }
            revive(x, v, d.name)
        }
        if (done) OffloadNotice.update(c, index)
    }

    /** Which file each deletion that was asked for a moment ago relies on, and how it was then. */
    private val watched = ConcurrentHashMap<String, Triple<VideoRef, String, Long>>()
    @Volatile private var watching: ContentObserver? = null

    /** Takes [id]'s deletion back if [file] is deleted or changed in another app before the PC heard of it. */
    private fun watch(d: DeskPairing.Device, id: String, file: VideoRef) {
        watched[id] = Triple(file, OffloadFiles.stamp(c, file), mono())
        synchronized(watched) {
            if (watching != null) return
            val o = object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(self: Boolean) { later { look(d) } } }
            runCatching { c.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, o); watching = o }
        }
        Handler(Looper.getMainLooper()).postDelayed({ later { look(d) } }, ASK_MS + 1_000)
    }

    private fun unwatch() = synchronized(watched) { watching?.let { runCatching { c.contentResolver.unregisterContentObserver(it) } }; watching = null }

    /** Is what each asked deletion relies on still there? What isn't is taken back. */
    internal fun look(d: DeskPairing.Device) {
        for ((id, f) in watched) {
            val key = "delete:$STORE:$id"
            if (index.drop(id) == null || mono() - f.third >= ASK_MS) { watched.remove(id); continue }
            if (KeepCheck.fileProblem(c, f.first) != null || OffloadFiles.stamp(c, f.first) != f.second) { events.cancel(d.id, key); watched.remove(id) }
        }
        if (watched.isEmpty()) unwatch()
    }

    private fun body(id: String, sha: String) = JSONObject().put("store", STORE).put("fileId", id).put("sha256", sha)

    /* ---------- 📤 copying ---------- */

    private val turn = ReentrantLock()
    private val asking = Any()

    /** When each file last answered a challenge right, in this run of the app: by [mono]. */
    private val passed = ConcurrentHashMap<String, Long>()

    /** Did [id]'s copy answer a challenge less than an hour ago? */
    fun fresh(id: String): Boolean = passed[id]?.let { mono() - it in 0 until FRESH_MS } == true

    /** What was read of a file whose hashing was stopped, by id, and the file's stamp then. */
    private val partly = HashMap<String, Pair<String, ArrayList<ByteArray>>>()

    /** Is there anything for the store PC to do? Cheap. */
    fun due(): Boolean = runCatching {
        val fp = pc()?.fp ?: return false
        index.drops().any { it.fp == fp && !it.foreign } || index.all().any { it.fp == fp && (it.givenUp || it.state == State.LEAVING || (it.problem == null && (it.state == State.WAITING || it.state == State.OFFERED || (it.state == State.CHECKED && it.proof.isEmpty())))) }
    }.getOrDefault(false)

    /** Waits for the store PC. Null when it is there, else how it ended. */
    internal fun come(d: DeskPairing.Device, stop: () -> Boolean): End? {
        val until = mono() + comeMs
        while (!events.online(d.id)) {
            if (stop() || pc()?.id != d.id) return End.STOPPED
            if (mono() >= until) return End.UNREACHABLE
            Thread.sleep(tickMs)
        }
        return null
    }

    /** Asks the PC for its list as it is now, and waits for it. False when none came. */
    internal fun ask(d: DeskPairing.Device, stop: () -> Boolean): Boolean {
        // One that comes after it read the plan: a list sent just before this was asked says nothing of now.
        planned = -1
        due(d)
        val until = mono() + comeMs
        while (planned < 0 || lists.get() == planned) { if (stop() || mono() >= until) return false; Thread.sleep(tickMs) }
        return true
    }

    private fun due(d: DeskPairing.Device) { events.post(d, "offload.due", JSONObject(), DeskEvents.Kind.PUBLIC, key = "offload.due") }

    /** What was asked of the PC, or waits for its word: has it been heard? */
    private fun waiting(fp: String) = index.all().any { it.fp == fp && (it.givenUp || (it.state == State.LEAVING && it.problem == null)) }

    /** Copies what was chosen to the PC and has it checked, until all of it is, [stop], or nothing moves any more. One at a time. */
    fun copy(stop: () -> Boolean): End {
        while (!turn.tryLock(tickMs, java.util.concurrent.TimeUnit.MILLISECONDS)) if (stop()) return End.STOPPED
        try {
            val d = pc() ?: return End.FAILED
            val halt = { stop() || pc()?.id != d.id }
            // Chosen for another PC, and not there yet (or only there beside the phone's own): this one gets it from the start.
            for (e in index.all()) if (e.fp != d.fp && e.state in BEFORE) renew(e, 0, false)
            tidy(halt)
            for (e in index.all()) if (e.state == State.WAITING && e.problem == null && e.fp == d.fp) { if (halt()) return End.STOPPED; read(e, halt) }
            come(d, halt)?.let { return it }
            var last = mono()
            val asked = askDrops(d, halt)
            // With nothing else to do, its list is what this is for: what it has, what it deleted.
            ask(d, halt)
            delete.settle(reach = true, halt)
            if (asked.isNotEmpty() || waiting(d.fp)) {
                // The deletions and the list cross each other: another one says what came of them.
                val until = mono() + comeMs
                val open = { index.drops().filter { it.id in asked && it.said !in NOT_HERE } }
                // It reads the whole file first, and drops a question it held for 2 minutes: for a big one it is asked again at that pace.
                val long = mono() + comeMs + (open().maxOfOrNull { readMs(it.size) } ?: 0)
                while (!halt()) {
                    val l = open()
                    if (mono() >= until && (l.none { it.said in OffloadInventory.THERE } || mono() >= long)) break
                    if (l.isEmpty() && !waiting(d.fp)) break
                    if (l.isNotEmpty() && mono() - last >= ASK_MS) { if (askDrops(d, halt).isNotEmpty()) last = mono() }
                    Thread.sleep(tickMs)
                }
            }
            var told: Set<String> = emptySet()
            moving()
            while (true) {
                if (halt()) return End.STOPPED
                val open = index.all().filter { it.fp == d.fp && it.state == State.OFFERED && it.problem != "changed" && isPublic(it.ref) }
                val checked = index.all().filter { it.fp == d.fp && it.state == State.CHECKED && it.proof.isEmpty() && it.problem == null && isPublic(it.ref) }
                if (open.isEmpty() && checked.isEmpty()) return End.DONE
                open.forEach { offer(d, it, again = false) }
                val ids = open.mapTo(HashSet()) { it.id }
                if (!told.containsAll(ids)) { due(d); told = ids }
                var did = false
                for (e in open) { if (halt()) return End.STOPPED; did = step(d, e, halt) || did }
                for (e in checked) { if (halt()) return End.STOPPED; prove(e, halt); did = true }
                if (did) { moving(); continue }
                if (mono() - movedAt >= idleMs) return if (open.any { index.get(it.id)?.problem == "pc_full" }) End.PC_FULL else End.STALLED
                Thread.sleep(tickMs)
            }
        } finally { turn.unlock() }
    }

    /** Reads all of [e]'s file for the first time. */
    private fun read(e: Entry, stop: () -> Boolean) {
        if (!isPublic(e.ref)) return
        val r = Store.get(e.ref.key)?.ref?.takeIf { it.onPhone && OffloadFiles.inGallery(it) } ?: e.ref
        val row = OffloadFiles.row(c, r.uri)
        val stamp = row.stamp
        val sha = if (KeepCheck.fileProblem(c, r) != null || row.where != OffloadFiles.Where.PRESENT || stamp.isEmpty()) null else runCatching {
            val done = partly[e.id]?.takeIf { it.first == stamp }?.second ?: ArrayList<ByteArray>().also { partly[e.id] = stamp to it }
            OffloadFiles.open(c, r.uri).use { OffloadFiles.hash(it, r.size, done, stop) } ?: return
        }.getOrNull()
        partly.remove(e.id)
        if (sha == null) { index.edit { update(e.id) { it.copy(problem = "unreadable") } }; return }
        // Written to meanwhile: read again next time.
        if (OffloadFiles.stamp(c, r) != stamp) return
        index.edit { update(e.id) { if (it.state == State.WAITING) it.copy(ref = r, state = State.OFFERED, sha = sha, stamp = stamp, path = row.path, taken = row.taken, mime = row.mime) else it } }
    }

    /** Where the PC is with [e], and what follows. True when something was done. */
    private fun step(d: DeskPairing.Device, e: Entry, stop: () -> Boolean): Boolean {
        val s = sealed.state(d.id, STORE, e.id) ?: return false
        return when {
            s.failure == "pc_full" -> { if (e.problem != "pc_full") index.edit { update(e.id) { it.copy(problem = "pc_full") } }; false }
            s.failure == "failed" || s.failure == "challenge" -> {
                withdraw(e)
                // Another id each time: the PC may hold something else under this one.
                renew(e, e.tries + 1, false, problem = if (e.tries + 1 >= TRIES) "failed" else null)
                index.all().firstOrNull { it.ref.key == e.ref.key && it.state == State.WAITING && it.problem == null }?.let { read(it, stop) }
                true
            }
            s.stored && !s.verified -> {
                when (challenge(d, e, renewed = false, stop)) {
                    true -> index.edit { update(e.id) { if (it.state == State.OFFERED) it.copy(state = State.CHECKED, checkedAt = wall(), problem = null, tries = 0) else it } }
                    null -> if (sealed.state(d.id, STORE, e.id)?.failure == "unreadable") tidy(stop)
                    false -> Unit
                }
                true
            }
            s.stored && s.verified -> index.edit { update(e.id) { if (it.state == State.OFFERED) it.copy(state = State.CHECKED, checkedAt = wall(), problem = null) else it } }
            e.problem == "pc_full" && s.failure == null -> index.edit { update(e.id) { it.copy(problem = null) } }
            else -> false
        }
    }

    /**
     * Has the PC prove that it holds [e] now, one file at a time. True when it did; false when its answer was
     * wrong; null when there was none. [renewed]: offered again first, so only an answer to this one counts.
     */
    internal fun challenge(d: DeskPairing.Device, e: Entry, renewed: Boolean = true, stop: () -> Boolean = { false }): Boolean? = synchronized(asking) {
        if (renewed) offer(d, e, again = true)
        if (!sealed.challenge(d, STORE, e.id)) return null
        val until = mono() + DeskSealed.verifyMs(e.ref.size) + 5_000
        while (true) {
            val s = sealed.state(d.id, STORE, e.id) ?: return null
            if (s.verified) { passed[e.id] = mono(); return true }
            if (s.failure != null && s.failure != "pc_full") { passed.remove(e.id); return if (s.failure == "challenge") false else null }
            if (stop() || mono() >= until) return null
            Thread.sleep(minOf(tickMs, 50))
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    /** The phone's own file read again whole, after the PC said it has it: what [OffloadDelete] needs. */
    internal fun prove(e: Entry, stop: () -> Boolean = { false }): Boolean {
        val stamp = OffloadFiles.same(c, e.ref, e.sha, stop)
        if (stamp == null) {
            if (!stop()) {
                if (KeepCheck.fileProblem(c, e.ref) == null) { withdraw(e); index.edit { update(e.id) { it.copy(problem = "changed", proof = "") } } }
                else index.edit { update(e.id) { it.copy(problem = "unreadable", proof = "") } }
            }
            return false
        }
        return index.edit { update(e.id) { if (it.state == State.CHECKED || it.state == State.LEAVING) it.copy(proof = stamp, stamp = stamp) else it } }
    }

    /** Has every one of [ids] (all if empty) that is checked ready to be deleted here: a challenge and a whole read now. How many are. */
    fun confirm(ids: Set<String>, stop: () -> Boolean): Pair<End, Int> {
        val d = pc() ?: return End.FAILED to 0
        tidy(stop)
        come(d, stop)?.let { return it to 0 }
        // Its word as it is now, not as it was hours ago.
        ask(d, stop)
        var n = 0
        for (id in ids) {
            if (stop()) return End.STOPPED to n
            val e = index.get(id)?.takeIf { it.state == State.CHECKED && it.fp == d.fp && it.problem == null && isPublic(it.ref) } ?: continue
            if (index.retired(id)) continue
            if (!fresh(id) && challenge(d, e, stop = stop) != true) {
                if (sealed.state(d.id, STORE, id)?.failure == "challenge") { withdraw(e); renew(e, e.tries + 1, false) }
                continue
            }
            if (!(OffloadFiles.stampTells(e.ref) && e.proof.isNotEmpty() && OffloadFiles.stamp(c, e.ref) == e.proof) && !prove(e, stop)) continue
            n++
        }
        return End.DONE to n
    }

    /** For tests: waits until what was put off is done. */
    internal fun awaitForTest() { worker.submit {}.get(30, java.util.concurrent.TimeUnit.SECONDS) }

    companion object {
        private const val ADRIFT = "adrift"
        /** The PC can't get at it now: its answer may take weeks. */
        internal val NOT_HERE = setOf(OffloadInventory.AWAY, OffloadInventory.ELSEWHERE, OffloadInventory.UNKNOWN)
        const val STORE = "offload"
        /** A challenge older than this proves nothing any more. */
        const val FRESH_MS = 60 * 60_000L
        /** How many deletions are asked for at once: a mailbox holds 256 events. */
        const val AT_ONCE = 32
        private const val ASK_MS = 2 * 60_000L
        private const val TRIES = 3
        /** The phone's own file is there, and nothing of it was deleted yet. */
        private val BEFORE = setOf(State.WAITING, State.OFFERED, State.CHECKED)

        @Volatile private var shared: OffloadHub? = null

        /** The phone's one. */
        fun get(context: Context): OffloadHub = shared ?: synchronized(this) {
            shared ?: context.applicationContext.let { app ->
                OffloadHub(app, DeskEvents.shared, DeskSealed.shared, DeskUpload.shared, { BackupStatus.storePc(app) }, OffloadIndex(OffloadIndex.file(app)))
            }.also { shared = it }
        }

        /** Tests only: [hub] is the phone's one from now on (null: a new one is made when asked). */
        internal fun installForTest(hub: OffloadHub?) { shared = hub }

        private val started = AtomicBoolean()

        /** When the app starts, once (after `PrivacyShift.start` and `StoredRepo.start`). */
        fun start(context: Context) {
            val app = context.applicationContext ?: context
            if (!started.compareAndSet(false, true)) return
            (app as? android.app.Application)?.let(OffloadInUse::start)
            wire(app)
        }

        internal fun wire(app: Context) {
            StoredRepo.index = OffloadIndex.Lazy { get(app).index }
            MediaOpener.stored = OffloadSource { get(app) }
            Store.addListener { shared?.storeChanged() }
            Store.addRelocateListener { from, to -> get(app).run { later { relocated(from, to) } } }
            PrivacyShift.register(object : PrivacyShift.Step {
                override val name = "offload"
                // Out of the plan at once ([serve]); what is left of it here goes when its file was looked at.
                override fun becamePrivate(context: Context, keys: Set<String>) { get(app).run { storeChanged(); if (index.all().any { it.ref.key in keys } || index.drops().any { it.ref != null && it.ref.key in keys }) later { tidy(); pc()?.let { askDrops(it) } } } }
                override fun becamePublic(context: Context, keys: Set<String>) { get(app).storeChanged() }
                override fun renamed(context: Context, fromKey: String, toKey: String) = Unit
            })
            // Whatever Android's question left unanswered when the app was last closed.
            if (OffloadIndex.file(app).isFile) android.os.Handler(android.os.Looper.getMainLooper()).post {
                Store.init(app)
                get(app).run { later { delete.settle(); tidy(); OffloadNotice.update(c, index) } }
            }
        }
    }
}
