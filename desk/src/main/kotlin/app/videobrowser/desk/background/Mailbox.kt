package app.videobrowser.desk.background

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PhoneClient
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 📬 The phone's mailbox for this PC (ROADMAP-5 §1.3): one `GET /v1/events` long poll kept open
 * while connected, and each event handed to the part of VB Desk that owns its type (backups,
 * transfers, renders, ...). The phone stays the only server; this is how it asks the PC for things.
 *
 * - `run` is the phone's server run. An answer with another run means the phone started again:
 *   every event it holds comes back, and `after` starts from there.
 * - `after` is the last `seq` handled; the phone drops what is at or below it. Both live in
 *   [progress], which [Background] keeps per phone, so a mailbox made again (away and home again,
 *   a new client) resumes where the last one got to and nothing is handed over twice.
 * - Events are handed over in `seq` order, each once per run. Each type's owner runs on that
 *   type's own lane (one thread per type, in order), never on the poll's thread, so a slow owner
 *   (an upload, hashing a segment) never keeps the next poll from going out. An owner that throws
 *   doesn't stop the mailbox (the event counts as handled).
 * - [mayPoll] is checked right before every poll, on each answer and before each owner runs:
 *   while it is false (the PC is on another network, §1.7) nothing is sent at all, and an answer
 *   that comes back after the PC left home is dropped (its events come again later).
 * - **Nothing here is ever logged or shown.** Sealed events (opaque file ids and ranges, sent with
 *   no scope) must never appear in any UI or log, in any build; owners keep to that too.
 * - Polls go on the long-wait lane and are background requests: they never keep a scope open.
 *
 * [step] is one poll; [start] runs them on a daemon thread with a growing pause after failures,
 * until [stop]. A stopped mailbox never starts again (make a new one).
 */
class Mailbox(
    /** One `GET /v1/events?run=…&after=…`; the answer as it came. */
    private val poll: (run: String, after: Long) -> PhoneClient.Answer,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** False while VB Desk may not talk to the phone (away from home): no poll goes out. */
    private val mayPoll: () -> Boolean = { true },
    /** Where this phone's mailbox got to, shared with the mailboxes made after this one. */
    val progress: Progress = Progress(),
    private val holding: () -> Held = { Held() },
) {
    /** One event, as the phone queued it. [body]'s shape belongs to [type]'s owner. */
    class Event(val seq: Long, val type: String, val at: Long, val body: JsonObject, val held: Held = Held())

    /**
     * ⏳ Since when an event is held: since its poll *began*, for an answer can lie in a sleeping laptop for days
     * before it is read. Told by two clocks, as sleep can stop the first and the owner can set the second.
     */
    class Held(private val mono: () -> Long = System::nanoTime, private val wall: () -> Long = System::currentTimeMillis) {
        private val monoAt = mono()
        private val wallAt = wall()

        /** Under [limitMs] by both clocks. Never after the wall clock went back. */
        fun fresh(limitMs: Long = STALE_MS): Boolean {
            val w = wall() - wallAt
            return mono() - monoAt <= limitMs * 1_000_000 && w in 0..limitMs
        }
    }

    /**
     * 🧭 A phone's `run` and `after`, and the owners' lanes, kept across mailboxes. Only the
     * newest mailbox made with it may move it on: one that was stopped and is still finishing a
     * poll hands nothing over.
     */
    class Progress {
        @Volatile var run: String = ""; private set
        @Volatile var after: Long = 0; private set
        @Volatile private var holder: Mailbox? = null
        private val lanes = HashMap<String, ExecutorService>()
        private var closed = false

        @Synchronized internal fun hold(m: Mailbox) { holder = m }
        @Synchronized internal fun holds(m: Mailbox): Boolean = holder === m

        /** The phone answered [m] with [newRun]: another run starts from 0. False when [m] no longer holds this. */
        @Synchronized internal fun answered(m: Mailbox, newRun: String): Boolean {
            if (holder !== m) return false
            if (newRun != run) { run = newRun; after = 0 }
            return true
        }

        /** [m] takes [seq] of [forRun]: true once, in order, for the mailbox that holds this. */
        @Synchronized internal fun claim(m: Mailbox, forRun: String, seq: Long): Boolean {
            if (holder !== m || forRun != run || seq <= after) return false
            after = seq
            return true
        }

        @Synchronized internal fun skipTo(m: Mailbox, forRun: String, next: Long) {
            if (holder === m && forRun == run && next > after) after = next
        }

        /** [type]'s lane (one daemon thread, in order); null once [close]d. */
        @Synchronized internal fun lane(type: String): ExecutorService? {
            if (closed) return null
            return lanes.getOrPut(type) { Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-mailbox-lane").apply { isDaemon = true } } }
        }

        /** Waits until every owner has finished what it was handed (at most [timeoutMs]). */
        fun settle(timeoutMs: Long = 5_000): Boolean {
            val end = System.nanoTime() + timeoutMs * 1_000_000
            val list = synchronized(this) { lanes.values.toList() }
            for (l in list) {
                val f = runCatching { l.submit {} }.getOrNull() ?: continue
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0 || runCatching { f.get(left, TimeUnit.MILLISECONDS) }.isFailure) return false
            }
            return true
        }

        /** The phone is forgotten: its lanes stop, and nothing more is handed over. */
        @Synchronized fun close() {
            closed = true
            holder = null
            for (l in lanes.values) l.shutdownNow()
            lanes.clear()
        }
    }

    init { progress.hold(this) }

    private val owners = ConcurrentHashMap<String, (Event) -> Unit>()
    val run: String get() = progress.run
    val after: Long get() = progress.after
    @Volatile private var thread: Thread? = null
    @Volatile private var stopping = false
    @Volatile private var stopped = false
    /** How many polls in a row failed (0 while the phone answers). */
    @Volatile var failures = 0; private set
    /** The phone doesn't serve the mailbox (an older VB Player): polls stop for a long while. */
    @Volatile var unsupported = false; private set
    /** The last [step] sent nothing because [mayPoll] said no. */
    @Volatile var held = false; private set
    /** Told after every poll: true when the phone answered. */
    @Volatile var onPoll: (Boolean) -> Unit = {}

    /** [owner] gets every event of [type] from now on (one owner per type). */
    fun own(type: String, owner: (Event) -> Unit) { owners[type] = owner }
    fun disown(type: String) { owners.remove(type) }

    /**
     * One poll and the hand-over of what came. True when the phone answered 200. A 404 means the
     * phone doesn't serve `/v1/events` ([unsupported]). While [mayPoll] is false nothing is sent
     * ([held]) and the answer is false.
     */
    fun step(): Boolean {
        if (!progress.holds(this)) return false
        if (!mayPoll()) { held = true; return false }
        held = false
        val askedRun = progress.run
        val since = holding()
        val a = try { poll(askedRun, progress.after) } catch (e: IOException) { failures++; onPoll(false); return false }
        if (stopping) return false
        if (a.status == 404) { unsupported = true; failures++; onPoll(false); return false }
        if (a.status != 200) { failures++; onPoll(false); return false }
        val o = J.parse(a.text)
        if (o == null) { failures++; onPoll(false); return false }
        unsupported = false
        failures = 0
        // An answer that comes back after the PC left home (a poll sent just before the switch) is
        // dropped: nothing is handed over, and the network isn't recorded as home from it.
        if (!mayPoll()) { held = true; return false }
        val newRun = o.str("run")
        if (!progress.answered(this, newRun)) return false
        val events = o.arr("events").mapNotNull { e ->
            (e as? JsonObject)?.let { Event(it.long("seq"), it.str("type"), it.long("at"), it.obj("body") ?: JsonObject(emptyMap()), since) }
        }.sortedBy { it.seq }
        for (e in events) {
            if (stopping) break
            if (!progress.claim(this, newRun, e.seq)) continue
            val owner = owners[e.type] ?: continue
            progress.lane(e.type)?.let { lane ->
                runCatching { lane.execute { handOver(owner, e) } }
            }
        }
        if (events.isEmpty()) progress.skipTo(this, newRun, o.long("next", 0))
        onPoll(true)
        return true
    }

    /** On [e]'s lane: waits while VB Desk may not talk to the phone, then runs its owner. */
    private fun handOver(owner: (Event) -> Unit, e: Event) {
        try {
            while (!mayPoll()) sleep(GATE_MS)
        } catch (_: InterruptedException) { return }
        runCatching { owner(e) }
    }

    /** Keeps polling on a daemon thread until [stop]. Does nothing when already running or once stopped. */
    @Synchronized fun start() {
        if (stopped || thread?.isAlive == true) return
        stopping = false
        thread = Thread({
            while (!stopping) {
                val ok = step()
                if (stopping) break
                if (!ok) runCatching { sleep(pauseMs()) }.onFailure { if (it is InterruptedException) return@Thread }
            }
        }, "vbdesk-mailbox").apply { isDaemon = true; start() }
    }

    /**
     * How long to wait after a poll that didn't answer: 2 s, growing to a minute; 5 minutes for a
     * phone without a mailbox; [GATE_MS] while away from home.
     */
    fun pauseMs(): Long = when {
        held -> GATE_MS
        unsupported -> 300_000
        else -> (2_000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(60_000)
    }

    /** Stops polling for good (the poll in flight is cut by closing its client; its answer is dropped). */
    @Synchronized fun stop() {
        stopping = true
        stopped = true
        thread?.interrupt()
        thread = null
    }

    val running: Boolean get() = thread?.isAlive == true && !stopping

    companion object {
        /** So long a `store.delete` or `store.forget` may be held (rule S13): the phone asks again. */
        const val STALE_MS = 120_000L
        /** The phone holds a poll for at most 25 s; the request may wait a little longer. */
        const val POLL_TIMEOUT_MS = 40_000L
        /** How often a mailbox that may not poll (away from home) looks again. */
        const val GATE_MS = 2_000L

        /** A mailbox that polls [client], resuming [progress], only while [mayPoll]. */
        fun forPhone(client: PhoneClient, progress: Progress = Progress(), mayPoll: () -> Boolean = { true }): Mailbox = Mailbox(poll = { run, after ->
            val r = if (run.isEmpty()) "" else java.net.URLEncoder.encode(run, Charsets.UTF_8)
            client.call("GET", "/v1/events?run=$r&after=$after", background = true, lane = PhoneClient.Lane.WAIT, timeoutMs = POLL_TIMEOUT_MS)
        }, mayPoll = mayPoll, progress = progress)
    }
}
