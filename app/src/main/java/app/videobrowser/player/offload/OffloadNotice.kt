package app.videobrowser.player.offload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store

/** 🔔 Says once that something is wrong with videos kept only on the PC. It names nothing: the screen it opens does. */
internal object OffloadNotice {
    const val NOTE = 45160
    private const val CHANNEL = "offload"

    /** The ones the owner should look at. */
    fun wrong(index: OffloadIndex): List<OffloadIndex.Entry> = index.all().filter { e ->
        e.onPcOnly && !e.givenUp && !Store.isPrivate(e.ref.key) && e.ref.folder.let { it.isEmpty() || it !in Prefs.hiddenFolders } && (e.said == OffloadInventory.DAMAGED || e.said == OffloadInventory.MISSING || e.foreign || e.problem == OffloadDelete.RESTORE)
    }

    fun update(c: Context, index: OffloadIndex) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        val prefs = c.getSharedPreferences("offload", Context.MODE_PRIVATE)
        val told = prefs.getStringSet("told", null).orEmpty()
        val now = runCatching { wrong(index) }.getOrNull()?.mapTo(HashSet()) { it.id } ?: return
        if (now == told) return
        prefs.edit().putStringSet("told", now).apply()
        if (now.isEmpty()) { nm.cancel(NOTE); return }
        if (told.containsAll(now)) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Videos only on your PC", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, NOTE, Intent(c, app.videobrowser.player.ui.FreeUpActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            nm.notify(NOTE, NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_grid).setContentTitle("Videos kept only on your PC need a look")
                .setContentText("Tap to see what is wrong. Nothing was deleted.").setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build())
        }
    }
}
