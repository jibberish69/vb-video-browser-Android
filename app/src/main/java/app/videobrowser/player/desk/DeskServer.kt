package app.videobrowser.player.desk

import app.videobrowser.player.BuildConfig
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.net.BridgeMath
import app.videobrowser.player.net.HttpCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🖥 The phone's side of VB Desk (docs/DESK.md): a TLS server on the home Wi-Fi that PCs reach
 * with their own certificate. A paired PC gets the PUBLIC library, its videos (whole or in part)
 * and their pictures. Every private video answers exactly like one that doesn't exist. Nothing is
 * logged per request.
 */
class DeskServer(
    private val identity: DeskIdentity,
    private val pairing: DeskPairing,
    private val library: Library,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What the server reads from the phone (swapped out in tests). */
    interface Library {
        /** The public view now, or null when it can't be had yet (503). */
        fun snapshot(): DeskSnapshot.Public?
        /** Is this video still public right now (checked again on every request and while streaming)? */
        fun isPublic(ref: VideoRef): Boolean
        fun open(ref: VideoRef): HttpCore.Source?
        /** A JPEG of the video's frame at [atMs] (-1: its poster), [w] wide; null when no frame can be read. */
        fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray?
        /** Told whenever saved data changes (a video hidden, say). */
        fun addListener(l: () -> Unit)
        fun removeListener(l: () -> Unit)
    }

    /**
     * May this peer connect? The Wi-Fi's own subnet only, never any of this phone's own addresses
     * (tests on one computer swap it).
     */
    var peerCheck: (peer: InetAddress, self: InetAddress) -> Boolean =
        { peer, self -> DeskMath.peerAllowed(peer, self, prefix, DeskMath.ownAddresses()) }
    /** How long the whole TLS handshake may take (shorter in tests). */
    internal var handshakeMs: Long = DeskMath.HANDSHAKE_MS.toLong()
    /** True while a paired PC has a connection open (the service holds the Wi-Fi awake then). */
    var onActive: ((Boolean) -> Unit)? = null

    @Volatile private var server: ServerSocket? = null
    /** The bound address's subnet, in bits. */
    @Volatile private var prefix = 24
    /** Set by [stop], under the [conns] lock: no connection is taken after it. */
    private var stopped = true
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "vb-desk").apply { isDaemon = true } }
    /** Closes a connection whose handshake runs past [handshakeMs], however slowly its bytes come. */
    private val deadlines = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-desk-deadline").apply { isDaemon = true } }
    private val ctx: SSLContext = SSLContext.getInstance("TLS").apply {
        init(arrayOf(identity.keyManager()), arrayOf(ClientCerts), SecureRandom())
        serverSessionContext.sessionTimeout = 600
    }

    private class Conn(val socket: Socket, val peer: String) {
        /** Still in the TLS handshake: counted apart, so strangers can't take paired PCs' places. */
        @Volatile var shaking = true
        @Volatile var ssl: SSLSocket? = null
        @Volatile var fp: String? = null
        @Volatile var paired = false
    }
    private val conns = ConcurrentHashMap.newKeySet<Conn>()
    private val pairedOpen = AtomicInteger()
    private val pairLimit = DeskMath.Window(5, clock = clock)
    private val pairLimitAll = DeskMath.Window(20, clock = clock)
    private val unpairedLimit = DeskMath.Window(60, clock = clock)
    private val helloLimit = DeskMath.Window(60, clock = clock)
    private val acceptLimit = DeskMath.Window(DeskMath.MAX_ACCEPTS_PER_MINUTE, clock = clock)
    /** Pictures being made now: each decodes a frame, so only a couple at once. */
    private val thumbs = Semaphore(DeskMath.MAX_THUMBS)

    /** A PC's last library answer and the public view it was made from: its media ids are looked up in it. */
    private class Encoded(val from: DeskSnapshot.Public, val snap: DeskSnapshot.Snapshot)
    private val snapshots = ConcurrentHashMap<String, Encoded>()
    /** The public view, kept until saved data or the media library changes (or [CACHE_MS] passes); one build at a time. */
    private val buildLock = Any()
    private var cached: DeskSnapshot.Public? = null
    private var cachedChanges = -1
    private var cachedAt = 0L
    private val changes = AtomicInteger()
    private val onChange: () -> Unit = { changes.incrementAndGet() }
    private val onForget: (String) -> Unit = { fp -> dropDevice(fp) }

    val port: Int get() = server?.localPort ?: -1
    val running: Boolean get() = server?.isClosed == false

    /** Listens on [bind] (the Wi-Fi address, its subnet [prefix] bits) only. Throws when the port is taken. */
    @Synchronized
    fun start(bind: InetAddress, port: Int = DeskMath.PORT, prefix: Int = 24) {
        if (running) return
        val s = ServerSocket()
        s.reuseAddress = true
        try { s.bind(InetSocketAddress(bind, port), 50) } catch (e: Exception) { runCatching { s.close() }; throw e }
        this.prefix = prefix
        synchronized(conns) { server = s; stopped = false }
        library.addListener(onChange)
        pairing.forgetListeners += onForget
        Thread({ acceptLoop(s, bind) }, "vb-desk-accept").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        // Under the same lock the accept loop adds with: a socket accepted just now is refused, not served.
        val open = synchronized(conns) { stopped = true; server = null; ArrayList(conns) }
        library.removeListener(onChange)
        pairing.forgetListeners -= onForget
        open.forEach { close(it) }
        snapshots.clear()
        synchronized(buildLock) { cached = null }
    }

    private fun acceptLoop(s: ServerSocket, self: InetAddress) {
        while (!s.isClosed) {
            val c = runCatching { s.accept() }.getOrNull() ?: continue
            val peer = c.inetAddress
            // Refused before any TLS: no bytes sent.
            if (!peerCheck(peer, self)) { runCatching { c.setSoLinger(true, 0); c.close() }; continue }
            val conn = Conn(c, peer.hostAddress ?: "")
            if (acceptLimit.take(conn.peer) > 0) { runCatching { c.close() }; continue }
            val ok = synchronized(conns) {
                // Only a few at once may still be in the handshake: paired PCs' open connections aren't counted against them.
                val shaking = conns.filter { it.shaking }
                (!stopped && server === s && shaking.size < DeskMath.MAX_HANDSHAKES &&
                    shaking.count { it.peer == conn.peer } < DeskMath.MAX_HANDSHAKES_PER_PEER).also { if (it) conns += conn }
            }
            if (!ok) { runCatching { c.close() }; continue }
            pool.execute {
                try { serve(conn) } catch (_: Exception) {} finally { close(conn) }
            }
        }
    }

    private fun close(conn: Conn) {
        val was = conns.remove(conn)
        runCatching { conn.ssl?.close() }
        runCatching { conn.socket.close() }
        if (was && conn.paired && pairedOpen.decrementAndGet() == 0 && !isStopped()) runCatching { onActive?.invoke(false) }
    }

    private fun isStopped() = synchronized(conns) { stopped }

    /** A PC forgotten: its connections close and its TLS sessions end at once. */
    private fun dropDevice(fp: String) {
        conns.filter { it.fp == fp }.forEach { c ->
            runCatching { c.ssl?.session?.invalidate() }
            close(c)
        }
        snapshots.keys.toList().forEach { id -> if (pairing.devices().none { it.id == id }) snapshots.remove(id) }
    }

    private fun serve(conn: Conn) {
        val raw = conn.socket
        raw.soTimeout = handshakeMs.toInt()
        // A deadline for the whole handshake: the read timeout alone restarts with every byte.
        val deadline = deadlines.schedule({ if (conn.shaking) close(conn) }, handshakeMs, TimeUnit.MILLISECONDS)
        val ssl = ctx.socketFactory.createSocket(raw, conn.peer, raw.port, true) as SSLSocket
        conn.ssl = ssl
        ssl.useClientMode = false
        ssl.needClientAuth = true
        ssl.enabledProtocols = ssl.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        ssl.enabledCipherSuites = ssl.supportedCipherSuites.filter { it in SUITES }.toTypedArray()
        try { ssl.startHandshake() } finally { deadline.cancel(false) }
        val peerCert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate ?: return
        val desktopFp = DeskMath.fingerprint(peerCert.encoded)
        val fpHex = DeskMath.hex(desktopFp)
        val isPaired = pairing.byFingerprint(fpHex) != null
        val ok = synchronized(conns) {
            if (conn !in conns) return
            conn.fp = fpHex
            conn.shaking = false
            val open = conns.filter { !it.shaking }
            open.size <= DeskMath.MAX_CONNECTIONS && open.count { it.peer == conn.peer } <= DeskMath.MAX_PER_PEER &&
                (isPaired || open.count { it.fp?.let { f -> pairing.byFingerprint(f) == null } == true } <= DeskMath.MAX_UNPAIRED)
        }
        if (!ok) return
        raw.soTimeout = DeskMath.IDLE_MS
        val input = BufferedInputStream(ssl.inputStream)
        val out = BufferedOutputStream(ssl.outputStream, 64 * 1024)
        repeat(DeskMath.MAX_REQUESTS) {
            val req = HttpCore.readRequest(input, maxTotal = DeskMath.MAX_HEAD_BYTES) ?: return
            val device = pairing.byFingerprint(fpHex)
            if (device != null && !conn.paired) {
                conn.paired = true
                if (pairedOpen.incrementAndGet() == 1 && !isStopped()) runCatching { onActive?.invoke(true) }
            }
            device?.let { pairing.seen(it.id) }
            headOnly.set(req.method == "HEAD")
            val keep = route(req, input, out, conn, device, desktopFp)
            out.flush()
            if (!keep || req.header("Connection").equals("close", true)) return
        }
    }

    /* ---------- answers ---------- */

    /** The request being answered is a HEAD: headers only, whatever the answer. */
    private val headOnly = ThreadLocal.withInitial { false }

    private val base = listOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")

    private fun send(out: OutputStream, code: Int, body: ByteArray = ByteArray(0), type: String? = null, extra: List<Pair<String, String>> = emptyList()) {
        val h = ArrayList<Pair<String, String>>()
        if (type != null) h += "Content-Type" to type
        h += "Content-Length" to "${body.size}"
        h += base
        h += extra
        out.write(HttpCore.head(code, REASONS[code] ?: "Error", h))
        if (!headOnly.get()) out.write(body)
    }

    private fun json(out: OutputStream, code: Int, o: JSONObject, extra: List<Pair<String, String>> = emptyList()) =
        send(out, code, o.toString().toByteArray(Charsets.UTF_8), JSON, extra)

    /** A fixed error: the same bytes every time for the same code (no names, ids or counts). */
    private fun error(out: OutputStream, code: Int, name: String, extra: List<Pair<String, String>> = emptyList()): Boolean {
        val o = JSONObject().put("error", JSONObject().put("code", name).put("message", MESSAGES[name] ?: "Error"))
        json(out, code, o, extra)
        return true
    }

    private fun notFound(out: OutputStream) = error(out, 404, "not_found")

    /* ---------- routes ---------- */

    /**
     * Only `POST /v1/pair` reads a body. Any other request that comes with one is answered and the
     * connection closed: the unread body would otherwise be taken for the next request.
     */
    private fun route(req: HttpCore.Request, input: InputStream, out: OutputStream, conn: Conn, device: DeskPairing.Device?, desktopFp: ByteArray): Boolean {
        val hasBody = req.header("Content-Length")?.let { it != "0" } == true || req.header("Transfer-Encoding") != null
        if (req.method == "POST" && decodePath(req.path) == "/v1/pair") return pair(req, input, out, conn, desktopFp)
        return answer(req, out, conn, device, hasBody) && !hasBody
    }

    private fun answer(req: HttpCore.Request, out: OutputStream, conn: Conn, device: DeskPairing.Device?, hasBody: Boolean): Boolean {
        val m = req.method
        if (m != "GET" && m != "HEAD" && m != "POST") return error(out, 405, "method_not_allowed", listOf("Allow" to "GET, HEAD, POST"))
        if (m != "POST" && hasBody) { error(out, 400, "bad_request"); return false }
        val path = decodePath(req.path) ?: return notFound(out)
        if (path == "/v1/pair") return error(out, 405, "method_not_allowed", listOf("Allow" to "POST"))
        if (path == "/v1/hello") {
            if (m != "GET") return error(out, 405, "method_not_allowed", listOf("Allow" to "GET"))
            if (device == null) helloLimit.take(conn.peer).let { if (it > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$it")) }
            return hello(out, device)
        }
        if (device == null) {
            unpairedLimit.take(conn.peer).let { if (it > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$it")) }
            return error(out, 401, "not_paired")
        }
        if (m == "POST") return error(out, 405, "method_not_allowed", listOf("Allow" to if (path.startsWith("/v1/media/")) "GET, HEAD" else "GET"))
        return when {
            path == "/v1/library" -> if (m != "GET") error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) else library(req, out, device)
            path.startsWith("/v1/media/") -> media(req, out, device, path.removePrefix("/v1/media/"), head = m == "HEAD")
            path.startsWith("/v1/thumb/") -> if (m != "GET") error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) else thumb(req, out, device, path.removePrefix("/v1/thumb/"))
            else -> notFound(out)
        }
    }

    private fun hello(out: OutputStream, device: DeskPairing.Device?): Boolean {
        val phone = JSONObject().put("name", identity.name).put("fp", identity.fingerprintHex)
        val o = JSONObject().put("api", DeskMath.API)
        if (device == null) {
            o.put("phone", phone).put("paired", false).put("features", JSONArray())
        } else {
            o.put("app", "VB Player").put("appVersion", BuildConfig.VERSION_NAME).put("phone", phone).put("paired", true)
                .put("device", JSONObject().put("id", device.id).put("name", device.name))
                .put("features", JSONArray(listOf("library", "media", "thumb")))
                .put("limits", JSONObject().put("maxConnections", DeskMath.MAX_PER_PEER))
                .put("time", clock())
        }
        json(out, 200, o)
        return true
    }

    private fun pair(req: HttpCore.Request, input: InputStream, out: OutputStream, conn: Conn, desktopFp: ByteArray): Boolean {
        val wait = maxOf(pairLimit.take(conn.peer), pairLimitAll.take("*"))
        if (req.header("Transfer-Encoding") != null) { error(out, 400, "bad_request"); return false }
        val len = req.header("Content-Length") ?: run { error(out, 411, "length_required"); return false }
        val n = len.toIntOrNull()?.takeIf { it >= 0 } ?: run { error(out, 400, "bad_request"); return false }
        if (n > DeskMath.MAX_PAIR_BODY) { error(out, 413, "too_large"); return false }
        val body = ByteArray(n)
        var got = 0
        while (got < n) { val r = input.read(body, got, n - got); if (r < 0) return false; got += r }
        if (wait > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$wait"))
        val type = req.header("Content-Type")?.substringBefore(';')?.trim()
        if (!type.equals("application/json", true)) return error(out, 400, "bad_request")
        val o = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return error(out, 400, "bad_request")
        if (o.optInt("v", 0) != 1) return error(out, 400, "bad_request")
        val proof = o.opt("proof") as? String
        return when (val r = pairing.tryPair(proof, o.opt("name") as? String, identity.fingerprint, desktopFp)) {
            DeskPairing.Result.Closed -> error(out, 409, "pair_closed")
            is DeskPairing.Result.Failed -> error(out, 403, "pair_failed")
            is DeskPairing.Result.Paired -> {
                json(out, 200, JSONObject().put("v", 1).put("proof", DeskMath.b64u(r.phoneProof))
                    .put("phone", JSONObject().put("name", identity.name).put("fp", identity.fingerprintHex))
                    .put("device", JSONObject().put("id", r.device.id)))
                true
            }
        }
    }

    /**
     * The public view: built again only when saved data or the media library changed (or after
     * [CACHE_MS]), one build at a time; a repeat poll or a 304 costs the phone nothing.
     */
    private fun publicView(): DeskSnapshot.Public? = synchronized(buildLock) {
        val ch = changes.get()
        val now = clock()
        cached?.takeIf { ch == cachedChanges && now - cachedAt in 0 until CACHE_MS }?.let { return it }
        val pub = runCatching { library.snapshot() }.getOrNull() ?: return null
        cached = pub; cachedChanges = ch; cachedAt = now
        pub
    }

    /** This PC's answer from the public view now (its media ids follow). Null when it can't be had: the last one stays. */
    private fun build(device: DeskPairing.Device): DeskSnapshot.Snapshot? {
        val pub = publicView() ?: return null
        snapshots[device.id]?.takeIf { it.from === pub }?.let { return it.snap }
        val snap = DeskSnapshot.encode(pub, device.midKey, clock())
        snapshots[device.id] = Encoded(pub, snap)
        return snap
    }

    private fun library(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device): Boolean {
        val q = query(req.query) ?: return error(out, 400, "bad_request")
        if (q["area"] != "public") return notFound(out)
        val snap = build(device) ?: return error(out, 503, "busy", listOf("Retry-After" to "5"))
        if (snap.body.size > DeskMath.maxLibraryBytes) return error(out, 503, "busy", listOf("Retry-After" to "60"))
        val tag = "\"${snap.rev}\""
        if (req.header("If-None-Match") == tag) { send(out, 304, extra = listOf("ETag" to tag)); return true }
        send(out, 200, snap.body, JSON, listOf("ETag" to tag))
        return true
    }

    /** The public video this PC knows by [mid], or null (unknown and private look the same). */
    private fun video(device: DeskPairing.Device, mid: String): VideoRef? {
        if (!DeskMath.validMid(mid)) return null
        val snap = snapshots[device.id]?.snap ?: build(device) ?: return null
        val ref = snap.mids[mid] ?: return null
        return ref.takeIf { runCatching { library.isPublic(it) }.getOrDefault(false) }
    }

    private fun media(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device, mid: String, head: Boolean): Boolean {
        if (req.query.isNotEmpty()) return notFound(out)
        val ref = video(device, mid) ?: return notFound(out)
        val src = runCatching { library.open(ref) }.getOrNull() ?: return notFound(out)
        src.use { f ->
            var seen = changes.get()
            // Hidden while it plays: the stream stops there.
            val stillPublic = {
                val now = changes.get()
                if (now == seen) true else { seen = now; runCatching { library.isPublic(ref) }.getOrDefault(false) }
            }
            return HttpCore.serveRange(out, f, req.header("Range"), BridgeMath.type(ref.name), head, base, stillPublic)
        }
    }

    private fun thumb(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device, mid: String): Boolean {
        val q = query(req.query) ?: return error(out, 400, "bad_request")
        val at = q["atMs"]?.let { it.toLongOrNull() ?: return error(out, 400, "bad_request") } ?: -1L
        val w = q["w"]?.let { it.toIntOrNull() ?: return error(out, 400, "bad_request") } ?: 320
        val ref = video(device, mid) ?: return notFound(out)
        val atMs = if (at < 0) -1L else at.coerceAtMost(maxOf(0, ref.durationMs))
        // Each picture decodes a frame: a wall of them at once would use up the phone's memory and decoders.
        if (!thumbs.tryAcquire()) return error(out, 503, "busy", listOf("Retry-After" to "1"))
        val jpeg = try {
            runCatching { library.thumb(ref, atMs, w.coerceIn(64, 640)) }.getOrNull()?.takeIf { it.size <= DeskMath.MAX_THUMB_BYTES }
        } finally { thumbs.release() }
        // Checked again: hidden while the picture was being made.
        if (!runCatching { library.isPublic(ref) }.getOrDefault(false)) return notFound(out)
        if (jpeg == null) return error(out, 422, "no_frame")
        send(out, 200, jpeg, "image/jpeg")
        return true
    }

    companion object {
        private const val JSON = "application/json; charset=utf-8"
        /** The public view is built again at least this often (a change Android didn't report). */
        private const val CACHE_MS = 30_000L

        private val SUITES = setOf(
            "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        )

        private val REASONS = mapOf(
            200 to "OK", 304 to "Not Modified", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden",
            404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 411 to "Length Required",
            413 to "Payload Too Large", 422 to "Unprocessable Content", 429 to "Too Many Requests", 503 to "Service Unavailable",
        )

        private val MESSAGES = mapOf(
            "bad_request" to "Bad request", "not_paired" to "Not paired", "pair_failed" to "Pairing failed",
            "not_found" to "Not found", "method_not_allowed" to "Method not allowed", "pair_closed" to "Pairing is not open",
            "length_required" to "Length required", "too_large" to "Too large", "no_frame" to "No frame",
            "rate_limited" to "Too many requests", "busy" to "Busy",
        )

        /** The path percent-decoded, or null when it's not one we'd answer (".", "..", "//", a trailing slash, bad escapes). */
        fun decodePath(raw: String): String? {
            if (!raw.startsWith("/")) return null
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%') {
                    if (i + 2 >= raw.length) return null
                    val v = raw.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    bytes.write(v); i += 3
                } else { if (ch.code > 0x7e || ch.code < 0x21) return null; bytes.write(ch.code); i++ }
            }
            val p = String(bytes.toByteArray(), Charsets.UTF_8)
            if (p.length > 1 && p.endsWith("/")) return null
            if ("//" in p) return null
            if (p.split('/').any { it == "." || it == ".." }) return null
            return p
        }

        /** A query string as name → value, or null when it's malformed (or a name repeats). */
        fun query(q: String): Map<String, String>? {
            if (q.isEmpty()) return emptyMap()
            val out = HashMap<String, String>()
            for (part in q.split('&')) {
                if (part.isEmpty()) continue
                val k = runCatching { java.net.URLDecoder.decode(part.substringBefore('='), "UTF-8") }.getOrNull() ?: return null
                val v = runCatching { java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return null
                if (out.put(k, v) != null) return null
            }
            return out
        }
    }

    /**
     * Any PC may finish the handshake with a well-formed self-signed P-256 certificate (so it can
     * pair); whether it may see anything is decided per request from its fingerprint. Custom on
     * purpose: trust comes from fingerprints pinned at pairing, not from who signed a certificate.
     */
    @android.annotation.SuppressLint("CustomX509TrustManager")
    private object ClientCerts : X509ExtendedTrustManager() {
        private fun check(chain: Array<out X509Certificate>?) {
            val c = chain?.singleOrNull() ?: throw CertificateException("one certificate")
            if (!DeskIdentity.usable(c)) throw CertificateException("not usable")
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw CertificateException("server only")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
