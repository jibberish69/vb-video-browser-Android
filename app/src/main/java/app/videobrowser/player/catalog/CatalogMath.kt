package app.videobrowser.player.catalog

import kotlin.math.max
import kotlin.math.min

/**
 * 🔎 The scene catalog's rules, plain so they can be tested: reading what the body-region
 * detector saw in a frame, then turning one look per second into stretches of a video (the
 * action, the breaks between, and close-ups of the hips or between the legs).
 */
object CatalogMath {
    /** The detector's regions, in its own order. */
    val LABELS = listOf(
        "FEMALE_GENITALIA_COVERED", "FACE_FEMALE", "BUTTOCKS_EXPOSED", "FEMALE_BREAST_EXPOSED",
        "FEMALE_GENITALIA_EXPOSED", "MALE_BREAST_EXPOSED", "ANUS_EXPOSED", "FEET_EXPOSED",
        "BELLY_COVERED", "FEET_COVERED", "ARMPITS_COVERED", "ARMPITS_EXPOSED", "FACE_MALE",
        "BELLY_EXPOSED", "MALE_GENITALIA_EXPOSED", "ANUS_COVERED", "FEMALE_BREAST_COVERED", "BUTTOCKS_COVERED",
    )
    private val GENITALS = setOf("FEMALE_GENITALIA_EXPOSED", "MALE_GENITALIA_EXPOSED")
    private val HIPS = setOf("BUTTOCKS_EXPOSED", "ANUS_EXPOSED")
    private val NUDE = GENITALS + HIPS + setOf("FEMALE_BREAST_EXPOSED")
    private val FACES = setOf("FACE_FEMALE", "FACE_MALE")

    /** The square the detector looks at, in pixels. */
    const val SIZE = 320

    /** Where a [srcW]×[srcH] frame sits once fitted into the square: its size there and the bars around it. */
    data class Fit(val w: Int, val h: Int, val padX: Int, val padY: Int)

    fun fit(srcW: Int, srcH: Int, size: Int = SIZE): Fit {
        val k = min(size.toFloat() / max(1, srcW), size.toFloat() / max(1, srcH))
        val w = max(1, Math.round(srcW * k)); val h = max(1, Math.round(srcH * k))
        return Fit(w, h, (size - w) / 2, (size - h) / 2)
    }

    /** [r] (as parts of the square) as parts of the frame itself, the bars taken away. */
    fun inFrame(r: Region, f: Fit, size: Int = SIZE): Region {
        fun x(v: Float) = ((v * size - f.padX) / f.w).coerceIn(0f, 1f)
        fun y(v: Float) = ((v * size - f.padY) / f.h).coerceIn(0f, 1f)
        return r.copy(x1 = x(r.x1), y1 = y(r.y1), x2 = x(r.x2), y2 = y(r.y2))
    }

    /** How far apart the looks are: once a second, less often in long videos (at most about 2,400 looks). */
    fun step(durationMs: Long): Long = maxOf(1000L, (durationMs / 2400 + 999) / 1000 * 1000)

    internal data class ScanTiming(val stepMs: Long, val durationMs: Long)

    internal fun scanTiming(looks: List<Look>, durationMs: Long): ScanTiming {
        val stepMs = if (looks.size >= 2) (looks[1].atMs - looks[0].atMs).coerceAtLeast(1) else step(durationMs)
        // The last sample may cover only part of an interval. Estimate its end only for a source of unknown duration.
        val endMs = if (durationMs > 0) durationMs else (looks.lastOrNull()?.atMs ?: 0L) + stepMs
        return ScanTiming(stepMs, endMs)
    }

    /** A saved scan may include samples from a longer version of this video. */
    internal fun samplesBeforeEnd(looks: List<Look>, endMs: Long): List<Look> =
        if (looks.isNotEmpty() && looks.last().atMs >= endMs) looks.takeWhile { it.atMs < endMs } else looks

    val CLOSE_UPS = setOf(Kind.CLOSE_GENITALS, Kind.CLOSE_HIPS)

    /**
     * ⏭ The break to jump over at [posMs] while playing: one of [stretches] at least [minMs] long,
     * with more than [leftMs] of it still to come. Null: play on.
     */
    fun breakAt(stretches: List<Stretch>, posMs: Long, minMs: Long = 4000, leftMs: Long = 1500): Stretch? =
        stretches.firstOrNull { it.kind == Kind.BREAK && it.lengthMs >= minMs && posMs >= it.startMs && it.endMs - posMs > leftMs }

    /**
     * ⏭ Follows playback tick by tick and says where to jump to skip a break, but only a break that
     * playing ran into: one the owner sought or resumed into is theirs to watch.
     */
    class BreakSkipper {
        private var lastPos = -1L
        private var spared = -1L
        private var userJump = false

        /** Playback was stopped or left (the next position is a fresh start). */
        fun reset() { lastPos = -1; spared = -1; userJump = false }

        /** The owner moved playback, however short the move: a break it lands in is theirs to watch. */
        fun userMoved() { userJump = true }

        /** Where to seek to at [posMs] (null: play on). A tick is 200 ms; fast play covers a few seconds at most. */
        fun next(breaks: List<Stretch>, posMs: Long, playing: Boolean, seeking: Boolean): Long? {
            val prev = lastPos
            lastPos = posMs
            val own = userJump
            userJump = false
            val b = breakAt(breaks, posMs)
            if (b == null) {
                if (breaks.none { it.kind == Kind.BREAK && posMs >= it.startMs && posMs < it.endMs }) spared = -1
                return null
            }
            if (b.startMs == spared) return null
            val jumped = own || if (prev < 0) posMs > 1500 else posMs < prev - 500 || posMs > prev + 3000
            if (jumped || seeking) { spared = b.startMs; return null }
            if (!playing) return null
            lastPos = b.endMs
            return b.endMs
        }
    }

    /** A close-up's clip: where it is, and the categories it goes in. */
    data class CloseUp(val startMs: Long, val endMs: Long, val tags: List<String>)

    /** The close-ups as clips to save, each at least [minMs] long, none already saved at the same place. */
    fun closeUpClips(stretches: List<Stretch>, existing: List<LongRange> = emptyList(), minMs: Long = 2000): List<CloseUp> =
        stretches.filter { (it.kind == Kind.CLOSE_GENITALS || it.kind == Kind.CLOSE_HIPS) && it.lengthMs >= minMs }
            .filter { s -> existing.none { kotlin.math.abs(it.first - s.startMs) < 1000 && kotlin.math.abs(it.last - s.endMs) < 1000 } }
            .map { CloseUp(it.startMs, it.endMs, listOf("close-up", if (it.kind == Kind.CLOSE_GENITALS) "groin" else "hips")) }

    const val ACTION_COLOUR = 0xCCFF7043.toInt()
    const val CLOSE_COLOUR = 0xFFFF4081.toInt()

    /** 🔎 The band under the seek bar: the action, then close-ups over it, as shares of [durationMs] with their colours. Breaks are left bare. */
    fun spans(stretches: List<Stretch>, durationMs: Long): List<Triple<Float, Float, Int>> {
        if (durationMs <= 0) return emptyList()
        fun share(ms: Long) = (ms.toFloat() / durationMs).coerceIn(0f, 1f)
        val order = listOf(Kind.ACTION, Kind.CLOSE_HIPS, Kind.CLOSE_GENITALS)
        return stretches.filter { it.kind != Kind.BREAK }.sortedBy { order.indexOf(it.kind) }
            .map { Triple(share(it.startMs), share(it.endMs), if (it.kind == Kind.ACTION) ACTION_COLOUR else CLOSE_COLOUR) }
    }

    /** One region found in a frame: its label, how sure, and its box as parts of the frame (0..1). */
    data class Region(val label: String, val score: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
        val area: Float get() = max(0f, x2 - x1) * max(0f, y2 - y1)
    }

    /**
     * The regions in the detector's answer for a [size]×[size] picture: [out] is laid out as
     * 4 + labels rows (centre x, centre y, width, height, then a score per label) of [count] columns.
     * Overlapping boxes of the same label keep only the surest.
     */
    fun regions(out: FloatArray, count: Int, size: Int = 320, minScore: Float = 0.3f, overlap: Float = 0.45f): List<Region> {
        val rows = 4 + LABELS.size
        require(out.size >= rows * count) { "the answer is too short" }
        val found = ArrayList<Region>()
        for (i in 0 until count) {
            var best = -1; var bestScore = minScore
            for (k in LABELS.indices) {
                val s = out[(4 + k) * count + i]
                if (s >= bestScore) { best = k; bestScore = s }
            }
            if (best < 0) continue
            val cx = out[i] / size; val cy = out[count + i] / size
            val w = out[2 * count + i] / size; val h = out[3 * count + i] / size
            found += Region(LABELS[best], bestScore, (cx - w / 2).coerceIn(0f, 1f), (cy - h / 2).coerceIn(0f, 1f), (cx + w / 2).coerceIn(0f, 1f), (cy + h / 2).coerceIn(0f, 1f))
        }
        val kept = ArrayList<Region>()
        for (r in found.sortedByDescending { it.score }) {
            if (kept.none { it.label == r.label && iou(it, r) > overlap }) kept += r
        }
        return kept
    }

    fun iou(a: Region, b: Region): Float {
        val w = min(a.x2, b.x2) - max(a.x1, b.x1); val h = min(a.y2, b.y2) - max(a.y1, b.y1)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        return inter / (a.area + b.area - inter)
    }

    /** What one look at the video at [atMs] showed. */
    data class Look(val atMs: Long, val nudity: Float, val genitals: Float, val hips: Float, val faceOnly: Boolean)

    /** One look from the regions found: how sure of nudity, and how much of the frame the closest region fills. */
    fun look(atMs: Long, regions: List<Region>): Look {
        val nude = regions.filter { it.label in NUDE }
        return Look(
            atMs,
            nudity = nude.maxOfOrNull { it.score } ?: 0f,
            genitals = regions.filter { it.label in GENITALS }.maxOfOrNull { it.area } ?: 0f,
            hips = regions.filter { it.label in HIPS }.maxOfOrNull { it.area } ?: 0f,
            faceOnly = nude.isEmpty() && regions.any { it.label in FACES },
        )
    }

    enum class Kind { ACTION, BREAK, CLOSE_GENITALS, CLOSE_HIPS }

    /** A stretch of the video, [startMs] to [endMs]. */
    data class Stretch(val startMs: Long, val endMs: Long, val kind: Kind) {
        val lengthMs: Long get() = endMs - startMs
    }

    /** Middle of three, so one odd frame doesn't start or end a stretch. */
    fun smooth(values: List<Float>): List<Float> = values.indices.map { i ->
        listOf(values[max(0, i - 1)], values[i], values[min(values.lastIndex, i + 1)]).sorted()[1]
    }

    /**
     * Where [on] holds, with hysteresis: it starts at [start] or more and goes on until it falls
     * below [stop]. Runs shorter than [minMs] go; gaps up to [gapMs] are bridged.
     */
    private fun runs(samples: List<Look>, stepMs: Long, endMs: Long, value: (Look) -> Float, start: Float, stop: Float, minMs: Long, gapMs: Long): List<Pair<Long, Long>> {
        val v = smooth(samples.map(value))
        val raw = ArrayList<Pair<Long, Long>>()
        var from = -1L
        for (i in samples.indices) {
            val inside = if (from >= 0) v[i] >= stop else v[i] >= start
            if (inside && from < 0) from = samples[i].atMs
            if (!inside && from >= 0) { raw += from to samples[i].atMs; from = -1 }
        }
        if (from >= 0) raw += from to min(endMs, samples.last().atMs + stepMs)
        val merged = ArrayList<Pair<Long, Long>>()
        for (r in raw) {
            val last = merged.lastOrNull()
            if (last != null && r.first - last.second <= gapMs) merged[merged.lastIndex] = last.first to r.second else merged += r
        }
        return merged.filter { it.second - it.first >= minMs }
    }

    /**
     * The video's stretches: the action (nudity held for at least [minActionMs], gaps up to
     * [gapMs] bridged), the breaks between, and close-ups (a region filling at least [closeArea] of the frame).
     */
    fun stretches(
        looks: List<Look>, durationMs: Long, stepMs: Long = 1000,
        minActionMs: Long = 4000, gapMs: Long = 3000, closeArea: Float = 0.25f, minCloseMs: Long = 2000,
    ): List<Stretch> {
        val samples = samplesBeforeEnd(looks, durationMs)
        if (samples.isEmpty()) return emptyList()
        val action = runs(samples, stepMs, durationMs, { it.nudity }, 0.5f, 0.3f, minActionMs, gapMs)
        val out = ArrayList<Stretch>()
        var at = 0L
        for ((a, b) in action) {
            if (a - at > 0) out += Stretch(at, a, Kind.BREAK)
            out += Stretch(a, b, Kind.ACTION)
            at = b
        }
        if (durationMs > at) out += Stretch(at, durationMs, Kind.BREAK)
        runs(samples, stepMs, durationMs, { if (it.genitals >= closeArea) 1f else 0f }, 0.5f, 0.5f, minCloseMs, stepMs + 1).forEach { out += Stretch(it.first, it.second, Kind.CLOSE_GENITALS) }
        runs(samples, stepMs, durationMs, { if (it.hips >= closeArea) 1f else 0f }, 0.5f, 0.5f, minCloseMs, stepMs + 1).forEach { out += Stretch(it.first, it.second, Kind.CLOSE_HIPS) }
        return out.sortedWith(compareBy({ it.startMs }, { it.kind.ordinal }))
    }

    /**
     * ✂ Keep the action: the parts to keep, each widened by [padMs] (so a cut doesn't land on the
     * first thrust), joined where they then touch. [dropped] removes stretches the owner turned down;
     * [kinds] keeps other stretches instead (🎯 only the close-ups).
     */
    fun keep(stretches: List<Stretch>, durationMs: Long, padMs: Long = 500, dropped: Set<Long> = emptySet(), kinds: Set<Kind> = setOf(Kind.ACTION)): List<LongRange> {
        val parts = stretches.filter { it.kind in kinds && it.startMs !in dropped }.sortedBy { it.startMs }
            .map { max(0, it.startMs - padMs) to min(durationMs, it.endMs + padMs) }
        val out = ArrayList<Pair<Long, Long>>()
        for (p in parts) {
            val last = out.lastOrNull()
            if (last != null && p.first <= last.second) out[out.lastIndex] = last.first to max(last.second, p.second) else out += p
        }
        return out.map { it.first..it.second }
    }
}
