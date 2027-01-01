package app.videobrowser.player.desk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.ui.SettingsActivity
import java.net.BindException
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 🖥 Keeps VB Desk's server up while desktop access is on: in the foreground, with a notification
 * and its ⏹ Stop. It listens on the home Wi-Fi's own address only, moves when that changes, and
 * waits while there's no Wi-Fi. Never started on its own: only from ⚙ Settings → 🖥 Desktop access.
 *
 * The server is the one of [DeskServerHolder]: turned on while the night window for the store PC
 * is open, it takes that server over on the same socket instead of binding a second one
 * (docs/ROADMAP-5.md §1.6.3). On Android 13 and older it also runs a transfer the owner tapped
 * ([transfer], §1.6.2) for as long as it lasts, with or without desktop access.
 */
class DeskService : Service() {
    companion object {
        private const val CHANNEL = "desk"
        private const val NOTE = 39418
        const val ACTION_STOP = "app.videobrowser.player.desk.STOP"
        /** 🔒 The notification's Lock: every PC's and TV's private area closes. */
        const val ACTION_LOCK = "app.videobrowser.player.desk.LOCK"
        /** Android's own (hidden) names for the hotspot and tethering broadcasts, both sticky. */
        private const val ACTION_AP = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val ACTION_TETHER = "android.net.conn.TETHER_STATE_CHANGED"
        private const val WAKE_MS = 2 * 60 * 60_000L

        @Volatile var running = false; private set
        /** Where PCs reach it ("192.168.1.20:39418"), or null while it isn't listening. */
        @Volatile var address: String? = null; private set
        /** What Settings shows under the switch. */
        @Volatile var status: String = ""; private set
        /** Told (on any thread) when [running], [address] or [status] change. */
        val listeners = CopyOnWriteArrayList<() -> Unit>()

        /** A transfer the owner started (Android 13 and older): the [EXTRA_TASK] runs to its end. */
        const val ACTION_TRANSFER = "app.videobrowser.player.desk.TRANSFER"
        const val EXTRA_TASK = "task"
        /** The transfer notification's Stop: the transfer stops at its next slice. */
        const val ACTION_STOP_TRANSFER = "app.videobrowser.player.desk.STOP_TRANSFER"

        /** True while a transfer runs in the service (desktop access may be off meanwhile). */
        @Volatile var transferring = false; private set

        /** Tests only: which Wi-Fi addresses it may listen on (docs/DESK.md §4.2's rule, or a test's loopback). */
        @Volatile internal var bindable: (java.net.InetAddress) -> Boolean = DeskMath::bindable

        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, DeskService::class.java))

        /** Desktop access off. A transfer running in the service goes on to its end. */
        fun stop(context: Context) {
            if (transferring) runCatching { context.startService(Intent(context, DeskService::class.java).setAction(ACTION_STOP)) }
            else context.stopService(Intent(context, DeskService::class.java))
        }

        /** Runs transfer task [taskId] in the foreground (from a tap, while the app is visible). */
        fun transfer(context: Context, taskId: String) = ContextCompat.startForegroundService(
            context, Intent(context, DeskService::class.java).setAction(ACTION_TRANSFER).putExtra(EXTRA_TASK, taskId),
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-desk-service").apply { isDaemon = true } }
    /** Set on the worker thread only; read on the main one too (a server that's gone no longer holds the locks). */
    @Volatile private var server: DeskServer? = null
    private var bound: LinkAddress? = null
    /** Touched on the worker thread only: each Wi-Fi network's own address, and the one served on. */
    private val nets = LinkedHashMap<Network, LinkAddress?>()
    private var boundNet: Network? = null
    /** The phone is a hotspot, or shares its connection over USB or Bluetooth: the server stays off then. */
    @Volatile private var sharing = false
    private var sharingReceiver: BroadcastReceiver? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** The one server, shared with the store window and transfers. */
    private lateinit var holder: DeskServerHolder
    /** 🔒 Which PC or TV has the private area open: the holder's, memory only (across rebinds). */
    private lateinit var scopes: DeskScopes
    private lateinit var confirm: DeskConfirm
    /** The phone's own lock: its lock button, quick lock and PIN changes (and screen off, when set) close devices' private areas. */
    private lateinit var phoneLock: (app.videobrowser.player.data.LockCause) -> Unit
    private val scopesChanged: () -> Unit = { main.post { if (running) runCatching { getSystemService(NotificationManager::class.java).notify(NOTE, note()) } } }
    /** Set to stop the running transfer ([transfer]). */
    @Volatile private var transferStop = false
    private var transferThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Store.init(this)
        holder = DeskServerHolder.get(this)
        scopes = holder.scopes
        phoneLock = DeskScopes.phoneLockHook(scopes) { Prefs.ready && Prefs.deskLockOnScreenOff }
        confirm = DeskConfirm(this, scopes)
        DeskConfirm.current = confirm
        app.videobrowser.player.data.Privacy.lockHooks += phoneLock
        scopes.changeListeners += scopesChanged
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Desktop access", NotificationManager.IMPORTANCE_LOW).apply {
                description = "While VB Desk on your PC can reach this phone"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A transfer's own notification from the first moment, when desktop access is off.
        if (intent?.action == ACTION_TRANSFER && transferThread?.isAlive != true && intent.getStringExtra(EXTRA_TASK) != null) transferring = true
        // Straight to Android, as ExportService does (AndroidX's helper drops newer types).
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTE, note())
        if (intent?.action == ACTION_STOP) { stopAccess(); return START_NOT_STICKY }
        if (intent?.action == ACTION_LOCK) { scopes.endAll(EndReason.PHONE_LOCK); if (!running && !transferring) stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_TRANSFER) { startTransfer(intent.getStringExtra(EXTRA_TASK)); return START_NOT_STICKY }
        if (intent?.action == ACTION_STOP_TRANSFER) { transferStop = true; if (!running && !transferring) stopSelf(); return START_NOT_STICKY }
        if (!running) {
            running = true
            set(null, "Waiting for Wi-Fi…")
            watchSharing()
            watchWifi()
        }
        return START_NOT_STICKY
    }

    /**
     * Desktop access off: the server is given back to the holder (a store window or a transfer
     * still using it keeps it, store-only), and the service ends unless a transfer still runs.
     */
    private fun stopAccess() {
        if (!transferring) { stopSelf(); return }
        if (!running) return
        running = false
        unwatch()
        worker.execute { releaseServer() }
        hold(false)
        set(null, failure ?: "Off")
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE, note()) }
    }

    /** On the main thread: runs transfer [taskId] on its own thread, once at a time. */
    private fun startTransfer(taskId: String?) {
        if (transferThread?.isAlive == true) return
        if (taskId == null) { transferring = false; if (!running) stopSelf(); return }
        transferring = true
        transferStop = false
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE, note()) }
        transferThread = Thread({
            runCatching { app.videobrowser.player.jobs.UserTransferJob.work(this, taskId) { transferStop } }
            main.post { transferDone() }
        }, "vb-desk-transfer").apply { isDaemon = true; start() }
    }

    private fun transferDone() {
        transferring = false
        transferThread = null
        if (!running) stopSelf()
        else runCatching { getSystemService(NotificationManager::class.java).notify(NOTE, note()) }
    }

    private fun note(): Notification {
        if (!running && transferring) return app.videobrowser.player.jobs.UserTransferJob.note(this, CHANNEL,
            PendingIntent.getService(this, 4, Intent(this, DeskService::class.java).setAction(ACTION_STOP_TRANSFER), PendingIntent.FLAG_IMMUTABLE))
        val stop = PendingIntent.getService(this, 1, Intent(this, DeskService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val title = "VB Player is open to your PCs on Wi-Fi"
        // The same line for the real private area and the decoy's.
        val openOn = scopes.open().mapNotNull { fp -> runCatching { DeskPairing.get(this).byFingerprint(fp)?.label }.getOrNull() }
        val public = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_grid).setContentTitle(title).build()
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_grid)
            .setContentTitle(title)
            .setContentText(DeskScopes.noteLine(openOn) ?: "Public videos only. Tap Stop to close it.")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
        if (openOn.isNotEmpty()) {
            val lock = PendingIntent.getService(this, 3, Intent(this, DeskService::class.java).setAction(ACTION_LOCK), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(0, "Lock", lock)
        }
        return b.addAction(0, "Stop", stop).build()
    }

    /**
     * Watches whether the phone is a hotspot or tethered (docs/DESK.md §4.2: the server stays off
     * then). Both broadcasts are sticky, so the state now comes at once.
     */
    private fun watchSharing() {
        var ap = false
        var tether = false
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    // 12 enabling, 13 on.
                    ACTION_AP -> ap = i.getIntExtra("wifi_state", 0) in 12..13
                    ACTION_TETHER -> tether = !i.getStringArrayListExtra("tetherArray").isNullOrEmpty()
                }
                val now = ap || tether
                if (now != sharing) { sharing = now; worker.execute { pick() } }
            }
        }
        sharingReceiver = r
        // One action at a time, so each sticky state is read here at once, before any Wi-Fi network is served on.
        for (action in listOf(ACTION_AP, ACTION_TETHER)) {
            runCatching { ContextCompat.registerReceiver(this, r, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED) }
                .getOrNull()?.let { r.onReceive(this, it) }
        }
    }

    private fun watchWifi() {
        val cm = getSystemService(ConnectivityManager::class.java)
        // Each event is for one network: losing an old one (a switch is make-before-break) leaves the new one served.
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { worker.execute { nets[network] = addressOf(lp); pick() } }
            override fun onLost(network: Network) { worker.execute { nets.remove(network); pick() } }
        }
        callback = cb
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(req, cb) }.onFailure { fail("Can't watch the Wi-Fi on this phone") }
    }

    /** The Wi-Fi's own private IPv4 address and its subnet (never loopback, cellular or a public address). */
    private fun addressOf(lp: LinkProperties): LinkAddress? =
        lp.linkAddresses.firstOrNull { it.address is Inet4Address && bindable(it.address) }

    /** On the worker thread: stays on the network served on while it has an address, else moves to another Wi-Fi one. */
    private fun pick() {
        val keep = boundNet?.takeIf { nets[it] != null }
        val net = keep ?: nets.entries.firstOrNull { it.value != null }?.key
        if (sharing) { rebind(null, null, "Off while this phone is a hotspot"); return }
        rebind(net, net?.let { nets[it] })
    }

    /** On the worker thread: listens on [addr] of [net], or stops listening when there's none. */
    private fun rebind(net: Network?, addr: LinkAddress?, waiting: String = "Waiting for Wi-Fi…") {
        if (!running) return
        if (addr != null && addr == bound && net == boundNet && server?.running == true) return
        if (net == null || addr == null) {
            releaseServer()
            main.post { hold(false) }
            set(null, waiting); return
        }
        // The holder's server: a store window's running one is taken over on the same socket,
        // and moved only when the address is another.
        val s = try {
            holder.acquire(DeskServerHolder.User.SERVICE, addr.address, addr.prefixLength)
        } catch (_: BindException) {
            releaseServer(); fail("Port ${DeskMath.PORT} is in use"); return
        } catch (e: Exception) {
            releaseServer(); fail("Couldn't start (${e.javaClass.simpleName})"); return
        }
        s.confirmer = confirm
        // Only the server now serving holds the locks (one stopped meanwhile is ignored).
        s.onActive = { on -> main.post { if (server === s) hold(on) } }
        if (server !== s) main.post { hold(false) }
        server = s
        bound = addr; boundNet = net
        // Taken over with a PC already connected: the locks are held from now on.
        if (s.active) main.post { if (server === s) hold(true) }
        set("${addr.address.hostAddress}:${DeskMath.PORT}", "On")
    }

    /** On the worker thread: this service no longer holds the server. */
    private fun releaseServer() {
        if (::holder.isInitialized) holder.release(DeskServerHolder.User.SERVICE)
        server = null; bound = null; boundNet = null
    }

    /** Why it stopped itself: still shown under the switch once it's off. */
    @Volatile private var failure: String? = null

    private fun fail(text: String) { failure = text; set(null, text); main.post { stopAccess() } }

    private fun set(addr: String?, text: String) {
        address = addr; status = text
        listeners.forEach { runCatching { it() } }
    }

    /** The wake lock's time out is renewed every hour while it's held, so a long film doesn't lose it. */
    private val renew = object : Runnable {
        override fun run() {
            wakeLock?.let { runCatching { it.acquire(WAKE_MS) } }
            if (wakeLock != null) main.postDelayed(this, WAKE_MS / 2)
        }
    }

    /** Wi-Fi and the processor kept awake only while a paired PC has a connection open (on the main thread). */
    @Suppress("DEPRECATION")
    private fun hold(on: Boolean) {
        if (on && running) {
            if (wifiLock == null) wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vb:desk").apply { setReferenceCounted(false); acquire() }
            if (wakeLock?.isHeld != true) {
                wakeLock = wakeLock ?: getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vb:desk").apply { setReferenceCounted(false) }
                wakeLock?.acquire(WAKE_MS)
                main.removeCallbacks(renew); main.postDelayed(renew, WAKE_MS / 2)
            }
        } else if (!on) {
            main.removeCallbacks(renew)
            runCatching { wifiLock?.release() }; wifiLock = null
            runCatching { wakeLock?.release() }; wakeLock = null
        }
    }

    /** Stops watching the Wi-Fi and the hotspot. */
    private fun unwatch() {
        callback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        callback = null
        sharingReceiver?.let { r -> runCatching { unregisterReceiver(r) } }
        sharingReceiver = null
    }

    override fun onDestroy() {
        running = false
        transferStop = true
        app.videobrowser.player.data.Privacy.lockHooks -= phoneLock
        scopes.changeListeners -= scopesChanged
        scopes.endAll(EndReason.STOPPED)
        if (DeskConfirm.current === confirm) DeskConfirm.current = null
        DeskAsks.shared.stopped()
        unwatch()
        // After any move still under way on the worker, so no server of this service's is left listening.
        worker.execute { releaseServer() }
        worker.shutdown()
        hold(false)
        set(null, failure ?: "Off")
        super.onDestroy()
    }
}
