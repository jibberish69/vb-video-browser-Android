package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap

/**
 * 🔒 Everything private the PC holds while the private area is open (docs/DESK.md §8.13): the
 * private library (names, clips, playlists, folders, mids and its rev) and the pictures, in this
 * one object, in memory only. Nothing of it is ever written to disk, a cache, a log, a window
 * title or the clipboard.
 *
 * The pictures are kept as the JPEG bytes the phone sent and as the image made from them.
 * [wipe] zeroes every byte array, erases the images' pixels and lets everything go; after it,
 * nothing new is kept (a picture still on its way is zeroed as it comes).
 *
 * [until] (wall time) and [idleMs] are what the phone's `/v1/unlock` answer said.
 */
class PrivateMirror(
    val until: Long,
    val idleMs: Long,
    private val decode: (ByteArray) -> ImageBitmap? = ::decodeJpeg,
) {
    @Volatile var alive = true; private set

    /** The private library as last read (set on the window's thread). */
    var library by mutableStateOf(EMPTY); internal set
    val rev: String get() = library.rev

    private val bytes = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
            if (size <= MAX_PICTURES || eldest == null) return false
            eldest.value.fill(0)
            images.remove(eldest.key)?.let(::erase)
            return true
        }
    }
    private val images = HashMap<String, ImageBitmap>()

    /** The picture of [mid] if it's here already. */
    @Synchronized fun image(mid: String): ImageBitmap? = images[mid]

    /**
     * Keeps [jpeg] as [mid]'s picture and gives its image (null when it can't be decoded). After
     * [wipe], [jpeg] is zeroed and nothing is kept.
     */
    fun put(mid: String, jpeg: ByteArray): ImageBitmap? {
        if (!alive) { jpeg.fill(0); return null }
        val img = runCatching { decode(jpeg) }.getOrNull()
        synchronized(this) {
            if (!alive) { jpeg.fill(0); img?.let(::erase); return null }
            bytes.put(mid, jpeg)?.takeIf { it !== jpeg }?.fill(0)
            if (img != null) images.put(mid, img)?.let(::erase) else images.remove(mid)?.let(::erase)
        }
        return img
    }

    /** Zeroes and drops everything; the mirror is dead for good. */
    fun wipe() {
        synchronized(this) {
            alive = false
            for (b in bytes.values) b.fill(0)
            bytes.clear()
            for (i in images.values) erase(i)
            images.clear()
        }
        library = EMPTY
    }

    /** For the tests: the picture arrays held now. */
    @Synchronized internal fun pictureArrays(): List<ByteArray> = bytes.values.toList()

    companion object {
        const val MAX_PICTURES = 400
        val EMPTY = DeskLibrary("", 0, emptyList(), emptyList())

        /** A JPEG as an image, decoded in memory (Skia, from the byte array: no file, no cache). */
        fun decodeJpeg(b: ByteArray): ImageBitmap? = runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(b).use { it.toComposeImageBitmap() }
        }.getOrNull()

        /** The image's pixels set to zero (it may still be drawn once: it shows black). */
        private fun erase(i: ImageBitmap) { runCatching { i.asSkiaBitmap().erase(0) } }
    }
}
