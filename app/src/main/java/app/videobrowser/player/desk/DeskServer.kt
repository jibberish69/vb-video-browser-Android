package app.videobrowser.player.desk

import app.videobrowser.player.BuildConfig
import app.videobrowser.player.data.BreakInLog
import app.videobrowser.player.data.PinAttempts
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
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
 * 🖥 The phone's side of VB Desk (docs/DESK.md): a TLS server on the home Wi-Fi that PCs and TVs
 * reach with their own certificate. A paired device gets the PUBLIC library, its videos (whole or
 * in part) and their pictures. The private area opens to it only with the PIN typed there and the
 * owner's tap on Allow on this phone (§8.8), and only for that device, in memory ([scopes]); the
 * phone's own lock is never touched. Until then every private video answers exactly like one that
 * doesn't exist. Nothing is logged per request.
 */
class DeskServer(
    private val identity: DeskIdentity,
    private val pairing: DeskPairing,
    private val library: Library,
    /** Wall time: only for what a device is told (`time`, `until`, `generated`) and the break-in log. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** A clock that never jumps, for every duration: rate limits and the PIN backoff. */
    private val mono: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Which device has the private area open (the service's one, kept across rebinds). */
    val scopes: DeskScopes = DeskScopes(mono),
    /** Asks the owner to allow an unlock; swapped when Desktop access takes over a store window's server. */
    @Volatile var confirmer: Confirmer = Confirmer.None,
    private val pins: Pins = Pins.Phone,
    /** The routes beyond M1 to M3 (docs/ROADMAP-5.md §1.1): the registry, or a test's own. */
    private val routes: List<DeskRoute> = DeskRoutes.all,
    /** The store PC's device id (docs/ROADMAP-5.md §0.3), or null when none is picked: the only device [Mode.STORE_ONLY] serves. */
    private val storePc: () -> String? = { null },
    mode: Mode = Mode.FULL,
) {
    /**
     * What the server answers (docs/ROADMAP-5.md §1.6.3). [FULL]: everything, to every paired
     * device. [STORE_ONLY]: the night window's server, with `hello` and the registry routes marked
     * [DeskRoute.storeOnly] only, and only to the store PC: every other paired device is answered
     * exactly as if it weren't paired, and the server's own routes (library, media, pictures,
     * changes, pairing, unlock, lock) are the store PC's `404 not_found`.
     */
    enum class Mode { FULL, STORE_ONLY }

    /** What it answers now; changed only through [switchTo]. */
    @Volatile var mode: Mode = mode
        private set

    /** Asks the phone's owner to allow a device's request (the notification, §8.8.1). */
    interface Confirmer {
        /** Shows the request of [device], answered with [token]. The same for every right PIN. */
        fun ask(device: DeskPairing.Device, token: ByteArray)
        /** Its request ended (answered, run out or cut short): the prompt goes. */
        fun dismiss(device: DeskPairing.Device)

        object None : Confirmer {
            override fun ask(device: DeskPairing.Device, token: ByteArray) {}
            override fun dismiss(device: DeskPairing.Device) {}
        }
    }

    /** The phone's PIN: which one was typed, the shared count of wrong ones, and the break-in log. */
    interface Pins {
        /** Saved data is loaded (the PIN can be checked). */
        fun ready(): Boolean
        fun classify(pin: String): PinKind
        /** A wrong PIN at [now] (a clock that never jumps). */
        fun failed(now: Long)
        fun succeeded()
        /** What a remote try must still wait at [now] (the same clock as [failed]). */
        fun waitMs(now: Long): Long
        /** A wrong PIN from the device shown as [label] at wall time [now], for the owner's 🚨 log. */
        fun noteWrong(now: Long, label: String)

        object Phone : Pins {
            override fun ready() = Prefs.ready
            override fun classify(pin: String) = Privacy.classify(pin)
            override fun failed(now: Long) = PinAttempts.failed(now)
            override fun succeeded() = PinAttempts.succeeded()
            override fun waitMs(now: Long) = PinAttempts.waitMs(now)
            override fun noteWrong(now: Long, label: String) = BreakInLog.noteRemote(now, label)
        }
    }

    /** What the server reads from the phone (swapped out in tests). */
    interface Library {
        /** The public view now, or null when it can't be had yet (503). */
        fun snapshot(): DeskSnapshot.Public?
        /** Is this video still public right now (checked again on every request and while streaming)? */
        fun isPublic(ref: VideoRef): Boolean
        /**
         * The private area as [viewer] sees it (always private; empty under the decoy), or null
         * exactly when [snapshot] would be (503).
         */
        fun privateSnapshot(viewer: Store.Viewer): DeskSnapshot.Private?
        /** Is this video still private (and not in 🗑 Recently deleted) right now? */
        fun isPrivateNow(ref: VideoRef): Boolean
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
    /** How long `/v1/unlock` waits for the owner's tap (shorter in tests). */
    internal var confirmWaitMs: Long = DeskMath.CONFIRM_MS
    /** How long a `/v1/changes` waits at most (shorter in tests). */
    internal var changesWaitMs: Long = DeskMath.CHANGES_WAIT_MS
    /** A wrong PIN is answered no sooner than this after its body was read. */
    internal var wrongPinMs: Long = DeskMath.WRONG_PIN_MS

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
        /** Serving a private video now: closed the moment its scope ends. */
        @Volatile var privateStream = false
        /** Set once the handshake is done: the connection's streams and who it is. */
        lateinit var input: InputStream
        lateinit var out: OutputStream
        lateinit var fpHex: String
        lateinit var desktopFp: ByteArray
        /** Requests taken on it so far (at most [DeskMath.MAX_REQUESTS]). */
        var served = 0
        /** A route's call parked on it ([LongPolls]): it dies when the connection closes. */
        @Volatile var parkedCall: DeskCall? = null
    }
    private val conns = ConcurrentHashMap.newKeySet<Conn>()
    private val pairedOpen = AtomicInteger()
    private val pairLimit = DeskMath.Window(5, clock = mono)
    private val pairLimitAll = DeskMath.Window(20, clock = mono)
    private val unpairedLimit = DeskMath.Window(60, clock = mono)
    private val helloLimit = DeskMath.Window(60, clock = mono)
    private val acceptLimit = DeskMath.Window(DeskMath.MAX_ACCEPTS_PER_MINUTE, clock = mono)
    private val unlockLimit = DeskMath.Window(DeskMath.UNLOCKS_PER_DEVICE, clock = mono)
    private val unlockLimitAll = DeskMath.Window(DeskMath.UNLOCKS_ALL, clock = mono)
    /** Pictures being made now: each decodes a frame, so only a couple at once. */
    private val thumbs = Semaphore(DeskMath.MAX_THUMBS)

    /** A PC's last library answer and the public view it was made from: its media ids are looked up in it. */
    private class Encoded(val from: DeskSnapshot.Public, val storePc: Boolean, val snap: DeskSnapshot.Snapshot)
    private val snapshots = ConcurrentHashMap<String, Encoded>()
    /** The public view, kept until saved data or the media library changes (or [CACHE_MS] passes); one build at a time. */
    private val buildLock = Any()
    private var cached: DeskSnapshot.Public? = null
    private var cachedChanges = -1
    private var cachedAt = 0L
    private val changes = AtomicInteger()
    private val onChange: () -> Unit = { changes.incrementAndGet(); wake() }
    private val onForget: (String) -> Unit = { fp -> scopes.end(fp, EndReason.UNPAIRED); dropDevice(fp); forgetGone() }

    /** A device's private answer, for the scope epoch it was made in (by fingerprint). Memory only. */
    private class PrivEncoded(val epoch: Long, val changes: Int, val at: Long, val storePc: Boolean, val snap: DeskSnapshot.Snapshot)
    private val privateSnaps = ConcurrentHashMap<String, PrivEncoded>()
    private val privateThumbs = DeskThumbs()
    /** A scope ended: what it had goes, its streams are cut, and its `/changes` answers. */
    private val onScopeEnd: (String, Long, EndReason) -> Unit = { fp, _, _ ->
        privateSnaps.remove(fp)
        privateThumbs.drop(fp)
        conns.filter { it.fp == fp && it.privateStream }.forEach { close(it) }
        wake()
    }
    private val onScopeChange: () -> Unit = { wake() }
    private var sweeper: java.util.concurrent.ScheduledFuture<*>? = null

    /** `/v1/changes` waits on this: woken by any change, scope end, or a newer waiter. */
    private val waitLock = Object()
    private var wakeSeq = 0L
    private val waiterGen = HashMap<String, Long>()
    private fun wake() = synchronized(waitLock) { wakeSeq++; waitLock.notifyAll() }
    /** The connection pairing now, on this thread: pairing a PC again mustn't cut the very request doing it. */
    private val pairingConn = ThreadLocal<Conn?>()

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
        // A device forgotten while no server ran: what the routes still kept for it goes now.
        forgetGone()
        // A made batch's answer carries the area's new rev, from this server's own build (DeskOps).
        synchronized(DeskOps) { DeskOps.revs = revs }
        scopes.listeners += onScopeEnd
        scopes.changeListeners += onScopeChange
        sweeper = deadlines.scheduleWithFixedDelay({ runCatching { scopes.sweep() } }, 15, 15, TimeUnit.SECONDS)
        Thread({ acceptLoop(s, bind) }, "vb-desk-accept").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        // Every private scope ends first, before any socket closes (§8.7).
        scopes.endAll(EndReason.STOPPED)
        sweeper?.cancel(false); sweeper = null
        runCatching { server?.close() }
        // Under the same lock the accept loop adds with: a socket accepted just now is refused, not served.
        val open = synchronized(conns) { stopped = true; server = null; ArrayList(conns) }
        library.removeListener(onChange)
        pairing.forgetListeners -= onForget
        // Only this server's: another one started since keeps its own.
        synchronized(DeskOps) { if (DeskOps.revs === revs) DeskOps.revs = null }
        scopes.listeners -= onScopeEnd
        scopes.changeListeners -= onScopeChange
        open.forEach { close(it) }
        snapshots.clear()
        privateSnaps.clear()
        privateThumbs.clear()
        synchronized(buildLock) { cached = null }
        wake()
    }

    /**
     * The paired device [fpHex] is, as this server's [mode] sees it: under [Mode.STORE_ONLY] only
     * the store PC is; everyone else is a stranger.
     */
    private fun served(fpHex: String): DeskPairing.Device? {
        val d = pairing.byFingerprint(fpHex) ?: return null
        if (mode == Mode.STORE_ONLY && d.id != runCatching { storePc() }.getOrNull()) return null
        return d
    }

    /** True while a paired device has a connection open (what [onActive] last said). */
    val active: Boolean get() = pairedOpen.get() > 0

    /**
     * Changes what the server answers, on the same socket (docs/ROADMAP-5.md §1.6.3: Desktop
     * access taking over a store window's server, or giving it back). Going to [Mode.STORE_ONLY]
     * ends every private scope first, then closes every connection that isn't the store PC's
     * and drops what was kept for the library; going to [Mode.FULL] changes nothing that's open.
     */
    @Synchronized
    fun switchTo(m: Mode) {
        if (mode == m) return
        if (m == Mode.STORE_ONLY) scopes.endAll(EndReason.STOPPED)
        mode = m
        if (m == Mode.STORE_ONLY) {
            val store = runCatching { storePc() }.getOrNull()
            conns.filter { c -> c.shaking || c.fp?.let { pairing.byFingerprint(it)?.id } != store || store == null }.forEach { close(it) }
            snapshots.clear()
            privateSnaps.clear()
            privateThumbs.clear()
            synchronized(buildLock) { cached = null }
        }
        wake()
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
                // A call parked on it keeps it open, and goes on with it when it's answered.
                var parked = false
                try { parked = serve(conn) } catch (_: Exception) {} finally { if (!parked) close(conn) }
            }
        }
    }

    private fun close(conn: Conn) {
        // Gone from [conns] first, then its parked call is dead: a call parking meanwhile either is
        // seen here or sees the connection gone ([Host.parked] checks in the other order).
        val was = conns.remove(conn)
        closing?.invoke(conn.socket)
        conn.parkedCall?.dead = true
        runCatching { conn.ssl?.close() }
        runCatching { conn.socket.close() }
        if (was && conn.paired && pairedOpen.decrementAndGet() == 0 && !isStopped()) runCatching { onActive?.invoke(false) }
    }

    private fun isStopped() = synchronized(conns) { stopped }

    /** Tests only: runs in [close] between taking the connection out and marking its parked call dead. */
    @Volatile internal var closing: ((Socket) -> Unit)? = null

    /**
     * The library rev a device would be sent for an area now, from the same build `/v1/library`
     * answers from: the public one, or (only while the device's scope is REAL or DECOY, and the
     * viewer is that scope's) the private one. Null when it can't be had: the answer leaves `rev` out.
     */
    private val revs = DeskOps.Revs { device, viewer ->
        if (!viewer.private) build(device)?.rev
        else openScope(device)?.takeIf { (it.state == ScopeState.DECOY) == viewer.decoy }?.let { sc -> privateBuild(device, sc)?.rev }
    }

    /**
     * Every device the routes keep something for in memory ([DeskPerDevice]: queued events, sealed
     * offers and challenges) that is no longer paired: what they kept for it goes. The forget
     * listener only has the fingerprint, and the device is gone from [pairing] by then, so the
     * ids are worked out the other way round: what's kept for an id no paired device has.
     *
     * What's kept is read before who's paired: a device pairing (on a connection thread) meanwhile
     * and getting a first event or offer is then either in the paired list or not yet among
     * what's kept, never taken for a forgotten one.
     */
    private fun forgetGone() {
        val held = routes.mapNotNull { it as? DeskPerDevice }
            .associateWith { r -> runCatching { r.deviceIds().toSet() }.getOrDefault(emptySet()) }
        forgetBetween?.invoke()
        val paired = runCatching { pairing.devices().mapTo(HashSet()) { it.id } }.getOrNull() ?: return
        for ((r, ids) in held) ids.filter { it !in paired }.forEach { id -> runCatching { r.forgotten(id) } }
    }

    /** Tests only: runs in [forgetGone] between its two reads. */
    @Volatile internal var forgetBetween: (() -> Unit)? = null

    /** A PC forgotten: its connections close and its TLS sessions end at once. */
    private fun dropDevice(fp: String) {
        val pairingNow = pairingConn.get()
        conns.filter { it.fp == fp && it !== pairingNow }.forEach { c ->
            runCatching { c.ssl?.session?.invalidate() }
            close(c)
        }
        snapshots.keys.toList().forEach { id -> if (pairing.devices().none { it.id == id }) snapshots.remove(id) }
    }

    /** The handshake, then requests until the connection ends. True: a parked call has it now (left open). */
    private fun serve(conn: Conn): Boolean {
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
        val peerCert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate ?: return false
        val desktopFp = DeskMath.fingerprint(peerCert.encoded)
        val fpHex = DeskMath.hex(desktopFp)
        val isPaired = served(fpHex) != null
        val ok = synchronized(conns) {
            if (conn !in conns) return false
            conn.fp = fpHex
            conn.shaking = false
            val open = conns.filter { !it.shaking }
            open.size <= DeskMath.MAX_CONNECTIONS && open.count { it.peer == conn.peer } <= DeskMath.MAX_PER_PEER &&
                (isPaired || open.count { it.fp?.let { f -> served(f) == null } == true } <= DeskMath.MAX_UNPAIRED)
        }
        if (!ok) return false
        raw.soTimeout = DeskMath.IDLE_MS
        conn.input = BufferedInputStream(ssl.inputStream)
        conn.out = BufferedOutputStream(ssl.outputStream, 64 * 1024)
        conn.fpHex = fpHex
        conn.desktopFp = desktopFp
        return requests(conn)
    }

    /** Takes requests on [conn] until it's to close (false) or a call parks on it (true: left open). */
    private fun requests(conn: Conn): Boolean {
        val input = conn.input
        val out = conn.out
        while (conn.served < DeskMath.MAX_REQUESTS) {
            conn.served++
            val req = HttpCore.readRequest(input, maxTotal = DeskMath.MAX_HEAD_BYTES) ?: return false
            val device = served(conn.fpHex)
            if (device != null && !conn.paired) {
                conn.paired = true
                if (pairedOpen.incrementAndGet() == 1 && !isStopped()) runCatching { onActive?.invoke(true) }
            }
            device?.let { pairing.seen(it.id) }
            headOnly.set(req.method == "HEAD")
            parkedHere.set(false)
            val keep = route(req, input, out, conn, device, conn.desktopFp)
            // Parked: another thread answers it, flushes and goes on; this one lets go.
            if (parkedHere.get()) { parkedHere.set(false); return true }
            out.flush()
            if (!keep || req.header("Connection").equals("close", true)) return false
        }
        return false
    }

    /** Set on this thread when the call it just ran parked. */
    private val parkedHere = ThreadLocal.withInitial { false }

    /* ---------- the registry's routes (docs/ROADMAP-5.md §1.1) ---------- */

    /**
     * Answers [req] with route [r], after the body rules of §1.1: `Transfer-Encoding` 400, a body
     * on GET or HEAD 400, no `Content-Length` 411, over the cap whatever [DeskRoute.tooLarge]
     * says (413 by default). Whatever body the route leaves unread closes the connection.
     */
    private fun dispatch(r: DeskRoute, req: HttpCore.Request, input: InputStream, out: OutputStream, conn: Conn, device: DeskPairing.Device, path: String): Boolean {
        if (req.header("Transfer-Encoding") != null) { error(out, 400, "bad_request"); return false }
        val bodyless = req.method == "GET" || req.method == "HEAD"
        val len = req.header("Content-Length")
        val n = when {
            len != null -> len.toLongOrNull()?.takeIf { it >= 0 } ?: run { error(out, 400, "bad_request"); return false }
            bodyless -> 0L
            else -> { error(out, 411, "length_required"); return false }
        }
        if (bodyless && n > 0) { error(out, 400, "bad_request"); return false }
        val call = DeskCall(req, path, device, scopes, n, input, out, host(conn))
        val keep = if (n > r.bodyCap) r.tooLarge(call) else r.handle(call)
        if (call.parked) { parkedHere.set(true); return true }
        return keep && call.bodyDone && !call.closeAfter
    }

    private fun host(conn: Conn) = object : DeskCall.Host {
        override val base: List<Pair<String, String>> get() = this@DeskServer.base
        override fun video(device: DeskPairing.Device, mid: String): DeskCall.Video? =
            this@DeskServer.video(device, mid)?.let { DeskCall.Video(it.ref, it.private, it.epoch) }
        override fun parked(call: DeskCall) {
            conn.parkedCall = call
            // Closed before it parked: no answer can go.
            if (conn !in conns) call.dead = true
        }
        override fun resume(call: DeskCall, keep: Boolean) {
            if (conn.parkedCall === call) conn.parkedCall = null
            var parked = false
            try {
                conn.out.flush()
                if (keep && !call.dead && conn in conns && !isStopped() && !call.request.header("Connection").equals("close", true)) parked = requests(conn)
            } catch (_: Exception) {
            } finally { if (!parked) close(conn) }
        }
        override fun execute(task: Runnable) = pool.execute(task)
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
        val o = JSONObject().put("error", JSONObject().put("code", name).put("message", message(name)))
        json(out, code, o, extra)
        return true
    }

    private fun notFound(out: OutputStream) = error(out, 404, "not_found")

    /* ---------- routes ---------- */

    /**
     * Of the server's own routes only `/v1/pair`, `/v1/unlock` and `/v1/lock` read a body. A paired
     * device's request to any other path goes to the first registry route that matches it
     * ([dispatch], with §1.1's body rules); whatever is left is answered as before, and a request
     * that comes with a body has the connection closed: the unread body would otherwise be taken
     * for the next request.
     */
    private fun route(req: HttpCore.Request, input: InputStream, out: OutputStream, conn: Conn, device: DeskPairing.Device?, desktopFp: ByteArray): Boolean {
        val hasBody = req.header("Content-Length")?.let { it != "0" } == true || req.header("Transfer-Encoding") != null
        val path = decodePath(req.path)
        if (mode == Mode.STORE_ONLY) return storeOnly(req, input, out, conn, device, path, hasBody)
        if (req.method == "POST" && path == "/v1/pair") return pair(req, input, out, conn, desktopFp)
        if (req.method == "POST" && device != null && path == "/v1/unlock") return unlock(req, input, out, device)
        if (req.method == "POST" && device != null && path == "/v1/lock") return lock(req, input, out, device)
        if (device != null && path != null && !DeskRoutes.builtIn(path)) {
            routes.firstOrNull { it.matches(req.method, path) }?.let { return dispatch(it, req, input, out, conn, device, path) }
        }
        return answer(req, out, conn, device, hasBody) && !hasBody
    }

    /**
     * [Mode.STORE_ONLY] (docs/ROADMAP-5.md §1.6.3): `hello` for anyone (a device that isn't the
     * store PC gets the unpaired one), the store-only routes for the store PC, and the very same
     * answers as before for the rest: `401 not_paired` to anyone else, `404 not_found` to the store PC.
     */
    private fun storeOnly(req: HttpCore.Request, input: InputStream, out: OutputStream, conn: Conn, device: DeskPairing.Device?, path: String?, hasBody: Boolean): Boolean {
        if (device != null && path != null && !DeskRoutes.builtIn(path)) {
            routes.firstOrNull { it.storeOnly && it.matches(req.method, path) }?.let { return dispatch(it, req, input, out, conn, device, path) }
        }
        val m = req.method
        if (m != "GET" && m != "HEAD" && m != "POST") return error(out, 405, "method_not_allowed", listOf("Allow" to "GET, HEAD, POST")) && !hasBody
        if (m != "POST" && hasBody) { error(out, 400, "bad_request"); return false }
        if (path == "/v1/hello") {
            if (m != "GET") return error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) && !hasBody
            if (device == null) helloLimit.take(conn.peer).let { if (it > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$it")) }
            return hello(out, device)
        }
        if (device == null) {
            unpairedLimit.take(conn.peer).let { if (it > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$it")) && !hasBody }
            return error(out, 401, "not_paired") && !hasBody
        }
        return notFound(out) && !hasBody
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
        // POST to these is answered in [route].
        if (path == "/v1/unlock" || path == "/v1/lock") return error(out, 405, "method_not_allowed", listOf("Allow" to "POST"))
        if (m == "POST") return error(out, 405, "method_not_allowed", listOf("Allow" to if (path.startsWith("/v1/media/")) "GET, HEAD" else "GET"))
        return when {
            path == "/v1/library" -> if (m != "GET") error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) else library(req, out, device)
            path == "/v1/changes" -> if (m != "GET") error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) else changes(req, out, device)
            path.startsWith("/v1/media/") -> media(req, out, conn, device, path.removePrefix("/v1/media/"), head = m == "HEAD")
            path.startsWith("/v1/thumb/") -> if (m != "GET") error(out, 405, "method_not_allowed", listOf("Allow" to "GET")) else thumb(req, out, device, path.removePrefix("/v1/thumb/"))
            else -> notFound(out)
        }
    }

    /** The M3 list, then every registered route's own, once each, in registry order (§1.1). */
    private val features = DeskRoutes.features(routes)

    private fun hello(out: OutputStream, device: DeskPairing.Device?): Boolean {
        val phone = JSONObject().put("name", identity.name).put("fp", identity.fingerprintHex)
        val o = JSONObject().put("api", DeskMath.API)
        if (device == null) {
            o.put("phone", phone).put("paired", false).put("features", JSONArray())
        } else {
            o.put("app", "VB Player").put("appVersion", BuildConfig.VERSION_NAME).put("phone", phone).put("paired", true)
                .put("device", JSONObject().put("id", device.id).put("name", device.name))
                // The same for every paired device, whatever its PIN state (§8.3).
                .put("features", JSONArray(features))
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
        pairingConn.set(conn)
        val result = try {
            pairing.tryPair(proof, o.opt("name") as? String, identity.fingerprint, desktopFp, o.opt("kind") as? String)
        } finally { pairingConn.remove() }
        return when (val r = result) {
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
        val store = isStorePc(device)
        snapshots[device.id]?.takeIf { it.from === pub && it.storePc == store }?.let { return it.snap }
        val snap = DeskSnapshot.encode(pub, device.midKey, clock(), store)
        snapshots[device.id] = Encoded(pub, store, snap)
        return snap
    }

    /** 🖥 Is [device] the PC that keeps the phone's stored videos? Only it is told which of its files is which. */
    private fun isStorePc(device: DeskPairing.Device): Boolean = runCatching { storePc() }.getOrNull() == device.id

    private fun library(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device): Boolean {
        val q = query(req.query) ?: return error(out, 400, "bad_request")
        val snap = when (q["area"]) {
            "public" -> build(device) ?: return error(out, 503, "busy", listOf("Retry-After" to "5"))
            // Without a REAL or DECOY scope: the very same 404 as any area not served.
            "private" -> {
                val sc = openScope(device) ?: return notFound(out)
                privateBuild(device, sc) ?: return error(out, 503, "busy", listOf("Retry-After" to "5"))
            }
            else -> return notFound(out)
        }
        if (snap.body.size > DeskMath.maxLibraryBytes) return error(out, 503, "busy", listOf("Retry-After" to "60"))
        val tag = "\"${snap.rev}\""
        if (q["area"] == "private") scopes.touch(device.fp, background(req))
        if (req.header("If-None-Match") == tag) { send(out, 304, extra = listOf("ETag" to tag)); return true }
        send(out, 200, snap.body, JSON, listOf("ETag" to tag))
        return true
    }

    /* ---------- 🔒 the private area (§8.7 to §8.11) ---------- */

    /** Work the owner isn't watching (`X-VB-Bg: 1`, docs/ROADMAP-5.md §1.9): it never counts as use. */
    private fun background(req: HttpCore.Request) = DeskScopes.background(req.header(DeskScopes.BG_HEADER))

    /** [device]'s scope when it's REAL or DECOY, else null. */
    private fun openScope(device: DeskPairing.Device): Scope? =
        scopes.scope(device.fp, device.id)?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY }

    /**
     * [device]'s private answer for scope [sc]: the real area under REAL, the empty one under
     * DECOY, from the same build with only the viewer different. Null when it can't be had (503).
     */
    private fun privateBuild(device: DeskPairing.Device, sc: Scope): DeskSnapshot.Snapshot? {
        val ch = changes.get()
        val now = clock()
        val store = isStorePc(device)
        privateSnaps[device.fp]?.takeIf { it.epoch == sc.epoch && it.changes == ch && it.storePc == store && now - it.at in 0 until CACHE_MS }?.let { return it.snap }
        val viewer = Store.Viewer(private = true, decoy = sc.state == ScopeState.DECOY)
        val priv = runCatching { library.privateSnapshot(viewer) }.getOrNull() ?: return null
        val snap = DeskSnapshot.encodePrivate(priv, device.midKey, clock(), store)
        privateSnaps[device.fp] = PrivEncoded(sc.epoch, ch, now, store, snap)
        // Ended while it was being made: not kept.
        if (scopes.scope(device.fp, device.id)?.epoch != sc.epoch) privateSnaps.remove(device.fp)
        return snap
    }

    /** The body of a POST, read whole; null (the answer already written, the connection to close) when it breaks §4.3's rules. */
    private fun readBody(req: HttpCore.Request, input: InputStream, out: OutputStream): ByteArray? {
        if (req.header("Transfer-Encoding") != null) { error(out, 400, "bad_request"); return null }
        val len = req.header("Content-Length") ?: run { error(out, 411, "length_required"); return null }
        val n = len.toIntOrNull()?.takeIf { it >= 0 } ?: run { error(out, 400, "bad_request"); return null }
        if (n > DeskMath.MAX_PAIR_BODY) { error(out, 413, "too_large"); return null }
        val body = ByteArray(n)
        var got = 0
        while (got < n) { val r = input.read(body, got, n - got); if (r < 0) return null; got += r }
        return body
    }

    private fun retryAfter(ms: Long) = "Retry-After" to "${maxOf(1, (ms + 999) / 1000)}"

    /**
     * `POST /v1/unlock` (§8.8): the PIN typed on the device. A wrong one is counted and logged
     * and answered after a second; a right one, real or decoy alike, waits for the owner's tap
     * on this phone. Nothing here branches on which right PIN it was.
     */
    private fun unlock(req: HttpCore.Request, input: InputStream, out: OutputStream, device: DeskPairing.Device): Boolean {
        val body = readBody(req, input, out) ?: return false
        val readAt = System.nanoTime()
        try {
            if (!runCatching { pins.ready() }.getOrDefault(false)) return error(out, 503, "busy", listOf("Retry-After" to "5"))
            // Limits first: the PIN isn't looked at, counted or noted.
            val limited = maxOf(unlockLimit.take(device.id), unlockLimitAll.take("*"))
            if (limited > 0) return error(out, 429, "rate_limited", listOf("Retry-After" to "$limited"))
            val type = req.header("Content-Type")?.substringBefore(';')?.trim()
            if (!type.equals("application/json", true)) return error(out, 400, "bad_request")
            val o = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return error(out, 400, "bad_request")
            if (o.opt("v") != 1) return error(out, 400, "bad_request")
            val pin = (o.opt("pin") as? String)?.takeIf(DeskMath::validPin) ?: return error(out, 400, "bad_request")
            // One try at a time over every device, from the backoff check until a wrong one is
            // counted: tries sent at once can't all slip in before the first is counted.
            val pending = synchronized(PIN_GATE) {
                val backoff = pins.waitMs(mono())
                if (backoff > 0) return error(out, 429, "rate_limited", listOf(retryAfter(backoff)))
                if (scopes.state(device.fp, device.id) == ScopeState.PENDING) return error(out, 409, "unlock_pending")
                val kind = pins.classify(pin)
                if (kind == PinKind.WRONG) {
                    pins.failed(mono())
                    pins.noteWrong(clock(), device.label)
                    null
                } else {
                    // Not counted as a success yet: only the owner's Allow resets the count (below).
                    scopes.begin(device.fp, device.id, kind) ?: return error(out, 409, "unlock_pending")
                }
            }
            if (pending == null) {
                val st = scopes.state(device.fp, device.id)
                if (st == ScopeState.REAL || st == ScopeState.DECOY) scopes.end(device.fp, EndReason.REPLACED)
                val left = wrongPinMs - (System.nanoTime() - readAt) / 1_000_000
                if (left > 0) Thread.sleep(left)
                val wait = pins.waitMs(mono())
                return error(out, 403, "wrong_pin", if (wait > 0) listOf(retryAfter(wait)) else emptyList())
            }
            runCatching { confirmer.ask(device, pending.token) }
            try {
                pending.await(confirmWaitMs)
            } finally {
                // Not answered in time (or cut short): it ends here, as if denied.
                scopes.deny(pending.token, EndReason.TIMEOUT)
                runCatching { confirmer.dismiss(device) }
            }
            val sc = openScope(device) ?: return error(out, 403, "not_confirmed")
            // Allowed on the phone: now, and only now, the count of wrong PINs starts again. The
            // same for the real PIN and the decoy, so it tells nothing; a decoy PIN alone (sent,
            // then cancelled) never clears the backoff.
            pins.succeeded()
            // The cap counted on the scopes' own clock, told as wall time.
            val until = clock() + scopes.capMs - (scopes.now() - sc.startedAt)
            json(out, 200, JSONObject().put("scope", "private").put("until", until).put("idleMs", sc.idleMs))
            return true
        } finally {
            body.fill(0)
        }
    }

    /** `POST /v1/lock` (§8.9): the device's scope ends before anything else, and the answer is always 204. */
    private fun lock(req: HttpCore.Request, input: InputStream, out: OutputStream, device: DeskPairing.Device): Boolean {
        scopes.end(device.fp, EndReason.CLIENT)
        val body = readBody(req, input, out) ?: return false
        body.fill(0)
        send(out, 204)
        return true
    }

    /**
     * `GET /v1/changes` (§8.11): answers once the public rev differs from `since`, the private
     * one (REAL or DECOY only) from `privateSince`, the device thinks it's open (`open=1`) but
     * isn't, its scope ends, or a newer wait comes; else after [changesWaitMs]. Never counts as use.
     */
    private fun changes(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device): Boolean {
        val q = query(req.query) ?: return error(out, 400, "bad_request")
        val since = q["since"] ?: return error(out, 400, "bad_request")
        val privateSince = q["privateSince"] ?: ""
        val open = when (q["open"]) { null, "0" -> false; "1" -> true; else -> return error(out, 400, "bad_request") }
        if (!DeskMath.validRev(since) || !DeskMath.validRev(privateSince)) return error(out, 400, "bad_request")
        val gen = synchronized(waitLock) {
            val g = (waiterGen[device.id] ?: 0L) + 1
            waiterGen[device.id] = g
            wakeSeq++; waitLock.notifyAll()
            g
        }
        try {
            val until = System.nanoTime() + changesWaitMs * 1_000_000
            val startEpoch = scopes.scope(device.fp, device.id)?.epoch
            while (true) {
                val seq = synchronized(waitLock) { wakeSeq }
                val pub = build(device) ?: return error(out, 503, "busy", listOf("Retry-After" to "5"))
                val sc = scopes.scope(device.fp, device.id)
                val inScope = sc != null && (sc.state == ScopeState.REAL || sc.state == ScopeState.DECOY)
                val privRev = if (inScope) (privateBuild(device, sc!!) ?: return error(out, 503, "busy", listOf("Retry-After" to "5"))).rev else ""
                val left = (until - System.nanoTime()) / 1_000_000
                val released = synchronized(waitLock) { waiterGen[device.id] != gen }
                val ended = startEpoch != null && sc?.epoch != startEpoch
                if (pub.rev != since || (inScope && privRev != privateSince) || (open && !inScope) || ended || released || left <= 0 || isStopped()) {
                    json(out, 200, JSONObject().put("rev", pub.rev).put("privateRev", privRev).put("locked", !inScope))
                    return true
                }
                synchronized(waitLock) { if (wakeSeq == seq) waitLock.wait(left) }
            }
        } finally {
            synchronized(waitLock) { if (waiterGen[device.id] == gen) waiterGen.remove(device.id) }
        }
    }

    /** A video this device may have by its mid: public, or private under its REAL scope of [epoch]. */
    private class Found(val ref: VideoRef, val private: Boolean, val epoch: Long)

    /**
     * The video this device knows by [mid] (§8.10.2): a public one; else, only under a REAL scope,
     * a private one of this scope's answer that's still private. Null otherwise: unknown, private
     * and (under DECOY) private-but-known all look the same.
     */
    private fun video(device: DeskPairing.Device, mid: String): Found? {
        if (!DeskMath.validMid(mid)) return null
        val snap = snapshots[device.id]?.snap ?: build(device)
        snap?.mids?.get(mid)?.takeIf { runCatching { library.isPublic(it) }.getOrDefault(false) }?.let { return Found(it, false, 0) }
        // DECOY looks its mid up too, in its own (empty) answer, built the same way when there's
        // none yet: the same work and time as a REAL scope over an empty private area.
        val sc = openScope(device) ?: return null
        val priv = privateSnaps[device.fp]?.takeIf { it.epoch == sc.epoch }?.snap ?: privateBuild(device, sc) ?: return null
        val ref = priv.mids[mid] ?: return null
        if (sc.state != ScopeState.REAL) return null
        if (!runCatching { library.isPrivateNow(ref) }.getOrDefault(false)) return null
        return Found(ref, true, sc.epoch)
    }

    /** Still this scope of [device], REAL and of [epoch]? */
    private fun stillReal(device: DeskPairing.Device, epoch: Long): Boolean =
        scopes.scope(device.fp, device.id)?.let { it.state == ScopeState.REAL && it.epoch == epoch } == true

    private fun media(req: HttpCore.Request, out: OutputStream, conn: Conn, device: DeskPairing.Device, mid: String, head: Boolean): Boolean {
        if (req.query.isNotEmpty()) return notFound(out)
        val found = video(device, mid) ?: return notFound(out)
        val ref = found.ref
        val src = runCatching { library.open(ref) }.getOrNull() ?: return notFound(out)
        val bg = background(req)
        if (found.private) { scopes.touch(device.fp, bg); conn.privateStream = true }
        try {
            src.use { f ->
                var seen = changes.get()
                var touched = System.nanoTime()
                // Hidden while it plays: the stream stops there. A private one stops too when its scope ends.
                val still: () -> Boolean = if (!found.private) {
                    {
                        val now = changes.get()
                        if (now == seen) true else { seen = now; runCatching { library.isPublic(ref) }.getOrDefault(false) }
                    }
                } else {
                    {
                        val now = changes.get()
                        val ok = stillReal(device, found.epoch) &&
                            (now == seen || runCatching { library.isPrivateNow(ref) }.getOrDefault(false).also { seen = now })
                        if (ok && System.nanoTime() - touched >= DeskMath.STREAM_TOUCH_MS * 1_000_000) { touched = System.nanoTime(); scopes.touch(device.fp, bg) }
                        ok
                    }
                }
                return HttpCore.serveRange(out, f, req.header("Range"), BridgeMath.type(ref.name), head, base, still)
            }
        } finally {
            conn.privateStream = false
        }
    }

    private fun thumb(req: HttpCore.Request, out: OutputStream, device: DeskPairing.Device, mid: String): Boolean {
        val q = query(req.query) ?: return error(out, 400, "bad_request")
        val at = q["atMs"]?.let { it.toLongOrNull() ?: return error(out, 400, "bad_request") } ?: -1L
        val w = q["w"]?.let { it.toIntOrNull() ?: return error(out, 400, "bad_request") } ?: 320
        val found = video(device, mid) ?: return notFound(out)
        val ref = found.ref
        val atMs = if (at < 0) -1L else at.coerceAtMost(maxOf(0, ref.durationMs))
        val width = w.coerceIn(64, 640)
        val kept = if (found.private) privateThumbs.get(device.fp, found.epoch, mid, atMs, width) else null
        val jpeg = kept ?: run {
            // Each picture decodes a frame: a wall of them at once would use up the phone's memory and decoders.
            if (!thumbs.tryAcquire()) return error(out, 503, "busy", listOf("Retry-After" to "1"))
            try {
                runCatching { library.thumb(ref, atMs, width) }.getOrNull()?.takeIf { it.size <= DeskMath.MAX_THUMB_BYTES }
            } finally { thumbs.release() }
        }
        // Checked again: hidden (or its scope ended) while the picture was being made.
        val still = if (found.private) stillReal(device, found.epoch) && runCatching { library.isPrivateNow(ref) }.getOrDefault(false)
            else runCatching { library.isPublic(ref) }.getOrDefault(false)
        if (!still) return notFound(out)
        if (jpeg == null) return error(out, 422, "no_frame")
        if (found.private) {
            if (kept == null) privateThumbs.put(device.fp, found.epoch, mid, atMs, width, jpeg)
            // Ended meanwhile: not kept.
            if (!stillReal(device, found.epoch)) privateThumbs.drop(device.fp)
            scopes.touch(device.fp, background(req))
        }
        send(out, 200, jpeg, "image/jpeg")
        return true
    }

    companion object {
        /** Held from the PIN backoff check until a wrong PIN is counted (§8.8 steps 4 to 8). */
        private val PIN_GATE = Any()
        private const val JSON = "application/json; charset=utf-8"
        /** The public view is built again at least this often (a change Android didn't report). */
        private const val CACHE_MS = 30_000L

        private val SUITES = setOf(
            "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        )

        private val REASONS = mapOf(
            200 to "OK", 204 to "No Content", 304 to "Not Modified", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden",
            404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 411 to "Length Required",
            413 to "Payload Too Large", 416 to "Range Not Satisfiable", 422 to "Unprocessable Content", 429 to "Too Many Requests",
            503 to "Service Unavailable", 206 to "Partial Content", 507 to "Insufficient Storage",
        )

        /** A status line's reason for [code] (what every answer of the server says). */
        internal fun reason(code: Int): String = REASONS[code] ?: "Error"
        /** An error's fixed message for [name]; an error without one is a bug, never an answer "Error". */
        internal fun message(name: String): String = requireNotNull(MESSAGES[name]) { "no message for error $name" }

        private val MESSAGES = mapOf(
            "bad_request" to "Bad request", "not_paired" to "Not paired", "pair_failed" to "Pairing failed",
            "not_found" to "Not found", "method_not_allowed" to "Method not allowed", "pair_closed" to "Pairing is not open",
            "length_required" to "Length required", "too_large" to "Too large", "no_frame" to "No frame",
            "rate_limited" to "Too many requests", "busy" to "Busy",
            "wrong_pin" to "Wrong PIN", "not_confirmed" to "Not confirmed", "unlock_pending" to "Already waiting",
            // docs/ROADMAP-5.md §2: the routes of the registry.
            "conflict" to "Changed on the phone", "op_failed" to "Not applied", "no_vault_key" to "No vault key",
            "not_store" to "Not the store PC", "phone_full" to "Not enough space",
            // A batch of /v1/ops whose setter threw after some ops were made (DeskOps).
            "internal" to "Not all made",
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
