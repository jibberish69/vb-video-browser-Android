package app.videobrowser.player.desk

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.transfer.core.TransferMath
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
 * second one. Once it is in place, `store.delete` tells the PC that its copy may go. Nothing about a
 * private one is written down or logged.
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
    override fun matches(method: String, path: String) = method == "POST" && path == PATH

    private class Task(val device: DeskPairing.Device, val fileId: String, val name: String?, val scopes: DeskScopes, val state: ScopeState, val epoch: Long) {
        val private get() = state != ScopeState.NONE
        val key get() = device.id + "|" + fileId
        @Volatile var stopped = false
        @Volatile var fetch: DeskUpload.Fetch? = null
        fun going() = !stopped && (!private || scopes.isOpen(device.fp, epoch))
        fun stop() { stopped = true; fetch?.giveUp() }
    }

    private class Stopped : IOException("stopped")
    private class Failed(why: String) : IOException(why)

    /** Under its own lock: what is under way or waiting, and what is in place already. */
    private val active = LinkedHashMap<String, Task>()
    private val finished = LinkedHashSet<String>()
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
        val name = (o["name"] as? String)?.takeIf { !private && it.isNotBlank() }
        val t = Task(device, id!!, name, call.scopes, scope?.state ?: ScopeState.NONE, scope?.epoch ?: 0L)
        val done = synchronized(active) {
            if (t.key in finished) true
            else {
                // Asked for again while it is under way: that one goes on.
                if (t.key !in active) {
                    if (active.values.count { it.device.id == device.id } >= MAX_WAITING) return call.error(503, "busy", listOf("Retry-After" to "30"))
                    active[t.key] = t
                    worker.execute { run(t) }
                }
                false
            }
        }
        // Here already: the PC didn't hear that it may delete its copy.
        if (done) tellDone(t)
        return call.send(204)
    }

    private fun tellDone(t: Task) {
        events.post(t.device, "store.delete", JSONObject().put("fileId", t.fileId).put("store", STORE), DeskEvents.Kind.SEALED, sticky = true, key = "delete:$STORE:${t.fileId}")
    }

    /* ---------- one import, on the worker ---------- */

    private fun run(t: Task) {
        val ok = try {
            if (!cleaned) { discardInterrupted(context()); cleaned = true }
            if (!t.going()) throw Stopped()
            if (t.private) sealed(t) else public(t)
            true
        } catch (_: Exception) {
            // Nothing is in place. The PC still has it, and may ask again.
            false
        }
        synchronized(active) {
            active.remove(t.key)
            if (ok) { finished += t.key; while (finished.size > REMEMBERED) finished.remove(finished.first()) }
        }
        if (ok) tellDone(t)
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
            if (++failures >= TRIES) throw Failed("the PC can't be reached")
        }

        private fun next(): InputStream? {
            val end = at + TransferMath.CHUNK_REQ - 1
            // Sealed bytes and opaque ids only, for a private file and for a decoy's alike.
            val f = upload.fetch(t.device, t.fileId, at, if (total > 0) minOf(end, total - 1) else end, STORE,
                if (t.private) DeskEvents.Kind.SEALED else DeskEvents.Kind.PUBLIC) ?: run { failed(); return null }
            t.fetch = f
            val s = if (t.going()) f.take(takeMs) else null
            if (f.failure == "missing") throw Failed("not on the PC any more")
            if (s == null) { failed(); return null }
            if (total < 0) {
                if (f.total <= 0 || !room(f.total)) throw Failed("no room")
                total = f.total
            } else if (f.total != total) throw Failed("it changed on the PC")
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
        val book = ctx.getSharedPreferences(BOOK, 0)
        book.getString(t.fileId, null)?.let { said ->
            // In place before VB Player was closed, or closed just as it was being put there: looked for, never made twice.
            val p = runCatching { JSONObject(said) }.getOrNull() ?: return@let
            if (p.optBoolean("done") || isThere(ctx, p.optString("name"), p.optLong("size"), p.optLong("at"))) { note(ctx, t.fileId, null); return }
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
                if (part.length() != src.total) throw Failed("not whole")
            }
            if (!sha(part).contentEquals(want.digest())) throw Failed("not written whole")
            val info = Mp4Index.finish(part) ?: throw Failed("not a whole video")
            val name = VideoFiles.safeName(t.name ?: ("VB Desk " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())), "video/mp4").substringBeforeLast('.') + ".mp4"
            if (!t.going()) throw Stopped()
            note(ctx, t.fileId, JSONObject().put("name", name).put("size", part.length()).put("at", System.currentTimeMillis()))
            try {
                VideoFiles.publish(ctx, part, name, info.durationMs, info.width, info.height, cancelled = { t.stopped })
            } catch (e: Exception) { forget(ctx, t.fileId); throw e }
            note(ctx, t.fileId, null)
        } finally { part.delete() }
    }

    /** Written before a public file is put in place ([publishing]) and after (null: it's there). Public ids and names only. */
    private fun note(ctx: Context, id: String, publishing: JSONObject?) {
        val sp = ctx.getSharedPreferences(BOOK, 0)
        val now = System.currentTimeMillis()
        val e = sp.edit().putString(id, (publishing ?: JSONObject().put("done", true).put("at", now)).toString())
        sp.all.mapNotNull { (k, v) -> runCatching { k to JSONObject(v as String).optLong("at") }.getOrNull() }.sortedByDescending { it.second }.drop(REMEMBERED).forEach { e.remove(it.first) }
        e.commit()
    }
    private fun forget(ctx: Context, id: String) { ctx.getSharedPreferences(BOOK, 0).edit().remove(id).commit() }

    /** Is a video VB Player put in its folder since [since], called [name] (or "name (1)") and [size] bytes long, there? */
    private fun isThere(ctx: Context, name: String, size: Long, since: Long): Boolean = runCatching {
        val stem = name.substringBeforeLast('.')
        fun mine(n: String) = n == name || (n.startsWith("$stem (") && n.endsWith(").mp4"))
        if (Build.VERSION.SDK_INT >= 29) {
            ctx.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Video.Media.DISPLAY_NAME),
                "${MediaStore.Video.Media.SIZE}=? AND ${MediaStore.Video.Media.DATE_ADDED}>=? AND ${MediaStore.Video.Media.RELATIVE_PATH}=?",
                arrayOf("$size", "${since / 1000 - 5}", Environment.DIRECTORY_MOVIES + "/" + VideoFiles.FOLDER + "/"), null)
                ?.use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.any(::mine) } == true
        } else @Suppress("DEPRECATION") {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VideoFiles.FOLDER)
                .listFiles { f -> f.length() == size && mine(f.name) }?.isNotEmpty() == true
        }
    }.getOrDefault(false)

    /** A sealed one: into the private area, or (the decoy's) nowhere, by the same steps. */
    private fun sealed(t: Task) {
        val ctx = context()
        val real = t.state == ScopeState.REAL
        val key = if (real) VaultKey.get(ctx) ?: throw Failed("no key") else DecoyKey.get(ctx)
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
                val r = try { VaultCrypto.open(key, src, counted).also { file.fd?.sync() } } finally { file.close() }
                if (VaultCrypto.hex(r.fileId) != t.fileId || VaultCrypto.sealedSize(size, r.meta.size) != src.total) throw Failed("another file")
                r
            }
            val meta = JSONObject(String(opened.meta, Charsets.UTF_8))
            if (size <= 0 || meta.getLong("size") != size) throw Failed("not whole")
            val info = Mp4Index.finish(part) ?: throw Failed("not a whole video")
            if (!real) return
            keep(ctx, t, part, meta, info)
        } finally { key.fill(0); part.delete() }
    }

    private fun keep(ctx: Context, t: Task, part: File, meta: JSONObject, info: Mp4Index.Info) {
        val dir = VideoFiles.fromAppsDir(ctx).apply { mkdirs() }
        val shown = VideoFiles.safeName(meta.optString("name"), "video/mp4")
        val file = synchronized(VideoFiles) {
            if (!t.going()) throw Stopped()
            // Every writer of this folder holds this lock while it picks a name.
            File(dir, ExportPlan.unique(shown) { File(dir, it).exists() }).also { Files.move(part.toPath(), it.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        }
        fun either(a: Int, name: String) = if (a > 0) a else meta.optInt(name).coerceAtLeast(0)
        val ref = VideoRef(uri = Uri.fromFile(file).toString(), name = file.name, size = file.length(),
            durationMs = info.durationMs.takeIf { it > 0 } ?: meta.optLong("durationMs").coerceAtLeast(0),
            width = either(info.width, "width"), height = either(info.height, "height"), folder = "Saved from other apps", modified = file.lastModified())
        val kept = runCatching {
            DeskMain.run {
                // The private area was locked there meanwhile: as if it had never come.
                val still = t.going() && t.scopes.isReal(t.device.fp, t.epoch)
                if (still) Store.setPrivate(listOf(ref), true)
                still
            }
        }.getOrNull()
        if (kept != true) { file.delete(); throw Stopped() }
        runCatching { Store.flush() }
    }

    /** For tests: everything asked for so far is over. */
    internal fun idle(): Boolean = synchronized(active) { active.isEmpty() }

    companion object {
        const val PATH = "/v1/jobs/import"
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

        /** What an import left when VB Player was closed. Called before any import starts. */
        fun discardInterrupted(context: Context) {
            stagingDir(context).listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach { it.delete() }
        }

        /** The phone's one, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskImport by lazy { DeskImport({ DeskRoutes.appContext }, DeskEvents.shared, DeskUpload.shared, RenderIds.shared) }
    }
}
