package app.videobrowser.player.offload

import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.jobs.UserTransferJob
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🌙 At night, on the charger, with the store PC there: copies what was chosen, has it checked, and asks
 * again for what the PC should delete. It never deletes a file of the phone's: that waits for the owner.
 */
object OffloadTask : NightTask {
    override val id = "offload"
    override val needs = setOf(Need.CHARGING, Need.UNMETERED, Need.HOME_WIFI, Need.STORE_PC)
    /** With videos only on the PC, it is asked about them this often. */
    const val LOOK_MS = 24L * 60 * 60_000

    @Volatile internal var hub: (Context) -> OffloadHub = OffloadHub::get

    private fun prefs(c: Context) = c.getSharedPreferences("offload", Context.MODE_PRIVATE)

    override fun due(c: Context, now: Long): Boolean {
        // Nothing was ever chosen: the index isn't even opened.
        if (!OffloadIndex.file(c).isFile) return false
        val h = hub(c)
        return h.due() || (now - prefs(c).getLong("looked", 0) !in 0 until LOOK_MS && runCatching { h.index.all().any { it.onPcOnly } }.getOrDefault(false))
    }

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val end = hub(c).copy(stop)
        if (end == OffloadHub.End.DONE) prefs(c).edit().putLong("looked", System.currentTimeMillis()).apply()
        return end == OffloadHub.End.STOPPED
    }
}

/**
 * 👆 What the owner taps on 📦 Free up space, as one transfer that goes on when the screen is left
 * (docs/ROADMAP-5.md §1.6.2). What was asked is in memory only; the index knows how far each video is.
 */
object OffloadNow : NightTask {
    override val id = "offload.now"
    override val needs = setOf(Need.HOME_WIFI, Need.STORE_PC)
    /** Never due by itself: only a tap starts it. */
    override fun due(c: Context, now: Long) = false

    sealed interface Ask {
        /** Copy what was chosen, and whatever else there is to say to the PC. */
        object Copy : Ask
        /** Have these checked once more, so their files may go. */
        data class Confirm(val ids: Set<String>) : Ask
        /** Android 10 and earlier: check these and delete their files. */
        data class Delete(val ids: List<String>) : Ask
        data class Back(val id: String, val private: Boolean = false) : Ask
    }

    /** What came of one: [ok], and what to tell the owner ("" when there is nothing to say). */
    class Outcome(val ok: Boolean, val text: String)

    /** Copying can take hours, and makes way for the others. */
    private fun rank(a: Ask) = if (a == Ask.Copy) 1 else 0

    private val asked = LinkedHashSet<Ask>()
    @Volatile private var now: Ask? = null
    private var watching = false
    private val ends = LinkedHashMap<Ask, Outcome>()
    private val main = Handler(Looper.getMainLooper())
    /** Told on the main thread when something was asked, went on or ended. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    private fun tell() { main.post { listeners.forEach { runCatching { it() } } } }

    /** How much of the video being brought back has come: bytes, by its id. */
    @Volatile var came: Pair<String, Long>? = null; private set

    @Synchronized fun busy(a: Ask) = now == a || a in asked
    @Synchronized fun busyBack(): Set<String> = (asked + now).filterIsInstance<Ask.Back>().mapTo(HashSet()) { it.id }
    /** The outcomes that [which] matches, each told once. */
    @Synchronized fun take(which: (Ask) -> Boolean): List<Pair<Ask, Outcome>> = ends.entries.filter { which(it.key) }.map { it.key to it.value }.also { l -> l.forEach { ends.remove(it.first) } }

    /** For tests: how the transfer starts, and whether it is there still. */
    @Volatile internal var start: (Context) -> UserTransferJob.Companion.Started = { UserTransferJob.start(it, id) }
    @Volatile internal var alive: (Context) -> Boolean = ::transferAlive

    private fun transferAlive(c: Context): Boolean =
        if (Build.VERSION.SDK_INT < 34) DeskService.transferring
        else UserTransferJob.running(id) || UserTransferJob.jobId(id)?.let { c.getSystemService(JobScheduler::class.java)?.getPendingJob(it) } != null

    /** Asks for [a] from a tap; false when Android wouldn't start it. */
    fun ask(c: Context, a: Ask): Boolean {
        val app = c.applicationContext
        synchronized(this) { asked += a; ends.remove(a) }
        if (start(app) == UserTransferJob.Companion.Started.NOT) { synchronized(this) { asked -= a }; tell(); return false }
        watch(app)
        tell()
        return true
    }

    /**
     * Looks every few seconds while something is asked: a transfer that was on its last step when it was asked,
     * or another one running (Android 13 and earlier run one at a time), didn't take it. After a minute
     * without one, it is said to have failed.
     */
    private fun watch(c: Context) {
        synchronized(this) { if (watching) return; watching = true }
        var gone = 0
        fun look() {
            if (synchronized(this) { (asked.isEmpty() && now == null).also { if (it) watching = false } }) return
            gone = if (now != null || runCatching { alive(c) }.getOrDefault(true)) 0 else gone + 1
            if (gone in 2..5) runCatching { start(c) }
            if (gone > GIVE_UP) synchronized(this) { asked.forEach { ends[it] = Outcome(false, UNREACHABLE) }; asked.clear() }.also { gone = 0; tell() }
            main.postDelayed(::look, AGAIN_MS)
        }
        main.postDelayed(::look, AGAIN_MS)
    }

    @Synchronized private fun next(): Ask? = asked.minByOrNull(::rank)?.also { asked -= it; now = it }
    @Synchronized private fun more(than: Ask) = asked.any { rank(it) < rank(than) }

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val a = next() ?: return false
        tell()
        val h = OffloadTask.hub(c)
        val halt = { stop() || more(a) }
        val out: Outcome? = try {
            when (a) {
                Ask.Copy -> { nudge(h); h.copy(halt).let { if (it == OffloadHub.End.STOPPED) null else Outcome(it == OffloadHub.End.DONE, words(it)) } }
                is Ask.Confirm -> h.confirm(a.ids, stop).let { (end, n) -> if (end == OffloadHub.End.STOPPED) null else Outcome(n > 0, if (n > 0) "" else if (end == OffloadHub.End.DONE) "Your PC didn't confirm its copies. Nothing was deleted." else words(end)) }
                is Ask.Delete -> {
                    var n = 0; var why: String? = null
                    for (id in a.ids) { if (stop()) break; h.delete.deleteNow(id, stop)?.let { why = it } ?: n++ }
                    Outcome(why == null, if (why == null) "$n deleted from the phone." else "Some videos stay on the phone: $why.")
                }
                is Ask.Back -> h.back.bring(a.id, stop) { came = a.id to it; tell() }.let { if (it == BringBack.End.STOPPED) null else Outcome(it == BringBack.End.DONE, words(it)) }
            }
        } catch (_: Exception) { Outcome(false, "It didn't work. Nothing was deleted.") }
        came = null
        synchronized(this) { now = null; if (out == null) asked += a else ends[a] = out }
        tell()
        return synchronized(this) { asked.isNotEmpty() }
    }

    /** The PC looks again, though nothing new may be in the plan. */
    private fun nudge(h: OffloadHub) { h.pc()?.let { h.events.post(it, "offload.due", JSONObject(), DeskEvents.Kind.PUBLIC, key = "offload.due") } }

    const val UNREACHABLE = "Your PC wasn't reachable. Open VB Desk there, on the same Wi-Fi."
    fun words(e: OffloadHub.End) = when (e) {
        OffloadHub.End.DONE, OffloadHub.End.STOPPED -> ""
        OffloadHub.End.UNREACHABLE -> UNREACHABLE
        OffloadHub.End.PC_FULL -> "Your PC is out of space. What was copied stays there, and nothing was deleted from the phone."
        OffloadHub.End.STALLED -> "Your PC stopped fetching. Look in VB Desk: a drive may be missing."
        OffloadHub.End.FAILED -> "Pick the PC that keeps your videos first."
    }
    fun words(e: BringBack.End) = when (e) {
        BringBack.End.DONE, BringBack.End.STOPPED -> ""
        BringBack.End.UNREACHABLE -> UNREACHABLE
        BringBack.End.NO_SPACE -> "Not enough space on the phone."
        BringBack.End.DAMAGED -> "The copy on your PC is damaged, so it wasn't brought back. The file there wasn't touched."
        BringBack.End.MISSING -> "Your PC can't find this video now. Is its drive connected?"
        BringBack.End.FAILED -> "It couldn't be brought back now. Your PC still has it."
    }

    private const val AGAIN_MS = 3_000L
    private const val GIVE_UP = 20

    @Synchronized internal fun resetForTest() { asked.clear(); ends.clear(); now = null; watching = false; came = null; listeners.clear(); start = { UserTransferJob.start(it, id) }; alive = ::transferAlive }
}
