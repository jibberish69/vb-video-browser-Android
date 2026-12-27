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
 * blanks every picture's pixels before letting go of them (docs/DESK.md §8.13). That covers every
 * picture decoded, not only those still in the LRU: one the LRU let go of is kept (it may still
 * be on a tile) until it is blanked, either at the wipe or once more than [retiredBytes] of them
 * pile up and it is on no tile any more. [gone] hears of a 404, which in the private area may mean
 * the phone ended it; [fetched] hears of each picture the phone sent.
 */
class Thumbs internal constructor(
    private val link: PhoneLink,
    private val secret: Boolean = false,
    private val gone: () -> Unit = {},
    private val fetched: () -> Unit = {},
    maxBytes: Int = 24 * 1024 * 1024,
    private val retiredBytes: Int = 24 * 1024 * 1024,
) {
    /** Guards [dead], putting into the cache, [retired] and [shown]: a wipe never misses a picture. */
    private val lock = Any()
    private val cache = object : LruCache<String, Bitmap>(maxBytes) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (secret && oldValue !== newValue) synchronized(lock) { retired.addLast(oldValue) }
        }
    }
    /** 🔒 Private pictures the LRU let go of, oldest first, still to be blanked. */
    private val retired = ArrayDeque<Bitmap>()
    /** 🔒 The picture each tile shows now (main thread writes; weak, so a dropped tile is let go). */
    private val shown = java.util.WeakHashMap<ImageView, Bitmap>()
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
        fetched()
        val bmp = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = secret })
        } finally {
            if (secret) jpeg.fill(0)
        } ?: return null
        val k = key(mid, atMs)
        synchronized(lock) {
            // Locked meanwhile: this one never reaches a tile.
            if (dead) { blank(bmp); return null }
            // Fetched twice at once (a tile bound again): keep the first, blank this one.
            cache.get(k)?.let { if (secret) { blank(bmp); return it } }
            cache.put(k, bmp)
            trimRetired()
        }
        return bmp
    }

    /** Shows [mid]'s picture in [view] when it comes, unless the view has moved on to another one meanwhile. */
    fun into(view: ImageView, mid: String, atMs: Long = -1) {
        val k = key(mid, atMs)
        view.tag = k
        val have = cache.get(k)
        show(view, have)
        if (have != null || dead) return
        try {
            pool.execute {
                val bmp = fetch(mid, atMs)
                main.post { if (view.tag == k && bmp != null && !dead) show(view, bmp) }
            }
        } catch (_: RejectedExecutionException) { }
    }

    private fun show(view: ImageView, bmp: Bitmap?) {
        if (secret) synchronized(lock) {
            if (dead && bmp != null) return
            if (bmp == null) shown.remove(view) else shown[view] = bmp
        }
        view.setImageBitmap(bmp)
    }

    fun clear() {
        dead = true
        cache.evictAll()
        pool.shutdownNow()
    }

    /** [clear], with every private picture's pixels blanked first: nothing of them is left to read. */
    fun wipe() {
        val all = synchronized(lock) {
            dead = true
            // Every cached picture goes to [retired] on the way out (entryRemoved).
            cache.evictAll()
            val all = retired.toList()
            retired.clear()
            shown.clear()
            all
        }
        pool.shutdownNow()
        all.forEach(::blank)
    }

    /** Over [retiredBytes] of let-go pictures: blank the oldest ones no tile shows (holding [lock]). */
    private fun trimRetired() {
        if (!secret) return
        var bytes = retired.sumOf { it.byteCount.toLong() }
        if (bytes <= retiredBytes) return
        val onTiles = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Bitmap, Boolean>()).apply { addAll(shown.values) }
        val it = retired.iterator()
        while (bytes > retiredBytes && it.hasNext()) {
            val b = it.next()
            if (b in onTiles) continue
            bytes -= b.byteCount
            it.remove()
            blank(b)
        }
    }

    /** For tests: how many let-go private pictures wait to be blanked. */
    internal fun retiredCount(): Int = synchronized(lock) { retired.size }

    private fun blank(b: Bitmap) {
        if (secret && b.isMutable && !b.isRecycled) runCatching { b.eraseColor(Color.TRANSPARENT) }
    }
}
