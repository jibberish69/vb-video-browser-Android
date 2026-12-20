package app.videobrowser.player.jobs

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskServerHolder
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 🌙 The window for the store PC (docs/ROADMAP-5.md §1.6.3): a few minutes at night, while the
 * phone charges on the home Wi-Fi, when the store PC can reach the phone's desk server.
 *
 * - Desktop access on: the server is already up, full; the window only uses it.
 * - Off: the window starts the server itself, inside the job, in [DeskServer.Mode.STORE_ONLY],
 *   on the home Wi-Fi's own address, holding a WifiLock and a partial wake lock while it's open.
 *   It closes when the work is done, after [WINDOW_MS], or when Android stops the job.
 * - Either way the server is [DeskServerHolder]'s: one server, one port.
 *
 * Also keeps which paired PC is the store PC (a device id, in its own prefs file).
 */
object StoreWindow {
    /** The most a window stays open. */
    const val WINDOW_MS = 9 * 60_000L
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
    ) : Closeable {
        @Volatile private var closed = false
        /** The server now (Desktop access may have moved it to another address meanwhile); null once it's gone. */
        val server: DeskServer? get() = if (closed) null else holder.current()
        /** Is Desktop access serving through it too (full mode)? */
        val shared: Boolean get() = server?.mode == DeskServer.Mode.FULL

        override fun close() {
            if (closed) return
            closed = true
            runCatching { locks?.release() }
            holder.release(user)
        }
    }

    /** The WifiLock and the partial wake lock a window holds while it's open. */
    internal class Locks(c: Context) {
        @Suppress("DEPRECATION")
        private val wifi = runCatching {
            c.applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vb:store").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        private val wake = runCatching {
            c.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vb:store").apply { setReferenceCounted(false); acquire(WINDOW_MS + 60_000) }
        }.getOrNull()

        fun release() {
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
        holder.join(user) ?: run {
            val h = home() ?: return null
            runCatching { holder.acquire(user, h.address, h.prefix, port) }.getOrNull()
        } ?: return null
        return Window(holder, user, if (locks) Locks(c) else null)
    }
}
