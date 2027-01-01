package app.videobrowser.player.player

import android.content.Context
import android.graphics.Bitmap
import android.media.FaceDetector
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 🎯 Where the action is in a small grey picture: faces first, else what moved since the last
 * look and the busy (detailed) parts, leaning to the middle. Plain numbers, so it can be tested.
 */
object FocusMath {
    /** A point in the picture (0..1 across and down) and how sure (0..1) the guess is. */
    data class Spot(val x: Float, val y: Float, val sure: Float)

    /** Grey levels (0..255) of an ARGB picture, [w] × [h]. */
    fun grey(argb: IntArray): IntArray = IntArray(argb.size) { i ->
        val c = argb[i]
        (((c shr 16) and 0xff) * 3 + ((c shr 8) and 0xff) * 6 + (c and 0xff)) / 10
    }

    /**
     * The middle of what matters in [now] ([w] × [h] grey levels), with [before] (the last look,
     * same size, or null): movement counts most, then detail; a pull to the middle keeps a calm
     * picture from wandering. Null when there's nothing to go by (a flat picture).
     */
    fun subject(now: IntArray, before: IntArray?, w: Int, h: Int): Spot? {
        if (w < 3 || h < 3 || now.size < w * h) return null
        val moved = before != null && before.size == now.size
        // Movement counts where something now stands out (not where it left): further from the picture's average than it was.
        val meanNow = now.average(); val meanBefore = if (moved) before!!.average() else 0.0
        var sum = 0.0; var sx = 0.0; var sy = 0.0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val edge = abs(now[i + 1] - now[i - 1]) + abs(now[i + w] - now[i - w])
            val motion = if (moved && abs(now[i] - meanNow) >= abs(before!![i] - meanBefore)) abs(now[i] - before[i]) else 0
            // Small differences are noise (compression, grain).
            var weight = max(0, edge - 12) + 4.0 * max(0, motion - 10)
            // Leaning to the middle: the edges of a picture are rarely what it's about.
            val cx = (x + 0.5) / w - 0.5; val cy = (y + 0.5) / h - 0.5
            weight *= 1.0 - 0.8 * (cx * cx + cy * cy)
            sum += weight; sx += weight * (x + 0.5); sy += weight * (y + 0.5)
        }
        if (sum < w * h * 0.5) return null
        val share = min(1.0, sum / (w * h * 40.0)).toFloat()
        return Spot((sx / sum / w).toFloat(), (sy / sum / h).toFloat(), share)
    }

    /** Faces found (their middles and eye distances, in picture pixels of [w] × [h]): the spot between them, biggest counting most. */
    fun faces(faces: List<Triple<Float, Float, Float>>, w: Int, h: Int): Spot? {
        if (faces.isEmpty() || w <= 0 || h <= 0) return null
        val total = faces.sumOf { it.third.toDouble() }
        if (total <= 0) return null
        // A face's middle is between the eyes; a little lower takes in the rest of it.
        val x = faces.sumOf { (it.first * it.third).toDouble() } / total
        val y = faces.sumOf { ((it.second + it.third * 0.4f) * it.third).toDouble() } / total
        return Spot((x / w).toFloat().coerceIn(0f, 1f), (y / h).toFloat().coerceIn(0f, 1f), 1f)
    }

    /** Where the view is headed: a sure guess counts fully, an unsure one moves it only part of the way. */
    fun aim(current: Float, spot: Float, sure: Float): Float = current + (spot - current) * (0.35f + 0.65f * sure.coerceIn(0f, 1f))

    /** One step of gliding from [from] to [to] (a frame of the animation). Close enough: there. */
    fun glide(from: Float, to: Float, rate: Float = 0.08f): Float = if (abs(to - from) < 0.002f) to else from + (to - from) * rate
}

/**
 * 🎯 Looks at the picture of one video about once a second, off the main thread, and says where
 * its action is ([onSpot], on the main thread). Only for videos on the phone: a frame from a PC
 * would have to come over the network again.
 */
class AutoFramer(private val context: Context, private val onSpot: (FocusMath.Spot) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var retriever: MediaMetadataRetriever? = null
    private var source: String? = null
    private var before: IntArray? = null
    @Volatile private var asked = 0

    /** Looks at [uri] at [timeMs] (in the video's own time). A new [uri] forgets the last look. */
    fun look(uri: String, timeMs: Long) {
        val w = worker ?: HandlerThread("autoframe").also { it.start(); thread = it }.let { Handler(it.looper) }.also { worker = it }
        val n = ++asked
        w.removeCallbacksAndMessages(null)
        w.post {
            val spot = runCatching { find(uri, timeMs) }.getOrNull()
            if (spot != null) main.post { if (n == asked) onSpot(spot) }
        }
    }

    private fun find(uri: String, timeMs: Long): FocusMath.Spot? {
        if (uri != source) {
            retriever?.release()
            retriever = MediaMetadataRetriever().apply { app.videobrowser.player.data.MediaOpener.setSource(this, context, uri) }
            source = uri
            before = null
        }
        val r = retriever ?: return null
        val frame = (if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, SIZE, SIZE)
            else r.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)?.let { b ->
                val k = SIZE.toFloat() / maxOf(b.width, b.height)
                if (k >= 1f) b else android.graphics.Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true).also { if (it !== b) b.recycle() }
            }) ?: return null
        try {
            faces(frame)?.let { before = null; return it }
            val w = frame.width; val h = frame.height
            val px = IntArray(w * h)
            frame.getPixels(px, 0, w, 0, 0, w, h)
            val g = FocusMath.grey(px)
            val spot = FocusMath.subject(g, before?.takeIf { it.size == g.size }, w, h)
            before = g
            return spot
        } finally {
            frame.recycle()
        }
    }

    /** Faces, on a copy the face finder can read (an even width, 565 colours). */
    private fun faces(frame: Bitmap): FocusMath.Spot? {
        val w = frame.width and 1.inv(); val h = frame.height
        if (w < 32 || h < 32) return null
        val b = Bitmap.createScaledBitmap(frame, w, h, false).copy(Bitmap.Config.RGB_565, false) ?: return null
        try {
            val found = arrayOfNulls<FaceDetector.Face>(4)
            val n = FaceDetector(w, h, found.size).findFaces(b, found)
            val pt = android.graphics.PointF()
            val list = (0 until n).mapNotNull { i ->
                val f = found[i] ?: return@mapNotNull null
                if (f.confidence() < 0.4f) return@mapNotNull null
                f.getMidPoint(pt)
                Triple(pt.x, pt.y, f.eyesDistance())
            }
            return FocusMath.faces(list, w, h)
        } finally {
            b.recycle()
        }
    }

    /** Lets go of the picture reader and its thread. */
    fun release() {
        asked++
        val r = retriever; val t = thread
        worker?.removeCallbacksAndMessages(null)
        worker?.post { runCatching { r?.release() }; t?.quitSafely() }
        retriever = null; source = null; worker = null; thread = null
    }

    companion object {
        /** The size of the picture looked at (the longer side, in pixels). */
        const val SIZE = 160
    }
}
