package app.videobrowser.player.jobs

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🌙 Android's job for [NightRunner]: one class for both the quiet job and the home job. Each run
 * works on its own thread, stops when Android says so ([onStopJob], within one slice), and asks to
 * run again soon when a task has more left.
 */
class NightJob : JobService() {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** The stop flag of each job id's run now. */
    private val stops = ConcurrentHashMap<Int, AtomicBoolean>()

    /** For tests: what a run does (the runner over the listed tasks by default). */
    internal var runner: (JobService, Int, () -> Boolean) -> Boolean = { c, id, stop -> NightRunner.run(c, id, stop) }

    override fun onStartJob(params: JobParameters): Boolean {
        if (!Prefs.ready) Prefs.init(this)
        // A cold start (VBApp starts Prefs only): the tasks and the window's server read the Store.
        Store.init(this)
        val id = params.jobId
        if (id != NightRunner.QUIET && id != NightRunner.HOME) return false
        val stop = AtomicBoolean(false)
        stops.put(id, stop)?.set(true)
        Thread({
            val more = runCatching { runner(this, id) { stop.get() } }.getOrDefault(false)
            main.post { if (stops.remove(id, stop) && !stop.get()) jobFinished(params, more) }
        }, "vb-night-$id").apply { isDaemon = true; start() }
        return true
    }

    /** Stopped by Android (charger out, Wi-Fi gone, time up): the run stops at its next check, and comes back later. */
    override fun onStopJob(params: JobParameters): Boolean {
        stops.remove(params.jobId)?.set(true)
        return true
    }

    override fun onDestroy() {
        stops.values.forEach { it.set(true) }
        stops.clear()
        super.onDestroy()
    }
}
