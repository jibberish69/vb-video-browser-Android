package app.videobrowser.desk.background

import app.videobrowser.desk.J
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.store.AdoptFolder
import app.videobrowser.desk.store.BackupPlan
import app.videobrowser.desk.store.BackupStore
import app.videobrowser.desk.store.BlobLink
import app.videobrowser.desk.store.BlobStore
import app.videobrowser.desk.store.StoreSettings
import app.videobrowser.desk.store.SyncFolders
import app.videobrowser.player.transfer.core.PackMath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 💾 The PC's half of the phone's backups (ROADMAP-5 §3). It owns five of the mailbox's event types:
 *
 * - `backup.due`: reads the plan, fetches the **public part** (the records and the sealed records
 *   file) and commits it, then the segments of the **private chain** the PC doesn't have, and
 *   commits that. The two never wait for each other's success. A window that closes in the middle
 *   costs nothing: the next one carries on from what is here.
 * - `backup.list`: sends the inventory (as after each commit, and when the phone is reached).
 * - `verify` and `fetch`: answers from the store's files. Later items (videos moved off the phone)
 *   add their own kind of file with [serve]; the folder's one lock is held here ([open]).
 * - `store.delete`: goes to whoever has that kind of file ([onDelete]).
 *
 * After a window, and when VB Desk starts, the folder is brought to its fixed 20 GiB of segments
 * with filler ([BackupStore.makeFiller]).
 *
 * **What the screen may know** ([view]) is the public part only: that a private chain exists, how
 * far it is, or that it failed is never in it, never logged, and never told apart by a message.
 */
class BackupWorker(
    private val home: Path,
    private val client: () -> PhoneClient?,
    private val phone: () -> PairedPhone?,
    private val sealerFor: () -> Sealer = Sealer::forThisPc,
    private val sync: SyncFolders = SyncFolders(),
    private val settings: StoreSettings = StoreSettings(home),
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val openBlob: (Path) -> BlobStore = { BlobStore.open(it) },
    private val segment: Long = PackMath.SEGMENT,
    private val fillerSegments: Int = BackupStore.FILLER_SEGMENTS,
    /** How long a commit may wait for the phone's own checks (`409`) before the window is left. */
    private val commitWaitMs: Long = 5 * 60_000L,
    /** Moves a phone's folder in one step (fails onto another disk, and while a file in it is open). */
    private val rename: (Path, Path) -> Unit = { a, b -> Files.move(a, b, StandardCopyOption.ATOMIC_MOVE) },
    /** Runs the filler (its own quiet thread; at once in tests). */
    private val quietly: (() -> Unit) -> Unit = { f -> Thread(f, "vbdesk-filler").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() } },
) : AutoCloseable {
    /** What stands in the way of backups, said on the screen. None of it depends on private things. */
    enum class Trouble(val text: String) {
        NONE(""),
        SYNCED(SyncFolders.PAUSED),
        FULL("This PC is out of space for backups. VB Desk keeps a fixed 20 GB for them: free some space, or choose a folder on another disk."),
        LOCKED("Another VB Desk is using the backups folder."),
        KEYSTORE("Windows couldn't unlock VB Desk's protected key store. Backups wait until it can."),
        DISK("The backups folder can't be read or written."),
    }

    /** One line of the list. */
    data class Line(val setId: String, val created: Long)

    data class View(
        val folder: String = "",
        val sets: List<Line> = emptyList(),
        /** The public part is being fetched now. */
        val working: Boolean = false,
        val trouble: Trouble = Trouble.NONE,
        /** The other phone's backups the phone reads now: that phone's name. */
        val adopted: String? = null,
        val adoptedLast: Long = 0,
        /** What came of the owner's last tap. */
        val notice: String? = null,
    )

    private val flow = MutableStateFlow(View())
    val view: StateFlow<View> = flow

    private val lock = Any()
    @Volatile private var opened: Pair<String, BackupStore>? = null
    private var other: Pair<String, BackupStore>? = null
    private val locators = ConcurrentHashMap<String, (String) -> String?>()
    /** Files of the plan at hand whose challenge the phone refused: fetched again (ids only, never shown). */
    private val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val current: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val filling = AtomicBoolean()
    private val busy = AtomicBoolean()
    /** Files of the folder being read for the phone (`fetch`, `verify`), outside any window. Goes up under [lock]. */
    private val reading = AtomicInteger()
    /** How far the adopted folder's plain records were sent, from their start on. Under [lock]. */
    private var recordsSent = 0L
    @Volatile private var closed = false

    /** Takes the event types this owns. */
    fun register(bg: Background) {
        bg.own("backup.due") { run(it.body.str("setId")) }
        bg.own("backup.list") { list() }
        bg.own("verify") { verify(it) }
        bg.own("fetch") { fetch(it) }
        bg.own("store.delete") { e -> storeDelete(e.body) { e.held.fresh() } }
    }

    /** Another item's files in the same folder (`offload`): [locate] gives a file's path in the store. */
    fun serve(store: String, locate: (String) -> String?) { locators[store] = locate }

    private val removers = ConcurrentHashMap<String, (JsonObject, () -> Boolean) -> Unit>()

    /** What to do when the phone says it is done with a file of [store] (`store.delete`, given its id). One for each kind. */
    fun onDelete(store: String, gone: (String) -> Unit) { onDeleteAsked(store) { b, _ -> gone(b.str("fileId")) } }

    /** [onDelete] for a kind that needs the event's other fields too (its `sha256`), and to know whether it still holds (rule S13: [Mailbox.Held.fresh]). */
    fun onDeleteAsked(store: String, gone: (JsonObject, () -> Boolean) -> Unit) { removers[store] = gone }

    /** The one owner of `store.delete`: each kind of file has its own [onDelete]; a kind nobody has is left alone. */
    internal fun storeDelete(body: JsonObject, fresh: () -> Boolean = { true }) { removers[body.str("store")]?.invoke(body, fresh) }

    /* ---------- the folder ---------- */

    private fun adopter(): AdoptFolder = AdoptFolder(home, settings, sealerFor(), now)

    private fun openAt(dir: Path): BackupStore {
        val blob = openBlob(dir)
        return try { BackupStore(blob, sealerFor(), now, segment, fillerSegments) } catch (e: Exception) { blob.close(); throw e }
    }

    /**
     * The phone's store, opened (and its folder locked) once and kept until the phone changes.
     * With [make] false, null when there's no folder yet. The other item that keeps files here
     * uses this same one. Null, and the reason in [view], when it can't be used.
     */
    fun open(make: Boolean = false): BackupStore? = synchronized(lock) {
        val p = phone()
        if (closed || p == null) { shut(); return null }
        val dir = settings.phoneDir(p.fp)
        opened?.let { (d, s) -> if (d == dir.toString()) return s else shut() }
        if (!make && !Files.isDirectory(dir)) return null
        try {
            openAt(dir).also {
                opened = dir.toString() to it
                gone = null
                // What kept it from opening is over; what that attempt had wanted to do is done now.
                if (flow.value.trouble in OPENING) { trouble(Trouble.NONE); if (!busy.get()) topUp() }
            }
        } catch (e: Exception) { trouble(why(e)); null }
    }

    /** Where the folder of the phone [fp] is, or would be. */
    fun folder(fp: String): Path = settings.phoneDir(fp)

    /**
     * [open], for another item's work, which asks more: when the folder's drive was pulled out, or the folder
     * moved away, while it was open, it is closed, and opened anew once it is there. A backup at
     * work with it isn't disturbed: null until it is done.
     */
    fun live(make: Boolean = false): BackupStore? = synchronized(lock) {
        val o = opened
        if (o != null && !o.second.blob.alive()) {
            if (busy.get()) return null
            shut()
            gone = o.first
        }
        open(make)
    }

    /** The folder [live] found gone and closed; until it is open again backups say nothing about what is in it. */
    private var gone: String? = null

    /** Why a file of another item's can't be had (`X-VB-Error`), by store. */
    private val reasons = ConcurrentHashMap<String, (String) -> String>()

    /** [why] says what is known of a file of [store] that a `fetch` didn't get; "missing" for the others. */
    fun explain(store: String, why: (String) -> String) { reasons[store] = why }

    private fun reason(e: Mailbox.Event): String = reasons[e.body.str("store")]?.invoke(e.body.str("fileId")) ?: "missing"

    /**
     * [f] with the phone's folder ([live]), for work of another item that reads or writes there for long:
     * the folder isn't moved while it runs, so it stops soon once its second argument says false (the
     * owner wants the folder moved, the phone changed, or VB Desk quits). Null when it can't be used.
     */
    fun <T> using(make: Boolean = false, f: (BackupStore, () -> Boolean) -> T): T? {
        val s = synchronized(lock) { live(make)?.also { reading.incrementAndGet() } } ?: return null
        try { return f(s) { !closed && opened?.second === s } } finally { reading.decrementAndGet() }
    }

    /** The synced-folder check (§1.7), at every start and window: false pauses everything that writes. */
    private fun allowed(): Boolean {
        val ok = sync.allowed(settings.base)
        if (!ok) trouble(Trouble.SYNCED) else if (flow.value.trouble == Trouble.SYNCED) trouble(Trouble.NONE)
        return ok
    }

    private fun shut() {
        opened?.second?.close(); opened = null
        other?.second?.close(); other = null
    }

    private fun adopted(): BackupStore? = synchronized(lock) {
        val p = phone() ?: return null
        val a = adopter().active(p.fp)
        other?.let { (d, s) -> if (d == a?.from) return s else { s.close(); other = null } }
        if (a == null) return null
        runCatching { openAt(settings.base.resolve(a.from)) }.getOrNull()?.also { other = a.from to it }
    }

    private fun why(e: Throwable): Trouble = when (e) {
        is BlobStore.Locked -> Trouble.LOCKED
        is BlobStore.Full -> Trouble.FULL
        is Sealer.Broken -> Trouble.KEYSTORE
        else -> if (sealerFor() is Sealer.Unavailable) Trouble.KEYSTORE else Trouble.DISK
    }

    /* ---------- a window ---------- */

    /** `backup.due`: a whole window's work, on the event's own lane. */
    internal fun run(setId: String) {
        val c = client() ?: return
        val p = phone() ?: return
        if (!BackupPlan.validId(setId) || !allowed()) return
        // The owner may be moving the folder just now.
        var waits = 30
        while (!busy.compareAndSet(false, true)) { if (closed || waits-- == 0) return; sleep(1_000) }
        try {
            val a = c.call("GET", "/v1/backup/plan?setId=$setId", background = true)
            if (a.status != 200) return
            val plan = J.parse(a.text)?.let(BackupPlan::parse)?.takeIf { it.setId == setId } ?: return
            val store = open(make = true) ?: return
            finishUnanswered(c, store, setId)
            refused.clear()
            current += listOf(plan.recordsId, plan.sealedId) + plan.chain?.segments.orEmpty().map { it.segId }
            store.begin(plan)
            makeRoom(store)
            runCatching { adopter().seen(p.fp, p.name) }
            try { publicPart(c, store, plan) } catch (e: FileSystemException) { trouble(Trouble.DISK); throw e }
            // What goes wrong with the private chain itself is the phone's to say, in its private area.
            try { plan.chain?.let { privatePart(c, store, setId, it) } } catch (e: Exception) { if (e is Sealer.Broken) throw e }
        } catch (_: IOException) {
            // The window closed, or the phone left: the next window carries on.
        } catch (e: Exception) {
            trouble(why(e))
        } finally {
            current.clear()
            busy.set(false)
            refresh()
            topUp()
        }
    }

    /**
     * On a full disk filler goes until a segment fits, before the phone would hear of a full PC.
     * Done for every plan, whatever is in it: a folder with fewer segments than usual then says
     * the disk is full, never that private video came, and the owner's own backup always fits.
     */
    private fun makeRoom(store: BackupStore) { while (store.blob.free() < BlobStore.MIN_FREE + segment && store.giveUpFiller()) Unit }

    private fun publicPart(c: PhoneClient, store: BackupStore, plan: BackupPlan) {
        if (store.committed(plan.setId)) return
        flow.update { it.copy(working = true) }
        try {
            val get = { only: Set<String>? ->
                var r: BlobLink.Pulled? = null
                if (only == null || plan.sealedId in only) r = pull(c, store, "/v1/sealed/${plan.sealedId}?store=$BACKUP", BackupStore.sealed(plan.sealedId), plan.sealedSize, plan.sealedId)
                if ((r == null || r is BlobLink.Pulled.Verified) && (only == null || plan.recordsId in only)) {
                    r = pull(c, store, "/v1/backup/records?setId=${plan.setId}", BackupStore.next(plan.recordsId), plan.recordsSize, plan.recordsId)
                }
                if (r is BlobLink.Pulled.Full) trouble(Trouble.FULL)
                r is BlobLink.Pulled.Verified
            }
            // Fetched before, its commit never answered: the phone may name it as its last set now.
            val fetched = plan.setId in store.unanswered() && store.locate(plan.sealedId) != null && store.locate(plan.recordsId) != null
            if (!fetched && !get(null)) return
            store.askedPublic(plan.setId, true)
            when (val r = commit(c, publicBody(plan.setId), setOf(plan.sealedId, plan.recordsId), get)) {
                is Commit.Done -> { store.commitPublic(plan.setId, r.keep); trouble(Trouble.NONE); refresh(); inventory(c) }
                Commit.No -> store.askedPublic(plan.setId, false)
                Commit.Unknown -> {}
            }
        } finally { flow.update { it.copy(working = false) } }
    }

    /** Nothing here reaches the screen, whatever happens. */
    private fun privatePart(c: PhoneClient, store: BackupStore, setId: String, chain: BackupPlan.Chain) {
        val get = fun(only: Set<String>?): Boolean {
            var left = 0
            var failing = 0
            for (s in chain.segments) {
                if (if (only != null) s.segId !in only else s.reuse && store.hasSegment(s.segId)) continue
                if (!allowed()) return false
                makeRoom(store)
                when (pull(c, store, "/v1/sealed/${s.segId}?store=$BACKUP", BackupStore.seg(s.segId), segment, s.segId)) {
                    is BlobLink.Pulled.Verified -> { store.landed(s.segId); failing = 0 }
                    BlobLink.Pulled.Full -> return false
                    // One segment that can't be had doesn't hold up the others; the chain waits for it.
                    else -> { left++; if (++failing >= MAX_FAILING) return false }
                }
            }
            return left == 0
        }
        if (!get(null)) return
        store.askedPrivate(chain.chainId, true)
        val b = J.obj("setId" to setId, "part" to "private", "chainId" to chain.chainId).toString()
        when (commit(c, b, chain.segments.map { it.segId }.toSet(), get)) {
            is Commit.Done -> { store.commitPrivate(chain.chainId); inventory(c) }
            Commit.No -> store.askedPrivate(chain.chainId, false)
            Commit.Unknown -> {}
        }
    }

    /** One file, tried again after a dropped connection (it resumes); the last failure is thrown. */
    private fun pull(c: PhoneClient, store: BackupStore, path: String, rel: String, size: Long, id: String): BlobLink.Pulled =
        again { BlobLink(c, store.blob) { _, _ -> null }.pull(path, rel, size, BACKUP, id) }
            // A file the phone didn't give leaves an empty `.part` behind: not kept.
            .also { if (it !is BlobLink.Pulled.Verified && store.blob.partSize(rel) == 0L && !store.blob.exists(rel)) store.blob.delete(rel) }

    private fun <T> again(f: () -> T): T {
        var tries = 0
        while (true) {
            try { return f() } catch (e: IOException) {
                if (closed || e is PhoneClient.Away || ++tries >= TRIES) throw e
                sleep(1_000L shl tries)
            }
        }
    }

    private sealed class Commit {
        class Done(val keep: Int?) : Commit()
        object No : Commit()
        /** Sent, and never answered: the phone may have committed it. */
        object Unknown : Commit()
    }

    private fun publicBody(setId: String) = J.obj("setId" to setId, "part" to "public").toString()

    /**
     * `POST /v1/backup/commit`, again while the phone still checks the files (`409`); those whose
     * check it refused meanwhile ([refused]) are fetched again with [get], at most
     * [BlobLink.MAX_PULLS] times.
     */
    private fun commit(c: PhoneClient, body: String, ids: Set<String>, get: (Set<String>?) -> Boolean): Commit {
        val until = now() + commitWaitMs
        var pause = 500L
        var refetched = 0
        var lost = 0
        while (true) {
            val a = try { c.call("POST", "/v1/backup/commit", body.toByteArray(Charsets.UTF_8), background = true) } catch (e: IOException) {
                if (closed || e is PhoneClient.Away || ++lost >= TRIES) return Commit.Unknown
                sleep(1_000L shl lost); continue
            }
            when {
                a.status == 200 -> return Commit.Done(J.parse(a.text)?.int("keep", 0)?.takeIf { it in 1..BackupPlan.MAX_KEEP })
                a.status == 409 && a.code == "conflict" -> {
                    val bad = refused.filter { it in ids }.toSet()
                    if (bad.isNotEmpty()) {
                        if (++refetched >= BlobLink.MAX_PULLS) return Commit.No
                        refused -= bad
                        if (!get(bad)) return Commit.No
                    }
                }
                a.status == 429 || a.status >= 500 -> {}
                // Unknown to the phone now; after a lost answer that may mean committed and gone.
                else -> return if (lost > 0) Commit.Unknown else Commit.No
            }
            if (now() >= until) return if (a.status == 409) Commit.No else Commit.Unknown
            sleep(pause)
            pause = (pause * 2).coerceAtMost(10_000)
        }
    }

    /** Sets whose commit was never answered: asked once more, before the phone's new plan. */
    private fun finishUnanswered(c: PhoneClient, store: BackupStore, except: String) {
        for (id in store.unanswered()) {
            if (id == except) continue
            val a = c.call("POST", "/v1/backup/commit", publicBody(id).toByteArray(Charsets.UTF_8), background = true)
            if (a.status == 200) store.commitPublic(id) else store.askedPublic(id, false)
        }
    }

    /* ---------- the inventory ---------- */

    /**
     * What is here, for the phone's list of dates: its own folder's sets, then, while the owner
     * lets it read another phone's, those with `adopted`. The last status.
     */
    private fun inventory(c: PhoneClient): Int {
        val own = open()
        // Its drive was pulled out: that doesn't mean there are no backups.
        if (own == null && phone()?.let { settings.phoneDir(it.fp).toString() == gone } == true) throw IOException("The folder isn't here now")
        var status = post(c, own, null)
        val p = phone() ?: return status
        val a = adopter().active(p.fp) ?: return status
        adopted()?.let { status = post(c, it, a) }
        return status
    }

    private fun post(c: PhoneClient, store: BackupStore?, a: AdoptFolder.Adoption?): Int {
        val latest = store?.hasLatest() ?: false
        val sets = store?.sets().orEmpty().mapIndexed { i, s ->
            val o = J.obj(
                "setId" to s.setId, "created" to s.created,
                "records" to J.obj("fileId" to s.recordsId, "size" to s.recordsSize, "sha256" to s.sha256),
                "sealedRecords" to s.sealedId,
            )
            // The owner deleted the set the plain records came with: this one has only sealed ones.
            if (i == 0 && !latest) JsonObject(o - "records") else o
        }
        val o = LinkedHashMap<String, JsonElement>(J.obj("sets" to sets))
        if (store != null) o += J.obj("freeBytes" to store.blob.free())
        if (a != null) o += J.obj("adopted" to J.obj("label" to a.label, "last" to a.last))
        return c.call("POST", "/v1/backup/inventory", JsonObject(o).toString().toByteArray(Charsets.UTF_8), background = true).status
    }

    /** `backup.list`: the phone wants the dates. */
    internal fun list() { client()?.let(::inventory); refresh() }

    /** The phone was reached (VB Desk's status turned to connected): the inventory goes, when the phone knows backups. */
    fun connected() = quietly {
        runCatching {
            val c = client()
            if (c != null && serves(c)) inventory(c)
        }
    }

    private fun serves(c: PhoneClient): Boolean =
        J.parse(c.call("GET", "/v1/hello", background = true).text)?.strings("features")?.contains("backup") == true

    /* ---------- 🔍 checks and fetches (sealed events: never shown, never logged) ---------- */

    /** The store that has the file an event names, and its path there. */
    private fun find(e: Mailbox.Event): Pair<BlobStore, String>? {
        val id = e.body.str("fileId")
        if (e.body.str("store") != BACKUP) {
            val rel = locators[e.body.str("store")]?.invoke(id) ?: return null
            // A folder that can't be opened (it takes no writes) can still be read.
            return (live()?.blob ?: phone()?.let { BlobStore.reader(folder(it.fp)) })?.let { it to rel }
        }
        val own = open()
        own?.locate(id)?.let { return own.blob to it }
        val o = adopted() ?: return null
        return o.locate(id)?.let { o.blob to it }
    }

    /** [f] with the file [e] names, which [alone] waits for: its folder can't move while it's read. */
    private fun <T> reading(e: Mailbox.Event, f: (Pair<BlobStore, String>?) -> T): T {
        val file = synchronized(lock) { find(e).also { reading.incrementAndGet() } }
        try { return f(file) } finally { reading.decrementAndGet() }
    }

    internal fun fetch(e: Mailbox.Event) {
        val c = client() ?: return
        val done = reading(e) { f -> f?.let { it to BlobLink(c, it.first) { _, _ -> it.second }.fetch(e) { reason(e) } } }
        if (done != null) {
            val (file, status) = done
            if (status in 200..299) sent(e, file.first, file.second)
            return
        }
        val reqId = e.body.str("reqId").takeIf(BlobLink::validReqId) ?: return
        c.call("POST", "/v1/put/$reqId", ByteArray(0), headers = listOf("X-VB-Error" to reason(e)), contentType = "application/octet-stream", background = true)
    }

    /** The phone took this range: once that is all of the adopted folder's plain records, it's written down. */
    private fun sent(e: Mailbox.Event, blob: BlobStore, rel: String) = synchronized(lock) {
        if (rel != BackupStore.LATEST || other?.second?.blob !== blob) return@synchronized
        val total = blob.size(rel) ?: return@synchronized
        val start = e.body.long("start", -1)
        if (start == 0L) recordsSent = 0
        if (start !in 0..recordsSent) return@synchronized
        recordsSent = maxOf(recordsSent, e.body.long("end", -1) + 1)
        if (recordsSent >= total) { recordsSent = 0; phone()?.let { adopter().restored(it.fp) } }
    }

    internal fun verify(e: Mailbox.Event) {
        val c = client() ?: return
        val status = reading(e) { f ->
            (f?.first ?: opened?.second?.blob)?.let { store -> BlobLink(c, store) { _, _ -> f?.second }.verify(e) }
        } ?: return
        val id = e.body.str("fileId")
        // Not what the phone sent: fetched again before the commit. A file of an earlier backup
        // stays (nothing better is on offer).
        if (status == 409 && e.body.str("store") == BACKUP && id in current) { open()?.bad(id); refused += id }
    }

    /* ---------- filler ---------- */

    /** Brings the folder to its fixed number of segments, one at a time, quietly. */
    internal fun topUp() {
        quietly {
            val s = open()
            if (s != null && filling.compareAndSet(false, true)) try {
                val go = { !closed && opened?.second === s }
                if (s.fillerMissing() > 0) {
                    while (go() && allowed() && s.makeFiller(go)) Unit
                    if (s.fillerMissing() == 0 && flow.value.trouble == Trouble.FULL) trouble(Trouble.NONE)
                }
            } catch (e: Exception) {
                if (!closed) trouble(why(e))
            } finally { filling.set(false) }
        }
    }

    /* ---------- 🖥 the screen ---------- */

    /** VB Desk started, or talks to another phone now (or none): the folder is checked, and the list read. */
    fun start() = quietly {
        shutIfChanged()
        if (allowed()) topUp()
        refresh()
    }

    private fun shutIfChanged() = synchronized(lock) {
        val p = phone()
        if (p == null || opened?.first != settings.phoneDir(p.fp).toString()) shut()
    }

    /** Reads the list again. */
    fun refresh() {
        val p = phone()
        if (p == null) { flow.value = View(); return }
        val a = runCatching { adopter().active(p.fp) }.getOrNull()
        val sets = runCatching { open()?.sets() }.getOrNull().orEmpty().map { Line(it.setId, it.created) }
        flow.update { it.copy(folder = settings.base.toString(), sets = sets, adopted = a?.label, adoptedLast = a?.last ?: 0) }
    }

    fun clearNotice() { flow.update { it.copy(notice = null) } }

    /** 🗑 Deletes one backup; the phone hears of it. */
    fun delete(setId: String) = tap {
        open()?.delete(setId)
        topUp()
        connected()
        null
    }

    /** The other phones' backups on this PC. */
    fun others(): List<AdoptFolder.Other> = phone()?.let { p -> runCatching { adopter().others(p.fp) }.getOrNull() }.orEmpty()

    /** The owner confirmed on this PC: the phone may read [o]'s backups, and is told of them. */
    fun adopt(o: AdoptFolder.Other) = tap {
        val p = phone() ?: return@tap null
        adopter().adopt(p.fp, o)
        val status = runCatching { client()?.let(::inventory) }.getOrNull()
        when (status) {
            204, 200 -> "Your phone can see these backups now. On the phone: Settings, Backups to your PC, Restore from your PC."
            409 -> "On your phone, first pick this PC in Settings, Backups to your PC. Your phone can see these backups after that."
            else -> "Your phone will see these backups as soon as VB Desk reaches it."
        }
    }

    /** The phone no longer reads the other phone's backups. They stay here. */
    fun stopAdopting() = tap { adopter().stop(); adopted(); connected(); null }

    /** **Move these backups to this phone** ([AdoptFolder.move]). */
    fun moveAdopted() = tap {
        val p = phone() ?: return@tap null
        alone { adopter().move(p.fp, p.name, ::openAt) }
        connected()
        topUp()
        "These backups belong to this phone now."
    }

    /**
     * The owner picked another folder for the store: refused inside a synced one. What is in the
     * old folder moves along on the same disk; onto another disk, or where a phone's folder is
     * there already, it stays where it is (and nothing is started over there while videos kept
     * only on this PC are in the old one).
     */
    fun pickFolder(picked: Path) = tap {
        val old = settings.base
        val to = if (picked.fileName?.toString() == FOLDER || holdsPhones(picked)) picked else picked.resolve(FOLDER)
        if (!sync.allowed(to)) return@tap SyncFolders.REFUSED
        if (to.toAbsolutePath().normalize() == old.toAbsolutePath().normalize()) return@tap null
        if (to.toAbsolutePath().normalize().startsWith(old.toAbsolutePath().normalize())) return@tap "Choose a folder outside the one in use."
        val moved = alone {
            Files.createDirectories(to)
            val m = moveAlong(old, to)
            if (!m && onlyCopies(old)) throw AdoptFolder.NotYet("The folder in use holds videos that are only on this PC. Choose a new folder on the same disk.")
            settings.moveTo(to)
            m
        }
        trouble(Trouble.NONE)
        topUp()
        connected()
        if (moved) null else "New backups go to the new folder. The ones made until now stay in $old."
    }

    private fun phoneDirs(base: Path): List<Path> =
        if (!Files.isDirectory(base)) emptyList() else Files.list(base).use { s -> s.filter { Files.isDirectory(it) && StoreSettings.NAME.matches(it.fileName.toString()) }.toList() }

    private fun holdsPhones(p: Path) = phoneDirs(p).isNotEmpty()

    private fun onlyCopies(base: Path): Boolean = phoneDirs(base).any { d ->
        val o = d.resolve(BackupStore.OFFLOAD)
        Files.isDirectory(o) && Files.walk(o).use { s -> s.anyMatch(Files::isRegularFile) }
    }

    /**
     * Renames every phone's folder from [old] into [to]; false, with everything as it was, when
     * [to] is on another disk or already has a folder of one of them. On the same disk a folder
     * that can't be renamed has a file open (Windows): [AdoptFolder.NotYet], and nothing changes.
     */
    private fun moveAlong(old: Path, to: Path): Boolean {
        val dirs = phoneDirs(old).map { it to to.resolve(it.fileName.toString()) }
        if (dirs.any { Files.exists(it.second) }) return false
        val done = ArrayList<Pair<Path, Path>>()
        for ((d, dst) in dirs) {
            try { patiently(d, dst); done += d to dst } catch (e: IOException) {
                for ((a, b) in done.asReversed()) patiently(b, a)
                if (e is AtomicMoveNotSupportedException || Files.getFileStore(old) != Files.getFileStore(to)) return false
                throw AdoptFolder.NotYet(BUSY)
            }
        }
        return true
    }

    /** [rename], a few times: a virus scanner lets go of a file soon. */
    private fun patiently(from: Path, to: Path) {
        var tries = 0
        while (true) {
            try { return rename(from, to) } catch (e: AtomicMoveNotSupportedException) { throw e } catch (e: IOException) {
                if (++tries >= TRIES) throw e
                sleep(300)
            }
        }
    }

    /** [f] with the folder let go of (nothing of it open), and nothing opening it meanwhile. */
    private fun <T> alone(f: () -> T): T {
        if (!busy.compareAndSet(false, true)) throw AdoptFolder.NotYet(BUSY)
        try {
            synchronized(lock) {
                shut()
                // The filler stops within a MiB once its store is let go; the phone's reads are short.
                var left = 100
                fun used() = filling.get() || reading.get() > 0
                while (used() && left-- > 0) Thread.sleep(100)
                if (used()) throw AdoptFolder.NotYet(BUSY)
                return f()
            }
        } finally { busy.set(false) }
    }

    /** One tap's work, off the window's thread: what it gives (or why it failed) is said. */
    private fun tap(f: () -> String?) = quietly {
        val said = try { f() } catch (e: Exception) {
            if (e is AdoptFolder.NotYet || e is IllegalArgumentException) e.message else why(e).text
        }
        refresh()
        flow.update { it.copy(notice = said) }
    }

    private fun trouble(t: Trouble) { flow.update { it.copy(trouble = t) } }

    override fun close() {
        closed = true
        synchronized(lock) { shut() }
    }

    companion object {
        const val BACKUP = "backup"
        /** The folder made inside the one the owner picks. */
        const val FOLDER = "VB Desk Store"
        const val BUSY = "VB Desk is working with this folder. Try again in a few minutes."
        /** What a failed [open] says: over once one works. */
        private val OPENING = setOf(Trouble.LOCKED, Trouble.KEYSTORE, Trouble.DISK)
        /** A dropped connection is tried this often before the window is taken as closed. */
        private const val TRIES = 3
        /** So many segments in a row that can't be had end the chain's turn. */
        private const val MAX_FAILING = 3
    }
}
