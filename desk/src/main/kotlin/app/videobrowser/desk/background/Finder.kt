package app.videobrowser.desk.background

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.DeskTls
import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.Sealer
import app.videobrowser.player.desk.DeskMath
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * 🔭 Finds the paired phone in the background, on the home network only (ROADMAP-5 §1.7, §16
 * decision 4):
 *
 * - **Away from home** (the PC's network isn't the one recorded when it last reached the phone):
 *   nothing is sent at all.
 * - **No home recorded yet** (the first run after pairing or after this update, a phone forgotten
 *   and paired again): the background sends nothing either, no probe, no sweep, no mailbox poll,
 *   since the PC may be on any network. VB Desk's own requests to the phone's last address
 *   ([mayTalk]) make the first contact, and [reached] records that network as home.
 * - At home, every [PROBE_MS]: a pinned TLS handshake with the phone's last address. A refused
 *   connection costs nothing.
 * - After [SWEEP_AFTER_MS] of failures, a **sweep** of the PC's own /24 on the phone's port: at
 *   most 254 short connects, [PARALLEL] at a time, [CONNECT_MS] each. A host counts only when its
 *   TLS shows the pinned fingerprint. Networks larger than a /24 fall back to the last address
 *   only. No mDNS: VB Desk opens no listening socket.
 * - When the phone is reached (here or by anything else, [reached]), the network is recorded as
 *   home.
 */
class Finder(
    /** True when [host]:[port] answers TLS with the pinned phone's certificate. */
    private val probe: (host: String, port: Int) -> Boolean,
    private val network: NetworkId.Platform,
    private val home: HomeNetwork,
    private val now: () -> Long = System::currentTimeMillis,
    /** Where a sweep looks: the hosts of the PC's /24 (every port the phone's), in order. */
    private val sweepTargets: (NetworkId, Int) -> List<Pair<String, Int>> = ::slash24,
    private val parallel: Int = PARALLEL,
    /** Which last addresses may be probed (typed private IPv4 addresses; the tests allow loopback). */
    private val allowed: (String) -> Boolean = { DeskMath.bindableHost(it) },
) {
    enum class State { UNKNOWN, AWAY, FOUND, LOST, SEARCHING }

    /** What a [tick] decided. [host] and [port] are where the phone answered; [moved] when that isn't the last address. */
    data class Result(val state: State, val host: String? = null, val port: Int = 0, val moved: Boolean = false, val probed: Boolean = false)

    @Volatile var state: State = State.UNKNOWN; private set
    private var nextProbeAt = 0L
    private var failingSince = 0L
    private var nextSweepAt = 0L

    /** "Away from home" when the PC isn't on the recorded home network (nothing is sent then). */
    val away: Boolean get() = state == State.AWAY

    /**
     * True when the PC is on [phone]'s recorded home network (checked before any background
     * request). False while no home is recorded: the background never talks before VB Desk itself
     * has reached the phone.
     */
    fun atHome(phone: PairedPhone): Boolean {
        val rec = home.get(phone.fp) ?: return false
        val cur = network.current() ?: return false
        return cur.sameNetworkAs(rec)
    }

    /** True when a home network is recorded for [phone]. */
    fun recorded(phone: PairedPhone): Boolean = home.get(phone.fp) != null

    /**
     * True when VB Desk's own requests (the window's polls, the owner's edits) may go to [phone]:
     * at home, or, before any home is recorded, to the phone's last address only (that first
     * contact is what records home). Never on another network once one is recorded.
     */
    fun mayTalk(phone: PairedPhone): Boolean = !recorded(phone) || atHome(phone)

    /** [phoneFp] was forgotten: its home network goes, and the search starts over. */
    @Synchronized fun forget(phoneFp: String) {
        home.forget(phoneFp)
        state = State.UNKNOWN
        failingSince = 0
        nextProbeAt = 0
        nextSweepAt = 0
    }

    /** The phone answered (to anything): this network is home, and the search rests. */
    @Synchronized fun reached(phone: PairedPhone) {
        network.current()?.let { home.set(phone.fp, it) }
        failingSince = 0
        nextProbeAt = now() + PROBE_MS
        state = State.FOUND
    }

    /** Called often (every few seconds); probes or sweeps only when it is time, and only at home. */
    @Synchronized fun tick(phone: PairedPhone): Result {
        val t = now()
        val cur = network.current()
        // Nothing recorded yet: the PC may be anywhere (a cafe, a hotel), so nothing is sent.
        val rec = home.get(phone.fp) ?: run {
            state = State.UNKNOWN
            failingSince = 0
            nextProbeAt = 0
            return Result(State.UNKNOWN)
        }
        if (cur == null || !cur.sameNetworkAs(rec)) {
            state = State.AWAY
            failingSince = 0
            nextProbeAt = 0
            return Result(State.AWAY)
        }
        if (state == State.AWAY) state = State.UNKNOWN
        if (t < nextProbeAt) return Result(state)
        nextProbeAt = t + PROBE_MS
        if (allowed(phone.host) && probe(phone.host, phone.port)) {
            home.set(phone.fp, cur)
            failingSince = 0
            state = State.FOUND
            return Result(State.FOUND, phone.host, phone.port, moved = false, probed = true)
        }
        if (failingSince == 0L) failingSince = t
        state = State.LOST
        if (t - failingSince < SWEEP_AFTER_MS || t < nextSweepAt) return Result(State.LOST, probed = true)
        nextSweepAt = t + SWEEP_AFTER_MS
        state = State.SEARCHING
        val hit = sweep(sweepTargets(cur, phone.port).filter { it.first != phone.host || it.second != phone.port })
        if (hit == null) { state = State.LOST; return Result(State.LOST, probed = true) }
        home.set(phone.fp, cur)
        failingSince = 0
        state = State.FOUND
        return Result(State.FOUND, hit.first, hit.second, moved = true, probed = true)
    }

    /** Tries [targets], [parallel] at a time; the first that shows the pinned certificate. */
    private fun sweep(targets: List<Pair<String, Int>>): Pair<String, Int>? {
        if (targets.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(parallel.coerceIn(1, PARALLEL)) { r -> Thread(r, "vbdesk-sweep").apply { isDaemon = true } }
        try {
            val cs = ExecutorCompletionService<Pair<String, Int>?>(pool)
            for (t in targets.take(MAX_SWEEP)) cs.submit(Callable { if (runCatching { probe(t.first, t.second) }.getOrDefault(false)) t else null })
            repeat(targets.size.coerceAtMost(MAX_SWEEP)) {
                val r = cs.poll(30, TimeUnit.SECONDS)?.get() ?: return@repeat
                return r
            }
            return null
        } finally { pool.shutdownNow() }
    }

    /** Ticks on a daemon thread every [everyMs] until [stop]; [onResult] hears each probe's outcome. */
    fun start(phone: () -> PairedPhone?, onResult: (Result) -> Unit, everyMs: Long = 5_000): Thread =
        Thread({
            while (!Thread.currentThread().isInterrupted) {
                val p = phone()
                if (p != null) runCatching { tick(p) }.onSuccess { if (it.probed || it.state == State.AWAY) onResult(it) }
                try { Thread.sleep(everyMs) } catch (_: InterruptedException) { return@Thread }
            }
        }, "vbdesk-finder").apply { isDaemon = true; start() }

    companion object {
        const val PROBE_MS = 60_000L
        const val SWEEP_AFTER_MS = 10 * 60_000L
        const val PARALLEL = 16
        const val CONNECT_MS = 1_000
        const val MAX_SWEEP = 254

        /** The hosts .1 to .254 of the PC's /24, without the PC itself; none when the network is larger than a /24. */
        fun slash24(net: NetworkId, port: Int): List<Pair<String, Int>> {
            if (net.prefix < 24) return emptyList()
            val own = runCatching { InetAddress.getByName(net.localAddress) }.getOrNull()?.address ?: return emptyList()
            if (own.size != 4) return emptyList()
            val base = "${own[0].toInt() and 0xff}.${own[1].toInt() and 0xff}.${own[2].toInt() and 0xff}."
            return (1..254).map { "$base$it" }.filter { it != net.localAddress && DeskMath.bindableHost(it) }.map { it to port }
        }

        /**
         * A pinned TLS handshake with [host]:[port] (never through a proxy): true only when the
         * certificate there is the phone's ([pinnedFp]). Nothing else is sent.
         */
        fun pinnedProbe(identity: DesktopIdentity, pinnedFp: ByteArray, connectMs: Int = CONNECT_MS, allowed: (InetAddress) -> Boolean = DeskMath::bindable): (String, Int) -> Boolean = { host, port ->
            runCatching {
                val addr = InetAddress.getByName(host)
                require(IPV4.matches(host) && allowed(addr))
                val ctx = DeskTls.context(identity, DeskTls.Pinned(pinnedFp))
                Socket(Proxy.NO_PROXY).use { raw ->
                    raw.connect(InetSocketAddress(addr, port), connectMs)
                    raw.soTimeout = connectMs * 3
                    (ctx.socketFactory.createSocket(raw, host, port, false) as SSLSocket).use { s ->
                        s.sslParameters = DeskTls.parameters(ctx)
                        s.startHandshake()
                        DeskMath.same(DeskMath.fingerprint(s.session.peerCertificates[0].encoded), pinnedFp)
                    }
                }
            }.getOrDefault(false)
        }

        private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    }
}

/** A typed IPv4 address on a home network (no names are looked up). */
internal fun DeskMath.bindableHost(host: String): Boolean =
    Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host) && runCatching { bindable(InetAddress.getByName(host)) }.getOrDefault(false)

/**
 * 🏠 The home network recorded for each phone, in `home-network.json` (sealed like the paired
 * phones: DPAPI on Windows). Only the gateway's MAC and the subnet. A sealer that doesn't work
 * keeps it in memory only.
 */
class HomeNetwork(private val dir: Path?, private val sealer: Sealer = Sealer.forThisPc()) {
    private val memory = HashMap<String, NetworkId>()
    private var loaded = false

    @Synchronized fun get(phoneFp: String): NetworkId? { load(); return memory[phoneFp] }

    @Synchronized fun set(phoneFp: String, id: NetworkId) {
        load()
        val kept = NetworkId(id.gatewayMac, id.network)
        if (memory[phoneFp] == kept) return
        memory[phoneFp] = kept
        save()
    }

    @Synchronized fun forget(phoneFp: String) { load(); if (memory.remove(phoneFp) != null) save() }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = file() ?: return
        if (sealer is Sealer.Unavailable || !Files.exists(f)) return
        val o = runCatching { J.parse(String(sealer.open(Files.readAllBytes(f)), Charsets.UTF_8)) }.getOrNull() ?: return
        if (o.int("v") != 1) return
        for ((fp, e) in o) {
            val n = e as? kotlinx.serialization.json.JsonObject ?: continue
            val mac = NetworkId.normalMac(n.str("mac")) ?: continue
            memory[fp] = NetworkId(mac, n.str("network"))
        }
    }

    private fun save() {
        val f = file() ?: return
        if (sealer is Sealer.Unavailable) return
        val json = kotlinx.serialization.json.JsonObject(
            mapOf("v" to kotlinx.serialization.json.JsonPrimitive(1)) + memory.mapValues { (_, n) -> J.obj("mac" to n.gatewayMac, "network" to n.network) },
        )
        runCatching { DeskFiles.writePrivate(f, sealer.seal(json.toString().toByteArray(Charsets.UTF_8))) }
    }

    private fun file(): Path? = dir?.resolve(FILE + sealer.suffix)

    companion object { const val FILE = "home-network.json" }
}
