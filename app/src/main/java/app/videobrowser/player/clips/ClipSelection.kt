package app.videobrowser.player.clips

import app.videobrowser.player.player.ClipPlan

/** Selection operations use source milliseconds. They never alter a source file. */
internal object ClipSelection {
    data class Range(val start: Long, val end: Long) {
        val length: Long get() = end - start
        val valid: Boolean get() = start >= 0 && end > start && length >= ClipPlan.MIN_CLIP_MS
    }

    /** Slide both handles, keeping the whole range within the known source. */
    fun shift(range: Range, delta: Long, duration: Long): Range? {
        if (!range.valid || duration < range.end) return null
        val movement = delta.coerceIn(-range.start, duration - range.end)
        return Range(range.start + movement, range.end + movement)
    }

    /** Keep one end fixed. An impossible requested length is rejected, never silently shortened. */
    fun resize(range: Range, length: Long, anchorStart: Boolean, duration: Long): Range? {
        if (!range.valid || length < ClipPlan.MIN_CLIP_MS || duration < range.end) return null
        return if (anchorStart) {
            if (length > duration - range.start) null else Range(range.start, range.start + length)
        } else {
            if (length > range.end) null else Range(range.end - length, range.end)
        }
    }

    fun next(range: Range, duration: Long): Range? {
        if (!range.valid || duration < range.end || duration - range.end < ClipPlan.MIN_CLIP_MS) return null
        return Range(range.end, range.end + minOf(range.length, duration - range.end))
    }

    /** Adjacent, disjoint clips cover the selection exactly, including a millisecond remainder. */
    fun divide(range: Range, count: Int): List<Range> {
        if (!range.valid || count !in 2..50 || range.length / count < ClipPlan.MIN_CLIP_MS) return emptyList()
        val size = range.length / count
        val extra = range.length % count
        fun boundary(index: Int) = range.start + size * index + minOf(index.toLong(), extra)
        return (0 until count).map { Range(boundary(it), boundary(it + 1)) }
    }

    fun betweenBookmarks(position: Long, duration: Long, bookmarks: List<Long>): Range? {
        if (duration < ClipPlan.MIN_CLIP_MS || position !in 0..duration || bookmarks.isEmpty()) return null
        val cues = (bookmarks + listOf(0L, duration)).filter { it in 0..duration }.distinct().sorted()
        val start = cues.lastOrNull { it <= position && it < duration } ?: return null
        val end = cues.firstOrNull { it > position } ?: duration
        return Range(start, end).takeIf { it.valid }
    }

    fun snap(range: Range, which: Char, forward: Boolean, cues: List<Long>, duration: Long, locked: Boolean): Range? {
        if (!range.valid || duration < range.end) return null
        val at = if (which == 'A') range.start else range.end
        val ordered = (cues + listOf(0L, duration)).filter { it in 0..duration }.distinct().sorted()
        val next = if (forward) ordered.firstOrNull { it > at } else ordered.lastOrNull { it < at }
        next ?: return null
        if (locked) return shift(range, next - at, duration)?.takeIf {
            (if (which == 'A') it.start else it.end) == next
        }
        return (if (which == 'A') Range(next, range.end) else Range(range.start, next)).takeIf { it.valid }
    }

    /** In-memory only: clearing on source/session changes prevents another video inheriting marks. */
    class History(private val capacity: Int = 40) {
        private val past = ArrayDeque<Range>()
        private val future = ArrayDeque<Range>()
        var current: Range = Range(-1, -1)
            private set
        val canUndo get() = past.isNotEmpty()
        val canRedo get() = future.isNotEmpty()

        fun reset(range: Range = Range(-1, -1)) { past.clear(); future.clear(); current = range }
        fun record(range: Range) {
            if (range == current) return
            past.addLast(current)
            while (past.size > capacity.coerceAtLeast(1)) past.removeFirst()
            future.clear()
            current = range
        }
        fun undo(): Range? {
            if (past.isEmpty()) return null
            future.addLast(current)
            current = past.removeLast()
            return current
        }
        fun redo(): Range? {
            if (future.isEmpty()) return null
            past.addLast(current)
            current = future.removeLast()
            return current
        }
    }
}
