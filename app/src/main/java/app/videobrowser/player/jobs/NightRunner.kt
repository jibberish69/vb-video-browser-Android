package app.videobrowser.player.jobs

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock

/**
 * 🌙 The background runner (docs/ROADMAP-5.md §1.6): two `JobScheduler` jobs share the night
 * tasks of [NightTasks.all]. No WorkManager: the app's own jobs already do what it would.
 *
 * - The **quiet job** ([QUIET], every 3 h): charging, battery not low, device idle. CPU work
 *   (suggestions, flight data, copies, reels, rule analysis).
 * - The **home job** ([HOME], every hour): charging and an unmetered network, **no idle**, as idle
 *   can wait for hours and a backup should happen the same night. Transfers: a task is the home
 *   job's when it needs [Need.UNMETERED], [Need.HOME_WIFI] or [Need.STORE_PC].
 *
 * Each run takes its job's due tasks whose needs hold, in [NightTasks.all]'s order, and gives each
 * a slice of what's left of [StoreWindow.WINDOW_MS]. A task that needs the store PC runs with the
 * store window open. It stops every task when Android stops the job, and asks to be run again
 * soon when one says more is left. `AutoScan` keeps its own job (45110) and constraints.
 */
object NightRunner {
    const val QUIET = 45111
    const val HOME = 45112
    const val QUIET_EVERY_MS = 3 * 60 * 60_000L
    const val HOME_EVERY_MS = 60 * 60_000L
    /** Each task gets at least this much of a run, however many are due. */
    const val MIN_SLICE_MS = 30_000L

    private val HOME_NEEDS = setOf(Need.UNMETERED, Need.HOME_WIFI, Need.STORE_PC)

    /** Which job runs [t]. */
    fun jobFor(t: NightTask): Int = if (t.needs.any { it in HOME_NEEDS }) HOME else QUIET

    fun quietJob(c: Context): JobInfo = JobInfo.Builder(QUIET, ComponentName(c, NightJob::class.java))
        .setRequiresCharging(true)
        .setRequiresBatteryNotLow(true)
        .setRequiresDeviceIdle(true)
        .setPeriodic(QUIET_EVERY_MS)
        .setPersisted(true)
        .build()

    fun homeJob(c: Context): JobInfo = JobInfo.Builder(HOME, ComponentName(c, NightJob::class.java))
        .setRequiresCharging(true)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
        .setPeriodic(HOME_EVERY_MS)
        .setPersisted(true)
        .build()

    /**
     * Each job scheduled while a task of its own is listed, cancelled otherwise. A job already
     * scheduled is left as it is (its period keeps running).
     */
    fun apply(c: Context, tasks: List<NightTask> = NightTasks.all) {
        val js = c.getSystemService(JobScheduler::class.java) ?: return
        for ((id, make) in listOf(QUIET to ::quietJob, HOME to ::homeJob)) {
            if (tasks.none { jobFor(it) == id }) { js.cancel(id); continue }
            if (js.getPendingJob(id) != null) continue
            runCatching { js.schedule(make(c)) }
        }
    }

    /* ---------- what holds ---------- */

    /** Tells whether a [Need] holds right now (the phone's own, or a test's). */
    fun interface Conditions {
        fun holds(need: Need): Boolean
    }

    /** The phone's own, for a run of job [jobId]. */
    class Phone(private val c: Context, private val jobId: Int) : Conditions {
        override fun holds(need: Need): Boolean = runCatching {
            when (need) {
                Need.CHARGING -> charging(c)
                // The quiet job only runs once Android has found the phone idle; otherwise the screen must be off.
                Need.IDLE -> jobId == QUIET || c.getSystemService(PowerManager::class.java)?.isInteractive == false
                Need.UNMETERED -> {
                    val cm = c.getSystemService(ConnectivityManager::class.java)
                    cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
                }
                Need.HOME_WIFI -> StoreWindow.home(c) != null
                Need.STORE_PC -> StoreWindow.storePcReady(c, System.currentTimeMillis())
            }
        }.getOrDefault(false)

        private fun charging(c: Context): Boolean {
            val i = androidx.core.content.ContextCompat.registerReceiver(c, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) ?: return false
            val s = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL ||
                i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }
    }

    /** Opens the store window for a run (the phone's own, or a test's). */
    fun interface Windows {
        /** The open window, or null when it can't open. */
        fun open(): AutoCloseable?
    }

    /* ---------- one run ---------- */

    /** Has [window]'s server stopped with its network ([StoreWindow.Window.lost])? */
    internal fun lost(window: AutoCloseable?): Boolean = (window as? StoreWindow.Window)?.lost == true

    /** Tasks running now, by id: a task never runs twice at once (a night job and a transfer the owner started). */
    private val running = HashSet<String>()

    /** Claims [id] for a run; false when it's running already. */
    fun claim(id: String): Boolean = synchronized(running) { running.add(id) }

    fun unclaim(id: String) { synchronized(running) { running.remove(id) } }

    /**
     * One run of job [jobId] over [tasks]: its due tasks whose needs hold, in order, each in a
     * slice of what's left of [budgetMs]; the store window open around those that need the store
     * PC. Stops soon after [stop] turns true. Returns whether more is left (the job is to run again soon).
     */
    fun run(
        c: Context,
        jobId: Int,
        stop: () -> Boolean,
        tasks: List<NightTask> = NightTasks.all,
        conditions: Conditions = Phone(c, jobId),
        windows: Windows = Windows { StoreWindow.open(c) },
        now: () -> Long = System::currentTimeMillis,
        mono: () -> Long = SystemClock::elapsedRealtime,
        budgetMs: Long = StoreWindow.WINDOW_MS,
    ): Boolean {
        val start = mono()
        val mine = tasks.filter { jobFor(it) == jobId }
        val ready = mine.filter { t ->
            runCatching { t.due(c, now()) }.getOrDefault(false) && t.needs.all { conditions.holds(it) }
        }
        if (ready.isEmpty()) return false
        var more = false
        var window: AutoCloseable? = null
        var windowTried = false
        try {
            for ((i, t) in ready.withIndex()) {
                if (stop()) { more = true; break }
                val left = budgetMs - (mono() - start)
                if (left <= 0) { more = true; break }
                val store = Need.STORE_PC in t.needs
                if (store) {
                    if (!windowTried) { windowTried = true; window = runCatching { windows.open() }.getOrNull() }
                    if (window == null) { NightState.record(c, t.id, now(), NightState.Result.NO_WINDOW); continue }
                    // Its server stopped with the Wi-Fi (or the phone shares its connection): later, on the home Wi-Fi.
                    if (lost(window)) { more = true; continue }
                }
                if (!claim(t.id)) { more = true; continue }
                val sliceEnd = mono() + maxOf(MIN_SLICE_MS, left / (ready.size - i)).coerceAtMost(left)
                val w = window
                val result = try {
                    val left2 = t.run(c) { stop() || mono() >= sliceEnd || (store && lost(w)) }
                    if (left2) NightState.Result.MORE else NightState.Result.DONE
                } catch (_: Exception) {
                    NightState.Result.FAILED
                } finally { unclaim(t.id) }
                NightState.record(c, t.id, now(), result)
                if (result == NightState.Result.MORE) more = true
            }
        } finally {
            runCatching { window?.close() }
        }
        return more
    }
}
