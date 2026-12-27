package app.videobrowser.desk.background

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.store.BackupStore
import app.videobrowser.desk.store.BlobLink
import app.videobrowser.desk.store.BlobStore
import app.videobrowser.desk.store.Kept
import app.videobrowser.desk.store.OffloadBook
import app.videobrowser.desk.store.OffloadPlan
import app.videobrowser.desk.store.OffloadStore
import app.videobrowser.desk.store.StoreSettings
import app.videobrowser.desk.store.SyncFolders
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.security.SecureRandom
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 📦 The PC's half of "Free up phone space" (ROADMAP-5 §13): takes in the videos the phone wants
 * kept only here, says so once they are safe ([OffloadStore]), plays and gives them back, deletes
 * one when the phone asks, and looks after them.
 *
 * - `offload.due` and every time the phone is reached ([connected]): its plan is read, the list of what is
 *   here goes to it, and what is in the plan is fetched, one video at a time. Nothing new comes while a
 *   video the phone relies on, or VB Desk knows of, may be somewhere else ([waits]).
 * - `fetch` and `verify` with `"store":"offload"` are answered by [BackupWorker], from the file
 *   [locate] names. Only the phone paired now is asked for and answered, from its own folder.
 * - `store.delete` with `"store":"offload"` comes to [deleted] (lane Z3), `store.forget` to [forgotten].
 * - [tick]: is everything still there (every 10 minutes), and still the same (each video read
 *   whole every 30 days). What changes is said on the screen and to the phone.
 *
 * The folder, its lock and its place are [BackupWorker]'s. Nothing here is logged. An item that isn't
 * declared public is refused without a word on the screen ([OffloadPlan]).
 */
class OffloadWorker(
    private val home: Path,
    private val client: () -> PhoneClient?,
    private val phone: () -> PairedPhone?,
    private val backups: BackupWorker,
    private val sync: SyncFolders = SyncFolders(),
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** How long a check rests after each MiB, to leave the drive to others. */
    private val restMs: Long = 8,
    /** Runs work off the caller's thread (at once in tests). */
    private val quietly: (() -> Unit) -> Unit = { f -> Thread(f, "vbdesk-offload").apply { isDaemon = true; start() } },
    private val openStore: (BlobStore, OffloadBook) -> OffloadStore = { b, k -> OffloadStore(b, k, now) },
) : AutoCloseable {
    enum class Trouble(val text: String) {
        NONE(""),
        SYNCED("Your store folder is now synced to the internet. No more videos are moved here until you choose a folder on this PC, in Backups."),
        FULL("This PC is out of space for more videos. The ones on their way stay on your phone."),
        DISK("The folder can't be read or written. Videos on their way stay on your phone."),
    }

    data class View(
        val videos: List<Kept> = emptyList(),
        /** The folder they are in, or are to be in. */
        val folder: String = "",
        /** Videos of the phone's plan still to come, the one on its way included. */
        val coming: Int = 0,
        val trouble: Trouble = Trouble.NONE,
        /** Why the folder can't be used now, as the Backups screen says it. */
        val folderTrouble: String = "",
        /** Videos of other phones that were paired, in their own folders. */
        val others: Int = 0,
        /** Videos the phone relies on that are in such a folder, and ones that are nowhere VB Desk knows. No more come until they are found. */
        val elsewhere: Int = 0,
        val unknown: Int = 0,
        /** VB Desk's own list, when it can't be read. */
        val brokenList: String = "",
        val paired: Boolean = false,
    )

    private val flow = MutableStateFlow(View())
    val view: StateFlow<View> = flow

    private val cache = Any()
    private var opened: Pair<BackupStore, OffloadStore>? = null
    private val books = HashMap<String, OffloadBook>()
    private val busy = AtomicBoolean()
    /** Asked for again while a window ran. */
    private val again = AtomicBoolean()
    /** What the phone last heard, without the dates: only a change is told by itself. Null until it is asked in this run. */
    @Volatile private var told: List<String>? = null
    /** The phone, and the videos it relies on this PC having (`expect` in its last plan). */
    @Volatile private var asked: Pair<String, Set<String>> = "" to emptySet()
    /** This run of VB Desk, and the number of the last list sent. Lists are made and sent one at a time under [sending]. */
    private val epoch = DeskMath.b64u(ByteArray(16).also(SecureRandom()::nextBytes))
    private var seq = 0L
    private val sending = Any()
    @Volatile private var closed = false
    private val wake = Object()
    private var woken = false
    private var thread: Thread? = null

    init { backups.serve(OFFLOAD, ::locate); backups.explain(OFFLOAD, ::why) }

    /** Takes the event types this owns. */
    fun register(bg: Background) {
        bg.own("offload.due") { window() }
        bg.own("store.forget") { e -> if (e.body.str("store") == OFFLOAD) forgotten(e.body, { e.held.fresh() }) }
    }

    /* ---------- the folder ---------- */

    private fun book(name: String): OffloadBook = synchronized(cache) { books.getOrPut(name) { OffloadBook.of(home, name) } }

    /** The videos in [s]'s folder. Never asks [backups] for anything while it holds [cache]. */
    private fun videos(s: BackupStore): OffloadStore = synchronized(cache) {
        opened?.let { (b, o) -> if (b === s) return o }
        openStore(s.blob, book(s.blob.root.fileName.toString())).also { opened = s to it }
    }

    /** Where the video [id] of the phone paired now is, for `fetch` and `verify`; also in a folder that can only be read. */
    internal fun locate(id: String): String? {
        val p = phone() ?: return null
        return runCatching { backups.live()?.let { videos(it).locate(id) } ?: OffloadStore.find(folder(p), id) }.getOrNull()
    }

    /** What a `fetch` that failed says: "missing" only when the folder is open and has lost the video. */
    internal fun why(id: String): String {
        val p = phone() ?: return "away"
        val k = known(p, scan = true)
        return when (k.lines.firstOrNull { it.id == id }?.state) { "missing" -> "missing"; "ok", "unchecked", "damaged" -> "io"; else -> "away" }
    }

    /** [f] with the videos' folder; null when it isn't here or can't be used now. */
    private fun <T> using(make: Boolean = false, f: (OffloadStore, () -> Boolean) -> T): T? =
        backups.using(make) { s, go -> f(videos(s)) { !closed && go() } }

    private fun folder(p: PairedPhone): Path = backups.folder(p.fp)

    /** One video as the phone hears of it; [kept] is null for one VB Desk has no record of. */
    private class Line(val id: String, val state: String, val kept: Kept?)

    /** [open]: the folder is here and can be used. [free] is null when it can't be told. */
    private class Known(val open: Boolean, val free: Long?, val lines: List<Line>)

    /** Everything VB Desk knows of the videos now, and what the phone relies on besides. With [scan] the folder is compared first. */
    private fun known(p: PairedPhone, scan: Boolean): Known {
        var free: Long? = null
        val open = runCatching { using { s, _ -> if (scan) s.scan(); free = runCatching { s.blob.free() }.getOrNull(); true } }.getOrNull() == true
        val b = book(StoreSettings.phoneName(p.fp))
        val kept = b.all()
        val more = asked.takeIf { it.first == p.fp }?.second.orEmpty() - kept.map { it.id }.toSet() - b.deleted()
        val others = if (open && more.isEmpty() && kept.all { it.place == Kept.Place.HERE }) emptySet() else others(p).flatMapTo(HashSet(), OffloadStore::ids)
        return Known(open, free, kept.map { k ->
            val here = open && k.place == Kept.Place.HERE
            Line(k.id, if (here) k.state else if (k.id in others) "elsewhere" else if (open) k.state else "away", k)
        } + more.map { Line(it, if (it in others) "elsewhere" else if (open) "unknown" else "away", null) })
    }

    /** The folders of other phones that were paired. */
    private fun others(p: PairedPhone): List<Path> = runCatching {
        val mine = folder(p)
        Files.list(mine.parent).use { s -> s.filter { it != mine && StoreSettings.NAME.matches(it.fileName.toString()) }.toList() }
    }.getOrDefault(emptyList())

    /**
     * Nothing new is taken now: a video may be on a drive or in a folder that isn't here, and new ones would
     * make two halves of the collection; or VB Desk's own list can't be read. [planned] are the videos the
     * phone offers now: one of those that isn't here yet is no reason.
     */
    private fun waits(p: PairedPhone, planned: Set<String>): Boolean =
        book(StoreSettings.phoneName(p.fp)).broken || known(p, scan = false).lines.any {
            it.state == "elsewhere" || (it.state == "away" || it.state == "unknown") && !(it.kept == null && it.id in planned)
        }

    /* ---------- a window ---------- */

    /** The phone was reached: it hears what is here, and gives its plan, when it knows of moving videos. */
    fun connected() = quietly { runCatching { window() } }

    /** The list, then the plan, until there is nothing more to fetch. A second call meanwhile makes it look once more. */
    internal fun window() {
        again.set(true)
        while (again.get() && !closed && busy.compareAndSet(false, true)) {
            try { again.set(false); once() } catch (_: IOException) {
                // The phone left: it goes on when it's back.
            } finally { flow.update { it.copy(coming = 0) }; busy.set(false); refresh() }
        }
    }

    private fun once() {
        val c = client() ?: return
        val p = phone() ?: return
        if (J.parse(c.call("GET", "/v1/hello", background = true).text)?.strings("features")?.contains("offload") != true) return
        look()
        val a = c.call("GET", "/v1/offload/plan", background = true, maxAnswer = MAX_PLAN)
        val plan = if (a.status == 200) J.parse(a.text)?.let(OffloadPlan::parse) else null
        if (plan != null) heard(p, plan)
        announce(c, always = true)
        if (plan == null) return
        for (id in plan.refused) error(c, id)
        if (plan.items.isEmpty()) return
        val public = try { public(c) } catch (e: Unclear) { return }
        val planned = plan.items.mapTo(HashSet()) { it.fileId }
        var failed = 0
        disk = false
        for ((i, item) in plan.items.withIndex()) {
            flow.update { it.copy(coming = plan.items.size - i) }
            // Looked at for each: a drive can go at any time.
            if (closed || phone()?.fp != p.fp || plan.expect == null || waits(p, planned)) return
            // Not in the list of public videos the phone gives this PC, or not that file: not taken.
            if (public != null && public[item.mid] != item.size) { error(c, item.fileId); continue }
            when (item(c, p, item, planned)) {
                Next.GO_ON -> failed = 0
                // One bad file doesn't stop the others; a bad drive does.
                Next.FAILED -> if (++failed >= MAX_FAILING) return
                Next.STOP -> return
            }
            refresh()
            // The phone deletes nothing before a list says so.
            announce(c, always = false)
        }
    }

    /** What else the plan says: what the phone relies on, and what it has heard of. */
    private fun heard(p: PairedPhone, plan: OffloadPlan) {
        val expect = plan.expect.orEmpty()
        asked = p.fp to expect
        book(StoreSettings.phoneName(p.fp)).edit { m ->
            deleted -= plan.ackDeleted
            forgotten -= plan.ackForgotten
            for (e in m.values.toList()) if (e.found && e.id in expect) m[e.id] = e.copy(found = false)
        }
    }

    private enum class Next { GO_ON, FAILED, STOP }

    /** Something couldn't be read or written in this window: it stays on the screen till its end. */
    private var disk = false

    /** The phone has a list of its public videos, and it couldn't be had now. */
    private class Unclear : Exception()

    /**
     * The phone's public videos by mid, with their sizes: a second opinion on the plan. Null when the phone has
     * only its store window open (docs/DESK.md §8.7), which serves no library: then the plan's own word
     * counts, and the phone gives by [FILE] nothing but the plan's public videos anyway.
     */
    private fun public(c: PhoneClient): Map<String, Long>? {
        val a = c.call("GET", "/v1/library?area=public", background = true, maxAnswer = MAX_LIBRARY)
        if (a.status == 404) return null
        val o = J.parse(a.text)?.takeIf { a.status == 200 && it.str("area") == "public" } ?: throw Unclear()
        return o.arr("videos").mapNotNull { it as? JsonObject }.filter { !it.bool("stored") }.associate { it.str("mid") to it.long("size", -1) }
    }

    private enum class Came { SAFE, TAKEN, WRONG, NOT_SERVED, FULL, STOPPED }

    /** One video, all the way. */
    private fun item(c: PhoneClient, p: PairedPhone, item: OffloadPlan.Item, planned: Set<String>): Next {
        val came = try {
            // The folder is made only for the first video: one that was there before was moved or unplugged.
            using(make = book(StoreSettings.phoneName(p.fp)).all().isEmpty()) { s, go ->
                val on = { go() && phone()?.fp == p.fp }
                // Checked for each: a folder can become a synced one at any time.
                if (!sync.allowed(s.blob.root)) { trouble(Trouble.SYNCED); Came.STOPPED } else {
                    if (flow.value.trouble == Trouble.SYNCED) trouble(Trouble.NONE)
                    take(c, s, item, on) { waits(p, planned) }
                }
            } ?: return Next.STOP
        } catch (e: PhoneGone) { throw e.why } catch (e: IOException) {
            // Anything but the network: the video isn't said to be here.
            trouble(Trouble.DISK)
            disk = true
            return Next.FAILED
        }
        when (came) {
            Came.SAFE -> { if (!disk) trouble(Trouble.NONE); stored(c, item.fileId, "size" to item.size, "sha256" to item.sha256) }
            Came.TAKEN, Came.WRONG -> error(c, item.fileId)
            Came.FULL -> { trouble(Trouble.FULL); stored(c, item.fileId, "error" to "pc_full") }
            Came.NOT_SERVED -> {}
            Came.STOPPED -> return Next.STOP
        }
        return Next.GO_ON
    }

    /** The network's failure, told apart from the disk's. */
    private class PhoneGone(val why: IOException) : Exception()

    private fun <T> net(f: () -> T): T = try { f() } catch (e: IOException) { throw PhoneGone(e) }

    private fun take(c: PhoneClient, s: OffloadStore, item: OffloadPlan.Item, go: () -> Boolean, waits: () -> Boolean): Came {
        val asked = s.ask(item, go)
        // Looked at again: reading a whole file takes a while.
        if (waits()) return Came.STOPPED
        when (asked) {
            OffloadStore.Asked.HERE -> return Came.SAFE
            OffloadStore.Asked.TAKEN -> return Came.TAKEN
            OffloadStore.Asked.STOPPED -> return Came.STOPPED
            OffloadStore.Asked.FETCH -> {}
        }
        if (s.all().size >= OffloadPlan.MAX) return Came.FULL
        var pulls = 0
        var lost = 0
        while (pulls < BlobLink.MAX_PULLS) {
            if (!go()) return Came.STOPPED
            val part = try { s.part(item) } catch (_: BlobStore.Full) { return Came.FULL }
            val end = try { part.use { w -> pull(c, w, item, go) } } catch (e: OffloadStore.DiskTrouble) {
                if (s.blob.free() < BlobStore.MIN_FREE) return Came.FULL
                // A bad spot on the drive: not gone on with from there.
                s.giveUpPart(item)
                throw e
            } catch (e: PhoneGone) {
                if (closed || e.why is PhoneClient.Away || ++lost >= TRIES) throw e
                sleep(1_000L shl lost)
                continue
            }
            when (end) {
                Pulled.SAFE -> return Came.SAFE
                Pulled.WRONG -> pulls++
                Pulled.NOT_SERVED -> return Came.NOT_SERVED
                Pulled.STOPPED -> return Came.STOPPED
            }
        }
        return Came.WRONG
    }

    private enum class Pulled { SAFE, WRONG, NOT_SERVED, STOPPED }

    private fun pull(c: PhoneClient, w: OffloadStore.Incoming, item: OffloadPlan.Item, go: () -> Boolean): Pulled {
        val from = w.written
        if (from < item.size) net { c.stream(FILE + item.fileId, range = if (from > 0) "bytes=$from-" else null) }.use { r ->
            if (r.status != (if (from > 0) 206 else 200)) return Pulled.NOT_SERVED
            val buf = ByteArray(256 * 1024)
            while (w.written < item.size) {
                if (!go()) return Pulled.STOPPED
                val n = net { r.body.read(buf, 0, minOf(buf.size.toLong(), item.size - w.written).toInt()) }
                if (n < 0) throw PhoneGone(IOException("Short pull"))
                w.write(buf, 0, n)
            }
        }
        return when (w.finish(go)) { true -> Pulled.SAFE; false -> Pulled.WRONG; null -> Pulled.STOPPED }
    }

    /** `{"error":"failed"}`: this one won't come. */
    private fun error(c: PhoneClient, id: String) = stored(c, id, "error" to "failed")

    /** `POST /v1/stored`. Whatever the phone says to it, nothing here goes: only `store.delete` does that. */
    private fun stored(c: PhoneClient, id: String, vararg what: Pair<String, Any?>) {
        c.call("POST", "/v1/stored", J.obj("store" to OFFLOAD, "fileId" to id, *what).toString().toByteArray(Charsets.UTF_8), background = true)
    }

    /* ---------- the phone hears what is here ---------- */

    /**
     * `POST /v1/offload/inventory`: every video VB Desk knows of or the phone relies on, with what is known of it, and
     * what was deleted or given up since the phone last said it heard. It goes too when the folder isn't here or can't be
     * used: then everything in it is away. Made and sent under one lock, so a later list never carries an earlier state.
     */
    private fun announce(c: PhoneClient, always: Boolean): Boolean = synchronized(sending) {
        val p = phone() ?: return false
        val k = known(p, scan = true)
        val b = book(StoreSettings.phoneName(p.fp))
        val deleted = b.deleted()
        val given = b.forgotten()
        val now = k.lines.map { "${it.id} ${it.state} ${it.kept?.sha256}" }.sorted() + "${k.open}" + deleted.sorted() + "" + given.sorted()
        if (!always && now == told) return true
        val files = k.lines.map { l ->
            JsonObject(J.obj("fileId" to l.id, "state" to l.state) +
                (l.kept?.let { J.obj("size" to it.size, "checkedAt" to it.checked) } ?: emptyMap()) +
                (l.kept?.sha256?.ifEmpty { null }?.let { J.obj("sha256" to it) } ?: emptyMap()))
        }
        val o = JsonObject(J.obj("epoch" to epoch, "seq" to ++seq, "folder" to k.open, "files" to files, "deleted" to deleted.toList(), "forgotten" to given.toList()) +
            (k.free?.let { J.obj("freeBytes" to it) } ?: emptyMap()))
        // Not taken in: told again at the next look, whatever changed.
        told = emptyList()
        val ok = c.call("POST", "/v1/offload/inventory", o.toString().toByteArray(Charsets.UTF_8), background = true).status == 204
        if (ok) told = now
        return ok
    }

    /**
     * `store.delete`: the phone is done with exactly this video (its id and its hash). It hears from the list that it went.
     * One that is missing, or never came, is given up instead (S9, S16). One that is away or elsewhere is left as it is, and nothing is kept of the request (rules D2 to D4).
     * [fresh] is [Mailbox.Held.fresh]: one held too long is dropped, at the start and again right before the file goes (S13).
     */
    fun deleted(body: JsonObject, fresh: () -> Boolean) {
        val p = phone() ?: return
        val id = body.str("fileId")
        if (fresh()) runCatching {
            // A move cancelled before anything ever came: the folder is made, as for a first video, to say that it isn't there.
            using(make = first(p)) { s, go -> s.delete(id, body.str("sha256").lowercase(), go, fresh) { others(p).any { id in OffloadStore.ids(it) } } }
        }
        tell()
    }

    /** No video was ever kept for [p], and nothing it relies on is somewhere else: its folder may be made. */
    private fun first(p: PairedPhone): Boolean = book(StoreSettings.phoneName(p.fp)).all().isEmpty() && !waits(p, emptySet())

    /**
     * `store.forget`: the owner gave this video up on the phone. No file is deleted: VB Desk keeps a note
     * and waits for it no longer. One that is here after all is just listed (rules D3, S2, S3). [fresh] as for [deleted].
     */
    fun forgotten(body: JsonObject, fresh: () -> Boolean) {
        val p = phone() ?: return
        val id = body.str("fileId")
        val sha = body.str("sha256").lowercase()
        val elsewhere = { others(p).any { id in OffloadStore.ids(it) } }
        val done = fresh() && try { using(make = first(p)) { s, go -> s.forget(id, sha, go, fresh, elsewhere) } ?: forgetAway(p, id, sha, fresh, elsewhere) } catch (_: IOException) { false }
        if (done) asked = asked.first to asked.second - id
        tell()
    }

    /** The folder isn't here, or can't be used; while another VB Desk has it, its list isn't ours to change. */
    private fun forgetAway(p: PairedPhone, id: String, sha: String, fresh: () -> Boolean, elsewhere: () -> Boolean): Boolean {
        if (!TransferMath.validId(id) || !Regex("[0-9a-f]{64}").matches(sha)) return false
        if (Files.isDirectory(folder(p)) && (backups.view.value.trouble == BackupWorker.Trouble.LOCKED || OffloadStore.find(folder(p), id) != null)) return false
        val b = book(StoreSettings.phoneName(p.fp))
        // Nothing is known of it, and the folder isn't in view (S16).
        if (b.get(id) == null && id !in b.notes() && !elsewhere()) return false
        return !b.broken && fresh() && OffloadStore.forget(b, id, sha, now(), away = true)
    }

    private fun tell() {
        refresh()
        runCatching { client()?.let { announce(it, always = true) } }
    }

    /* ---------- 🔍 looking after them ---------- */

    /** Compares the list with the folder. False when the folder can't be used now. */
    private fun look(): Boolean = try {
        // VB Desk's own list may have been put right, also while the folder is away.
        phone()?.let { p -> book(StoreSettings.phoneName(p.fp)).let { if (it.broken) it.reload() } }
        using { s, _ -> s.scan(); true } ?: false
    } catch (e: IOException) { trouble(Trouble.DISK); false }

    /** Once around: what is here, then at most one video read whole. True when more are due. */
    internal fun tick(): Boolean {
        var more = false
        if (look()) {
            if (flow.value.trouble == Trouble.DISK) trouble(Trouble.NONE)
            runCatching {
                using { s, go ->
                    val slow = { sleep(restMs); go() }
                    // A video on its way comes first.
                    if (!busy.get()) more = s.findRenamed(go = slow) && s.checkNext { slow() && !busy.get() }
                }
            }
        }
        refresh()
        // Only news is told here; the whole list goes whenever the phone is reached.
        if (told != null) runCatching { client()?.let { announce(it, always = false) } }
        return more && !closed
    }

    /** VB Desk started, or talks to another phone now (or none). Keeps looking from then on. */
    fun start() {
        told = null
        asked = "" to emptySet()
        synchronized(wake) {
            woken = true; wake.notifyAll()
            if (thread == null && !closed) thread = Thread({
                while (!closed) {
                    val more = runCatching { tick() }.getOrDefault(false)
                    synchronized(wake) {
                        if (!woken && !closed) wake.wait(if (more) 1_000 else LOOK_MS)
                        woken = false
                    }
                }
            }, "vbdesk-offload-check").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        }
    }

    private fun kick() = synchronized(wake) { woken = true; wake.notifyAll() }

    /* ---------- 🖥 the screen ---------- */

    fun refresh() {
        val p = phone()
        if (p == null) { flow.value = View(); return }
        val dir = folder(p)
        val k = known(p, scan = false)
        val gone = !k.open && !Files.isDirectory(dir)
        val videos = k.lines.mapNotNull { it.kept }.map { if (gone) it.copy(place = Kept.Place.AWAY) else it }
        val why = if (!k.open && !gone) backups.view.value.trouble.text else ""
        val b = book(StoreSettings.phoneName(p.fp))
        flow.update {
            it.copy(
                videos = videos.sortedByDescending { v -> v.stored }, folder = dir.resolve(OffloadStore.DIR).toString(), others = others(p).sumOf { d -> OffloadStore.ids(d).size },
                elsewhere = k.lines.count { l -> l.state == "elsewhere" }, unknown = k.lines.count { l -> l.state == "unknown" || l.kept == null && l.state == "away" },
                brokenList = if (b.broken) b.file.toString() else "", folderTrouble = why, paired = true,
            )
        }
    }

    /** 🔍 The owner wants every video read now. */
    fun checkNow() = quietly { runCatching { using { s, _ -> s.checkAll() } }; refresh(); kick() }

    /** The owner looks again (the drive is back). */
    fun lookAgain() = quietly { look(); refresh(); connected() }

    /**
     * The owner said twice that the drive (or folder) that isn't here is gone for good: VB Desk keeps a note of
     * those videos and waits for them no longer. Those the phone still relies on it hears are unknown, and it
     * is asked there too ([forgotten]). Should the drive turn up after all, they are here again.
     */
    fun giveUp() = quietly {
        phone()?.let { p ->
            look(); refresh()
            val away = flow.value.videos.filter { it.place == Kept.Place.AWAY }
            book(StoreSettings.phoneName(p.fp)).edit { m -> for (e in away) { m -= e.id; notes[e.id] = OffloadBook.Note(e.sha256, e.size, e.dir, now()) } }
        }
        tell()
    }

    /** The file of the stored video [id], for Explorer or a player on this PC; null when it isn't here. */
    fun file(id: String): Path? = phone()?.let { p -> locate(id)?.let { folder(p).resolve(it) } }

    private fun trouble(t: Trouble) { flow.update { it.copy(trouble = t) } }

    override fun close() { closed = true; kick() }

    companion object {
        const val OFFLOAD = "offload"
        /**
         * Where a video of the plan is served, by its file id. Not `/v1/media/{mid}` as ROADMAP-5 §13.3 has it: the
         * store window doesn't serve that, and it would also give private videos while VB Desk's private area is open.
         */
        const val FILE = "/v1/offload/file/"
        const val LOOK_MS = 10 * 60_000L
        private const val TRIES = 3
        private const val MAX_FAILING = 3
        private const val MAX_PLAN = 4 shl 20
        private const val MAX_LIBRARY = 64 shl 20
    }
}
