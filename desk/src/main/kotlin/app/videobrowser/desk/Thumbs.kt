package app.videobrowser.desk

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

/**
 * 🖼 Pictures of the phone's videos from `/v1/thumb`, kept in memory only (the last [MAX] shown),
 * fetched 2 at a time (the phone makes 2 at once and says busy past that).
 */
class Thumbs(private val client: PhoneClient) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(2)
    private val cache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > MAX
    }

    /** [mid]'s picture at [atMs] (-1: its poster), or null when the phone has none. */
    suspend fun get(mid: String, w: Int = 320, atMs: Long = -1): ImageBitmap? {
        val key = "$mid@$w@$atMs"
        synchronized(cache) { cache[key] }?.let { return it }
        val img = withContext(io) {
            runCatching { client.thumb(mid, atMs, w)?.let { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() } }.getOrNull()
        } ?: return null
        synchronized(cache) { cache[key] = img }
        return img
    }

    fun clear() = synchronized(cache) { cache.clear() }

    private companion object { const val MAX = 400 }
}
