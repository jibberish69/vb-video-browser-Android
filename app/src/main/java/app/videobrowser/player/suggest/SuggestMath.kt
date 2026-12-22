package app.videobrowser.player.suggest

import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.TasteMath
import app.videobrowser.player.catalog.TasteMath.Choice
import app.videobrowser.player.catalog.TasteMath.Evidence
import app.videobrowser.player.catalog.TasteMath.Scene
import app.videobrowser.player.player.SceneMath
import kotlin.math.max
import kotlin.math.min

/**
 * ✨ Which stretches of a video to suggest as clips (docs/ROADMAP-5.md §5.2), kept plain so it can
 * be tested: the segments between scene changes, how much they look like what the owner likes,
 * and how lively they are.
 */
object SuggestMath {
    /** Videos shorter than this aren't looked at. */
    const val MIN_VIDEO_MS = 20_000L
    const val MIN_MS = 3_000L
    const val MAX_MS = 20_000L
    /** A longer scene is split into windows this long. */
    const val WINDOW_MIN_MS = 8_000L
    const val WINDOW_MAX_MS = 12_000L
    const val PER_VIDEO = 5

    /** Clips the owner rated before suggestions start by themselves. */
    const val RATED_TO_START = 5

    /** Change between pictures (0..1) at which a stretch counts as fully lively. */
    const val LIVELY_CHANGE = 0.15
    /** Less lively than this, and with nothing known of the owner's taste, there's no reason to suggest it. */
    const val MIN_LIVELY = 0.1
    /** A taste estimate at least this high is the reason given. */
    const val LIKED = 0.6

    /** Why something is suggested, as kept in the inbox. A text not known here (another feature's own) is shown as it is. */
    const val WHY_LIKED = "liked"
    const val WHY_WATCHED = "watched"
    const val WHY_LIVELY = "lively"

    fun label(why: String): String = when (why) {
        WHY_LIKED -> "Like clips you gave 5 ★"
        WHY_WATCHED -> "Like scenes you usually watch"
        WHY_LIVELY -> "A lively part"
        else -> why
    }

    /* ---------- segments ---------- */

    /** How much of [r] the [others] cover together, 0..1. */
    fun covered(r: LongRange, others: List<LongRange>): Double {
        val len = r.last - r.first
        if (len <= 0) return 0.0
        var at = r.first
        var sum = 0L
        for (o in others.sortedBy { it.first }) {
            val a = max(at, o.first); val b = min(r.last, o.last)
            if (b > a) { sum += b - a; at = b }
        }
        return sum.toDouble() / len
    }

    /**
     * The segments of a video of [durationMs] to choose from: its scenes (between [cuts], within
     * its Main part [bounds] if it has one) of [MIN_MS] to [MAX_MS], longer ones split at their
     * strongest changes ([diffs], [stepMs] apart). One covered for more than half by a clip there
     * is, or by a stretch turned down before, is left out.
     */
    fun candidates(
        cuts: List<Long>, diffs: DoubleArray, stepMs: Long, durationMs: Long,
        clips: List<LongRange> = emptyList(), rejected: List<LongRange> = emptyList(), bounds: LongRange? = null,
    ): List<LongRange> = SceneMath.within(SceneMath.scenes(cuts, durationMs), bounds)
        .flatMap { s -> if (s.last - s.first > MAX_MS) split(s, diffs, stepMs) else listOf(s) }
        .filter { it.last - it.first >= MIN_MS }
        .filter { covered(it, clips) <= 0.5 && covered(it, rejected) <= 0.5 }

    /** [scene] (longer than [MAX_MS]) in windows of [WINDOW_MIN_MS] to [WINDOW_MAX_MS], each ending where the picture changes most. */
    fun split(scene: LongRange, diffs: DoubleArray, stepMs: Long): List<LongRange> {
        val out = ArrayList<LongRange>()
        var at = scene.first
        while (true) {
            val left = scene.last - at
            if (left <= WINDOW_MAX_MS) { if (left > 0) out += at..scene.last; return out }
            // What's left after this window must still split into whole windows: 8 to 12 s, or 16 s and up.
            val lo = if (left <= 2 * WINDOW_MAX_MS) max(WINDOW_MIN_MS, left - WINDOW_MAX_MS) else WINDOW_MIN_MS
            val hi = if (left <= 2 * WINDOW_MAX_MS) min(WINDOW_MAX_MS, left - WINDOW_MIN_MS) else min(WINDOW_MAX_MS, left - 2 * WINDOW_MIN_MS)
            val from = (at + lo + stepMs - 1) / stepMs
            val to = min((at + hi) / stepMs, diffs.size - 1L)
            val best = (from..to).maxByOrNull { diffs[it.toInt()] }?.takeIf { diffs[it.toInt()] > 0 }
            val end = best?.times(stepMs) ?: (at + (lo + hi) / 2)
            out += at..end
            at = end
        }
    }

    /* ---------- scores ---------- */

    /** How lively [r] is, 0..1: the average change between its pictures (not the cut it starts at). */
    fun lively(r: LongRange, diffs: DoubleArray, stepMs: Long): Double {
        var sum = 0.0; var n = 0
        var i = (r.first / stepMs).toInt() + 1
        while (i < diffs.size && i * stepMs < r.last) { sum += diffs[i]; n++; i++ }
        return if (n == 0) 0.0 else (sum / n / LIVELY_CHANGE).coerceIn(0.0, 1.0)
    }

    /** What is known of the owner's taste, and the scenes of one video it applies to. */
    class Taste(val looks: List<Look>, val scenes: List<Scene>, val stepMs: Long, val evidence: Map<Scene, Evidence>, val choices: Map<Scene, Choice>)

    /** How much the owner likes one scene, 0..1 (0.5: nothing known). The more seen of it, the surer. */
    fun liking(e: Evidence, choice: Choice): Double {
        if (choice == Choice.ALWAYS) return 0.0
        val sure = e.totalMs.toDouble() / (e.totalMs + TasteMath.MIN_EVIDENCE_MS)
        return 0.5 + (0.5 - e.skipShare) * sure
    }

    /** A segment worth suggesting. */
    data class Pick(val range: LongRange, val score: Double, val why: String)

    /** [r]'s score, or null when it isn't worth suggesting (a scene usually skipped; or nothing liked and nothing happening). */
    fun score(r: LongRange, diffs: DoubleArray, stepMs: Long, ageMs: Long, taste: Taste?): Pick? {
        val lively = lively(r, diffs, stepMs)
        val ms = taste?.let { TasteMath.tally(it.looks, it.scenes, it.stepMs, r.first, r.last) }
        val total = ms?.sum() ?: 0L
        var liking = 0.5
        var why = WHY_LIVELY
        if (taste != null && ms != null && total > 0) {
            val main = TasteMath.SCENES[ms.indices.maxByOrNull { ms[it] }!!]
            if (main in TasteMath.toSkip(taste.evidence, taste.choices)) return null
            fun of(s: Scene) = taste.evidence[s] ?: Evidence()
            liking = TasteMath.SCENES.sumOf { liking(of(it), taste.choices[it] ?: Choice.LEARN) * ms[it.ordinal] } / total
            if (liking >= LIKED) why = if (of(main).likedMs > 0) WHY_LIKED else WHY_WATCHED
        }
        if (why == WHY_LIVELY && lively < MIN_LIVELY) return null
        val fresh = 1.0 / (1.0 + max(0L, ageMs) / (30.0 * 24 * 60 * 60_000))
        return Pick(r, 0.6 * liking + 0.3 * lively + 0.1 * fresh, why)
    }

    /** The best [max] of [segments], the best first. */
    fun best(segments: List<LongRange>, diffs: DoubleArray, stepMs: Long, ageMs: Long, taste: Taste?, max: Int = PER_VIDEO): List<Pick> =
        segments.mapNotNull { score(it, diffs, stepMs, ageMs, taste) }
            .sortedWith(compareByDescending<Pick> { it.score }.thenBy { it.range.first }).take(max)
}
