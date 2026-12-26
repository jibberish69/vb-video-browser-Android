package app.videobrowser.desk

import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.player.desk.DeskMath
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * 📡 Talks to VB Player on the phone (docs/DESK.md §8) over mutual TLS pinned to [phone]'s
 * fingerprint: java.net.http, HTTP/1.1, never through a proxy (the phone is on the home Wi-Fi,
 * and nothing of it may leave the LAN). Only private home-network addresses are called
 * ([addressAllowed]; the tests allow loopback).
 *
 * At most 2 new connections are opened at a time, as the phone asks (§4.2): a request holds a
 * place only until its answer's headers arrive.
 *
 * One HttpClient for the client's life. [close] cuts every stream still open (a video playing,
 * a picture loading) and shuts the client down, so nothing keeps reading from the phone after
 * the PC has let it go.
 *
 * Every request first asks [gate] (ROADMAP-5 §1.7: on another network than the phone's home,
 * nothing is sent at all); a closed gate fails the request with [Away] before any byte goes out.
 * [onAnswer] hears every answer the pinned phone gave, so VB Desk can record where home is.
 */
class PhoneClient(
    private val identity: DesktopIdentity,
    val phone: PairedPhone,
    addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
    /** A media read that gets no bytes for this long is cut (the phone left the Wi-Fi, slept, ...). */
    private val stallMs: Long = STALL_MS,
    /** How long `/v1/unlock` waits for its answer (docs/DESK.md §8.8.2: 75 s; shorter in tests). */
    private val unlockTimeoutMs: Long = UNLOCK_TIMEOUT_MS,
    /** Asked before every request: false sends nothing (the home-network rule). */
    private val gate: () -> Boolean = { true },
    /** The phone answered (anything, over its pinned TLS). */
    private val onAnswer: () -> Unit = {},
) : LoopbackProxy.Upstream, AutoCloseable {
    private val base: String = baseUrl(phone.host, phone.port, addressAllowed)
    private val pool: ExecutorService = daemonPool()
    private val http: HttpClient = client(identity, DeskTls.Pinned(phone.fpBytes), pool)
    private val opening = Semaphore(MAX_OPENING)
    /**
     * For `/v1/changes`, which waits up to 25 s for its answer: its own client, so a long wait
     * never holds one of [opening]'s places or a connection the pictures and videos need.
     */
    private val waitPool: ExecutorService = daemonPool()
    private val waitHttp: HttpClient = client(identity, DeskTls.Pinned(phone.fpBytes), waitPool)
    /** Where the `/v1/unlock` body is made (the tests look at it after the request). */
    internal var bodyBuffer: (Int) -> ByteArray = { ByteArray(it) }
    private val streams: MutableSet<InputStream> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    @Volatile private var closed = false
    /**
     * ⏱ The read deadline for media bodies: the request's timeout covers only the headers, and the
     * PC only ever receives on these connections, so a phone that goes away silently would leave
     * libVLC's read waiting for ever. A body read that has waited [stallMs] is cut: the read ends
     * with an IOException, and the player moves on or says so.
     */
    private val watchdog = WATCHDOG.scheduleWithFixedDelay(
        { for (s in streams.toList()) (s as? Tracked)?.cutIfStalled(System.nanoTime(), stallMs) },
        (stallMs / 4).coerceIn(50, 1000), (stallMs / 4).coerceIn(50, 1000), java.util.concurrent.TimeUnit.MILLISECONDS,
    )

    val isClosed: Boolean get() = closed

    /** Nothing was sent: the PC isn't on the phone's home network ([gate]). */
    class Away : IOException("Away from home")

    /** Throws [Away] when the gate is shut. */
    private fun admit() { if (!gate()) throw Away() }

    private fun answered() { runCatching { onAnswer() } }

    /** The phone answered with an error ([status] and its [code], e.g. `not_paired`). */
    class PhoneError(val status: Int, val code: String) : IOException("The phone said $status $code")

    /** What `/v1/hello` says. */
    data class Hello(val api: Int, val phoneName: String, val phoneFp: String, val paired: Boolean, val deviceName: String, val features: List<String>)

    sealed class LibraryAnswer {
        class Changed(val library: DeskLibrary) : LibraryAnswer()
        object Same : LibraryAnswer()
    }

    fun hello(): Hello {
        val r = send(get("/v1/hello"), HttpResponse.BodyHandlers.ofString())
        if (r.statusCode() != 200) throw error(r.statusCode(), r.body())
        return parseHello(r.body())
    }

    /**
     * [hello], checked: the phone speaks this API, still knows this PC, and serves what the PC
     * needs (docs/DESK.md §8.1: "Update VB Player on your phone" otherwise).
     */
    fun checkHello(): Hello {
        val h = hello()
        if (h.api != DeskMath.API) throw PhoneError(200, "api")
        if (!h.paired) throw PhoneError(401, "not_paired")
        if (!h.features.containsAll(NEEDED)) throw PhoneError(200, "api")
        return h
    }

    /** The public library, or [LibraryAnswer.Same] when it is still [rev]. */
    fun library(rev: String?): LibraryAnswer {
        val b = get("/v1/library?area=public")
        if (!rev.isNullOrEmpty()) b.header("If-None-Match", "\"$rev\"")
        val r = send(b, HttpResponse.BodyHandlers.ofString())
        return when (r.statusCode()) {
            304 -> LibraryAnswer.Same
            200 -> LibraryAnswer.Changed(DeskLibrary.parse(r.body()) ?: throw PhoneError(200, "bad_library"))
            else -> throw error(r.statusCode(), r.body())
        }
    }

    /** A JPEG of [mid] at [atMs] (-1: the poster frame), [w] pixels wide; null when there is none. Waits and asks again while the phone is busy. */
    fun thumb(mid: String, atMs: Long = -1, w: Int = 320): ByteArray? {
        require(DeskMath.validMid(mid))
        repeat(THUMB_TRIES) {
            val r = send(get("/v1/thumb/$mid?atMs=$atMs&w=${w.coerceIn(64, 640)}"), HttpResponse.BodyHandlers.ofByteArray())
            when (r.statusCode()) {
                200 -> return r.body()
                404, 422 -> return null
                503, 429 -> Thread.sleep(retryAfter(r) * 1000L)
                else -> throw PhoneError(r.statusCode(), "thumb")
            }
        }
        return null
    }

    /** The bytes of [mid] (or the part [range] asks for), for the [LoopbackProxy]. Null for an unknown video. */
    override fun open(mid: String, range: String?, head: Boolean): LoopbackProxy.Answer? {
        if (!DeskMath.validMid(mid)) return null
        val b = HttpRequest.newBuilder(URI.create("$base/v1/media/$mid")).timeout(Duration.ofSeconds(30))
            .method(if (head) "HEAD" else "GET", HttpRequest.BodyPublishers.noBody())
        if (range != null) b.header("Range", range)
        val r = send(b, HttpResponse.BodyHandlers.ofInputStream())
        val body = Tracked(r.body())
        if (closed) { body.close(); throw IOException("Closed") }
        if (r.statusCode() == 404) { body.close(); return null }
        val keep = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")
        val headers = keep.mapNotNull { k -> r.headers().firstValue(k).orElse(null)?.let { k to it } }
        return LoopbackProxy.Answer(r.statusCode(), headers, body)
    }

    /* ---------- 🧰 any route, for the features that come after M3 ---------- */

    /** What [call] got back: the status, the headers (names in lower case) and the whole body. */
    class Answer(val status: Int, private val headers: Map<String, List<String>>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
        /** The `error.code` of an error answer, "" when there is none. */
        val code: String get() = errorCode(text)
        /** A [PhoneError] for this answer (for callers that treat it as one). */
        fun error(): PhoneError = error(status, text)
    }

    /** How a [call] goes out. */
    enum class Lane {
        /** Holds one of the 2 places for new connections until the headers are back (§4.2). */
        NORMAL,
        /** Long waits (`/v1/events`, `/v1/changes`): their own client, never one of those places. */
        WAIT,
    }

    /**
     * 🧰 Any request to the phone: [method] on [path] (it MUST start with `/v1/`), with [body]
     * (sent with its `Content-Length`; JSON unless [contentType] says otherwise), and any [headers].
     * [background] marks work nobody is watching (`X-VB-Bg: 1`, ROADMAP-5 §1.9), so it never keeps
     * a private scope open. Every status comes back as it is; only I/O failures throw. The whole
     * answer is read into memory, so this is for small answers (at most [maxAnswer] bytes, or the
     * call fails): streamed bodies go through [stream] and [upload].
     */
    fun call(
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: List<Pair<String, String>> = emptyList(),
        contentType: String = "application/json",
        timeoutMs: Long = 30_000,
        background: Boolean = false,
        lane: Lane = Lane.NORMAL,
        maxAnswer: Int = MAX_ANSWER,
    ): Answer {
        val b = request(method, path, timeoutMs, background, headers)
        if (body != null) b.header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofByteArray(body))
        else b.method(method, HttpRequest.BodyPublishers.noBody())
        val handler = HttpResponse.BodyHandlers.ofInputStream()
        val r = if (lane == Lane.WAIT) sendWait(b, handler) else send(b, handler)
        // The request's timeout covers only the headers: the body is read under the stall cut.
        val bytes = Tracked(r.body()).use { if (closed) throw IOException("Closed"); readCapped(it, maxAnswer) }
        return Answer(r.statusCode(), lowerHeaders(r), bytes)
    }

    /** A streamed answer: its status, headers, and the body to read (cut when it stalls or the client closes). */
    class Stream(val status: Int, private val headers: Map<String, List<String>>, val body: InputStream) : AutoCloseable {
        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
        override fun close() = runCatching { body.close() }.let { }
    }

    /**
     * `GET` [path] with its body as a stream (for `/v1/sealed`, `/v1/backup/records`, media a
     * worker copies): with [range] as the `Range` header. The caller closes it.
     */
    fun stream(path: String, range: String? = null, background: Boolean = true, timeoutMs: Long = 30_000): Stream {
        val b = request("GET", path, timeoutMs, background, emptyList()).GET()
        if (range != null) b.header("Range", range)
        val r = send(b, HttpResponse.BodyHandlers.ofInputStream())
        val body = Tracked(r.body())
        if (closed) { body.close(); throw IOException("Closed") }
        return Stream(r.statusCode(), lowerHeaders(r), body)
    }

    /**
     * `POST` [path] with exactly [length] bytes read from [body] (never chunked: the phone wants
     * `Content-Length`, ROADMAP-5 §1.4), for `/v1/put`. The bytes are read as they go, never into
     * one array. A [body] that ends before [length] fails the request.
     */
    fun upload(
        path: String,
        length: Long,
        body: () -> InputStream,
        headers: List<Pair<String, String>> = emptyList(),
        background: Boolean = true,
        timeoutMs: Long = 120_000,
    ): Answer {
        require(length >= 0)
        val b = request("POST", path, timeoutMs, background, headers)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(body), length))
        val r = send(b, HttpResponse.BodyHandlers.ofInputStream())
        val bytes = Tracked(r.body()).use { if (closed) throw IOException("Closed"); readCapped(it, MAX_ANSWER) }
        return Answer(r.statusCode(), lowerHeaders(r), bytes)
    }

    private fun request(method: String, path: String, timeoutMs: Long, background: Boolean, headers: List<Pair<String, String>>): HttpRequest.Builder {
        require(path.startsWith("/v1/") && path.none { it.isWhitespace() || it.code < 0x21 }) { "Not a phone route" }
        require(method.isNotEmpty() && method.all { it in 'A'..'Z' }) { "Not a method" }
        val b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMillis(timeoutMs))
        if (background) b.header(BG_HEADER, "1")
        for ((k, v) in headers) b.header(k, v)
        return b
    }

    private fun <T> sendWait(b: HttpRequest.Builder, body: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        if (closed) throw IOException("Closed")
        admit()
        return waitHttp.send(b.build(), body).also { answered() }
    }

    /**
     * A body that's cut when the client closes, or when a read has waited too long for bytes
     * ([watchdog]), and forgotten once it's closed itself.
     */
    private inner class Tracked(private val inner: InputStream) : java.io.FilterInputStream(inner) {
        /** When the read now waiting began (System.nanoTime), 0 when no read is waiting. */
        @Volatile private var waitingSince = 0L
        @Volatile private var stalled = false
        init { streams += this }

        private inline fun <T> reading(f: () -> T): T {
            if (stalled) throw IOException("Stalled")
            waitingSince = System.nanoTime().let { if (it == 0L) 1L else it }
            try {
                return f()
            } catch (e: IOException) {
                throw if (stalled) IOException("Stalled", e) else e
            } finally { waitingSince = 0L }
        }

        override fun read(): Int = reading { inner.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = reading { inner.read(b, off, len) }
        override fun skip(n: Long): Long = reading { inner.skip(n) }

        fun cutIfStalled(now: Long, limitMs: Long) {
            val since = waitingSince
            if (since != 0L && now - since >= limitMs * 1_000_000) { stalled = true; close() }
        }

        override fun close() { streams -= this; runCatching { inner.close() } }
    }

    private fun get(path: String): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30)).GET()

    private fun <T> send(b: HttpRequest.Builder, body: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        if (closed) throw IOException("Closed")
        admit()
        opening.acquire()
        try { return http.send(b.build(), body).also { answered() } } finally { opening.release() }
    }

    override fun close() {
        closed = true
        watchdog.cancel(false)
        for (s in streams.toList()) s.close()
        shutDown(http, pool)
        shutDown(waitHttp, waitPool)
    }

    /* ---------- 🔒 the private area (docs/DESK.md §8.7 to §8.11) ---------- */

    /** What the phone answered to `/v1/unlock` (§8.8.2). REAL and DECOY come back the same: [Open]. */
    sealed class Unlock {
        /** Allowed on the phone: the scope is open until [until] (wall time), [idleMs] its idle limit. */
        class Open(val until: Long, val idleMs: Long) : Unlock()
        /** Neither PIN; [retryS] seconds to wait before the next try (0: none). */
        class WrongPin(val retryS: Long) : Unlock()
        /** Denied on the phone, not answered in time, or cancelled. */
        object NotConfirmed : Unlock()
        /** An earlier request still waits for the tap. */
        object Pending : Unlock()
        /** Too many tries: wait [retryS] seconds. */
        class TooMany(val retryS: Long) : Unlock()
        /** The phone doesn't serve the private area (an older VB Player). */
        object Update : Unlock()
        /** The phone doesn't know this PC any more. */
        object NotPaired : Unlock()
        /** Busy, or something unexpected: the user may try again. */
        object TryAgain : Unlock()
        /** No answer (the connection failed, or 75 s went by). */
        object NoAnswer : Unlock()
    }

    /**
     * `POST /v1/unlock` with [pin] (§8.8). The body's bytes are made straight from the array,
     * which is zeroed at once; the body itself is zeroed once the request has gone, whatever
     * happened. Its own connection (a client made for this one request, so a long wait holds
     * nothing else up) with a read timeout of [unlockTimeoutMs]. Never retried: every try needs
     * the PIN typed again. Never throws.
     */
    fun unlock(pin: CharArray): Unlock {
        val ok = pin.size in 4..8 && pin.all { it in '0'..'9' }
        val head = UNLOCK_HEAD
        val body = if (ok) bodyBuffer(head.size + pin.size + UNLOCK_TAIL.size) else null
        if (body != null) {
            System.arraycopy(head, 0, body, 0, head.size)
            for (i in pin.indices) body[head.size + i] = pin[i].code.toByte()
            System.arraycopy(UNLOCK_TAIL, 0, body, head.size + pin.size, UNLOCK_TAIL.size)
        }
        pin.fill('\u0000')
        if (body == null) return Unlock.TryAgain
        if (closed || !gate()) { body.fill(0); return Unlock.NoAnswer }
        val once = daemonPool()
        val c = client(identity, DeskTls.Pinned(phone.fpBytes), once)
        try {
            val req = HttpRequest.newBuilder(URI.create("$base/v1/unlock")).timeout(Duration.ofMillis(unlockTimeoutMs))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
            val r = try { c.send(req, HttpResponse.BodyHandlers.ofString()).also { answered() } } catch (e: IOException) {
                return Unlock.NoAnswer
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt(); return Unlock.NoAnswer
            }
            val code = errorCode(r.body())
            return when (r.statusCode()) {
                200 -> J.parse(r.body())?.takeIf { it.str("scope") == "private" }?.let { o ->
                    Unlock.Open(o.long("until"), o.long("idleMs"))
                } ?: Unlock.TryAgain
                403 -> when (code) {
                    "wrong_pin" -> Unlock.WrongPin(retryAfterSecs(r, 0))
                    "not_confirmed" -> Unlock.NotConfirmed
                    else -> Unlock.TryAgain
                }
                409 -> if (code == "unlock_pending") Unlock.Pending else Unlock.TryAgain
                429 -> Unlock.TooMany(retryAfterSecs(r, 1).coerceAtLeast(1))
                404 -> Unlock.Update
                401 -> Unlock.NotPaired
                else -> Unlock.TryAgain
            }
        } finally {
            body.fill(0)
            shutDown(c, once)
        }
    }

    /**
     * `POST /v1/lock` with [reason] (§8.9): the phone ends this PC's scope (or its waiting
     * request). Asked again once when the connection fails, since locking twice is harmless.
     * True when the phone answered 204.
     *
     * It never waits for one of [opening]'s places: pictures and videos stuck on a phone that went
     * quiet can hold both for their whole timeout, and a lock (on quit, say) must not wait behind
     * them. It goes on the long-poll client instead, as `/v1/changes` does.
     */
    fun lock(reason: String, timeoutMs: Long = 5_000, tries: Int = 2): Boolean {
        val body = J.obj("reason" to reason).toString()
        repeat(tries) {
            if (closed || !gate()) return false
            val ok = runCatching {
                val req = HttpRequest.newBuilder(URI.create("$base/v1/lock")).timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
                waitHttp.send(req, HttpResponse.BodyHandlers.discarding()).also { answered() }.statusCode() == 204
            }
            if (ok.isSuccess) return ok.getOrThrow()
        }
        return false
    }

    /** What `/v1/changes` answered (§8.11). */
    data class Changes(val rev: String, val privateRev: String, val locked: Boolean)

    /**
     * `GET /v1/changes`: waits (up to 25 s on the phone) until the public rev isn't [since], the
     * private one isn't [privateSince], or, with [open], the scope has ended.
     */
    fun changes(since: String, privateSince: String, open: Boolean): Changes {
        if (closed) throw IOException("Closed")
        val s = since.takeIf(DeskMath::validRev).orEmpty()
        val p = privateSince.takeIf(DeskMath::validRev).orEmpty()
        val req = HttpRequest.newBuilder(URI.create("$base/v1/changes?since=$s&privateSince=$p&open=${if (open) 1 else 0}"))
            .timeout(Duration.ofSeconds(40)).GET().build()
        admit()
        val r = waitHttp.send(req, HttpResponse.BodyHandlers.ofString()).also { answered() }
        if (r.statusCode() != 200) throw error(r.statusCode(), r.body())
        val o = J.parse(r.body()) ?: throw PhoneError(200, "bad_changes")
        return Changes(o.str("rev"), o.str("privateRev"), o.bool("locked", true))
    }

    sealed class PrivateAnswer {
        class Changed(val library: DeskLibrary) : PrivateAnswer()
        object Same : PrivateAnswer()
        /** 404: no private scope (any more). */
        object Gone : PrivateAnswer()
    }

    /** `GET /v1/library?area=private` (§8.10.1), with [rev] as `If-None-Match`. */
    fun privateLibrary(rev: String?): PrivateAnswer {
        val b = get("/v1/library?area=private")
        if (!rev.isNullOrEmpty() && DeskMath.validRev(rev)) b.header("If-None-Match", "\"$rev\"")
        val r = send(b, HttpResponse.BodyHandlers.ofString())
        return when (r.statusCode()) {
            304 -> PrivateAnswer.Same
            200 -> PrivateAnswer.Changed(DeskLibrary.parse(r.body(), DeskLibrary.PRIVATE) ?: throw PhoneError(200, "bad_library"))
            404 -> PrivateAnswer.Gone
            else -> throw error(r.statusCode(), r.body())
        }
    }

    /** A private route answered 404: the scope has ended on the phone (§8.13). */
    class ScopeGone : IOException("Locked")

    /** A private video's picture (§8.10.2); null when it has none. [ScopeGone] on a 404. */
    fun privateThumb(mid: String, w: Int = 320, atMs: Long = -1): ByteArray? {
        require(DeskMath.validMid(mid))
        repeat(THUMB_TRIES) {
            val r = send(get("/v1/thumb/$mid?atMs=$atMs&w=${w.coerceIn(64, 640)}"), HttpResponse.BodyHandlers.ofByteArray())
            when (r.statusCode()) {
                200 -> return r.body()
                404 -> throw ScopeGone()
                422 -> return null
                503, 429 -> Thread.sleep(retryAfter(r) * 1000L)
                else -> throw PhoneError(r.statusCode(), "thumb")
            }
        }
        return null
    }

    /**
     * 🤝 Pairing with a phone not known yet (docs/DESK.md §5.2): [look] connects and shows whose
     * certificate the phone sent, for the user to compare with the phone's screen; [pair] then
     * proves the code over a connection pinned to that same certificate.
     */
    class Pairing(
        private val identity: DesktopIdentity,
        host: String,
        port: Int = DeskMath.PORT,
        private val addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
    ) {
        private val host = host.trim()
        private val port = port
        private val base = baseUrl(this.host, port, addressAllowed)

        /** The phone as first seen: its fingerprint as sent in TLS, and its reduced hello. */
        class Seen(val phoneFp: ByteArray, val hello: Hello)

        /** Connects with any well-formed phone certificate and reads `/v1/hello`. */
        fun look(): Seen {
            val pool = daemonPool()
            val http = client(identity, DeskTls.Pinned(null), pool)
            try {
                val r = http.send(HttpRequest.newBuilder(URI.create("$base/v1/hello")).timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString())
                val fp = seenFp(r)
                if (r.statusCode() != 200) throw error(r.statusCode(), r.body())
                val hello = parseHello(r.body())
                if (hello.api != DeskMath.API) throw PhoneError(r.statusCode(), "api")
                if (!DeskMath.same(DeskMath.unhex(hello.phoneFp), fp)) throw DeskTls.NotYourPhone("hello names another certificate")
                return Seen(fp, hello)
            } finally { shutDown(http, pool) }
        }

        /**
         * Sends the proof for [typedCode] (as typed) and checks the phone's. The phone is
         * returned (to be saved and pinned) only when its proof and fingerprint both check out.
         */
        fun pair(seen: Seen, typedCode: String, name: String): PairedPhone {
            val code = DeskMath.normalizeCode(typedCode) ?: throw IllegalArgumentException("Not a pairing code")
            val pool = daemonPool()
            val http = client(identity, DeskTls.Pinned(seen.phoneFp), pool)
            try {
                val proof = DeskMath.desktopProof(code, seen.phoneFp, identity.fingerprint)
                val body = J.obj("v" to 1, "name" to name, "kind" to "pc", "proof" to DeskMath.b64u(proof)).toString()
                val req = HttpRequest.newBuilder(URI.create("$base/v1/pair")).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
                val r = http.send(req, HttpResponse.BodyHandlers.ofString())
                val fp = seenFp(r)
                if (r.statusCode() != 200) throw error(r.statusCode(), r.body())
                val o = J.parse(r.body()) ?: throw PhoneError(200, "bad_request")
                val phone = o.obj("phone")
                val expected = DeskMath.phoneProof(code, fp, identity.fingerprint)
                val proofOk = DeskMath.same(DeskMath.unb64u(o.str("proof")), expected)
                val fpOk = DeskMath.same(DeskMath.unhex(phone?.str("fp").orEmpty()), fp) && DeskMath.same(fp, seen.phoneFp)
                if (!proofOk || !fpOk) throw DeskTls.NotYourPhone("The phone's proof doesn't match")
                return PairedPhone(DeskMath.hex(fp), phone?.str("name").orEmpty().ifEmpty { "VB Player" }, host, port, o.obj("device")?.str("id").orEmpty())
            } finally { shutDown(http, pool) }
        }
    }

    companion object {
        const val MAX_OPENING = 2
        /** `/v1/unlock`'s read timeout: the phone always answers within 65 s (§8.8.2). */
        const val UNLOCK_TIMEOUT_MS = 75_000L
        private val UNLOCK_HEAD = "{\"v\":1,\"pin\":\"".toByteArray(Charsets.US_ASCII)
        private val UNLOCK_TAIL = "\"}".toByteArray(Charsets.US_ASCII)
        /** How long a media read may wait for bytes before it's cut. */
        const val STALL_MS = 20_000L
        private val WATCHDOG = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-stall").apply { isDaemon = true } }
        private const val THUMB_TRIES = 4
        /** The most [call] reads of one answer. */
        const val MAX_ANSWER = 4 * 1024 * 1024
        /** Marks a request nobody is watching (ROADMAP-5 §1.9): the phone's touch skips it. */
        const val BG_HEADER = "X-VB-Bg"

        private fun lowerHeaders(r: HttpResponse<*>): Map<String, List<String>> =
            r.headers().map().entries.associate { (k, v) -> k.lowercase() to v }

        /** Reads all of [input], failing once it passes [max] bytes. */
        internal fun readCapped(input: InputStream, max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) throw IOException("Answer too large")
                out.write(buf, 0, n)
            }
        }
        /** What VB Desk M2 needs from the phone. */
        val NEEDED = listOf("library", "media", "thumb")

        /**
         * Lets an HttpClient go: on Java 21 and later `shutdownNow()` drops its connections at
         * once; on 17 the pool is stopped and its idle connections end with the keep-alive
         * timeout (Main sets it short; the phone also closes idle ones after 30 s).
         */
        internal fun shutDown(http: HttpClient, pool: ExecutorService) {
            runCatching { HttpClient::class.java.getMethod("shutdownNow").invoke(http) }
            pool.shutdownNow()
        }

        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")

        /**
         * `https://host:port` for a typed IPv4 address. Names aren't looked up (a name could lead
         * off the home network); the address must pass [allowed].
         */
        fun baseUrl(host: String, port: Int, allowed: (InetAddress) -> Boolean): String {
            require(IPV4.matches(host)) { "Type the phone's address as numbers, like 192.168.1.20" }
            require(port in 1..65535) { "Not a port" }
            require(allowed(InetAddress.getByName(host))) { "That isn't an address on a home network" }
            return "https://$host:$port"
        }

        internal fun daemonPool(): ExecutorService =
            Executors.newCachedThreadPool { r -> Thread(r, "vbdesk-http").apply { isDaemon = true } }

        internal fun client(identity: DesktopIdentity, trust: DeskTls.Pinned, pool: ExecutorService): HttpClient {
            val ctx = DeskTls.context(identity, trust)
            return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .sslContext(ctx)
                .sslParameters(DeskTls.parameters(ctx))
                .executor(pool)
                .build()
        }

        /** The fingerprint of the certificate this answer came over. */
        internal fun seenFp(r: HttpResponse<*>): ByteArray {
            val cert = r.sslSession().orElse(null)?.peerCertificates?.firstOrNull() ?: throw DeskTls.NotYourPhone("No TLS")
            return DeskMath.fingerprint(cert.encoded)
        }

        internal fun parseHello(text: String): Hello {
            val o = J.parse(text) ?: throw PhoneError(200, "bad_hello")
            val phone = o.obj("phone")
            return Hello(
                o.int("api"), phone?.str("name").orEmpty(), phone?.str("fp").orEmpty(), o.bool("paired"),
                o.obj("device")?.str("name").orEmpty(), o.strings("features"),
            )
        }

        internal fun error(status: Int, body: String?): PhoneError =
            PhoneError(status, errorCode(body).ifEmpty { "http_$status" })

        private fun errorCode(body: String?): String = body?.let(J::parse)?.obj("error")?.str("code").orEmpty()

        /** `Retry-After` in seconds, as sent (at most an hour); [def] when there's none. */
        private fun retryAfterSecs(r: HttpResponse<*>, def: Long): Long =
            r.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()?.coerceIn(0, 3600) ?: def

        private fun retryAfter(r: HttpResponse<*>): Long =
            (r.headers().firstValue("Retry-After").orElse("1").toLongOrNull() ?: 1).coerceIn(1, 5)
    }
}

/** What to tell the user when talking to the phone failed. */
fun phoneTrouble(e: Throwable): String = when {
    e is DeskTls.NotYourPhone || e.cause is DeskTls.NotYourPhone || e is javax.net.ssl.SSLHandshakeException ->
        "This may not be your phone. Pair again standing next to it."
    e is PhoneClient.PhoneError -> when (e.code) {
        "pair_failed" -> "That code isn't right. Check it on the phone and try again."
        "pair_closed" -> "No pairing code is showing. On the phone: Settings → Desktop access → Pair a PC."
        "rate_limited" -> "Too many tries. Wait a minute and try again."
        "not_paired" -> "The phone doesn't know this PC any more. Pair again."
        "api" -> "Update VB Player on your phone."
        "busy" -> "The phone is busy. Try again in a moment."
        else -> "The phone answered something unexpected (${e.status})."
    }
    e is PhoneClient.Away -> "Away from home: VB Desk talks to the phone only on your home network."
    e is IllegalArgumentException -> e.message ?: "That doesn't look right."
    e is java.net.ConnectException || e is java.net.http.HttpConnectTimeoutException ->
        "Can't reach the phone. Is VB Player's Desktop access on, and is this PC on the same Wi-Fi?"
    else -> "Can't talk to the phone (${e::class.simpleName})."
}
