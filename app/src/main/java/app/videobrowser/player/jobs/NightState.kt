package app.videobrowser.player.jobs

import android.content.Context
import android.content.SharedPreferences

/**
 * 🌙 What the night runner last did, per task (docs/ROADMAP-5.md §1.6.1): when it last ran, how
 * that ended, and a short status line the task may set. In its own prefs file, `night.xml`, which
 * no backup takes (the app's backup rules leave out every domain).
 *
 * Never names a video, a folder or a device, and never counts anything private: the status goes
 * in Settings, outside the private area. The private backup chain keeps its state elsewhere (§3.4).
 */
object NightState {
    const val FILE = "night"
    /** A status is one short line. */
    const val MAX_STATUS = 120

    /** How a task's last run ended. */
    enum class Result {
        /** Nothing more to do for now. */
        DONE,
        /** Its slice ran out (or the job was stopped) with work left: it goes on next time. */
        MORE,
        /** It threw. The next run tries again. */
        FAILED,
        /** It needs the store PC, and the window couldn't open (no home Wi-Fi, port taken). */
        NO_WINDOW,
    }

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** [id] ran at [at] (wall time) and ended with [result]. */
    fun record(c: Context, id: String, at: Long, result: Result) {
        prefs(c).edit().putLong("$id.last", at).putString("$id.result", result.name).putLong("any.last", at).apply()
    }

    /** The task's own status line (no names, no private counts), cut to [MAX_STATUS]; null clears it. */
    fun setStatus(c: Context, id: String, status: String?) {
        val e = prefs(c).edit()
        if (status.isNullOrBlank()) e.remove("$id.status") else e.putString("$id.status", clean(status))
        e.apply()
    }

    /** One line, at most [MAX_STATUS] characters. */
    internal fun clean(s: String): String = s.replace(Regex("\\s+"), " ").trim().take(MAX_STATUS)

    /** When [id] last ran, or 0 when never. */
    fun lastRun(c: Context, id: String): Long = prefs(c).getLong("$id.last", 0L)

    fun result(c: Context, id: String): Result? =
        prefs(c).getString("$id.result", null)?.let { n -> Result.values().firstOrNull { it.name == n } }

    fun status(c: Context, id: String): String? = prefs(c).getString("$id.status", null)

    /** When any task last ran, or 0 (Settings says when nothing ran for 3 nights, §15). */
    fun lastAny(c: Context): Long = prefs(c).getLong("any.last", 0L)

    /** Has nothing run for [nights] nights at [now]? False before the first run ever. */
    fun quietFor(c: Context, now: Long, nights: Int = 3): Boolean {
        val last = lastAny(c)
        return last > 0 && now - last >= nights * 24L * 60 * 60_000
    }

    /** Everything forgotten (Reset to defaults). */
    fun clear(c: Context) { prefs(c).edit().clear().apply() }
}
