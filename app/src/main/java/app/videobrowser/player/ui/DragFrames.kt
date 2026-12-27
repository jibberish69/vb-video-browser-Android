package app.videobrowser.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import app.videobrowser.player.clips.TrimBar
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 👆 Pictures of a video while a finger drags across its tile in the library: read in the
 * background, the latest asked for first (older asks are dropped as the finger moves on), from one
 * reader kept open for the drag. The last few are kept, so going back is instant. One drag at a time.
 */
object DragFrames {
    private class Ask(val context: Context, val uri: String, val ms: Long, val w: Int, val h: Int, val gen: Int, val onFrame: (Bitmap) -> Unit)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-drag-frames").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var generation = 0
    private val wanted = AtomicReference<Ask?>()
    private val scheduled = AtomicBoolean(false)
    // Used on the worker thread only.
    private var reader: MediaMetadataRetriever? = null
    private var readerUri: String? = null
    private val kept = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** A drag starts: anything still coming for an earlier one is dropped. */
    fun begin() { generation++ }

    /** The picture at [ms] of [uri], [w]×[h] at most, given to [onFrame] on the main thread (unless the drag ended). */
    fun ask(context: Context, uri: String, ms: Long, w: Int, h: Int, onFrame: (Bitmap) -> Unit) {
        // 🖥 Only on the PC: no picture for every step of a finger.
        if (uri.startsWith(app.videobrowser.player.data.VideoRef.STORED_SCHEME)) return
        kept.get("$uri|$ms")?.let { onFrame(it); return }
        wanted.set(Ask(context.applicationContext, uri, ms, w, h, generation, onFrame))
        if (!scheduled.getAndSet(true)) worker.execute(loop)
    }

    /** The drag ended: nothing more is shown for it, and the reader is let go. */
    fun end() {
        generation++
        wanted.set(null)
        worker.execute { release() }
    }

    private val loop: Runnable = Runnable {
        while (true) {
            val a = wanted.getAndSet(null) ?: break
            if (a.gen != generation) continue
            val bmp = runCatching { frame(a) }.getOrNull() ?: continue
            kept.put("${a.uri}|${a.ms}", bmp)
            main.post { if (a.gen == generation) a.onFrame(bmp) }
        }
        scheduled.set(false)
        // Asked for again just as it finished: go round once more.
        if (wanted.get() != null && !scheduled.getAndSet(true)) worker.execute(loopAgain)
    }

    private val loopAgain = Runnable { loop.run() }

    private fun frame(a: Ask): Bitmap? {
        if (a.uri != readerUri) {
            release()
            val r = MediaMetadataRetriever()
            app.videobrowser.player.data.MediaOpener.setSource(r, a.context, a.uri)
            reader = r
            readerUri = a.uri
        }
        val r = reader ?: return null
        val us = a.ms * 1000
        return if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, a.w, a.h)
        else r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { TrimBar.small(it, a.w, a.h) }
    }

    private fun release() {
        runCatching { reader?.release() }
        reader = null
        readerUri = null
    }
}
