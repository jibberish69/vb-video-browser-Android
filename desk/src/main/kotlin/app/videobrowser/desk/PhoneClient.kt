package app.videobrowser.desk

import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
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
 */
class PhoneClient(
    private val identity: DesktopIdentity,
    val phone: PairedPhone,
    addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
    /** A media read that gets no bytes for this long is cut (the phone left the Wi-Fi, slept, ...). */
    private val stallMs: Long = STALL_MS,
) : LoopbackProxy.Upstream, AutoCloseable {
    private val base: String = baseUrl(phone.host, phone.port, addressAllowed)
    private val pool: ExecutorService = daemonPool()
    private val http: HttpClient = client(identity, DeskTls.Pinned(phone.fpBytes), pool)
    private val opening = Semaphore(MAX_OPENING)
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
        opening.acquire()
        try { return http.send(b.build(), body) } finally { opening.release() }
    }

    override fun close() {
        closed = true
        watchdog.cancel(false)
        for (s in streams.toList()) s.close()
        shutDown(http, pool)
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
                val body = J.obj("v" to 1, "name" to name, "proof" to DeskMath.b64u(proof)).toString()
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
        /** How long a media read may wait for bytes before it's cut. */
        const val STALL_MS = 20_000L
        private val WATCHDOG = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-stall").apply { isDaemon = true } }
        private const val THUMB_TRIES = 4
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
            PhoneError(status, body?.let(J::parse)?.obj("error")?.str("code").orEmpty().ifEmpty { "http_$status" })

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
    e is IllegalArgumentException -> e.message ?: "That doesn't look right."
    e is java.net.ConnectException || e is java.net.http.HttpConnectTimeoutException ->
        "Can't reach the phone. Is VB Player's Desktop access on, and is this PC on the same Wi-Fi?"
    else -> "Can't talk to the phone (${e::class.simpleName})."
}
