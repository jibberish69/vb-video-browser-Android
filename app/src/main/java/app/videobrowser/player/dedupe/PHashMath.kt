package app.videobrowser.player.dedupe

import kotlin.math.abs

/**
 * 🖼 Picture prints: whether two videos show the same pictures, whatever their size
 * (docs/ROADMAP-5.md §7.2). Pure.
 */
object PHashMath {
    const val W = 9
    const val H = 8
    /** Pictures compared: at 5 %, 10 %, … 95 % of the video. */
    const val FRAMES = 19
    /** At most this many bits apart on average. */
    const val MEAN_BITS = 8.0
    /** A picture this close is the same one. */
    const val SAME_BITS = 12
    /** At least this many of the [FRAMES] have to be the same. */
    const val SAME_FRAMES = 16
    /** With fewer pictures that show anything, nothing can be said. */
    const val STRONG_FRAMES = 10
    /** Key frames, taken at slightly different moments, further apart than this on average: not the same video. */
    const val QUICK_BITS = 24.0
    /** The same for two videos of one length, which are compared more carefully: strangers are about 32 apart. */
    const val QUICK_BITS_CLOSE = 27.0
    const val OFFSET_MS = 2_000L
    const val STEP_MS = 250L
    /** Darkest to brightest less than this (of 255): a black screen, an empty sky. */
    private const val FLAT = 16
    /** A step to the right this small is noise, not a picture. */
    private const val NOISE = 1

    /** One picture's 64 bits; [weak] when it is almost flat. */
    data class Print(val bits: Long, val weak: Boolean)

    /** Two pictures that should be the same one; null: couldn't be read. */
    class Two(val copy: Print?, val original: Print?)

    enum class Verdict { SAME, DIFFERENT, UNSURE }

    /** The print of a [W] × [H] grey picture (0 to 255): one bit for each step to the right that gets darker. */
    fun print(grey: IntArray): Print {
        require(grey.size == W * H)
        var bits = 0L
        for (y in 0 until H) for (x in 0 until W - 1) {
            bits = bits shl 1
            if (grey[y * W + x] - grey[y * W + x + 1] > NOISE) bits = bits or 1
        }
        val s = grey.sorted()
        // The brightest and darkest few left out: a timestamp in a corner is no picture.
        return Print(bits, s[s.size - 5] - s[4] < FLAT)
    }

    /** A picture's red, green and blue values, one after another ([w] × [h]), shrunk to [W] × [H] grey: the average of each cell. */
    fun grey(rgb: IntArray, w: Int, h: Int): IntArray {
        require(rgb.size == w * h * 3 && w >= W && h >= H)
        // Measured in 1/W and 1/H of a pixel, so a pixel two cells share counts for its part in each:
        // the same picture gives the same print at any size.
        return IntArray(W * H) { i ->
            val cx = i % W
            val cy = i / W
            var sum = 0L
            var n = 0L
            for (y in cy * h / H..((cy + 1) * h - 1) / H) {
                val tall = minOf((y + 1) * H, (cy + 1) * h) - maxOf(y * H, cy * h)
                for (x in cx * w / W..((cx + 1) * w - 1) / W) {
                    val part = tall.toLong() * (minOf((x + 1) * W, (cx + 1) * w) - maxOf(x * W, cx * w))
                    val p = (y * w + x) * 3
                    sum += part * (299 * rgb[p] + 587 * rgb[p + 1] + 114 * rgb[p + 2])
                    n += part * 1000
                }
            }
            (sum / n).toInt()
        }
    }

    fun distance(a: Print, b: Print): Int = java.lang.Long.bitCount(a.bits xor b.bits)

    fun times(durationMs: Long): List<Long> = (1..FRAMES).map { durationMs * it * 5 / 100 }

    /** How far apart the pairs that say something are: two flat pictures are the same whatever they show. */
    private fun telling(l: List<Two>): List<Int> =
        l.mapNotNull { p -> if (p.copy == null || p.original == null || (p.copy.weak && p.original.weak)) null else distance(p.copy, p.original) }

    private fun mean(l: List<Int>) = if (l.isEmpty()) 0.0 else l.sum().toDouble() / l.size

    /** From key frames alone: can't be the same video. */
    fun ruledOut(l: List<Two>, limit: Double = QUICK_BITS): Boolean = telling(l).let { it.size >= STRONG_FRAMES && mean(it) > limit }

    /** What [l] (the [FRAMES] at the best offset, ones outside either video left out) says. */
    fun judge(l: List<Two>): Verdict {
        val bits = telling(l)
        val strong = l.count { it.copy?.weak == false && it.original?.weak == false }
        if (strong < STRONG_FRAMES) return if (bits.size >= STRONG_FRAMES / 2 && mean(bits) > QUICK_BITS) Verdict.DIFFERENT else Verdict.UNSURE
        val far = l.count { it.copy == null || it.original == null } + bits.count { it > SAME_BITS }
        return if (mean(bits) <= MEAN_BITS && far <= FRAMES - SAME_FRAMES) Verdict.SAME else Verdict.DIFFERENT
    }

    /** Which five of the copy's pictures to look for an offset with: ones that show something, spread over the video. */
    fun probes(copy: List<Print?>): List<Int> {
        val strong = copy.indices.filter { copy[it]?.weak == false }
        if (strong.size <= 5) return strong
        return (0 until 5).map { strong[it * (strong.size - 1) / 4] }
    }

    /**
     * How much later the original shows what the copy shows, from [probes] (moment in the copy,
     * picture there) and the original's picture at any moment ([original]; null: outside it, or not
     * readable). 0 when no offset is clearly better: a scene that hardly moves fits them all, and
     * the clips must not shift for nothing. Null when [stop] said so.
     */
    fun offset(probes: List<Pair<Long, Print>>, original: (Long) -> Print?, stop: () -> Boolean = { false }): Long? {
        val at = HashMap<Long, Double>()
        for (d in (-OFFSET_MS..OFFSET_MS step STEP_MS).sortedBy { abs(it) }) {
            val bits = ArrayList<Int>()
            for ((t, p) in probes) {
                if (stop()) return null
                original(t + d)?.let { bits += distance(p, it) }
            }
            if (bits.size >= 3) at[d] = mean(bits)
        }
        val best = at.entries.minWithOrNull(compareBy({ it.value }, { abs(it.key) }, { it.key })) ?: return 0
        val still = at[0L] ?: return best.key
        return if (still - best.value < 1.0) 0 else best.key
    }
}
