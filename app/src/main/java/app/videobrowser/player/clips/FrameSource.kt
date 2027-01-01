package app.videobrowser.player.clips

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import app.videobrowser.player.player.SceneMath

/**
 * 🎞 Small pictures of one video, for finding where its scenes change ([SceneScan]). The phone's
 * own is [Retriever]; tests put a stand-in here, so they need no real video.
 */
interface FrameSource : AutoCloseable {
    /**
     * The picture at [ms] as [SceneMath.colours], or null when it can't be read. [exact]: that very
     * frame (slow); otherwise the nearest key frame.
     */
    fun at(ms: Long, exact: Boolean): IntArray?

    override fun close() {}

    /** Android's own reader. Throws when the video can't be opened. */
    class Retriever(c: Context, uri: String) : FrameSource {
        private val r = MediaMetadataRetriever()

        init {
            try {
                // 🖥 Hundreds of pictures: never from the PC ([VideoRef.isStored]).
                if (uri.startsWith(app.videobrowser.player.data.VideoRef.STORED_SCHEME)) throw app.videobrowser.player.data.StoredUnavailable()
                app.videobrowser.player.data.MediaOpener.setSource(r, c, uri)
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        override fun at(ms: Long, exact: Boolean): IntArray? {
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val bmp: Bitmap = (if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, option, SceneMath.W, SceneMath.H)
            else r.getFrameAtTime(ms * 1000, option)?.let { Bitmap.createScaledBitmap(it, SceneMath.W, SceneMath.H, true) }) ?: return null
            val small = if (bmp.width == SceneMath.W && bmp.height == SceneMath.H) bmp else Bitmap.createScaledBitmap(bmp, SceneMath.W, SceneMath.H, true)
            val px = IntArray(SceneMath.W * SceneMath.H)
            small.getPixels(px, 0, SceneMath.W, 0, 0, SceneMath.W, SceneMath.H)
            return SceneMath.colours(px)
        }

        override fun close() { runCatching { r.release() } }
    }
}
