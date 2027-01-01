package app.videobrowser.player.drone

import android.content.Context
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 🔒 One small file per video, on the video's own side of the private area: `filesDir/<folder>/<sha(key)>`
 * for public ones, `<folder>/priv/<HMAC(Dk, key)>` for private ones (docs/ROADMAP-5.md §0.5). It
 * follows the video when it is hidden, shown, renamed or merged into another, in whatever order the
 * news of that comes: every file is written where [now] says the video is at the moment it gets its
 * name (the Store held still), and [settle] brings what lies elsewhere there.
 *
 * [merge]: what stays of two files that come together (the first is the one already in place).
 * [told]: what a video's key says by itself when it is renamed, in place of a file.
 */
internal class SideFiles(
    folder: String,
    private val suffix: String,
    private val maxBytes: Long,
    private val merge: (ByteArray, ByteArray) -> ByteArray,
    private val told: (String) -> ByteArray? = { null },
) {
    /** What a video is called now, and on which side it is. */
    data class At(val key: String, val private: Boolean)

    private val dir: (Context) -> File = { File(it.filesDir, folder) }
    fun nameOf(key: String) = FlightStore.sha(key) + suffix

    /** Keys that were private since the app started: one of these with nothing saved for it any more was deleted, not shown. */
    private val wasPrivate: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val step = object : PrivacyShift.FileStep(folder, dir, ::nameOf, suffix) {
        override fun becamePrivate(context: Context, keys: Set<String>) {
            wasPrivate += keys
            for (k in keys) if (publicFile(context, k).exists()) settle(context, null, k)
        }
        override fun becamePublic(context: Context, keys: Set<String>) {
            for (k in keys) if (privateFile(context, k)?.exists() == true) settle(context, null, k)
        }
        override fun gone(context: Context, keys: Set<String>) = synchronized(this@SideFiles) { super.gone(context, keys) }
        override fun renamed(context: Context, fromKey: String, toKey: String) = settle(context, fromKey, toKey)
    }

    fun file(c: Context, key: String, private: Boolean): File? = if (private) step.privateFile(c, key) else step.publicFile(c, key)
    private fun file(c: Context, at: At) = file(c, at.key, at.private)

    private fun bytes(f: File?): ByteArray? = runCatching { f?.takeIf { it.isFile && it.length() in 1..maxBytes }?.readBytes() }.getOrNull()
    fun read(c: Context, key: String, private: Boolean): ByteArray? = synchronized(this) { bytes(file(c, key, private)) }

    /**
     * Where [v] is, by the name it had when it was taken. Null: deleted from the private area since, or
     * private under a name that can't be told from here. Then nothing may be kept for it.
     */
    fun now(v: VideoRef): At? = synchronized(Store) {
        val key = Store.renamedTo(v.key) ?: v.key
        val private = Store.isPrivate(key)
        if (private) wasPrivate += key
        else if (Store.isPrivateNow(v) || (key in wasPrivate && Store.get(key) == null)) return null
        At(key, private)
    }

    /** Changes what is kept for [v]: [f] gets it (null: nothing) and answers what it's to be (null: as it is). False when nothing could be kept. */
    fun edit(c: Context, v: VideoRef, f: (ByteArray?) -> ByteArray?): Boolean = synchronized(this) {
        repeat(TRIES) {
            val at = now(v) ?: return false
            val to = file(c, at) ?: return false
            val next = f(bytes(to)) ?: return true
            put(c, v, at, to, next)?.let { return it }
        }
        false
    }

    /** Null when [v] is no longer [at] by the time [next] is written: nothing is kept then. */
    private fun put(c: Context, v: VideoRef, at: At, to: File, next: ByteArray): Boolean? {
        // (Its name while it's written says nothing.)
        val tmp = File(dir(c), "writing.tmp")
        val written = runCatching { to.parentFile?.mkdirs(); tmp.writeBytes(next) }.isSuccess
        val done = synchronized(Store) { if (now(v) != at) null else written && tmp.renameTo(to) }
        if (done != true) tmp.delete()
        return done
    }

    /** Brings what is kept for [key] (and for [from], what it was called) together where the video is now. */
    private fun settle(c: Context, from: String?, key: String): Unit = synchronized(this) {
        if (from == key) return
        val v = Store.get(key)?.ref ?: VideoRef("vbkey:", key.substringBeforeLast('|'), key.substringAfterLast('|').toLongOrNull() ?: -1)
        // Still a video of its own (kept on the PC, its copy here renamed): it keeps its file.
        val stays = from != null && Store.get(from) != null
        repeat(TRIES) {
            // A video renamed, hidden or shown always has a record: without one it was deleted since.
            val at = if (Store.get(key) == null && Store.renamedTo(key) == null) null else now(v)
            val to = at?.let { file(c, it) }
            val here = listOfNotNull(file(c, key, true), file(c, key, false)).filter { it != to && it.isFile }
            val there = if (from == null) emptyList() else listOf(true, false)
                // Nothing of a video that stays private is made public.
                .filter { !(stays && it && at?.private == false) }.mapNotNull { file(c, from, it) }.filter { it != to && it.isFile }
            val going = if (stays) here else here + there
            if (at == null || to == null) { going.forEach { it.delete() }; return }
            val old = bytes(to)
            var next = old
            for (f in here + there) bytes(f)?.let { b -> next = next?.let { merge(it, b) } ?: b }
            if (next == null && from != null && !(stays && Store.isPrivate(from) && !at.private)) next = told(from)
            val done = if (next == null || next === old) true else put(c, v, at, to, next!!)
            if (done == true) { going.forEach { it.delete() }; return }
            if (done == false) {
                // No room to write it: better lost than on the wrong side.
                if (at.private) going.filter { it.parentFile == dir(c) }.forEach { it.delete() }
                return
            }
        }
    }

    fun forget(c: Context, keys: Set<String>) = step.gone(c, keys)

    /** Public files of any but these videos go. */
    fun keepOnly(c: Context, keys: Collection<String>) = synchronized(this) {
        val names = keys.mapTo(HashSet(), ::nameOf)
        dir(c).listFiles()?.forEach { if (it.isFile && it.name !in names) it.delete() }
    }

    fun anyPublic(c: Context) = dir(c).listFiles()?.any { it.isFile } == true
    fun clear(c: Context) = synchronized(this) { dir(c).deleteRecursively(); Unit }

    @Volatile private var app: Context? = null
    private val moved: (VideoRef, VideoRef) -> Unit = { from, to -> app?.let { settle(it, from.key, to.key) } }

    /** Once, as the app starts (after [PrivacyShift.start]). Again: nothing more. */
    fun start(c: Context) {
        if (app != null) return
        app = c
        PrivacyShift.register(step)
        Store.addRelocateListener(moved)
    }

    fun resetForTest() {
        app = null
        wasPrivate.clear()
        PrivacyShift.unregister(step)
        Store.removeRelocateListener(moved)
    }

    private companion object { const val TRIES = 5 }
}

/**
 * 🛩 What the drone called a video that was renamed since (`dji_0042.mp4`), so its `.SRT`, `.LRF` and album
 * copy are still known for its. Kept like its flight, a hidden one's under a name that says nothing.
 */
internal object DroneNames {
    val files = SideFiles("drone-names", ".txt", 1024, merge = { a, _ -> a },
        told = { key -> key.substringBeforeLast('|').takeIf { DjiDetect.name(it) != null }?.toByteArray() })

    /** [v]'s own name, and the drone's for it if that was another. */
    fun of(c: Context, v: VideoRef): List<String> {
        val at = files.now(v) ?: return listOf(v.name)
        val was = files.read(c, at.key, at.private)?.decodeToString()?.takeIf { DjiDetect.name(it) != null }
        return listOfNotNull(v.name, was?.takeIf { !it.equals(v.name, ignoreCase = true) })
    }
}
