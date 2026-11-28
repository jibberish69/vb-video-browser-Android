package app.videobrowser.player.edits

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.Frames
import app.videobrowser.player.player.GifEncoder
import java.io.File

/**
 * 🖼 Saves an edit as a GIF: a short, silent picture that loops, which any app shows. Pictures are
 * taken from each part as VB Player shows it (zoomed in, in its shape, turned, mirrored, at its
 * speed, with the edit's fades), fitted in the GIF's size with black bars if a part's shape
 * differs. Runs on a thread of its own; [Listener] answers on the main thread.
 */
class GifMaker(private val context: Context) : Maker {
    interface Listener {
        fun onDone()
        fun onError(message: String)
    }

    @Volatile private var done = 0
    @Volatile private var total = 0
    @Volatile private var stopped = false
    private val main = Handler(Looper.getMainLooper())

    override fun progress(): Int = if (total > 0) (done * 100 / total).coerceIn(0, 99) else -1

    override fun cancel() { stopped = true }

    /** Starts making [out] from [e], [size] big, at [quality] (how many pictures a second). */
    fun start(e: Edit, size: Pair<Int, Int>, quality: Int, out: File, listener: Listener) {
        Thread {
            val error = runCatching { make(e, size, quality, out) }.exceptionOrNull()
            if (error != null || stopped) out.delete()
            main.post {
                if (stopped) return@post
                if (error == null) listener.onDone()
                else listener.onError(error.message ?: error.javaClass.simpleName)
            }
        }.apply { name = "vb-gif"; start() }
    }

    internal fun make(e: Edit, size: Pair<Int, Int>, quality: Int, out: File) {
        val (w, h) = size
        val delay = ExportPlan.gifDelayCs(quality)
        val step = delay * 10L
        val totalMs = EditPlan.totalMs(e.parts)
        total = ExportPlan.gifFrames(totalMs, quality)
        val readers = HashMap<String, MediaMetadataRetriever>()
        val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val shade = Paint()
        val px = IntArray(w * h)
        // Pictures each part was asked for, and how many of them could be read.
        val asked = IntArray(e.parts.size)
        val readOk = IntArray(e.parts.size)
        try {
            out.parentFile?.mkdirs()
            out.outputStream().buffered(256 * 1024).use { stream ->
                val gif = GifEncoder(stream, w, h)
                var last: Bitmap? = null
                var lastPart = -1
                for (n in 0 until total) {
                    if (stopped) throw InterruptedException("cancelled")
                    val at = n * step
                    val (i, offset) = place(e, at)
                    val p = e.parts[i]
                    // A stand-in for a picture that can't be read is only ever one of this part's own.
                    if (i != lastPart) { last = null; lastPart = i }
                    asked[i]++
                    val r = readers.getOrPut(p.video.uri) { open(p.video.uri) }
                    val sourceMs = p.start + (offset * p.speed.coerceIn(0.1f, 16f)).toLong()
                    // Zoomed in: a bigger picture read, so the part shown keeps its detail. The zoom
                    // is of the picture as shown (in its shape, turned), as when saving a video.
                    val zoom = p.zoom?.takeIf { it.isZoomed }
                    val box = (maxOf(w, h) * (zoom?.s ?: 1f).coerceIn(1f, 4f)).toInt()
                    val got = read(r, sourceMs.coerceAtMost(p.end - 1).coerceAtLeast(p.start), box, box)
                        ?.let { Frames.applyLook(it, Store.look(p.video.key)) }
                        ?.let { b -> zoom?.let { Frames.crop(b, it) } ?: b }
                    if (got != null) readOk[i]++
                    val picture = got ?: last
                    canvas.drawColor(Color.BLACK)
                    if (picture != null) {
                        // Fitted in, in the middle.
                        val s = minOf(w.toFloat() / picture.width, h.toFloat() / picture.height)
                        val dw = picture.width * s; val dh = picture.height * s
                        canvas.drawBitmap(picture, null, RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), paint)
                    }
                    last = picture
                    val level = EditPlan.fadeLevel(i, e.parts.size, offset, EditPlan.playMs(p), e.fadeMs)
                    if (level < 1f) {
                        shade.color = Color.argb(((1f - level) * 255).toInt(), 0, 0, 0)
                        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), shade)
                    }
                    frame.getPixels(px, 0, w, 0, 0, w, h)
                    gif.add(px, delay)
                    done = n + 1
                }
                gif.finish()
            }
            // A part none of whose pictures could be read: not saved as if it were fine.
            GifPlan.unreadPart(asked, readOk)?.let { i ->
                throw IllegalStateException(if (readOk.sum() == 0) "no pictures could be read from the videos in it" else "part ${i + 1}'s pictures couldn't be read")
            }
        } finally {
            readers.values.forEach { runCatching { it.release() } }
            frame.recycle()
        }
    }

    /** Which part plays at [atMs] into the edit, and how far into it (as it plays). */
    private fun place(e: Edit, atMs: Long): Pair<Int, Long> {
        var t = atMs
        for ((i, p) in e.parts.withIndex()) {
            val len = EditPlan.playMs(p)
            if (t < len || i == e.parts.lastIndex) return i to t.coerceIn(0, maxOf(0, len - 1))
            t -= len
        }
        return 0 to 0
    }

    private fun open(uri: String): MediaMetadataRetriever {
        val r = MediaMetadataRetriever()
        val u = Uri.parse(uri)
        when (u.scheme) {
            "file" -> r.setDataSource(u.path)
            "http", "https" -> r.setDataSource(uri, HashMap())
            else -> r.setDataSource(context, u)
        }
        return r
    }

    private fun read(r: MediaMetadataRetriever, ms: Long, w: Int, h: Int): Bitmap? = runCatching {
        val us = ms * 1000
        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, w.coerceAtMost(1920), h.coerceAtMost(1920))
        else r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
    }.getOrNull()
}

/** 🖼 Checks on a GIF once its pictures are taken. */
internal object GifPlan {
    /** The first part asked for pictures that gave none ([asked] and [read]: per part), or null. */
    fun unreadPart(asked: IntArray, read: IntArray): Int? = asked.indices.firstOrNull { asked[it] > 0 && read[it] == 0 }
}
