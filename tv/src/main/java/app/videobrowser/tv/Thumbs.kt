package app.videobrowser.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 🖼 Pictures of the phone's videos, in memory only (an LRU of about 24 MB): never written to the
 * TV's disk, and gone when the app is. Two are fetched at a time, as the phone makes two at once.
 */
class Thumbs(private val link: PhoneLink) {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r -> Thread(r, "vbtv-thumbs").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private fun key(mid: String, atMs: Long) = "$mid@$atMs"

    fun cached(mid: String, atMs: Long = -1): Bitmap? = cache.get(key(mid, atMs))

    /** Fetches now, on this thread (not the main one), keeping it in memory. Null when the phone has none. */
    fun fetch(mid: String, atMs: Long = -1): Bitmap? {
        cached(mid, atMs)?.let { return it }
        val jpeg = runCatching { link.thumb(mid, atMs) }.getOrNull() ?: return null
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        cache.put(key(mid, atMs), bmp)
        return bmp
    }

    /** Shows [mid]'s picture in [view] when it comes, unless the view has moved on to another one meanwhile. */
    fun into(view: ImageView, mid: String, atMs: Long = -1) {
        val k = key(mid, atMs)
        view.tag = k
        val have = cache.get(k)
        view.setImageBitmap(have)
        if (have != null) return
        pool.execute {
            val bmp = fetch(mid, atMs)
            main.post { if (view.tag == k && bmp != null) view.setImageBitmap(bmp) }
        }
    }

    fun clear() {
        cache.evictAll()
        pool.shutdownNow()
    }
}
