package app.videobrowser.player

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.TimelineCommands
import app.videobrowser.player.edits.TimelineHistory
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.player.TimelineMath.Block
import org.junit.Assert.*
import org.junit.Test

class TimelineCommandsTest {
    private val first = EditPart(VideoRef("content://fixture/one", "One.mp4", 100), 1000, 7000, speed = 2f, zoom = Zoom(2f, 0.3f, 0.7f), volume = 0.5f)
    private val second = EditPart(VideoRef("content://fixture/two", "Two.mp4", 200), 4000, 8000)
    private fun edit(name: String = "Cut", parts: List<EditPart> = listOf(first)) = Edit("edit", name, parts, created = 1, updated = 1,
        layers = TimelineLayers(title = "My title", music = "content://audio/song"))

    @Test fun splittingARepeatedFastZoomedClipKeepsLeftRightOrderAndEverySetting() {
        val blocks = listOf(Block(first, 3), Block(second, 1))
        val split = TimelineCommands.split(blocks, 0, 3000)!!
        val parts = TimelineMath.parts(split)
        assertEquals(listOf(1000L to 3000L, 3000L to 7000L, 1000L to 3000L, 3000L to 7000L, 1000L to 3000L, 3000L to 7000L, 4000L to 8000L), parts.map { it.start to it.end })
        parts.take(6).forEach { assertEquals(2f, it.speed); assertEquals(first.zoom, it.zoom); assertEquals(0.5f, it.volume) }
        assertEquals(EditPlan.totalMs(TimelineMath.parts(blocks)), EditPlan.totalMs(parts))
        assertEquals(second, parts.last())
    }

    @Test fun splittingRefusesFragmentsTooShortToPlayAndUnknownBlocks() {
        val blocks = listOf(Block(first, 1))
        assertNull(TimelineCommands.split(blocks, 0, first.start))
        assertNull(TimelineCommands.split(blocks, 0, first.start + EditPlan.MIN_PART_MS - 1))
        assertNull(TimelineCommands.split(blocks, 0, first.end))
        assertNull(TimelineCommands.split(blocks, 1, 3000))
        assertNotNull(TimelineCommands.split(blocks, 0, first.start + EditPlan.MIN_PART_MS))
    }

    @Test fun appendingACopyKeepsAllRepeatsEvenAtThePerBlockLimit() {
        val blocks = listOf(Block(first, TimelineMath.MAX_REPEAT))
        val copy = TimelineCommands.appendCopy(blocks, 0)
        assertEquals(198, TimelineMath.parts(copy).size)
        assertTrue(copy.all { it.repeat == 99 && it.part == first })
        assertEquals(blocks, TimelineCommands.appendCopy(blocks, -1))
        val separated = TimelineCommands.appendCopy(listOf(Block(first, 2), Block(second, 1)), 0)
        assertEquals(listOf(first, first, second, first, first), TimelineMath.parts(separated))
    }

    @Test fun reverseNormalSpeedAndSourceAudioDoNotChangeSourceRangesOrFraming() {
        val blocks = listOf(Block(first, 3), Block(second, 2))
        assertEquals(listOf(second, second, first, first, first), TimelineMath.parts(TimelineCommands.reverse(blocks)))
        val normal = TimelineCommands.normalSpeed(blocks)
        assertEquals(first.copy(speed = 1f), normal.first().part)
        assertEquals(3, normal.first().repeat)
        val silent = TimelineCommands.sourceVolume(blocks, 0f)
        assertEquals(first.copy(volume = 0f), silent.first().part)
        assertEquals(listOf(1, 1), TimelineCommands.onceEach(blocks).map { it.repeat })
    }

    @Test fun durationUsesTheSameSpeedAndOverlapMathAsPlayback() {
        val sequence = edit(parts = listOf(first, second)).copy(blend = true, fadeMs = 1000)
        assertEquals(6000L, TimelineCommands.duration(sequence))
        assertEquals(7000L, TimelineCommands.duration(sequence.copy(blend = false)))
    }

    @Test fun versionNamesSkipExistingNamesWithoutCaseSensitivity() {
        assertEquals("Cut (version 4)", TimelineCommands.copyName("Cut", listOf("cut (version 2)", "CUT (version 3)")))
    }

    @Test fun boundedUndoRedoKeepsCompleteEditsAndClearsRedoOnlyForANewChange() {
        val history = TimelineHistory(capacity = 2)
        val firstEdit = edit()
        val secondEdit = firstEdit.copy(name = "Second")
        val thirdEdit = secondEdit.copy(parts = listOf(first, second))
        val fourthEdit = thirdEdit.copy(parts = emptyList())
        history.open(firstEdit)
        history.record(secondEdit, "Rename")
        history.record(thirdEdit, "Append")
        history.record(fourthEdit, "Clear")
        assertEquals(thirdEdit, history.undo())
        assertEquals(firstEdit.layers, history.current!!.layers)
        assertEquals(secondEdit, history.undo())
        assertNull(history.undo())
        assertEquals(thirdEdit, history.redo())
        history.record(thirdEdit.copy(updated = 99), "No content change")
        assertEquals(fourthEdit, history.redoTarget)
        val branch = thirdEdit.copy(loop = false)
        history.record(branch, "Loop off")
        assertNull(history.redo())
        assertEquals(thirdEdit.copy(updated = 99), history.undo())
    }

    @Test fun reopeningSameContentRetainsHistoryButExternalChangesOrAnotherEditClearIt() {
        val history = TimelineHistory()
        val original = edit()
        history.open(original)
        val changed = original.copy(name = "Changed")
        history.record(changed, "Rename")
        history.open(changed.copy(updated = 200))
        assertEquals(original, history.undoTarget)
        history.open(changed.copy(layers = TimelineLayers(title = "Changed elsewhere")))
        assertNull(history.undoTarget)
        history.record(changed, "Restore title")
        history.open(changed.copy(id = "different"))
        assertNull(history.undoTarget)
        assertNull(history.redoTarget)
        history.clear()
        assertNull(history.current)
    }
}
