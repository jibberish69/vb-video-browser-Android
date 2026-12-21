package app.videobrowser.player.jobs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskServerHolder
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🌙 The window for the store PC (docs/ROADMAP-5.md §1.6.3): a few minutes at night, while the
 * phone charges on the home Wi-Fi, when the store PC can reach the phone's desk server.
 *
 * - Desktop access on: the server is already up, full; the window only uses it.
 * - Off: the window starts the server itself, inside the job, in [DeskServer.Mode.STORE_ONLY],
 *   on the home Wi-Fi's own address, holding a WifiLock and a partial wake lock while it's open.
 *   It closes when the work is done, after [WINDOW_MS], or when Android stops the job. A
 *   transfer's window ([DeskServerHolder.User.TRANSFER]) can last hours: its wake lock is renewed
 *   until it closes.
 * - The Wi-Fi lost or the phone sharing its connection while Desktop access is off: the server
 *   stops at once ([watch]) and the window is [Window.lost], so its work stops too.
 * - Either way the server is [DeskServerHolder]'s: one server, one port.
 *
 * Also keeps which paired PC is the store PC (a device id, in its own prefs file).
 */
object StoreWindow {
    /** The most a window stays open. */
    const val WINDOW_MS = 9 * 60_000L
    /** A transfer's wake lock times out after this unless renewed (every half of it, while the window is open). */
    const val RENEW_MS = 30 * 60_000L
    /** A store PC not seen for this long doesn't count ([Need.STORE_PC]). */
    const val SEEN_MS = 30L * 24 * 60 * 60_000
    private const val FILE = "store_pc"

    /** Android's own (hidden) names for the hotspot and tethering broadcasts, both sticky (as DeskService reads them). */
    private const val ACTION_AP = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    private const val ACTION_TETHER = "android.net.conn.TETHER_STATE_CHANGED"

    /* ---------- 💾 the store PC ---------- */

    /** The store PC's device id, or null when none is picked. */
    fun storePcId(c: Context): String? = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("id", null)

    /** Picks the store PC by its device id (null: none). Paired again, a PC has a new id and stops being it. */
    fun setStorePc(c: Context, id: String?) {
        val e = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        if (id == null) e.remove("id") else e.putString("id", id)
        e.apply()
    }

    /** Is [device] (the store PC's record, or null when it's no longer paired) one that counts at [now]? */
    fun usable(device: DeskPairing.Device?, now: Long): Boolean =
        device != null && device.kind == DeskPairing.PC && now - device.lastSeen in 0..SEEN_MS

    /** [Need.STORE_PC]: a store PC is picked, still paired, and was seen in the last 30 days. */
    fun storePcReady(c: Context, now: Long): Boolean {
        val id = storePcId(c) ?: return false
        val d = runCatching { DeskPairing.get(c).devices().firstOrNull { it.id == id } }.getOrNull()
        return usable(d, now)
    }

    /* ---------- 📶 the home Wi-Fi ---------- */

    /** An address the desk server may listen on, with its subnet. */
    class Home(val address: InetAddress, val prefix: Int)

    /**
     * docs/DESK.md §4.2's rules, pure: the active network is Wi-Fi ([wifi]), it has a private IPv4
     * address (the first of [addresses], with its prefix), and the phone isn't sharing its
     * connection ([sharing]: a hotspot or tethering). Null when any of them fails.
     */
    fun pickHome(wifi: Boolean, addresses: List<Pair<InetAddress, Int>>, sharing: Boolean): Home? {
        if (!wifi || sharing) return null
        val (a, p) = addresses.firstOrNull { (a, _) -> a is Inet4Address && DeskMath.bindable(a) } ?: return null
        return Home(a, p)
    }

    /** The home Wi-Fi's address now ([Need.HOME_WIFI] holds when it isn't null). */
    fun home(c: Context): Home? = runCatching {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return null
        val net = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(net) ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        pickHome(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI), lp.linkAddresses.map { it.address to it.prefixLength }, sharing(c))
    }.getOrNull()

    /** Does a Wi-Fi network have [at] as its own address now? */
    fun carries(c: Context, at: InetAddress): Boolean = runCatching {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                cm.getLinkProperties(n)?.linkAddresses?.any { it.address == at } == true
        }
    }.getOrDefault(false)

    /**
     * Watches the Wi-Fi a server listens on at [at], for [DeskServerHolder] while Desktop access
     * doesn't: [lost] is called once (on any thread, maybe before this returns) when no Wi-Fi
     * network has that address any more ([carries], then each network's changes), or when the
     * phone is a hotspot or tethered (docs/DESK.md §4.2). Close what it returns to stop watching.
     */
    fun watch(c: Context, at: InetAddress, lost: () -> Unit, carried: () -> Boolean = { carries(c, at) }): AutoCloseable {
        val app = c.applicationContext
        val once = AtomicBoolean(false)
        val fire = { if (once.compareAndSet(false, true)) runCatching { lost() } }
        val shared = Collections.synchronizedSet(HashSet<String>())
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    // 12 enabling, 13 on.
                    ACTION_AP -> if (i.getIntExtra("wifi_state", 0) in 12..13) shared += ACTION_AP else shared -= ACTION_AP
                    ACTION_TETHER -> if (!i.getStringArrayListExtra("tetherArray").isNullOrEmpty()) shared += ACTION_TETHER else shared -= ACTION_TETHER
                }
                if (shared.isNotEmpty()) fire()
            }
        }
        val ours = Collections.synchronizedSet(HashSet<Network>())
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                if (lp.linkAddresses.any { it.address == at }) ours += network else if (ours.remove(network)) fire()
            }
            override fun onLost(network: Network) { if (ours.remove(network)) fire() }
        }
        val cm = app.getSystemService(ConnectivityManager::class.java)
        // The callback first: a network lost after it is seen going, one lost before isn't carried.
        val watching = runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb) }.isSuccess
        val registered = ArrayList<BroadcastReceiver>()
        for (action in listOf(ACTION_AP, ACTION_TETHER)) {
            runCatching { ContextCompat.registerReceiver(app, r, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED) }
                .onSuccess { registered += r }.getOrNull()?.let { r.onReceive(app, it) }
        }
        if (!watching || !carried()) fire()
        return AutoCloseable {
            if (watching) runCatching { cm.unregisterNetworkCallback(cb) }
            if (registered.isNotEmpty()) runCatching { app.unregisterReceiver(r) }
        }
    }

    /** Is the phone a hotspot, or tethered? Read from the sticky broadcasts (no receiver kept). */
    fun sharing(c: Context): Boolean {
        fun sticky(action: String): Intent? =
            runCatching { ContextCompat.registerReceiver(c, null, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED) }.getOrNull()
        val ap = sticky(ACTION_AP)?.getIntExtra("wifi_state", 0) in 12..13
        val tether = !sticky(ACTION_TETHER)?.getStringArrayListExtra("tetherArray").isNullOrEmpty()
        return ap || tether
    }

    /* ---------- 🪟 the window ---------- */

    /** An open window: [close] it when the work is done (or [WINDOW_MS] passed, or the job was stopped). */
    class Window internal constructor(
        private val holder: DeskServerHolder,
        private val user: DeskServerHolder.User,
        private val locks: Locks?,
        /** The holder's [DeskServerHolder.cuts] when it opened. */
        private val cutsAtOpen: Int = holder.cuts(),
    ) : Closeable {
        @Volatile private var closed = false
        /** The server now (Desktop access may have moved it to another address meanwhile); null once it's gone. */
        val server: DeskServer? get() = if (closed || lost) null else holder.current()
        /** Is Desktop access serving through it too (full mode)? */
        val shared: Boolean get() = server?.mode == DeskServer.Mode.FULL
        /** Its server stopped because the Wi-Fi went or the phone shares its connection: the work stops. */
        val lost: Boolean get() = holder.cuts() != cutsAtOpen

        override fun close() {
            if (closed) return
            closed = true
            runCatching { locks?.release() }
            holder.release(user)
        }
    }

    /**
     * The WifiLock and the partial wake lock a window holds while it's open. A night window's wake
     * lock times out a minute after [WINDOW_MS]; a transfer's ([renewing]) is renewed until [release].
     */
    internal class Locks(c: Context, private val renewing: Boolean = false) {
        @Suppress("DEPRECATION")
        private val wifi = runCatching {
            c.applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vb:store").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        private val wake = runCatching {
            c.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vb:store").apply { setReferenceCounted(false); acquire(if (renewing) RENEW_MS else WINDOW_MS + 60_000) }
        }.getOrNull()
        @Volatile private var released = false
        private val main = Handler(Looper.getMainLooper())
        private val renew = object : Runnable {
            override fun run() {
                if (released) return
                runCatching { wake?.acquire(RENEW_MS) }
                main.postDelayed(this, RENEW_MS / 2)
            }
        }

        init { if (renewing && wake != null) main.postDelayed(renew, RENEW_MS / 2) }

        fun release() {
            released = true
            main.removeCallbacks(renew)
            runCatching { wifi?.release() }
            runCatching { wake?.release() }
        }
    }

    /**
     * Opens a window as [user]: the running server when there is one (Desktop access, or another
     * window), else a new store-only one on the home Wi-Fi's address. Null when there's no home
     * Wi-Fi or the port can't be had; nothing is held then.
     */
    fun open(
        c: Context,
        user: DeskServerHolder.User = DeskServerHolder.User.WINDOW,
        holder: DeskServerHolder = DeskServerHolder.get(c),
        home: () -> Home? = { home(c) },
        port: Int = DeskMath.PORT,
        locks: Boolean = true,
    ): Window? {
        val cuts = holder.cuts()
        holder.join(user) ?: run {
            val h = home() ?: return null
            runCatching { holder.acquire(user, h.address, h.prefix, port) }.getOrNull()
        } ?: return null
        val w = Window(holder, user, if (locks) Locks(c, renewing = user == DeskServerHolder.User.TRANSFER) else null, cuts)
        // Its network went while it opened (the phone shares its connection, say): nothing is held.
        if (w.lost) { w.close(); return null }
        return w
    }
}
