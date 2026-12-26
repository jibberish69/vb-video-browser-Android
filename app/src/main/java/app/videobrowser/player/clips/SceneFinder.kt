package app.videobrowser.player.clips

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * 🎬 Finds where a video's scenes change: small pictures every half second or so (the nearest key
 * frame each, which is quick), each compared with the one before; where the change stands out,
 * the exact frame is then narrowed down between them. Runs in the background; what it found is
 * kept (in memory) for the video until VB Player closes. The looking itself is [SceneScan]'s.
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
    /** Found overnight, to the nearest key frame: shown until the owner's own scan finds the exact frames. */
    private val rough = HashMap<String, List<Long>>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-scenes").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile var current: Scan? = null
        private set

    /** The owner's own scan is under way: background looks step aside for it. */
    val busy: Boolean get() = current?.let { !it.done && !it.cancelled } == true

    /** Where the pictures come from (tests put a stand-in here). */
    @Volatile internal var source: (Context, String) -> FrameSource = { c, uri -> FrameSource.Retriever(c, uri) }

    private fun key(uri: String, durationMs: Long) = "$uri|$durationMs"

    /** What was found for this video already (null: not looked yet). */
    fun known(uri: String, durationMs: Long): List<Long>? = synchronized(found) { key(uri, durationMs).let { found[it] ?: rough[it] } }

    private fun exact(uri: String, durationMs: Long): List<Long>? = synchronized(found) { found[key(uri, durationMs)] }

    /**
     * 🌙 The scene changes the overnight look found in [ref], if it was looked through: marked as
     * soon as its clip tools open. A private video's come from the private side's own files.
     */
    fun fromTheNight(context: Context, ref: app.videobrowser.player.data.VideoRef, durationMs: Long) {
        if (durationMs <= 0 || known(ref.uri, durationMs) != null) return
        val private = app.videobrowser.player.data.Store.isPrivate(ref.key)
        val box = if (private) app.videobrowser.player.suggest.VaultInbox else app.videobrowser.player.suggest.Inbox
        val f = box.scenes(context).found(ref.key) ?: return
        // (The player's length can differ a little from the listed one it was looked through with.)
        if (f.cuts.isEmpty() || kotlin.math.abs(f.durationMs - durationMs) > app.videobrowser.player.data.Store.LENGTH_SLACK_MS) return
        synchronized(found) { rough[key(ref.uri, durationMs)] = f.cuts.filter { it < durationMs } }
    }

    /** Looks (or gives what's known at once); [onChange] runs on the main thread as it goes and when done. */
    fun find(context: Context, uri: String, durationMs: Long, onChange: (Scan) -> Unit): Scan {
        exact(uri, durationMs)?.let { cuts -> return Scan(uri, durationMs).also { it.cuts = cuts; it.progress = 1f; onChange(it) } }
        current?.takeIf { it.uri == uri && !it.done && !it.cancelled }?.let { return it }
        current?.cancelled = true
        val scan = Scan(uri, durationMs)
        current = scan
        val app = context.applicationContext
        worker.execute {
            var frames: FrameSource? = null
            try {
                val f = source(app, uri).also { frames = it }
                var lastTold = 0L
                val r = SceneScan(f) { scan.cancelled }.run(durationMs, onStep = { done, n ->
                    scan.progress = 0.85f * done / n
                    val now = System.currentTimeMillis()
                    if (now - lastTold > 200) { lastTold = now; main.post { onChange(scan) } }
                }) ?: return@execute
                val rough = r.cuts
                // Each change narrowed down to its frame (a few exact pictures between the two compared).
                val exact = rough.take(80).mapIndexed { k, t ->
                    if (scan.cancelled) return@execute
                    scan.progress = 0.85f + 0.15f * (k + 1) / rough.size.coerceAtLeast(1)
                    SceneScan.refineCut(f, t, durationMs) ?: t
                } + rough.drop(80)
                val cuts = exact.distinct().sorted()
                synchronized(found) { found[key(uri, durationMs)] = cuts }
                scan.cuts = cuts
            } catch (_: Exception) {
                scan.failed = true
            } finally {
                frames?.close()
                scan.progress = 1f
                main.post { onChange(scan) }
            }
        }
        return scan
    }

    fun cancel() { current?.cancelled = true }

    /** For tests: what's known goes. */
    fun resetForTest() {
        synchronized(found) { found.clear(); rough.clear() }
        current = null
        source = { c, uri -> FrameSource.Retriever(c, uri) }
    }

    /** For tests: as if this was found for the video. */
    fun knowForTest(uri: String, durationMs: Long, cuts: List<Long>) { synchronized(found) { found[key(uri, durationMs)] = cuts } }
}
