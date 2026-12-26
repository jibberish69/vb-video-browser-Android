package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.net.HttpCore
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.Principal
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 📱 A stand-in for the phone's desk server (docs/DESK.md §4-§8) on 127.0.0.1: mutual TLS with
 * its own P-256 certificate, the client certificate required (any well-formed self-signed P-256
 * one, as the phone takes it), and `hello`, `pair`, `library`, `media` and `thumb`; and the M3
 * private area (§8.7 to §8.11): `unlock` (a real and a decoy PIN, a tap that comes, is refused or
 * never comes), `lock`, `changes`, `library?area=private` and private mids under REAL only.
 */
class StubPhone(val code: String = "7Q2K9M4XHT", val id: DesktopIdentity = DesktopIdentity.create()) : Closeable {
    enum class Lie { NONE, BAD_PROOF, OTHER_FP_IN_HELLO, OTHER_FP_IN_PAIR }

    val fp: ByteArray get() = id.fingerprint
    @Volatile var lie = Lie.NONE
    val paired: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    @Volatile var library = """{"area":"public","rev":"r1","videos":[]}"""
    @Volatile var rev = "r1"
    /**
     * When set, the next `/v1/library` request takes it, and waits for it before answering with
     * the library as it was when the request came (an answer still on its way).
     */
    val libraryGate = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
    /** When 0 or more, `/v1/media` sends that many bytes of a file and then nothing more (a phone gone quiet). */
    @Volatile var stallAfter = -1
    /** Paths whose answer sends its headers and a few bytes, then goes quiet (a phone that left the Wi-Fi mid-answer). */
    val stallPaths: MutableSet<String> = java.util.concurrent.CopyOnWriteArraySet()
    /** "METHOD target range" for each request. */
    val requests = CopyOnWriteArrayList<String>()
    /** The proofs the PCs sent (b64u). */
    val proofs = CopyOnWriteArrayList<String>()
    /** The pairing bodies' `kind`. */
    val kinds = CopyOnWriteArrayList<String>()

    /* ---------- M3: the private area ---------- */
    @Volatile var features = listOf("library", "media", "thumb", "changes", "private")
    /** False: a phone from before M3 (its private routes are plain 404s). */
    @Volatile var m3 = true
    @Volatile var realPin = "123456"
    @Volatile var decoyPin = "999999"
    enum class Tap { ALLOW, DENY, NONE }
    enum class Scope { NONE, PENDING, REAL, DECOY }
    @Volatile var tap = Tap.ALLOW
    /** How long after the request the owner taps. */
    @Volatile var tapAfterMs = 100L
    /** How long the phone waits for the tap. */
    @Volatile var confirmMs = 60_000L
    /** When above 0, `/unlock` gets 429 with this Retry-After. */
    @Volatile var backoffS = 0
    /** Retry-After on a wrong PIN (0: none). */
    @Volatile var wrongRetryS = 0
    /** `/unlock` is read and never answered (a phone gone quiet). */
    @Volatile var unlockSilent = false
    @Volatile var idleMs = 60_000L
    @Volatile var changesWaitMs = 25_000L
    @Volatile var privateRev = "p1"
    @Volatile var privateLibrary = """{"area":"private","rev":"p1","generated":1,"videos":[],"playlists":[],"edits":[],"folders":[]}"""
    val emptyRev = "pEmpty0000000000000000"
    val emptyPrivate = """{"area":"private","rev":"$emptyRev","generated":1,"videos":[],"playlists":[],"edits":[],"folders":[]}"""
    val privateFiles = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    /** Each paired certificate's scope (by fp hex). */
    val scopes = java.util.concurrent.ConcurrentHashMap<String, Scope>()
    private val scopeLock = Object()
    /** True: `/lock` answers 503 and changes nothing (a lock that couldn't be sent). */
    @Volatile var lockFails = false
    /** Added to the `until` a 200 sends (a phone whose clock is off from the PC's). */
    @Volatile var untilShiftMs = 0L
    /** When set, every `/v1/thumb` waits for it before answering (pictures stuck on a quiet phone). */
    @Volatile var thumbHold: java.util.concurrent.CountDownLatch? = null
    /** Makes a video's picture at a time (null: a JPEG with nothing in it). */
    @Volatile var picture: ((mid: String, atMs: Long) -> ByteArray)? = null
    /** The `/lock` reasons, as sent. */
    val lockReasons = CopyOnWriteArrayList<String>()
    /** How many `/unlock` requests came. */
    val unlocks = java.util.concurrent.atomic.AtomicInteger()

    fun scopeOf(clientHex: String) = scopes[clientHex] ?: Scope.NONE
    private fun setScope(clientHex: String, s: Scope) = synchronized(scopeLock) {
        if (s != scopes[clientHex]) epochs.merge(clientHex, 1, Int::plus)
        scopes[clientHex] = s; scopeLock.notifyAll()
    }
    /** Each device's scope epoch: moves whenever its scope changes (ROADMAP-5 §0.3). */
    val epochs = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** The phone ends every scope by itself (its own lock, a PIN change, idle, ...). */
    fun endAll() = synchronized(scopeLock) { for (k in scopes.keys) { epochs.merge(k, 1, Int::plus); scopes[k] = Scope.NONE }; scopeLock.notifyAll() }
    /** Something changed on the phone (a `/changes` waiter looks again). */
    fun poke() = synchronized(scopeLock) { scopeLock.notifyAll() }

    /** `/v1/ops` with the phone's rules (ROADMAP-5 §1.2), once [serveOps] is called. */
    @Volatile var opsModel: StubOps? = null

    /** Serves `/v1/ops` over [model]; the stub's public and private libraries are built from it from now on. */
    fun serveOps(model: StubOps = StubOps()): StubOps { opsModel = model; model.publish(this); return model }

    /** `/v1/events` (ROADMAP-5 §1.3), once [serveEvents] is called. */
    @Volatile var events: StubEvents? = null

    fun serveEvents(e: StubEvents = StubEvents()): StubEvents { events = e; return e }

    /** The phone's mailbox: a queue per device, a `run`, and a long poll of [waitMs]. */
    class StubEvents(@Volatile var waitMs: Long = 2_000) {
        @Volatile var run = "run1"
        private var seq = 0L
        private val queues = HashMap<String, ArrayList<String>>() // device → event JSON with its seq first
        private val seqs = HashMap<String, ArrayList<Long>>()
        private val lock = Object()
        /** Every (run, after) a device sent. */
        val polls = CopyOnWriteArrayList<Pair<String, Long>>()

        fun queue(clientHex: String, type: String, body: String) = synchronized(lock) {
            seq++
            queues.getOrPut(clientHex) { ArrayList() } += """{"seq":$seq,"type":"$type","at":$seq,"body":$body}"""
            seqs.getOrPut(clientHex) { ArrayList() } += seq
            lock.notifyAll()
        }

        /** The phone's server starts again: a new run, the queues start empty. */
        fun restart(newRun: String) = synchronized(lock) { run = newRun; queues.clear(); seqs.clear(); lock.notifyAll() }

        fun serve(req: HttpCore.Request, clientHex: String): Reply {
            val q = req.query.split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
            val theirRun = q["run"].orEmpty()
            var after = q["after"]?.toLongOrNull() ?: 0
            polls += theirRun to after
            if (theirRun != run) after = 0
            val until = System.currentTimeMillis() + waitMs
            synchronized(lock) {
                while (true) {
                    val list = queues[clientHex].orEmpty()
                    val ss = seqs[clientHex].orEmpty()
                    // The phone drops what the device has handled.
                    val keep = ss.indices.filter { ss[it] > after }
                    queues[clientHex] = ArrayList(keep.map { list[it] }); seqs[clientHex] = ArrayList(keep.map { ss[it] })
                    val left = until - System.currentTimeMillis()
                    if (keep.isNotEmpty() || left <= 0) {
                        val next = seqs[clientHex]?.lastOrNull() ?: after
                        return Reply.json(200, """{"run":"$run","events":[${queues[clientHex].orEmpty().joinToString(",")}],"next":$next}""")
                    }
                    lock.wait(left)
                }
            }
        }
    }

    /* ---------- routes added by later features' tests ---------- */

    /** A request from a paired PC, as the stub read it (the whole body). */
    class Call(val req: HttpCore.Request, val body: ByteArray, val clientHex: String) {
        val method: String get() = req.method
        val path: String get() = req.path
        val text: String get() = String(body, Charsets.UTF_8)
        fun header(name: String): String? = req.header(name)
        fun query(name: String): String? = req.query.orEmpty().split('&').firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "")
    }

    /** An answer: [status], [headers], [body]; [close] ends the connection after it. */
    class Reply(val status: Int, val body: ByteArray = ByteArray(0), val headers: List<Pair<String, String>> = emptyList(), val close: Boolean = false) {
        fun write(out: OutputStream) {
            val ct = if (body.isNotEmpty() && headers.none { it.first.equals("Content-Type", true) }) listOf("Content-Type" to "application/json; charset=utf-8") else emptyList()
            out.write(HttpCore.head(status, "S", ct + headers + listOf("Content-Length" to "${body.size}", "Cache-Control" to "no-store") + (if (close) listOf("Connection" to "close") else emptyList())))
            out.write(body)
        }
        companion object {
            fun json(status: Int, text: String) = Reply(status, text.toByteArray(Charsets.UTF_8))
            fun error(status: Int, code: String, close: Boolean = false) = Reply(status, """{"error":{"code":"$code","message":"x"}}""".toByteArray(Charsets.UTF_8), close = close)
        }
    }

    /** Tried in order before the stub's own routes, for paired PCs: the first answer that isn't null is sent. */
    val extra = CopyOnWriteArrayList<(Call) -> Reply?>()
    /** Tried with the headers only, before any body byte is read: an answer is sent and the connection closed. */
    val early = CopyOnWriteArrayList<(HttpCore.Request, String) -> Reply?>()
    /** Every request the [extra] routes saw (paired PCs only). */
    val calls = CopyOnWriteArrayList<Call>()

    private val server: SSLServerSocket
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "stub-phone").apply { isDaemon = true } }
    val port: Int get() = server.localPort

    init {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(ServerKeys(id)), arrayOf(AnyP256()), SecureRandom())
        server = (ctx.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
        }
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                pool.execute { runCatching { serve(s as SSLSocket) }; runCatching { s.close() } }
            }
        }, "stub-phone-accept").apply { isDaemon = true }.start()
    }

    fun phone(pinned: ByteArray = fp) = PairedPhone(DeskMath.hex(pinned), "VB-TEST", "127.0.0.1", port)

    private fun serve(s: SSLSocket) {
        s.soTimeout = 10_000
        s.startHandshake()
        val clientFp = DeskMath.fingerprint(s.session.peerCertificates[0].encoded)
        val input = BufferedInputStream(s.inputStream)
        val out = s.outputStream
        while (true) {
            val req = HttpCore.readRequest(input) ?: return
            requests += "${req.method} ${req.target} ${req.header("Range") ?: "-"}"
            val clientHex = DeskMath.hex(clientFp)
            // A route that answers from the headers alone (and closes, never reading the body).
            if (clientHex in paired) for (h in early) {
                val reply = h(req, clientHex) ?: continue
                reply.write(out); out.flush(); return
            }
            val len = req.header("Content-Length")?.toLongOrNull() ?: 0
            if (len > MAX_STUB_BODY) return
            val body = ByteArray(len.toInt()).also { var o = 0; while (o < len) { val n = input.read(it, o, len.toInt() - o); if (n < 0) return; o += n } }
            if (req.path in stallPaths) {
                out.write(HttpCore.head(200, "OK", listOf("Content-Type" to "application/json", "Content-Length" to "100")))
                out.write("{\"a\":".toByteArray())
                out.flush()
                Thread.sleep(30_000)
                return
            }
            if (clientHex in paired) {
                val call = Call(req, body, clientHex)
                calls += call
                val reply = extra.firstNotNullOfOrNull { it(call) }
                if (reply != null) { reply.write(out); out.flush(); if (reply.close) return else continue }
            }
            route(req, String(body, Charsets.UTF_8), clientHex, clientFp, out)
            out.flush()
        }
    }

    private fun route(req: HttpCore.Request, body: String, clientHex: String, clientFp: ByteArray, out: OutputStream) {
        val isPaired = clientHex in paired
        val path = req.path
        when {
            path == "/v1/hello" -> {
                val shownFp = if (lie == Lie.OTHER_FP_IN_HELLO) DeskMath.hex(DeskMath.sha256("other".toByteArray())) else DeskMath.hex(fp)
                val fs = features.joinToString(",") { "\"$it\"" }
                json(out, 200, if (isPaired) """{"api":1,"app":"VB Player","phone":{"name":"VB-TEST","fp":"$shownFp"},"paired":true,"features":[$fs]}"""
                else """{"api":1,"phone":{"name":"VB-TEST","fp":"$shownFp"},"paired":false,"features":[]}""")
            }
            path == "/v1/pair" && req.method == "POST" -> {
                val proof = J.parse(body)?.get("proof")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                proofs += proof.orEmpty()
                kinds += J.parse(body)?.get("kind")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty()
                if (!DeskMath.checkDesktopProof(proof, code, fp, clientFp)) return json(out, 403, """{"error":{"code":"pair_failed","message":"Pairing failed"}}""")
                paired += clientHex
                val back = if (lie == Lie.BAD_PROOF) ByteArray(32) else DeskMath.phoneProof(code, fp, clientFp)
                val shownFp = if (lie == Lie.OTHER_FP_IN_PAIR) DeskMath.hex(DeskMath.sha256("other".toByteArray())) else DeskMath.hex(fp)
                json(out, 200, """{"v":1,"proof":"${DeskMath.b64u(back)}","phone":{"name":"VB-TEST","fp":"$shownFp"},"device":{"id":"dev1"}}""")
            }
            !isPaired -> json(out, 401, """{"error":{"code":"not_paired","message":"Not paired"}}""")
            !m3 && (path == "/v1/unlock" || path == "/v1/lock" || path == "/v1/changes") -> error(out, 404, "not_found")
            path == "/v1/unlock" && req.method == "POST" -> unlock(body, clientHex, out)
            path == "/v1/lock" && req.method == "POST" && lockFails -> error(out, 503, "busy")
            path == "/v1/lock" && req.method == "POST" -> {
                setScope(clientHex, Scope.NONE)
                lockReasons += J.parse(body)?.get("reason")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty()
                out.write(HttpCore.head(204, "No Content", listOf("Content-Length" to "0", "Cache-Control" to "no-store")))
            }
            path == "/v1/changes" -> changes(req, clientHex, out)
            path == "/v1/events" && events != null -> events!!.serve(req, clientHex).write(out)
            path == "/v1/ops" && req.method == "POST" && opsModel != null -> opsModel!!.serve(this, body, clientHex, scopeOf(clientHex), epochs[clientHex] ?: 0).write(out)
            path == "/v1/library" && req.query == "area=private" -> when (scopeOf(clientHex)) {
                Scope.REAL -> if (req.header("If-None-Match") == "\"$privateRev\"") {
                    out.write(HttpCore.head(304, "Not Modified", listOf("ETag" to "\"$privateRev\"", "Content-Length" to "0")))
                } else json(out, 200, privateLibrary)
                Scope.DECOY -> if (req.header("If-None-Match") == "\"$emptyRev\"") {
                    out.write(HttpCore.head(304, "Not Modified", listOf("ETag" to "\"$emptyRev\"", "Content-Length" to "0")))
                } else json(out, 200, emptyPrivate)
                else -> json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
            }
            path == "/v1/library" -> {
                val heldRev = rev
                val held = library
                libraryGate.getAndSet(null)?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                if (req.query != "area=public") return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                if (req.header("If-None-Match") == "\"$heldRev\"") {
                    out.write(HttpCore.head(304, "Not Modified", listOf("ETag" to "\"$heldRev\"", "Content-Length" to "0")))
                } else json(out, 200, held)
            }
            path.startsWith("/v1/media/") -> {
                val mid = path.removePrefix("/v1/media/")
                val data = files[mid] ?: privateFiles[mid]?.takeIf { scopeOf(clientHex) == Scope.REAL }
                    ?: return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                val quiet = stallAfter
                if (quiet >= 0 && req.method != "HEAD") {
                    out.write(HttpCore.head(200, "OK", listOf("Content-Type" to "video/mp4", "Content-Length" to "${data.size}")))
                    out.write(data, 0, minOf(quiet, data.size))
                    out.flush()
                    Thread.sleep(30_000)
                    return
                }
                val src = object : HttpCore.Source {
                    override val size = data.size.toLong()
                    override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                        if (pos >= data.size) return -1
                        val n = minOf(len.toLong(), data.size - pos).toInt()
                        System.arraycopy(data, pos.toInt(), buf, 0, n)
                        return n
                    }
                    override fun close() {}
                }
                HttpCore.serveRange(out, src, req.header("Range"), "video/mp4", req.method == "HEAD")
            }
            path.startsWith("/v1/thumb/") -> {
                thumbHold?.await(30, java.util.concurrent.TimeUnit.SECONDS)
                val mid = path.removePrefix("/v1/thumb/").substringBefore('?')
                if (files[mid] == null && (privateFiles[mid] == null || scopeOf(clientHex) != Scope.REAL)) {
                    return json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
                }
                val atMs = req.query.orEmpty().split('&').firstOrNull { it.startsWith("atMs=") }?.drop(5)?.toLongOrNull() ?: -1
                val jpeg = picture?.invoke(mid, atMs) ?: byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
                out.write(HttpCore.head(200, "OK", listOf("Content-Type" to "image/jpeg", "Content-Length" to "${jpeg.size}")))
                out.write(jpeg)
            }
            else -> json(out, 404, """{"error":{"code":"not_found","message":"Not found"}}""")
        }
    }

    private fun unlock(body: String, clientHex: String, out: OutputStream) {
        unlocks.incrementAndGet()
        if (backoffS > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$backoffS"))
        if (unlockSilent) { Thread.sleep(20_000); return }
        val pin = J.parse(body)?.get("pin")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?: return error(out, 400, "bad_request")
        if (scopeOf(clientHex) == Scope.PENDING) return error(out, 409, "unlock_pending")
        val kind = when (pin) { realPin -> Scope.REAL; decoyPin -> Scope.DECOY; else -> null }
        if (kind == null) {
            Thread.sleep(200)
            return error(out, 403, "wrong_pin", if (wrongRetryS > 0) listOf("Retry-After" to "$wrongRetryS") else emptyList())
        }
        setScope(clientHex, Scope.PENDING)
        val start = System.currentTimeMillis()
        val tapAt = start + tapAfterMs
        val deadline = start + confirmMs
        synchronized(scopeLock) {
            while (scopeOf(clientHex) == Scope.PENDING) {
                val now = System.currentTimeMillis()
                if (now >= deadline || (tap != Tap.NONE && now >= tapAt)) break
                scopeLock.wait(minOf(deadline, if (tap != Tap.NONE) tapAt else deadline) - now)
            }
        }
        val now = System.currentTimeMillis()
        if (scopeOf(clientHex) != Scope.PENDING || now >= deadline || tap != Tap.ALLOW) {
            setScope(clientHex, Scope.NONE)
            return error(out, 403, "not_confirmed")
        }
        setScope(clientHex, kind)
        json(out, 200, """{"scope":"private","until":${System.currentTimeMillis() + 7_200_000 + untilShiftMs},"idleMs":$idleMs}""")
    }

    private fun changes(req: HttpCore.Request, clientHex: String, out: OutputStream) {
        val q = req.query.orEmpty().split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val since = q["since"] ?: return error(out, 400, "bad_request")
        val privateSince = q["privateSince"].orEmpty()
        val open = q["open"] == "1"
        val until = System.currentTimeMillis() + changesWaitMs
        synchronized(scopeLock) {
            while (true) {
                val sc = scopeOf(clientHex)
                val inScope = sc == Scope.REAL || sc == Scope.DECOY
                val privRev = when (sc) { Scope.REAL -> privateRev; Scope.DECOY -> emptyRev; else -> "" }
                val left = until - System.currentTimeMillis()
                if (rev != since || (inScope && privRev != privateSince) || (open && !inScope) || left <= 0) {
                    return json(out, 200, """{"rev":"$rev","privateRev":"$privRev","locked":${!inScope}}""")
                }
                scopeLock.wait(minOf(left, 100))
            }
        }
    }

    private fun error(out: OutputStream, code: Int, what: String, headers: List<Pair<String, String>> = emptyList()) {
        val b = """{"error":{"code":"$what","message":"x"}}""".toByteArray(Charsets.UTF_8)
        out.write(HttpCore.head(code, "S", listOf("Content-Type" to "application/json; charset=utf-8", "Content-Length" to "${b.size}") + headers))
        out.write(b)
    }

    private fun json(out: OutputStream, code: Int, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        out.write(HttpCore.head(code, "S", listOf("Content-Type" to "application/json; charset=utf-8", "Content-Length" to "${b.size}", "Cache-Control" to "no-store")))
        out.write(b)
    }

    override fun close() { runCatching { server.close() }; pool.shutdownNow() }

    companion object { const val MAX_STUB_BODY = 64L * 1024 * 1024 }

    private class ServerKeys(private val id: DesktopIdentity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("phone")
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = if (keyType == null || keyType.startsWith("EC")) "phone" else null
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = chooseServerAlias(keyType, issuers, null)
        override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
        override fun getPrivateKey(alias: String?) = id.key
    }

    /** The phone's client check (§4.1): one self-signed P-256 certificate; who it is is decided per request. */
    private class AnyP256 : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val c = chain?.singleOrNull() ?: throw CertificateException("one")
            if (!DeskMath.isP256(c.publicKey)) throw CertificateException("p256")
            c.verify(c.publicKey)
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkClientTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw CertificateException("server only")
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
}
