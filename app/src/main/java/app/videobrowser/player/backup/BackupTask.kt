package app.videobrowser.player.backup

import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.jobs.UserTransferJob
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🌙 The nightly backup (docs/ROADMAP-5.md §3): on the charger, on the home Wi-Fi, with the store
 * PC there. The public part when the last good one is over 20 h old, then what's left of the
 * private chain. Each run of the home job tries again until it's done.
 */
object BackupTask : NightTask {
    override val id = "backup"
    override val needs = setOf(Need.CHARGING, Need.UNMETERED, Need.HOME_WIFI, Need.STORE_PC)

    /** For tests: whose sessions it runs. */
    @Volatile internal var hub: (Context) -> BackupHub = BackupHub::get

    private fun public(c: Context, now: Long) = BackupStatus.publicDue(c, now) || PrivateState.read(c) { it.stale }

    override fun due(c: Context, now: Long): Boolean {
        if (BackupStatus.storePc(c) == null) return false
        // Asked on every run of the home job, whether or not the PC is there: the only place that is.
        BackupStatus.notice(c, now)
        return public(c, now) || PrivateState.read(c) { it.pending }
    }

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val end = hub(c).backUp(public = public(c, System.currentTimeMillis()), chain = true, urgent = false, stop = stop)
        return end == BackupHub.End.STOPPED
    }
}

/**
 * 👆 What the owner taps: **Back up now**, **Back up the private area now**, and the restores
 * (docs/ROADMAP-5.md §1.6.2), as one transfer that goes on when the screen is left. One task for
 * all of them, so neither its id, its notification nor what the runner notes tells which it was.
 *
 * What Android stops (the Wi-Fi went, say) stays asked: its own rerun of the transfer goes on with
 * it. When no transfer is there any more to do what was asked ([watch]), it is said to have failed.
 *
 * What was asked is in memory only. The public ones go first and stop a private one under way
 * (it goes on after), so how long Back up now takes never depends on the private area.
 */
object BackupNow : NightTask {
    override val id = "backup.now"
    override val needs = setOf(Need.HOME_WIFI, Need.STORE_PC)
    /** Never due by itself: only a tap starts it. */
    override fun due(c: Context, now: Long) = false

    sealed interface Ask {
        object Public : Ask
        /** The dates of the backups on the PC. */
        object List : Ask
        data class Restore(val setId: String, val private: Boolean, val decoy: Boolean = false) : Ask
        object Private : Ask
        /** 🎭 [Private] as it is for an area with nothing in it: the public backup it ends with. */
        object Decoy : Ask
    }

    /** The order they're taken in. What works on the real private area comes last and makes way for the others. */
    private fun rank(a: Ask) = when (a) {
        Ask.Public -> 0
        Ask.List -> 1
        is Ask.Restore -> if (a.private && !a.decoy) 4 else 2
        Ask.Decoy -> 3
        Ask.Private -> 5
    }

    private val asked = LinkedHashSet<Ask>()
    /** The transfer was stopped with something still asked, and hasn't run again since. */
    private var halted = false
    private var watching = false
    @Volatile private var now: Ask? = null
    /** Told on the main thread when something was asked, began or ended. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    /** How each kind last ended (in memory; a private one is read only inside the REAL private area). */
    private val ends = HashMap<Ask, BackupHub.End>()
    private val main = Handler(Looper.getMainLooper())
    private fun tell() { main.post { listeners.forEach { runCatching { it() } } } }

    @Synchronized fun busy(a: Ask): Boolean = now == a || a in asked
    @Synchronized fun busyRestore(private: Boolean, decoy: Boolean = false): Boolean =
        (asked + now).any { it is Ask.Restore && it.private == private && it.decoy == decoy }
    /** Anything outside the private area under way (Settings shows only this). */
    @Synchronized fun busyPublic(): Boolean = busy(Ask.Public) || busy(Ask.List) || busyRestore(false)
    @Synchronized fun ended(a: Ask): BackupHub.End? = ends[a]
    @Synchronized fun forgetEnd(a: Ask) { ends.remove(a) }

    /** For tests: how the transfer starts. */
    @Volatile internal var start: (Context) -> UserTransferJob.Companion.Started = { UserTransferJob.start(it, id) }

    /** Asks for [a] from a tap; false when Android wouldn't start it. */
    fun ask(c: Context, a: Ask): Boolean {
        val app = c.applicationContext
        synchronized(this) { asked += a; ends.remove(a) }
        val s = start(app)
        if (s == UserTransferJob.Companion.Started.NOT) { synchronized(this) { asked -= a }; tell(); return false }
        watch(app)
        // The transfer running already may be on its last step and miss this one: looked at again.
        if (s == UserTransferJob.Companion.Started.RUNNING) main.postDelayed({ again(app, a) }, AGAIN_MS)
        tell()
        return true
    }

    /** Is the transfer running, or waiting for Android to run it (again)? For tests: swapped out. */
    @Volatile internal var alive: (Context) -> Boolean = ::transferAlive

    private fun transferAlive(c: Context): Boolean =
        if (Build.VERSION.SDK_INT < 34) DeskService.transferring
        else UserTransferJob.running(id) ||
            UserTransferJob.jobId(id)?.let { c.getSystemService(JobScheduler::class.java)?.getPendingJob(it) } != null

    /**
     * Looks every [AGAIN_MS] while something is asked. A transfer that ended without doing it (the
     * window couldn't open, or it was stopped for good) isn't coming back: two looks in a row, as
     * Android takes a moment to put a stopped one back in its queue.
     */
    private fun watch(c: Context) {
        synchronized(this) { if (watching) return; watching = true }
        var gone = 0
        fun look() {
            if (synchronized(this) { (asked.isEmpty() && now == null).also { if (it) watching = false } }) return
            gone = if (runCatching { alive(c) }.getOrDefault(true)) 0 else gone + 1
            // One on its last step still has [now]: it ends that itself.
            if (gone >= 2 && synchronized(this) { now == null }) { abandon(c); gone = 0 }
            main.postDelayed(::look, AGAIN_MS)
        }
        main.postDelayed(::look, AGAIN_MS)
    }

    /** Nothing runs what is still asked. */
    private fun abandon(c: Context) {
        val (left, stopped) = synchronized(this) {
            (asked.toList() to halted).also { (l, s) ->
                asked.clear(); halted = false
                l.forEach { ends[it] = if (s) BackupHub.End.STOPPED else BackupHub.End.UNREACHABLE }
            }
        }
        for (a in left) when {
            a is Ask.Restore -> if (stopped) BackupRestore.stopped(a) else BackupRestore.unreachable(a)
            stopped -> {}
            a == Ask.Public -> BackupStatus.bad(c, BackupStatus.Failure.UNREACHABLE)
            a == Ask.Private -> PrivateState.edit(c) { it.failure = "unreachable" }
        }
        tell()
    }

    private fun again(c: Context, a: Ask) {
        if (!synchronized(this) { a in asked }) return
        when (start(c)) {
            UserTransferJob.Companion.Started.RUNNING -> main.postDelayed({ again(c, a) }, AGAIN_MS)
            UserTransferJob.Companion.Started.NOT -> { synchronized(this) { asked -= a }; tell() }
            else -> {}
        }
    }

    @Synchronized private fun next(): Ask? = asked.minByOrNull(::rank)?.also { asked -= it; now = it; halted = false }
    @Synchronized private fun more(than: Ask): Boolean = asked.any { rank(it) < rank(than) }

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val a = next() ?: return false
        tell()
        val hub = BackupTask.hub(c)
        val halt = { stop() || more(a) }
        val end = try {
            when (a) {
                Ask.Public -> hub.backUp(public = true, chain = false, urgent = true, stop = stop)
                Ask.List -> hub.session(urgent = true, stop = stop) { d, h -> if (hub.ask(d, h)) BackupHub.End.DONE else BackupHub.End.UNREACHABLE }
                is Ask.Restore -> BackupRestore.run(c, hub, a, halt)
                Ask.Private -> private(c, hub, halt)
                Ask.Decoy -> hub.backUp(public = true, chain = false, urgent = false, stop = halt)
            }
        } catch (_: Exception) { BackupHub.End.FAILED }
        val stopped = stop()
        synchronized(this) {
            now = null
            // Made to wait for a public one: it goes on right after. Stopped with the whole transfer:
            // when that runs again, or [watch] sees that it won't.
            val later = if (stopped) end != BackupHub.End.DONE && end != BackupHub.End.PC_FULL else end == BackupHub.End.STOPPED
            if (later) { asked += a; halted = stopped } else ends[a] = end
        }
        tell()
        return synchronized(this) { asked.isNotEmpty() }
    }

    /** The whole chain, then a set that lists it (what was sent can be restored from then on). */
    private fun private(c: Context, hub: BackupHub, halt: () -> Boolean): BackupHub.End {
        val end = hub.backUp(public = false, chain = true, urgent = false, stop = halt)
        return if (end != BackupHub.End.DONE) end else hub.backUp(public = true, chain = false, urgent = false, stop = halt)
    }

    private const val AGAIN_MS = 3_000L

    @Synchronized internal fun resetForTest() { asked.clear(); now = null; halted = false; watching = false; alive = ::transferAlive; ends.clear(); listeners.clear(); start = { UserTransferJob.start(it, id) } }
}
