package app.videobrowser.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import app.videobrowser.player.data.VideoRef
import java.util.concurrent.Executors

/** Picture tiles: the phone's own thumbnails for videos, and a real frame for clips. */
object ThumbLoader {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val failed = HashSet<String>()

    /** Shows the thumbnail for a video (atMs < 0) or the frame at atMs (clips). */
    fun load(view: ImageView, ref: VideoRef, atMs: Long = -1) {
        val key = ref.uri + "@" + atMs
        view.tag = key
        cache.get(key)?.let { view.animate().cancel(); view.alpha = 1f; view.setImageBitmap(it); return }
        view.setImageDrawable(null)
        if (ref.isRemote || key in failed) return
        val ctx = view.context.applicationContext
        pool.execute {
            val bmp = runCatching { if (atMs >= 0 && !ref.isStored) frame(ctx, ref, atMs) else thumb(ctx, ref) }.getOrNull()
            main.post {
                // 🖥 A stored video's picture may be kept later: asked for again next time.
                if (bmp == null) { if (!ref.isStored) failed += key } else cache.put(key, bmp)
                if (view.tag == key && bmp != null) {
                    view.setImageBitmap(bmp)
                    // ✨ Loaded just now: it fades in rather than popping up.
                    if (app.videobrowser.player.util.Motion.on) {
                        view.alpha = 0f
                        view.animate().alpha(1f).setDuration(160).start()
                    }
                }
            }
        }
    }

    /** 🧩 A small picture of [ref] (for the home-screen widget), read now: call off the main thread. */
    fun small(ctx: Context, ref: VideoRef): Bitmap? = thumb(ctx, ref)?.let { b ->
        if (b.width <= 192) b else Bitmap.createScaledBitmap(b, 192, maxOf(1, b.height * 192 / b.width), true)
    }

    /** 🖥 The picture to keep of a public video before its file here goes ([app.videobrowser.player.data.StoredRepo.keepPoster]). */
    fun poster(ctx: Context, ref: VideoRef): Bitmap? = thumb(ctx, ref)

    private fun thumb(ctx: Context, ref: VideoRef): Bitmap? {
        // 🖥 Only on the PC: the picture kept of it, never its file (a wall of tiles would read them all).
        if (ref.isStored) return app.videobrowser.player.data.StoredRepo.poster(ctx, ref)
        val uri = Uri.parse(ref.uri)
        if (Build.VERSION.SDK_INT >= 29) {
            return runCatching { ctx.contentResolver.loadThumbnail(uri, Size(384, 216), null) }.getOrNull()
                ?: frame(ctx, ref, 1000)
        }
        if (ref.mediaId >= 0) {
            @Suppress("DEPRECATION")
            MediaStore.Video.Thumbnails.getThumbnail(ctx.contentResolver, ref.mediaId, MediaStore.Video.Thumbnails.MINI_KIND, null)
                ?.let { return it }
        }
        return frame(ctx, ref, 1000)
    }

    private fun frame(ctx: Context, ref: VideoRef, atMs: Long): Bitmap? {
        val r = MediaMetadataRetriever()
        try {
            app.videobrowser.player.data.MediaOpener.setSource(r, ctx, ref.uri)
            val us = atMs * 1000
            return if (Build.VERSION.SDK_INT >= 27) {
                r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 384, 216)
            } else {
                r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { b ->
                    val scale = 384f / maxOf(1, b.width)
                    Bitmap.createScaledBitmap(b, 384, maxOf(1, (b.height * scale).toInt()), true)
                }
            }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { r.release() }
        }
    }
}
