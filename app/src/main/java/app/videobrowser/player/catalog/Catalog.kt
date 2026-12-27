package app.videobrowser.player.catalog

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.VideoRef
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 🔎 The scene catalog: what was found in each video (one look per second), kept in VB Player's
 * own storage so a video is only scanned once. Scans run one at a time in the background.
 */
object Catalog {
    /** Frames of one video, one at a time (the phone's own reader; tests put a stand-in here). */
    interface Frames : AutoCloseable {
        fun at(ms: Long): Bitmap?
    }

    class Scan(val key: String) {
        @Volatile var progress = 0f
        @Volatile var cancelled = false
        @Volatile var looks: List<CatalogMath.Look>? = null
        @Volatile var failed: String? = null
        val done get() = looks != null || failed != null
        /** Everyone following this scan (a second screen asking for the same video joins in). Main thread only. */
        internal val watchers = ArrayList<(Scan) -> Unit>()
        /** Watchers already told it's done: each hears that once, however the posts land. */
        private val toldDone = HashSet<(Scan) -> Unit>()
        internal fun tell() { watchers.toList().forEach { tell(it) } }
        internal fun tell(w: (Scan) -> Unit) {
            if (done && !toldDone.add(w)) return
            w(this)
        }
    }

    @Volatile internal var detector: (Context) -> Detector = { OnnxDetector(CatalogModel.file(it)) }
    @Volatile internal var frames: (Context, VideoRef) -> Frames = { c, r -> RetrieverFrames(c, r) }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-catalog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile var current: Scan? = null
        private set

    private fun dir(c: Context) = File(c.filesDir, "catalog")
    private fun file(c: Context, key: String) = File(dir(c), sha(key) + ".txt")
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    /** Read once, then kept (the seek bar asks each time the controls show). */
    private val read = java.util.concurrent.ConcurrentHashMap<String, List<CatalogMath.Look>>()
    /** Videos known not to be looked through yet (the player asks several times a second). */
    private val notYet = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** What was found in the video [key] (null: not scanned yet). */
    fun looks(c: Context, key: String): List<CatalogMath.Look>? = read[key] ?: if (key in notYet) null else runCatching {
        val f = file(c, key)
        if (!f.exists()) { notYet += key; return null }
        f.readLines().mapNotNull { line ->
            val p = line.split(',')
            if (p.size < 5) null else CatalogMath.Look(p[0].toLong(), p[1].toFloat(), p[2].toFloat(), p[3].toFloat(), p[4] == "1")
        }.also { read[key] = it }
    }.getOrNull()

    fun save(c: Context, key: String, looks: List<CatalogMath.Look>) {
        dir(c).mkdirs()
        val tmp = File(dir(c), sha(key) + ".part")
        tmp.writeText(looks.joinToString("\n") { "${it.atMs},${it.nudity},${it.genitals},${it.hips},${if (it.faceOnly) 1 else 0}" })
        tmp.renameTo(file(c, key))
        read[key] = looks
        notYet -= key
    }

    /** The video's stretches (action, breaks, close-ups), if it was scanned. */
    fun stretches(c: Context, ref: VideoRef): List<CatalogMath.Stretch>? =
        looks(c, ref.key)?.let { l ->
            // At the interval the looks were really taken at (longer videos are looked at less often).
            val step = if (l.size >= 2) (l[1].atMs - l[0].atMs).coerceAtLeast(1) else CatalogMath.step(ref.durationMs)
            CatalogMath.stretches(l, ref.durationMs.coerceAtLeast((l.lastOrNull()?.atMs ?: 0) + step), stepMs = step)
        }

    /** Forgets what was found (the video was deleted, or is to be scanned again). */
    fun forget(c: Context, key: String) { read.remove(key); notYet -= key; file(c, key).delete() }

    /**
     * ✏ The video [from] was renamed or moved to [to]: what was found in it follows it (unless the
     * video it now is was looked through itself). Main thread, as [Store.relocate]'s listeners are.
     */
    fun relocate(c: Context, from: String, to: String) {
        if (from == to) return
        val old = file(c, from)
        if (!old.exists() || file(c, to).exists()) return
        if (!old.renameTo(file(c, to))) return
        read.remove(from)?.let { read[to] = it }
        notYet -= to
        notYet += from
    }

    /** One look per [stepMs] through [ref]; [onChange] runs on the main thread as it goes and when done. */
    fun scan(c: Context, ref: VideoRef, onChange: (Scan) -> Unit): Scan {
        current?.takeIf { it.key == ref.key && !it.done && !it.cancelled }?.let { running ->
            running.watchers += onChange
            main.post { if (onChange in running.watchers) running.tell(onChange) }
            return running
        }
        current?.cancelled = true
        val scan = Scan(ref.key)
        scan.watchers += onChange
        current = scan
        val app = c.applicationContext
        worker.execute {
            var lastTold = 0L
            try {
                // 🖥 Only on the PC: not looked through (a picture every second would be read over the network).
                if (ref.isStored) throw StoredUnavailable()
                detector(app).use { d ->
                    frames(app, ref).use { f ->
                        val duration = ref.durationMs
                        val step = CatalogMath.step(duration)
                        // Rounded up: a last partial interval is looked at too (just before the end).
                        val n = ((duration + step - 1) / step).toInt().coerceAtLeast(1)
                        val out = ArrayList<CatalogMath.Look>(n)
                        for (i in 0 until n) {
                            // Stopped (by its owner, or for another video): it ends here, and its watchers hear so.
                            if (scan.cancelled) { scan.failed = STOPPED; return@execute }
                            val at = minOf(i * step, (duration - 200).coerceAtLeast(0))
                            f.at(at)?.let { frame -> out += CatalogMath.look(at, d.regions(frame, at)) }
                            scan.progress = (i + 1f) / n
                            val now = System.currentTimeMillis()
                            if (now - lastTold > 300) { lastTold = now; main.post { scan.tell() } }
                        }
                        if (out.isEmpty()) throw IllegalStateException("No pictures could be read from this video")
                        save(app, ref.key, out)
                        scan.looks = out
                    }
                }
            } catch (e: Throwable) {
                scan.failed = e.message ?: "The scan stopped"
            } finally {
                scan.progress = 1f
                main.post { scan.tell() }
            }
        }
        return scan
    }

    fun cancel() { current?.cancelled = true }

    /** What a scan that was stopped before the end says (it's [Scan.done], with nothing saved). */
    const val STOPPED = "Stopped"

    /** The phone's own frame reader: the picture at a time, small (it's only looked at, not shown). */
    private class RetrieverFrames(c: Context, ref: VideoRef) : Frames {
        private val r = MediaMetadataRetriever().apply { app.videobrowser.player.data.MediaOpener.setSource(this, c, ref.uri) }

        override fun at(ms: Long): Bitmap? {
            val size = CatalogMath.SIZE
            return if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, size, size)
            else r.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)?.let { b ->
                val k = size.toFloat() / maxOf(b.width, b.height)
                if (k >= 1f) b else Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true).also { if (it !== b) b.recycle() }
            }
        }

        override fun close() { runCatching { r.release() } }
    }
}
