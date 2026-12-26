package app.videobrowser.player.desk

import android.content.Context
import android.net.Uri
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors

/**
 * 📥 `POST /v1/jobs/import` (docs/ROADMAP-5.md §9.3): a video a paired PC made waits there, and the
 * phone fetches it ([DeskUpload]).
 *
 * - **Public**: an MP4, into Movies/VB Player.
 * - **Private**: a sealed `.vbv` with a file id the phone gave this very device in this very scope
 *   ([RenderIds]); anything else gets the bytes of an unknown route. It is opened with the vault key
 *   into the private area, and only while that scope stays REAL.
 * - **Decoy**: the same requests, the same checks and the same `store.delete`; the bytes are dropped.
 *
 * It answers `204` at once and works on its own thread, one at a time. A file is fetched into
 * VB Player's own storage under a name nothing lists, checked whole, and only then moved into place
 * under a name nothing has: an interruption leaves nothing behind, and asking again never makes a
 * second one. Once it is on the phone's disk, and what the phone knows of it is saved too,
 * `store.delete` tells the PC that its copy may go. Nothing about a private one is written down or
 * logged.
 *
 * `POST /v1/jobs/import/status` with the same body says how it goes: `{"state":"fetching"}`, `done`,
 * `failed` with a `reason` (see [Why]; the same words for a real file and a decoy's), or `unknown`
 * when VB Player was closed since. Whoever may not import an id may not ask about it either.
 */
class DeskImport(
    private val context: () -> Context,
    private val events: DeskEvents,
    private val upload: DeskUpload,
    private val ids: RenderIds,
    /** How long one request for bytes waits (shorter in tests). */
    private val takeMs: Long = DeskUpload.VALID_MS,
) : DeskRoute, DeskPerDevice {
    override val feature = "jobs"
    override val bodyCap = DeskCall.SMALL_BODY
    override val storeOnly = false
    override fun matches(method: String, path: String) = method == "POST" && (path == PATH || path == STATUS)

    private class Task(val device: DeskPairing.Device, val fileId: String, val name: String?, val scopes: DeskScopes, val state: ScopeState, val epoch: Long) {
        val private get() = state != ScopeState.NONE
        val key get() = device.id + "|" + fileId
        @Volatile var stopped = false
        @Volatile var fetch: DeskUpload.Fetch? = null
        fun going() = !stopped && (!private || scopes.isOpen(device.fp, epoch))
        fun stop() { stopped = true; fetch?.giveUp() }
    }

    private class Stopped : IOException("stopped")
    private class Failed(val why: Why) : IOException(why.word)

    /** Why a file didn't come in, for the PC that made it: nothing of what is in it, and nothing of the phone. */
    internal enum class Why(val word: String) {
        /** The PC says it has no such file. */ GONE("gone"),
        /** The PC didn't send it, however often it was asked. */ UNREACHABLE("unreachable"),
        /** The phone has too little free space. */ ROOM("room"),
        /** What came isn't the whole video it should be. */ BAD("bad"),
        /** Anything else; it may work another time. */ FAILED("failed"),
    }

    /** A private one in its place, not known to be on the disk with what the phone knows of it. */
    private class Placed(val file: File, val size: Long)

    /** Under its own lock: what is under way or waiting, and what is in place already. */
    private val active = LinkedHashMap<String, Task>()
    private val finished = LinkedHashSet<String>()
    private val failed = LinkedHashMap<String, Why>()
    private val placed = java.util.concurrent.ConcurrentHashMap<String, Placed>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-desk-import").apply { isDaemon = true } }
    private val watched = Collections.newSetFromMap(WeakHashMap<DeskScopes, Boolean>())
    private var cleaned = false

    private fun watch(scopes: DeskScopes) {
        events.attach(scopes)
        synchronized(watched) {
            if (!watched.add(scopes)) return
            scopes.endedListeners += { fp, ended, _ ->
                synchronized(active) { active.values.filter { it.private && it.device.fp == fp && it.epoch == ended } }.forEach(::stop)
            }
        }
    }

    private fun stop(t: Task) {
        t.stop()
        t.fetch?.let { events.cancel(t.device.id, "fetch:${it.reqId}") }
    }

    override fun deviceIds(): Set<String> = synchronized(active) { active.values.mapTo(HashSet()) { it.device.id } }
    override fun forgotten(deviceId: String) { synchronized(active) { active.values.filter { it.device.id == deviceId } }.forEach(::stop) }

    override fun handle(call: DeskCall): Boolean {
        watch(call.scopes)
        fun unknown(): Boolean { call.closeAfter(); call.notFound(); return false }
        val o = call.readBody()?.let { DeskJson.read(it.inputStream()) } ?: run { call.closeAfter(); return call.error(400, "bad_request") }
        val private = DeskJson.private(o) ?: return call.error(400, "bad_request")
        val id = (o["fileId"] as? String)?.takeIf { ID.matches(it) }
        val good = id != null && o["store"] == STORE
        val device = call.device
        val scope = call.scope()?.takeIf { private && (it.state == ScopeState.REAL || it.state == ScopeState.DECOY) }
        if (private) {
            if (scope == null || !good || !ids.live(call.scopes, device, scope.epoch, id!!)) return unknown()
            call.scopes.touch(device.fp, DeskScopes.background(call.header(DeskScopes.BG_HEADER)))
        } else if (!good) return call.error(400, "bad_request")
        if (call.path == STATUS) return status(call, device.id + "|" + id!!, id, private)
        val name = (o["name"] as? String)?.takeIf { !private && it.isNotBlank() }
        val t = Task(device, id!!, name, call.scopes, scope?.state ?: ScopeState.NONE, scope?.epoch ?: 0L)
        val done = synchronized(active) {
            if (t.key in finished) true
            else {
                // Asked for again while it is under way: that one goes on.
                if (t.key !in active) {
                    if (active.values.count { it.device.id == device.id } >= MAX_WAITING) return call.error(503, "busy", listOf("Retry-After" to "30"))
                    active[t.key] = t
                    failed.remove(t.key)
                    worker.execute { run(t) }
                }
                false
            }
        }
        // Here already: the PC didn't hear that it may delete its copy.
        if (done) tellDone(t)
        return call.send(204)
    }

    private fun status(call: DeskCall, key: String, id: String, private: Boolean): Boolean {
        var why: Why? = null
        val state = synchronized(active) { why = failed[key]; if (key in active) "fetching" else if (key in finished) "done" else if (why != null) "failed" else null }
            ?: if (!private && isNoted(context(), id)) "done" else "unknown"
        return call.json(200, JSONObject().put("state", state).apply { if (state == "failed") put("reason", why!!.word) })
    }

    private fun tellDone(t: Task) {
        events.post(t.device, "store.delete", JSONObject().put("fileId", t.fileId).put("store", STORE), DeskEvents.Kind.SEALED, sticky = true, key = "delete:$STORE:${t.fileId}")
    }

    /* ---------- one import, on the worker ---------- */

    private fun run(t: Task) {
        var ok = false
        var why: Why? = Why.FAILED
        try {
            if (!cleaned) { discardInterrupted(context()); cleaned = true }
            if (!t.going()) throw Stopped()
            if (t.private) sealed(t) else public(t)
            ok = true
        } catch (_: Stopped) {
            why = null
        } catch (e: Failed) {
            why = e.why
        } catch (_: Throwable) {
            // Whatever a file does to the one that reads it (no memory, say) ends that import alone.
            // Nothing is said to be here: the PC still has it, and may ask again.
        } finally {
            synchronized(active) {
                active.remove(t.key)
                if (ok) { finished += t.key; while (finished.size > REMEMBERED) finished.remove(finished.first()) }
                else why?.let { failed[t.key] = it; while (failed.size > REMEMBERED) failed.remove(failed.keys.first()) }
            }
        }
        if (ok) runCatching { tellDone(t) }
    }

    /** The whole file on the PC, fetched as it's read; a piece that didn't come whole goes on from where it stopped. */
    private inner class Pulled(private val t: Task, private val room: (Long) -> Boolean) : InputStream() {
        var total = -1L
            private set
        private var at = 0L
        private var body: InputStream? = null
        private var left = 0L
        private var failures = 0

        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                if (!t.going()) throw Stopped()
                if (total in 0..at) return -1
                val s = body ?: next() ?: continue
                val n = try { s.read(b, off, minOf(len.toLong(), left).toInt()) } catch (_: IOException) { -1 }
                if (n <= 0) { failed(); continue }
                at += n; left -= n
                failures = 0
                if (left == 0L) { t.fetch?.done(); body = null; t.fetch = null }
                return n
            }
        }

        private fun failed() {
            t.fetch?.giveUp(); t.fetch = null; body = null
            if (!t.going()) throw Stopped()
            if (++failures >= TRIES) throw Failed(Why.UNREACHABLE)
        }

        private fun next(): InputStream? {
            val end = at + TransferMath.CHUNK_REQ - 1
            // Sealed bytes and opaque ids only, for a private file and for a decoy's alike.
            val f = upload.fetch(t.device, t.fileId, at, if (total > 0) minOf(end, total - 1) else end, STORE,
                if (t.private) DeskEvents.Kind.SEALED else DeskEvents.Kind.PUBLIC) ?: run { failed(); return null }
            t.fetch = f
            val s = if (t.going()) f.take(takeMs) else null
            if (f.failure == "missing") throw Failed(Why.GONE)
            if (s == null) { failed(); return null }
            if (total < 0) {
                if (f.total <= 0 || !room(f.total)) throw Failed(if (f.total <= 0) Why.BAD else Why.ROOM)
                total = f.total
            } else if (f.total != total) throw Failed(Why.BAD)
            body = s; left = f.length
            return s
        }

        override fun close() { t.fetch?.giveUp(); t.fetch = null; body = null }
    }

    private fun staged(ctx: Context) = File.createTempFile(PREFIX, ".part", stagingDir(ctx).apply { mkdirs() })
    private fun room(ctx: Context, times: Int): (Long) -> Boolean = { total -> stagingDir(ctx).usableSpace >= total * times + SPARE }

    /** Reads [part] back: what is on the phone is what came. */
    private fun sha(part: File): ByteArray = MessageDigest.getInstance("SHA-256").also { d ->
        part.inputStream().use { i -> val b = ByteArray(256 * 1024); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
    }.digest()

    private fun public(t: Task) {
        val ctx = context()
        if (isNoted(ctx, t.fileId)) return
        noted(ctx, t.fileId)?.let { p ->
            // Put in place before (VB Player was closed just then, or it couldn't be made sure of): never made twice.
            val at = made(p).firstOrNull { VideoFiles.look(ctx, it, p.optLong("size")) == VideoFiles.Left.WHOLE }
            if (at != null) { VideoFiles.settle(ctx, if (at.startsWith("content:")) at else Uri.fromFile(File(at)).toString(), p.optLong("size")); note(ctx, t.fileId, null); return }
            made(p).forEach { VideoFiles.discard(ctx, it) }
        }
        val part = staged(ctx)
        try {
            val want = MessageDigest.getInstance("SHA-256")
            Pulled(t, room(ctx, 2)).use { src ->
                part.outputStream().use { out ->
                    val b = ByteArray(256 * 1024)
                    while (true) { val n = src.read(b); if (n < 0) break; out.write(b, 0, n); want.update(b, 0, n) }
                    out.fd.sync()
                }
                if (part.length() != src.total) throw Failed(Why.BAD)
            }
            if (!sha(part).contentEquals(want.digest())) throw Failed(Why.FAILED)
            val info = Mp4Index.finish(part) ?: throw Failed(Why.BAD)
            val name = VideoFiles.safeName(t.name ?: ("VB Desk " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())), "video/mp4").substringBeforeLast('.') + ".mp4"
            if (!t.going()) throw Stopped()
            // Every address it is given is written down first. Whatever goes wrong here, that stays:
            // asked for again, the video is looked for there before anything is fetched.
            val size = part.length()
            val made = JSONArray()
            val ref = VideoFiles.publish(ctx, part, name, info.durationMs, info.width, info.height, cancelled = { t.stopped }) { at ->
                note(ctx, t.fileId, JSONObject().put("size", size).put("at", System.currentTimeMillis()).put("made", made.put(at)))
            }
            VideoFiles.settle(ctx, ref.uri, size)
            note(ctx, t.fileId, null)
        } finally { part.delete() }
    }

    /** Written before a public file is put in place ([publishing]) and after (null: it's there). Public ids and places only. Throws when it isn't kept. */
    private fun note(ctx: Context, id: String, publishing: JSONObject?) {
        val sp = ctx.getSharedPreferences(BOOK, 0)
        val now = System.currentTimeMillis()
        val e = sp.edit().putString(id, (publishing ?: JSONObject().put("done", true).put("at", now)).toString())
        // Only what is done is ever let go of: a half made file is still to be taken away.
        sp.all.mapNotNull { (k, v) -> runCatching { JSONObject(v as String) }.getOrNull()?.takeIf { it.optBoolean("done") }?.let { k to it.optLong("at") } }
            .sortedByDescending { it.second }.drop(REMEMBERED).forEach { e.remove(it.first) }
        if (!e.commit()) throw Failed(Why.FAILED)
    }

    /** A sealed one: into the private area, or (the decoy's) nowhere, by the same steps. */
    private fun sealed(t: Task) {
        val ctx = context()
        val real = t.state == ScopeState.REAL
        placed[t.key]?.let { secure(it); placed.remove(t.key); return }
        val key = if (real) VaultKey.get(ctx) ?: throw Failed(Why.FAILED) else DecoyKey.get(ctx)
        // The decoy's is staged and looked over too: whatever is wrong with a file goes wrong the same way.
        val part = staged(ctx)
        try {
            var size = 0L
            val opened = Pulled(t, room(ctx, 1)).use { src ->
                val file = part.outputStream()
                val counted = object : OutputStream() {
                    override fun write(b: Int) { file.write(b); size++ }
                    override fun write(b: ByteArray, off: Int, len: Int) { if (!t.going()) throw Stopped(); file.write(b, off, len); size += len }
                }
                // Every chunk is checked by its key, and the last is known to be the last: a cut or changed file never gets past this.
                val r = try { opening { VaultCrypto.open(key, src, counted, maxChunkBytes = VaultCrypto.CHUNK).also { file.fd.sync() } } } finally { file.close() }
                if (VaultCrypto.hex(r.fileId) != t.fileId || VaultCrypto.sealedSize(size, r.meta.size) != src.total) throw Failed(Why.BAD)
                r
            }
            // A PC keeps a fixed place for the description. It is read strictly, and never deeper than it can be.
            val meta = opened.meta.takeIf { it.size <= VaultCrypto.RESERVED_META }?.let { DeskJson.read(it.inputStream()) } ?: throw Failed(Why.BAD)
            if (size <= 0 || (meta["size"] as? DeskJson.Num)?.text != size.toString()) throw Failed(Why.BAD)
            val info = Mp4Index.finish(part) ?: throw Failed(Why.BAD)
            if (!real) return
            keep(ctx, t, part, meta, info)
        } finally { key.fill(0); part.delete() }
    }

    /** A file that can't be opened is a bad one; what stops the reading or the writing says so itself. */
    private inline fun <T> opening(f: () -> T): T = try { f() } catch (_: VaultCrypto.Damaged) { throw Failed(Why.BAD) } catch (_: VaultCrypto.UnsupportedChunkSize) { throw Failed(Why.BAD) }

    private fun keep(ctx: Context, t: Task, part: File, meta: Map<String, Any?>, info: Mp4Index.Info) {
        val dir = VideoFiles.fromAppsDir(ctx).apply { mkdirs() }
        val shown = VideoFiles.safeName(meta["name"] as? String, "video/mp4")
        val file = synchronized(VideoFiles) {
            if (!t.going()) throw Stopped()
            // Every writer of this folder holds this lock while it picks a name.
            File(dir, ExportPlan.unique(shown) { File(dir, it).exists() }).also { Files.move(part.toPath(), it.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        }
        fun number(name: String) = (meta[name] as? DeskJson.Num)?.text?.toLongOrNull()?.coerceAtLeast(0) ?: 0
        fun either(a: Int, name: String) = if (a > 0) a else number(name).coerceAtMost(100_000).toInt()
        val ref = VideoRef(uri = Uri.fromFile(file).toString(), name = file.name, size = file.length(),
            durationMs = info.durationMs.takeIf { it > 0 } ?: number("durationMs"),
            width = either(info.width, "width"), height = either(info.height, "height"), folder = "Saved from other apps", modified = file.lastModified())
        var kept: Boolean? = null
        try {
            // (Null: the phone's screen is too busy to answer. The video waits for it.)
            while (kept == null) kept = DeskMain.run {
                // The private area was locked there meanwhile: as if it had never come.
                val still = t.going() && t.scopes.isReal(t.device.fp, t.epoch)
                if (still) Store.setPrivate(listOf(ref), true)
                still
            }
        } finally { if (kept != true) file.delete() }
        if (kept != true) throw Stopped()
        val p = Placed(file, ref.size)
        // From here on the video stays, whatever happens: asked for again, it's only made sure of.
        placed[t.key] = p
        secure(p)
        placed.remove(t.key)
    }

    /** The video, its name and the phone's record of it are on the disk. Throws while they can't be said to be. */
    private fun secure(p: Placed) {
        // Moved or deleted by the owner since: the record says the rest.
        if (p.file.exists()) VideoFiles.settle(p.file, p.size)
        if (!Store.saveNow()) throw Failed(Why.FAILED)
    }

    /** For tests: everything asked for so far is over. */
    internal fun idle(): Boolean = synchronized(active) { active.isEmpty() }

    companion object {
        const val PATH = "/v1/jobs/import"
        const val STATUS = "/v1/jobs/import/status"
        private const val STORE = "render"
        private const val PREFIX = ".vb-import-"
        private const val BOOK = "desk_imports"
        private const val TRIES = 5
        private const val MAX_WAITING = 32
        private const val REMEMBERED = 200
        /** Left free for the phone itself. */
        private const val SPARE = 64L shl 20
        private val ID = Regex("[0-9a-f]{32}")

        internal fun stagingDir(context: Context) = File(context.noBackupFilesDir, "desk-import")

        /** What an import left when VB Player was closed: half-fetched files, and what was half put in Movies. Called before any import starts. */
        fun discardInterrupted(context: Context) {
            stagingDir(context).listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach { it.delete() }
            for (id in context.getSharedPreferences(BOOK, 0).all.keys) noted(context, id)?.takeIf { !it.optBoolean("done") }?.let { p ->
                made(p).forEach { runCatching { VideoFiles.discard(context, it) } }
            }
        }

        /** What was written down of the public import [id]. */
        private fun noted(context: Context, id: String): JSONObject? =
            runCatching { context.getSharedPreferences(BOOK, 0).getString(id, null)?.let(::JSONObject) }.getOrNull()
        private fun isNoted(context: Context, id: String) = noted(context, id)?.optBoolean("done") == true
        /** Where it was to be: exactly what [VideoFiles.publish] said it created. */
        private fun made(p: JSONObject): List<String> = p.optJSONArray("made")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()

        /** The phone's one, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskImport by lazy { DeskImport({ DeskRoutes.appContext }, DeskEvents.shared, DeskUpload.shared, RenderIds.shared) }
    }
}
