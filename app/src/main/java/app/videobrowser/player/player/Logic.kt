package app.videobrowser.player.player

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Plain-math pieces of the player, kept apart so they can be tested on a computer. */

data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

object TileMath {
    /** The most videos at once. How many really play depends on the phone's video decoders. */
    const val MAX_TILES = 12

    /**
     * Where each video goes, the way Video Browser lays them out:
     * 1 = whole screen; 2 = split at the divider (rows upright, side by side when wide);
     * 3 = rows upright, three across when wide; 4 = rows upright (or 2×2 if chosen), 2×2 when wide;
     * 5–12 = the grid that gives each (16:9) picture the most room, a short last row centred.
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
            4 -> if (wide || gridUpright) grid2x2(w, h, gap) else rows(4, w, h, gap)
            else -> grid(n, w, h, gap)
        }
    }

    /** An upright picture (a phone held up): narrower than this, two can share a place side by side. */
    const val TALL_ASPECT = 0.8f

    /** Two upright videos pair up unless that shows less than this share of the picture the usual grid shows. */
    const val PAIR_MIN_SHARE = 0.85

    /**
     * 📱📱 Which videos share a place: each upright one ([aspects] below [TALL_ASPECT]) joins the
     * first upright one still on its own; the rest have a place each. In screen order of first member.
     */
    fun pairs(aspects: List<Float>): List<List<Int>> {
        val out = ArrayList<MutableList<Int>>()
        var open: MutableList<Int>? = null
        aspects.forEachIndexed { i, a ->
            if (a > 0f && a < TALL_ASPECT) {
                val o = open
                if (o != null) { o += i; open = null } else out += mutableListOf(i).also { open = it }
            } else out += mutableListOf(i)
        }
        return out
    }

    /** How much of [b] a picture of [aspect] (width / height) fills, fitted inside. */
    fun shownArea(b: Box, aspect: Float): Double {
        if (b.width <= 0 || b.height <= 0 || aspect <= 0f) return 0.0
        val pw = min(b.width.toDouble(), b.height * aspect.toDouble())
        return pw * (pw / aspect)
    }

    /**
     * [layout], but two upright videos share one place side by side (no two tall black boxes),
     * unless that shows much less picture in all ([PAIR_MIN_SHARE]). [aspects]: each video's shape as shown, 0 when not known yet.
     * Two videos keep their own split (and divider).
     */
    fun layoutPaired(aspects: List<Float>, w: Int, h: Int, split: Float, gap: Int, gridUpright: Boolean): List<Box> {
        val n = aspects.size
        val plain = layout(n, w, h, split, gap, gridUpright)
        if (n < 3) return plain
        val slots = pairs(aspects)
        if (slots.size == n) return plain
        val places = layout(slots.size, w, h, split, gap, gridUpright)
        val paired = arrayOfNulls<Box>(n)
        slots.forEachIndexed { s, members ->
            val b = places[s]
            if (members.size == 1) paired[members[0]] = b
            else {
                val mid = b.left + (b.width - gap) / 2
                paired[members[0]] = Box(b.left, b.top, mid, b.bottom)
                paired[members[1]] = Box(mid + gap, b.top, b.right, b.bottom)
            }
        }
        val shape = { i: Int -> aspects[i].takeIf { it > 0f } ?: (16f / 9f) }
        val pairedArea = (0 until n).sumOf { shownArea(paired[it]!!, shape(it)) }
        val plainArea = (0 until n).sumOf { shownArea(plain[it], shape(it)) }
        // Pairing is wanted (no tall black boxes), even at a little less picture in all; not at much less.
        return if (pairedArea >= plainArea * PAIR_MIN_SHARE) paired.map { it!! } else plain
    }

    /** Columns for [n] videos in [w]×[h]: the most room for a 16:9 picture in each; fewer empty cells on a tie. */
    fun columnsFor(n: Int, w: Int, h: Int, gap: Int): Int {
        var best = 1
        var bestArea = -1.0
        for (c in 1..n) {
            val r = (n + c - 1) / c
            val cw = (w - gap * (c - 1)).toDouble() / c
            val ch = (h - gap * (r - 1)).toDouble() / r
            if (cw <= 0 || ch <= 0) continue
            val pw = min(cw, ch * 16 / 9)
            val area = pw * pw * 9 / 16
            if (area > bestArea * 1.001) { best = c; bestArea = area }
        }
        return best
    }

    private fun grid(n: Int, w: Int, h: Int, gap: Int): List<Box> {
        val c = columnsFor(n, w, h, gap)
        val r = (n + c - 1) / c
        val cw = (w - gap * (c - 1)) / c.toFloat()
        val ch = (h - gap * (r - 1)) / r.toFloat()
        return (0 until n).map { i ->
            val row = i / c
            val col = i % c
            // The last row, when short, sits in the middle.
            val inRow = if (row == r - 1) n - c * (r - 1) else c
            val shift = (c - inRow) * (cw + gap) / 2
            val left = (shift + col * (cw + gap)).roundToInt()
            val top = (row * (ch + gap)).roundToInt()
            Box(left, top, (left + cw).roundToInt().coerceAtMost(w), (top + ch).roundToInt().coerceAtMost(h))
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

    /** How far the picture reaches past the tile on each side, across and up and down (0: it doesn't). */
    val slackX get() = max(0f, (cw * k - vw) / 2)
    val slackY get() = max(0f, (ch * k - vh) / 2)

    /** Part of the picture is out of sight past the tile's edges: zoomed in, filling the tile, or grown past it. */
    val cutOff get() = slackX >= MIN_SLACK || slackY >= MIN_SLACK

    /**
     * Does a one-finger drag that sets off this way (dx, dy) move the picture? Zoomed in, any way.
     * Not zoomed in, along a way the picture is cut off, to bring the rest of it into view; other
     * drags keep their swipes (sideways to seek, up and down for brightness and volume).
     */
    fun drags(dx: Float, dy: Float): Boolean = when {
        k > 1.01f -> true
        abs(dx) > abs(dy) -> slackX >= MIN_SLACK
        else -> slackY >= MIN_SLACK
    }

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
        /** Pixels past the tile's edge that count as cut off (less is just rounding). */
        const val MIN_SLACK = 2f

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
/** ▦ Small rules of the clip wall. */
object WallMath {
    /** A sideways swipe on a wall tile moves it on once it's gone a quarter of the tile's width. */
    fun skips(dx: Float, width: Int): Boolean = width > 0 && kotlin.math.abs(dx) >= width * 0.25f
    /** 👉 What a sideways swipe does: 1 to the next clip (to the left), -1 to the one before (to the right), 0 too short. */
    fun step(dx: Float, width: Int): Int = if (!skips(dx, width)) 0 else if (dx < 0) 1 else -1

    /** How many tiles a wall starts with: what this playlist had last ([remembered], 0 if none), else [usual]; never more than the clips. */
    fun startTiles(remembered: Int, usual: Int, clips: Int, max: Int): Int =
        minOf((if (remembered > 0) remembered else usual).coerceIn(1, max), clips)
}

class WallQueue<T>(items: List<T>, private val videoOf: (T) -> String, private val shuffle: Boolean = true, private val random: java.util.Random = java.util.Random()) {
    private var all = items.toList()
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

    /** ▤ One was picked by hand: this round goes on after it. */
    fun goOnAfter(picked: (T) -> Boolean) {
        val at = list.indexOfFirst(picked)
        if (at >= 0) i = at + 1
    }

    /** 🗑 Videos deleted while the wall plays: their clips go from this round and every one after. */
    fun drop(videos: Set<String>) = dropWhere { videoOf(it) in videos }

    /** ✕ Clips taken off the wall while it plays: gone from this round and every one after. */
    fun dropWhere(gone: (T) -> Boolean) {
        all = all.filterNot(gone)
        i -= list.take(i).count(gone)
        list.removeAll { gone(it) }
        i = i.coerceIn(0, list.size)
    }

    /** ↩ Clips put back on the wall: they come in this round still. */
    fun add(items: List<T>) {
        val new = items.filter { it !in all }
        all = all + new
        for (item in new) list.add(if (shuffle) i + random.nextInt(list.size - i + 1) else list.size, item)
    }

    /** ✏ A video renamed while the wall plays: its clips, in this round and every later one, as [change] makes them. */
    fun replace(change: (T) -> T) {
        all = all.map(change)
        for (k in list.indices) list[k] = change(list[k])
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

    /** ✏ Start and end times as typed: the two in ms, or what's wrong with them. */
    sealed class Times {
        data class Ok(val start: Long, val end: Long) : Times()
        data class Wrong(val why: String) : Times()
    }

    /** Reads typed start and end times for a clip of a video [durationMs] long (0: not known). */
    fun readTimes(startText: String, endText: String, durationMs: Long): Times {
        val start = app.videobrowser.player.util.Format.parseTime(startText)
            ?: return Times.Wrong("The start isn't a time like 2:48.8")
        val end = app.videobrowser.player.util.Format.parseTime(endText)
            ?: return Times.Wrong("The end isn't a time like 2:53.8")
        if (durationMs > 0 && start >= durationMs) return Times.Wrong("The video is only ${app.videobrowser.player.util.Format.precise(durationMs)} long")
        // Past the end of the video: to its end (then checked like any other end).
        val e = if (durationMs > 0) minOf(end, durationMs) else end
        if (e <= start) return Times.Wrong("The end must come after the start")
        if (e - start < MIN_CLIP_MS) return Times.Wrong("A clip must be at least 0.2 s long")
        return Times.Ok(start, e)
    }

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

/**
 * 🎬 The math of edits. An edit plays its parts one after another as one video: its timeline is
 * the parts' playing times (a part at 2× takes half as long), and the player's position within a
 * part is in the video's own time from the part's start.
 */
object EditPlan {
    /**
     * ✨ A highlight reel's parts: from [before] ms before each of [marks] to [after] ms after it,
     * within the video ([durationMs], 0 if not known), in time order; moments that overlap or touch
     * are joined into one part.
     */
    fun highlights(marks: List<Long>, durationMs: Long, before: Long, after: Long): List<Pair<Long, Long>> {
        val out = ArrayList<LongArray>()
        for (m in marks.sorted()) {
            val s = maxOf(0L, m - before)
            val e = (m + after).let { if (durationMs > 0) minOf(it, durationMs) else it }
            if (e - s < MIN_PART_MS) continue
            val last = out.lastOrNull()
            if (last != null && s <= last[1]) last[1] = maxOf(last[1], e) else out += longArrayOf(s, e)
        }
        return out.map { it[0] to it[1] }
    }

    /** Shortest part worth keeping (as for clips). */
    const val MIN_PART_MS = ClipPlan.MIN_CLIP_MS

    /** Speeds a part can play at. */
    val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)

    private fun speedOf(p: EditPart) = p.speed.coerceIn(0.1f, 16f)

    /** How long a part plays, at its speed. */
    fun playMs(p: EditPart): Long = (p.length.coerceAtLeast(0) / speedOf(p)).roundToLong()

    /** How long the whole edit plays. */
    fun totalMs(parts: List<EditPart>): Long = parts.sumOf { playMs(it) }

    /** 🌗 Fades to choose from between parts: none, quick, gentle. */
    val fades = listOf(0L to "No fade (a straight cut)", 400L to "Quick fade", 1_000L to "Gentle fade")

    /** 🔀 Between parts: through black ([fades]), or blended one into the next (true), with its length. */
    val betweenParts = listOf(
        Triple(0L, false, "No fade (a straight cut)"), Triple(400L, false, "Quick fade through black"), Triple(1_000L, false, "Gentle fade through black"),
        Triple(500L, true, "🔀 Quick blend, one into the next (in the saved video; a fade here)"),
        Triple(1_000L, true, "🔀 Gentle blend, one into the next (in the saved video; a fade here)"),
    )

    /**
     * 🔀 Blended parts overlap by [blendMs] (at most half of either part next to it): when each
     * starts in the saved video, in ms, from their [lengths] as they play.
     */
    fun blendStarts(lengths: List<Long>, blendMs: Long): List<Long> {
        val out = ArrayList<Long>(lengths.size)
        var at = 0L
        lengths.forEachIndexed { i, len ->
            if (i > 0) at -= blendOf(lengths, i, blendMs)
            out += at
            at += len
        }
        return out
    }

    /** 🔀 How long parts [i] − 1 and [i] overlap: [blendMs], but at most half of either. */
    fun blendOf(lengths: List<Long>, i: Int, blendMs: Long): Long =
        if (i <= 0 || i >= lengths.size) 0L else minOf(blendMs, lengths[i - 1] / 2, lengths[i] / 2).coerceAtLeast(0)

    /** 🔀 How much of part [i] shows (and is heard), 0–1, at [atMs] into it: rising over its overlap with the one before, falling over the one after. */
    fun blendWeight(lengths: List<Long>, i: Int, atMs: Long, blendMs: Long): Float {
        val len = lengths[i]
        val inMs = blendOf(lengths, i, blendMs)
        val outMs = blendOf(lengths, i + 1, blendMs)
        val rise = if (inMs > 0) atMs.toFloat() / inMs else 1f
        val fall = if (outMs > 0) (len - atMs).toFloat() / outMs else 1f
        return minOf(rise, fall).coerceIn(0f, 1f)
    }

    /** 🔀 How long the saved video of blended parts is. */
    fun blendTotal(lengths: List<Long>, blendMs: Long): Long =
        if (lengths.isEmpty()) 0L else blendStarts(lengths, blendMs).last() + lengths.last()
    const val MAX_FADE_MS = 2_000L

    /**
     * 🌗 How bright (and loud) part [i] of [count] is at [atMs] into it ([lengthMs] long, as it
     * plays), 0–1, with [fadeMs] fades between parts: half of each fade at the end of the part
     * before, half at the start of the next; never at the very start or end. A short part's fades
     * take at most half of it each.
     */
    fun fadeLevel(i: Int, count: Int, atMs: Long, lengthMs: Long, fadeMs: Long): Float {
        if (fadeMs <= 0 || count < 2 || lengthMs <= 0) return 1f
        val half = minOf(fadeMs / 2, lengthMs / 2).coerceAtLeast(1)
        val inLevel = if (i > 0) atMs.toFloat() / half else 1f
        val outLevel = if (i < count - 1) (lengthMs - atMs).toFloat() / half else 1f
        return minOf(inLevel, outLevel).coerceIn(0f, 1f)
    }

    /** When part [i] starts, in the edit's time. */
    fun startOf(parts: List<EditPart>, i: Int): Long = parts.take(i.coerceAtLeast(0)).sumOf { playMs(it) }

    /** The edit's time at [offsetMs] (the player's position, in the video's time) into part [i]. */
    fun timeAt(parts: List<EditPart>, i: Int, offsetMs: Long): Long {
        if (parts.isEmpty()) return 0
        val k = i.coerceIn(0, parts.lastIndex)
        val p = parts[k]
        return startOf(parts, k) + (offsetMs.coerceIn(0, p.length.coerceAtLeast(0)) / speedOf(p)).roundToLong()
    }

    /** Where time [t] of the edit falls: the part, and how far into it in the video's time (for the player). */
    fun locate(parts: List<EditPart>, t: Long): Pair<Int, Long> {
        if (parts.isEmpty()) return 0 to 0L
        var rest = t.coerceAtLeast(0)
        for ((i, p) in parts.withIndex()) {
            val d = playMs(p)
            if (rest < d) return i to (rest * speedOf(p)).roundToLong().coerceIn(0, p.length)
            rest -= d
        }
        return parts.lastIndex to parts.last().length.coerceAtLeast(0)
    }

    /** Starts playback up to two seconds before a join, within the preceding part and at its playback speed. */
    fun leadIntoPart(parts: List<EditPart>, index: Int): Mark? {
        if (index !in 1..parts.lastIndex) return null
        val previous = parts[index - 1]
        val leadMs = (2_000L * speedOf(previous)).roundToLong()
        return Mark(index - 1, (previous.end - leadMs).coerceAtLeast(previous.start))
    }

    /** A point in an edit: part [index], at [at] in that part's video (the video's own time). */
    data class Mark(val index: Int, val at: Long) : Comparable<Mark> {
        override fun compareTo(other: Mark): Int = compareValuesBy(this, other, { it.index }, { it.at })
    }

    /** [m] moved into its part (and the part into the edit). */
    fun clamp(parts: List<EditPart>, m: Mark): Mark {
        val i = m.index.coerceIn(0, parts.lastIndex)
        return Mark(i, m.at.coerceIn(parts[i].start, parts[i].end))
    }

    /**
     * Cuts out everything between [a] and [b] (either order). Within one part it splits the part
     * in two; across parts it ends the first part at the cut, drops the parts between and starts
     * the last one after it. Pieces left shorter than [MIN_PART_MS] go too. Returns the new parts
     * and the index of the part that comes next after the cut (the size when nothing does).
     */
    fun cut(parts: List<EditPart>, a: Mark, b: Mark): Pair<List<EditPart>, Int> {
        if (parts.isEmpty()) return parts to 0
        val x = clamp(parts, minOf(a, b))
        val y = clamp(parts, maxOf(a, b))
        val out = ArrayList<EditPart>(parts.size + 1)
        for (i in 0 until x.index) out += parts[i]
        val before = parts[x.index].copy(end = x.at)
        if (before.length >= MIN_PART_MS) out += before
        val next = out.size
        val after = parts[y.index].copy(start = y.at)
        if (after.length >= MIN_PART_MS) out += after
        for (i in y.index + 1 until parts.size) out += parts[i]
        return out to next
    }

    /**
     * ▣ Keeps only what lies between [a] and [b] (either order): the rest of the edit goes. Pieces
     * shorter than [MIN_PART_MS] go too; empty if nothing is left.
     */
    fun keep(parts: List<EditPart>, a: Mark, b: Mark): List<EditPart> {
        if (parts.isEmpty()) return parts
        val x = clamp(parts, minOf(a, b))
        val y = clamp(parts, maxOf(a, b))
        val out = ArrayList<EditPart>()
        for (i in x.index..y.index) {
            val p = parts[i]
            val q = p.copy(start = if (i == x.index) x.at else p.start, end = if (i == y.index) y.at else p.end)
            if (q.length >= MIN_PART_MS) out += q
        }
        return out
    }

    /** Part [i] starts at [at] instead (what came before it in that part is cut); null if too little would be left. */
    fun startAt(parts: List<EditPart>, i: Int, at: Long): List<EditPart>? {
        val p = parts.getOrNull(i) ?: return null
        val s = at.coerceIn(p.start, p.end)
        if (p.end - s < MIN_PART_MS) return null
        return parts.toMutableList().also { it[i] = p.copy(start = s) }
    }

    /** Part [i] ends at [at] instead (what came after it in that part is cut); null if too little would be left. */
    fun endAt(parts: List<EditPart>, i: Int, at: Long): List<EditPart>? {
        val p = parts.getOrNull(i) ?: return null
        val e = at.coerceIn(p.start, p.end)
        if (e - p.start < MIN_PART_MS) return null
        return parts.toMutableList().also { it[i] = p.copy(end = e) }
    }

    /** Part [i] moved [by] places (−1 = earlier); unchanged at the ends. */
    fun move(parts: List<EditPart>, i: Int, by: Int): List<EditPart> {
        val j = i + by
        if (i !in parts.indices || j !in parts.indices) return parts
        return parts.toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }
    }

    /**
     * Parts for what a clips loop plays ([ClipPlan.segments]): each clip with its framing, and a
     * video without clips whole (left out when its length isn't known).
     */
    fun fromSegments(segments: List<Segment>, lengthOf: (VideoRef) -> Long): List<EditPart> =
        segments.mapNotNull { s ->
            val c = s.clip
            if (c != null) EditPart(s.video, c.start, maxOf(c.end, c.start + MIN_PART_MS), zoom = c.zoom)
            else lengthOf(s.video).takeIf { it >= MIN_PART_MS }?.let { EditPart(s.video, 0, it) }
        }

    /** "Beach Day (edit)", or "Beach Day (edit 2)" when that name is taken ([kind]: "clips" for clips saved as a video). */
    fun defaultName(video: VideoRef, taken: Collection<String>, kind: String = "edit"): String =
        uniqueName(video.name.substringBeforeLast('.').ifBlank { video.name }, taken, kind)

    /** [base] itself when no edit has that name yet, else [uniqueName]. */
    fun freeName(base: String, taken: Collection<String>, kind: String): String =
        if (taken.none { it.equals(base, ignoreCase = true) }) base else uniqueName(base, taken, kind)

    fun uniqueName(base: String, taken: Collection<String>, kind: String): String {
        val names = taken.mapTo(HashSet()) { it.lowercase() }
        var n = 1
        while (true) {
            val name = if (n == 1) "$base ($kind)" else "$base ($kind $n)"
            if (name.lowercase() !in names) return name
            n++
        }
    }

    /**
     * ⬇ Clips one after another as an edit's parts: each clip that is on, once (however many times
     * it plays in a loop), with its framing, in the order given.
     */
    fun fromClips(clips: List<Pair<VideoRef, Clip>>): List<EditPart> =
        clips.filter { (_, c) -> c.on && c.end - c.start >= ClipPlan.MIN_CLIP_MS }
            .map { (v, c) -> EditPart(v, c.start, maxOf(c.end, c.start + MIN_PART_MS), zoom = c.zoom) }
}

/** ⬇ The plain parts of saving an edit as a video file. */
object ExportPlan {
    /**
     * The picture size of the file: the first part's ([w]×[h], as shown), made to fit within
     * 1920×1080 (or 1080×1920 upright) without growing, in even numbers as video encoders need.
     * Every part is fitted into this size.
     */
    fun outputSize(w: Int, h: Int, maxLong: Int = 1920, maxShort: Int = 1080): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return maxLong to maxShort
        val wide = w >= h
        val (limW, limH) = if (wide) maxLong to maxShort else maxShort to maxLong
        val k = minOf(1.0, limW.toDouble() / w, limH.toDouble() / h)
        fun even(v: Double) = (v.roundToInt() / 2 * 2).coerceAtLeast(2)
        return even(w * k) to even(h * k)
    }

    /**
     * A part's zoom as the stretch of the picture to keep, in the −1..1 coordinates Media3's Crop
     * takes: left, right, bottom, top (y up). [Zoom.x], [Zoom.y] are the picture point at the middle
     * of the view, as shares from the left and the top; the window never runs off the picture.
     */
    fun crop(z: Zoom): FloatArray {
        val s = z.s.coerceAtLeast(1f)
        val half = 1f / s
        val cx = (2f * z.x - 1f).coerceIn(-1f + half, 1f - half)
        val cy = (1f - 2f * z.y).coerceIn(-1f + half, 1f - half)
        return floatArrayOf(cx - half, cx + half, cy - half, cy + half)
    }

    /** A file name from the edit's name: without characters file systems reject, ending in .mp4. */
    fun fileName(name: String): String {
        val clean = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().trimStart('.')
        val base = fit(clean, 100, 220).ifBlank { "Edit" }
        return "$base.mp4"
    }

    /**
     * [name] cut to at most [chars] characters and [bytes] bytes, as disks count a file name (at most
     * 255 bytes, three or four for one character of Chinese, Japanese or emoji): between characters,
     * never inside one. Leave room for the extension, " (2)" and the like, and Android's own mark on a
     * file being written.
     */
    fun fit(name: String, chars: Int, bytes: Int): String {
        var i = 0
        var used = 0
        val out = StringBuilder()
        while (i < name.length) {
            val c = name.codePointAt(i)
            val n = Character.charCount(c)
            i += n
            // Half of a character stands for nothing, and no disk takes it.
            if (c in 0xD800..0xDFFF) continue
            used += if (c < 0x80) 1 else if (c < 0x800) 2 else if (c < 0x10000) 3 else 4
            if (out.length + n > chars || used > bytes) break
            out.appendCodePoint(c)
        }
        // Left over from an emoji made of several: a joiner with nothing after it.
        while (out.endsWith("\u200d")) out.setLength(out.length - 1)
        return out.toString()
    }

    /**
     * ⬇ How to save: the picture's size ([size]: the lines of the shorter side, 0 for as filmed, up
     * to 4K), how good it looks against how big the file is ([quality]), or a GIF (a short, silent,
     * looping picture). The default is [SOURCE]: the videos as they are, at their own size.
     */
    data class Options(val size: Int = 1080, val quality: Int = SOURCE, val gif: Boolean = false)

    const val SMALL = 0
    const val STANDARD = 1
    const val HIGH = 2
    /**
     * Same as the videos: copied as they are, without making the picture anew, where nothing in
     * the edit needs redrawing ([copyable]); otherwise made anew at their own size and quality.
     */
    const val SOURCE = 3
    val sizes = listOf(0 to "As filmed", 1080 to "1080p", 720 to "720p", 480 to "480p")
    val qualities = listOf(SOURCE to "Same as source", HIGH to "High", STANDARD to "Standard", SMALL to "Smaller file")

    /**
     * Whether [parts] can be copied as they are: nothing in them needs redrawing (no speed change,
     * zoom, forced shape, turn or mirror ([plain]), and no fades between parts).
     */
    fun copyable(parts: List<EditPart>, fadeMs: Long, plain: (VideoRef) -> Boolean): Boolean =
        parts.isNotEmpty() && (fadeMs <= 0 || parts.size == 1) &&
            parts.all { p -> p.speed == 1f && p.volume == 1f && p.zoom?.isZoomed != true && plain(p.video) }

    /** About how big a copy is: each part's share of its video's file (0 if their sizes aren't known). */
    fun copyBytes(parts: List<EditPart>): Long = parts.sumOf { p ->
        val v = p.video
        if (v.size > 0 && v.durationMs > 0) (v.size.toDouble() * (p.end - p.start).coerceAtLeast(0) / v.durationMs).toLong() else 0L
    }

    /**
     * Bits a second of picture for an edit made anew at its videos' own quality ([SOURCE] when it
     * can't be copied): the fullest of theirs (each file's size over its length, less its sound),
     * and never less than [HIGH] for [w]×[h], since a picture made anew needs a little more to look the same.
     */
    fun sourceBitrate(videos: List<VideoRef>, w: Int, h: Int): Int {
        val theirs = videos.filter { it.size > 0 && it.durationMs > 0 }
            .maxOfOrNull { it.size * 8_000.0 / it.durationMs - AUDIO_BITRATE } ?: 0.0
        return maxOf(theirs.roundToInt(), videoBitrate(w, h, HIGH)).coerceIn(400_000, 80_000_000)
    }

    /** 🧩 A grid of [n] videos (2–4) saved as one: columns and rows (2 side by side, 3 or 4 in two rows). */
    fun gridLayout(n: Int): Pair<Int, Int> = when {
        n <= 1 -> 1 to 1
        n == 2 -> 2 to 1
        else -> 2 to 2
    }

    /** Each video's place in a grid: 960×540, or 540×960 when every one is upright, so the whole is 1080p or smaller. */
    fun gridCell(allUpright: Boolean): Pair<Int, Int> = if (allUpright) 540 to 960 else 960 to 540

    /**
     * Where video [i] goes: the background point (−1..1 across, 1..−1 down, as Media3 measures)
     * its top left corner is put on, filling the grid row by row.
     */
    fun gridAnchor(i: Int, cols: Int, rows: Int): Pair<Float, Float> {
        val col = i % cols
        val row = i / cols
        return (-1f + 2f * col / cols) to (1f - 2f * row / rows)
    }

    /** How long a grid can be: from where each video is now ([starts]) to its end, the shortest of them, at most [wanted]. */
    fun gridLength(starts: List<Long>, durations: List<Long>, wanted: Long): Long =
        starts.indices.minOfOrNull { i -> (durations[i] - starts[i]).coerceAtLeast(0) }?.let { minOf(it, wanted) } ?: 0L

    /**
     * 🗜 The smaller sizes worth offering for a video of [w]×[h], [bytes] big and [durationMs] long:
     * each (lines of the shorter side, about how big at Standard), only below its own size and when
     * it saves a fifth or more.
     */
    fun shrinkChoices(w: Int, h: Int, bytes: Long, durationMs: Long): List<Pair<Int, Long>> {
        if (w <= 0 || h <= 0 || bytes <= 0 || durationMs <= 0) return emptyList()
        val short = minOf(w, h)
        return listOf(1080, 720).filter { it < short }.mapNotNull { size ->
            val o = Options(size, STANDARD)
            val (ow, oh) = outputSize(w, h, o)
            val est = estimateBytes(durationMs, ow, oh, o)
            (size to est).takeIf { est <= bytes * 4 / 5 }
        }
    }

    /** How far a copy's parts start before the starts chosen, said (blank when it's under a frame or two). */
    fun shiftSaid(ms: Long): String = if (ms < 50) "" else String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)

    /** A GIF is for short moments: at most this long. */
    const val MAX_GIF_MS = 15_000L
    const val AUDIO_BITRATE = 128_000

    /** The box the picture is fitted in (the longer side, the shorter side) for [size]. */
    fun limits(size: Int): Pair<Int, Int> = when (size) {
        0, 2160 -> 3840 to 2160
        // 🖥 Asked for from VB Desk only (JobOptions): the phone's own screen offers [sizes].
        1440 -> 2560 to 1440
        720 -> 1280 to 720
        480 -> 854 to 480
        else -> 1920 to 1080
    }

    /** The file's picture size for these options, from the first part's [w]×[h] as shown. */
    fun outputSize(w: Int, h: Int, o: Options): Pair<Int, Int> =
        if (o.gif) gifSize(w, h, o.quality) else limits(if (o.quality == SOURCE) 0 else o.size).let { (l, s) -> outputSize(w, h, l, s) }

    /** Bits a second of picture for [w]×[h] at [quality] (as if 30 frames a second). */
    fun videoBitrate(w: Int, h: Int, quality: Int): Int {
        val perPixel = when (quality) { HIGH, SOURCE -> 0.15; SMALL -> 0.04; else -> 0.08 }
        return (w.toDouble() * h * 30 * perPixel).roundToInt().coerceIn(400_000, 60_000_000)
    }

    /** A GIF's size: its longer side 480, 360 or 240 (never bigger than the video). */
    fun gifSize(w: Int, h: Int, quality: Int): Pair<Int, Int> {
        val long = when (quality) { HIGH -> 480; SMALL -> 240; else -> 360 }
        return outputSize(w, h, long, long)
    }

    /** Hundredths of a second each GIF picture shows: about 14, 10 or 8 a second. */
    fun gifDelayCs(quality: Int): Int = when (quality) { HIGH -> 7; SMALL -> 12; else -> 10 }

    fun gifFrames(totalMs: Long, quality: Int): Int {
        val step = gifDelayCs(quality) * 10L
        return ((totalMs + step - 1) / step).toInt().coerceAtLeast(1)
    }

    /** About how big the file will be, in bytes. */
    fun estimateBytes(totalMs: Long, w: Int, h: Int, o: Options): Long =
        if (o.gif) gifFrames(totalMs, o.quality).toLong() * (w.toLong() * h / 2 + 800)
        else (videoBitrate(w, h, o.quality).toLong() + AUDIO_BITRATE) * totalMs / 8000

    /** [fileName], or "name (2).mp4", "name (3).mp4"… when [taken]. */
    fun unique(fileName: String, taken: (String) -> Boolean): String {
        if (!taken(fileName)) return fileName
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "mp4")
        var n = 2
        while (taken("$base ($n).$ext")) n++
        return "$base ($n).$ext"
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

/** 🖼 A video's [Look] in numbers: the picture's shape on screen and its size. */
object LookMath {
    /** The shapes to choose from, with their names. */
    val shapes = listOf(
        "" to "As filmed", "16:9" to "16:9 (wide)", "4:3" to "4:3", "21:9" to "21:9 (cinema)",
        "1:1" to "1:1 (square)", "stretch" to "Stretch to fill the tile",
    )

    private fun forced(shape: String): Float? = when (shape) {
        "16:9" -> 16f / 9f
        "4:3" -> 4f / 3f
        "21:9" -> 21f / 9f
        "1:1" -> 1f
        else -> null
    }

    /** The picture's shape on screen (width / height), or null to stretch it over the whole tile. */
    fun aspect(videoAspect: Float, look: Look): Float? {
        if (look.shape == "stretch") return null
        val a = forced(look.shape) ?: videoAspect
        return if (look.sideways) 1f / a else a
    }

    /** A [w]×[h] picture as shown: in its forced shape (same height), turned. */
    fun shownSize(w: Int, h: Int, look: Look): Pair<Int, Int> {
        val a = forced(look.shape)
        val sw = if (a != null && h > 0) (h * a).roundToInt() else w
        return if (look.sideways) h to sw else sw to h
    }

    fun nextTurn(turn: Int): Int = ((turn / 90 + 1) % 4) * 90
}

/** 🔊 Volume boost: louder than the phone's top volume. */
object BoostMath {
    val choices = intArrayOf(100, 125, 150, 175, 200)
    const val STEP = 25
    const val MAX = 200

    /** The loudness gain for a boost, in millibels: 200 % (twice the sound wave) is +6 dB. */
    fun gainMb(percent: Int): Int = (2000 * kotlin.math.log10(percent.coerceIn(100, MAX) / 100.0)).roundToInt()

    /**
     * Swiping the volume, as one scale: from silent through the phone's top volume and (when
     * [boostAllowed]) on into the boost, a step of 25 % for each volume step. Returns the phone's
     * volume and the boost.
     */
    fun swipe(startVolume: Int, startBoost: Int, max: Int, dy: Float, height: Int, boostAllowed: Boolean): Pair<Int, Int> {
        if (height <= 0 || max <= 0) return startVolume to startBoost
        val steps = if (boostAllowed) (MAX - 100) / STEP else 0
        val start = startVolume + if (startVolume >= max && boostAllowed) (startBoost.coerceIn(100, MAX) - 100) / STEP else 0
        val v = (start - dy / height * max).roundToInt().coerceIn(0, max + steps)
        return if (v <= max) v to (if (boostAllowed) 100 else startBoost) else max to 100 + (v - max) * STEP
    }
}

/** 📷 Saving a frame: what to keep of it when zoomed in. */
object FrameMath {
    /** The part of a [w]×[h] frame a zoom shows (left, top, right, bottom), kept on the frame. */
    fun crop(w: Int, h: Int, s: Float, x: Float, y: Float): IntArray {
        val k = s.coerceAtLeast(1f)
        val cw = (w / k).roundToInt().coerceIn(1, w)
        val ch = (h / k).roundToInt().coerceIn(1, h)
        val left = (x * w - cw / 2f).roundToInt().coerceIn(0, w - cw)
        val top = (y * h - ch / 2f).roundToInt().coerceIn(0, h - ch)
        return intArrayOf(left, top, left + cw, top + ch)
    }

    /** "Beach Day 1-23.jpg": the video's name and the time in it. */
    fun fileName(video: String, timeMs: Long): String {
        val base = video.substringBeforeLast('.').ifBlank { video }.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().take(80).ifBlank { "Frame" }
        val s = timeMs.coerceAtLeast(0) / 1000
        val time = if (s >= 3600) String.format(java.util.Locale.US, "%d-%02d-%02d", s / 3600, s / 60 % 60, s % 60)
            else String.format(java.util.Locale.US, "%d-%02d", s / 60, s % 60)
        return "$base $time.jpg"
    }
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

/** 👆 The things done on a video with fingers, as the gesture practice names them. */
enum class Gesture { PAUSE, PLAY, SKIP_AHEAD, SKIP_BACK, SEEK, VOLUME, BRIGHTNESS, HOLD, ZOOM, PAN, WHOLE }

/** 👆 Gesture practice: what it asks for, in order. Gestures turned off in ⚙ Settings are left out. */
object PracticePlan {
    class Step(val gesture: Gesture, val text: String)

    fun steps(
        skipBackSecs: Int, skipFwdSecs: Int, swipeSeek: Boolean, swipeVolume: Boolean, swipeBrightness: Boolean,
        holdSpeed: Float, middleDoubleTapZooms: Boolean,
    ): List<Step> = buildList {
        add(Step(Gesture.PAUSE, "Tap the video to pause it."))
        add(Step(Gesture.PLAY, "Tap it again to play."))
        if (skipFwdSecs > 0) add(Step(Gesture.SKIP_AHEAD, "Double-tap the right side to jump ahead $skipFwdSecs seconds."))
        if (skipBackSecs > 0) add(Step(Gesture.SKIP_BACK, "Double-tap the left side to jump back $skipBackSecs seconds."))
        if (swipeSeek) add(Step(Gesture.SEEK, "Swipe sideways across the video to move back or ahead."))
        if (swipeVolume) add(Step(Gesture.VOLUME, "Swipe up or down on the right half to change the volume."))
        if (swipeBrightness) add(Step(Gesture.BRIGHTNESS, "Swipe up or down on the left half to change the brightness."))
        if (holdSpeed > 0f) add(Step(Gesture.HOLD, "Touch and hold the video to play fast. Let go to stop."))
        add(Step(Gesture.ZOOM, "Pinch out with two fingers to zoom in."))
        add(Step(Gesture.PAN, "Drag with one finger to move the zoomed picture."))
        add(Step(Gesture.WHOLE, if (middleDoubleTapZooms) "Double-tap the middle to see the whole picture again." else "Tap the zoom number at the top to see the whole picture again."))
    }
}

/** 🎞 The clip tools' strip of pictures: where a time is on it, and the other way round. */
object TrimMath {
    /** The shortest clip the handles allow. */
    const val MIN_MS = 200L

    /** The time at [x] on a strip from [left] to [right] showing [start]–[end] (clamped to it). */
    fun msAt(x: Float, left: Float, right: Float, start: Long, end: Long): Long {
        if (right <= left || end <= start) return start
        val f = ((x - left) / (right - left)).coerceIn(0f, 1f)
        return start + ((end - start) * f).toLong()
    }

    /**
     * A handle held past either end of a close-up strip: the time keeps going the same way (to
     * [min]..[max]), so a clip can be made longer than the strip shows.
     */
    fun msAtOpen(x: Float, left: Float, right: Float, start: Long, end: Long, min: Long, max: Long): Long {
        if (right <= left || end <= start) return start
        val f = (x - left) / (right - left)
        return (start + ((end - start) * f).toLong()).coerceIn(min, maxOf(min, max))
    }

    /** Where [ms] is on the strip (it may be off either end when zoomed in). */
    fun xAt(ms: Long, left: Float, right: Float, start: Long, end: Long): Float {
        if (end <= start) return left
        return left + (right - left) * ((ms - start).toFloat() / (end - start))
    }

    /** A dragged to [ms]: kept before B (when set) and inside the video. */
    fun clampA(ms: Long, b: Long, duration: Long): Long {
        val hi = if (b >= 0) b - MIN_MS else duration
        return ms.coerceAtMost(hi).coerceAtLeast(0)
    }

    /** B dragged to [ms]: kept after A (when set) and inside the video. */
    fun clampB(ms: Long, a: Long, duration: Long): Long {
        val lo = if (a >= 0) a + MIN_MS else 0
        return ms.coerceAtLeast(lo).coerceAtMost(maxOf(lo, duration))
    }

    /**
     * 🔍 Zoomed in: the clip with some room either side (or, with no clip yet, 30 s around [at]),
     * at least 4 s, inside the video.
     */
    fun zoomWindow(a: Long, b: Long, at: Long, duration: Long): LongRange {
        if (duration <= 0) return 0L..0L
        val (s, e) = when {
            a >= 0 && b > a -> { val pad = maxOf((b - a) / 2, 2_000L); (a - pad) to (b + pad) }
            a >= 0 -> (a - 5_000) to (a + 25_000)
            else -> (at - 15_000) to (at + 15_000)
        }
        var lo = s.coerceAtLeast(0)
        var hi = e.coerceAtMost(duration)
        if (hi - lo < 4_000) { lo = (lo - 2_000).coerceAtLeast(0); hi = (lo + 4_000).coerceAtMost(duration) }
        return lo..hi
    }

    /** Which handle a touch at [x] takes: 'A', 'B', or null (the strip itself). The nearer one wins. */
    fun handleAt(x: Float, xa: Float?, xb: Float?, reach: Float): Char? {
        val da = xa?.let { kotlin.math.abs(x - it) }?.takeIf { it <= reach }
        val db = xb?.let { kotlin.math.abs(x - it) }?.takeIf { it <= reach }
        return when {
            da == null && db == null -> null
            db == null -> 'A'
            da == null -> 'B'
            else -> if (da < db || (da == db && x < (xa!! + xb!!) / 2)) 'A' else 'B'
        }
    }
}


/**
 * 🧠 How much a video may keep read ahead when several play: one share of a budget for all of
 * them (a part of the memory Android gives VB Player), so twelve videos (or two big 4K ones) can't
 * run it out. Each always keeps a few seconds, so it never stops for want of them.
 */
object BufferMath {
    /** The part of the app's memory all the videos' read-ahead may use together. */
    const val SHARE = 0.4
    /** At least this much each, whatever the number. */
    const val MIN_BYTES = 6L * 1024 * 1024
    /** Kept read ahead even past the share (up to twice it), so it plays on smoothly. */
    const val KEEP_US = 3_000_000L
    /** All the videos' read-ahead together never passes this part of the app's memory, whatever else. */
    const val CEILING = 0.5

    fun perPlayer(maxMemory: Long, players: Int): Long =
        maxOf(MIN_BYTES, (maxMemory * SHARE).toLong() / players.coerceAtLeast(1))

    fun ceiling(maxMemory: Long): Long = (maxMemory * CEILING).toLong()

    /** [bufferedUs] of video read ahead, in playing time at [speed] (2× plays it in half the time). */
    fun playoutUs(bufferedUs: Long, speed: Float): Long = if (speed > 0f) (bufferedUs / speed).toLong() else bufferedUs

    /**
     * May a video with [allocated] bytes and [bufferedUs] (playing time) read ahead load more, with
     * [total] held by all the videos together? Within its [share], yes. Past it, only to keep a few
     * seconds ready, and never past twice its share. And never once all of them hold the [ceiling]:
     * a video whose decoder can't keep up (big files, several at once) piles up what it has read
     * while the sound plays on, so "a few seconds ahead" alone would let it read until memory ran out.
     */
    fun mayLoad(allocated: Long, bufferedUs: Long, share: Long, total: Long, ceiling: Long): Boolean = when {
        total >= ceiling -> false
        allocated < share -> true
        else -> bufferedUs < KEEP_US && allocated < 2 * share
    }

    /**
     * Should a video Media3 isn't yet starting (it waits for more read ahead) start anyway? Yes when
     * our own limits ([mayLoad] says no) stop it reading more while it has something to play: what
     * it holds is all it can get until some is played, so waiting would wait for ever.
     */
    fun startAnyway(bufferedUs: Long, canLoad: Boolean): Boolean = bufferedUs > 0 && !canLoad
}


/**
 * 🧩 The timeline builder: saved clips one after another, in any order, each played as many times
 * as wanted. A timeline is kept as an ordinary edit whose parts repeat (so it plays, is edited and
 * is saved as a video like any edit); here those repeats are shown as blocks: a clip and how many
 * times in a row it plays.
 */
object TimelineMath {
    const val MAX_REPEAT = 99

    data class Block(val part: EditPart, val repeat: Int)

    /** The same clip (video, stretch, speed and framing), whatever else its video details say. */
    fun same(a: EditPart, b: EditPart) =
        a.video.key == b.video.key && a.start == b.start && a.end == b.end && a.speed == b.speed && a.zoom == b.zoom &&
            a.volume == b.volume && a.clipCaptions == b.clipCaptions

    /** An edit's parts as blocks: the same clip in a row is one block. */
    fun blocks(parts: List<EditPart>): List<Block> {
        val out = ArrayList<Block>()
        for (p in parts) {
            val last = out.lastOrNull()
            if (last != null && same(last.part, p) && last.repeat < MAX_REPEAT) out[out.size - 1] = last.copy(repeat = last.repeat + 1)
            else out += Block(p, 1)
        }
        return out
    }

    /** The edit's parts: each block's clip, as many times as it repeats. */
    fun parts(blocks: List<Block>): List<EditPart> = blocks.flatMap { b -> List(b.repeat.coerceIn(1, MAX_REPEAT)) { b.part } }

    /** Blocks as they'd be kept (the same clip side by side becomes one block, its repeats added up). */
    fun tidy(blocks: List<Block>): List<Block> = blocks(parts(blocks))

    fun add(blocks: List<Block>, part: EditPart, times: Int = 1): List<Block> = tidy(blocks + Block(part, times.coerceIn(1, MAX_REPEAT)))

    fun setRepeat(blocks: List<Block>, i: Int, times: Int): List<Block> =
        if (i !in blocks.indices) blocks else blocks.toMutableList().also { it[i] = it[i].copy(repeat = times.coerceIn(1, MAX_REPEAT)) }

    fun remove(blocks: List<Block>, i: Int): List<Block> = if (i !in blocks.indices) blocks else tidy(blocks.filterIndexed { k, _ -> k != i })

    /**
     * ✂ Block [i]'s clip made to run from [start] to [end] of its video (every play of it), at
     * least [EditPlan.MIN_PART_MS] long and inside the video ([durationMs], if known).
     */
    fun trim(blocks: List<Block>, i: Int, start: Long, end: Long, durationMs: Long = 0): List<Block> {
        if (i !in blocks.indices) return blocks
        val p = trimmed(blocks[i].part, start, end, durationMs)
        return tidy(blocks.toMutableList().also { it[i] = it[i].copy(part = p) })
    }

    /** ✂ [p] made to run from [start] to [end] as [trim] does it (before it may join the block next to it). */
    fun trimmed(p: EditPart, start: Long, end: Long, durationMs: Long = 0): EditPart {
        var s = minOf(start, end).coerceAtLeast(0)
        var e = maxOf(start, end, s + EditPlan.MIN_PART_MS)
        if (durationMs > 0 && e > durationMs) { e = durationMs; s = s.coerceAtMost((e - EditPlan.MIN_PART_MS).coerceAtLeast(0)) }
        return p.copy(start = s, end = e)
    }

    /** Moves a block (while dragging, without joining neighbours: [tidy] once it's let go). */
    fun move(blocks: List<Block>, from: Int, to: Int): List<Block> {
        if (from !in blocks.indices || to !in blocks.indices || from == to) return blocks
        val m = blocks.toMutableList()
        m.add(to, m.removeAt(from))
        return m
    }

    /** How long it plays, in all (each part at its speed). */
    fun length(blocks: List<Block>): Long = blocks.sumOf { b -> (b.part.length / b.part.speed).toLong() * b.repeat }

    /** "Timeline 1", "Timeline 2"…: the first not taken. */
    fun newName(taken: Collection<String>): String {
        val names = taken.mapTo(HashSet()) { it.lowercase() }
        var n = 1
        while ("timeline $n" in names) n++
        return "Timeline $n"
    }
}


/** 🎯 Precise scrubbing: slower dragging off the seek bar, and stepping a frame at a time. */
object ScrubMath {
    /** How much a drag moves the time with the finger [aboveDp] above the seek bar: all of it on the bar, less higher up. */
    fun fineness(aboveDp: Float): Float = when {
        aboveDp < 40f -> 1f
        aboveDp < 100f -> 0.5f
        aboveDp < 160f -> 0.25f
        else -> 0.1f
    }

    /** What the preview says at that fineness. */
    fun label(fineness: Float): String = when {
        fineness >= 1f -> ""
        fineness >= 0.5f -> "Half-speed scrubbing"
        fineness >= 0.25f -> "Quarter-speed scrubbing"
        else -> "Fine scrubbing"
    }

    /** One frame at [fps] (30 when the video doesn't say). */
    fun frameMs(fps: Float): Long = if (fps > 1f) kotlin.math.max(1L, (1000f / fps).roundToLong()) else 33L
}


/** 🎬 The scene finder's arithmetic: how different two pictures are, and where the scenes change. */
object SceneMath {
    /**
     * ✂ [scenes] cut to [bounds] (a video's Main part): those outside it go, those across its
     * edges are shortened, and ones left shorter than a clip can be go too. All of them without bounds.
     */
    fun within(scenes: List<LongRange>, bounds: LongRange?): List<LongRange> {
        if (bounds == null) return scenes
        return scenes.mapNotNull { r ->
            val a = maxOf(r.first, bounds.first)
            val b = minOf(r.last, bounds.last)
            if (b - a >= ClipPlan.MIN_CLIP_MS) a..b else null
        }
    }

    /** Small pictures compared: this wide and high. */
    const val W = 48
    const val H = 27
    /** Never a cut below this difference (0–1), however calm the rest of the video. */
    const val FLOOR = 0.15
    /** Scenes shorter than this join the one before. */
    const val MIN_SCENE_MS = 1_000L

    /** Time between pictures looked at: half a second, or (long videos) so that about 1200 are. */
    fun step(durationMs: Long): Long = maxOf(500L, durationMs / 1200)

    /**
     * The red, green and blue of each pixel (0–255) of an ARGB picture, one after another. Colour,
     * not only brightness: a cut between two equally bright pictures (red to green) still shows.
     */
    fun colours(argb: IntArray): IntArray = IntArray(argb.size * 3) { i ->
        val c = argb[i / 3]
        when (i % 3) { 0 -> c shr 16 and 0xFF; 1 -> c shr 8 and 0xFF; else -> c and 0xFF }
    }

    /**
     * How different two pictures are, 0 (the same) to 1, from their [colours]: the average difference
     * value by value, and how different their spread of values is (a cut changes both; a pan, mostly
     * the first).
     */
    fun difference(a: IntArray, b: IntArray): Double {
        val n = minOf(a.size, b.size)
        if (n == 0) return 0.0
        var sum = 0L
        val ha = IntArray(16); val hb = IntArray(16)
        for (i in 0 until n) {
            sum += kotlin.math.abs(a[i] - b[i])
            ha[(a[i] shr 4).coerceIn(0, 15)]++
            hb[(b[i] shr 4).coerceIn(0, 15)]++
        }
        var hist = 0L
        for (k in 0 until 16) hist += kotlin.math.abs(ha[k] - hb[k])
        val mad = sum.toDouble() / n / 255.0
        val spread = hist.toDouble() / (2.0 * n)
        return 0.5 * mad + 0.5 * spread
    }

    /** How big a difference stands out in this video: well above its usual (median + 6 × spread), and at least [FLOOR]. */
    fun threshold(diffs: DoubleArray): Double {
        if (diffs.isEmpty()) return FLOOR
        val sorted = diffs.sorted()
        val med = sorted[sorted.size / 2]
        val dev = diffs.map { kotlin.math.abs(it - med) }.sorted()[diffs.size / 2]
        return maxOf(FLOOR, med + 6 * dev)
    }

    /**
     * Where the scenes change: the pictures at [times] whose difference from the one before ([diffs])
     * stands out, at least [minGapMs] apart (of two close together, the bigger change).
     */
    fun cuts(times: LongArray, diffs: DoubleArray, minGapMs: Long = MIN_SCENE_MS): List<Long> {
        val thr = threshold(diffs)
        val picked = ArrayList<Int>()
        for (i in diffs.indices) {
            if (diffs[i] < thr) continue
            val last = picked.lastOrNull()
            if (last != null && times[i] - times[last] < minGapMs) {
                if (diffs[i] > diffs[last]) picked[picked.size - 1] = i
            } else picked += i
        }
        return picked.map { times[it] }
    }

    /** The scenes between [cuts] over the whole video; one shorter than [minLenMs] joins the one before. */
    fun scenes(cuts: List<Long>, durationMs: Long, minLenMs: Long = MIN_SCENE_MS): List<LongRange> {
        val bounds = (listOf(0L) + cuts.filter { it in 1 until durationMs }.sorted() + durationMs).distinct()
        val out = ArrayList<LongRange>()
        for (k in 0 until bounds.size - 1) {
            val r = bounds[k]..bounds[k + 1]
            val prev = out.lastOrNull()
            if (prev != null && (r.last - r.first < minLenMs)) out[out.size - 1] = prev.first..r.last
            else if (prev != null && prev.last - prev.first < minLenMs) out[out.size - 1] = prev.first..r.last
            else out += r
        }
        return out
    }
}


/** 🏷 Clip tags as typed and as searched. */
object TagMath {
    /** "Goals, #funny  best-of" → goals, funny, best-of: lower case, no #, no repeats, each at most 30 letters. */
    fun parse(typed: String): List<String> =
        typed.split(',', '#', '\n').map { it.trim().lowercase(java.util.Locale.ROOT).replace(Regex("\\s+"), " ").take(30) }
            .filter { it.isNotEmpty() }.distinct()

    /** A search word matches a clip's tag: "#goals" only the tag; "goals" the tag too. */
    fun matches(tags: List<String>, word: String): Boolean {
        val w = word.lowercase(java.util.Locale.ROOT)
        return if (w.startsWith("#")) tags.any { it == w.drop(1) } else tags.any { w in it }
    }

    /**
     * Tags chosen for several clips at once: what was [common] to all of them and is now unticked
     * goes from each; what's [chosen] is added to each; their other tags stay.
     */
    fun apply(tags: List<String>, common: Set<String>, chosen: Set<String>): List<String> =
        (tags.filter { it !in common || it in chosen } + chosen).distinct()
}

/**
 * 🔗 Videos playing in sync: the one last touched leads; each other one follows it, kept the
 * distance apart it was when sync began. A small drift is taken up by playing a little faster or
 * slower; a big one (or any, while paused) by jumping to the place.
 */
object SyncMath {
    /** Close enough: nothing to do. */
    const val NEAR_MS = 40L
    /** Further off than this while playing: jump there. */
    const val JUMP_MS = 350L
    /** At most this much faster or slower to catch up. */
    const val MAX_NUDGE = 0.08f

    enum class Fix { NONE, NUDGE, JUMP }

    /** What to do about a follower [driftMs] ahead (negative: behind) of where it should be. */
    fun fix(driftMs: Long, playing: Boolean): Fix = when {
        kotlin.math.abs(driftMs) <= NEAR_MS -> Fix.NONE
        !playing || kotlin.math.abs(driftMs) > JUMP_MS -> Fix.JUMP
        else -> Fix.NUDGE
    }

    /** The follower's speed: the leader's, a little slower when ahead, a little faster when behind. */
    fun speed(leaderSpeed: Float, driftMs: Long): Float {
        if (kotlin.math.abs(driftMs) <= NEAR_MS) return leaderSpeed
        val k = (driftMs / 1000f).coerceIn(-MAX_NUDGE, MAX_NUDGE)
        return leaderSpeed * (1f - k)
    }

    /** Where a follower kept [offsetMs] from the leader should be, the leader at [leaderMs] kept [leaderOffsetMs] from the start. */
    fun target(leaderMs: Long, leaderOffsetMs: Long, offsetMs: Long): Long = leaderMs - leaderOffsetMs + offsetMs
}

/**
 * 📉 Several videos at once on a phone that can't keep up: its decoders drop pictures. Looked at
 * every couple of seconds; two looks in a row over the limit, with two or more videos playing,
 * and it's struggling.
 */
object StruggleMath {
    /** Pictures dropped a second (all the videos together) that show as stutter. */
    const val DROPS_PER_SECOND = 8.0

    fun rate(dropped: Long, ms: Long): Double = if (ms > 0) dropped * 1000.0 / ms else 0.0

    fun struggling(recentRates: List<Double>, playing: Int): Boolean =
        playing >= 2 && recentRates.size >= 2 && recentRates.takeLast(2).all { it >= DROPS_PER_SECOND }

    /** More videos than the phone's decoders take at once ([max], if known)? */
    fun tooMany(videos: Int, max: Int?): Boolean = max != null && max > 0 && videos > max
}

/**
 * 🎞 A decoder failing while a video plays is tried again from where it was, twice at most for the
 * same place. A failure this far from the last one is a new one, with tries of its own; so a
 * damaged file still ends in its message, and a long watch survives the odd hiccup.
 */
object DecodeMath {
    const val AFRESH_MS = 5_000L
    const val TRIES = 2

    /** Is a failure at [atMs] a new one (not the one at [lastMs], or −1 for none yet, again)? */
    fun afresh(lastMs: Long, atMs: Long) = lastMs < 0 || abs(atMs - lastMs) > AFRESH_MS
}

/** 📍 Marks in a video: moments to come back to. */
object MarkMath {
    /** Two marks closer than this are the same moment. */
    const val SAME_MS = 1_000L
    /** ⏮ goes to the mark before this far behind (so pressed again, it keeps going back). */
    const val BACK_SLACK_MS = 1_500L

    /** [marks] with [ms] added, in time order; null if one is that close already. */
    fun add(marks: List<Long>, ms: Long): List<Long>? {
        val at = maxOf(0L, ms)
        if (marks.any { kotlin.math.abs(it - at) < SAME_MS }) return null
        return (marks + at).sorted()
    }

    /** The first mark after [pos] (null if none). */
    fun next(marks: List<Long>, pos: Long): Long? = marks.sorted().firstOrNull { it > pos + 500 }

    /** The last mark before [pos], a little before it so it can be pressed again (null if none). */
    fun previous(marks: List<Long>, pos: Long): Long? = marks.sorted().lastOrNull { it < pos - BACK_SLACK_MS }

    /** Where the marks go on a bar [durationMs] long, as shares of it (0..1); none past its end. */
    fun shares(marks: List<Long>, durationMs: Long): FloatArray =
        if (durationMs <= 0) FloatArray(0) else marks.filter { it in 0..durationMs }.map { it.toFloat() / durationMs }.toFloatArray()
}

/** 📊 Watch stats: time by day, and how it's said. */
object StatsMath {
    /** Days of watch time kept (older ones are let go). */
    const val DAYS_KEPT = 90

    /** The day [ms] falls on, yyyy-mm-dd in [zone]. */
    fun day(ms: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = ms }
        return String.format(java.util.Locale.US, "%04d-%02d-%02d", c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    /**
     * Time watched over the [ms] before [endMs], by local day ([day]): split at each midnight, so
     * watching from 23:30 to 00:30 is half an hour on each day. (Days with a clock change are as long
     * as they really are.)
     */
    fun split(endMs: Long, ms: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        var at = endMs - maxOf(0L, ms)
        while (at < endMs) {
            val midnight = java.util.Calendar.getInstance(zone).apply {
                timeInMillis = at
                add(java.util.Calendar.DAY_OF_MONTH, 1)
                set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            val to = minOf(midnight, endMs)
            val d = day(at, zone)
            out[d] = (out[d] ?: 0L) + (to - at)
            at = to
        }
        return out
    }

    /** The last [n] days up to [now] (oldest first): each day and the time watched on it. */
    fun lastDays(days: Map<String, Long>, now: Long, n: Int = 7, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): List<Pair<String, Long>> =
        (n - 1 downTo 0).map { back ->
            val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = now; add(java.util.Calendar.DAY_OF_MONTH, -back) }
            val d = day(c.timeInMillis, zone)
            d to (days[d] ?: 0L)
        }

    /** "2 h 5 min", "45 min", "under a minute", "nothing". */
    fun said(ms: Long): String {
        if (ms <= 0) return "nothing"
        val min = ms / 60_000
        if (min == 0L) return "under a minute"
        val h = min / 60
        val m = min % 60
        return when {
            h == 0L -> "$m min"
            m == 0L -> "$h h"
            else -> "$h h $m min"
        }
    }
}

/**
 * 🌙 Night sound's settings: one band over all sound, pressed down 4:1 above −30 dB (quick to
 * come in, slow to let go, so loud bangs don't jump out), 10 dB made up after (quiet talking comes
 * up), and a limiter at −1 dB so the result never clips.
 */
object NightMath {
    const val THRESHOLD_DB = -30f
    const val RATIO = 4f
    const val ATTACK_MS = 5f
    const val RELEASE_MS = 300f
    const val MAKEUP_DB = 10f
    const val LIMIT_DB = -1f
}

/**
 * ✂ A clip's name when none was given: its video's resolution, its length (mm:ss) and the first
 * letters of its video's name, as "720p 01:23 Beach".
 */
object ClipNames {
    /** ✂ The name of a video's main part (without the intro and the credits). */
    const val MAIN = "Main part"

    /** How many letters of the video's name. */
    const val SHORT = 5

    /** 360p, 480p, 720p, 1080p, 4K… by the picture's shorter side; empty if unknown. */
    fun resolution(w: Int, h: Int): String {
        val s = minOf(w, h).takeIf { it > 0 } ?: return ""
        return when {
            s >= 2160 -> "4K"
            s >= 1440 -> "1440p"
            s >= 1080 -> "1080p"
            s >= 720 -> "720p"
            s >= 540 -> "540p"
            s >= 480 -> "480p"
            s >= 360 -> "360p"
            s >= 240 -> "240p"
            else -> "${s}p"
        }
    }

    /** 01:23, 12:05, 75:10 (whole seconds). */
    fun length(ms: Long): String {
        val t = maxOf(ms, 0L) / 1000
        return String.format(java.util.Locale.US, "%02d:%02d", t / 60, t % 60)
    }

    /** The first [SHORT] letters of a file name, without its extension. */
    fun short(name: String): String = name.substringBeforeLast('.').trim().take(SHORT).trim()

    fun auto(video: app.videobrowser.player.data.VideoRef, clip: app.videobrowser.player.data.Clip): String =
        listOf(resolution(video.width, video.height), length(clip.length), short(video.name)).filter { it.isNotEmpty() }.joinToString(" ")

    /** The name it's shown by: the one given, or [auto]. */
    fun shown(video: app.videobrowser.player.data.VideoRef, clip: app.videobrowser.player.data.Clip): String = clip.name.ifBlank { auto(video, clip) }
}

/**
 * ✂ The clip tools' four nudge buttons (back far, back a little, on a little, on far): how far each
 * moves the mark, in milliseconds. Whole videos use [COARSE]; inside a clip (the strip closed up on
 * it) the finer [FINE]. Each can be changed (hold the button).
 */
object NudgeMath {
    val COARSE = listOf(1_000L, 100L, 100L, 1_000L)
    val FINE = listOf(500L, 50L, 50L, 500L)
    /** Buttons 0 and 1 move back, 2 and 3 on. */
    fun signed(slot: Int, step: Long): Long = if (slot < 2) -step else step

    /** "−1 s", "−0.1", "+0.05", "+2.5 s": seconds shown with the sign of the way it moves. */
    fun label(slot: Int, step: Long): String {
        val sign = if (slot < 2) "−" else "+"
        val secs = java.math.BigDecimal(step).divide(java.math.BigDecimal(1000)).stripTrailingZeros().toPlainString()
        return if (step >= 1_000) "$sign$secs s" else "$sign$secs"
    }

    /** A step typed in seconds ("0.25", "3", "-1.5" or "+2": the sign is the button's): null if it isn't one. */
    fun parse(text: String): Long? {
        val t = text.trim().removePrefix("+").removePrefix("-").removePrefix("−").replace(',', '.').removeSuffix("s").trim()
        val v = t.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it <= 600 } ?: return null
        return Math.round(v * 1000).coerceAtLeast(1)
    }

    fun decode(saved: String?, defaults: List<Long>): List<Long> =
        saved?.split(',')?.mapNotNull { it.toLongOrNull()?.takeIf { v -> v > 0 } }?.takeIf { it.size == 4 } ?: defaults

    fun encode(steps: List<Long>) = steps.joinToString(",")
}

/**
 * 🗂 Categories: a clip's tags, used to gather scenes of a kind from every video. A clip with several
 * tags is in each of their categories.
 */
object CategoryMath {
    /**
     * The clips that are on, by category (most clips first, then by name), each category's clips in
     * the order they're combined: by video name, then where they start.
     */
    fun byCategory(clips: List<app.videobrowser.player.data.ClipRef>): List<Pair<String, List<app.videobrowser.player.data.ClipRef>>> {
        val on = clips.filter { it.clip.on }
        return on.flatMap { c -> c.clip.tags.map { it to c } }.groupBy({ it.first }, { it.second })
            .map { (tag, list) -> tag to list.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start })) }
            .sortedWith(compareByDescending<Pair<String, List<app.videobrowser.player.data.ClipRef>>> { it.second.size }.thenBy { it.first })
    }

    /** A category's clips as the parts of a timeline, in order. */
    fun parts(clips: List<app.videobrowser.player.data.ClipRef>): List<EditPart> =
        clips.map { EditPart(it.video, it.clip.start, maxOf(it.clip.end, it.clip.start + EditPlan.MIN_PART_MS), zoom = it.clip.zoom) }
}

/** ✂ A video's Main part: where it really starts and ends, without the intro and the credits. */
object MainPartMath {
    /** An intro is looked for in the first fifth of a video, up to this long. */
    const val INTRO_MAX_MS = 180_000L
    /** Credits are looked for in the last sixth, up to this long. */
    const val CREDITS_MAX_MS = 240_000L

    /**
     * ✨ A guess from the scene changes ([cuts]): A at the last change in the opening stretch (the
     * intro's end), B at the first change in the closing stretch (the credits' start). The very
     * start or end where there's no change to go by.
     */
    fun suggest(cuts: List<Long>, durationMs: Long): Pair<Long, Long> {
        if (durationMs <= 0) return 0L to 0L
        val introBy = minOf(durationMs / 5, INTRO_MAX_MS)
        val creditsFrom = durationMs - minOf(durationMs / 6, CREDITS_MAX_MS)
        val a = cuts.filter { it in 1..introBy }.maxOrNull() ?: 0L
        val b = cuts.filter { it in creditsFrom until durationMs }.minOrNull() ?: durationMs
        return if (b - a >= ClipPlan.MIN_CLIP_MS) a to b else 0L to durationMs
    }

    /** The same trim for a series: [offStartMs] off the start and [offEndMs] off the end; null if nothing is left. */
    fun series(durationMs: Long, offStartMs: Long, offEndMs: Long): LongRange? {
        val a = offStartMs.coerceAtLeast(0)
        val b = durationMs - offEndMs.coerceAtLeast(0)
        return if (durationMs > 0 && b - a >= ClipPlan.MIN_CLIP_MS) a..b else null
    }
}

/** ✂ Videos picked in the library to set their Main part one after another. Use from the main thread. */
object MainBatch {
    private val waiting = ArrayDeque<app.videobrowser.player.data.VideoRef>()
    var total = 0
        private set
    /** The private area's videos (they only open in its player). */
    var private = false
        private set
    val left: Int get() = waiting.size
    val active: Boolean get() = total > 0
    /** The player going through them (the one that asked about the first): only its closing ends the batch. */
    var owner: Any? = null

    /** Starts with [refs]; the first is returned to open, the rest wait. */
    fun start(refs: List<app.videobrowser.player.data.VideoRef>, private: Boolean): app.videobrowser.player.data.VideoRef? {
        waiting.clear()
        waiting.addAll(refs.drop(1))
        total = refs.size
        this.private = private
        owner = null
        return refs.firstOrNull()
    }

    fun next(): app.videobrowser.player.data.VideoRef? = waiting.removeFirstOrNull().also { if (it == null) total = 0 }

    /** ✏ A waiting video renamed or moved: it's opened from where it is now. */
    fun relocate(from: app.videobrowser.player.data.VideoRef, to: app.videobrowser.player.data.VideoRef) {
        for (i in waiting.indices) if (waiting[i].key == from.key || waiting[i].uri == from.uri) waiting[i] = to
    }

    fun stop() { waiting.clear(); total = 0; owner = null }
}

/** 🧹 Free up space: which videos are worth a look, biggest first. */
object CleanupMath {
    enum class Kind(val label: String, val why: String) {
        WATCHED("✓ Watched", "Played to the end at least once, and not a favourite."),
        STALE("💤 Not played lately", "Not opened in three months (or never), and not a favourite."),
        BIGGEST("🐘 Biggest", "The videos taking the most room."),
    }

    const val STALE_MS = 90L * 24 * 60 * 60 * 1000
    const val MAX = 60

    /** What VB Player knows about a video: plays, where it stopped, when it was last opened. */
    data class Seen(val views: Int = 0, val pos: Long = 0, val last: Long = 0, val fav: Boolean = false, val clips: Int = 0, val done: Long = 0)

    fun pick(videos: List<VideoRef>, seen: (VideoRef) -> Seen?, kind: Kind, now: Long): List<VideoRef> =
        videos.filter { v ->
            val s = seen(v) ?: Seen()
            when (kind) {
                // Finished: the video itself reached its end (a clip loop or an edit of it doesn't count),
                // and it isn't part-way through again.
                Kind.WATCHED -> !s.fav && s.done > 0 && s.pos == 0L
                // The file's own date counts too: something just downloaded isn't stale yet.
                Kind.STALE -> !s.fav && now - maxOf(s.last, v.modified) > STALE_MS
                Kind.BIGGEST -> true
            }
        }.filter { it.size > 0 }.sortedByDescending { it.size }.take(MAX)

    /** "3 videos · 1.2 GB" worth of bytes. */
    fun total(videos: Collection<VideoRef>): Long = videos.sumOf { it.size.coerceAtLeast(0) }
}

/** ✂ A new file made of parts of a video: where a time in the video lands in the new file. */
object KeptMath {
    /** The parts kept when [a]..[b] is taken out of a video [durationMs] long (parts too short to play are dropped). */
    fun without(a: Long, b: Long, durationMs: Long, min: Long = EditPlan.MIN_PART_MS): List<LongRange> =
        listOf(0L..minOf(a, b).coerceAtLeast(0), maxOf(a, b).coerceAtMost(durationMs)..durationMs).filter { it.last - it.first >= min }

    /** The parts kept when every one of [gone] is taken out (they may touch or overlap, in any order). */
    fun withoutAll(gone: List<LongRange>, durationMs: Long, min: Long = EditPlan.MIN_PART_MS): List<LongRange> {
        val out = ArrayList<LongRange>()
        var at = 0L
        for (g in gone.map { minOf(it.first, it.last).coerceIn(0, durationMs)..maxOf(it.first, it.last).coerceIn(0, durationMs) }.sortedBy { it.first }) {
            if (g.first > at) out += at..g.first
            at = maxOf(at, g.last)
        }
        if (at < durationMs) out += at..durationMs
        return out.filter { it.last - it.first >= min }
    }

    /** How much of the video [gone] takes out, overlaps counted once. */
    fun removedMs(gone: List<LongRange>, durationMs: Long): Long =
        durationMs - withoutAll(gone, durationMs, min = 0).sumOf { it.last - it.first }

    /** [ms] of the video in the new file, or null when it was left out. */
    fun map(kept: List<LongRange>, ms: Long): Long? {
        var before = 0L
        for (r in kept) {
            if (ms in r) return before + (ms - r.first)
            before += r.last - r.first
        }
        return null
    }

    /** A stretch [start]..[end] in the new file: only when all of it is in one kept part. */
    fun mapSpan(kept: List<LongRange>, start: Long, end: Long): Pair<Long, Long>? {
        var before = 0L
        for (r in kept) {
            if (start in r && end in r) return (before + start - r.first) to (before + end - r.first)
            before += r.last - r.first
        }
        return null
    }

    /** Nothing worth trimming: A and B are (all but) the whole video. */
    fun whole(a: Long, b: Long, durationMs: Long, slack: Long = 500) = a <= slack && b >= durationMs - slack
}

/** ✏ Names for several videos renamed together. */
object RenameMath {
    /** "[base] 1" … "[base] n", the numbers padded so they sort in order (01…12 for ten or more). */
    fun numbered(base: String, n: Int): List<String> {
        val width = n.toString().length
        val b = base.trim()
        return (1..n).map { i -> (if (b.isEmpty()) "" else "$b ") + i.toString().padStart(width, '0') }
    }
}

/** 🧠 The library's own lists, worked out from what's known about each video. */
object SmartLists {
    const val LONG_MS = 60L * 60 * 1000
    const val RECENT_MS = 14L * 24 * 60 * 60 * 1000

    /** What a list needs to know about a video. */
    data class Known(val views: Int = 0, val clips: Int = 0, val lastChange: Long = 0, val tags: List<String> = emptyList())

    val all = listOf("clips" to "✂ Has clips", "never" to "🆕 Never opened", "long" to "⏳ Over an hour", "changed" to "✂ Recently trimmed")

    fun keep(id: String, v: VideoRef, k: Known, now: Long): Boolean = when (id) {
        "clips" -> k.clips > 0
        "never" -> k.views == 0
        "long" -> v.durationMs >= LONG_MS
        "changed" -> k.lastChange > 0 && now - k.lastChange <= RECENT_MS
        else -> true
    }

    /** 🔎 Whether every one of [words] is in the video's name, its tags, or a clip's name or tags. */
    fun matches(words: List<String>, name: String, tags: List<String>, clipTexts: List<String>): Boolean {
        val hay = (listOf(name) + tags + clipTexts).map { it.lowercase() }
        return words.all { w -> hay.any { w in it } }
    }
}
