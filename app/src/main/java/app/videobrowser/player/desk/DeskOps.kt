package app.videobrowser.player.desk

import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.util.JsonToken
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoreOps
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.data.applyOps
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🧺 `POST /v1/ops` (M4, docs/ROADMAP-5.md §1.2): a paired PC or TV changes clips, marks, parts
 * to remove, a video's ♥ and tags, and playlists, in batches of up to [MAX_OPS] ops, made whole or
 * not at all.
 *
 * In this order:
 * 1. The body is read as a stream (cap [BODY_CAP]: a keyboard session sends many small batches,
 *    and a playlist of 2,000 videos renamed in one go fits) and must be one batch
 *    `{"v":1,"area":…,"ops":[…]}`, else 400. Saved data not read yet: `503 busy`.
 * 2. `area=private` without a REAL or DECOY scope: `404 not_found`, byte for byte an unknown route.
 * 3. Every op id already answered for this device, area and scope ([DeskOpIds]): the same answer
 *    again. Some of them only: 400.
 * 4. Media ids are looked up in the device's own map for the area (a public batch never sees a
 *    private video, and under DECOY the private map is empty, as in an empty REAL area), then
 *    the batch is checked and made on the main thread through [applyOps], waiting at most
 *    [mainWaitMs]: `503 busy` after that, with nothing made.
 * 5. A failed check: `422 op_failed` with the first failing op's index and code; a target changed
 *    since the device read it: `409 conflict` listing those op ids; otherwise `200` with each op's
 *    result and the area's new library rev.
 *
 * Under DECOY every op names something the empty area doesn't have, so every batch gets exactly
 * the answer an empty REAL area gives. Nothing here is logged.
 */
class DeskOps(
    private val env: Env = Phone,
    /** How long the desk thread waits for the main thread (§1.2 step 4). */
    private val mainWaitMs: Long = MAIN_WAIT_MS,
) : DeskRoute {
    /** What the route needs of the phone (swapped out in tests). */
    interface Env {
        /** The Store has read its saved data. */
        fun loaded(): Boolean
        /** Runs [task] on the main thread, some time later. */
        fun onMain(task: Runnable)
        /**
         * The library rev [device] would now be sent for the area ([viewer]: `Viewer(false, false)`
         * for public), or null when it can't be had. Called off the main thread.
         */
        fun rev(device: DeskPairing.Device, viewer: Store.Viewer): String?
        /** A clock that never jumps, for the replay entries. */
        fun now(): Long
    }

    /** This phone: the Store, its main thread, and the library the desk server reads ([attach]). */
    object Phone : Env {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        override fun loaded() = Store.loaded
        override fun onMain(task: Runnable) { main.post(task) }
        override fun rev(device: DeskPairing.Device, viewer: Store.Viewer): String? {
            val lib = library ?: return null
            return runCatching {
                if (viewer.private) lib.privateSnapshot(viewer)?.let { DeskSnapshot.encodePrivate(it, device.midKey).rev }
                else lib.snapshot()?.let { DeskSnapshot.encode(it, device.midKey).rev }
            }.getOrNull()
        }
        override fun now() = android.os.SystemClock.elapsedRealtime()
    }

    override val feature = "ops"
    override val bodyCap = BODY_CAP
    override val storeOnly = false
    override fun matches(method: String, path: String) = method == "POST" && path == PATH

    /** Answers already sent, by device, area and scope epoch. */
    internal val ids = DeskOpIds({ env.now() })

    /** One batch at a time per device and area, so a batch sent twice at once is made once. */
    private val locks = ConcurrentHashMap<String, Any>()

    /** The scopes whose ends this route listens to (the server's one; a test may have several). */
    private val watched = Collections.newSetFromMap(WeakHashMap<DeskScopes, Boolean>())

    private fun watch(scopes: DeskScopes) {
        synchronized(watched) {
            if (!watched.add(scopes)) return
            // A scope ended: its private answers go with it (a new scope keeps only its own).
            scopes.listeners += { fp, _, _ -> ids.dropPrivate(fp) }
        }
    }

    /** A batch as read from the body: its area and its ops, each still as sent. */
    private class Batch(val private: Boolean, val ops: List<Map<String, Any?>>, val opIds: List<String>)

    override fun handle(call: DeskCall): Boolean {
        watch(call.scopes)
        val batch = try { read(call.body) } catch (_: Exception) { null }
            ?: return call.error(400, "bad_request").also { call.closeAfter() }
        if (!env.loaded()) return call.error(503, "busy", listOf("Retry-After" to "5"))
        val device = call.device
        val scope = if (batch.private) call.scope()?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY } ?: return call.notFound() else null
        val viewer = Store.Viewer(private = batch.private, decoy = scope?.state == ScopeState.DECOY)
        val key = DeskOpIds.Key(device.fp, device.id, if (batch.private) DeskOpIds.PRIVATE else DeskOpIds.PUBLIC, scope?.epoch ?: 0L)
        val lock = locks.getOrPut("${device.fp}|${device.id}|${key.area}") { Any() }
        val answer = synchronized(lock) { run(call, batch, viewer, key) }
        // A private batch is the owner at work: it keeps the scope open, unless the device says it's background work.
        if (batch.private && call.header(BG_HEADER)?.trim() != "1") call.scopes.touch(device.fp)
        return answer()
    }

    /** Steps 3 to 5 for one batch; what to send, sent after the device's lock is let go. */
    private fun run(call: DeskCall, batch: Batch, viewer: Store.Viewer, key: DeskOpIds.Key): () -> Boolean {
        when (val known = ids.known(key, batch.opIds)) {
            is DeskOpIds.Known.All -> {
                val body = answer(known.rev, known.entries.map { it.result })
                return { call.send(200, body, JSON) }
            }
            DeskOpIds.Known.Some -> return { call.error(400, "bad_request") }
            DeskOpIds.Known.None -> {}
        }
        // The media ids, from this device's map for the area, off the main thread (the map is built here).
        val refs = HashMap<String, VideoRef?>()
        val resolve: (String) -> VideoRef? = { mid ->
            refs.getOrPut(mid) { call.video(mid)?.takeIf { it.private == batch.private }?.ref }
        }
        // Which of a playlist's videos the device can see now: one left out of its library stays in it.
        val seenOf: (String) -> Set<String>? = { pid ->
            Store.playlist(pid)?.videos?.filter { resolve(call.midOf(it)) != null }?.mapTo(HashSet()) { it.key }
        }
        val ops = batch.ops.map { opOf(it, resolve, seenOf) }
        val outcome = onMain { Store.applyOps(viewer, ops) } ?: return { call.error(503, "busy", listOf("Retry-After" to "1")) }
        return when (outcome) {
            is StoreOps.Outcome.Failed -> {
                val o = JSONObject().put("error", err("op_failed")).put("failed", outcome.index).put("opCode", outcome.code)
                ({ call.json(422, o) })
            }
            is StoreOps.Outcome.Conflict -> {
                val o = JSONObject().put("error", err("conflict")).put("conflicts", JSONArray(outcome.ids))
                ({ call.json(409, o) })
            }
            is StoreOps.Outcome.Applied -> {
                val results = outcome.results.map { r ->
                    JSONObject().put("id", r.id).apply {
                        r.clipId?.let { put("clipId", it) }
                        r.playlistId?.let { put("playlistId", it) }
                    }.toString()
                }
                val rev = env.rev(call.device, viewer)
                // A private scope that ended meanwhile keeps nothing.
                if (!key.private || call.scope()?.epoch == key.epoch) ids.put(key, batch.opIds.zip(results), rev)
                val body = answer(rev, results)
                ({ call.send(200, body, JSON) })
            }
        }
    }

    private fun err(code: String) = JSONObject().put("code", code).put("message", DeskServer.message(code))

    private fun answer(rev: String?, results: List<String>): ByteArray {
        val sb = StringBuilder("{")
        if (rev != null) sb.append("\"rev\":").append(JSONObject.quote(rev)).append(',')
        sb.append("\"results\":[").append(results.joinToString(",")).append("]}")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Runs [work] on the main thread and waits at most [mainWaitMs] for it to start. Null when it
     * didn't start in time (it then never runs: it looks first) or threw.
     */
    private fun <T : Any> onMain(work: () -> T): T? {
        val state = AtomicInteger(WAITING)
        val done = CountDownLatch(1)
        var out: T? = null
        env.onMain {
            if (!state.compareAndSet(WAITING, RUNNING)) return@onMain
            try { out = work() } catch (_: Exception) { out = null } finally { done.countDown() }
        }
        if (!done.await(mainWaitMs, TimeUnit.MILLISECONDS)) {
            if (state.compareAndSet(WAITING, CANCELLED)) return null
            // It started just in time: it's quick, so its answer is waited for.
            if (!done.await(RUNNING_WAIT_MS, TimeUnit.MILLISECONDS)) return null
        }
        return out
    }

    /* ---------- reading a batch ---------- */

    /**
     * The body as one batch, read as a stream: valid UTF-8 and JSON, `v` 1, an `area` this route
     * serves, 1 to [MAX_OPS] ops, each an object with a well-formed op id that's in the batch once.
     * Null (or a throw) otherwise.
     */
    private fun read(body: InputStream): Batch? {
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val r = JsonReader(InputStreamReader(body, dec))
        r.isLenient = false
        val top = value(r, 0) as? Map<*, *> ?: return null
        if (r.peek() != JsonToken.END_DOCUMENT) return null
        if ((top["v"] as? Num)?.long() != 1L) return null
        val private = when (top["area"]) { "public" -> false; "private" -> true; else -> return null }
        val list = top["ops"] as? List<*> ?: return null
        if (list.isEmpty() || list.size > MAX_OPS) return null
        val ops = ArrayList<Map<String, Any?>>(list.size)
        val opIds = ArrayList<String>(list.size)
        val seen = HashSet<String>()
        for (o in list) {
            @Suppress("UNCHECKED_CAST")
            val m = o as? Map<String, Any?> ?: return null
            val id = m["id"] as? String ?: return null
            if (!validOpId(id) || !seen.add(id)) return null
            ops += m; opIds += id
        }
        return Batch(private, ops, opIds)
    }

    /** A JSON number as sent (its text). */
    private class Num(val text: String) {
        fun long(): Long? = if (INT.matches(text)) text.toLongOrNull() else null
        fun float(): Float? = text.toDoubleOrNull()?.takeIf { it.isFinite() }?.toFloat()
    }

    /** One JSON value: a map (keys once each), a list, a string, a [Num], a Boolean or null. */
    private fun value(r: JsonReader, depth: Int): Any? {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("too deep")
        return when (r.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val m = LinkedHashMap<String, Any?>()
                r.beginObject()
                while (r.hasNext()) {
                    val k = r.nextName()
                    if (m.containsKey(k)) throw IllegalArgumentException("a name twice")
                    m[k] = value(r, depth + 1)
                }
                r.endObject()
                m
            }
            JsonToken.BEGIN_ARRAY -> {
                val l = ArrayList<Any?>()
                r.beginArray()
                while (r.hasNext()) l += value(r, depth + 1)
                r.endArray()
                l
            }
            JsonToken.STRING -> r.nextString()
            JsonToken.NUMBER -> Num(r.nextString())
            JsonToken.BOOLEAN -> r.nextBoolean()
            JsonToken.NULL -> { r.nextNull(); null }
            else -> throw IllegalArgumentException("not a value")
        }
    }

    /** Thrown while an op is read: it's [StoreOps.Unreadable]. */
    private class Bad : Exception(null, null, false, false)

    /** The fields of one op as sent. Null values count as not given. */
    private class Fields(val m: Map<String, Any?>) {
        fun has(k: String) = m[k] != null
        fun long(k: String): Long = (m[k] as? Num)?.long() ?: throw Bad()
        fun longOr(k: String): Long? = if (has(k)) long(k) else null
        fun int(k: String): Int = long(k).let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else throw Bad() }
        fun intOr(k: String): Int? = if (has(k)) int(k) else null
        fun string(k: String): String = m[k] as? String ?: throw Bad()
        fun stringOr(k: String): String? = if (has(k)) string(k) else null
        fun bool(k: String): Boolean = m[k] as? Boolean ?: throw Bad()
        fun boolOr(k: String): Boolean? = if (has(k)) bool(k) else null
        fun strings(k: String): List<String> = (m[k] as? List<*> ?: throw Bad()).map { it as? String ?: throw Bad() }
        fun stringsOr(k: String): List<String>? = if (has(k)) strings(k) else null
        fun obj(k: String): Fields = Fields((m[k] as? Map<*, *> ?: throw Bad()).entries.associate { (a, b) -> (a as String) to b })
        /** `zoom`: given (true) and its value, null for none. */
        fun zoom(): Pair<Boolean, Zoom?> {
            if (!m.containsKey("zoom")) return false to null
            val z = m["zoom"] ?: return true to null
            val o = Fields((z as? Map<*, *> ?: throw Bad()).entries.associate { (a, b) -> (a as String) to b })
            fun f(k: String) = (o.m[k] as? Num)?.float() ?: throw Bad()
            return true to Zoom(f("s"), f("x"), f("y"))
        }
        fun clipFields(): StoreOps.ClipFields {
            val (hasZoom, zoom) = zoom()
            return StoreOps.ClipFields(
                start = longOr("start"), end = longOr("end"), repeat = intOr("repeat"), rating = intOr("rating"),
                name = stringOr("name"), tags = stringsOr("tags"), hasZoom = hasZoom, zoom = zoom, on = boolOr("on"),
            )
        }
    }

    /** One op as sent, its media ids looked up with [resolve]. Unreadable when it isn't one [StoreOps] knows. */
    private fun opOf(m: Map<String, Any?>, resolve: (String) -> VideoRef?, seenOf: (String) -> Set<String>?): StoreOps.Op {
        val id = m["id"] as String
        val f = Fields(m)
        return try {
            fun video() = resolve(f.string("mid"))
            when (m["op"]) {
                "clip.add" -> StoreOps.ClipAdd(
                    id, video(), f.long("start"), f.long("end"), f.intOr("repeat") ?: 1, f.intOr("rating") ?: 0,
                    f.stringOr("name") ?: "", f.stringsOr("tags").orEmpty(), f.zoom().second, f.boolOr("on") ?: true,
                )
                "clip.set" -> StoreOps.ClipSet(id, video(), f.string("clipId"), f.obj("expect").clipFields(), f.clipFields())
                "clip.delete" -> StoreOps.ClipDelete(id, video(), f.string("clipId"), f.obj("expect").clipFields())
                "mark.add" -> StoreOps.MarkAdd(id, video(), f.long("atMs"))
                "mark.delete" -> StoreOps.MarkDelete(id, video(), f.long("atMs"))
                "removal.add" -> StoreOps.RemovalAdd(id, video(), f.long("first"), f.long("last"))
                "removal.delete" -> StoreOps.RemovalDelete(id, video(), f.long("first"), f.long("last"))
                "video.set" -> StoreOps.VideoSet(id, video(), f.boolOr("fav"), f.stringsOr("tags"))
                "playlist.add" -> StoreOps.PlaylistAdd(id, f.stringOr("name") ?: "", f.strings("mids").map(resolve))
                "playlist.set" -> {
                    val pid = f.string("playlistId")
                    val mids = f.stringsOr("mids")
                    StoreOps.PlaylistSet(
                        id, pid, f.obj("expect").long("updated"), f.stringOr("name"), mids?.map(resolve),
                        seen = if (mids != null) seenOf(pid) ?: emptySet() else null,
                    )
                }
                "playlist.delete" -> StoreOps.PlaylistDelete(id, f.string("playlistId"), f.obj("expect").long("updated"))
                else -> StoreOps.Unreadable(id)
            }
        } catch (_: Bad) {
            StoreOps.Unreadable(id)
        } catch (_: ClassCastException) {
            StoreOps.Unreadable(id)
        }
    }

    companion object {
        const val PATH = "/v1/ops"
        /** 256 KiB: why it's over 4 KiB is in docs/ROADMAP-5.md §1.2. Read as a stream. */
        const val BODY_CAP = 256L * 1024
        const val MAX_OPS = 500
        /** How long a batch waits for the main thread to take it (§1.2 step 4). */
        const val MAIN_WAIT_MS = 2_000L
        /** Once the main thread has taken it, how long its answer may take. */
        private const val RUNNING_WAIT_MS = 30_000L
        /** How deep a batch's JSON may nest (an op's `expect.zoom` is the deepest: 5). */
        private const val MAX_DEPTH = 8
        private const val BG_HEADER = "X-VB-Bg"
        private const val JSON = "application/json; charset=utf-8"
        private const val WAITING = 0
        private const val RUNNING = 1
        private const val CANCELLED = 2
        private val INT = Regex("-?(0|[1-9][0-9]*)")

        /** An op id: 16 random bytes, b64u without padding, 22 characters. */
        fun validOpId(s: String): Boolean =
            s.length == 22 && s.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } &&
                DeskMath.unb64u(s)?.size == 16

        /** The route the registry lists (docs/ROADMAP-5.md §1.1). */
        val route: DeskRoute by lazy { DeskOps() }

        /**
         * The library the desk server reads, for the new rev a made batch is answered with. Set by
         * whoever starts the server ([attach]); without it the answer leaves `rev` out, and the
         * device fetches the library as it would after any change.
         */
        @Volatile var library: DeskServer.Library? = null
            private set

        fun attach(library: DeskServer.Library) { this.library = library }
    }
}
