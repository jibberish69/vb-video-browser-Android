package app.videobrowser.player.catalog

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 🔎 New videos looked through on their own, while the phone charges: a few at a time, newest
 * first, with the detector already fetched (never fetched for this). A scan started by hand always
 * goes first; this one steps aside and tries again next time.
 */
object AutoScan {
    private const val JOB = 45110
    private const val EVERY_MS = 6 * 60 * 60_000L
    /** At most this many videos a time, so one charge doesn't hold the phone busy for hours. */
    const val PER_RUN = 12

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** For tests: the phone's videos, and whether the detector is here. */
    @Volatile internal var videos: (Context) -> List<VideoRef>? = { MediaRepo.loadOrNull(it) }
    @Volatile internal var modelReady: (Context) -> Boolean = { CatalogModel.ready(it) }

    /** The videos to look through next: the phone's own (not the PC's or the private area's), not looked through yet, newest first. */
    fun pick(videos: List<VideoRef>, scanned: (String) -> Boolean, private: (String) -> Boolean, max: Int = PER_RUN): List<VideoRef> =
        videos.asSequence()
            .filter { it.durationMs > 0 && !it.isRemote && !private(it.key) && !scanned(it.key) }
            .distinctBy { it.key }
            .sortedByDescending { it.modified }
            .take(max).toList()

    /** Turns the charging-time job on or off to match [Prefs.autoScan]. */
    fun apply(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java) ?: return
        if (!Prefs.autoScan) { js.cancel(JOB); return }
        if (js.getPendingJob(JOB) != null) return
        val job = JobInfo.Builder(JOB, ComponentName(c, AutoScanJob::class.java))
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .setPeriodic(EVERY_MS)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(job) }
    }

    /**
     * Looks through up to [PER_RUN] new videos, one after another (blocking: off the main thread).
     * Stops when [stopped] says so, or when a scan is started by hand. How many were looked through.
     */
    fun run(c: Context, stopped: () -> Boolean): Int {
        if (!Prefs.autoScan || !modelReady(c)) return 0
        Store.init(c)
        val videos = videos(c) ?: return 0
        var done = 0
        for (ref in pick(videos, { Catalog.looks(c, it) != null }, { Store.isPrivate(it) })) {
            if (stopped() || !Prefs.autoScan) break
            val finished = CountDownLatch(1)
            var result: Catalog.Scan? = null
            var mine: Catalog.Scan? = null
            var skipped = false
            val onChange: (Catalog.Scan) -> Unit = { s -> if (s.done) { result = s; finished.countDown() } }
            main.post {
                // One being looked at by hand: it goes on, untouched.
                if (Catalog.current?.let { !it.done && !it.cancelled } == true) { finished.countDown(); return@post }
                // Hidden in the private area since the list was made: not looked at.
                if (Store.isPrivate(ref.key) || Store.isPrivateNow(ref)) { skipped = true; finished.countDown(); return@post }
                mine = Catalog.scan(c, ref, onChange)
            }
            while (!finished.await(500, TimeUnit.MILLISECONDS)) {
                // Charger out, or the setting turned off (or reset): this video's scan stops too, unless it
                // was asked for by hand meanwhile (then it's that one's, and it goes on).
                if (stopped() || !Prefs.autoScan) {
                    main.post { mine?.let { if (Catalog.current === it && it.watchers == listOf(onChange)) Catalog.cancel() } }
                    return done
                }
            }
            if (skipped) continue
            val r = result ?: break // stepped aside
            if (r.cancelled) break // a scan by hand took over
            if (r.looks != null) done++
        }
        return done
    }
}

/** Android's charging-time job for [AutoScan]. */
class AutoScanJob : JobService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!Prefs.ready) Prefs.init(this)
        if (!Prefs.autoScan) { AutoScan.apply(this); return false }
        active = params
        worker.execute {
            runCatching { AutoScan.run(this) { active !== params } }
            main.post { if (active === params) { active = null; jobFinished(params, false) } }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) active = null
        return false // periodic: it comes round again
    }

    override fun onDestroy() {
        active = null
        worker.shutdown()
        super.onDestroy()
    }
}
