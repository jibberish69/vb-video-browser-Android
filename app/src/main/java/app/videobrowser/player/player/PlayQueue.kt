package app.videobrowser.player.player

import app.videobrowser.player.data.VideoRef

/**
 * ⏭ Videos waiting to play, after the one playing ends: added from the library (⏭ Play next, ➕
 * Add to queue) and played in order by the player. The private area has its own, so a private
 * video is never queued or shown outside it. Kept while VB Player runs. Use from the main thread.
 */
object PlayQueue {
    private val queues = mapOf(false to ArrayList<VideoRef>(), true to ArrayList<VideoRef>())
    private val listeners = LinkedHashSet<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() = listeners.toList().forEach { it() }

    fun list(private: Boolean): List<VideoRef> = queues.getValue(private).toList()

    fun size(private: Boolean): Int = queues.getValue(private).size

    /** Adds [refs]: first in line ([next]), or at the end. A video already waiting moves to its new place. */
    fun add(refs: List<VideoRef>, private: Boolean, next: Boolean) {
        val q = queues.getValue(private)
        val keys = refs.mapTo(HashSet()) { it.key }
        q.removeAll { it.key in keys }
        if (next) q.addAll(0, refs.distinctBy { it.key }) else q.addAll(refs.distinctBy { it.key })
        changed()
    }

    /**
     * ✏ A queued video moved or renamed: the queue plays it from where it is now. Moved into the
     * private area, it leaves the library's queue (it's never shown outside the private area).
     */
    fun relocate(from: VideoRef, to: VideoRef, nowPrivate: Boolean) {
        var any = false
        for ((private, q) in queues) {
            for (i in q.indices.reversed()) {
                if (q[i].key != from.key && q[i].uri != from.uri) continue
                if (nowPrivate && !private) q.removeAt(i) else q[i] = to
                any = true
            }
        }
        if (any) changed()
    }

    /** The next one to play, taken off the queue (null when it's empty). */
    fun take(private: Boolean): VideoRef? = queues.getValue(private).removeFirstOrNull()?.also { changed() }

    fun remove(private: Boolean, index: Int) {
        val q = queues.getValue(private)
        if (index in q.indices) { q.removeAt(index); changed() }
    }

    /** One place earlier in the line. */
    fun moveUp(private: Boolean, index: Int) {
        val q = queues.getValue(private)
        if (index in 1 until q.size) { q.add(index - 1, q.removeAt(index)); changed() }
    }

    fun clear(private: Boolean) { queues.getValue(private).clear(); changed() }

    /** Deleted or hidden videos leave the queue. */
    /** Videos deleted or moved to 🗑 while VB Player runs: ⏭ Up next lists made before then pass over them. */
    private val gone = HashSet<String>()

    fun isGone(key: String) = key in gone

    /** Brought back from 🗑 Recently deleted: no longer passed over. */
    fun restored(keys: Set<String>) { gone -= keys }

    fun drop(keys: Set<String>) {
        gone += keys
        var any = false
        queues.values.forEach { q -> if (q.removeAll { it.key in keys }) any = true }
        if (any) changed()
    }

    /** For tests. */
    fun resetForTest() { queues.values.forEach { it.clear() }; listeners.clear(); gone.clear() }
}
