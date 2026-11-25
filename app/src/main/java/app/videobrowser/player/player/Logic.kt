package app.videobrowser.player.player

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.VideoRef
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Plain-math pieces of the player, kept apart so they can be tested on a computer. */

data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

object TileMath {
    const val MAX_TILES = 4

    /**
     * Where each video goes, the way Video Browser lays them out:
     * 1 = whole screen; 2 = split at the divider (rows upright, side by side when wide);
     * 3 = rows upright, three across when wide; 4 = rows upright (or 2×2 if chosen), 2×2 when wide.
     */
    fun layout(n: Int, w: Int, h: Int, split: Float, gap: Int, gridUpright: Boolean): List<Box> {
        if (n <= 0) return emptyList()
        val wide = w > h
        return when (n) {
            1 -> listOf(Box(0, 0, w, h))
            2 -> {
                val s = split.coerceIn(0.15f, 0.85f)
                if (wide) {
                    val x = (w * s).roundToInt()
                    listOf(Box(0, 0, x - gap / 2, h), Box(x + (gap - gap / 2), 0, w, h))
                } else {
                    val y = (h * s).roundToInt()
                    listOf(Box(0, 0, w, y - gap / 2), Box(0, y + (gap - gap / 2), w, h))
                }
            }
            3 -> if (wide) columns(3, w, h, gap) else rows(3, w, h, gap)
            else -> if (wide || gridUpright) grid2x2(w, h, gap) else rows(4, w, h, gap)
        }
    }

    private fun rows(n: Int, w: Int, h: Int, gap: Int): List<Box> {
        val each = (h - gap * (n - 1)) / n.toFloat()
        return (0 until n).map { i ->
            val top = (i * (each + gap)).roundToInt()
            val bottom = if (i == n - 1) h else (top + each).roundToInt()
            Box(0, top, w, bottom)
        }
    }

    private fun columns(n: Int, w: Int, h: Int, gap: Int): List<Box> {
        val each = (w - gap * (n - 1)) / n.toFloat()
        return (0 until n).map { i ->
            val left = (i * (each + gap)).roundToInt()
            val right = if (i == n - 1) w else (left + each).roundToInt()
            Box(left, 0, right, h)
        }
    }

    private fun grid2x2(w: Int, h: Int, gap: Int): List<Box> {
        val cw = (w - gap) / 2
        val ch = (h - gap) / 2
        return listOf(
            Box(0, 0, cw, ch), Box(cw + gap, 0, w, ch),
            Box(0, ch + gap, cw, h), Box(cw + gap, ch + gap, w, h),
        )
    }
}

object TapMath {
    /** −1 = left third (jump back), 1 = right third (jump ahead), 0 = middle (zoom). */
    fun side(x: Float, width: Int): Int {
        if (width <= 0) return 0
        val f = x / width
        return when {
            f < 1f / 3f -> -1
            f > 2f / 3f -> 1
            else -> 0
        }
    }
}

/**
 * Side double-taps: each further tap on the same side within the window adds another jump,
 * and the bubble shows the running total ("+30 s").
 */
class SkipRun(private val windowMs: Long = 900) {
    var side = 0
        private set
    var total = 0
        private set
    private var until = 0L

    /** A tap that should continue the run, if one is going on this side. */
    fun continues(side: Int, now: Long) = side != 0 && side == this.side && now < until

    /** Adds one jump; returns the running total in seconds (negative = back). */
    fun add(side: Int, secs: Int, now: Long): Int {
        if (!continues(side, now)) { this.side = side; total = 0 }
        total += side * secs
        until = now + windowMs
        return total
    }

    fun active(now: Long) = side != 0 && now < until
}

/**
 * Zoom for one tile. The picture is laid out at its fitted (or filled) size, centred; on top of
 * that it is scaled by [k] and shifted by [tx],[ty] pixels. Shifts are clamped so no empty edge
 * shows where the picture is bigger than the tile.
 */
class ZoomState {
    var k = 1f
        private set
    var tx = 0f
        private set
    var ty = 0f
        private set

    /** Viewport (tile) and fitted picture sizes, in pixels. */
    var vw = 1f; var vh = 1f; var cw = 1f; var ch = 1f

    /** How far pinching can zoom in (⚙ Settings). */
    var maxK = MAX
        set(v) { field = v.coerceAtLeast(1f); if (k > field) { k = field; clamp() } }

    fun setSizes(viewW: Float, viewH: Float, contentW: Float, contentH: Float) {
        vw = max(1f, viewW); vh = max(1f, viewH); cw = max(1f, contentW); ch = max(1f, contentH)
        clamp()
    }

    fun reset() { k = 1f; tx = 0f; ty = 0f }

    /** Pinch: scale by [factor] around the focal point (fx, fy) given relative to the tile's top-left. */
    fun pinch(factor: Float, fx: Float, fy: Float) {
        val nk = (k * factor).coerceIn(1f, maxK)
        val px = fx - vw / 2; val py = fy - vh / 2
        // Keep the picture point under the fingers where it is.
        tx = px - (px - tx) * (nk / k)
        ty = py - (py - ty) * (nk / k)
        k = nk
        clamp()
    }

    fun pan(dx: Float, dy: Float) { tx += dx; ty += dy; clamp() }

    /** Double-tap in the middle: 2.5× at the tapped point, or back to the whole picture. */
    fun toggleAt(fx: Float, fy: Float) {
        if (k > 1.01f) reset() else pinch(2.5f, fx, fy)
    }

    private fun clamp() {
        if (k <= 1.0001f) { k = 1f }
        val mx = max(0f, (cw * k - vw) / 2)
        val my = max(0f, (ch * k - vh) / 2)
        tx = tx.coerceIn(-mx, mx)
        ty = ty.coerceIn(-my, my)
    }

    /** As Video Browser saves it: scale and the picture point at the tile's centre (0..1 shares). */
    fun normalized(): Triple<Float, Float, Float> {
        val x = 0.5f - tx / (cw * k)
        val y = 0.5f - ty / (ch * k)
        return Triple(k, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    fun applyNormalized(s: Float, x: Float, y: Float) {
        k = s.coerceIn(1f, maxK)
        tx = -(x - 0.5f) * cw * k
        ty = -(y - 0.5f) * ch * k
        clamp()
    }

    companion object {
        const val MAX = 8f

        /** How much this picture would have to grow from fitting the tile to filling it (1 = already fills). */
        fun coverRatio(viewW: Int, viewH: Int, aspect: Float): Float {
            if (viewW <= 0 || viewH <= 0 || aspect <= 0f) return 1f
            val viewAspect = viewW.toFloat() / viewH
            return if (aspect > viewAspect) aspect / viewAspect else viewAspect / aspect
        }

        /**
         * Picture size inside a tile: fitted (whole picture showing), filled (no black bars, edges
         * cropped), or fitted and then enlarged by up to [enlarge] times, never past filling.
         */
        fun picture(viewW: Int, viewH: Int, aspect: Float, fill: Boolean, enlarge: Float = 1f): Pair<Int, Int> {
            if (viewW <= 0 || viewH <= 0 || aspect <= 0f) return viewW to viewH
            val viewAspect = viewW.toFloat() / viewH
            val fitW: Float
            val fitH: Float
            if (aspect > viewAspect) { fitW = viewW.toFloat(); fitH = viewW / aspect } else { fitH = viewH.toFloat(); fitW = viewH * aspect }
            val cover = coverRatio(viewW, viewH, aspect)
            val s = if (fill) cover else min(cover, max(1f, enlarge))
            return (fitW * s).roundToInt() to (fitH * s).roundToInt()
        }

        /** Fitted (or filled) picture size inside a tile. */
        fun fitted(viewW: Int, viewH: Int, aspect: Float, fill: Boolean): Pair<Int, Int> = picture(viewW, viewH, aspect, fill)
    }
}

/**
 * Clip wall order: shuffled, every clip once before any repeats, and not a video that is
 * already on screen when that can be avoided.
 */
class WallQueue<T>(items: List<T>, private val videoOf: (T) -> String, private val shuffle: Boolean = true, private val random: java.util.Random = java.util.Random()) {
    private val all = items.toList()
    private var list = order()
    private var i = 0

    private fun order(): MutableList<T> = all.toMutableList().also { if (shuffle) it.shuffle(random) }

    val isEmpty get() = all.isEmpty()

    fun next(onScreen: Collection<String>): T? {
        if (all.isEmpty()) return null
        if (i >= list.size) { list = order(); i = 0 }
        // Prefer the next clip from a video not already showing.
        for (j in i until list.size) {
            if (videoOf(list[j]) !in onScreen) {
                val item = list.removeAt(j)
                list.add(i, item)
                i++
                return item
            }
        }
        // Every clip left this round is from a video on screen (a tile got ahead of the others):
        // show one of this round's clips again rather than the same video in two tiles.
        for (j in 0 until i) {
            if (videoOf(list[j]) !in onScreen) return list[j]
        }
        // Nothing avoids the screen (fewer videos than tiles): just the next one.
        return list[i++]
    }

    /** The first clips for [n] tiles, from different videos where possible. */
    fun firstPicks(n: Int): List<T> {
        val out = ArrayList<T>()
        val seen = HashSet<String>()
        repeat(min(n, max(1, all.size))) {
            next(seen)?.let { out += it; seen += videoOf(it) }
        }
        return out
    }
}

/** One part of a tile's playlist: a saved clip of a video, or (clip == null) the whole video. */
data class Segment(val video: VideoRef, val clip: Clip?)

/** What a looping playlist plays. */
object ClipPlan {
    /** Shortest clip worth playing (the clip panel saves nothing shorter). */
    const val MIN_CLIP_MS = 200L

    /**
     * Each video's clips that are on, in time order, each played as many times as it is set to
     * (its "Plays N×"); a video without any plays whole. The tile loops the lot until stopped.
     */
    fun segments(videos: List<VideoRef>, clipsOf: (VideoRef) -> List<Clip>): List<Segment> =
        videos.flatMap { v ->
            val clips = clipsOf(v).filter { it.on && it.end - it.start >= MIN_CLIP_MS }.sortedBy { it.start }
            if (clips.isEmpty()) listOf(Segment(v, null))
            else clips.flatMap { c -> List(c.repeat.coerceIn(1, 20)) { Segment(v, c) } }
        }

    /**
     * Where to start in [segments] to carry on from [posMs] in the first video: the clip playing
     * there or the next one after it (else the first), and how far into it.
     */
    fun startAt(segments: List<Segment>, posMs: Long): Pair<Int, Long> {
        if (segments.isEmpty() || posMs < 0) return 0 to 0L
        val first = segments[0].video.key
        for ((i, s) in segments.withIndex()) {
            if (s.video.key != first) break
            val c = s.clip ?: return i to posMs
            if (c.end > posMs) return i to (posMs - c.start).coerceAtLeast(0)
        }
        return 0 to 0L
    }
}

/** One-finger swipes on a video that isn't zoomed in (zoomed in, a swipe moves the picture). */
object SwipeMath {
    enum class Kind { NONE, SEEK, BRIGHTNESS, VOLUME }

    /** Sideways: move back or ahead. Up/down: brightness on the left half, volume on the right. */
    fun kind(dx: Float, dy: Float, startX: Float, width: Int, seek: Boolean, brightness: Boolean, volume: Boolean): Kind {
        if (abs(dx) > abs(dy)) return if (seek) Kind.SEEK else Kind.NONE
        val left = startX < width / 2f
        return when {
            left && brightness -> Kind.BRIGHTNESS
            !left && volume -> Kind.VOLUME
            else -> Kind.NONE
        }
    }

    /** How far a swipe across the whole width moves: the whole video when it's short, at most 2 minutes. */
    fun seekSpan(durationMs: Long): Long = durationMs.coerceIn(0, 120_000)

    fun seekTarget(startMs: Long, dx: Float, width: Int, durationMs: Long): Long {
        if (width <= 0 || durationMs <= 0) return startMs
        val delta = (dx / width * seekSpan(durationMs)).toLong()
        return (startMs + delta).coerceIn(0, max(0, durationMs - 250))
    }

    /** Brightness (0..1): a swipe up the whole height adds all of it. */
    fun level(start: Float, dy: Float, height: Int): Float =
        if (height <= 0) start else (start - dy / height).coerceIn(0.01f, 1f)

    /** Volume steps: a swipe up the whole height goes from silent to full. */
    fun volume(start: Int, max: Int, dy: Float, height: Int): Int =
        if (height <= 0 || max <= 0) start else (start - dy / height * max).roundToInt().coerceIn(0, max)
}

/** The ⚙ "Video decoding" choice, applied to the decoders Android offers for a video format. */
object DecoderOrder {
    const val AUTO = "auto"
    const val HARDWARE = "hardware"
    const val SOFTWARE = "software"

    /**
     * AUTO keeps Android's order (hardware first); HARDWARE leaves out software decoders (unless
     * there's nothing else); SOFTWARE puts software decoders first. Sound is left as it is.
     */
    fun <T> order(decoders: List<T>, mode: String, isVideo: Boolean, softwareOnly: (T) -> Boolean): List<T> {
        if (!isVideo) return decoders
        return when (mode) {
            HARDWARE -> decoders.filterNot(softwareOnly).ifEmpty { decoders }
            SOFTWARE -> decoders.sortedBy { if (softwareOnly(it)) 0 else 1 }
            else -> decoders
        }
    }
}
