package app.videobrowser.player.desk

import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.util.JsonToken
import app.videobrowser.player.data.Playlist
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
 *    [mainWaitMs] for it to start: `503 busy` after that, with nothing made. The main thread looks
 *    at the replay entries again first, and for a private batch at the scope (ended meanwhile:
 *    the unknown-route answer, nothing made), and keeps what it made itself, so a batch answered
 *    busy while it was being made is replayed when sent again, never made twice.
 * 5. A failed check: `422 op_failed` with the first failing op's index and code; a target changed
 *    since the device read it: `409 conflict` listing those op ids; otherwise `200` with each op's
 *    result and the area's new library rev (from the desk server's own build, [revs]). A setter
 *    that threw after some ops were made: `500`, those kept, so the batch sent again is a 400.
 *
 * Under DECOY every op names something the empty area doesn't have, so every batch gets exactly
 * the answer an empty REAL area gives. Nothing here is logged.
 */
class DeskOps(
    private val env: Env = Phone,
    /** How long the desk thread waits for the main thread (§1.2 step 4). */
    private val mainWaitMs: Long = MAIN_WAIT_MS,
    /** Once the main thread has taken a batch, how long its answer may take. */
    private val runningWaitMs: Long = RUNNING_WAIT_MS,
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

    /** The rev of an area as the desk server would now send it ([Env.rev]). */
    fun interface Revs { fun rev(device: DeskPairing.Device, viewer: Store.Viewer): String? }

    /** This phone: the Store, its main thread, and the rev the desk server's own build has ([revs]). */
    object Phone : Env {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        override fun loaded() = Store.loaded
        override fun onMain(task: Runnable) { main.post(task) }
        override fun rev(device: DeskPairing.Device, viewer: Store.Viewer): String? =
            revs?.let { r -> runCatching { r.rev(device, viewer) }.getOrNull() }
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
            scopes.endedListeners += { fp, ended, _ -> ids.dropEpoch(fp, ended) }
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

    /** What the main thread did with a batch. */
    private sealed class Done {
        /** Its op ids were answered already (or some of them were). */
        class Known(val known: DeskOpIds.Known) : Done()
        /** Its private scope ended while it waited: nothing was made. */
        object Ended : Done()
        /** Checked, and made when it passed; [results] are the made ops' answers, as sent. */
        class Made(val outcome: StoreOps.Outcome, val results: List<String>) : Done()
    }

    /** Is [key]'s area still the one the batch was sent for (its private scope still open)? */
    private fun stillOpen(call: DeskCall, key: DeskOpIds.Key) = !key.private || call.scopes.isOpen(key.fp, key.epoch)

    /** Keeps made ops' answers for a resend: a private area's only while its scope is open. */
    private fun keep(call: DeskCall, key: DeskOpIds.Key, results: List<Pair<String, String>>, rev: String?) {
        if (results.isEmpty()) return
        if (key.private) ids.putWhileOpen(key, results, rev) { stillOpen(call, key) } else ids.put(key, results, rev)
    }

    /**
     * Steps 3 to 5 for one batch; what to send, sent after the device's lock is let go (the rev,
     * which may build the library, is had then too).
     */
    private fun run(call: DeskCall, batch: Batch, viewer: Store.Viewer, key: DeskOpIds.Key): () -> Boolean {
        known(call, ids.known(key, batch.opIds))?.let { return it }
        // The media ids, from this device's map for the area, off the main thread (the map is built here).
        val refs = HashMap<String, VideoRef?>()
        val resolve: (String) -> VideoRef? = { mid ->
            refs.getOrPut(mid) { call.video(mid)?.takeIf { it.private == batch.private }?.ref }
        }
        // Which of a playlist's videos the device can see now: one left out of its library stays in it.
        val seenOf: (String) -> Set<String> = { pid -> seen(Store.playlist(pid), viewer) { resolve(call.midOf(it)) != null } }
        val ops = batch.ops.map { opOf(it, resolve, seenOf) }
        val done = onMain {
            // Every batch is made here, one at a time: one sent again while an earlier copy was
            // still being made (and answered busy) is answered from what that copy made.
            when (val k = ids.known(key, batch.opIds)) {
                DeskOpIds.Known.None -> {}
                else -> return@onMain Done.Known(k)
            }
            // The scope ended while the batch waited: its private work stops (docs/DESK.md §8.7).
            if (!stillOpen(call, key)) return@onMain Done.Ended
            val outcome = Store.applyOps(viewer, ops)
            val made = when (outcome) {
                is StoreOps.Outcome.Applied -> outcome.results
                is StoreOps.Outcome.Broken -> outcome.made
                else -> emptyList()
            }
            val results = made.map { r ->
                JSONObject().put("id", r.id).apply {
                    r.clipId?.let { put("clipId", it) }
                    r.playlistId?.let { put("playlistId", it) }
                }.toString()
            }
            // Kept here, not on the desk thread: one given up as busy while it was being made is replayed when sent again.
            keep(call, key, batch.opIds.zip(results), null)
            Done.Made(outcome, results)
        } ?: return { call.error(503, "busy", listOf("Retry-After" to "1")) }
        return when (done) {
            is Done.Known -> known(call, done.known) ?: { call.error(503, "busy", listOf("Retry-After" to "1")) }
            Done.Ended -> ({ call.notFound() })
            is Done.Made -> when (val outcome = done.outcome) {
                is StoreOps.Outcome.Failed -> {
                    val o = JSONObject().put("error", err("op_failed")).put("failed", outcome.index).put("opCode", outcome.code)
                    ({ call.json(422, o) })
                }
                is StoreOps.Outcome.Conflict -> {
                    val o = JSONObject().put("error", err("conflict")).put("conflicts", JSONArray(outcome.ids))
                    ({ call.json(409, o) })
                }
                // Some were made: they are kept, so the same batch sent again is a 400 (some ids
                // known), and the device reads the library again instead of making them twice.
                is StoreOps.Outcome.Broken -> ({ call.json(500, JSONObject().put("error", JSONObject().put("code", "internal").put("message", INTERNAL))) })
                is StoreOps.Outcome.Applied -> ({
                    // Only while the area is still the one it was made in: a scope that ended has no rev to give.
                    val rev = if (stillOpen(call, key)) env.rev(call.device, viewer) else null
                    if (rev != null) keep(call, key, batch.opIds.zip(done.results), rev)
                    call.send(200, answer(rev, done.results), JSON)
                })
            }
        }
    }

    /** The answer to a batch whose op ids were all ([DeskOpIds.Known.All]) or some answered already; null for none. */
    private fun known(call: DeskCall, known: DeskOpIds.Known): (() -> Boolean)? = when (known) {
        is DeskOpIds.Known.All -> {
            val body = answer(known.rev, known.entries.map { it.result })
            ({ call.send(200, body, JSON) })
        }
        DeskOpIds.Known.Some -> ({ call.error(400, "bad_request") })
        DeskOpIds.Known.None -> null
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
     * didn't start in time (it then never runs: it looks first), when it started but took longer
     * than [runningWaitMs] (what it makes is kept by [work] itself, for a resend), or when it threw
     * (an op's setters never throw out of [Store.applyOps]: that is [StoreOps.Outcome.Broken], so
     * a throw here made nothing).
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
            if (!done.await(runningWaitMs, TimeUnit.MILLISECONDS)) return null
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
    private fun opOf(m: Map<String, Any?>, resolve: (String) -> VideoRef?, seenOf: (String) -> Set<String>): StoreOps.Op {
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
                        seen = if (mids != null) seenOf(pid) else null,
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
        const val RUNNING_WAIT_MS = 30_000L
        /** A batch some of whose ops were made before a setter failed (500). */
        private const val INTERNAL = "Not all made"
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
         * Where a made batch's new rev comes from: the desk server's own cached build of the
         * library (the one `GET /v1/library` answers from), set by the server while it runs.
         * Without it the answer leaves `rev` out, and the device fetches the library as it would
         * after any change (revalidating with its ETag).
         */
        @Volatile var revs: Revs? = null

        /**
         * Which of [p]'s videos a device sees now ([visible]), looked up only for a playlist in
         * [viewer]'s area: under the decoy, or for a playlist of the other area, nothing is looked
         * up at all, so the time a batch takes says nothing of a hidden playlist's size.
         */
        internal fun seen(p: Playlist?, viewer: Store.Viewer, visible: (VideoRef) -> Boolean): Set<String> {
            if (p == null || (viewer.private && viewer.decoy) || Store.isPrivatePlaylist(p) != viewer.private) return emptySet()
            return p.videos.filter(visible).mapTo(HashSet()) { it.key }
        }
    }
}
