package app.videobrowser.player.desk

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 📬 The mailbox, `GET /v1/events?run=<run>&after=<seq>` (docs/ROADMAP-5.md §1.3): the phone is the
 * only server, yet it often has something to ask of a PC or a TV ("back up now", "send me bytes 0
 * to 8 MiB of file X"). A device keeps one long poll open here, and gets whatever the phone queued
 * for it.
 *
 * - [run] is made once per mailbox (its queue and its numbers live as long as it does). A client
 *   sending another `run`, or none, gets every queued event and the current `run`, and starts its
 *   `after` again.
 * - `after` is the last `seq` the client handled: everything up to it is dropped. Each device has
 *   its own numbers, so a device learns nothing from another's.
 * - Answers at once when something is queued after `after`; otherwise it waits at most
 *   [waitMs] (25 s) and answers with no events. One wait per device: a second releases the first.
 * - At most [MAX_QUEUE] events per device, in memory only. Each lives for its own time; past the
 *   cap the oldest that isn't sticky goes.
 * - **Public** events name only public things. **Private** ones are queued only while that device's
 *   scope is REAL, and every one of them goes the moment that scope ends, so a device under NONE,
 *   PENDING or DECOY never sees one (and the decoy mailbox is the REAL-empty one). **Sealed** ones
 *   carry only opaque ids and ciphertext ranges ([SEALED_KEYS]), need no scope, and are never shown
 *   or logged by a client.
 * - A device is [online] while a wait of its is open, or was in the last [ONLINE_MS].
 * - Reading the mailbox never `touch`es a scope.
 *
 * Nothing about events is logged. Plain Kotlin with its own clocks, so tests drive it.
 */
class DeskEvents(
    /** A clock that never jumps: lifetimes and "online". */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Wall time, only for each event's `at`. */
    private val wall: () -> Long = System::currentTimeMillis,
    random: SecureRandom = SecureRandom(),
    private val polls: LongPolls = LongPolls(),
) : DeskRoute, DeskPerDevice {
    enum class Kind { PUBLIC, PRIVATE, SEALED }

    override val feature = "events"
    override val bodyCap = 0L
    override val storeOnly = true
    override fun matches(method: String, path: String) = method == "GET" && path == PATH

    /** This mailbox's run: 8 random bytes, `b64u`. */
    val run: String = DeskMath.b64u(ByteArray(8).also { random.nextBytes(it) })

    /** How long a wait lasts at most (shorter in tests). */
    @Volatile var waitMs: Long = DeskCall.LONG_POLL_MS

    private class Event(
        val seq: Long, val type: String, val at: Long, val body: JSONObject, val kind: Kind,
        /** On the [clock]; [Long.MAX_VALUE] for a sticky one. */
        val expires: Long, val sticky: Boolean, val key: String?,
        /** The REAL scope a private event was queued under. */
        val epoch: Long,
    ) {
        fun json(): JSONObject = JSONObject().put("seq", seq).put("type", type).put("at", at).put("body", JSONObject(body.toString()))
    }

    private class Queue(val fp: String) {
        val events = ArrayList<Event>()
        var seq = 0L
        /** When a wait of this device last ended (or started), on the [clock]. */
        var lastPoll = Long.MIN_VALUE
    }

    private val queues = HashMap<String, Queue>()

    /** Told the fingerprint of a device whose scope just ended (after its private events went): other routes drop what was bound to it. */
    val scopeEnded = CopyOnWriteArrayList<(fp: String) -> Unit>()

    @Volatile private var scopes: DeskScopes? = null
    private val onEnd: (String, Long, EndReason) -> Unit = { fp, _, _ -> dropPrivate(fp) }

    /**
     * Follows [s]'s scope ends from now on (the server's, given by every call; the service may
     * give it at start). A mailbox follows one at a time: another one means another server, and
     * every private event goes.
     */
    fun attach(s: DeskScopes) {
        val old = synchronized(this) {
            if (scopes === s) return
            scopes.also { scopes = s }
        }
        old?.listeners?.remove(onEnd)
        s.listeners += onEnd
        val fps = synchronized(this) { queues.values.map { it.fp } }
        fps.forEach { dropPrivate(it) }
    }

    /** [device]'s REAL scope epoch now, or null (not REAL, or no scopes followed yet). */
    fun realEpoch(device: DeskPairing.Device): Long? =
        scopes?.scope(device.fp, device.id)?.takeIf { it.state == ScopeState.REAL }?.epoch

    /**
     * Queues an event of [type] for [device]. Its [body] is copied. A [Kind.PRIVATE] one is queued
     * only while the device's scope is REAL; a [Kind.SEALED] one may hold only [SEALED_KEYS]. With
     * a [key], an event of the same key still queued is replaced. Gives its `seq`, or -1 when it
     * wasn't queued (private without REAL, or the queue full of sticky events).
     */
    fun post(device: DeskPairing.Device, type: String, body: JSONObject, kind: Kind,
             lifetimeMs: Long = lifetimeOf(type), sticky: Boolean = false, key: String? = null): Long {
        require(type.isNotEmpty() && lifetimeMs > 0)
        if (kind == Kind.SEALED) {
            val bad = body.keys().asSequence().filter { it !in SEALED_KEYS }.toList()
            require(bad.isEmpty()) { "a sealed event carries only opaque ids and ranges" }
        }
        val epoch = if (kind == Kind.PRIVATE) realEpoch(device) ?: return -1 else 0L
        val seq = synchronized(this) {
            val q = queues.getOrPut(device.id) { Queue(device.fp) }
            val now = clock()
            expire(q, now)
            if (key != null) q.events.removeAll { it.key == key }
            if (q.events.size >= MAX_QUEUE) {
                val i = q.events.indexOfFirst { !it.sticky }
                if (i >= 0) q.events.removeAt(i) else return -1
            }
            val e = Event(++q.seq, type, wall(), JSONObject(body.toString()), kind,
                if (sticky) Long.MAX_VALUE else now + lifetimeMs, sticky, key, epoch)
            q.events += e
            e.seq
        }
        // The scope may have ended between the check and the queueing: then it goes at once.
        if (kind == Kind.PRIVATE && realEpoch(device) != epoch) { dropPrivate(device.fp); return -1 }
        polls.wake(device.id)
        return seq
    }

    /** Takes back what [device] hasn't picked up yet and [which] matches. */
    fun cancel(deviceId: String, which: (type: String, body: JSONObject) -> Boolean) = synchronized(this) {
        queues[deviceId]?.events?.removeAll { which(it.type, it.body) }
        Unit
    }

    /** Takes back the event queued under [key], if [device] hasn't picked it up yet. */
    fun cancel(deviceId: String, key: String) = synchronized(this) { queues[deviceId]?.events?.removeAll { it.key == key }; Unit }

    /** The device was forgotten: its queue goes. */
    fun forget(deviceId: String) = synchronized(this) { queues.remove(deviceId); Unit }

    /** Every device with a queue now (the server drops the ones no longer paired). */
    override fun deviceIds(): Set<String> = synchronized(this) { queues.keys.toSet() }

    override fun forgotten(deviceId: String) = forget(deviceId)

    /** Is [deviceId] online: a wait of its open now, or one in the last [ONLINE_MS]? */
    fun online(deviceId: String): Boolean {
        if (polls.isWaiting(deviceId)) return true
        val last = synchronized(this) { queues[deviceId]?.lastPoll } ?: return false
        return last != Long.MIN_VALUE && clock() - last < ONLINE_MS
    }

    /** How many events wait for [deviceId] now (tests). */
    fun queued(deviceId: String): Int = synchronized(this) { queues[deviceId]?.let { expire(it, clock()); it.events.size } ?: 0 }

    private fun expire(q: Queue, now: Long) { q.events.removeAll { !it.sticky && now >= it.expires } }

    private fun dropPrivate(fp: String) {
        synchronized(this) { queues.values.filter { it.fp == fp }.forEach { q -> q.events.removeAll { it.kind == Kind.PRIVATE } } }
        scopeEnded.forEach { l -> runCatching { l(fp) } }
    }

    /** What's after [after] for [device] now, oldest first; private events of a scope that ended go first. */
    private fun pending(device: DeskPairing.Device, after: Long): List<Event> {
        val epoch = realEpoch(device)
        return synchronized(this) {
            val q = queues[device.id] ?: return emptyList()
            expire(q, clock())
            q.events.removeAll { it.kind == Kind.PRIVATE && it.epoch != epoch }
            q.events.filter { it.seq > after }
        }
    }

    private fun answer(call: DeskCall, list: List<Event>, after: Long): Boolean {
        val next = list.lastOrNull()?.seq ?: after
        val arr = JSONArray()
        list.forEach { arr.put(it.json()) }
        synchronized(this) { queues[call.device.id]?.lastPoll = clock() }
        return call.json(200, JSONObject().put("run", run).put("events", arr).put("next", next))
    }

    override fun handle(call: DeskCall): Boolean {
        attach(call.scopes)
        val q = call.query ?: return call.error(400, "bad_request")
        val device = call.device
        // The same run: `after` is what the client handled. Another run (or none): start again.
        val after = if (q["run"] == run) {
            q["after"]?.let { s -> s.toLongOrNull()?.takeIf { it >= 0 && s.all { c -> c in '0'..'9' } } ?: return call.error(400, "bad_request") } ?: 0L
        } else {
            0L
        }
        val seen = synchronized(this) {
            val qu = queues.getOrPut(device.id) { Queue(device.fp) }
            // A client with this run handled everything up to `after`: it goes.
            if (q["run"] == run) qu.events.removeAll { it.seq <= after }
            qu.lastPoll = clock()
            if (q["run"] == run) after else 0L
        }
        val now = pending(device, seen)
        if (now.isNotEmpty()) return answer(call, now, seen)
        val parked = polls.park(call, device.id, waitMs) { why ->
            val list = pending(device, seen)
            when {
                why == LongPolls.Release.WOKEN && list.isEmpty() -> false
                why == LongPolls.Release.WOKEN -> answer(call, list, seen)
                // A newer wait, or its time is up: nothing.
                else -> answer(call, emptyList(), seen)
            }
        }
        // Something queued while it was parking: it goes now, not in 25 s.
        if (pending(device, seen).isNotEmpty()) polls.wake(device.id)
        return parked
    }

    companion object {
        const val PATH = "/v1/events"
        /** The most events queued for one device. */
        const val MAX_QUEUE = 256
        /** An event's lifetime when its type gives none. */
        const val DEFAULT_LIFETIME_MS = 120_000L
        /** A device counts as online this long after its last wait. */
        const val ONLINE_MS = 30_000L

        /** What a sealed event's body may hold: opaque ids, ranges and the challenge's nonce. Never a mid or a name. */
        val SEALED_KEYS = setOf("reqId", "fileId", "start", "end", "store", "nonce", "ranges")

        /** Each type's lifetime (docs/ROADMAP-5.md §1.3). `backup.*` live while the window is open: its owner takes them back. */
        fun lifetimeOf(type: String): Long = when (type) {
            "fetch", "verify" -> 60_000L
            "job.update" -> 120_000L
            "embed.text" -> 10_000L
            "remote.play", "remote.ctl", "remote.stop" -> 30_000L
            "backup.due", "backup.list" -> 15L * 60_000
            else -> DEFAULT_LIFETIME_MS
        }

        /** The phone's one mailbox, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskEvents by lazy { DeskEvents() }
    }
}

/**
 * A route that keeps something in memory for each paired device (queued events, offered files,
 * open challenges). When a device is forgotten the server can no longer name it by id (the
 * pairing has gone, and its forget listener has only the fingerprint), so it asks each such route
 * which ids it keeps something for, and has every one no paired device has [forgotten].
 */
interface DeskPerDevice {
    /** The device ids this route keeps something for now. */
    fun deviceIds(): Set<String>
    /** [deviceId] is no longer paired: whatever was kept for it goes. Doing it twice is harmless. */
    fun forgotten(deviceId: String)
}
