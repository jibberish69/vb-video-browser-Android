package app.videobrowser.tv

import app.videobrowser.player.desk.DerCert
import app.videobrowser.player.desk.DeskMath
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🧪 A stand-in for the phone's desk server on 127.0.0.1: mutual TLS with its own P-256
 * certificate (client certificate required), one request per connection, answers from [answer].
 */
class FakePhone(private val answer: (Request) -> Response) : AutoCloseable {
    class Request(val method: String, val path: String, val headers: Map<String, String>, val clientFp: String?, val body: ByteArray = ByteArray(0)) {
        val text: String get() = String(body, Charsets.UTF_8)
        /** Marked as work the owner didn't ask for (`X-VB-Bg: 1`, docs/ROADMAP-5.md §1.9). Header names are kept lower-case. */
        val background: Boolean get() = headers[PhoneLink.BG_HEADER.lowercase()] == "1"
    }
    class Response(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap(),
                   /** Promises more bytes than it has and never sends them: a video still loading. */
                   val stall: Boolean = false) {
        constructor(status: Int, text: String, type: String = "application/json; charset=utf-8") :
            this(status, text.toByteArray(), mapOf("Content-Type" to type))
    }

    val requests = CopyOnWriteArrayList<Request>()
    private val cert: X509Certificate
    private val server: ServerSocket
    private val ctx: SSLContext
    val fp: ByteArray
    val port: Int get() = server.localPort

    init {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val der = DerCert.build(kp.public.encoded, "VB-TEST", DerCert.serial(), System.currentTimeMillis() - DerCert.DAY) { tbs ->
            Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
        }
        cert = TvIdentity.parse(der)
        fp = DeskMath.fingerprint(der)
        val keys = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("p")
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = "p"
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = "p"
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = kp.private
        }
        // As the phone: any one self-signed P-256 client certificate finishes the handshake.
        val trust = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val c = chain?.singleOrNull() ?: throw java.security.cert.CertificateException("one")
                if (!DeskMath.isP256(c.publicKey)) throw java.security.cert.CertificateException("p256")
                c.verify(c.publicKey)
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw java.security.cert.CertificateException()
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(trust), SecureRandom()) }
        // A plain listener, each socket wrapped in TLS after accept() (as the phone's DeskServer does).
        server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        Thread({ loop() }, "fake-phone").apply { isDaemon = true }.start()
    }

    private fun loop() {
        while (!server.isClosed) {
            val raw = try { server.accept() } catch (_: SocketException) { return }
            val s = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
            s.useClientMode = false
            s.needClientAuth = true
            Thread({ serve(s) }, "fake-phone-conn").apply { isDaemon = true }.start()
        }
    }

    private fun serve(s: SSLSocket) = s.use {
        runCatching {
            s.startHandshake()
            val clientFp = runCatching { DeskMath.hex(DeskMath.fingerprint((s.session.peerCertificates.single() as X509Certificate).encoded)) }.getOrNull()
            val input = BufferedInputStream(s.inputStream)
            val lines = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return@use
            val (method, path) = lines[0].split(' ').let { it[0] to it[1] }
            val headers = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val body = headers["content-length"]?.toIntOrNull()?.let { n -> input.readNBytes(n) } ?: ByteArray(0)
            val req = Request(method, path, headers, clientFp, body)
            requests += req
            val r = answer(req)
            val out = s.outputStream
            val head = StringBuilder("HTTP/1.1 ${r.status} X\r\n")
            r.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
            head.append("Cache-Control: no-store\r\nContent-Length: ${r.body.size + if (r.stall) 100_000 else 0}\r\nConnection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            if (method != "HEAD") out.write(r.body)
            out.flush()
            // Until the TV hangs up.
            if (r.stall) while (input.read() >= 0) Unit
        }
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8.name())
            if (c == '\n'.code) return b.toString(Charsets.UTF_8.name()).trimEnd('\r')
            b.write(c)
        }
    }

    /** A paired phone record for this server, pinned to [pin] (its own fingerprint unless given). */
    fun phone(pin: ByteArray = fp) = PairedPhone(DeskMath.hex(pin), "VB-TEST", "127.0.0.1", port)

    override fun close() { server.close() }

    companion object {
        /** Tests talk to loopback; the real app allows only home-network addresses. */
        val loopbackOk: (InetAddress) -> Boolean = { it.isLoopbackAddress }

        fun hello(fp: ByteArray) =
            """{"api":1,"app":"VB Player","phone":{"name":"VB-TEST","fp":"${DeskMath.hex(fp)}"},"paired":true,"features":["library","media","thumb"]}"""
    }
}

/**
 * 🧪 The stand-in phone with the M3 routes (docs/DESK.md §8.8 to §8.11): `/unlock` with a real and
 * a decoy PIN and a pretend tap ([tap]), `/lock`, `/changes`, `library?area=private`, and private
 * mids that answer only under a REAL scope. The decoy gets the empty private view, exactly as a
 * REAL scope over an empty private area does.
 *
 * As the phone's `touch` does (docs/ROADMAP-5.md §1.9), a request marked `X-VB-Bg: 1` is never
 * counted as use. With [offerRemote] it has the mailbox and takes the remote's state
 * (docs/ROADMAP-5.md §12). Routes it doesn't know go to [more] first, then answer 404.
 */
class M3Phone(
    /** The private library a REAL scope reads. */
    @Volatile var privateLib: String = PRIVATE_LIB,
    @Volatile var publicLib: String = PUBLIC_LIB,
) : AutoCloseable {
    enum class Tap { ALLOW, DENY, NONE }

    @Volatile var realPin = "2468"
    @Volatile var decoyPin = "1357"
    @Volatile var tap = Tap.ALLOW
    /** Retry-After on a wrong PIN (0: none). */
    @Volatile var wrongRetryAfter = 0
    /** Answer every /unlock with 429 and this Retry-After (0: don't). */
    @Volatile var limitedFor = 0
    @Volatile var idleMs = 60_000L
    /** What `/v1/hello` offers. */
    @Volatile var features = listOf("library", "media", "thumb", "changes", "private")
    /** Asked before every route: an answer that replaces the usual one (a 503 while busy), or null for the usual one. */
    @Volatile var first: ((FakePhone.Request) -> FakePhone.Response?)? = null
    /** Routes this stand-in doesn't know: an answer, or null for its own 404. */
    @Volatile var more: ((FakePhone.Request) -> FakePhone.Response?)? = null
    /** How many requests the phone counted as use, and how many it didn't because they were marked background. */
    val touches = java.util.concurrent.atomic.AtomicInteger()
    val backgroundSkips = java.util.concurrent.atomic.AtomicInteger()
    /**
     * The phone's clock for its idle timer: it ends a scope [idleMs] after the last request it
     * counts as use (the unlock, a private library, a private picture or video), as DeskScopes
     * does. Real time unless a test hands it the TV's (Robolectric's) clock.
     */
    @Volatile var clock: () -> Long = { System.currentTimeMillis() }
    /** When the phone last counted a request as use. */
    @Volatile var touchedAt = 0L
        private set
    /** How long a /changes waits for something to happen. */
    @Volatile var changesWaitMs = 400L
    /** none, pending, real or decoy. */
    @Volatile var scope = "none"
        private set
    val locks = CopyOnWriteArrayList<String>()
    val unlockBodies = CopyOnWriteArrayList<String>()
    private val gate = Object()
    val fake = FakePhone(::answer)

    fun link() = PhoneLink(TvIdentity.software(), fake.phone(), FakePhone.loopbackOk)

    /** The phone ends the scope itself (its owner locked it, idle, the 2 h cap). */
    fun endScope() = synchronized(gate) { scope = "none"; gate.notifyAll() }

    /** As if the PIN and the tap had happened: [kind] is real or decoy. */
    fun openScope(kind: String) = synchronized(gate) { scope = kind; touchedAt = clock(); gate.notifyAll() }

    /** Open, unless the idle timer ran out (which ends the scope, as `IDLE`). */
    private fun open(): Boolean = synchronized(gate) {
        val o = scope == "real" || scope == "decoy"
        if (o && clock() - touchedAt >= idleMs) { scope = "none"; gate.notifyAll(); false } else o
    }

    /** Counts [r] as use, unless it is marked background. */
    private fun touch(r: FakePhone.Request) {
        if (r.background) { backgroundSkips.incrementAndGet(); return }
        touches.incrementAndGet()
        touchedAt = clock()
    }

    private fun privateBody(): String = if (scope == "decoy") EMPTY_PRIVATE else privateLib

    private fun revOf(body: String) = Regex(""""rev":"([^"]*)"""").find(body)!!.groupValues[1]

    private fun privateMids(): Set<String> = Regex(""""mid":"([A-Za-z0-9_-]{22})"""").findAll(privateLib).map { it.groupValues[1] }.toSet()

    private fun notFound() = FakePhone.Response(404, """{"error":{"code":"not_found","message":"Not found"}}""")

    private fun answer(r: FakePhone.Request): FakePhone.Response = first?.invoke(r) ?: when {
        r.path == "/v1/hello" -> FakePhone.Response(200,
            """{"api":1,"app":"VB Player","phone":{"name":"VB-TEST","fp":"${DeskMath.hex(fake.fp)}"},"paired":true,"features":[${features.joinToString(",") { "\"$it\"" }}]}""")
        r.path == "/v1/library?area=public" -> FakePhone.Response(200, publicLib)
        r.path == "/v1/library?area=private" -> if (open()) { touch(r); FakePhone.Response(200, privateBody()) } else notFound()
        r.path == "/v1/unlock" && r.method == "POST" -> unlock(r)
        r.path == "/v1/lock" && r.method == "POST" -> {
            locks += runCatching { JSONObject(r.text).optString("reason") }.getOrDefault("")
            endScope()
            FakePhone.Response(204)
        }
        r.path.startsWith("/v1/changes?") -> changes()
        r.path.startsWith("/v1/thumb/") -> {
            val mid = r.path.removePrefix("/v1/thumb/").substringBefore('?')
            if (mid in privateMids() && (!open() || scope != "real")) notFound()
            else { if (mid in privateMids()) touch(r); FakePhone.Response(200, JPEG, mapOf("Content-Type" to "image/jpeg")) }
        }
        r.path.startsWith("/v1/media/") -> {
            val mid = r.path.removePrefix("/v1/media/")
            if (mid in privateMids() && (!open() || scope != "real")) notFound()
            else if (stallMedia) { if (mid in privateMids()) touch(r); FakePhone.Response(200, ByteArray(0), mapOf("Content-Type" to "video/mp4"), stall = true) }
            else if (mid in privateMids()) { touch(r); FakePhone.Response(206, ByteArray(1024), mapOf("Content-Type" to "video/mp4", "Content-Range" to "bytes 0-1023/1024")) }
            else FakePhone.Response(206, ByteArray(1024), mapOf("Content-Type" to "video/mp4", "Content-Range" to "bytes 0-1023/1024"))
        }
        r.method == "GET" && r.path.startsWith("/v1/events?") && "events" in features -> events(r)
        r.method == "POST" && r.path == "/v1/remote/state" && "remote" in features -> state(r)
        else -> more?.invoke(r) ?: notFound()
    }

    private fun unlock(r: FakePhone.Request): FakePhone.Response {
        unlockBodies += r.text
        if (limitedFor > 0) return FakePhone.Response(429, """{"error":{"code":"rate_limited","message":"Too many requests"}}""").with("Retry-After", "$limitedFor")
        val pin = JSONObject(r.text).getString("pin")
        val kind = when (pin) { realPin -> "real"; decoyPin -> "decoy"; else -> null }
        if (kind == null) {
            val res = FakePhone.Response(403, """{"error":{"code":"wrong_pin","message":"Wrong PIN"}}""")
            return if (wrongRetryAfter > 0) res.with("Retry-After", "$wrongRetryAfter") else res
        }
        synchronized(gate) {
            if (scope == "pending") return FakePhone.Response(409, """{"error":{"code":"unlock_pending","message":"Already waiting"}}""")
            scope = "pending"
            gate.notifyAll()
            when (tap) {
                Tap.ALLOW -> { scope = kind; touchedAt = clock(); gate.notifyAll() }
                Tap.DENY -> { scope = "none"; gate.notifyAll() }
                Tap.NONE -> {
                    val until = System.currentTimeMillis() + 15_000
                    while (scope == "pending" && System.currentTimeMillis() < until) gate.wait(50)
                    if (scope == "pending") scope = "none"
                }
            }
            if (scope != kind) return FakePhone.Response(403, """{"error":{"code":"not_confirmed","message":"Not confirmed"}}""")
        }
        return FakePhone.Response(200, """{"scope":"private","until":${System.currentTimeMillis() + 7_200_000},"idleMs":$idleMs}""")
    }

    private fun changes(): FakePhone.Response {
        synchronized(gate) {
            val was = scope
            val until = System.currentTimeMillis() + changesWaitMs
            while (scope == was && open() && System.currentTimeMillis() < until) gate.wait(20)
        }
        val o = open()
        return FakePhone.Response(200, """{"rev":"${revOf(publicLib)}","privateRev":"${if (o) revOf(privateBody()) else ""}","locked":${!o}}""")
    }

    /* ---------- 📱 the phone as the remote (docs/ROADMAP-5.md §1.3 and §12) ---------- */

    private class Event(val seq: Long, val type: String, val body: String)

    /** The mailbox's run; another one is the phone's server started again. */
    @Volatile var run = "k2V9xQe1aYc"
    private val mail = ArrayList<Event>()
    private var seq = 40L
    /** How long an empty `/events` waits. */
    @Volatile var eventsWaitMs = 25_000L
    /** How many `/events` were asked, and how many wait now. */
    val eventsAsked = java.util.concurrent.atomic.AtomicInteger()
    val eventsWaiting = java.util.concurrent.atomic.AtomicInteger()
    /** Every state the TV sent, with when it came (ms, a clock that never jumps). */
    val states = CopyOnWriteArrayList<Pair<Long, JSONObject>>()
    /** Answers this many `/remote/state` with 503 first. */
    val stateBusy = java.util.concurrent.atomic.AtomicInteger()

    /** Videos never finish loading (no error either, as there would be for bytes that are no video). */
    @Volatile var stallMedia = false

    /** Offers `events` and `remote`, as a phone with item 10 does. */
    fun offerRemote() = apply { features = features + listOf("events", "remote") }

    /** Queues an event for the TV: its wait is answered at once. Gives its seq. */
    fun send(type: String, body: String): Long = synchronized(gate) {
        mail += Event(++seq, type, body)
        gate.notifyAll()
        seq
    }

    /** As the phone's server started again: a new run, its numbers from 1. */
    fun restart(newRun: String) = synchronized(gate) { run = newRun; seq = 0; mail.clear() }

    /** How many events the TV hasn't said it handled. */
    fun mailLeft(): Int = synchronized(gate) { mail.size }

    private fun events(r: FakePhone.Request): FakePhone.Response {
        val q = r.path.substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        eventsAsked.incrementAndGet()
        synchronized(gate) {
            // A restart during the wait counts too: the client's `run` is an old one from then on.
            fun after() = if (q["run"] == run) q["after"]?.toLongOrNull() ?: 0L else 0L
            mail.removeAll { it.seq <= after() }
            val until = System.currentTimeMillis() + eventsWaitMs
            eventsWaiting.incrementAndGet()
            while (mail.none { it.seq > after() } && System.currentTimeMillis() < until) gate.wait(20)
            eventsWaiting.decrementAndGet()
            val list = mail.filter { it.seq > after() }
            return FakePhone.Response(200, """{"run":"$run","events":[${list.joinToString(",") {
                """{"seq":${it.seq},"type":"${it.type}","at":1765800000000,"body":${it.body}}"""
            }}],"next":${list.lastOrNull()?.seq ?: after()}}""")
        }
    }

    private fun state(r: FakePhone.Request): FakePhone.Response {
        if (r.body.size > 4096) return FakePhone.Response(413, "{}")
        if (stateBusy.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) return FakePhone.Response(503, """{"error":{"code":"busy"}}""")
        states += System.nanoTime() / 1_000_000 to JSONObject(r.text)
        return FakePhone.Response(204)
    }

    override fun close() { endScope(); fake.close() }

    companion object {
        const val PUBLIC_MID = "Qn3bxyE-wyekfeUpTkrqRB"
        const val PRIVATE_MID = "pT0wq2vX8sY1nC4dE5fG6h"
        val PUBLIC_LIB = """{"area":"public","rev":"pubR1","videos":[{"mid":"$PUBLIC_MID","name":"holiday.mp4","durationMs":93000,
            "clips":[{"id":"a1","start":1000,"end":5000,"on":true,"name":"Jump"}]}]}"""
        val PRIVATE_LIB = """{"area":"private","rev":"privR1","generated":1765800000000,"videos":[
            {"mid":"$PRIVATE_MID","name":"trip.mp4","durationMs":61000,"width":1920,"height":1080,
             "clips":[{"id":"p1","start":2000,"end":6000,"on":true,"name":"Dive"}],"marks":[],"removals":[],"vaultFolder":"Trips"}],
            "playlists":[],"edits":[],"folders":["Trips"]}"""
        /** What the decoy PIN gets, and a REAL scope over an empty private area: the same bytes but `generated`. */
        val EMPTY_PRIVATE = """{"area":"private","rev":"privEmpty","generated":1765800000000,"videos":[],"playlists":[],"edits":[],"folders":[]}"""
        /** A real 16x9 JPEG, as the phone sends. */
        val JPEG: ByteArray = java.util.Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCAAJABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDLoooriPpj/9k=",
        )
    }
}

private fun FakePhone.Response.with(name: String, value: String) = FakePhone.Response(status, body, headers + (name to value))
