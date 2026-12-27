package app.videobrowser.player.desk

import android.content.Context
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.PcVaultExport
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.player.JobOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.WeakHashMap

/**
 * 🎬 `/v1/jobs` (docs/ROADMAP-5.md §9.2): saves made **on the phone** that a paired PC asked for, by
 * [Exports.startJob], as the phone's own save buttons make them.
 *
 * - `POST /v1/jobs` starts one: an edit, a clip or a grid. Its body cap is 16 KiB because a grid's
 *   and later kinds' ids need more than 4; it is read as a stream.
 * - `GET /v1/jobs` lists the ones this device started, private ones only while the private area it
 *   started them in is still open there.
 * - `POST /v1/jobs/{id}/cancel` stops one.
 * - `GET /v1/jobs/{id}/result`: a public one's video, with `Range`; a private one's only sealed, with
 *   a new file id each time, and only from its start.
 *
 * A target that isn't there, or is private to a device that hasn't the private area open, gets the
 * bytes of an unknown route; under the decoy PIN the private area is empty, so everything in it does
 * too. A private job is cancelled, and forgotten, when the scope it was started in ends. A public
 * job whose videos were hidden since is no longer listed or given out.
 */
class DeskJobs(private val env: Env, private val events: DeskEvents) : DeskPerDevice {
    /** What this takes from the phone, replaceable in tests. */
    interface Env {
        val context: Context
        fun loaded(): Boolean
        /** May a video in the gallery be shown to a PC now? */
        fun isPublic(ref: VideoRef): Boolean
        fun open(ref: VideoRef): HttpCore.Source?
        /** A clock that never jumps. */
        fun now(): Long
    }

    object Phone : Env {
        override val context: Context get() = DeskRoutes.appContext
        private val library by lazy { PhoneLibrary(context) }
        override fun loaded() = Store.loaded
        override fun isPublic(ref: VideoRef) = library.isPublic(ref)
        override fun open(ref: VideoRef) = library.open(ref)
        override fun now() = android.os.SystemClock.elapsedRealtime()
    }

    private class Entry(val id: String, val device: DeskPairing.Device, val private: Boolean, val epoch: Long, val scopes: DeskScopes, val kind: String, val job: Exports.Job) {
        /** What the device was last told, and when; [due]: a later telling is waiting its second. */
        var told: Pair<String, Int>? = null
        var toldAt = 0L
        var due = false
        val key get() = "job:$id"
    }

    /** Newest first. */
    private val entries = ArrayList<Entry>()
    private val watched = Collections.newSetFromMap(WeakHashMap<DeskScopes, Boolean>())

    private fun mine(deviceId: String): List<Entry> = synchronized(entries) { entries.filter { it.device.id == deviceId } }
    private fun drop(e: Entry) { synchronized(entries) { entries.remove(e) }; events.cancel(e.device.id, e.key) }

    private fun watch(scopes: DeskScopes) {
        events.attach(scopes)
        synchronized(watched) {
            if (!watched.add(scopes)) return
            // Its private jobs stop, whatever ended the scope; posted, so after any start already on its way.
            scopes.endedListeners += { fp, ended, _ ->
                DeskMain.post {
                    val gone = synchronized(entries) { entries.filter { it.private && it.device.fp == fp && it.epoch == ended } }
                    gone.forEach { Exports.cancel(env.context, it.job); drop(it) }
                }
            }
        }
    }

    /* ---------- how they're going (main thread) ---------- */

    private fun state(j: Exports.Job): Pair<String, Int> {
        val over = j.ended
        return when {
            over != null -> when (over.error) { null -> "done" to 100; Exports.CANCELLED -> "cancelled" to -1; else -> "failed" to -1 }
            Exports.current === j -> "running" to j.progress.coerceIn(-1, 100)
            j !in Exports.waitingJobs() -> "failed" to -1
            Exports.paused -> "paused" to -1
            Exports.needsPhone(j) -> "needs_phone" to -1
            else -> "waiting" to -1
        }
    }

    /** May its device still hear of [e]? */
    private fun shown(e: Entry): Boolean =
        if (e.private) e.scopes.isReal(e.device.fp, e.epoch)
        else !Exports.stillPrivate(e.job, Exports.partsOf(e.job)) && e.job.ended?.let { d -> d.private || d.video?.let(Store::isPrivateNow) == true } != true

    private var listening = false
    private val onChange: () -> Unit = { synchronized(entries) { entries.toList() }.forEach(::tell) }

    /** At most one `job.update` a second for each job, the newest state always among them. */
    private fun tell(e: Entry) {
        if (synchronized(entries) { e !in entries }) return
        if (!shown(e)) { events.cancel(e.device.id, e.key); return }
        val now = state(e.job)
        if (now == e.told || e.due) return
        val wait = e.toldAt + EVERY_MS - env.now()
        if (e.told != null && wait > 0) {
            e.due = true
            DeskMain.post(wait) { e.due = false; tell(e) }
            return
        }
        e.told = now; e.toldAt = env.now()
        events.post(e.device, "job.update", JSONObject().put("jobId", e.id).put("state", now.first).put("progress", now.second),
            if (e.private) DeskEvents.Kind.PRIVATE else DeskEvents.Kind.PUBLIC, key = e.key)
    }

    override fun deviceIds(): Set<String> = synchronized(entries) { entries.mapTo(HashSet()) { it.device.id } }
    override fun forgotten(deviceId: String) {
        mine(deviceId).forEach { e -> if (e.private) DeskMain.post { Exports.cancel(env.context, e.job) }; drop(e) }
    }

    /* ---------- the routes ---------- */

    private fun background(call: DeskCall) = DeskScopes.background(call.header(DeskScopes.BG_HEADER))
    private fun unknown(call: DeskCall): Boolean { if (call.contentLength > 0) call.closeAfter(); return call.notFound() }
    private fun busy(call: DeskCall) = call.error(503, "busy", listOf("Retry-After" to "5"))

    private abstract inner class Route(override val bodyCap: Long) : DeskRoute, DeskPerDevice by this@DeskJobs {
        override val feature = "jobs"
        override val storeOnly = false
    }

    val start: DeskRoute = object : Route(START_CAP) {
        override fun matches(method: String, path: String) = method == "POST" && path == PATH
        override fun handle(call: DeskCall) = start(call)
    }
    val list: DeskRoute = object : Route(0) {
        override fun matches(method: String, path: String) = method == "GET" && path == PATH
        override fun handle(call: DeskCall) = list(call)
    }
    val cancel: DeskRoute = object : Route(0) {
        override fun matches(method: String, path: String) = method == "POST" && idOf(path, "/cancel") != null
        override fun handle(call: DeskCall) = cancel(call, idOf(call.path, "/cancel")!!)
    }
    val result: DeskRoute = object : Route(0) {
        override fun matches(method: String, path: String) = (method == "GET" || method == "HEAD") && idOf(path, "/result") != null
        override fun handle(call: DeskCall) = result(call, idOf(call.path, "/result")!!)
    }
    val all: List<DeskRoute> get() = listOf(start, list, cancel, result)

    private fun idOf(path: String, end: String): String? =
        if (path.startsWith("$PATH/") && path.endsWith(end)) path.substring(PATH.length + 1, path.length - end.length).takeIf(ID::matches) else null

    private sealed class Asked {
        class Of(val kind: String, val target: Exports.Target) : Asked()
        object Malformed : Asked()
        object Missing : Asked()
    }

    /** What the body names, in the area it names; [Asked.Missing] for whatever this device may not know of. */
    private fun asked(call: DeskCall, m: Map<String, Any?>, private: Boolean, scope: Scope?): Asked {
        val viewer = Store.Viewer(private, decoy = scope?.state == ScopeState.DECOY)
        val videos = HashMap<String, DeskCall.Video?>()
        fun video(mid: String) = videos.getOrPut(mid) { call.video(mid) }
        when (m["kind"]) {
            "edit" -> {
                val id = m["editId"] as? String ?: return Asked.Malformed
                val e = Store.edits(viewer).firstOrNull { it.id == id } ?: return Asked.Missing
                // A public one only if every video in it is one this device is shown.
                if (!private && e.parts.any { p -> video(call.midOf(p.video)).let { it == null || it.private } }) return Asked.Missing
                return Asked.Of("edit", Exports.Target.OfEdit(e))
            }
            "clip" -> {
                val mid = m["mid"] as? String ?: return Asked.Malformed
                val id = m["clipId"] as? String ?: return Asked.Malformed
                val v = video(mid)?.takeIf { it.private == private } ?: return Asked.Missing
                val c = Store.clips(v.ref.key).firstOrNull { it.id == id } ?: return Asked.Missing
                return Asked.Of("clip", Exports.Target.OfClip(v.ref, c))
            }
            "grid" -> {
                val mids = (m["mids"] as? List<*>)?.map { it as? String ?: return Asked.Malformed } ?: return Asked.Malformed
                val sound = if (m["sound"] == null) 0 else (m["sound"] as? DeskJson.Num)?.int() ?: return Asked.Malformed
                if (mids.size !in 2..4 || sound !in mids.indices) return Asked.Malformed
                val found = mids.map { video(it) ?: return Asked.Missing }
                // The private area's: at least one private, as an edit there is.
                if (found.any { it.private } != private) return Asked.Missing
                return Asked.Of("grid", Exports.Target.OfGrid(found.map { it.ref }, sound))
            }
        }
        return Asked.Malformed
    }

    private fun optionsOf(m: Map<String, Any?>): JobOptions? {
        val o = m["options"] ?: return JobOptions.of(null, null, null)
        if (o !is Map<*, *>) return null
        val size = o["size"]?.let { (it as? DeskJson.Num)?.int() ?: return null }
        val quality = o["quality"]?.let { it as? String ?: return null }
        val gif = o["gif"]?.let { it as? Boolean ?: return null }
        return JobOptions.of(size, quality, gif)
    }

    private fun start(call: DeskCall): Boolean {
        watch(call.scopes)
        fun bad(): Boolean { call.closeAfter(); return call.error(400, "bad_request") }
        val m = DeskJson.read(call.body) ?: return bad()
        if ((m["v"] as? DeskJson.Num)?.int() != 1) return bad()
        val private = DeskJson.private(m) ?: return bad()
        val options = optionsOf(m) ?: return bad()
        if (!env.loaded()) return busy(call)
        val device = call.device
        val scope = call.scope()?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY }
        if (private && scope == null) return unknown(call)
        if (private) call.scopes.touch(device.fp, background(call))
        val asked = when (val a = asked(call, m, private, scope)) {
            is Asked.Of -> a
            Asked.Malformed -> return bad()
            Asked.Missing -> return unknown(call)
        }
        val scopes = call.scopes
        val epoch = if (private) scope!!.epoch else 0L
        // Nothing private is ever found under the decoy: only REAL comes this far.
        val open: (() -> Boolean)? = if (private) ({ scopes.isReal(device.fp, epoch) }) else null
        val answer = DeskMain.run<() -> Boolean> {
            if (open?.invoke() == false) return@run ({ unknown(call) })
            if (!listening) { Exports.addListener(onChange); listening = true }
            when (val s = Exports.startJob(env.context, asked.target, options.toExport(), open)) {
                is Exports.Started.Refused -> ({ call.error(422, "op_failed") })
                is Exports.Started.Already -> {
                    // Asked for twice (an answer that never arrived): the same one. Changed since: the older
                    // version is never given out as the new one.
                    val e = mine(device.id).firstOrNull { s.same && it.job === s.job && s.job.options == options.toExport() && it.private == private }
                    if (e != null) ({ made(call, e.id) }) else ({ call.error(409, "conflict") })
                }
                is Exports.Started.Queued -> {
                    val e = Entry(DeskMath.b64u(VaultCrypto.randomBytes(12)), device, private, epoch, scopes, asked.kind, s.job)
                    synchronized(entries) { entries.add(0, e) }
                    mine(device.id).filter { it.job.ended != null }.drop(KEPT).forEach(::drop)
                    tell(e)
                    ({ made(call, e.id) })
                }
            }
        } ?: return busy(call)
        return answer()
    }

    private fun made(call: DeskCall, id: String) = call.json(201, JSONObject().put("jobId", id))

    private fun list(call: DeskCall): Boolean {
        watch(call.scopes)
        call.scopes.touch(call.device.fp, background(call))
        val rows = DeskMain.run {
            JSONArray().apply {
                mine(call.device.id).filter(::shown).forEach { e ->
                    val (state, progress) = state(e.job)
                    put(JSONObject().put("jobId", e.id).put("area", if (e.private) "private" else "public").put("kind", e.kind)
                        .put("state", state).put("progress", progress).put("name", e.job.name))
                }
            }
        } ?: return busy(call)
        return call.json(200, JSONObject().put("jobs", rows))
    }

    private fun cancel(call: DeskCall, id: String): Boolean {
        watch(call.scopes)
        val found = DeskMain.run {
            val e = mine(call.device.id).firstOrNull { it.id == id }?.takeIf(::shown)
            if (e != null) Exports.cancel(env.context, e.job)
            e != null
        } ?: return busy(call)
        if (!found) return unknown(call)
        return call.send(204)
    }

    private fun result(call: DeskCall, id: String): Boolean {
        watch(call.scopes)
        class Found(val e: Entry?, val ref: VideoRef?)
        val found = DeskMain.run {
            val e = mine(call.device.id).firstOrNull { it.id == id }?.takeIf(::shown)
            Found(e, e?.job?.ended?.takeIf { it.error == null }?.video)
        } ?: return busy(call)
        val e = found.e ?: return unknown(call)
        val ref = found.ref ?: return unknown(call)
        if (!e.private) {
            if (!env.isPublic(ref)) return unknown(call)
            val src = runCatching { env.open(ref) }.getOrNull() ?: return unknown(call)
            return src.use {
                call.serveComputed(object : DeskCall.Computed {
                    override val size = it.size
                    override fun accepts(from: Long) = true
                    override fun open(from: Long): InputStream = SourceStream(it, from)
                }, "video/mp4") { !Store.isPrivateNow(ref) }
            }
        }
        val bg = background(call)
        call.scopes.touch(call.device.fp, bg)
        val key = VaultKey.get(env.context) ?: return call.error(409, "no_vault_key")
        try {
            val src = runCatching { env.open(ref) }.getOrNull() ?: return unknown(call)
            return src.use {
                val meta = PcVaultExport.meta(ref, it.size)
                VaultKey.recordExported(env.context, key)
                call.serveComputed(object : DeskCall.Computed {
                    override val size = VaultCrypto.sealedSize(it.size, meta.size)
                    // Sealed anew each time under a new id: only ever from the start.
                    override fun open(from: Long): InputStream = SealingStream(key, meta, SourceStream(it, 0))
                }, "application/octet-stream") {
                    call.scopes.touch(call.device.fp, bg)
                    e.scopes.isReal(call.device.fp, e.epoch)
                }
            }
        } finally { key.fill(0) }
    }

    companion object {
        const val PATH = "/v1/jobs"
        const val START_CAP = 16L * 1024
        const val EVERY_MS = 1_000L
        /** Finished jobs remembered for a device. */
        const val KEPT = 50
        private val ID = Regex("[A-Za-z0-9_-]{16}")

        /** The phone's ones, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskJobs by lazy { DeskJobs(Phone, DeskEvents.shared) }
    }
}

/** A video's bytes from [at] on, as a stream (closing it leaves [src] open). */
private class SourceStream(private val src: HttpCore.Source, private var at: Long) : InputStream() {
    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val left = src.size - at
        if (left <= 0) return -1
        val n = minOf(len.toLong(), left).toInt()
        val got = if (off == 0) src.read(at, b, n) else ByteArray(n).let { t -> src.read(at, t, n).also { g -> if (g > 0) t.copyInto(b, off, 0, g) } }
        // Shorter than it was: never a file that says it is whole.
        if (got <= 0) throw IOException("the video ended early")
        at += got
        return got
    }
}

/**
 * [input] sealed as a `.vbv` ([VaultCrypto]) while it's read, one chunk at a time in memory, under a
 * new random file id.
 */
internal class SealingStream(vaultKey: ByteArray, meta: ByteArray, private val input: InputStream) : InputStream() {
    private val id = VaultCrypto.randomBytes(16)
    private val key = VaultCrypto.fileKey(vaultKey, id)
    private var out = VaultCrypto.sealMeta(key, id, meta).let { ByteArrayInputStream(VaultCrypto.header(id, it.size) + it) }
    private var cur = ByteArray(VaultCrypto.CHUNK)
    private var next = ByteArray(VaultCrypto.CHUNK)
    private var curLen = -1
    private var counter = 0
    private var last = false

    private fun fill(b: ByteArray): Int { var n = 0; while (n < b.size) { val r = input.read(b, n, b.size - n); if (r < 0) break; n += r }; return n }

    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = out.read(b, off, len)
        if (n > 0) return n
        if (last) return -1
        if (curLen < 0) curLen = fill(cur)
        // One chunk ahead, so the last is known to be the last.
        val nextLen = if (curLen == cur.size) fill(next) else 0
        last = nextLen == 0
        out = ByteArrayInputStream(VaultCrypto.sealChunk(key, id, counter++, last, cur, 0, curLen))
        val t = cur; cur = next; next = t; curLen = nextLen
        return out.read(b, off, len)
    }

    override fun close() { key.fill(0); cur.fill(0); next.fill(0); last = true; out = ByteArrayInputStream(ByteArray(0)); input.close() }
}
