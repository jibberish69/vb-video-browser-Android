package app.videobrowser.desk.clip

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.PrivateMirror
import app.videobrowser.player.desk.DeskMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException

/**
 * 🎞 The [COUNT] pictures under the video (ROADMAP-5 §4.1), each from the middle of its part of
 * the [durationMs]-long video. They come one at a time from `/v1/thumb` as background requests
 * (`X-VB-Bg: 1`, §1.9), so they never keep the private area open, never crowd out the pictures
 * the owner is waiting for, and the whole strip fills in coarsely first ([order]). In memory only;
 * [wipe] erases them.
 */
class Filmstrip(
    val durationMs: Long,
    /** The JPEG at a time, or null when there is none; [IOException] when the phone can't be asked. Blocks. */
    private val fetch: (atMs: Long) -> ByteArray?,
    private val decode: (ByteArray) -> ImageBitmap? = PrivateMirror::decodeJpeg,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The pictures here so far, by place (0 until [COUNT]). */
    private val pictures = mutableStateMapOf<Int, ImageBitmap>()
    @Volatile private var dead = false

    operator fun get(i: Int): ImageBitmap? = pictures[i]
    val size: Int get() = pictures.size

    /** Fetches what's missing; call it on the window's thread, cancel it when the strip goes. */
    suspend fun load() {
        var failures = 0
        for (i in order(COUNT)) {
            if (dead) return
            if (pictures[i] != null) continue
            val img = try {
                runInterruptible(io) {
                    fetch(timeOf(i, durationMs))?.let { jpeg -> try { runCatching { decode(jpeg) }.getOrNull() } finally { jpeg.fill(0) } }
                }.also { failures = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The phone is away: not one try after another for all of them.
                if (++failures >= MAX_FAILURES) return
                null
            } ?: continue
            // Locked while it was on its way.
            if (dead) { erase(img); return }
            pictures[i] = img
        }
    }

    fun wipe() {
        dead = true
        for (p in pictures.values.toList()) erase(p)
        pictures.clear()
    }

    companion object {
        const val COUNT = 40
        const val WIDTH = 160
        const val MAX_FAILURES = 3
        private const val TRIES = 5

        /** The time of picture [i]: the middle of its part. */
        fun timeOf(i: Int, durationMs: Long): Long = durationMs * (2L * i + 1) / (2L * COUNT)

        /** Every place once, spread out first: 0, 32, 16, 8, 24, … */
        fun order(n: Int): List<Int> {
            val out = LinkedHashSet<Int>()
            var step = Integer.highestOneBit(n.coerceAtLeast(1))
            while (step > 0) { for (i in 0 until n step step) out += i; step /= 2 }
            return out.toList()
        }

        /**
         * `/v1/thumb` for a strip through [get] (a path → its answer, sent as a background
         * request). The phone makes two pictures at once and says busy past that: asked again.
         */
        fun thumb(mid: String, atMs: Long, get: (path: String) -> PhoneClient.Answer): ByteArray? {
            require(DeskMath.validMid(mid))
            repeat(TRIES) {
                val a = get("/v1/thumb/$mid?atMs=$atMs&w=$WIDTH")
                when (a.status) {
                    200 -> return a.body
                    503, 429 -> Thread.sleep((a.header("retry-after")?.trim()?.toLongOrNull() ?: 1).coerceIn(1, 10) * 1000)
                    else -> return null
                }
            }
            return null
        }

        private fun erase(i: ImageBitmap) { runCatching { i.asSkiaBitmap().erase(0) } }
    }
}
