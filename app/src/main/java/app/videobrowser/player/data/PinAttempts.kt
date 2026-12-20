package app.videobrowser.player.data

/**
 * 🔢 One count of wrong PINs in a row, fed by every PIN entry: the phone's own PIN dialog, its
 * fingerprint or face unlock (a success), and a PC's or TV's `/v1/unlock` (docs/DESK.md §8.12.2).
 * Only remote tries ever wait: someone holding the phone has already passed its own lock.
 * In memory only. Every `now` here is `SystemClock.elapsedRealtime()`, never the wall clock: a
 * clock set forward must not skip the wait.
 */
object PinAttempts {
    private var consecutive = 0
    private var lastFailAt = 0L

    /** A wrong PIN at [now]. */
    @Synchronized
    fun failed(now: Long) {
        if (consecutive < 1_000_000) consecutive++
        lastFailAt = now
    }

    /** A right PIN (or a fingerprint): the count starts again. */
    @Synchronized
    fun succeeded() { consecutive = 0 }

    /** Wrong PINs in a row now. */
    @Synchronized
    fun count(): Int = consecutive

    /**
     * How long a remote try must still wait at [now]: none for the first 2 wrong PINs in a row,
     * then 5, 10, 20, 40, 80 and 160 s, and 300 s from the 9th on (counted from the last wrong one).
     */
    @Synchronized
    fun waitMs(now: Long): Long {
        val w = backoffMs(consecutive)
        return if (w == 0L) 0L else maxOf(0L, lastFailAt + w - now)
    }

    /** The wait after [failures] wrong PINs in a row. */
    fun backoffMs(failures: Int): Long = when {
        failures < 3 -> 0L
        failures >= 10 -> MAX_WAIT_MS
        else -> minOf(5_000L shl (failures - 3), MAX_WAIT_MS)
    }

    const val MAX_WAIT_MS = 300_000L

    /** For tests. */
    @Synchronized
    fun resetForTest() { consecutive = 0; lastFailAt = 0L }
}

/**
 * 🚨 The break-in log's lines for wrong PINs typed on a PC or a TV: the time goes with the phone's
 * own in [Prefs.wrongPinTimes], and which device it was in [Prefs.wrongPinFrom].
 */
object BreakInLog {
    /** A wrong PIN from the device shown as [label] ("PC VB Desk on DESKTOP-1", "TV VB TV 1A2B"). */
    fun noteRemote(now: Long, label: String) {
        if (!Prefs.ready) return
        Prefs.wrongPinTimes = Prefs.wrongPinTimes + now
        Prefs.wrongPinFrom = Prefs.wrongPinFrom + "$now\t${clean(label)}"
    }

    private fun clean(label: String) = label.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    /** Who typed each wrong PIN that came from a device, by its time. */
    fun from(lines: List<String>): Map<Long, String> =
        lines.mapNotNull { l -> l.substringBefore('\t').toLongOrNull()?.let { it to l.substringAfter('\t', "") } }.toMap()

    /** One line of the 🚨 dialog: "• 20 Dec 14:03" for the phone, "• 20 Dec 14:03 · PC name: wrong PIN" for a device. */
    fun line(time: Long, date: String, hhmm: String, from: Map<Long, String>): String =
        from[time]?.takeIf { it.isNotEmpty() }?.let { "• $date $hhmm · $it: wrong PIN" } ?: "• $date $hhmm"
}
