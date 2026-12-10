package app.videobrowser.player.catalog

import app.videobrowser.player.catalog.CatalogMath.Kind
import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.CatalogMath.Stretch
import kotlin.math.max
import kotlin.math.min

/**
 * 🧠 Learning what the owner skips, kept plain so it can be tested. Each look at a scanned video
 * has a kind of scene; while videos play, the time watched and the time jumped over are added up
 * by scene, and star ratings on clips count too. A scene skipped most of the time, with enough
 * time seen to judge, is one the owner usually skips.
 */
object TasteMath {
    enum class Scene(val label: String) {
        TALK("Talking (faces, no bodies)"),
        BREAK("Other breaks"),
        ACTION("The action, from further back"),
        CLOSE_GENITALS("Close-ups of the groin"),
        CLOSE_HIPS("Close-ups of the hips"),
    }

    val SCENES = Scene.values().toList()

    /** Time seen before a scene is judged (2 minutes). */
    const val MIN_EVIDENCE_MS = 120_000L

    /** Skipped at least this share of the time: usually skipped. */
    const val SKIP_SHARE = 0.6

    /** Skipped at most this share: usually watched. */
    const val KEEP_SHARE = 0.25

    /** A forward jump longer than this is going somewhere, not skipping a scene (3 minutes). */
    const val MAX_SKIP_MS = 180_000L

    /** A forward move up to this between two ticks is playing on (fast play included), longer is a jump. */
    const val PLAY_STEP_MS = 3_000L

    /** The scene at one look: a close-up first, then the action, else a break (talking when only faces were seen). */
    fun sceneOf(stretches: List<Stretch>, look: Look): Scene {
        val t = look.atMs
        val here = stretches.filter { t >= it.startMs && t < it.endMs }.map { it.kind }
        return when {
            Kind.CLOSE_GENITALS in here -> Scene.CLOSE_GENITALS
            Kind.CLOSE_HIPS in here -> Scene.CLOSE_HIPS
            Kind.ACTION in here -> Scene.ACTION
            look.faceOnly -> Scene.TALK
            else -> Scene.BREAK
        }
    }

    /** The scene of each look, one odd look between two of the same kind taking their kind. */
    fun scenes(looks: List<Look>, stretches: List<Stretch>): List<Scene> {
        val raw = looks.map { sceneOf(stretches, it) }
        return raw.indices.map { i ->
            val prev = raw.getOrNull(i - 1); val next = raw.getOrNull(i + 1)
            if (prev != null && prev == next && raw[i] != prev) prev else raw[i]
        }
    }

    /** How much of [fromMs] to [toMs] each scene takes, in ms (index by [Scene.ordinal]). */
    fun tally(looks: List<Look>, scenes: List<Scene>, stepMs: Long, fromMs: Long, toMs: Long): LongArray {
        val out = LongArray(SCENES.size)
        if (toMs <= fromMs) return out
        for (i in looks.indices) {
            val a = looks[i].atMs
            val b = looks.getOrNull(i + 1)?.atMs ?: (a + stepMs)
            val overlap = min(b, toMs) - max(a, fromMs)
            if (overlap > 0) out[scenes[i].ordinal] += overlap
        }
        return out
    }

    /** What is known of one scene: watched and jumped over while playing, in clips rated 4–5 and 1–2 stars. */
    data class Evidence(val watchedMs: Long = 0, val skippedMs: Long = 0, val likedMs: Long = 0, val dislikedMs: Long = 0) {
        val totalMs: Long get() = watchedMs + skippedMs + likedMs + dislikedMs
        /** The share of what is known that says "not this". */
        val skipShare: Double get() = if (totalMs == 0L) 0.0 else (skippedMs + dislikedMs).toDouble() / totalMs
    }

    enum class Verdict { UNSURE, SKIPPED, WATCHED, MIXED }

    fun verdict(e: Evidence): Verdict = when {
        e.totalMs < MIN_EVIDENCE_MS -> Verdict.UNSURE
        e.skipShare >= SKIP_SHARE -> Verdict.SKIPPED
        e.skipShare <= KEEP_SHARE -> Verdict.WATCHED
        else -> Verdict.MIXED
    }

    /** What the owner chose for a scene: let VB Player learn, or decide themselves. */
    enum class Choice { LEARN, ALWAYS, NEVER }

    /** The scenes to jump over: chosen to, or learned to be usually skipped (unless chosen never to). */
    fun toSkip(evidence: Map<Scene, Evidence>, choices: Map<Scene, Choice>): Set<Scene> = SCENES.filter { s ->
        when (choices[s] ?: Choice.LEARN) {
            Choice.ALWAYS -> true
            Choice.NEVER -> false
            Choice.LEARN -> verdict(evidence[s] ?: Evidence()) == Verdict.SKIPPED
        }
    }.toSet()

    /**
     * The stretches of a video to jump over: runs of looks whose scene is in [skip], joined where
     * they touch, each at least [minMs] long. Given as breaks so the break skipper can take them.
     */
    fun skipStretches(looks: List<Look>, scenes: List<Scene>, stepMs: Long, durationMs: Long, skip: Set<Scene>, minMs: Long = 4000): List<Stretch> {
        if (skip.isEmpty()) return emptyList()
        val samples = CatalogMath.samplesBeforeEnd(looks, durationMs)
        val out = ArrayList<Stretch>()
        var from = -1L
        for (i in samples.indices) {
            val inside = scenes[i] in skip
            if (inside && from < 0) from = samples[i].atMs
            if (!inside && from >= 0) { out += Stretch(from, samples[i].atMs, Kind.BREAK); from = -1 }
        }
        if (from >= 0) out += Stretch(from, min(durationMs, samples.last().atMs + stepMs), Kind.BREAK)
        return out.filter { it.lengthMs >= minMs }
    }

    /** [a] and [b] together: overlapping or touching stretches joined into one. */
    fun union(a: List<Stretch>, b: List<Stretch>): List<Stretch> {
        val out = ArrayList<Stretch>()
        for (s in (a + b).sortedBy { it.startMs }) {
            val last = out.lastOrNull()
            if (last != null && s.startMs <= last.endMs) out[out.lastIndex] = Stretch(last.startMs, max(last.endMs, s.endMs), Kind.BREAK)
            else out += Stretch(s.startMs, s.endMs, Kind.BREAK)
        }
        return out
    }

    /** What the owner did between two ticks: played [range] on, or jumped over it. */
    data class Seen(val fromMs: Long, val toMs: Long, val skipped: Boolean)

    /**
     * Follows playback tick by tick and tells what was watched and what was jumped over. Only the
     * owner's own moves ([userMoved]: a jump, the bar or a drag let go, a mark) count as skips,
     * however short: any other move (VB Player's own, a preview, a handle being placed) teaches
     * nothing. [movedTo] says where VB Player's own jumps landed. While the bar is held, nothing
     * counts until it's let go, then the whole move counts once.
     */
    class Watcher {
        private var lastPos = -1L
        private var userJump = false

        fun reset() { lastPos = -1; userJump = false }

        /** VB Player itself moved playback to [ms]. */
        fun movedTo(ms: Long) { lastPos = ms; userJump = false }

        /** The owner moved playback (a jump, a drag, the bar let go): a move ahead counts as skipped. */
        fun userMoved() { userJump = true }

        fun next(posMs: Long, playing: Boolean, seeking: Boolean): Seen? {
            if (seeking) return null
            val prev = lastPos
            val jump = userJump
            lastPos = posMs
            userJump = false
            if (prev < 0) return null
            val d = posMs - prev
            return when {
                d <= 0 -> null
                d > MAX_SKIP_MS -> null
                jump -> Seen(prev, posMs, skipped = true)
                d > PLAY_STEP_MS -> null
                playing -> Seen(prev, posMs, skipped = false)
                else -> null
            }
        }
    }

    /** Adds [ms] to [into] (both by scene), as watched or skipped. */
    fun add(into: Map<Scene, Evidence>, ms: LongArray, skipped: Boolean): Map<Scene, Evidence> = SCENES.associateWith { s ->
        val e = into[s] ?: Evidence()
        val v = ms[s.ordinal]
        if (skipped) e.copy(skippedMs = e.skippedMs + v) else e.copy(watchedMs = e.watchedMs + v)
    }

    /** Clips with stars, by scene: 4 or 5 stars count as liked, 1 or 2 as not, 3 as neither. */
    fun ratings(rated: List<Pair<Int, LongArray>>): Map<Scene, Evidence> = SCENES.associateWith { s ->
        Evidence(
            likedMs = rated.filter { it.first >= 4 }.sumOf { it.second[s.ordinal] },
            dislikedMs = rated.filter { it.first in 1..2 }.sumOf { it.second[s.ordinal] },
        )
    }

    /** Watching and ratings together. */
    fun combine(watching: Map<Scene, Evidence>, ratings: Map<Scene, Evidence>): Map<Scene, Evidence> = SCENES.associateWith { s ->
        val w = watching[s] ?: Evidence(); val r = ratings[s] ?: Evidence()
        Evidence(w.watchedMs, w.skippedMs, w.likedMs + r.likedMs, w.dislikedMs + r.dislikedMs)
    }

    /** Kept as text: "watched,skipped" per scene, separated by ';'. */
    fun encode(e: Map<Scene, Evidence>): String = SCENES.joinToString(";") { s -> (e[s] ?: Evidence()).let { "${it.watchedMs},${it.skippedMs}" } }

    fun decode(text: String?): Map<Scene, Evidence> {
        val parts = text.orEmpty().split(';')
        return SCENES.associateWith { s ->
            val p = parts.getOrNull(s.ordinal)?.split(',')
            Evidence(p?.getOrNull(0)?.toLongOrNull()?.coerceAtLeast(0) ?: 0, p?.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
        }
    }

    fun encodeChoices(c: Map<Scene, Choice>): String = c.filterValues { it != Choice.LEARN }.entries.joinToString(";") { "${it.key.name}=${it.value.name}" }

    fun decodeChoices(text: String?): Map<Scene, Choice> = text.orEmpty().split(';').mapNotNull { p ->
        val kv = p.split('=')
        val s = SCENES.firstOrNull { it.name == kv.getOrNull(0) } ?: return@mapNotNull null
        val c = Choice.values().firstOrNull { it.name == kv.getOrNull(1) } ?: return@mapNotNull null
        s to c
    }.toMap()
}
