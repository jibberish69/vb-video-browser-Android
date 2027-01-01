package app.videobrowser.player.reel

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 🎵 Which clips go in a reel, and where each is cut (docs/ROADMAP-5.md §11.2). Only arithmetic:
 * nothing is read or saved here, and no clip is ever changed.
 */
object ReelMath {
    /** One clip to choose from. [taste]: how much its scenes are liked, 0..1 (0.5: nothing known). [best]: its best moment, or null for its middle. */
    data class Pick(val video: VideoRef, val clip: Clip, val taste: Double = 0.5, val best: Long? = null)

    /** Every reel cuts at least this many beats apart; a clip shorter than that is left out. */
    const val MIN_BEATS = 2
    /** From this tempo on, a clip gets 4 beats; under it, 2. */
    const val FAST_BPM = 100.0
    /** With no clear beat: a cut every 2 s. */
    const val PLAIN_CUT_MS = 2_000L
    /** With room to spare a long clip gets up to this many times its share. */
    const val MOST = 4

    /** Where a reel may be cut, in ms from the song's start: 0, then each beat. [bars]: which of them start a bar. */
    class Grid(val points: List<Long>, val bars: List<Boolean>, val share: Int, val stretch: Boolean) {
        init { require(points.size == bars.size && points.zipWithNext().all { (a, b) -> b > a }) }
    }

    /** The cuts [t]'s beats allow; with no steady beat, one every [PLAIN_CUT_MS]. */
    fun grid(t: BeatMath.Track): Grid {
        if (!t.steady) {
            val half = PLAIN_CUT_MS / 2
            val n = (t.durationMs / half).toInt() + 1
            return Grid(List(n) { it * half }, List(n) { it % 2 == 0 }, MIN_BEATS, stretch = false)
        }
        val points = ArrayList<Long>(t.beats.size + 1); val bars = ArrayList<Boolean>(t.beats.size + 1)
        val beat = 60_000 / t.bpm
        // The song plays from its very start: that stands in for a first beat close to it, or comes before one further on.
        val replaces = t.beats.first() < beat / 2
        points += 0L; bars += replaces && t.isDownbeat(0)
        for (i in t.beats.indices) if (i > 0 || !replaces) { points += t.beats[i]; bars += t.isDownbeat(i) }
        return Grid(points, bars, if (t.bpm >= FAST_BPM) 4 else MIN_BEATS, stretch = true)
    }

    /** The best first: stars, then taste; the order given among equals. */
    fun ranked(picks: List<Pick>): List<Pick> = picks.sortedWith(compareByDescending<Pick> { it.clip.rating }.thenByDescending { it.taste })

    /** Without the clips that mostly show what a better one of the same video already does ([ranked] first). */
    fun distinct(picks: List<Pick>): List<Pick> {
        val out = ArrayList<Pick>()
        for (p in picks) if (out.none { it.video.key == p.video.key && overlap(it.clip.start, it.clip.end, p.clip.start, p.clip.end) * 2 > min(it.clip.length, p.clip.length) }) out += p
        return out
    }

    fun overlap(a: Long, b: Long, c: Long, d: Long): Long = max(0L, min(b, d) - max(a, c))

    /** A stretch turned up with 👍 counts for a clip when it covers half of it, or lies half in it. */
    fun liked(c: Clip, ups: List<LongRange>): Boolean = ups.any { u ->
        val o = overlap(c.start, c.end, u.first, u.last)
        o > 0 && o * 2 >= min(c.length, u.last - u.first)
    }

    /**
     * The best moment of a clip from [start] to [end], given how much each looked-at moment is
     * liked ([at], [liking]): the middle of the best few seconds. Null when none stands out.
     */
    fun bestMoment(start: Long, end: Long, at: List<Long>, liking: List<Double>, windowMs: Long = 4_000): Long? {
        val inside = at.indices.filter { at[it] in start..end }
        if (inside.size < 2) return null
        fun score(m: Long) = inside.filter { abs(at[it] - m) <= windowMs / 2 }.map { liking[it] }.average()
        val scores = inside.associate { at[it] to score(at[it]) }
        val top = scores.values.max()
        if (top - scores.values.average() < 0.05) return null
        val middle = (start + end) / 2
        return scores.filterValues { top - it < 1e-9 }.keys.minByOrNull { abs(it - middle) }
    }

    /**
     * The reel's parts, one after another from the song's start, at most [limitMs] long: the best
     * clip first, each cut out around its best moment, each ending on a beat, and at the start of a
     * bar when its length allows. A clip that doesn't fit where it would go is tried again further
     * on; each is used once. Silent, as the song carries the sound.
     */
    fun plan(picks: List<Pick>, grid: Grid, limitMs: Long): List<EditPart> {
        val p = grid.points
        val last = p.indexOfLast { it <= limitMs }
        if (last < MIN_BEATS) return emptyList()
        val beat = (p[last] - p[0]) / last.toDouble()
        val queue = ranked(picks).filter { it.clip.start >= 0 && it.clip.length > 0 }.toMutableList()
        // How many beats each is to get: its share, then more by turns while the song has room.
        val room = IntArray(queue.size) { (queue[it].clip.length / beat).coerceAtMost(p.size.toDouble()).toInt() }
        val want = IntArray(queue.size) { min(grid.share, room[it]) }
        var spare = last - want.filter { it >= MIN_BEATS }.sum()
        while (grid.stretch && spare >= grid.share) {
            var gave = false
            for (i in want.indices) if (spare >= grid.share && want[i] >= MIN_BEATS && want[i] + grid.share <= min(room[i], grid.share * MOST)) {
                want[i] += grid.share; spare -= grid.share; gave = true
            }
            if (!gave) break
        }
        val wanted = java.util.IdentityHashMap<Pick, Int>()
        queue.forEachIndexed { i, q -> wanted[q] = want[i] }

        val out = ArrayList<EditPart>()
        var at = 0
        while (at + MIN_BEATS <= last) {
            val next = queue.firstOrNull { p[at + MIN_BEATS] - p[at] <= it.clip.length } ?: break
            queue.removeAt(queue.indexOfFirst { it === next })
            val beats = beats(grid, at, last, next.clip.length, max(wanted.getValue(next), MIN_BEATS))
            out += part(next, p[at + beats] - p[at])
            at += beats
        }
        return out
    }

    /** How many beats a part from point [at] gets, near [want] of them: to where a bar starts if it can. */
    private fun beats(g: Grid, at: Int, last: Int, length: Long, want: Int): Int {
        var most = MIN_BEATS
        while (at + most + 1 <= last && most < want + BeatMath.BAR - 1 && g.points[at + most + 1] - g.points[at] <= length) most++
        if (!g.stretch) return min(want, most)
        val toBar = (MIN_BEATS..most).filter { g.bars[at + it] }
        // With 2 beats a clip, every second one starts on a bar by itself.
        if (want < BeatMath.BAR && g.share < BeatMath.BAR) {
            val even = (MIN_BEATS..most).filter { g.bars[at + it] || g.bars.getOrElse(at + it + 2) { false } || g.bars.getOrElse(at + it - 2) { false } }
            return even.minWithOrNull(compareBy({ abs(it - want) }, { !g.bars[at + it] })) ?: min(want, most)
        }
        toBar.minWithOrNull(compareBy({ abs(it - want) }, { -it }))?.let { return it }
        // It can't reach a bar: a little less, and never one beat short of the next bar, so that the next clip can.
        val some = (min(want, min(most, BeatMath.BAR - 1)) downTo MIN_BEATS)
        return some.firstOrNull { !g.bars.getOrElse(at + it + 1) { false } } ?: some.first()
    }

    /** [ms] of the clip, around its best moment or its middle, never outside it. */
    private fun part(k: Pick, ms: Long): EditPart {
        val c = k.clip
        val centre = k.best?.takeIf { it in c.start..c.end } ?: ((c.start + c.end) / 2)
        val from = (centre - ms / 2).coerceIn(c.start, c.end - ms)
        return EditPart(k.video, from, from + ms, zoom = c.zoom, volume = 0f)
    }

    /** The reel as an ordinary edit: straight cuts, only the song heard, at its own loudness. */
    fun edit(id: String, name: String, parts: List<EditPart>, song: String): Edit =
        Edit(id, name, parts, loop = false, fadeMs = 0, blend = false, layers = TimelineLayers(music = song, musicVolume = 1f))

    /**
     * Is [e] cut to its song (a reel, and still one after the owner's changes)? Saving such an edit
     * always makes the picture anew: copying it could only cut at key frames, off the beat.
     */
    fun isReel(e: Edit): Boolean = e.parts.isNotEmpty() && e.layers.music.isNotBlank() && e.layers.musicVolume >= 0.999f &&
        e.fadeMs == 0L && !e.blend && e.parts.all { it.volume == 0f }

    /* ---------- the week ---------- */

    /** A week's reel is made from this hour on Sunday to [TO_HOUR] on Monday: the night a phone is on its charger. */
    const val FROM_HOUR = 18
    const val TO_HOUR = 10

    /** The Monday of the week whose reel can be made at [now], or null when it isn't Sunday night. */
    fun week(now: LocalDateTime): LocalDate? = when {
        now.dayOfWeek == DayOfWeek.SUNDAY && now.hour >= FROM_HOUR -> now.toLocalDate().with(TemporalAdjusters.previous(DayOfWeek.MONDAY))
        now.dayOfWeek == DayOfWeek.MONDAY && now.hour < TO_HOUR -> now.toLocalDate().minusWeeks(1)
        else -> null
    }

    private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

    /** "🎵 Best of 14–20 Dec". */
    fun weekName(monday: LocalDate): String {
        val sunday = monday.plusDays(6)
        val from = if (monday.month == sunday.month) "${monday.dayOfMonth}" else monday.format(DAY)
        return "🎵 Best of $from–${sunday.format(DAY)}"
    }

    fun handName(day: LocalDate): String = "🎵 Beat reel ${day.format(DAY)}"
}
