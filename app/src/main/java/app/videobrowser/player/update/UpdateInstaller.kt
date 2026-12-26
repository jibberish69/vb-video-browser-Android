package app.videobrowser.player.update

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.File

/**
 * ⬆ Hands a checked update to Android's own installer, which always asks the owner first. Only this
 * app, only over itself; nothing is ever uninstalled.
 */
object UpdateInstaller {
    const val ACTION_STATUS = "app.videobrowser.player.update.STATUS"

    /** Samsung's words for where the switch is. No app can open that page itself, or see the switch. */
    const val AUTO_BLOCKER_PATH = "Settings > Security and privacy > Auto Blocker."

    sealed class Event {
        /** Android asks the owner: this screen must be opened. */
        class Confirm(val intent: Intent) : Event()
        object Done : Event()
        class Failed(val failure: Failure) : Event()
    }

    /** [autoBlocker]: turning Auto Blocker off is worth another try. */
    data class Failure(val text: String, val autoBlocker: Boolean)

    /** The update screen while it's in front (main thread). What comes in between waits in [waiting]. */
    var listener: ((Event) -> Unit)? = null
        set(v) {
            field = v
            val w = waiting
            if (v != null && w != null) { waiting = null; v(w) }
        }
    @Volatile private var waiting: Event? = null

    fun isSamsung(manufacturer: String? = Build.MANUFACTURER) = "samsung".equals(manufacturer?.trim(), ignoreCase = true)

    /** May this app ask Android to install at all (Android's "Install unknown apps" for VB Player)? */
    fun canAsk(context: Context): Boolean = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    // ---- Android's settings

    /** Opens the first of [intents] some screen handles; false when none does. */
    fun openFirst(context: Context, intents: List<Intent>): Boolean = intents.any { i ->
        // Started rather than looked up first: Android 11 and later may hide who'd handle it.
        if (context !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(i); true }
        catch (e: ActivityNotFoundException) { false }
        catch (e: SecurityException) { false }
    }

    /** The nearest an app can get to Auto Blocker: the security settings, else Settings itself. */
    fun securitySettings() = listOf(Intent(Settings.ACTION_SECURITY_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    fun openSecuritySettings(context: Context) = openFirst(context, securitySettings())

    fun openUnknownSources(context: Context) = openFirst(context, listOf(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
        Intent(Settings.ACTION_SETTINGS),
    ))

    // ---- Installing

    /** Writes [apk] (checked already) into an install session and commits it. Not on the main thread. */
    fun install(context: Context, apk: File) {
        val app = context.applicationContext
        val installer = app.packageManager.packageInstaller
        val state = UpdateState(app)
        abandonOld(app)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName) // Android refuses any other package in this session
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { s ->
                s.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 128 * 1024) }
                    s.fsync(out)
                }
                // Before the commit: Android ends the app as it replaces it.
                state.started(ApkCheck.installed(app).versionCode, id)
                s.commit(statusIntent(app, id).intentSender)
            }
        } catch (e: Throwable) {
            state.ended(id)
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    internal fun statusIntent(context: Context, session: Int): PendingIntent {
        // Mutable: Android adds the result to it. Named for our own receiver, which nobody else reaches.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, session, Intent(context, UpdateStatusReceiver::class.java).setAction(ACTION_STATUS), flags)
    }

    /** Installs left unanswered are called off, and what's kept about them goes. */
    fun abandonOld(context: Context) {
        val installer = context.packageManager.packageInstaller
        waiting = null
        for (s in runCatching { installer.mySessions }.getOrDefault(emptyList())) runCatching { installer.abandonSession(s.sessionId) }
        forgetEnded(context)
    }

    /** One Android is already carrying out can't be called off: its record stays, for the reminder. */
    internal fun forgetEnded(context: Context) {
        val state = UpdateState(context)
        val r = state.record ?: return
        // The update went through and its reminder is still to come: kept as well.
        if (ApkCheck.installed(context).versionCode > r.from) return
        if (!alive(context, r.session)) state.clear()
    }

    /** Does Android still have this install session? */
    fun alive(context: Context, session: Int): Boolean =
        session != UpdateState.NO_SESSION && runCatching { context.packageManager.packageInstaller.getSessionInfo(session) }.getOrNull() != null

    /** What Android said about an install (the status receiver, main thread). */
    internal fun received(context: Context, intent: Intent) {
        val state = UpdateState(context)
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, UpdateState.NO_SESSION)
        // An earlier try, called off meanwhile.
        if (session != state.record?.session) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val event = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask: Intent? = intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (ask != null) Event.Confirm(ask) else Event.Failed(failure(PackageInstaller.STATUS_FAILURE, null))
            }
            // The record stays: the new version's first start reads it.
            PackageInstaller.STATUS_SUCCESS -> Event.Done
            else -> Event.Failed(failure(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)))
        }
        if (event is Event.Failed) state.ended(session)
        // The screen isn't in front: Android lets no app open one from there, so it waits for the owner to come back.
        val l = listener
        if (l != null) l(event) else waiting = event
    }

    private const val STATUS_FAILURE_TIMEOUT = 8 // PackageInstaller's, from Android 14 on

    /** In plain words why it wasn't installed, and whether Auto Blocker may be why. */
    fun failure(status: Int, message: String?, samsung: Boolean = isSamsung()): Failure {
        val named = message != null && Regex("auto[ _-]?blocker", RegexOption.IGNORE_CASE).containsMatchIn(message)
        val text = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED ->
                if (samsung) "The update wasn't installed. If you didn't cancel it yourself, Auto Blocker may have stopped it."
                else "The update was cancelled. Nothing was changed."
            PackageInstaller.STATUS_FAILURE_BLOCKED ->
                if (samsung) "The phone blocked the update. Auto Blocker does that while it's on."
                else "The phone blocked the update. A security setting or app on it does that."
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Android says the update clashes with what's installed, so it wasn't installed."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update isn't made for this phone or its Android version."
            PackageInstaller.STATUS_FAILURE_INVALID -> "Android found the file damaged or not signed properly. Download it again."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "There isn't enough free space on the phone to install the update."
            STATUS_FAILURE_TIMEOUT -> "Android gave up waiting for an answer. Try again."
            else ->
                if (samsung) "Android couldn't install the update. Auto Blocker may have stopped it."
                else "Android couldn't install the update."
        }
        val maybe = samsung && status in setOf(PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE_BLOCKED)
        return Failure(if (message.isNullOrBlank()) text else "$text\n\nAndroid's own words: $message", maybe || named)
    }
}

/** ⬆ Where Android reports how an install went. Not exported: only Android, through our PendingIntent, reaches it. */
class UpdateStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == UpdateInstaller.ACTION_STATUS) UpdateInstaller.received(context, intent)
    }
}
