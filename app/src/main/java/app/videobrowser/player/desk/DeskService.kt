package app.videobrowser.player.desk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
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
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 🖥 Keeps VB Desk's server up while desktop access is on: in the foreground, with a notification
 * and its ⏹ Stop. It listens on the home Wi-Fi's own address only, moves when that changes, and
 * waits while there's no Wi-Fi. Never started on its own: only from ⚙ Settings → 🖥 Desktop access.
 */
class DeskService : Service() {
    companion object {
        private const val CHANNEL = "desk"
        private const val NOTE = 39418
        const val ACTION_STOP = "app.videobrowser.player.desk.STOP"

        @Volatile var running = false; private set
        /** Where PCs reach it ("192.168.1.20:39418"), or null while it isn't listening. */
        @Volatile var address: String? = null; private set
        /** What Settings shows under the switch. */
        @Volatile var status: String = ""; private set
        /** Told (on any thread) when [running], [address] or [status] change. */
        val listeners = CopyOnWriteArrayList<() -> Unit>()

        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, DeskService::class.java))
        fun stop(context: Context) { context.stopService(Intent(context, DeskService::class.java)) }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-desk-service").apply { isDaemon = true } }
    /** Touched on the worker thread only. */
    private var server: DeskServer? = null
    private var bound: InetAddress? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Store.init(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Desktop access", NotificationManager.IMPORTANCE_LOW).apply {
                description = "While VB Desk on your PC can reach this phone"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Straight to Android, as ExportService does (AndroidX's helper drops newer types).
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTE, note())
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (!running) {
            running = true
            set(null, "Waiting for Wi-Fi…")
            watchWifi()
        }
        return START_NOT_STICKY
    }

    private fun note(): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, DeskService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_grid)
            .setContentTitle("VB Player is open to your PCs on Wi-Fi")
            .setContentText("Public videos only. Tap Stop to close it.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun watchWifi() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { worker.execute { rebind(addressOf(lp)) } }
            override fun onLost(network: Network) { worker.execute { rebind(null) } }
        }
        callback = cb
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(req, cb) }.onFailure { set(null, "Can't watch the Wi-Fi on this phone"); main.post { stopSelf() } }
    }

    /** The Wi-Fi's own private IPv4 address (never loopback, cellular or a public address). */
    private fun addressOf(lp: LinkProperties): InetAddress? =
        lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && DeskMath.bindable(it) }

    /** On the worker thread: listens on [addr], or stops listening when there's none. */
    private fun rebind(addr: InetAddress?) {
        if (!running) return
        if (addr != null && addr == bound && server?.running == true) return
        server?.stop(); server = null; bound = null
        main.post { hold(false) }
        if (addr == null) { set(null, "Waiting for Wi-Fi…"); return }
        val s = try {
            DeskServer(DeskIdentity.get(this), DeskPairing.get(this), PhoneLibrary(this)).apply {
                onActive = { on -> main.post { hold(on) } }
                start(addr)
            }
        } catch (_: BindException) {
            set(null, "Port ${DeskMath.PORT} is in use"); main.post { stopSelf() }; return
        } catch (e: Exception) {
            set(null, "Couldn't start (${e.javaClass.simpleName})"); main.post { stopSelf() }; return
        }
        server = s; bound = addr
        set("${addr.hostAddress}:${DeskMath.PORT}", "On")
    }

    private fun set(addr: String?, text: String) {
        address = addr; status = text
        listeners.forEach { runCatching { it() } }
    }

    /** Wi-Fi and the processor kept awake only while a paired PC has a connection open. */
    @Suppress("DEPRECATION")
    private fun hold(on: Boolean) {
        if (on) {
            if (wifiLock == null) wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vb:desk").apply { setReferenceCounted(false); acquire() }
            if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vb:desk").apply { setReferenceCounted(false); acquire(2 * 60 * 60_000L) }
        } else {
            runCatching { wifiLock?.release() }; wifiLock = null
            runCatching { wakeLock?.release() }; wakeLock = null
        }
    }

    override fun onDestroy() {
        running = false
        callback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        callback = null
        // After any move still under way on the worker, so no server is left listening.
        worker.execute { server?.stop(); server = null; bound = null }
        worker.shutdown()
        hold(false)
        set(null, "Off")
        super.onDestroy()
    }
}
