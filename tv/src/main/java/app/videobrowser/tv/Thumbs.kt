package app.videobrowser.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 🖼 Pictures of the phone's videos, in memory only (an LRU of about 24 MB): never written to the
 * TV's disk, and gone when the app is. Two are fetched at a time, as the phone makes two at once.
 *
 * The private area has its own instance ([secret]): each JPEG is zeroed once decoded, and [wipe]
 * blanks every picture's pixels before letting go of them (docs/DESK.md §8.13). [gone] hears of a
 * 404, which in the private area may mean the phone ended it.
 */
class Thumbs(
    private val link: PhoneLink,
    private val secret: Boolean = false,
    private val gone: () -> Unit = {},
) {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r -> Thread(r, "vbtv-thumbs").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var dead = false

    private fun key(mid: String, atMs: Long) = "$mid@$atMs"

    fun cached(mid: String, atMs: Long = -1): Bitmap? = cache.get(key(mid, atMs))

    /** Fetches now, on this thread (not the main one), keeping it in memory. Null when the phone has none. */
    fun fetch(mid: String, atMs: Long = -1): Bitmap? {
        cached(mid, atMs)?.let { return it }
        if (dead) return null
        val jpeg = runCatching { link.thumb(mid, atMs, gone = gone) }.getOrNull() ?: return null
        val bmp = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = secret })
        } finally {
            if (secret) jpeg.fill(0)
        } ?: return null
        if (dead) { blank(bmp); return null }
        cache.put(key(mid, atMs), bmp)
        return bmp
    }

    /** Shows [mid]'s picture in [view] when it comes, unless the view has moved on to another one meanwhile. */
    fun into(view: ImageView, mid: String, atMs: Long = -1) {
        val k = key(mid, atMs)
        view.tag = k
        val have = cache.get(k)
        view.setImageBitmap(have)
        if (have != null || dead) return
        try {
            pool.execute {
                val bmp = fetch(mid, atMs)
                main.post { if (view.tag == k && bmp != null && !dead) view.setImageBitmap(bmp) }
            }
        } catch (_: RejectedExecutionException) { }
    }

    fun clear() {
        dead = true
        cache.evictAll()
        pool.shutdownNow()
    }

    /** [clear], with every private picture's pixels blanked first: nothing of them is left to read. */
    fun wipe() {
        dead = true
        val all = cache.snapshot().values
        cache.evictAll()
        pool.shutdownNow()
        all.forEach(::blank)
    }

    private fun blank(b: Bitmap) {
        if (secret && b.isMutable && !b.isRecycled) runCatching { b.eraseColor(Color.TRANSPARENT) }
    }
}
