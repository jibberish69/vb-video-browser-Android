package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.Semaphore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * 📡 Talks to VB Player on the phone (docs/DESK.md §8) over mutual TLS pinned to [phone]'s
 * fingerprint, never through a proxy (the phone is on the home Wi-Fi, and nothing of it may leave
 * the LAN). Only private home-network addresses are called ([addressAllowed]; tests allow loopback).
 * Read-only. The private area (M3, §8.8 to §8.11) opens with [unlock] and closes with [lock]; its
 * library comes from [privateLibrary], and [changes] says when it ended on the phone.
 *
 * 🌙 Private requests the owner didn't ask for (the private library read again because the phone
 * said it changed, the check after a 404) pass `background = true` and carry [BG_HEADER]: the
 * phone never counts them as use, so they can't keep a private scope open (docs/ROADMAP-5.md
 * §1.9). Routes added later (the mailbox, the remote's state) go through [request]. A picture
 * goes as a background one too when [picturesInBackground] says so: while the private area is
 * open, that is when no key came lately, so a picture of an item that just arrived on the phone
 * isn't counted as use either.
 */
class PhoneLink(
    identity: TvIdentity,
    val phone: PairedPhone,
    addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
) {
    private val factory: SSLSocketFactory = TvTls.socketFactory(identity, TvTls.Pinned(phone.fpBytes))
    private val verifier = TvTls.hostnameVerifier(phone.fpBytes)
    private val base: String = baseUrl(phone.host, phone.port, addressAllowed)

    /**
     * Asked before each picture not already marked background: true sends it as a background one.
     * [TvSession.openPrivate] sets it while the private area is open; it is false otherwise.
     */
    @Volatile internal var picturesInBackground: () -> Boolean = { false }

    /** Whether the last [thumb] on this thread went as a background request (null: none yet). */
    private val thumbWasBackground = ThreadLocal<Boolean>()

    /** True when the last [thumb] asked on this thread went as a background request. */
    internal fun lastThumbWasBackground(): Boolean = thumbWasBackground.get() == true

    /** The phone answered with an error ([status] and its [code], e.g. `not_paired`). */
    class PhoneError(val status: Int, val code: String) : IOException("The phone said $status $code")

    data class Hello(val api: Int, val phoneName: String, val phoneFp: String, val paired: Boolean, val features: List<String>)

    /** What the phone said to `POST /v1/unlock` (§8.8.2). The TV can't tell the real PIN from the decoy, and never tries. */
    sealed class Unlock {
        /** Allowed on the phone: open until [until] (wall time) at the latest, locking after [idleMs] without use. */
        data class Open(val until: Long, val idleMs: Long) : Unlock()
        /** Neither PIN; [waitS] > 0 when the next try must wait that long. */
        data class WrongPin(val waitS: Long) : Unlock()
        /** Denied on the phone, not answered in time, or cancelled. */
        object NotConfirmed : Unlock()
        /** An earlier request from this TV still waits for its tap. */
        object Pending : Unlock()
        /** Too many tries: wait [waitS] seconds. */
        data class Limited(val waitS: Long) : Unlock()
        /** The phone has no private area to offer (an older VB Player). */
        object Update : Unlock()
        /** Anything else the phone said (busy, bad request). */
        object TryAgain : Unlock()
        /** No answer: the connection failed or timed out. */
        object NoAnswer : Unlock()
    }

    /** `GET /v1/changes` (§8.11): the current public and private revs, and whether this TV holds no open scope. */
    data class Changes(val rev: String, val privateRev: String, val locked: Boolean)

    fun hello(): Hello = call("/v1/hello") { c ->
        if (c.responseCode != 200) throw error(c)
        parseHello(readText(c.inputStream, 64 * 1024))
    }

    /** The public library, or null when it is still [rev]. */
    fun library(rev: String?): TvLibrary? = call("/v1/library?area=public", { c ->
        if (!rev.isNullOrEmpty()) c.setRequestProperty("If-None-Match", "\"$rev\"")
    }) { c ->
        when (c.responseCode) {
            304 -> null
            200 -> TvLibrary.parse(readText(c.inputStream, DeskMath.maxLibraryBytes)) ?: throw PhoneError(200, "bad_library")
            else -> throw error(c)
        }
    }

    /**
     * The private library (§8.10.1), or null when it is still [rev]. Without an open scope the phone
     * answers 404, thrown as a [PhoneError] with status 404: the private area is closed. With
     * [background] the phone doesn't count it as use.
     */
    fun privateLibrary(rev: String?, background: Boolean = false): TvLibrary? = call("/v1/library?area=private", { c ->
        if (!rev.isNullOrEmpty()) c.setRequestProperty("If-None-Match", "\"$rev\"")
        if (background) markBackground(c)
    }) { c ->
        when (c.responseCode) {
            304 -> null
            200 -> TvLibrary.parse(readText(c.inputStream, DeskMath.maxLibraryBytes), PRIVATE) ?: throw PhoneError(200, "bad_library")
            else -> throw error(c)
        }
    }

    /**
     * 🔓 `POST /v1/unlock` with the PIN typed on the TV (§8.8). The body is built straight from
     * [pin]; the array and the body are zeroed as soon as the request is written, whatever happens.
     * It waits up to 75 s for the owner's tap on the phone, on its own connection, and is never
     * sent again by itself: every try needs the PIN typed again.
     */
    fun unlock(pin: CharArray): Unlock {
        var body: ByteArray? = null
        val c = open("/v1/unlock")
        try {
            require(pin.size in 4..8 && pin.all { it in '0'..'9' }) { "Not a PIN" }
            body = unlockBody(pin)
            c.readTimeout = UNLOCK_READ_MS
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            // A fixed length streams the body: nothing keeps a copy to send again.
            c.setFixedLengthStreamingMode(body.size)
            connectOnly(c)
            try {
                c.outputStream.use { it.write(body) }
            } finally {
                body.fill(0)
                pin.fill('\u0000')
            }
            // The tap on the phone can take a minute: this connection waits outside [opening].
            val status = c.responseCode
            val wait = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 3600) ?: 0L
            if (status == 200) {
                val o = JSONObject(readText(c.inputStream, 4096))
                if (o.optString("scope") != "private") return Unlock.TryAgain
                return Unlock.Open(o.optLong("until"), o.optLong("idleMs", DeskMath.MIN_IDLE_MS).coerceAtLeast(1000))
            }
            val code = error(c).code
            return when {
                status == 403 && code == "wrong_pin" -> Unlock.WrongPin(wait)
                status == 403 && code == "not_confirmed" -> Unlock.NotConfirmed
                status == 409 && code == "unlock_pending" -> Unlock.Pending
                status == 429 -> Unlock.Limited(wait.coerceAtLeast(1))
                status == 404 -> Unlock.Update
                else -> Unlock.TryAgain
            }
        } catch (e: IOException) {
            return Unlock.NoAnswer
        } finally {
            body?.fill(0)
            pin.fill('\u0000')
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    /**
     * 🔒 `POST /v1/lock` (§8.9): ends this TV's private scope (or its waiting request) on the phone.
     * [reason] is one of the contract's words (`user`, `idle`, `cancel`, `stopped`). True on 204.
     */
    fun lock(reason: String): Boolean {
        val body = JSONObject().put("reason", reason).toString().toByteArray()
        val c = open("/v1/lock")
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setFixedLengthStreamingMode(body.size)
            connectOnly(c)
            c.outputStream.use { it.write(body) }
            return c.responseCode == 204
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    /**
     * ⏳ `GET /v1/changes` (§8.11), a long poll of up to 25 s: [since] and [privateSince] are the
     * revs held, [open] whether this TV thinks its private area is open.
     */
    fun changes(since: String, privateSince: String, open: Boolean): Changes {
        require(DeskMath.validRev(since) && DeskMath.validRev(privateSince))
        val c = open("/v1/changes?since=$since&privateSince=$privateSince&open=${if (open) 1 else 0}")
        try {
            c.readTimeout = CHANGES_READ_MS
            connectOnly(c)
            if (c.responseCode != 200) throw error(c)
            val o = JSONObject(readText(c.inputStream, 4096))
            return Changes(o.optString("rev"), o.optString("privateRev"), o.optBoolean("locked", true))
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    /**
     * A JPEG of [mid] at [atMs] (-1: the poster frame), [w] pixels wide; null when there is none.
     * Waits and asks again while the phone is busy. [gone] hears of a 404. With [background], or
     * when [picturesInBackground] says so, the phone doesn't count it as use.
     */
    fun thumb(mid: String, atMs: Long = -1, w: Int = 320, gone: () -> Unit = {}, background: Boolean = false): ByteArray? {
        require(DeskMath.validMid(mid))
        val bg = background || runCatching { picturesInBackground() }.getOrDefault(false)
        thumbWasBackground.set(bg)
        repeat(THUMB_TRIES) {
            val got: Pair<ByteArray?, Long> = call("/v1/thumb/$mid?atMs=$atMs&w=${w.coerceIn(64, 640)}", { c ->
                if (bg) markBackground(c)
            }) { c ->
                when (c.responseCode) {
                    200 -> readBytes(c.inputStream, DeskMath.MAX_THUMB_BYTES) to 0L
                    404 -> { gone(); null to 0L }
                    422 -> null to 0L
                    503, 429 -> null to (c.getHeaderField("Retry-After")?.toLongOrNull() ?: 1L).coerceIn(1, 5)
                    else -> throw error(c)
                }
            }
            if (got.second == 0L) return got.first
            Thread.sleep(got.second * 1000)
        }
        return null
    }

    /**
     * An open connection to [mid]'s bytes from [from] (to [to], inclusive, or the end when null),
     * its answer's headers already read. The caller reads and closes it ([HttpURLConnection.disconnect]).
     * Playback the owner watches is use; with [background] (a prefetch nobody watches) it isn't.
     */
    fun media(mid: String, from: Long, to: Long?, background: Boolean = false): HttpsURLConnection {
        require(DeskMath.validMid(mid))
        val c = open("/v1/media/$mid")
        c.setRequestProperty("Range", "bytes=$from-" + (to?.toString() ?: ""))
        if (background) markBackground(c)
        connect(c)
        return c
    }

    /**
     * What the phone said to [request]: its [status], the whole [body] (of a success or an error),
     * the error's [code] (empty on success) and Retry-After in seconds (0 when none was sent).
     */
    class Answer(val status: Int, val body: ByteArray, val code: String, val retryAfterS: Long) {
        val ok: Boolean get() = status in 200..299
        val text: String get() = String(body, Charsets.UTF_8)
    }

    /**
     * 🔧 Any other route of the phone's (`/v1/...`), for the parts built on this link (the mailbox
     * `/v1/events` and `/v1/remote/state` of docs/ROADMAP-5.md §1.3 and §12): [method] `GET`,
     * `POST` or `HEAD`, a JSON [body] for a POST, read for up to [readTimeoutMs] and at most
     * [maxBytes]. A [longWait] answer (a long poll) holds no place among the [MAX_OPENING] while it
     * waits, so pictures and videos never queue behind it. [background] adds [BG_HEADER].
     * Every answer is returned, errors too; only a lost connection throws, or one hung up by
     * another thread through [hold].
     */
    fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        readTimeoutMs: Int = 30_000,
        maxBytes: Int = 64 * 1024,
        longWait: Boolean = false,
        background: Boolean = false,
        hold: Hold? = null,
    ): Answer {
        require(method == "GET" || method == "POST" || method == "HEAD") { "Not a method the phone takes" }
        require(path.startsWith("/v1/") && path.none { it <= ' ' || it == '#' }) { "Not a phone route" }
        require(body == null || method == "POST") { "Only a POST has a body" }
        val c = open(path)
        try {
            c.readTimeout = readTimeoutMs
            c.requestMethod = method
            if (background) markBackground(c)
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.size)
            }
            hold?.connection = c
            if (body != null || longWait) connectOnly(c)
            if (hold != null) {
                if (hold.hungUp) throw IOException("Hung up")
                hold.connected()
            }
            if (body != null) c.outputStream.use { it.write(body) }
            val status = if (longWait || body != null) c.responseCode else { connect(c); c.responseCode }
            val wait = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 3600) ?: 0L
            val stream = if (status >= 400) c.errorStream else if (method == "HEAD") null else c.inputStream
            val bytes = stream?.let { readBytes(it, maxBytes) } ?: ByteArray(0)
            val code = if (status >= 400) runCatching {
                JSONObject(String(bytes, Charsets.UTF_8)).getJSONObject("error").getString("code")
            }.getOrDefault("") else ""
            return Answer(status, bytes, code, wait)
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    /**
     * ✋ A long wait another thread can end: [hangUp] closes its connection, and [request] throws.
     * [connected] is called once the phone is on the line, before its answer comes.
     */
    class Hold(internal val connected: () -> Unit = {}) {
        @Volatile internal var connection: HttpURLConnection? = null
        @Volatile internal var hungUp = false
            private set

        /** Off the main thread: closing a TLS connection may write to it. */
        fun hangUp() {
            hungUp = true
            runCatching { connection?.disconnect() }
        }
    }

    private fun open(path: String): HttpsURLConnection {
        val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        c.sslSocketFactory = factory
        c.hostnameVerifier = verifier
        c.instanceFollowRedirects = false
        c.useCaches = false
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        return c
    }

    private fun <T> call(path: String, setup: (HttpsURLConnection) -> Unit = {}, use: (HttpsURLConnection) -> T): T {
        val c = open(path)
        setup(c)
        try {
            connect(c)
            return use(c)
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    companion object {
        /** Marks work the owner didn't ask for: the phone's `touch` skips it (docs/ROADMAP-5.md §1.9). */
        const val BG_HEADER = "X-VB-Bg"

        private fun markBackground(c: HttpURLConnection) = c.setRequestProperty(BG_HEADER, "1")

        /** The phone asks for at most 2 new connections at a time (§4.2): one holds a place until its answer's headers arrive. */
        const val MAX_OPENING = 2
        private const val THUMB_TRIES = 4
        /** `/unlock` waits up to 60 s for the tap and the phone answers within 65 s (§8.8.2). */
        const val UNLOCK_READ_MS = 75_000
        /** `/changes` answers within 25 s. */
        const val CHANGES_READ_MS = 40_000
        const val PRIVATE = "private"
        private val opening = Semaphore(MAX_OPENING)

        private fun connect(c: HttpURLConnection) {
            opening.acquire()
            try { c.responseCode } finally { opening.release() }
        }

        /** Only the connection and handshake hold a place: for answers that take long to come (the tap, the long poll). */
        private fun connectOnly(c: HttpURLConnection) {
            opening.acquire()
            try { c.connect() } finally { opening.release() }
        }

        private val UNLOCK_HEAD = "{\"v\":1,\"pin\":\"".toByteArray(Charsets.US_ASCII)
        private val UNLOCK_TAIL = "\"}".toByteArray(Charsets.US_ASCII)

        /** `{"v":1,"pin":"<digits>"}` written byte by byte from [pin]: the PIN is never a String. */
        internal fun unlockBody(pin: CharArray): ByteArray {
            val b = ByteArray(UNLOCK_HEAD.size + pin.size + UNLOCK_TAIL.size)
            UNLOCK_HEAD.copyInto(b)
            for (i in pin.indices) b[UNLOCK_HEAD.size + i] = pin[i].code.toByte()
            UNLOCK_TAIL.copyInto(b, UNLOCK_HEAD.size + pin.size)
            return b
        }

        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")

        /** `host` and `port` from what was typed: `192.168.1.20` or `192.168.1.20:39418`. */
        fun splitAddress(typed: String): Pair<String, Int>? {
            val t = typed.trim()
            val host = t.substringBefore(':')
            val port = if (':' in t) t.substringAfter(':').toIntOrNull() ?: return null else DeskMath.PORT
            return if (IPV4.matches(host) && port in 1..65535) host to port else null
        }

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

        fun parseHello(body: String): Hello {
            val o = JSONObject(body)
            val phone = o.optJSONObject("phone")
            val f = o.optJSONArray("features")
            return Hello(
                o.optInt("api"), phone?.optString("name").orEmpty(), phone?.optString("fp").orEmpty(),
                o.optBoolean("paired"), (0 until (f?.length() ?: 0)).map { f!!.optString(it) },
            )
        }

        internal fun error(c: HttpURLConnection): PhoneError {
            val code = runCatching {
                JSONObject(readText(c.errorStream ?: c.inputStream, 4096)).getJSONObject("error").getString("code")
            }.getOrDefault("")
            return PhoneError(c.responseCode, code)
        }

        /** The whole answer; the buffers it went through are zeroed after, so only the returned copy holds it. */
        internal fun readBytes(input: InputStream, max: Int): ByteArray = input.use { s ->
            val out = object : ByteArrayOutputStream() { fun wipe() = buf.fill(0) }
            val buf = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw IOException("Answer too large")
                }
                out.toByteArray()
            } finally {
                buf.fill(0)
                out.wipe()
            }
        }

        internal fun readText(input: InputStream, max: Int): String = readBytes(input, max).let { b -> String(b, Charsets.UTF_8).also { b.fill(0) } }

        /** The fingerprint of the certificate [c]'s answer came over. */
        internal fun seenFp(c: HttpsURLConnection): ByteArray =
            DeskMath.fingerprint((c.serverCertificates.single() as X509Certificate).encoded)
    }

    /**
     * 🤝 Pairing with a phone not known yet (docs/DESK.md §5.2): [look] connects and shows whose
     * certificate the phone sent, for the user to compare with the phone's screen; [pair] then
     * proves the code over a connection pinned to that same certificate.
     */
    class Pairing(
        private val identity: TvIdentity,
        val host: String,
        val port: Int = DeskMath.PORT,
        addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
    ) {
        private val base = baseUrl(host, port, addressAllowed)

        /** The phone as first seen: its fingerprint as sent in TLS, and its reduced hello. */
        class Seen(val phoneFp: ByteArray, val hello: Hello)

        private fun open(path: String, pinned: ByteArray?): HttpsURLConnection {
            val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
            c.sslSocketFactory = TvTls.socketFactory(identity, TvTls.Pinned(pinned))
            c.hostnameVerifier = TvTls.hostnameVerifier(pinned)
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            return c
        }

        /** Connects with any well-formed phone certificate and reads `/v1/hello`. */
        fun look(): Seen {
            val c = open("/v1/hello", null)
            try {
                connect(c)
                val fp = seenFp(c)
                if (c.responseCode != 200) throw error(c)
                val hello = parseHello(readText(c.inputStream, 64 * 1024))
                if (hello.api != DeskMath.API) throw PhoneError(c.responseCode, "api")
                if (!DeskMath.same(DeskMath.unhex(hello.phoneFp), fp)) throw TvTls.NotYourPhone("hello names another certificate")
                return Seen(fp, hello)
            } finally { c.disconnect() }
        }

        /**
         * Sends the proof for [typedCode] (as typed) and checks the phone's. The phone is
         * returned (to be saved and pinned) only when its proof and fingerprint both check out.
         */
        fun pair(seen: Seen, typedCode: String): PairedPhone {
            val code = DeskMath.normalizeCode(typedCode) ?: throw IllegalArgumentException("Not a pairing code")
            val c = open("/v1/pair", seen.phoneFp)
            try {
                val proof = DeskMath.desktopProof(code, seen.phoneFp, identity.fingerprint)
                val body = JSONObject().put("v", 1).put("name", identity.name).put("kind", "tv").put("proof", DeskMath.b64u(proof)).toString().toByteArray()
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
                connect(c)
                val fp = seenFp(c)
                if (c.responseCode != 200) throw error(c)
                val o = JSONObject(readText(c.inputStream, 64 * 1024))
                val phone = o.optJSONObject("phone")
                val expected = DeskMath.phoneProof(code, fp, identity.fingerprint)
                val proofOk = DeskMath.same(DeskMath.unb64u(o.optString("proof")), expected)
                val fpOk = DeskMath.same(DeskMath.unhex(phone?.optString("fp").orEmpty()), fp) && DeskMath.same(fp, seen.phoneFp)
                if (!proofOk || !fpOk) throw TvTls.NotYourPhone("The phone's proof doesn't match")
                return PairedPhone(DeskMath.hex(fp), phone?.optString("name").orEmpty().ifEmpty { "VB Player" }, host, port)
            } finally { c.disconnect() }
        }
    }
}
