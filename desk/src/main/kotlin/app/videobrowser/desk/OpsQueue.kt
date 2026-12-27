package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.desk.DeskMath
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * ✍ The ops VB Desk sends to `POST /v1/ops` (ROADMAP-5 §1.2), made the way the phone reads them:
 * field shapes are `Store.Codec`'s, times are ms of the video, and every op has a fresh id
 * (16 random bytes, b64u, 22 characters). A change or a delete carries `expect`: what the client
 * last read of **its own target**, so the phone playing a video or another device editing another
 * clip never blocks it.
 *
 * A clip added here and not yet acknowledged has no id on the phone yet: ops on it name it
 * [pending] (its `clip.add` op id), and [OpsQueue] puts the phone's id in once the add is back.
 */
object Ops {
    const val MAX_TAGS = 8
    const val MAX_NAME = 200
    /** A private folder's name (the phone's `Store.MAX_FOLDER`). */
    const val MAX_FOLDER = 80
    /** The phone's feature (docs/DESK.md §8.15, VB Player 4.27.0): looks, places, the wall, folders and the order of playlists. */
    const val OPS2 = "ops2"
    private val random = SecureRandom()

    fun newId(): String = ByteArray(16).also(random::nextBytes).let(DeskMath::b64u)

    /** The id a not-yet-acknowledged clip goes by: its `clip.add` op's id, marked. */
    fun pending(addOpId: String): String = PENDING + addOpId
    fun isPending(clipId: String): Boolean = clipId.startsWith(PENDING)
    private const val PENDING = "@"

    fun clipAdd(mid: String, c: Clip): JsonObject = op(
        "clip.add", "mid" to mid, "start" to c.start, "end" to c.end, "repeat" to c.repeat, "rating" to c.rating,
        "name" to c.name, "tags" to c.tags, "zoom" to zoom(c.zoom), "on" to c.on,
    )

    /** `clip.set` from [before] (as last read) to [after]; null when nothing differs. */
    fun clipSet(mid: String, clipId: String, before: Clip, after: Clip): JsonObject? {
        val changed = changedFields(before, after)
        if (changed.isEmpty()) return null
        val fields = changed.map { it to clipField(after, it) }.toTypedArray()
        return op("clip.set", "mid" to mid, "clipId" to clipId, "expect" to expect(before, changed), *fields)
    }

    fun clipDelete(mid: String, clipId: String, last: Clip): JsonObject =
        op("clip.delete", "mid" to mid, "clipId" to clipId, "expect" to expect(last, emptyList()))

    fun markAdd(mid: String, atMs: Long): JsonObject = op("mark.add", "mid" to mid, "atMs" to atMs)
    fun markDelete(mid: String, atMs: Long): JsonObject = op("mark.delete", "mid" to mid, "atMs" to atMs)
    fun removalAdd(mid: String, first: Long, last: Long): JsonObject = op("removal.add", "mid" to mid, "first" to first, "last" to last)
    fun removalDelete(mid: String, first: Long, last: Long): JsonObject = op("removal.delete", "mid" to mid, "first" to first, "last" to last)

    /** [look] and [pos] (where watching stopped) need the phone's [OPS2]. */
    fun videoSet(mid: String, fav: Boolean? = null, tags: List<String>? = null, look: Look? = null, pos: Long? = null): JsonObject {
        val f = listOfNotNull(
            fav?.let { "fav" to it }, tags?.let { "tags" to it },
            look?.let { "look" to J.obj("shape" to it.shape, "turn" to it.turn, "mirror" to it.mirror) }, pos?.let { "pos" to it },
        )
        require(f.isNotEmpty())
        return op("video.set", "mid" to mid, *f.toTypedArray())
    }

    /** Only where a video was left: noted by itself, so nothing is said when it can't be. */
    internal fun isPlace(o: JsonObject): Boolean = o.str("op") == "video.set" && "pos" in o && "fav" !in o && "tags" !in o && "look" !in o

    /* ---------- 📁 the private area's folders (the phone's [OPS2]) ---------- */

    /** Files private videos in [folder], made when there's none by that name ("": out of any folder). */
    fun folderPut(mids: List<String>, folder: String): JsonObject = op("folder.put", "mids" to mids, "folder" to folder)
    fun folderRename(folder: String, name: String): JsonObject = op("folder.rename", "folder" to folder, "name" to name)
    fun folderDelete(folder: String): JsonObject = op("folder.delete", "folder" to folder)

    fun playlistAdd(name: String, mids: List<String>): JsonObject {
        require(mids.isNotEmpty()) { "A playlist starts with at least one video" }
        return op("playlist.add", "name" to name, "mids" to mids)
    }

    fun playlistSet(p: DeskPlaylist, name: String? = null, mids: List<String>? = null): JsonObject? {
        val f = listOfNotNull(name?.takeIf { it != p.name }?.let { "name" to it }, mids?.takeIf { it != p.mids }?.let { "mids" to it })
        if (f.isEmpty()) return null
        return op("playlist.set", "playlistId" to p.id, "expect" to J.obj("updated" to p.updated), *f.toTypedArray())
    }

    fun playlistDelete(p: DeskPlaylist): JsonObject = op("playlist.delete", "playlistId" to p.id, "expect" to J.obj("updated" to p.updated))

    /** The clip fields `clip.set` can change, in the order they go on the wire. */
    val CLIP_FIELDS = listOf("start", "end", "repeat", "rating", "name", "tags", "zoom", "on", "offWall")

    fun changedFields(a: Clip, b: Clip): List<String> = CLIP_FIELDS.filter { clipField(a, it) != clipField(b, it) }

    fun clipField(c: Clip, f: String): JsonElement = when (f) {
        "start" -> JsonPrimitive(c.start)
        "end" -> JsonPrimitive(c.end)
        "repeat" -> JsonPrimitive(c.repeat)
        "rating" -> JsonPrimitive(c.rating)
        "name" -> JsonPrimitive(c.name)
        "tags" -> JsonArray(c.tags.map(::JsonPrimitive))
        "zoom" -> zoom(c.zoom)
        "on" -> JsonPrimitive(c.on)
        "offWall" -> JsonPrimitive(c.offWall)
        else -> error("Not a clip field")
    }

    /** The clip's start and end, plus [changed]'s values in [c]. */
    fun expect(c: Clip, changed: List<String>): JsonObject {
        val keys = (listOf("start", "end") + changed).distinct()
        return JsonObject(keys.associateWith { clipField(c, it) })
    }

    private fun zoom(z: Zoom?): JsonElement = z?.let { J.obj("s" to it.s, "x" to it.x, "y" to it.y) } ?: JsonNull

    private fun op(name: String, vararg fields: Pair<String, Any?>): JsonObject = J.obj("id" to newId(), "op" to name, *fields)
}

/**
 * 📤 The ops not yet acknowledged by the phone, for one area (ROADMAP-5 §1.2, §4.3, §4.6):
 *
 * - Sent after [quietMs] without a new op, or at once at [batchAt] queued ops; at most
 *   [MAX_OPS] ops and about [MAX_BODY] bytes a batch.
 * - **An I/O error, `503` or `429`:** the very same batch (same op ids) goes again later, so the
 *   phone's replay check answers it safely if it had been applied.
 * - **`409`:** the area's library is fetched, and each conflicting op is made again against its
 *   target as it is now (new id, new `expect`), or dropped when the target is gone ("1 change
 *   couldn't be made: the clip was deleted on the phone"). The others keep their ids. The phone
 *   checks a clip op's `expect` against the clip as the ops before it in the batch left it, so the
 *   batch is made again in order, each op against what the ones before it did. An op made again
 *   [MAX_REBASES] times is dropped ("it kept changing on the phone"), and a 409 after a 409 waits
 *   as a failure does, so a phone that keeps refusing is never asked in a tight loop.
 * - **`422`:** the change the phone names is dropped (with the batch's others to that video, when
 *   the video is gone), [onStale] asks for the library again, and the rest go again.
 * - **`400`** (or a `422` that names none): the whole batch is dropped, and the library read again.
 * - **`404` on the private area:** the scope has ended: everything is [wipe]d, silently.
 *
 * The public queue is kept on disk in [disk] (sealed, deleted when empty), so a crash loses
 * nothing. The private one lives only here, and goes with [wipe] on every lock; on a lock the
 * owner starts, [drainThenWipe] sends what is queued first, for at most 2 s.
 *
 * Every method may be called from any thread; [pump] does the network work and blocks.
 */
class OpsQueue(
    val area: String,
    /** Sends a `/v1/ops` body, with a timeout in ms. */
    private val send: (body: ByteArray, timeoutMs: Long) -> PhoneClient.Answer,
    /** The area's library as the phone has it now (for a 409); null when it can't be read. */
    private val fetch: () -> DeskLibrary?,
    private val disk: PendingOps? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val quietMs: Long = QUIET_MS,
    private val batchAt: Int = BATCH_AT,
) {
    init { require(area == DeskLibrary.PUBLIC || area == DeskLibrary.PRIVATE); require(disk == null || area == DeskLibrary.PUBLIC) }

    /** What a [pump] did. */
    enum class Sent { NOTHING, ACKED, CONFLICT_REBASED, DROPPED, RETRY_LATER, WIPED }

    private val lock = Object()
    /** Held while a batch is out (one at a time); [drainThenWipe] waits for it only until its deadline. */
    private val sending = ReentrantLock()
    private val ops = ArrayList<JsonObject>()
    /** The first [inflight] ops are the batch the phone was last sent and hasn't acknowledged. */
    private var inflight = 0
    /** A pending clip's id ([Ops.pending]) → the phone's id, once its add was acknowledged. */
    private val resolved = LinkedHashMap<String, String>()
    private var lastAdd = 0L
    private var retryAt = 0L
    private var failures = 0
    /** 409s in a row (reset by a 200): from the second on, the next batch waits as after a failure. */
    private var conflictsInRow = 0
    /** An op made again after a 409 (its new id) → how many times it has been made again. */
    private val rebased = HashMap<String, Int>()
    /** Moves on every [wipe], so an answer to a batch sent before it is ignored. */
    private var generation = 0
    /** The rev the phone gave in its last 200, for the caller's cache. */
    @Volatile var rev: String = ""; private set

    /** Called (on the sending thread) with a sentence to show, e.g. when an op couldn't be made. */
    @Volatile var onNotice: (String) -> Unit = {}
    /** Called after any change in what is waiting. */
    @Volatile var onChange: () -> Unit = {}
    /** The phone refused a batch as a whole: its library should be read again. */
    @Volatile var onStale: () -> Unit = {}
    /** A batch was acknowledged: each op id with its result (`clipId`, `playlistId`). */
    @Volatile var onResults: (List<JsonObject>) -> Unit = {}

    init {
        disk?.load()?.let { saved ->
            ops += saved.ops
            inflight = saved.inflight.coerceIn(0, ops.size)
            resolved += saved.resolved
        }
    }

    /** How many ops wait for the phone ("⏳ 3 changes waiting for the phone"); 0: "✓ Saved to phone". */
    val waiting: Int get() = synchronized(lock) { ops.size }

    /** The phone's id for [clipId] (itself when it isn't pending, null while the add isn't back). */
    fun clipIdFor(clipId: String): String? = synchronized(lock) { if (Ops.isPending(clipId)) resolved[clipId] else clipId }

    fun add(op: JsonObject) = addAll(listOf(op))

    fun addAll(list: List<JsonObject>) {
        if (list.isEmpty()) return
        synchronized(lock) {
            for (o in list) require(o.str("id").length == 22 && o.str("op").isNotEmpty()) { "Not an op" }
            ops += list.map(::resolve)
            lastAdd = now()
            save()
        }
        onChange()
    }

    /** True when a batch should go now. */
    fun due(): Boolean = synchronized(lock) {
        val t = now()
        ops.isNotEmpty() && t >= retryAt && (inflight > 0 || ops.size >= batchAt || t - lastAdd >= quietMs)
    }

    /** How long until [due] may turn true (for the caller's loop), at most [max] ms. */
    fun waitMs(max: Long = 1_000): Long = synchronized(lock) {
        if (ops.isEmpty()) return max
        val t = now()
        val at = maxOf(retryAt, if (inflight > 0 || ops.size >= batchAt) t else lastAdd + quietMs)
        (at - t).coerceIn(0, max)
    }

    /** Sends a batch when one is [due] (or at once with [force]); blocks for the answer. */
    fun pump(force: Boolean = false, timeoutMs: Long = 15_000): Sent = sending.withLock { pumpHeld(force, timeoutMs) }

    /** Sends what waits now, in as many batches as it takes, unless the phone can't take it; blocks. */
    fun sendAll(timeoutMs: Long = 10_000) {
        repeat(MAX_ROUNDS) { if (waiting == 0 || pump(force = true, timeoutMs) in setOf(Sent.NOTHING, Sent.RETRY_LATER, Sent.WIPED)) return }
    }

    /** [pump]'s work, with [sending] held. */
    private fun pumpHeld(force: Boolean, timeoutMs: Long): Sent {
        if (!force && !due()) return Sent.NOTHING
        val (gen, batch) = synchronized(lock) {
            if (ops.isEmpty()) return Sent.NOTHING
            if (inflight == 0) inflight = batchSize()
            if (inflight == 0) return Sent.NOTHING
            save()
            generation to ops.subList(0, inflight).toList()
        }
        val body = J.obj("v" to 1, "area" to area, "ops" to JsonArray(batch)).toString().toByteArray(Charsets.UTF_8)
        val answer = try { send(body, timeoutMs) } catch (e: IOException) { null } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); null
        }
        return handle(gen, batch, answer)
    }

    private fun handle(gen: Int, batch: List<JsonObject>, a: PhoneClient.Answer?): Sent {
        if (a == null || a.status == 503 || a.status == 429 || a.status >= 500 || a.status == 401) return later(gen)
        when (a.status) {
            200 -> {
                val results = J.parse(a.text)?.arr("results")?.mapNotNull { it as? JsonObject }.orEmpty()
                synchronized(lock) {
                    if (gen != generation) return Sent.WIPED
                    for (r in results) {
                        val sent = batch.firstOrNull { it.str("id") == r.str("id") } ?: continue
                        if (sent.str("op") == "clip.add" && r.str("clipId").isNotEmpty()) resolved[Ops.pending(sent.str("id"))] = r.str("clipId")
                    }
                    J.parse(a.text)?.str("rev")?.takeIf { it.isNotEmpty() }?.let { rev = it }
                    repeat(inflight) { rebased.remove(ops.removeAt(0).str("id")) }
                    inflight = 0
                    conflictsInRow = 0
                    for (i in ops.indices) ops[i] = resolve(ops[i])
                    // Kept for [clipIdFor] a while; the oldest go first.
                    while (resolved.size > MAX_RESOLVED) resolved.remove(resolved.keys.first())
                    ok()
                    save()
                }
                onResults(results)
                onChange()
                return Sent.ACKED
            }
            409 -> {
                val conflicts = J.parse(a.text)?.strings("conflicts")?.toSet().orEmpty()
                val lib = runCatching { fetch() }.getOrNull() ?: return later(gen)
                val dropped = ArrayList<String>()
                synchronized(lock) {
                    if (gen != generation) return Sent.WIPED
                    val head = rebaseBatch(ops.subList(0, inflight).toList(), conflicts, lib, dropped)
                    repeat(inflight) { ops.removeAt(0) }
                    ops.addAll(0, head)
                    inflight = 0
                    conflicted()
                    save()
                }
                notice(dropped)
                onChange()
                return Sent.CONFLICT_REBASED
            }
            404 -> {
                if (area != DeskLibrary.PRIVATE) return later(gen)
                // Checked and wiped under one lock: a 404 to a batch from a scope that has already
                // ended (and been wiped) must not wipe what a new scope has queued since.
                synchronized(lock) {
                    if (gen != generation) return Sent.WIPED
                    clear()
                }
                onChange()
                return Sent.WIPED
            }
            else -> {
                // 400, 413, 422: this batch can never be made as it is.
                val bad = refused(batch, a)
                synchronized(lock) {
                    if (gen != generation) return Sent.WIPED
                    val head = List(inflight) { ops.removeAt(0) }
                    ops.addAll(0, head.filter { it.str("id") !in bad })
                    for (id in bad) rebased.remove(id)
                    inflight = 0
                    conflictsInRow = 0
                    ok()
                    save()
                }
                val n = batch.count { it.str("id") in bad && !Ops.isPlace(it) }
                if (n > 0) onNotice(if (n == 1) "1 change couldn't be made on the phone" else "$n changes couldn't be made on the phone")
                onStale()
                onChange()
                return Sent.DROPPED
            }
        }
    }

    /** The ids of [batch]'s ops that can't be made, by the phone's answer [a]: the one it names, or all of them. */
    private fun refused(batch: List<JsonObject>, a: PhoneClient.Answer): Set<String> {
        val o = if (a.status == 422) J.parse(a.text) else null
        val bad = o?.let { batch.getOrNull(it.int("failed", -1)) } ?: return batch.mapTo(HashSet()) { it.str("id") }
        val mid = bad.str("mid")
        // The video is gone: every change to it goes, at once.
        return if (mid.isNotEmpty() && o.str("opCode") == "not_found") batch.filter { it.str("mid") == mid }.mapTo(HashSet()) { it.str("id") }
        else setOf(bad.str("id"))
    }

    private fun later(gen: Int): Sent = synchronized(lock) {
        if (gen != generation) return Sent.WIPED
        failures++
        retryAt = now() + (RETRY_MS shl (failures - 1).coerceAtMost(4)).coerceAtMost(MAX_RETRY_MS)
        Sent.RETRY_LATER
    }

    private fun ok() { failures = 0; retryAt = 0 }

    /** A 409 was handled: the first goes again at once, each one after it waits like a failure. */
    private fun conflicted() {
        conflictsInRow++
        if (conflictsInRow <= 1) { failures = 0; retryAt = 0; return }
        failures++
        retryAt = now() + (RETRY_MS shl (failures - 1).coerceAtMost(4)).coerceAtMost(MAX_RETRY_MS)
    }

    /**
     * [batch] made again against [lib] after a 409, in order, as the phone checks it: each clip
     * the batch touches is followed in a working copy that every op of the batch changes in turn
     * (a delete takes it out), and a conflicting op's new `expect` is read from that copy, so the
     * second of two changes to one clip expects what the first one left. The ops that didn't
     * conflict keep their ids. Ops that can't be made again are left out, with why in [dropped].
     */
    private fun rebaseBatch(batch: List<JsonObject>, conflicts: Set<String>, lib: DeskLibrary, dropped: MutableList<String>): List<JsonObject> {
        // mid + clipId → the clip's fields as the batch has left it so far; null once deleted.
        val work = HashMap<String, MutableMap<String, JsonElement>?>()
        val head = ArrayList<JsonObject>()
        for (o in batch) {
            val kind = o.str("op")
            val clipOp = kind == "clip.set" || kind == "clip.delete"
            val key = o.str("mid") + "/" + o.str("clipId")
            val goneHere = clipOp && work.containsKey(key) && work[key] == null
            val cur: MutableMap<String, JsonElement>? = if (!clipOp) null else if (work.containsKey(key)) work[key] else
                lib.byMid[o.str("mid")]?.clip(o.str("clipId"))?.let { c -> Ops.CLIP_FIELDS.associateWithTo(LinkedHashMap()) { Ops.clipField(c, it) } }
            val id = o.str("id")
            if (id in conflicts) {
                val rounds = rebased.remove(id) ?: 0
                val (again, why) = when {
                    rounds >= MAX_REBASES -> null to "it kept changing on the phone"
                    // An earlier op of this batch deleted the clip: nothing is left to change.
                    goneHere -> null to null
                    else -> rebase(o, lib, cur)
                }
                if (again != null) { head += again; rebased[again.str("id")] = rounds + 1 } else if (why != null) dropped += why
                if (again == null) continue
            } else head += o
            // What this op leaves for the ops after it.
            if (clipOp && cur != null) {
                if (kind == "clip.delete") work[key] = null
                else work[key] = cur.also { m -> for (f in Ops.CLIP_FIELDS) o[f]?.let { m[f] = if (f == "name") JsonPrimitive(o.str("name").trim()) else it } }
            }
        }
        return head
    }

    /**
     * Makes [o] again against [lib]: a new id and `expect` from its target as it is now ([clip]:
     * the clip's fields as the ops before it in the batch left them); or null (with why, or no
     * reason when the op's intent already holds, as a delete of what's gone).
     */
    private fun rebase(o: JsonObject, lib: DeskLibrary, clip: Map<String, JsonElement>?): Pair<JsonObject?, String?> {
        val kind = o.str("op")
        if (kind.startsWith("playlist.")) {
            val p = lib.playlistById[o.str("playlistId")]
                ?: return null to (if (kind == "playlist.delete") null else "the playlist was deleted on the phone")
            return again(o, J.obj("updated" to p.updated)) to null
        }
        if (kind.startsWith("folder.")) return again(o, null) to null
        lib.byMid[o.str("mid")] ?: return null to "the video is no longer on the phone"
        if (kind != "clip.set" && kind != "clip.delete") return again(o, null) to null
        val c = clip ?: return null to (if (kind == "clip.delete") null else "the clip was deleted on the phone")
        val changed = Ops.CLIP_FIELDS.filter { it in o }
        val keys = (listOf("start", "end") + changed).distinct()
        return again(o, JsonObject(keys.associateWith { c.getValue(it) })) to null
    }

    private fun again(o: JsonObject, expect: JsonObject?): JsonObject {
        val m = LinkedHashMap(o)
        m["id"] = JsonPrimitive(Ops.newId())
        if (expect != null) m["expect"] = expect
        return JsonObject(m)
    }

    private fun notice(reasons: List<String>) {
        for ((why, n) in reasons.groupingBy { it }.eachCount()) {
            onNotice(if (n == 1) "1 change couldn't be made: $why" else "$n changes couldn't be made: $why")
        }
    }

    /** The ops from the head that may go together now. */
    private fun batchSize(): Int {
        var size = 64
        var n = 0
        for (o in ops) {
            if (n >= MAX_OPS) break
            val clipId = o.str("clipId")
            // A pending clip whose add isn't acknowledged waits for the next batch.
            if (Ops.isPending(clipId) && clipId !in resolved) {
                if (n == 0 && ops.none { it.str("op") == "clip.add" && Ops.pending(it.str("id")) == clipId }) {
                    // Its add is gone (dropped): nothing can ever name that clip; drop it too.
                    ops.remove(o); return batchSize()
                }
                break
            }
            val len = o.toString().length + 1
            if (n > 0 && size + len > MAX_BODY) break
            size += len
            n++
        }
        return n
    }

    /** [o] with a pending clip id replaced by the phone's, once known. */
    private fun resolve(o: JsonObject): JsonObject {
        val c = o.str("clipId")
        val real = if (Ops.isPending(c)) resolved[c] else null
        return if (real == null) o else JsonObject(LinkedHashMap(o).also { it["clipId"] = JsonPrimitive(real) })
    }

    /** Drops everything, silently (every lock of the private area, a phone forgotten). */
    fun wipe() {
        synchronized(lock) { clear() }
        onChange()
    }

    /** [wipe]'s work, with [lock] held. */
    private fun clear() {
        generation++
        ops.clear(); inflight = 0; resolved.clear(); rebased.clear(); conflictsInRow = 0; ok()
        save()
    }

    /**
     * A lock the owner started (ROADMAP-5 §4.5): send what is queued for at most [timeoutMs],
     * then [wipe] whatever is left.
     */
    fun drainThenWipe(timeoutMs: Long = 2_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        fun left() = (end - System.nanoTime()) / 1_000_000
        try {
            while (waiting > 0) {
                val wait = left()
                if (wait <= 0) break
                // A batch already out (up to 15 s) is waited for only until the deadline.
                val got = try { sending.tryLock(wait, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt(); false
                }
                if (!got) break
                val r = try {
                    // Worked out again: the wait for the lock used some of it.
                    val now = left()
                    if (now <= 0) break
                    synchronized(lock) { retryAt = 0 }
                    pumpHeld(force = true, timeoutMs = now)
                } finally { sending.unlock() }
                if (r == Sent.RETRY_LATER || r == Sent.NOTHING || r == Sent.WIPED) break
            }
        } finally { wipe() }
    }

    private fun save() {
        val d = disk ?: return
        runCatching { d.save(PendingOps.Saved(ops.toList(), inflight, resolved.toMap())) }
    }

    /** Sends batches as they come due, on [io], until [scope] ends. */
    fun launchIn(scope: CoroutineScope, io: CoroutineDispatcher): Job = scope.launch {
        while (isActive) {
            withContext(io) { pump() }
            delay(waitMs().coerceAtLeast(20))
        }
    }

    companion object {
        const val QUIET_MS = 250L
        const val BATCH_AT = 20
        const val MAX_OPS = 500
        /** Under the phone's 256 KiB cap, with room for the envelope. */
        const val MAX_BODY = 200 * 1024
        const val RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
        const val MAX_RESOLVED = 2_000
        /** The most batches [sendAll] sends. */
        private const val MAX_ROUNDS = 5
        /** How many times one change is made again after a 409 before it is dropped. */
        const val MAX_REBASES = 3

        /** A queue that talks to [client] for [area]; [disk] only for the public one. */
        fun forPhone(client: PhoneClient, area: String, disk: PendingOps? = null): OpsQueue = OpsQueue(
            area,
            send = { body, timeout -> client.call("POST", "/v1/ops", body, timeoutMs = timeout) },
            fetch = {
                if (area == DeskLibrary.PUBLIC) (client.library(null) as? PhoneClient.LibraryAnswer.Changed)?.library
                else (client.privateLibrary(null) as? PhoneClient.PrivateAnswer.Changed)?.library
            },
            disk = disk,
        )
    }
}

/**
 * 💾 The public ops queue on disk: `pending-ops.json`, sealed like the paired phones (DPAPI on
 * Windows: `pending-ops.json.dpapi`), for the phone [phoneFp] only. Deleted when empty. A sealer
 * that doesn't work keeps nothing on disk (the queue stays in memory) and never writes it plain.
 */
class PendingOps(private val dir: Path, private val phoneFp: String, private val sealer: Sealer = Sealer.forThisPc()) {
    class Saved(val ops: List<JsonObject>, val inflight: Int, val resolved: Map<String, String>)

    val file: Path get() = dir.resolve(FILE + sealer.suffix)

    fun load(): Saved? {
        if (sealer is Sealer.Unavailable || !Files.exists(file)) return null
        val o = runCatching { J.parse(String(sealer.open(Files.readAllBytes(file)), Charsets.UTF_8)) }.getOrNull() ?: return null
        if (o.int("v") != 1 || o.str("phone") != phoneFp) return null
        val ops = o.arr("ops").mapNotNull { it as? JsonObject }
        val resolved = o.obj("resolved")?.entries?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }?.toMap().orEmpty()
        return Saved(ops, o.long("inflight").toInt(), resolved)
    }

    fun save(s: Saved) {
        if (s.ops.isEmpty()) { delete(); return }
        if (sealer is Sealer.Unavailable) return
        val json = J.obj(
            "v" to 1, "phone" to phoneFp, "inflight" to s.inflight, "ops" to JsonArray(s.ops),
            "resolved" to JsonObject(s.resolved.mapValues { JsonPrimitive(it.value) }),
        )
        DeskFiles.writePrivate(file, sealer.seal(json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun delete() {
        for (n in setOf(FILE, FILE + Sealer.Dpapi.suffix, FILE + sealer.suffix)) runCatching { Files.deleteIfExists(dir.resolve(n)) }
    }

    companion object { const val FILE = "pending-ops.json" }
}
