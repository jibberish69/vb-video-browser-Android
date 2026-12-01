package app.videobrowser.player.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.BuildConfig
import app.videobrowser.player.data.TrustedApps
import app.videobrowser.player.data.VaultLinks
import app.videobrowser.player.data.VideoRef

/**
 * 🔐 Opens a private-area video in one of the [TrustedApps], and nowhere else: no share sheet, no
 * copy in the phone's storage, nothing in Android's media library. The app gets a read-only link
 * to that one video for [VaultLinks.HOURS] hours. See docs/vault-sharing.md for the apps' side.
 */
object VaultShare {
    /** Sent with the link: the video is private; the app keeps it out of sight (see the guide). */
    const val EXTRA_VAULT = "app.videobrowser.player.extra.VAULT"
    /** When the link stops working (milliseconds since 1970). */
    const val EXTRA_EXPIRES = "app.videobrowser.player.extra.EXPIRES"
    /** A trusted app hands a video back into the private area with this. */
    val ACTION_SAVE = BuildConfig.APPLICATION_ID + ".action.SAVE_TO_VAULT"

    /** Only videos on the phone (a link to the PC is not shared). */
    fun canOpen(ref: VideoRef?) = ref != null && !ref.isRemote && (ref.uri.startsWith("file://") || ref.uri.startsWith("content://"))

    /** The ⋯ rows: one for each trusted app installed. */
    fun targets(activity: Activity): List<TrustedApps.App> = TrustedApps.installed(activity).map { it.first }

    fun label(app: TrustedApps.App) = "${app.glyph} Open in ${app.label}"

    fun open(activity: Activity, ref: VideoRef, app: TrustedApps.App, beforeLeaving: () -> Unit = {}) {
        when (TrustedApps.status(activity, app)) {
            TrustedApps.Status.NOT_INSTALLED -> Toast.makeText(activity, "${app.label} isn't installed.", Toast.LENGTH_LONG).show()
            TrustedApps.Status.TRUSTED -> send(activity, ref, app, beforeLeaving)
            TrustedApps.Status.NEW_KEY -> {
                val key = TrustedApps.certificates(activity, app.pkg)?.firstOrNull()?.let { TrustedApps.shortKey(it) } ?: "?"
                AlertDialog.Builder(activity)
                    .setTitle("Trust this ${app.label}?")
                    .setMessage(
                        "This ${app.label} is signed with a key VB Player doesn't know yet ($key). That's expected after a new build of it. " +
                            "Only trust it if you installed it yourself: it will be able to see the private videos you open in it.",
                    )
                    .setPositiveButton("Trust and open") { _, _ ->
                        TrustedApps.accept(activity, app)
                        send(activity, ref, app, beforeLeaving)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    fun mimeOf(activity: Activity, ref: VideoRef): String {
        val u = Uri.parse(ref.uri)
        if (u.scheme == "content") runCatching { activity.contentResolver.getType(u) }.getOrNull()?.takeIf { it.startsWith("video/") }?.let { return it }
        val ext = ref.name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.startsWith("video/") } ?: "video/mp4"
    }

    /** The intent that hands [ref] to [app] (a link only it can read). */
    fun intent(activity: Activity, ref: VideoRef, app: TrustedApps.App): Intent {
        val mime = mimeOf(activity, ref)
        val uri = VaultLinks.create(activity, ref, app.pkg, mime)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setPackage(app.pkg)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(EXTRA_VAULT, true)
            .putExtra(Intent.EXTRA_TITLE, ref.name)
            .putExtra(EXTRA_EXPIRES, System.currentTimeMillis() + VaultLinks.HOURS * 3_600_000)
            .apply { clipData = ClipData.newRawUri(ref.name, uri) }
    }

    private fun send(activity: Activity, ref: VideoRef, app: TrustedApps.App, beforeLeaving: () -> Unit) {
        if (!canOpen(ref)) {
            Toast.makeText(activity, "Only videos on the phone can be opened in ${app.label}.", Toast.LENGTH_LONG).show()
            return
        }
        val i = intent(activity, ref, app)
        try {
            beforeLeaving()
            activity.startActivity(i)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, "${app.label} can't open videos sent to it. Update it, then try again.", Toast.LENGTH_LONG).show()
        }
    }
}
