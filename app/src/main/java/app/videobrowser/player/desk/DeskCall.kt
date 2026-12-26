package app.videobrowser.player.desk

import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.net.BridgeMath
import app.videobrowser.player.net.HttpCore
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 🖥 One request to a route of the registry ([DeskRoute], docs/ROADMAP-5.md §1.1), as the route sees
 * it: the request line and headers (nothing of the body read yet), a body stream bounded to its
 * `Content-Length`, the paired device, its scope with the scope epoch, its media ids, and the
 * answers of docs/DESK.md §8.2 (the same bytes the server's own routes send).
 *
 * Four things later routes need, so no route has to edit `DeskServer.kt` for them:
 * 1. **Headers first:** a route may answer, and close, before reading any body byte
 *    ([DeskRoute.tooLarge] is asked before anything is read at all).
 * 2. **A streamed body handed to another thread** ([handOff], [BodyRelay]): the reader reads the
 *    connection itself, so a slow reader slows the sender (TCP backpressure), and the answer goes
 *    when the reader is done or gives up.
 * 3. **Long polls** ([LongPolls]): a call parked for up to [LONG_POLL_MS] holds no thread while it
 *    waits, and a second park for the same key releases the first.
 * 4. **Computed responses honouring `Range`** ([serveComputed]): streamed as they're made, from the
 *    offsets the route accepts, and `416` otherwise.
 *
 * Calls are made by the server only. Plain Java I/O, so it's tested on the computer.
 */
class DeskCall internal constructor(
    val request: HttpCore.Request,
    /** The path, percent-decoded, without its query. */
    val path: String,
    val device: DeskPairing.Device,
    val scopes: DeskScopes,
    /** What `Content-Length` said: 0 for a request without a body. */
    val contentLength: Long,
    input: InputStream,
    private val out: OutputStream,
    private val host: Host,
) {
    /** What the server gives its calls. */
    internal interface Host {
        /** Headers every answer carries (`Cache-Control: no-store`, `nosniff`). */
        val base: List<Pair<String, String>>
        /** The video [device] knows by [mid] right now, or null (unknown, private, and so on look the same). */
        fun video(device: DeskPairing.Device, mid: String): Video?
        /** [call] is parked: if its connection closes meanwhile, it's [DeskCall.dead]. */
        fun parked(call: DeskCall)
        /** A parked [call] was answered (or gave up): the connection goes on ([keep]) or closes. On a server thread. */
        fun resume(call: DeskCall, keep: Boolean)
        /** Runs [task] on one of the server's threads. */
        fun execute(task: Runnable)
    }

    /** A video this device may have by its mid: public, or private under its REAL scope of [epoch]. */
    class Video(val ref: VideoRef, val private: Boolean, val epoch: Long)

    val method: String get() = request.method
    /** A HEAD: every answer sends its headers only. */
    val head: Boolean get() = request.method == "HEAD"
    fun header(name: String): String? = request.header(name)
    /** The query as name → value; null when it's malformed (or a name repeats). */
    val query: Map<String, String>? by lazy { DeskServer.query(request.query) }

    /** The device's scope now, with its epoch; null under NONE. */
    fun scope(): Scope? = scopes.scope(device.fp, device.id)
    fun state(): ScopeState = scopes.state(device.fp, device.id)
    /** The video this device knows by [mid] (docs/DESK.md §8.10.2), or null. */
    fun video(mid: String): Video? = host.video(device, mid)
    /** The media id this device knows [ref] by. */
    fun midOf(ref: VideoRef): String = DeskMath.mid(device.midKey, ref.key)

    /* ---------- the body ---------- */

    private val bodyStream = BodyStream(input, contentLength)
    /** The body, at most [contentLength] bytes; closing it never closes the connection. */
    val body: InputStream get() = bodyStream
    val bodyRead: Long get() = bodyStream.count
    /** Every byte of the body has been read (always true without one). */
    val bodyDone: Boolean get() = bodyStream.count >= contentLength

    /**
     * The whole body in one array, for a small one only: at most [SMALL_BODY] bytes, the limit of
     * docs/DESK.md §4.3. A route whose cap is over that reads [body] as a stream (docs/ROADMAP-5.md
     * §1.1), and a bigger `Content-Length` here throws. Null when the connection ended before all
     * of it came (then it closes).
     */
    fun readBody(): ByteArray? {
        check(contentLength <= SMALL_BODY) { "a body over 4 KiB is read as a stream" }
        val b = ByteArray(contentLength.toInt())
        var got = 0
        while (got < b.size) { val r = bodyStream.read(b, got, b.size - got); if (r < 0) return null; got += r }
        return b
    }

    /* ---------- answers ---------- */

    @Volatile var answered = false
        private set
    @Volatile internal var closeAfter = false
        private set
    /** The connection closes after this answer (it's kept otherwise, when the route says so). */
    fun closeAfter() { closeAfter = true }

    fun send(code: Int, body: ByteArray = ByteArray(0), type: String? = null, extra: List<Pair<String, String>> = emptyList()): Boolean {
        val h = ArrayList<Pair<String, String>>()
        if (type != null) h += "Content-Type" to type
        h += "Content-Length" to "${body.size}"
        h += host.base
        h += extra
        out.write(HttpCore.head(code, DeskServer.reason(code), h))
        if (!head) out.write(body)
        answered = true
        return true
    }

    fun json(code: Int, o: JSONObject, extra: List<Pair<String, String>> = emptyList()): Boolean =
        send(code, o.toString().toByteArray(Charsets.UTF_8), JSON, extra)

    /**
     * A fixed error: the same bytes every time for the same code (no names, ids or counts), with
     * the message docs/DESK.md §8.2 gives it. A [name] without one throws: add it there first.
     */
    fun error(code: Int, name: String, extra: List<Pair<String, String>> = emptyList()): Boolean =
        json(code, JSONObject().put("error", JSONObject().put("code", name).put("message", DeskServer.message(name))), extra)

    /** Byte for byte the server's answer to an unknown route. */
    fun notFound(): Boolean = error(404, "not_found")

    /* ---------- 2. a body handed to another thread ---------- */

    /**
     * Hands the body to the reader waiting on [relay], on its thread, and waits here until it's
     * done or gives up (or doesn't take it within [takeMs], or stops reading for [stallMs] before
     * the end of the body, or says nothing for [finishMs] after reading all of it). The
     * reader reads the connection itself: nothing is buffered beyond the socket's own, so a slow
     * reader holds the sender back. The route answers after (204, 409…); a body left unread then
     * closes the connection.
     */
    fun handOff(relay: BodyRelay, takeMs: Long = BodyRelay.TAKE_MS, stallMs: Long = BodyRelay.STALL_MS, finishMs: Long = BodyRelay.FINISH_MS): BodyRelay.Outcome =
        relay.give(bodyStream, takeMs, stallMs, finishMs)

    /* ---------- 3. long polls ---------- */

    @Volatile internal var parked = false
        private set
    /** Its connection closed while it was parked: no answer can go any more. */
    @Volatile internal var dead = false

    internal fun markParked() {
        check(!parked && !answered) { "parked once, before any answer" }
        check(bodyDone) { "a body is read before parking" }
        parked = true
        host.parked(this)
    }
    internal fun execute(task: Runnable) = host.execute(task)
    internal fun resume(keep: Boolean) = host.resume(this, keep && !closeAfter)

    /* ---------- 4. computed responses ---------- */

    /** A response made as it's sent, [size] bytes long, that can start at the offsets it [accepts]. */
    interface Computed {
        val size: Long
        /** Can it start at [from]? Only the start, by default. */
        fun accepts(from: Long): Boolean = from == 0L
        /** Its bytes from [from] (an accepted offset) onwards. Closed when the answer ends. */
        fun open(from: Long): InputStream
    }

    /**
     * Streams [src] as [type]: the part a `Range` header asks for (206) when it starts at an
     * offset [src] accepts, the whole of it without one (200), `416` otherwise. [keepGoing] is
     * asked between pieces and stops the stream. True when all that was promised went (the
     * connection may be used again).
     */
    fun serveComputed(src: Computed, type: String, extra: List<Pair<String, String>> = emptyList(), keepGoing: () -> Boolean = { true }): Boolean {
        val range = header("Range")
        val total = src.size
        val span = BridgeMath.range(range, total)
        answered = true
        if (span == null || (total > 0 && !src.accepts(span.first))) {
            out.write(HttpCore.head(416, DeskServer.reason(416), listOf("Content-Range" to "bytes */$total", "Content-Length" to "0") + host.base + extra))
            return true
        }
        val source = object : HttpCore.Source {
            private var input: InputStream? = null
            private var at = -1L
            override val size = total
            override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                val i = input ?: src.open(pos).also { input = it; at = pos }
                if (pos != at) throw IOException("not in order")
                var n = 0
                while (n < len) { val r = i.read(buf, n, len - n); if (r < 0) break; n += r }
                at += n
                return if (n == 0) -1 else n
            }
            override fun close() { runCatching { input?.close() } }
        }
        return source.use { HttpCore.serveRange(out, it, range, type, head, host.base + extra, keepGoing) }
    }

    companion object {
        /** How long a long poll waits at most (docs/ROADMAP-5.md §1.3). */
        const val LONG_POLL_MS = 25_000L
        /** The most [readBody] reads into one array (docs/DESK.md §4.3); a bigger body is a stream. */
        const val SMALL_BODY = 4L * 1024
        internal const val JSON = "application/json; charset=utf-8"
    }
}

/** A request body, at most [length] bytes of the connection's stream. Closing it leaves the connection open. */
internal class BodyStream(private val raw: InputStream, val length: Long) : InputStream() {
    @Volatile var count = 0L
        private set
    /** Given back to the server: whoever still holds it can't read the connection any more. */
    @Volatile var detached = false

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (detached) throw IOException("the body is no longer yours")
        if (len == 0) return 0
        val left = length - count
        if (left <= 0) return -1
        val n = raw.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) return -1
        count += n
        return n
    }

    override fun available(): Int = if (detached) 0 else minOf(raw.available().toLong(), length - count).toInt()
    override fun close() {}
}

/**
 * 🖥 One request body passed from the connection's thread to a reader waiting on another (the
 * phone asking a PC for bytes, docs/ROADMAP-5.md §1.4). The reader [take]s it and reads it as the
 * sender sends it, then says [done] or [giveUp]; the sender's route then answers. Used once.
 */
class BodyRelay {
    enum class Outcome {
        /** The reader took the body and said it's done. */
        DONE,
        /** The reader took it and gave up (or stopped reading for too long). */
        GAVE_UP,
        /** No reader took it: none was waiting any more, or it was used already. */
        GONE,
    }

    private enum class State { OPEN, OFFERED, TAKEN, DONE, GAVE_UP, CLOSED }
    private val lock = Object()
    private var state = State.OPEN
    private var body: BodyStream? = null

    /**
     * The reader's side: waits up to [ms] for the body; null when none came (the relay is then
     * closed, and a later body finds it [Outcome.GONE]).
     */
    fun take(ms: Long): InputStream? = synchronized(lock) {
        val until = System.nanoTime() + ms * 1_000_000
        while (state == State.OPEN) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) { state = State.CLOSED; lock.notifyAll(); return null }
            lock.wait(left)
        }
        if (state != State.OFFERED) return null
        state = State.TAKEN
        lock.notifyAll()
        body
    }

    /**
     * The reader has what it wanted. True when that counts: the sender is told it went. False
     * when the sender was answered without it already (the reader stalled, or took too long to
     * finish): then whatever the reader kept is to be dropped, as the sender keeps its data.
     */
    fun done(): Boolean = finish(State.DONE)

    /** The reader stops (before or after taking the body). */
    fun giveUp() { finish(State.GAVE_UP) }

    private fun finish(to: State): Boolean = synchronized(lock) {
        val moved = when (state) {
            State.TAKEN -> { state = to; true }
            State.OPEN -> { state = State.CLOSED; false }
            else -> false
        }
        lock.notifyAll()
        moved && to == State.DONE
    }

    /** Is a body still welcome (not yet given, the reader not gone)? */
    val open: Boolean get() = synchronized(lock) { state == State.OPEN }

    internal fun give(b: BodyStream, takeMs: Long, stallMs: Long, finishMs: Long = FINISH_MS): Outcome {
        try {
            synchronized(lock) {
                if (state != State.OPEN) return Outcome.GONE
                state = State.OFFERED; body = b
                lock.notifyAll()
                val takeBy = System.nanoTime() + takeMs * 1_000_000
                var seen = b.count
                var moved = System.nanoTime()
                // When the reader had read the whole body: from then on it's finishing, not stalled.
                var ended = -1L
                while (true) {
                    when (state) {
                        State.DONE -> return Outcome.DONE
                        State.GAVE_UP -> return Outcome.GAVE_UP
                        State.CLOSED -> return Outcome.GONE
                        State.OFFERED -> {
                            val left = (takeBy - System.nanoTime()) / 1_000_000
                            if (left <= 0) { state = State.CLOSED; return Outcome.GONE }
                            lock.wait(minOf(left, 200))
                        }
                        State.TAKEN -> {
                            val now = System.nanoTime()
                            if (b.count != seen) { seen = b.count; moved = now }
                            if (b.count >= b.length) {
                                if (ended < 0) ended = now
                                if ((now - ended) / 1_000_000 >= finishMs) { state = State.GAVE_UP; return Outcome.GAVE_UP }
                                lock.wait(minOf(finishMs, 200))
                            } else {
                                if ((now - moved) / 1_000_000 >= stallMs) { state = State.GAVE_UP; return Outcome.GAVE_UP }
                                lock.wait(minOf(stallMs, 200))
                            }
                        }
                        State.OPEN -> return Outcome.GONE
                    }
                }
            }
        } finally {
            b.detached = true
            synchronized(lock) { body = null }
        }
    }

    companion object {
        /** How long a body waits for its reader to take it. */
        const val TAKE_MS = 10_000L
        /** How long a reader may stop reading, before the end of the body, until the sender's answer goes without it. */
        const val STALL_MS = 30_000L
        /**
         * How long a reader that has read the whole body may take to say [done] or [giveUp] (it may
         * still be decrypting or writing it): far longer than a stall, only so a lost reader can't
         * hold the connection for good.
         */
        const val FINISH_MS = 10L * 60_000
    }
}

/**
 * 🖥 Long polls (docs/ROADMAP-5.md §1.1, §1.3): at most one parked call per key (a device's
 * `/events`, say). A parked call holds no thread: its connection is left as it is, and the
 * answer is written from a server thread when it's [wake]d, when a second call parks for the
 * same key (the first is released with [Release.REPLACED]), or after its time is up
 * ([Release.TIMEOUT]). One per route, kept by the route.
 */
class LongPolls(private val timer: ScheduledExecutorService = TIMER) {
    enum class Release {
        /** Something changed: answer, or return false to keep waiting. */
        WOKEN,
        /** A second call parked for the same key: this one must answer now (with nothing). */
        REPLACED,
        /** Its time is up: it must answer now (with nothing). */
        TIMEOUT,
    }

    private class Entry(val call: DeskCall, val key: String, val wake: (Release) -> Boolean) {
        var timeout: ScheduledFuture<*>? = null
        var running = false
        var pending: Release? = null
        var done = false
    }

    private val waiting = HashMap<String, Entry>()

    /**
     * Parks [call] under [key] for at most [maxMs]. [wake] is then called on a server thread
     * with why it's woken, and answers through [call]: true when it answered. For
     * [Release.WOKEN] false means "nothing yet, keep waiting"; for the others it must answer
     * (false closes the connection). The route returns what this returns, at once, and touches
     * the call no more.
     */
    fun park(call: DeskCall, key: String, maxMs: Long = DeskCall.LONG_POLL_MS, wake: (Release) -> Boolean): Boolean {
        call.markParked()
        val e = Entry(call, key, wake)
        val old = synchronized(this) {
            val o = waiting.put(key, e)
            e.timeout = timer.schedule({ fire(e, Release.TIMEOUT) }, maxMs, TimeUnit.MILLISECONDS)
            o
        }
        old?.let { fire(it, Release.REPLACED) }
        return true
    }

    /** Wakes the call parked under [key], if any. From any thread. */
    fun wake(key: String) { synchronized(this) { waiting[key] }?.let { fire(it, Release.WOKEN) } }

    /** Wakes every parked call. */
    fun wakeAll() { synchronized(this) { waiting.values.toList() }.forEach { fire(it, Release.WOKEN) } }

    /** Is a call parked under [key] now? */
    fun isWaiting(key: String): Boolean = synchronized(this) { waiting[key]?.let { !it.call.dead } == true }

    /** How many calls are parked now. */
    val size: Int get() = synchronized(this) { waiting.size }

    private fun fire(e: Entry, why: Release) {
        synchronized(this) {
            if (e.done) return
            if (e.running) {
                // A final release wins over a wake that's still being answered.
                if (e.pending == null || why != Release.WOKEN) e.pending = why
                return
            }
            e.running = true
        }
        try { e.call.execute { run(e, why) } } catch (_: Exception) { run(e, why) }
    }

    private fun run(e: Entry, first: Release) {
        var why = first
        while (true) {
            val final = why != Release.WOKEN
            var failed = false
            val answered = if (e.call.dead) false else try { e.wake(why) } catch (_: Exception) { failed = true; false }
            val over = synchronized(this) {
                if (answered || final || failed || e.call.dead) {
                    e.done = true
                    if (waiting[e.key] === e) waiting.remove(e.key)
                    e.timeout?.cancel(false)
                    true
                } else {
                    val p = e.pending
                    if (p == null) { e.running = false; return }
                    e.pending = null
                    why = p
                    false
                }
            }
            if (over) {
                if (!e.call.dead) e.call.resume(answered)
                return
            }
        }
    }

    companion object {
        /** The timer every long poll's time-out runs on (it only hands work to the server's threads). */
        private val TIMER: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-desk-polls").apply { isDaemon = true } }
    }
}
