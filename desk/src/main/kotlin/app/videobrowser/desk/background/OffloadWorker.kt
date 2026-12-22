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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 📦 The PC's half of "Free up phone space" (ROADMAP-5 §13): takes in the videos the phone wants
 * kept only here, says so once they are safe ([OffloadStore]), plays and gives them back, deletes
 * one when the phone asks, and looks after them.
 *
 * - `offload.due` and every time the phone is reached ([connected]): the list of what is here goes to
 *   the phone, then its plan is read and what is in it fetched, one video at a time.
 * - `fetch` and `verify` with `"store":"offload"` are answered by [BackupWorker], from the file
 *   [locate] names. Only the phone paired now is asked for and answered, from its own folder.
 * - `store.delete` with `"store":"offload"` comes to [deleted] (lane Z3: `backups.onDelete("offload", ...)`).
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
    /** What the phone last heard, without the dates: only a change is told by itself. */
    @Volatile private var told: List<String>? = null
    @Volatile private var closed = false
    private val wake = Object()
    private var woken = false
    private var thread: Thread? = null

    init { backups.serve(OFFLOAD, ::locate) }

    /** Takes the event type this owns. */
    fun register(bg: Background) { bg.own("offload.due") { window() } }

    /* ---------- the folder ---------- */

    private fun book(name: String): OffloadBook = synchronized(cache) { books.getOrPut(name) { OffloadBook.of(home, name) } }

    /** The videos in [s]'s folder. Never asks [backups] for anything while it holds [cache]. */
    private fun videos(s: BackupStore): OffloadStore = synchronized(cache) {
        opened?.let { (b, o) -> if (b === s) return o }
        openStore(s.blob, book(s.blob.root.fileName.toString())).also { opened = s to it }
    }

    /** Where the video [id] of the phone paired now is, for `fetch` and `verify`. */
    internal fun locate(id: String): String? = backups.open()?.let { videos(it).locate(id) }

    /** [f] with the videos' folder; null when it isn't here or can't be used now. */
    private fun <T> using(make: Boolean = false, f: (OffloadStore, () -> Boolean) -> T): T? =
        backups.using(make) { s, go -> f(videos(s)) { !closed && go() } }

    /** What VB Desk knows of the phone's videos, also while their drive isn't here. */
    private fun known(): List<Kept> {
        val p = phone() ?: return emptyList()
        val b = book(StoreSettings.phoneName(p.fp))
        if (backups.open() == null && !Files.isDirectory(folder(p))) {
            b.edit { m -> for (e in m.values.toList()) if (e.place == Kept.Place.HERE) m[e.id] = e.copy(place = Kept.Place.AWAY) }
        }
        return b.all()
    }

    private fun folder(p: PairedPhone): Path = backups.folder(p.fp)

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
        announce(c, always = true)
        val a = c.call("GET", "/v1/offload/plan", background = true, maxAnswer = MAX_PLAN)
        if (a.status != 200) return
        val plan = OffloadPlan.parse(J.parse(a.text) ?: return)
        for (id in plan.refused) error(c, id)
        if (plan.items.isEmpty()) return
        val public = try { public(c) } catch (e: Unclear) { return }
        if (known().any { it.place == Kept.Place.AWAY }) return
        for ((i, item) in plan.items.withIndex()) {
            flow.update { it.copy(coming = plan.items.size - i) }
            if (closed || phone()?.fp != p.fp) return
            // Not in the list of public videos the phone gives this PC, or not that file: not taken.
            if (public != null && public[item.mid] != item.size) { error(c, item.fileId); continue }
            if (!item(c, p, item)) return
            refresh()
        }
    }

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

    /** One video, all the way. False ends the window. */
    private fun item(c: PhoneClient, p: PairedPhone, item: OffloadPlan.Item): Boolean {
        val came = try {
            using(make = true) { s, go ->
                val on = { go() && phone()?.fp == p.fp }
                // Checked for each: a folder can become a synced one at any time.
                if (!sync.allowed(s.blob.root)) { trouble(Trouble.SYNCED); Came.STOPPED } else {
                    if (flow.value.trouble == Trouble.SYNCED) trouble(Trouble.NONE)
                    take(c, s, item, on)
                }
            } ?: return false
        } catch (e: PhoneGone) { throw e.why } catch (e: IOException) {
            // Anything but the network: the video isn't said to be here.
            trouble(Trouble.DISK)
            return false
        }
        when (came) {
            Came.SAFE -> { trouble(Trouble.NONE); stored(c, item.fileId, "size" to item.size, "sha256" to item.sha256) }
            Came.TAKEN, Came.WRONG -> error(c, item.fileId)
            Came.FULL -> { trouble(Trouble.FULL); stored(c, item.fileId, "error" to "pc_full") }
            Came.NOT_SERVED -> {}
            Came.STOPPED -> return false
        }
        return true
    }

    /** The network's failure, told apart from the disk's. */
    private class PhoneGone(val why: IOException) : Exception()

    private fun <T> net(f: () -> T): T = try { f() } catch (e: IOException) { throw PhoneGone(e) }

    private fun take(c: PhoneClient, s: OffloadStore, item: OffloadPlan.Item, go: () -> Boolean): Came {
        when (s.ask(item, go)) {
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
     * `POST /v1/offload/inventory`. Every video VB Desk knows of is in it, the missing ones too: with
     * `"folder":true`, one that isn't in it was deleted as asked, or VB Desk never had it. Nothing goes while the
     * folder is here but can't be used (another VB Desk has it): then nothing is known.
     */
    private fun announce(c: PhoneClient, always: Boolean): Boolean {
        val p = phone() ?: return false
        val s = backups.open()
        if (s == null && Files.isDirectory(folder(p))) return false
        val all = known()
        val now = all.map { "${it.id} ${it.state} ${it.sha256}" }.sorted()
        if (!always && now == told) return true
        val files = all.map {
            JsonObject(J.obj("fileId" to it.id, "size" to it.size, "state" to it.state, "checkedAt" to it.checked) + if (it.sha256.isEmpty()) emptyMap() else J.obj("sha256" to it.sha256))
        }
        val o = JsonObject(J.obj("folder" to (s != null), "files" to files) + if (s == null) emptyMap() else J.obj("freeBytes" to s.blob.free()))
        val ok = c.call("POST", "/v1/offload/inventory", o.toString().toByteArray(Charsets.UTF_8), background = true).status == 204
        if (ok) told = now
        return ok
    }

    /** `store.delete`: the phone is done with exactly this video. It hears from the list that it went. */
    fun deleted(id: String) {
        val done = runCatching { using { s, _ -> s.scan(); s.delete(id) } }.getOrNull()
        // One the owner gave up with its drive has only its line here left.
        if (done == null) phone()?.let { p -> book(StoreSettings.phoneName(p.fp)).edit { m -> if (m[id]?.lost == true) m -= id } }
        refresh()
        runCatching { client()?.let { announce(it, always = true) } }
    }

    /* ---------- 🔍 looking after them ---------- */

    /** Compares the list with the folder. False when the folder can't be used now. */
    private fun look(): Boolean = try { (using { s, _ -> s.scan(); true } ?: false).also { known() } } catch (e: IOException) { trouble(Trouble.DISK); false }

    /** Once around: what is here, then at most one video read whole. True when more are due. */
    internal fun tick(): Boolean {
        var more = false
        if (look()) {
            if (flow.value.trouble == Trouble.DISK) trouble(Trouble.NONE)
            runCatching {
                using { s, go ->
                    val slow = { sleep(restMs); go() }
                    // A video on its way comes first.
                    if (!busy.get()) more = s.findRenamed(slow) && s.checkNext { slow() && !busy.get() }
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
        val videos = runCatching { known() }.getOrDefault(emptyList())
        val dir = folder(p)
        val others = runCatching {
            Files.list(dir.parent).use { s -> s.filter { it != dir && StoreSettings.NAME.matches(it.fileName.toString()) }.toList() }.sumOf(OffloadStore::count)
        }.getOrDefault(0)
        val why = if (backups.open() == null && Files.isDirectory(dir)) backups.view.value.trouble.text else ""
        flow.update { it.copy(videos = videos.sortedByDescending { v -> v.stored }, folder = dir.resolve(OffloadStore.DIR).toString(), others = others, folderTrouble = why, paired = true) }
    }

    /** 🔍 The owner wants every video read now. */
    fun checkNow() = quietly { runCatching { using { s, _ -> s.checkAll() } }; refresh(); kick() }

    /** The owner looks again (the drive is back). */
    fun lookAgain() = quietly { look(); refresh(); connected() }

    /**
     * The owner said twice that the drive (or folder) that isn't here is gone for good: those videos
     * count as missing, the phone says so, and others may come. Should it turn up after all, they are here again.
     */
    fun giveUp() = quietly {
        phone()?.let { p -> book(StoreSettings.phoneName(p.fp)).edit { m -> for (e in m.values.toList()) if (e.place == Kept.Place.AWAY) m[e.id] = e.copy(lost = true, place = Kept.Place.MISSING) } }
        refresh()
        runCatching { client()?.let { announce(it, always = true) } }
    }

    /** The file of the stored video [id], for Explorer or a player on this PC; null when it isn't here. */
    fun file(id: String): Path? = backups.open()?.let { s -> videos(s).locate(id)?.let(s.blob::path) }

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
        private const val MAX_PLAN = 4 shl 20
        private const val MAX_LIBRARY = 64 shl 20
    }
}
