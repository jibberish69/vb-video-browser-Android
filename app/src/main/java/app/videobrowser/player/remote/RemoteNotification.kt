package app.videobrowser.player.remote

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import app.videobrowser.player.R
import app.videobrowser.player.ui.TvRemoteActivity

/**
 * 🔔 The TV's controls in a notification, one for each TV that plays something for this phone
 * (docs/ROADMAP-5.md §12.1, §12.4). A session with a private video names nothing ("Clip 3 of 8"),
 * shows no actions on the lock screen, and its actions need the phone unlocked (Android 12 and
 * later by the system, before that by [Receiver]).
 */
object RemoteNotification {
    private const val CHANNEL = "tv_remote"
    internal const val NOTE = 39430
    /** Android takes the notification away itself after this, unless it's posted again (VB Player was stopped). */
    private const val TIMEOUT_MS = 10 * 60_000L

    private class Shown(val session: String, val text: String, val at: Long)
    /** By device id: what's posted now. Main thread only. */
    private val shown = HashMap<String, Shown>()

    private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java)

    /** Posts, updates or takes away each TV's notification. On the main thread. */
    fun update(context: Context, hub: RemoteHub) {
        val live = hub.live().associateBy { it.deviceId }
        val nm = manager(context)
        shown.keys.filter { it !in live }.forEach { shown.remove(it); nm.cancel(it, NOTE) }
        val now = android.os.SystemClock.elapsedRealtime()
        for ((device, v) in live) {
            val text = textOf(hub, v)
            val sig = "$text|${v.phase == RemoteHub.Phase.PLAYING}|${v.private}|${v.count}"
            val was = shown[device]
            if (was != null && was.session == v.id && was.text == sig && now - was.at < TIMEOUT_MS / 2) continue
            shown[device] = Shown(v.id, sig, now)
            runCatching {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "TV remote", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "While a TV plays something from this phone"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                })
                nm.notify(device, NOTE, build(context, v, text))
            }
        }
    }

    /** The second line. The notification is a public screen: a private session's names never go in it. */
    private fun textOf(hub: RemoteHub, v: RemoteHub.View): String {
        val problem = TvRemoteActivity.status(v)
        if (problem.isNotEmpty()) return problem
        val item = v.main?.item ?: return ""
        return if (v.private) "Clip ${item + 1} of ${v.count}" else hub.label(v.id, item, privateScreen = false)
    }

    internal fun build(context: Context, v: RemoteHub.View, text: String): Notification {
        val title = "Playing on ${v.tvName}"
        val playing = v.phase == RemoteHub.Phase.PLAYING || v.phase == RemoteHub.Phase.STARTING
        // Android shows five at most.
        val actions = buildList {
            if (v.count > 1) add(Triple(PREV, "Previous", R.drawable.ic_rewind)) else add(Triple(BACK, "Back 10 seconds", R.drawable.ic_rewind))
            add(if (playing) Triple(PAUSE, "Pause", R.drawable.ic_pause) else Triple(PLAY, "Play", R.drawable.ic_play))
            if (v.count > 1) add(Triple(NEXT, "Next", R.drawable.ic_next)) else add(Triple(FORWARD, "Forward 10 seconds", R.drawable.ic_forward))
            add(Triple(STOP, "Stop", R.drawable.ic_close))
        }.map { (cmd, label, icon) -> action(context, v, cmd, label, icon) }
        val locked = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_grid).setContentTitle(title)
        // On the lock screen: the TV's name, and the buttons only when nothing private plays.
        if (!v.private) { actions.forEach { locked.addAction(it) }; locked.setStyle(style()) }
        val open = PendingIntent.getActivity(context, 0,
            TvRemoteActivity.intent(context, v.id, private = false).setData(Uri.parse("vbremote:${v.id}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_grid).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setTimeoutAfter(TIMEOUT_MS)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(locked.build())
            .apply { actions.forEach { addAction(it) } }.setStyle(style()).build()
    }

    private fun style() = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)

    private fun action(context: Context, v: RemoteHub.View, cmd: String, label: String, icon: Int): Notification.Action {
        val i = Intent(context, Receiver::class.java).setAction(cmd).setData(Uri.parse("vbremote:${v.id}"))
            .putExtra(EXTRA_SESSION, v.id).putExtra(EXTRA_TV, v.deviceId)
        val pi = PendingIntent.getBroadcast(context, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(context, icon), label, pi)
            .apply { if (v.private && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build()
    }

    internal const val PREV = "app.videobrowser.player.remote.PREV"
    internal const val NEXT = "app.videobrowser.player.remote.NEXT"
    internal const val BACK = "app.videobrowser.player.remote.BACK"
    internal const val FORWARD = "app.videobrowser.player.remote.FORWARD"
    internal const val PLAY = "app.videobrowser.player.remote.PLAY"
    internal const val PAUSE = "app.videobrowser.player.remote.PAUSE"
    internal const val STOP = "app.videobrowser.player.remote.STOP"
    private const val EXTRA_SESSION = "session"
    private const val EXTRA_TV = "tv"

    internal fun command(action: String?): RemoteHub.Command? = when (action) {
        PREV -> RemoteHub.Command.Prev
        NEXT -> RemoteHub.Command.Next
        BACK -> RemoteHub.Command.Step(-TvRemoteActivity.STEP_MS)
        FORWARD -> RemoteHub.Command.Step(TvRemoteActivity.STEP_MS)
        PLAY -> RemoteHub.Command.Play
        PAUSE -> RemoteHub.Command.Pause
        STOP -> RemoteHub.Command.Stop
        else -> null
    }

    /** The notification's buttons. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val command = command(intent.action) ?: return
            val session = intent.getStringExtra(EXTRA_SESSION) ?: return
            val hub = RemoteHub.current
            val view = hub?.view(session)
            // VB Player was stopped since: nothing is known of that session any more.
            if (view == null) { intent.getStringExtra(EXTRA_TV)?.let { manager(context).cancel(it, NOTE) }; return }
            // A private session's buttons need the phone unlocked (Stop is always fine).
            if (view.private && command != RemoteHub.Command.Stop && context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
            hub.control(session, command)
        }
    }

    internal fun resetForTest() = shown.clear()
}
