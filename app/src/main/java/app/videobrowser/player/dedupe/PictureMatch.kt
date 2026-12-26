package app.videobrowser.player.dedupe

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.VideoRef
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 🖼 Whether one picture is another one only made smaller and saved again, with nothing drawn on it,
 * covered or recoloured (docs/ROADMAP-5.md §7). [PHashMath] says that two videos show the same;
 * this says, before one is deleted, that it shows nothing the other doesn't.
 *
 * Each picture is averaged onto [W] × [H] cells. (Not the small pictures of [FrameSource]: Android
 * makes those by picking a few pixels, so on a 4K video a whole word can lie between them.) Two
 * cells may be as far apart as a true copy's are, which depends on how much detail is around them in
 * the original: little in a clear sky, more in a wood. The same again on cells twice and four times as large.
 *
 * Measured with ffmpeg copies of five made-up flights in 1080p (the most a cell was off, 1 being the
 * limit): 720p at ordinary quality 0.3 to 0.9, as H.265 0.5 to 0.8, with grain 0.75 to 1.1, full for
 * limited range or BT.601 for BT.709 0.4 to 0.8. Turned down though true: very low bit rates, wrongly
 * marked colours, HDR made SDR, black bars. Found in every single look: white text from 10 pixels
 * high (of 1080), half see-through from 32, a plain square of 6. What can still pass: a dot of 4
 * pixels, text of 6 to 8, half see-through up to about 18, and grey up to about 28 on ground of the
 * same grey. The longer such text shows, over other ground each second, the sooner it is found.
 */
internal object PictureMatch {
    const val W = 192
    const val H = 108

    /** At cells of each size: this far apart always passes, more by this part of the detail around, but never more than the last. */
    private val LIMITS = listOf(Triple(14f, 0.35f, 38f), Triple(8f, 0.3f, 20f), Triple(5f, 0.25f, 10f))
    /** How much of the original's colour a copy may have. */
    private val COLOUR = 0.85..1.17
    /** With less colour than this (squared) in the original, nothing can be said of it. */
    private const val GREY = 4.0

    /** Pictures of one video, as [Cells.done]. Null: can't be read. */
    interface Source : AutoCloseable {
        fun at(ms: Long): FloatArray?
        override fun close() {}
    }

    /** For tests: how a video is opened. */
    @Volatile var open: (Context, VideoRef) -> Source = { c, v -> Phone(c, v) }

    /** A [w] × [h] picture on its way to [W] × [H] cells: each one the average of all that lies in it. */
    class Cells(private val w: Int, private val h: Int) {
        private val sum = FloatArray(W * H * 3)
        private val row = FloatArray(W * 3)

        /** The [y]th line, as ARGB pixels in [px] from [at] on. */
        fun line(y: Int, px: IntArray, at: Int) {
            row.fill(0f)
            val sx = w.toFloat() / W
            for (x in 0 until W) {
                val a = x * sx
                val b = (x + 1) * sx
                var r = 0f; var g = 0f; var u = 0f
                for (i in a.toInt() until minOf(w, ceil(b).toInt())) {
                    val part = minOf(b, i + 1f) - maxOf(a, i.toFloat())
                    val p = px[at + i]
                    r += part * (p shr 16 and 255); g += part * (p shr 8 and 255); u += part * (p and 255)
                }
                row[x * 3] = r / sx; row[x * 3 + 1] = g / sx; row[x * 3 + 2] = u / sx
            }
            val sy = h.toFloat() / H
            for (c in (y / sy).toInt()..minOf(H - 1, ((y + 1) / sy).toInt())) {
                val part = (minOf((c + 1) * sy, y + 1f) - maxOf(c * sy, y.toFloat())) / sy
                if (part > 0) for (i in row.indices) sum[c * W * 3 + i] += part * row[i]
            }
        }

        /** Red, green and blue of each cell, line by line. */
        fun done(): FloatArray = sum
    }

    /** [copy] shows only what [original] does. */
    fun same(copy: FloatArray, original: FloatArray): Boolean = off(copy, original) <= 1f

    /** How far the cell that is furthest off is from the original's: up to 1 for a true copy. */
    fun off(copy: FloatArray, original: FloatArray): Float {
        var a = copy; var b = original; var w = W; var h = H
        var most = 0f
        for ((i, l) in LIMITS.withIndex()) {
            if (i > 0) { a = halve(a, w, h); b = halve(b, w, h); w /= 2; h /= 2 }
            most = maxOf(most, furthest(a, b, w, h, l))
        }
        return if (recoloured(a, b)) maxOf(most, 2f) else most
    }

    private fun furthest(a: FloatArray, b: FloatArray, w: Int, h: Int, l: Triple<Float, Float, Float>): Float {
        var most = 0f
        for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
            val d = abs(a[(y * w + x) * 3 + c] - b[(y * w + x) * 3 + c])
            if (d <= l.first * most) continue
            var lo = Float.MAX_VALUE; var hi = 0f
            for (j in maxOf(0, y - 1)..minOf(h - 1, y + 1)) for (i in maxOf(0, x - 1)..minOf(w - 1, x + 1)) {
                val v = b[(j * w + i) * 3 + c]
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            most = maxOf(most, d / minOf(l.first + l.second * (hi - lo), l.third))
        }
        return most
    }

    /** Four cells to one. */
    private fun halve(a: FloatArray, w: Int, h: Int) = FloatArray(w / 2 * (h / 2) * 3) { k ->
        val c = k % 3; val x = k / 3 % (w / 2) * 2; val y = k / 3 / (w / 2) * 2
        (a[(y * w + x) * 3 + c] + a[(y * w + x + 1) * 3 + c] + a[((y + 1) * w + x) * 3 + c] + a[((y + 1) * w + x + 1) * 3 + c]) / 4
    }

    /** Black and white, paler or stronger colours: too little for any one cell of a dark picture, but the same all over. */
    private fun recoloured(a: FloatArray, b: FloatArray): Boolean {
        var ab = 0.0; var bb = 0.0
        for (i in a.indices step 3) {
            val ga = (a[i] + a[i + 1] + a[i + 2]) / 3; val gb = (b[i] + b[i + 1] + b[i + 2]) / 3
            for (c in 0..2) { ab += (a[i + c] - ga).toDouble() * (b[i + c] - gb); bb += (b[i + c] - gb).toDouble() * (b[i + c] - gb) }
        }
        return bb / (a.size / 3) >= GREY && ab / bb !in COLOUR
    }

    /** Android's own reader: each picture at its full size, one at a time. Throws when the video can't be opened. */
    private class Phone(c: Context, v: VideoRef) : Source {
        private val r = MediaMetadataRetriever()

        init {
            try {
                check(v.onPhone)
                MediaOpener.setSource(r, c, v.uri)
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        override fun at(ms: Long): FloatArray? = try {
            r.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)?.let(::cells)
        } catch (_: OutOfMemoryError) {
            null
        }

        private fun cells(b: Bitmap): FloatArray? {
            // (Pixels that only the graphics chip has can't be read one by one.)
            val m = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false).also { b.recycle() } else b
            try {
                val out = Cells(m.width, m.height)
                val px = IntArray(m.width * LINES)
                for (y in 0 until m.height step LINES) {
                    val n = minOf(LINES, m.height - y)
                    m.getPixels(px, 0, m.width, 0, y, m.width, n)
                    for (i in 0 until n) out.line(y + i, px, i * m.width)
                }
                return out.done()
            } finally {
                m.recycle()
            }
        }

        override fun close() { runCatching { r.release() } }
    }

    private const val LINES = 16

    fun resetForTest() { open = { c, v -> Phone(c, v) } }
}
