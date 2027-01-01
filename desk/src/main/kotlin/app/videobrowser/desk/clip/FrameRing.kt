package app.videobrowser.desk.clip

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 🎞 The last frames a player decoded, with their times (ROADMAP-5 §4.7): libVLC 3 can't step
 * backwards, so **←** shows the frame before from here, at once. It keeps at most [maxFrames]
 * frames and at most [maxBytes] bytes, the oldest going first.
 *
 * The arrays are used again for later frames; [cut] forgets the frames (after a seek the frame
 * before the first one isn't here), and [wipe] zeroes every array ever used. Not thread-safe: its
 * owner (the player's frame sink) guards it.
 */
class FrameRing(val maxFrames: Int = MAX_FRAMES, val maxBytes: Long = MAX_BYTES) {
    class Frame internal constructor(val seq: Long, val ms: Long, val bytes: ByteArray)

    private val frames = ArrayDeque<Frame>()
    private val spare = ArrayDeque<ByteArray>()
    private var seq = 0L
    /** The newest frame's array once it was [cut]: libVLC may still show that picture again ([same]). */
    private var gone: ByteArray? = null

    val size: Int get() = frames.size
    val first: Frame? get() = frames.firstOrNull()
    val last: Frame? get() = frames.lastOrNull()

    /** An array of [n] bytes to put the next frame in: an old frame's when there is one. */
    fun array(n: Int): ByteArray {
        while (spare.isNotEmpty()) {
            val a = spare.removeLast()
            if (a.size == n) return a
            a.fill(0)
        }
        return ByteArray(n)
    }

    /** Keeps [bytes] (from [array]; the ring's from now on) as the frame at [ms]. */
    fun add(ms: Long, bytes: ByteArray): Frame {
        // A picture of another size: another video, or its size changed.
        if (frames.lastOrNull()?.let { it.bytes.size != bytes.size } == true) cut()
        val keep = (maxBytes / bytes.size.coerceAtLeast(1)).coerceIn(2, maxFrames.coerceAtLeast(2).toLong()).toInt()
        while (frames.size >= keep) spare += frames.removeFirst().bytes
        gone?.let { spare += it }
        gone = null
        return Frame(++seq, ms, bytes).also { frames += it }
    }

    fun get(seq: Long): Frame? = first?.let { frames.getOrNull((seq - it.seq).toInt().coerceAtLeast(-1)) }

    /** The frame just before frame [seq]; null when it isn't here (a seek is needed then). */
    fun before(seq: Long): Frame? = if (get(seq) == null) null else get(seq - 1)

    /** The frame just after frame [seq]; null when [seq] is the newest (or gone). */
    fun after(seq: Long): Frame? = if (get(seq) == null) null else get(seq + 1)

    /** Forgets the frames: the next one doesn't follow them. */
    fun cut() {
        val newest = frames.removeLastOrNull() ?: return
        gone?.let { spare += it }
        gone = newest.bytes
        for (f in frames) spare += f.bytes
        frames.clear()
    }

    /** Whether [bytes] are the picture added last (also after a [cut]). */
    fun same(bytes: ByteArray): Boolean = (last?.bytes ?: gone)?.contentEquals(bytes) == true

    /** Forgets everything, every byte zeroed. */
    fun wipe() {
        for (f in frames) f.bytes.fill(0)
        for (a in spare) a.fill(0)
        gone?.fill(0)
        gone = null
        frames.clear()
        spare.clear()
    }

    companion object {
        const val MAX_FRAMES = 90
        const val MAX_BYTES = 256L * 1024 * 1024
    }
}

/**
 * ⏱ Which time each picture from libVLC has. Its callback gives none, and `getTime()` only moves
 * a few times a second, so:
 *
 * - **Playing:** the time runs on from libVLC's last time events at the player's speed, always
 *   forward, and never far past the frame before (a stall on the Wi-Fi shows no frames, so it
 *   adds no time).
 * - **After a seek:** the first new frame has the time asked for ([seek] is asked half a frame
 *   early by the player, so that frame is the nearest one).
 * - **Paused:** each step is one frame on. libVLC shows a paused picture again and again (about
 *   every 80 ms); those are the same bytes, and count for nothing.
 *
 * Times are ms of the video; [now] is any monotonic clock in ms. Not thread-safe (see [FrameRing]).
 */
class FrameClock {
    /** One frame's length ([DEFAULT_FRAME_MS] until libVLC says). */
    var frameMs: Double = DEFAULT_FRAME_MS
        set(v) { if (v in 2.0..1_000.0) field = v }
    /** The video's length as libVLC has it (0: not known yet); a step never goes past it unseen. */
    var lengthMs: Long = 0

    /** A picture's time. [cut]: the frames kept before it don't come right before it. */
    class Shot(val ms: Long, val cut: Boolean)

    private var playing = false
    private var rate = 1.0
    /** [t0] was the time at [m0]. */
    private var t0 = 0.0
    private var m0 = 0L
    private var last = 0.0
    /** Where a seek is going, until its frame is here. */
    private var target: Double? = null
    private var seekAt = 0L
    /** The last frame's time comes from a seek (one more new frame while paused is still that seek's). */
    private var fromSeek = false
    private var steps = 0
    private var stepAt = 0L

    private fun est(now: Long): Double = t0 + (now - m0) * rate

    fun seek(ms: Long, now: Long) {
        target = ms.toDouble()
        last = ms.toDouble()
        seekAt = now
        steps = 0
        t0 = last
        m0 = now
        fromSeek = true
    }

    fun playing(on: Boolean, now: Long) {
        if (on && !playing) { t0 = last; m0 = now; steps = 0 }
        playing = on
    }

    fun rate(r: Float, now: Long) { t0 = est(now); m0 = now; rate = r.toDouble() }

    /** libVLC was asked for its next frame. */
    fun step(now: Long) { if (steps == 0) stepAt = now; steps++ }

    /** libVLC's own time event. True when the frames kept so far don't lead up to what comes next. */
    fun time(ms: Long, now: Long): Boolean {
        if (!playing) return false
        val to = target
        if (to != null) {
            // An event from before the seek may still be on its way.
            if (abs(ms - to) > SEEK_NEAR_MS && now - seekAt < SEEK_WAIT_MS) return false
            target = null
            fromSeek = false
            t0 = ms.toDouble(); m0 = now; last = ms.toDouble()
            return true
        }
        val err = ms - est(now)
        if (abs(err) > JUMP_MS) { t0 = ms.toDouble(); m0 = now; last = ms.toDouble(); return true }
        // The events are jittery: follow them slowly.
        t0 = est(now) + err / 8
        m0 = now
        return false
    }

    /** A picture came; [same] says whether its bytes are the last one's. Null: nothing new. */
    fun frame(now: Long, same: () -> Boolean): Shot? {
        if (playing) {
            target?.let { return shot(it) }
            val e = est(now)
            val lo = last + frameMs / 2
            val hi = last + maxOf(MAX_GAP_FRAMES * frameMs * maxOf(rate, 1.0), 100.0)
            if (e > hi) { t0 = hi; m0 = now }
            last = e.coerceIn(lo, hi)
            fromSeek = false
            return shot(last)
        }
        target?.let { if (same()) return null; target = null; last = it; return shot(it) }
        if (steps > 0) {
            if (same()) {
                // Shown again, or a still scene whose next frame looks the same: wait to tell.
                if (now - stepAt <= SAME_WAIT_MS) return null
                // The video's last frame: there is no next one.
                if (lengthMs in 1 until (last + frameMs).toLong()) { steps = 0; return null }
            }
            steps--
            stepAt = now
            fromSeek = false
            last += frameMs
            return shot(last)
        }
        if (same()) return null
        // A frame nobody asked for: the seek's own (what came first was from before it), or one
        // that was on its way when the player paused.
        if (fromSeek) return Shot(last.roundToLong(), cut = true)
        last += frameMs
        return shot(last)
    }

    private fun shot(ms: Double) = Shot(ms.roundToLong().coerceAtLeast(0), cut = false)

    companion object {
        const val DEFAULT_FRAME_MS = 1000.0 / 30
        const val SEEK_NEAR_MS = 700.0
        const val SEEK_WAIT_MS = 1_500L
        const val JUMP_MS = 400.0
        const val MAX_GAP_FRAMES = 4
        const val SAME_WAIT_MS = 300L
    }
}
