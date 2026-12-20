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
 *
 * **The one home of private data** (ROADMAP-5 §4.4, §9.5, §10.6): whatever a later feature keeps
 * about private videos while the area is open (the clip marking queue, undo, A/B and filmstrip,
 * private job rows, private picture vectors) goes into a [slot] of this mirror, never a field of
 * its own. Each slot's value is [Wipeable]; [wipe] wipes every one of them, and tells every
 * [onWipe] listener (a worker that must stop at once), before the pictures go. A slot asked for
 * after the wipe is null, so nothing private can be kept past a lock by mistake.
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

    /**
     * Zeroes and drops everything; the mirror is dead for good. The workers are told first (so
     * they stop reading), then every slot is wiped, then the pictures and the library go.
     */
    fun wipe() {
        stop()
        val held = synchronized(this) { slots.values.toList().also { slots.clear() } }
        for (w in held) runCatching { w.wipe() }
        wipePictures()
    }

    /**
     * The first step of the wipe (docs/DESK.md §8.13, with the players): nothing new is kept or
     * read from now on, and every [onWipe] worker is told to stop. [wipe] does the rest.
     */
    fun stop() {
        val listeners = synchronized(this) {
            alive = false
            wipeListeners.toList().also { wipeListeners.clear() }
        }
        for (f in listeners) runCatching(f)
    }

    private fun wipePictures() {
        synchronized(this) {
            alive = false
            for (b in bytes.values) b.fill(0)
            bytes.clear()
            for (i in images.values) erase(i)
            images.clear()
        }
        library = EMPTY
    }

    /* ---------- 🧺 slots: the private state of later features ---------- */

    /** Something private a feature keeps here; [wipe] zeroes and drops what it holds (once). */
    fun interface Wipeable { fun wipe() }

    /**
     * A slot that has work still owed to the phone (queued ops): on a lock the owner starts, it
     * gets a moment to [flush] first (ROADMAP-5 §4.5). On any other lock it's wiped unflushed.
     */
    interface Flushable : Wipeable {
        /**
         * Sends what is owed; called off the window's thread. The area locks after
         * [PrivateArea.FLUSH_MS] whether or not this has returned: a flush stuck in a blocking
         * call may still be running when [wipe] is called (on another thread), so a flushable
         * slot MUST be thread-safe, and MUST send through [PrivateClient], which drops any answer
         * that comes after the wipe.
         */
        suspend fun flush()
    }

    /** A slot's name and type. One [Key] object per feature, made once. */
    class Key<T : Wipeable>(val name: String)

    private val slots = LinkedHashMap<Key<*>, Wipeable>()
    private val wipeListeners = ArrayList<() -> Unit>()

    /**
     * The value in [key]'s slot, made by [make] the first time. Null once the mirror is wiped (and
     * [make] isn't called then).
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Wipeable> slot(key: Key<T>, make: () -> T): T? {
        synchronized(this) {
            if (!alive) return null
            (slots[key] as T?)?.let { return it }
        }
        val made = make()
        synchronized(this) {
            if (alive) {
                (slots[key] as T?)?.let { other -> runCatching { made.wipe() }; return other }
                slots[key] = made
                return made
            }
        }
        // Wiped while it was being made.
        runCatching { made.wipe() }
        return null
    }

    /** What's in [key]'s slot now, without making it; null when empty or wiped. */
    @Suppress("UNCHECKED_CAST")
    @Synchronized fun <T : Wipeable> peek(key: Key<T>): T? = if (alive) slots[key] as T? else null

    /** The slots that have work owed (for a lock the owner starts). */
    @Synchronized internal fun flushables(): List<Flushable> = if (alive) slots.values.filterIsInstance<Flushable>() else emptyList()

    /**
     * Calls [f] once when the mirror is wiped (at once, on this thread, when it already is). For
     * workers that must stop the moment the area locks. Gives a function that takes it back.
     */
    fun onWipe(f: () -> Unit): () -> Unit {
        synchronized(this) {
            if (alive) {
                wipeListeners += f
                return { synchronized(this) { wipeListeners.remove(f) } }
            }
        }
        runCatching(f)
        return {}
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
