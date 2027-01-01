package app.videobrowser.player.desk

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.videobrowser.player.R
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.dp
import java.util.concurrent.ConcurrentHashMap

/**
 * 🔒 Asking the phone's owner whether a PC or a TV may open the private area (docs/DESK.md
 * §8.8.1): a heads-up notification with Allow and Deny. Allow needs the phone unlocked by its
 * owner (a small screen that never shows over the lock screen); Deny never does. Exactly the same
 * for the real PIN and the decoy one: the text names the device only.
 */
class DeskConfirm(context: Context, private val scopes: DeskScopes) : DeskServer.Confirmer {
    private val app = context.applicationContext

    /** What's waiting, by token (base64url): the device's id and how it's named. Memory only. */
    private class Ask(val deviceId: String, val label: String)
    private val asks = ConcurrentHashMap<String, Ask>()

    override fun ask(device: DeskPairing.Device, token: ByteArray) {
        val t = DeskMath.b64u(token)
        asks.entries.removeAll { it.value.deviceId == device.id }
        asks[t] = Ask(device.id, device.label)
        channel(app)
        // Without notifications allowed nobody can answer: the request runs out (403 not_confirmed).
        if (!canAsk(app)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching { NotificationManagerCompat.from(app).notify(noteId(device.id), note(app, device.label, t, device.id)) }
    }

    override fun dismiss(device: DeskPairing.Device) {
        asks.entries.removeAll { it.value.deviceId == device.id }
        runCatching { NotificationManagerCompat.from(app).cancel(noteId(device.id)) }
    }

    /** The owner tapped Allow (with the phone unlocked): true when that request was still waiting. */
    fun allow(token: String?): Boolean = scopes.confirm(token?.let(DeskMath::unb64u))

    fun deny(token: String?): Boolean = scopes.deny(token?.let(DeskMath::unb64u))

    /** Who asked, while the request waits; null once it has ended. */
    fun label(token: String?): String? {
        if (token == null || !scopes.waiting(DeskMath.unb64u(token))) return null
        return asks[token]?.label
    }

    companion object {
        const val CHANNEL = "desk_confirm"
        const val EXTRA_TOKEN = "app.videobrowser.player.desk.TOKEN"
        const val EXTRA_ALLOW = "app.videobrowser.player.desk.ALLOW"
        const val ACTION_DENY = "app.videobrowser.player.desk.DENY"

        /** The one the running service answers through (null while it's off: every request has ended). */
        @SuppressLint("StaticFieldLeak") // holds the application context only
        @Volatile var current: DeskConfirm? = null

        /** One notification per device. */
        fun noteId(deviceId: String) = 0x5D00_0000 or (deviceId.hashCode() and 0xFFFF)

        /**
         * Can a request reach the owner at all: notifications allowed (on Android 13 and later,
         * asked for), and this channel not turned off on its own.
         */
        fun canAsk(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            val ch = runCatching { context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL) }.getOrNull()
            return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
        }

        fun channel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Requests from your PCs and TVs", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A PC or TV asks to open the private area"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }

        /** The request's notification: the device's name and nothing else; on the lock screen not even that. */
        fun note(context: Context, label: String, token: String, deviceId: String): Notification {
            val code = deviceId.hashCode() and 0xFFFF
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val screen = Intent(context, DeskConfirmActivity::class.java).putExtra(EXTRA_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            val open = PendingIntent.getActivity(context, code * 4, screen, flags)
            val allow = PendingIntent.getActivity(context, code * 4 + 1, Intent(screen).putExtra(EXTRA_ALLOW, true), flags)
            val deny = PendingIntent.getBroadcast(context, code * 4 + 2,
                Intent(context, DeskDenyReceiver::class.java).setAction(ACTION_DENY).putExtra(EXTRA_TOKEN, token), flags)
            val allowAction = NotificationCompat.Action.Builder(0, "Allow", allow)
                .apply { if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build()
            val public = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_lock)
                .setContentTitle("VB Player — Unlock your phone to answer a request")
                .build()
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_lock)
                .setContentTitle("Open the private area?")
                .setContentText("Asked by $label")
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(DeskMath.CONFIRM_MS)
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(allowAction)
                .addAction(0, "Deny", deny)
                .build()
        }
    }
}

/** 🔒 Deny from the notification: needs no unlock. */
class DeskDenyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DeskConfirm.ACTION_DENY) return
        DeskConfirm.current?.deny(intent.getStringExtra(DeskConfirm.EXTRA_TOKEN))
    }
}

/**
 * 🔒 Allowing a PC's or TV's request. Never over the lock screen (no showWhenLocked, no
 * turnScreenOn): Android has the owner unlock the phone first, and Allow checks again that it is.
 * No screenshots, not in the recent apps. Another app's window drawn over it (an overlay) is
 * hidden where Android allows, and a tap that came through one, even over part of the screen,
 * never counts as Allow.
 */
class DeskConfirmActivity : VBActivity() {
    private var token: String? = null
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) runCatching { window.setHideOverlayWindows(true) }
        token = intent.getStringExtra(DeskConfirm.EXTRA_TOKEN)
        val label = DeskConfirm.current?.label(token)
        status = TextView(this).apply { textSize = 15f; setPadding(0, dp(8), 0, dp(16)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
            addView(TextView(context).apply { text = "Open the private area?"; textSize = 20f })
            addView(status)
            filterTouchesWhenObscured = true
            addView(object : androidx.appcompat.widget.AppCompatButton(context) {
                // Android's own hook for this: a touch refused here never reaches the click.
                override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
                    if (obscured(event)) { if (event.actionMasked == MotionEvent.ACTION_UP) covered(); return false }
                    return super.onFilterTouchEventForSecurity(event)
                }
            }.apply {
                text = "Allow"; tag = "desk:allow"
                filterTouchesWhenObscured = true
                setOnClickListener { allow() }
            })
            addView(Button(context).apply { text = "Deny"; tag = "desk:deny"; setOnClickListener { DeskConfirm.current?.deny(token); finish() } })
        }
        setContentView(root)
        if (label == null) { ended(); return }
        status.text = "Asked by $label"
        // Came through the notification's Allow: that was the tap.
        if (savedInstanceState == null && intent.getBooleanExtra(DeskConfirm.EXTRA_ALLOW, false)) allow()
    }

    private fun ended() { status.text = "This request has ended" }

    private fun covered() { status.text = "Another app is drawn over this screen. Close it, then tap Allow." }

    /** Only with the phone unlocked: else Android's own unlock first, then it's allowed. */
    internal fun allow() {
        val km = getSystemService(KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { if (!km.isKeyguardLocked) confirmNow() }
            })
            return
        }
        confirmNow()
    }

    companion object {
        /** A touch that came through another app's window over this one, whole or in part: never a tap on Allow. */
        internal fun obscured(ev: MotionEvent): Boolean {
            val partly = if (Build.VERSION.SDK_INT >= 29) MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED else 0
            return ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or partly) != 0
        }
    }

    private fun confirmNow() {
        if (DeskConfirm.current?.allow(token) == true) finish() else ended()
    }
}
