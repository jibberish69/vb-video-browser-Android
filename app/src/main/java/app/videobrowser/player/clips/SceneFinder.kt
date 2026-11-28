package app.videobrowser.player.clips

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.player.SceneMath
import java.util.concurrent.Executors

/**
 * 🎬 Finds where a video's scenes change: small pictures every half second or so (the nearest key
 * frame each, which is quick), each compared with the one before; where the change stands out,
 * the exact frame is then narrowed down between them. Runs in the background; what it found is
 * kept (in memory) for the video until VB Player closes.
 */
object SceneFinder {
    class Scan(val uri: String, val durationMs: Long) {
        @Volatile var progress = 0f
        @Volatile var cancelled = false
        @Volatile var cuts: List<Long>? = null
        @Volatile var failed = false
        val done get() = cuts != null || failed
    }

    private val found = HashMap<String, List<Long>>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-scenes").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile var current: Scan? = null
        private set

    private fun key(uri: String, durationMs: Long) = "$uri|$durationMs"

    /** What was found for this video already (null: not looked yet). */
    fun known(uri: String, durationMs: Long): List<Long>? = synchronized(found) { found[key(uri, durationMs)] }

    /** Looks (or gives what's known at once); [onChange] runs on the main thread as it goes and when done. */
    fun find(context: Context, uri: String, durationMs: Long, onChange: (Scan) -> Unit): Scan {
        known(uri, durationMs)?.let { cuts -> return Scan(uri, durationMs).also { it.cuts = cuts; it.progress = 1f; onChange(it) } }
        current?.takeIf { it.uri == uri && !it.done && !it.cancelled }?.let { return it }
        current?.cancelled = true
        val scan = Scan(uri, durationMs)
        current = scan
        val app = context.applicationContext
        worker.execute {
            val r = MediaMetadataRetriever()
            try {
                val p = Uri.parse(uri)
                if (p.scheme == "file") r.setDataSource(p.path) else r.setDataSource(app, p)
                val step = SceneMath.step(durationMs)
                val n = (durationMs / step).toInt().coerceAtLeast(2)
                val times = LongArray(n) { it * step }
                val diffs = DoubleArray(n)
                var prev: IntArray? = null
                var lastTold = 0L
                for (i in 0 until n) {
                    if (scan.cancelled) return@execute
                    val px = picture(r, times[i], exact = false)
                    diffs[i] = if (prev != null && px != null) SceneMath.difference(prev, px) else 0.0
                    if (px != null) prev = px
                    scan.progress = 0.85f * (i + 1) / n
                    val now = System.currentTimeMillis()
                    if (now - lastTold > 200) { lastTold = now; main.post { onChange(scan) } }
                }
                val rough = SceneMath.cuts(times, diffs)
                // Each change narrowed down to its frame (a few exact pictures between the two compared).
                val exact = rough.take(80).mapIndexed { k, t ->
                    if (scan.cancelled) return@execute
                    scan.progress = 0.85f + 0.15f * (k + 1) / rough.size.coerceAtLeast(1)
                    refine(r, maxOf(0L, t - 2 * step), minOf(durationMs, t + step)) ?: t
                } + rough.drop(80)
                val cuts = exact.distinct().sorted()
                synchronized(found) { found[key(uri, durationMs)] = cuts }
                scan.cuts = cuts
            } catch (_: Exception) {
                scan.failed = true
            } finally {
                runCatching { r.release() }
                scan.progress = 1f
                main.post { onChange(scan) }
            }
        }
        return scan
    }

    fun cancel() { current?.cancelled = true }

    /** The exact frame where the picture changes between [lo] and [hi] (null if their ends look alike). */
    private fun refine(r: MediaMetadataRetriever, lo0: Long, hi0: Long): Long? {
        var lo = lo0; var hi = hi0
        val a = picture(r, lo, exact = true) ?: return null
        val b = picture(r, hi, exact = true) ?: return null
        if (SceneMath.difference(a, b) < SceneMath.FLOOR) return null
        repeat(6) {
            if (hi - lo <= 40) return hi
            val mid = (lo + hi) / 2
            val m = picture(r, mid, exact = true) ?: return hi
            // Closer to how it starts: the change comes after; else before.
            if (SceneMath.difference(m, a) < SceneMath.difference(m, b)) lo = mid else hi = mid
        }
        return hi
    }

    private fun picture(r: MediaMetadataRetriever, ms: Long, exact: Boolean): IntArray? {
        val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        val bmp: Bitmap = (if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, option, SceneMath.W, SceneMath.H)
        else r.getFrameAtTime(ms * 1000, option)?.let { Bitmap.createScaledBitmap(it, SceneMath.W, SceneMath.H, true) }) ?: return null
        val small = if (bmp.width == SceneMath.W && bmp.height == SceneMath.H) bmp else Bitmap.createScaledBitmap(bmp, SceneMath.W, SceneMath.H, true)
        val px = IntArray(SceneMath.W * SceneMath.H)
        small.getPixels(px, 0, SceneMath.W, 0, 0, SceneMath.W, SceneMath.H)
        return SceneMath.colours(px)
    }

    /** For tests: what's known goes. */
    fun resetForTest() { synchronized(found) { found.clear() }; current = null }

    /** For tests: as if this was found for the video. */
    fun knowForTest(uri: String, durationMs: Long, cuts: List<Long>) { synchronized(found) { found[key(uri, durationMs)] = cuts } }
}
