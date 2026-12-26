package app.videobrowser.player.desk

import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import java.io.InputStream
import java.security.SecureRandom

/**
 * 📥 Bytes from the PC to the phone, `POST /v1/put/{reqId}` (docs/ROADMAP-5.md §1.4). The phone
 * stays the only server: when it needs bytes only the PC has (a backup to restore, a video kept
 * only on the PC, a PC render), it asks with a [fetch], which queues a `fetch` event in the
 * device's mailbox, and the PC answers by posting the bytes here.
 *
 * - A `reqId` (16 random bytes, `b64u`) is for that device only, once, for [VALID_MS] until the
 *   first body byte comes. It is checked **before any body byte is read**: unknown, run out, used,
 *   or another device's all get the same `404 not_found`, and the connection is closed unread.
 * - `X-VB-Total` is the whole file's size on the PC. The body is exactly `end - start + 1` bytes,
 *   or fewer only when the file ends sooner (then exactly at `X-VB-Total`): longer is 413, any
 *   other length 400, the connection closed either way.
 * - The body goes as a stream to the reader waiting on the [Fetch] (TCP holds the PC back while it
 *   reads). All of it taken: `204`. The reader gave up, or wasn't there any more: `409 conflict`.
 * - A PC that can't send posts no body with `X-VB-Error: missing` or `io`: `204`, and that fetch
 *   fails with that reason.
 * - A private fetch lives only while the scope it was asked under is REAL: when that scope ends
 *   its `fetch` event goes, its reader is let go, and its `reqId` gets 404. A body already on its
 *   way stops too: the reader's next read throws (or it is never handed out), and the PC gets
 *   `409 conflict`.
 *
 * Its cap is over 4 KiB (8 MiB, [TransferMath.CHUNK_REQ]) because it carries file bytes; it reads
 * them as a stream, never into one array. Nothing about a fetch is logged.
 */
class DeskUpload(
    private val events: DeskEvents,
    /** A clock that never jumps. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val random: SecureRandom = SecureRandom(),
) : DeskRoute {
    override val feature = "put"
    override val bodyCap = TransferMath.CHUNK_REQ
    override val storeOnly = true
    override fun matches(method: String, path: String) = method == "POST" && path.startsWith(PREFIX)

    /** How long a body waits for its reader to take it (shorter in tests). */
    @Volatile var takeMs: Long = BodyRelay.TAKE_MS
    /** How long a reader may stop reading before the end (shorter in tests). */
    @Volatile var stallMs: Long = BodyRelay.STALL_MS

    /**
     * One request for bytes of a file on the PC. The reader [take]s the body when it comes, reads
     * it, then says [done] (or [giveUp]). A failure says why in [failure].
     */
    class Fetch internal constructor(
        val reqId: String,
        val deviceId: String,
        internal val fp: String,
        val fileId: String,
        val start: Long,
        val end: Long,
        val store: String,
        val kind: DeskEvents.Kind,
        internal val epoch: Long,
        internal val expires: Long,
    ) {
        internal val relay = BodyRelay()
        /** The whole file's size on the PC (`X-VB-Total`), once the body has come. */
        @Volatile var total: Long = -1
            internal set
        /** How many bytes the body has. */
        @Volatile var length: Long = -1
            internal set
        /** Why it failed: `missing` or `io` (the PC said so), `bad` (a body that wasn't what was asked), `expired`, `gone` (its scope ended), `timeout`. */
        @Volatile var failure: String? = null
            internal set

        internal fun fail(why: String) { if (failure == null) failure = why; relay.giveUp() }

        /** Waits up to [ms] for the PC's body: at most `end - start + 1` bytes. Null when none came (see [failure]). */
        fun take(ms: Long): InputStream? {
            val s = relay.take(ms)
            if (s == null && failure == null) failure = "timeout"
            // Failed while the body was offered but not yet taken (its scope ended): never handed out.
            if (s != null && failure != null) { relay.giveUp(); return null }
            return s
        }

        /** All of it was read and kept. False when it came too late to count (the PC was told it failed). */
        fun done(): Boolean = relay.done()

        fun giveUp() = relay.giveUp()
    }

    private val pending = HashMap<String, Fetch>()
    /** Private fetches whose body is coming now (used, so no longer [pending]); under `pending`'s lock. */
    private val inFlight = HashSet<Fetch>()

    init {
        // A scope that ends takes its private fetches with it, those whose body is on its way too.
        events.scopeEnded += { fp ->
            val mine = { f: Fetch -> f.kind == DeskEvents.Kind.PRIVATE && f.fp == fp }
            val streaming = synchronized(pending) { inFlight.filter(mine) }
            (drop(mine) + streaming).forEach { it.fail("gone") }
        }
    }

    private fun drop(which: (Fetch) -> Boolean): List<Fetch> = synchronized(pending) {
        val gone = pending.values.filter(which)
        gone.forEach { pending.remove(it.reqId) }
        gone
    }

    private fun sweep() {
        val now = clock()
        drop { now >= it.expires }.forEach { it.fail("expired") }
    }

    /**
     * Asks [device] for bytes [start]..[end] (inclusive, at most [TransferMath.CHUNK_REQ]) of file
     * [fileId] (32 hex) in its [store] folder (`backup`, `offload` or `render`). [kind] is the
     * class of its `fetch` event: sealed for sealed data, private for a private file (only while
     * the device's scope is REAL). Null when it couldn't be queued.
     */
    fun fetch(device: DeskPairing.Device, fileId: String, start: Long, end: Long, store: String, kind: DeskEvents.Kind): Fetch? {
        require(TransferMath.validId(fileId) && start >= 0 && end >= start && end - start + 1 <= TransferMath.CHUNK_REQ && store in STORES)
        sweep()
        val reqId = DeskMath.b64u(ByteArray(16).also { random.nextBytes(it) })
        val epoch = if (kind == DeskEvents.Kind.PRIVATE) events.realEpoch(device) ?: return null else 0L
        val f = Fetch(reqId, device.id, device.fp, fileId, start, end, store, kind, epoch, clock() + VALID_MS)
        synchronized(pending) { pending[reqId] = f }
        val body = JSONObject().put("reqId", reqId).put("fileId", fileId).put("start", start).put("end", end).put("store", store)
        if (events.post(device, "fetch", body, kind, VALID_MS, key = "fetch:$reqId") < 0) {
            synchronized(pending) { pending.remove(reqId) }
            return null
        }
        return f
    }

    /**
     * Fetches [start]..[end] of [fileId] and reads it into one array (a challenge's slice, a
     * records file's piece): null when it didn't come whole within [ms].
     */
    fun pull(device: DeskPairing.Device, fileId: String, start: Long, end: Long, store: String, kind: DeskEvents.Kind, ms: Long = VALID_MS): ByteArray? {
        val f = fetch(device, fileId, start, end, store, kind) ?: return null
        val s = f.take(ms) ?: return null
        val b = runCatching { s.readBytes() }.getOrNull()
        val want = end - start + 1
        val whole = b != null && (b.size.toLong() == want || (b.size.toLong() < want && f.total == start + b.size))
        if (!whole) { f.giveUp(); return null }
        return if (f.done()) b else null
    }

    /** The fetch [reqId] names, if it's [call]'s device's, still valid, and (when private) its scope still the one it was asked under. */
    private fun valid(call: DeskCall, reqId: String): Fetch? {
        sweep()
        val f = synchronized(pending) { pending[reqId] } ?: return null
        if (f.deviceId != call.device.id || f.fp != call.device.fp) return null
        if (f.kind == DeskEvents.Kind.PRIVATE && events.realEpoch(call.device) != f.epoch) {
            drop { it === f }; f.fail("gone"); return null
        }
        return f
    }

    /** Used now: no second body for it (a private one is [inFlight] until [settled]). False when another call took it first. */
    private fun use(f: Fetch): Boolean = synchronized(pending) {
        val mine = pending.remove(f.reqId) === f
        if (mine && f.kind == DeskEvents.Kind.PRIVATE) inFlight += f
        mine
    }

    private fun settled(f: Fetch) { synchronized(pending) { inFlight.remove(f) } }

    private fun unknown(call: DeskCall): Boolean { call.closeAfter(); call.notFound(); return false }

    override fun tooLarge(call: DeskCall): Boolean {
        events.attach(call.scopes)
        val f = valid(call, call.path.removePrefix(PREFIX)) ?: return unknown(call)
        if (use(f)) { settled(f); f.fail("bad") }
        call.closeAfter()
        call.error(413, "too_large")
        return false
    }

    override fun handle(call: DeskCall): Boolean {
        events.attach(call.scopes)
        // Checked from the headers alone: nothing of the body is read for an id that isn't valid.
        val f = valid(call, call.path.removePrefix(PREFIX)) ?: return unknown(call)
        if (!use(f)) return unknown(call)
        try { return relay(call, f) } finally { settled(f) }
    }

    /** The body of [f], used now, checked and handed to its reader. */
    private fun relay(call: DeskCall, f: Fetch): Boolean {
        val n = call.contentLength
        call.header("X-VB-Error")?.let { why ->
            if (n != 0L) { f.fail("bad"); call.closeAfter(); call.error(400, "bad_request"); return false }
            f.fail(if (why.trim() == "missing") "missing" else "io")
            return call.send(204)
        }
        val total = call.header("X-VB-Total")?.trim()?.takeIf { s -> s.isNotEmpty() && s.all { it in '0'..'9' } }?.toLongOrNull()
        val want = f.end - f.start + 1
        if (n > want) { f.fail("bad"); call.closeAfter(); call.error(413, "too_large"); return false }
        val fits = total != null && n > 0 && f.start + n <= total && (n == want || f.start + n == total)
        if (!fits) { f.fail("bad"); call.closeAfter(); call.error(400, "bad_request"); return false }
        f.total = total!!
        f.length = n
        return when (call.handOff(f.relay, takeMs = takeMs, stallMs = stallMs)) {
            BodyRelay.Outcome.DONE -> call.send(204)
            BodyRelay.Outcome.GAVE_UP, BodyRelay.Outcome.GONE -> { call.error(409, "conflict"); false }
        }
    }

    /** How many fetches wait for a body now (tests). */
    internal val waiting: Int get() = synchronized(pending) { pending.size }
    /** How many private bodies are on their way now (tests). */
    internal val streaming: Int get() = synchronized(pending) { inFlight.size }

    companion object {
        const val PREFIX = "/v1/put/"
        /** A `reqId` is good this long until its body starts (and its `fetch` event lives as long). */
        const val VALID_MS = 60_000L
        val STORES = setOf("backup", "offload", "render")

        /** The phone's one, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskUpload by lazy { DeskUpload(DeskEvents.shared) }
    }
}
