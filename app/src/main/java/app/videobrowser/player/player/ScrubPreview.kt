package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import app.videobrowser.player.R
import app.videobrowser.player.clips.TrimBar
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.text
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 🎯 While the seek bar is dragged: a picture of where it's at, the time, and how fine the
 * scrubbing is. Pictures are made in the background, the latest asked for first (older asks are
 * dropped), from one reader kept open for the drag; kept in memory only.
 */
@SuppressLint("ViewConstructor")
class ScrubPreview(context: Context) : LinearLayout(context) {
    val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(context.color(R.color.surface2))
    }
    val label = context.text("", 13f, R.color.text, bold = true).apply { gravity = Gravity.CENTER }
    val hint = context.text("", 11f, R.color.gold).apply { gravity = Gravity.CENTER }

    @Volatile private var generation = 0
    private val wanted = AtomicReference<Pair<String, Long>?>()
    private val scheduled = AtomicBoolean(false)
    private var reader: MediaMetadataRetriever? = null
    private var readerUri: String? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundResource(R.drawable.bubble_bg)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(image, lp(dp(160), dp(90)))
        addView(label, lp(WRAP, WRAP))
        addView(hint, lp(WRAP, WRAP))
        visibility = GONE
    }

    /** A drag starts: the picture fits the tile ([maxWidth] at most). */
    fun begin(maxWidth: Int) {
        generation++
        val w = minOf(dp(160), (maxWidth * 0.6f).toInt()).coerceAtLeast(dp(80))
        image.layoutParams = lp(w, w * 9 / 16)
        image.setImageBitmap(null)
        hint.text = ""
        hint.visibility = GONE
        visibility = VISIBLE
    }

    /** At [ms] in the file [uri] (null: no picture, a link to the PC say), showing [time]. */
    fun at(uri: String?, ms: Long, time: String) {
        label.text = time
        if (uri == null || uri.startsWith("http")) return
        wanted.set(uri to ms)
        if (!scheduled.getAndSet(true)) worker.execute(loop)
    }

    fun fineness(f: Float) {
        hint.text = ScrubMath.label(f)
        hint.visibility = if (hint.text.isEmpty()) GONE else VISIBLE
    }

    /** The drag ended: hidden, and the reader let go. */
    fun end() {
        generation++
        wanted.set(null)
        visibility = GONE
        image.setImageBitmap(null)
        worker.execute { release() }
    }

    private val loop: Runnable = Runnable {
        while (true) {
            val w = wanted.getAndSet(null) ?: break
            val gen = generation
            val bmp = runCatching { frame(w.first, w.second) }.getOrNull() ?: continue
            post { if (gen == generation && visibility == VISIBLE) image.setImageBitmap(bmp) }
        }
        scheduled.set(false)
        // Asked for again just as it finished: go round once more.
        if (wanted.get() != null && !scheduled.getAndSet(true)) rearm()
    }

    private fun rearm() { worker.execute(loop) }

    private fun frame(uri: String, ms: Long): Bitmap? {
        if (uri != readerUri) {
            release()
            val r = MediaMetadataRetriever()
            val p = Uri.parse(uri)
            if (p.scheme == "file") r.setDataSource(p.path) else r.setDataSource(context.applicationContext, p)
            reader = r
            readerUri = uri
        }
        val r = reader ?: return null
        val w = dp(160); val h = dp(90)
        return if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
        else r.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { TrimBar.small(it, w, h) }
    }

    private fun release() {
        runCatching { reader?.release() }
        reader = null
        readerUri = null
    }

    private companion object {
        /** One drag at a time, so one thread for every tile's previews. */
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-scrub-frames").apply { isDaemon = true } }
    }
}
