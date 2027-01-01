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
import app.videobrowser.player.data.Store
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
 *
 * A second tap while that transfer runs starts nothing ([Companion.Started.RUNNING]): on Android 14
 * and later each task has its own job id ([jobId]), as scheduling a running job's id again would
 * stop it, so another transfer runs alongside; on Android 13 and older [DeskService] runs one at a time.
 */
class UserTransferJob : JobService() {
    companion object {
        /** The first task's job id; each task's is this plus its place in [tasks] ([jobId]). */
        const val JOB = 45113
        /** Job ids [JOB] to [JOB] + [MAX_TASKS] - 1 are the transfers'. */
        const val MAX_TASKS = 16
        const val EXTRA_TASK = "task"
        private const val CHANNEL = "transfer"
        /** One notification for every transfer running (Android removes it when the last one ends). */
        private const val NOTE = 45113
        /** How long a transfer waits for the same task's night run to finish its slice. */
        const val CLAIM_WAIT_MS = StoreWindow.WINDOW_MS + 60_000L

        /** The tasks running as user-initiated jobs in this process now. */
        private val active: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** For tests: the tasks a transfer may run. */
        @Volatile internal var tasks: () -> List<NightTask> = { NightTasks.all }
        /** For tests: how the store window opens. */
        @Volatile internal var windows: (Context) -> AutoCloseable? = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }

        /** How [start] started the transfer ([RUNNING]: it was running already, and goes on). */
        enum class Started { JOB, SERVICE, RUNNING, NOT }

        /** Task [taskId]'s job id, or null when it isn't one. */
        fun jobId(taskId: String): Int? {
            val i = tasks().indexOfFirst { it.id == taskId }
            return if (i in 0 until MAX_TASKS) JOB + i else null
        }

        /** Is transfer [taskId] running now as a job (Android 14 and later; before, see [DeskService.transferring])? */
        fun running(taskId: String): Boolean = taskId in active

        /**
         * Starts transfer task [taskId] from the owner's tap, while the app is visible. [upBytes]
         * and [downBytes] are what it expects to send and receive (Android 14 and later shows it).
         */
        fun start(c: Context, taskId: String, upBytes: Long = JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), downBytes: Long = JobInfo.NETWORK_BYTES_UNKNOWN.toLong()): Started {
            if (NightTasks.find(taskId, tasks()) == null) return Started.NOT
            if (Build.VERSION.SDK_INT >= 34) {
                // Scheduled again, a running job would be stopped (a pending one is only replaced).
                if (running(taskId)) return Started.RUNNING
                val js = c.getSystemService(JobScheduler::class.java) ?: return Started.NOT
                val job = runCatching { job(c, taskId, upBytes, downBytes) }.getOrNull() ?: return Started.NOT
                return if (runCatching { js.schedule(job) }.getOrDefault(JobScheduler.RESULT_FAILURE) == JobScheduler.RESULT_SUCCESS)
                    Started.JOB else Started.NOT
            }
            // The service runs one transfer at a time and ignores another meanwhile.
            if (DeskService.transferring) return Started.RUNNING
            return if (runCatching { DeskService.transfer(c, taskId) }.isSuccess) Started.SERVICE else Started.NOT
        }

        /** The user-initiated job for [taskId] (throws when it isn't a transfer task). */
        @RequiresApi(34)
        fun job(c: Context, taskId: String, upBytes: Long, downBytes: Long): JobInfo =
            JobInfo.Builder(requireNotNull(jobId(taskId)), ComponentName(c, UserTransferJob::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setEstimatedNetworkBytes(downBytes, upBytes)
                .setExtras(PersistableBundle().apply { putString(EXTRA_TASK, taskId) })
                .build()

        /**
         * The transfer itself (on a worker thread): the store window opened as a transfer, then
         * task [taskId]'s slices one after another until nothing is left, [stop], or the window's
         * server stopped with the Wi-Fi. A night run of the same task is waited for (up to
         * [claimWaitMs]). True when it finished; false when it was stopped, couldn't start, or failed.
         */
        fun work(c: Context, taskId: String, claimWaitMs: Long = CLAIM_WAIT_MS, stop: () -> Boolean): Boolean {
            if (!Prefs.ready) Prefs.init(c)
            // A cold start (VBApp starts Prefs only): the tasks and the window's server read the Store.
            Store.init(c)
            val task = NightTasks.find(taskId, tasks()) ?: return false
            if (!claim(task.id, claimWaitMs, stop)) return false
            try {
                val window = if (Need.STORE_PC in task.needs) (runCatching { windows(c) }.getOrNull() ?: return false) else null
                val halt = { stop() || NightRunner.lost(window) }
                try {
                    while (!halt()) {
                        val more = try { task.run(c, halt) } catch (_: Exception) {
                            NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.FAILED); return false
                        }
                        if (!more) { NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.DONE); return true }
                    }
                    NightState.record(c, task.id, System.currentTimeMillis(), NightState.Result.MORE)
                    return false
                } finally { runCatching { window?.close() } }
            } finally { NightRunner.unclaim(task.id) }
        }

        /** Claims [id], waiting up to [waitMs] while a night run has it (and the transfer isn't stopped). */
        private fun claim(id: String, waitMs: Long, stop: () -> Boolean): Boolean {
            val until = android.os.SystemClock.elapsedRealtime() + waitMs
            while (true) {
                if (NightRunner.claim(id)) return true
                if (stop() || android.os.SystemClock.elapsedRealtime() >= until) return false
                try { Thread.sleep(200) } catch (_: InterruptedException) { return false }
            }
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
    /** The stop flag of each job id's run now: one service runs every transfer job, each on its own. */
    private val stops = java.util.concurrent.ConcurrentHashMap<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val taskId = params.extras.getString(EXTRA_TASK) ?: return false
        if (Build.VERSION.SDK_INT >= 34) {
            setNotification(params, NOTE, note(this), JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
        val id = params.jobId
        val s = AtomicBoolean(false)
        // Only this job's own earlier run (Android ran it again): never another transfer's.
        stops.put(id, s)?.set(true)
        active += taskId
        Thread({
            try { runCatching { work(this, taskId) { s.get() } } } finally {
                main.post {
                    if (stops.remove(id, s)) { active -= taskId; if (!s.get()) jobFinished(params, false) }
                    else if (stops[id] == null) active -= taskId
                }
            }
        }, "vb-transfer").apply { isDaemon = true; start() }
        return true
    }

    /** Stopped: by the owner (not run again), or by Android (Wi-Fi gone, say: run again when it's back). */
    override fun onStopJob(params: JobParameters): Boolean {
        stops.remove(params.jobId)?.set(true)
        params.extras.getString(EXTRA_TASK)?.let { active -= it }
        return Build.VERSION.SDK_INT < 31 || params.stopReason != JobParameters.STOP_REASON_USER
    }

    override fun onDestroy() {
        stops.values.forEach { it.set(true) }
        stops.clear()
        super.onDestroy()
    }
}
