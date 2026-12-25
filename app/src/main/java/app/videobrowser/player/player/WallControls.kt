package app.videobrowser.player.player

/**
 * ▦ When a wall tile moves on to another clip by itself: after its clip has played [plays] times,
 * after it has played for [secs] seconds, or (both 0) never: it repeats until ⏭.
 */
data class WallAdvance(val plays: Int = 0, val secs: Int = 0) {
    val never get() = plays <= 0 && secs <= 0

    /** As kept in the settings. */
    val code get() = when { secs > 0 -> "s$secs"; plays > 0 -> "p$plays"; else -> "" }

    /** Is the play now under way (the [started]th of its clip) the last one? Then the next clip comes after it. */
    fun lastPlay(started: Int) = secs <= 0 && plays > 0 && started >= plays

    fun label() = when {
        secs == 60 -> "After 1 minute"
        secs > 0 -> "After $secs seconds"
        plays == 1 -> "When its clip ends"
        plays > 1 -> "After $plays plays"
        else -> "Never: repeat until ⏭"
    }

    /** For a small button: how it's set. */
    fun short() = when {
        secs == 60 -> "⏱ 1 min"
        secs > 0 -> "⏱ $secs s"
        plays == 1 -> "⏱ 1 play"
        plays > 1 -> "⏱ $plays plays"
        else -> "🔁 Repeat"
    }

    companion object {
        val NEVER = WallAdvance()
        val ONCE = WallAdvance(plays = 1)
        val choices = listOf(NEVER, ONCE, WallAdvance(plays = 2), WallAdvance(plays = 3), WallAdvance(plays = 5),
            WallAdvance(secs = 10), WallAdvance(secs = 20), WallAdvance(secs = 30), WallAdvance(secs = 60))

        /** What [code] says; [NEVER] for anything else. */
        fun of(code: String): WallAdvance {
            val n = code.drop(1).toIntOrNull()?.takeIf { it in 1..3600 } ?: return NEVER
            return when (code[0]) { 'p' -> WallAdvance(plays = n); 's' -> WallAdvance(secs = n); else -> NEVER }
        }
    }
}

/**
 * ⏮ ⏭ Where one wall tile has been: the clips it moved on from (the last one last), and those it
 * went back from, which come again, in order, before anything new.
 */
class WallTrail<T>(private val most: Int = 50) {
    private val past = ArrayList<T>()
    private val ahead = ArrayList<T>()

    /** The tile moves on from [clip]. */
    fun passed(clip: T) {
        if (past.lastOrNull() == clip) return
        past += clip
        if (past.size > most) past.removeAt(0)
    }

    /** Is there a clip to go back to from [now], one that may still be shown ([ok])? */
    fun canGoBack(now: T?, ok: (T) -> Boolean) = past.any { it != now && ok(it) }

    /**
     * The clip before [now] that may still be shown, or null (then nothing changes). [now], and
     * after it the clips already [queued], wait their turn ahead.
     */
    fun back(now: T?, queued: List<T>, ok: (T) -> Boolean): T? {
        val at = past.indexOfLast { it != now && ok(it) }
        if (at < 0) return null
        val clip = past[at]
        while (past.size > at) past.removeAt(past.size - 1)
        putAhead(listOfNotNull(now) + queued)
        return clip
    }

    /** These come next, before those already waiting. */
    fun putAhead(clips: List<T>) {
        ahead.addAll(0, clips)
        while (ahead.size > most) ahead.removeAt(ahead.size - 1)
    }

    /** The next clip waiting that may still be shown ([ok]), taken off; null when none is. */
    fun nextAhead(ok: (T) -> Boolean): T? {
        while (ahead.isNotEmpty()) { val c = ahead.removeAt(0); if (ok(c)) return c }
        return null
    }

    /** Every clip as it is [now]; those that are no more (null) leave. */
    fun refresh(now: (T) -> T?) {
        for (l in listOf(past, ahead)) { val kept = l.mapNotNull(now); l.clear(); l.addAll(kept) }
    }

    /** Nothing waits ahead any more. */
    fun dropAhead() = ahead.clear()

    fun drop(gone: (T) -> Boolean) { past.removeAll(gone); ahead.removeAll(gone) }
    fun replace(change: (T) -> T) { past.replaceAll(change); ahead.replaceAll(change) }
    fun clear() { past.clear(); ahead.clear() }
}

/** ⏮ ⏭ Steps through clips in a row, round and round. */
object ClipSteps {
    /**
     * The place in a list of [size] one step ([by]: 1 or -1) on from [at], round the ends. [at] < 0
     * (the clip playing isn't in the list any more): its first going on, its last going back. -1 if it's empty.
     */
    fun beside(size: Int, at: Int, by: Int): Int = when {
        size <= 0 -> -1
        at < 0 -> if (by > 0) 0 else size - 1
        else -> Math.floorMod(at + by, size)
    }

    /**
     * Where the clip before the one at [at] starts, in a loop where a clip takes as many places in a
     * row as it repeats ([same]: do two places hold the same clip?). Its own start if there's only one.
     */
    fun clipBefore(size: Int, at: Int, same: (Int, Int) -> Boolean): Int {
        if (size <= 0) return 0
        fun startOf(place: Int): Int {
            var s = place
            repeat(size - 1) { val p = Math.floorMod(s - 1, size); if (same(p, place)) s = p else return s }
            return 0 // the same clip all the way round
        }
        val here = startOf(at)
        val before = Math.floorMod(here - 1, size)
        return if (same(before, at)) here else startOf(before)
    }
}
