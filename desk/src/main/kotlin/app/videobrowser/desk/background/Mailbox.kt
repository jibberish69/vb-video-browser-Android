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

/**
 * 📬 The phone's mailbox for this PC (ROADMAP-5 §1.3): one `GET /v1/events` long poll kept open
 * while connected, and each event handed to the part of VB Desk that owns its type (backups,
 * transfers, renders, ...). The phone stays the only server; this is how it asks the PC for things.
 *
 * - `run` is the phone's server run. An answer with another run means the phone started again:
 *   every event it holds comes back, and `after` starts from there.
 * - `after` is the last `seq` handled; the phone drops what is at or below it.
 * - Events are handed over in `seq` order, each once per run. An owner that throws doesn't stop
 *   the mailbox (the event counts as handled).
 * - **Nothing here is ever logged or shown.** Sealed events (opaque file ids and ranges, sent with
 *   no scope) must never appear in any UI or log, in any build; owners keep to that too.
 * - Polls go on the long-wait lane and are background requests: they never keep a scope open.
 *
 * [step] is one poll; [start] runs them on a daemon thread with a growing pause after failures,
 * until [stop].
 */
class Mailbox(
    /** One `GET /v1/events?run=…&after=…`; the answer as it came. */
    private val poll: (run: String, after: Long) -> PhoneClient.Answer,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** One event, as the phone queued it. [body]'s shape belongs to [type]'s owner. */
    class Event(val seq: Long, val type: String, val at: Long, val body: JsonObject)

    private val owners = ConcurrentHashMap<String, (Event) -> Unit>()
    @Volatile var run: String = ""; private set
    @Volatile var after: Long = 0; private set
    @Volatile private var thread: Thread? = null
    @Volatile private var stopping = false
    /** How many polls in a row failed (0 while the phone answers). */
    @Volatile var failures = 0; private set
    /** The phone doesn't serve the mailbox (an older VB Player): polls stop for a long while. */
    @Volatile var unsupported = false; private set
    /** Told after every poll: true when the phone answered. */
    @Volatile var onPoll: (Boolean) -> Unit = {}

    /** [owner] gets every event of [type] from now on (one owner per type). */
    fun own(type: String, owner: (Event) -> Unit) { owners[type] = owner }
    fun disown(type: String) { owners.remove(type) }

    /**
     * One poll and the hand-over of what came. True when the phone answered 200. A 404 means the
     * phone doesn't serve `/v1/events` ([unsupported]).
     */
    fun step(): Boolean {
        val a = try { poll(run, after) } catch (e: IOException) { failures++; onPoll(false); return false }
        if (a.status == 404) { unsupported = true; failures++; onPoll(false); return false }
        if (a.status != 200) { failures++; onPoll(false); return false }
        val o = J.parse(a.text)
        if (o == null) { failures++; onPoll(false); return false }
        unsupported = false
        failures = 0
        val newRun = o.str("run")
        if (newRun != run) { run = newRun; after = 0 }
        val events = o.arr("events").mapNotNull { e ->
            (e as? JsonObject)?.let { Event(it.long("seq"), it.str("type"), it.long("at"), it.obj("body") ?: JsonObject(emptyMap())) }
        }.filter { it.seq > after }.sortedBy { it.seq }
        for (e in events) {
            if (stopping) break
            owners[e.type]?.let { owner -> runCatching { owner(e) } }
            after = e.seq
        }
        if (events.isEmpty()) o.long("next", after).takeIf { it > after && newRun == run }?.let { after = it }
        onPoll(true)
        return true
    }

    /** Keeps polling on a daemon thread until [stop]. Does nothing when already running. */
    @Synchronized fun start() {
        if (thread?.isAlive == true) return
        stopping = false
        thread = Thread({
            while (!stopping) {
                val ok = step()
                if (stopping) break
                if (!ok) runCatching { sleep(pauseMs()) }.onFailure { if (it is InterruptedException) return@Thread }
            }
        }, "vbdesk-mailbox").apply { isDaemon = true; start() }
    }

    /** How long to wait after a failed poll: 2 s, growing to a minute; 5 minutes for a phone without a mailbox. */
    fun pauseMs(): Long = if (unsupported) 300_000 else (2_000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(60_000)

    /** Stops polling (the poll in flight is cut by closing its client). A new run starts from scratch. */
    @Synchronized fun stop() {
        stopping = true
        thread?.interrupt()
        thread = null
    }

    val running: Boolean get() = thread?.isAlive == true && !stopping

    companion object {
        /** The phone holds a poll for at most 25 s; the request may wait a little longer. */
        const val POLL_TIMEOUT_MS = 40_000L

        /** A mailbox that polls [client]. */
        fun forPhone(client: PhoneClient): Mailbox = Mailbox(poll = { run, after ->
            val r = if (run.isEmpty()) "" else java.net.URLEncoder.encode(run, Charsets.UTF_8)
            client.call("GET", "/v1/events?run=$r&after=$after", background = true, lane = PhoneClient.Lane.WAIT, timeoutMs = POLL_TIMEOUT_MS)
        })
    }
}
