package app.videobrowser.player.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.desk.DeskServerHolder
import app.videobrowser.player.desk.DeskService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 💾 A transfer the owner tapped (docs/ROADMAP-5.md §1.6.2: Back up now, Restore, Bring back, a
 * Keep only on my PC batch). It can be many GB and must not stop when the owner leaves the screen:
 *
 * - **Android 14 and later:** a user-initiated data transfer job, scheduled from the tap while the
 *   app is visible, with its notification set in [onStartJob]. The work opens the store window
 *   (the desk server in store-only mode, or Desktop access's own server when it's on).
 * - **Android 13 and older:** [DeskService], started from the tap in the foreground, runs the
 *   same work for as long as it lasts.
 *
 * The work is the night task of that id ([NightTasks]), run slice after slice until it says
 * nothing is left, the owner stops it, or Android does. Its notification names nothing.
 */
class UserTransferJob : JobService() {
    companion object {
        const val JOB = 45113
        const val EXTRA_TASK = "task"
        private const val CHANNEL = "transfer"
        private const val NOTE = 45113

        /** For tests: the tasks a transfer may run. */
        @Volatile internal var tasks: () -> List<NightTask> = { NightTasks.all }
        /** For tests: how the store window opens. */
        @Volatile internal var windows: (Context) -> AutoCloseable? = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }

        /** How [start] started the transfer. */
        enum class Started { JOB, SERVICE, NOT }

        /**
         * Starts transfer task [taskId] from the owner's tap, while the app is visible. [upBytes]
         * and [downBytes] are what it expects to send and receive (Android 14 and later shows it).
         */
        fun start(c: Context, taskId: String, upBytes: Long = JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), downBytes: Long = JobInfo.NETWORK_BYTES_UNKNOWN.toLong()): Started {
            if (NightTasks.find(taskId, tasks()) == null) return Started.NOT
            if (Build.VERSION.SDK_INT >= 34) {
                val js = c.getSystemService(JobScheduler::class.java) ?: return Started.NOT
                return if (runCatching { js.schedule(job(c, taskId, upBytes, downBytes)) }.getOrDefault(JobScheduler.RESULT_FAILURE) == JobScheduler.RESULT_SUCCESS)
                    Started.JOB else Started.NOT
            }
            return if (runCatching { DeskService.transfer(c, taskId) }.isSuccess) Started.SERVICE else Started.NOT
        }

        /** The user-initiated job for [taskId]. */
        @RequiresApi(34)
        fun job(c: Context, taskId: String, upBytes: Long, downBytes: Long): JobInfo =
            JobInfo.Builder(JOB, ComponentName(c, UserTransferJob::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setEstimatedNetworkBytes(downBytes, upBytes)
                .setExtras(PersistableBundle().apply { putString(EXTRA_TASK, taskId) })
                .build()

        /**
         * The transfer itself (on a worker thread): the store window opened as a transfer, then
         * task [taskId]'s slices one after another until nothing is left or [stop]. True when it
         * finished; false when it was stopped, couldn't start, or failed.
         */
        fun work(c: Context, taskId: String, stop: () -> Boolean): Boolean {
            if (!Prefs.ready) Prefs.init(c)
            val task = NightTasks.find(taskId, tasks()) ?: return false
            if (!NightRunner.claim(task.id)) return false
            try {
                val window = if (Need.STORE_PC in task.needs) (runCatching { windows(c) }.getOrNull() ?: return false) else null
                try {
                    while (!stop()) {
                        val more = try { task.run(c, stop) } catch (_: Exception) {
                            NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.FAILED); return false
                        }
                        if (!more) { NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.DONE); return true }
                    }
                    NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.MORE)
                    return false
                } finally { runCatching { window?.close() } }
            } finally { NightRunner.unclaim(task.id) }
        }

        /** The transfer's notification (in [channel]), the same whatever is sent: no names, no counts. */
        fun note(c: Context, channel: String = CHANNEL, stop: PendingIntent? = null): Notification {
            // Another channel (Desktop access's) is its owner's to make.
            if (channel == CHANNEL) c.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Transfers with your PC", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "While VB Player sends to or gets from your PC something you asked for"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
            val b = NotificationCompat.Builder(c, channel)
                .setSmallIcon(R.drawable.ic_grid)
                .setContentTitle("VB Player is working with your PC")
                .setContentText("Keep this phone on your home Wi-Fi until it's done.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            if (stop != null) b.addAction(0, "Stop", stop)
            return b.build()
        }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var stop: AtomicBoolean? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val taskId = params.extras.getString(EXTRA_TASK) ?: return false
        if (Build.VERSION.SDK_INT >= 34) {
            setNotification(params, NOTE, note(this), JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
        val s = AtomicBoolean(false)
        stop?.set(true)
        stop = s
        Thread({
            runCatching { work(this, taskId) { s.get() } }
            main.post { if (stop === s && !s.get()) { stop = null; jobFinished(params, false) } }
        }, "vb-transfer").apply { isDaemon = true; start() }
        return true
    }

    /** Stopped: by the owner (not run again), or by Android (Wi-Fi gone, say: run again when it's back). */
    override fun onStopJob(params: JobParameters): Boolean {
        stop?.set(true)
        stop = null
        return Build.VERSION.SDK_INT < 31 || params.stopReason != JobParameters.STOP_REASON_USER
    }

    override fun onDestroy() {
        stop?.set(true)
        stop = null
        super.onDestroy()
    }
}
