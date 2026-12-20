package app.videobrowser.player.edits

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.player.TimelineMath.Block
import java.util.Locale

/** Timeline operations work on saved parts, so playback and exports receive the same result. */
internal object TimelineCommands {
    fun appendCopy(
        blocks: List<Block>,
        index: Int,
        newCaptionId: () -> String = { java.util.UUID.randomUUID().toString() },
    ): List<Block> = blocks.getOrNull(index)?.let { block ->
        val copied = block.copy(part = ClipCaptionEdits.remintCopy(block.part, newCaptionId))
        TimelineMath.tidy(blocks + copied)
    } ?: blocks

    fun reverse(blocks: List<Block>): List<Block> = TimelineMath.tidy(blocks.reversed())

    fun changePart(blocks: List<Block>, index: Int, update: (EditPart) -> EditPart): List<Block> {
        val block = blocks.getOrNull(index) ?: return blocks
        return TimelineMath.tidy(blocks.toMutableList().also { it[index] = block.copy(part = update(block.part)) })
    }

    /** Split every play into left/right pairs, retaining playback order when a clip repeats. */
    fun split(blocks: List<Block>, index: Int, sourceMs: Long): List<Block>? {
        val block = blocks.getOrNull(index) ?: return null
        val part = block.part
        if (sourceMs < part.start + EditPlan.MIN_PART_MS || sourceMs > part.end - EditPlan.MIN_PART_MS) return null
        val pair = listOf(Block(part.copy(end = sourceMs), 1), Block(part.copy(start = sourceMs), 1))
        val out = blocks.take(index) + List(block.repeat.coerceIn(1, TimelineMath.MAX_REPEAT)) { pair }.flatten() + blocks.drop(index + 1)
        return TimelineMath.tidy(out)
    }

    fun normalSpeed(blocks: List<Block>): List<Block> =
        TimelineMath.tidy(blocks.map { it.copy(part = it.part.copy(speed = 1f)) })

    fun sourceVolume(blocks: List<Block>, volume: Float): List<Block> =
        TimelineMath.tidy(blocks.map { it.copy(part = it.part.copy(volume = volume.coerceIn(0f, 2f))) })

    fun onceEach(blocks: List<Block>): List<Block> = TimelineMath.tidy(blocks.map { it.copy(repeat = 1) })

    /** Duration labels round up only once, after the shared microsecond schedule is compiled. */
    fun duration(edit: Edit): Long = EditRenderPlan.compile(edit).durationMs

    fun copyName(name: String, taken: Collection<String>): String {
        val names = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        var version = 2
        while ("$name (version $version)".lowercase(Locale.ROOT) in names) version++
        return "$name (version $version)"
    }
}

/**
 * Bounded, in-memory history. It is never written to Android saved-state bundles or backup files.
 * A different edit or an edit changed elsewhere starts a fresh history rather than undoing it.
 */
internal class TimelineHistory(private val capacity: Int = 30) {
    data class Entry(val edit: Edit, val action: String)
    private val past = ArrayList<Entry>()
    private val future = ArrayList<Entry>()
    var current: Edit? = null
        private set
    val undoTarget: Edit? get() = past.lastOrNull()?.edit
    val redoTarget: Edit? get() = future.lastOrNull()?.edit
    val undoAction: String? get() = past.lastOrNull()?.action
    val redoAction: String? get() = future.lastOrNull()?.action

    fun open(edit: Edit) {
        if (!sameContent(current, edit)) { past.clear(); future.clear() }
        current = edit
    }

    fun record(edit: Edit, action: String) {
        val previous = current
        if (previous == null || previous.id != edit.id) { clear(); current = edit; return }
        if (!sameContent(previous, edit)) {
            past += Entry(previous, action)
            while (past.size > capacity.coerceAtLeast(1)) past.removeAt(0)
            future.clear()
        }
        current = edit
    }

    fun undo(): Edit? {
        val before = current ?: return null
        val entry = past.removeLastOrNull() ?: return null
        future += Entry(before, entry.action)
        current = entry.edit
        return current
    }

    fun redo(): Edit? {
        val before = current ?: return null
        val entry = future.removeLastOrNull() ?: return null
        past += Entry(before, entry.action)
        current = entry.edit
        return current
    }

    fun saved(edit: Edit) { current = edit }
    fun clear() { current = null; past.clear(); future.clear() }

    companion object {
        /**
         * The same timeline as the owner sees it. ⏱ A part's copy of its video's length is left
         * out: raising it (the player measured the video, a save or write mended it) changes
         * nothing the owner chose, and must not read as "changed elsewhere" or lose undo.
         */
        fun sameContent(a: Edit?, b: Edit?): Boolean = plain(a) == plain(b)

        private fun plain(e: Edit?): Edit? = e?.copy(updated = 0, parts = e.parts.map { p ->
            if (p.video.durationMs == 0L) p else p.copy(video = p.video.copy(durationMs = 0))
        })
    }
}
