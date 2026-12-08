package app.videobrowser.player

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.CaptionResolver
import app.videobrowser.player.edits.TimelineCommands
import app.videobrowser.player.edits.TimelineHistory
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.player.TimelineMath.Block
import org.junit.Assert.*
import org.junit.Test

/** New caption interactions with the existing 4.7 commands/history, not replacement tests. */
class CaptionSyncCommandsTest {
    private val cue = ClipCaption("original", 12_000, 14_000, "Action")
    private val part = EditPart(VideoRef("content://fixture/a", "A.mp4", 100), 10_000, 16_000,
        speed = 2f, clipCaptions = listOf(cue))
    private val fixed = TimedCaption(500, 1_500, "Fixed")
    private fun edit(parts: List<EditPart> = listOf(part)) = Edit("e", "Caption test", parts,
        created = 1, updated = 1, layers = TimelineLayers(captions = listOf(fixed)))

    @Test fun groupingKeepsIndependentlyCaptionedIdenticalSourceCutsSeparate() {
        val independent = part.copy(clipCaptions = listOf(cue.copy(id = "independent", text = "Another caption")))
        val blocks = TimelineMath.blocks(listOf(part, part, independent, independent))
        assertEquals(listOf(2, 2), blocks.map { it.repeat })
        assertEquals(listOf("Action", "Another caption"), blocks.map { it.part.clipCaptions.single().text })
        assertEquals(listOf(part, part, independent, independent), TimelineMath.parts(TimelineMath.tidy(blocks)))
    }

    @Test fun legacyPartsStillCoalesceAndCaptionPresenceIsAnEditWidePredicate() {
        val legacy = part.copy(clipCaptions = emptyList())
        assertEquals(listOf(Block(legacy, 3)), TimelineMath.blocks(List(3) { legacy }))
        val clipOnly = edit().copy(layers = TimelineLayers())
        assertFalse(clipOnly.layers.active)
        assertTrue(clipOnly.hasClipCaptions)
        assertTrue(clipOnly.hasLayers)
        assertFalse(clipOnly.copy(parts = listOf(legacy)).hasLayers)
    }

    @Test fun repeatedAppendCopyRemintsOnceAndMaintainsSeparateOriginalOwnership() {
        var ids = 0
        val result = TimelineCommands.appendCopy(listOf(Block(part, 3)), 0) { "copy-${++ids}" }
        assertEquals(1, ids)
        assertEquals(listOf(3, 3), result.map { it.repeat })
        assertEquals(cue.id, result.first().part.clipCaptions.single().id)
        assertEquals("copy-1", result.last().part.clipCaptions.single().id)
        assertEquals(List(3) { cue.id } + List(3) { "copy-1" },
            TimelineMath.parts(result).map { it.clipCaptions.single().id })
    }

    @Test fun existingSplitPreservesEveryRepeatAndCaptionAnchorsWithoutDuplicatingFixedLayers() {
        val before = edit(List(3) { part })
        val split = TimelineCommands.split(TimelineMath.blocks(before.parts), 0, 13_000)!!
        val after = before.copy(parts = TimelineMath.parts(split))
        assertEquals(List(3) { listOf(10_000L to 13_000L, 13_000L to 16_000L) }.flatten(),
            after.parts.map { it.start to it.end })
        assertTrue(after.parts.all { it.clipCaptions == listOf(cue) })
        assertEquals(listOf(fixed), after.layers.captions)
        assertEquals(3, CaptionResolver.compile(after).cues.count { it.cueId == cue.id })
    }

    @Test fun speedAndTrimCommandsRetainFullOriginalSourceCueIncludingDormantRange() {
        val initial = listOf(Block(part, 2))
        val trimmed = TimelineMath.trim(initial, 0, 14_000, 16_000)
        assertEquals(listOf(cue), trimmed.single().part.clipCaptions)
        assertTrue(CaptionResolver.compile(edit(TimelineMath.parts(trimmed))).cues.none { it.cueId == cue.id })
        val restored = TimelineMath.trim(trimmed, 0, 10_000, 16_000)
        val normal = TimelineCommands.normalSpeed(restored)
        assertEquals(listOf(cue), normal.single().part.clipCaptions)
        assertEquals(listOf(2_000_000L to 4_000_000L, 8_000_000L to 10_000_000L),
            CaptionResolver.compile(edit(TimelineMath.parts(normal))).cues.filter { it.cueId == cue.id }
                .map { it.startUs to it.endUs })
    }

    @Test fun clearUndoRedoRestoresCueIdsAnchorsAndFixedCuesWithoutInverseRetiming() {
        val before = edit(List(2) { part })
        val split = before.copy(parts = TimelineMath.parts(TimelineCommands.split(TimelineMath.blocks(before.parts), 0, 13_000)!!))
        val faster = split.copy(parts = split.parts.map { it.copy(speed = 4f) })
        val cleared = faster.copy(parts = emptyList())
        val history = TimelineHistory()
        history.open(before)
        history.record(split, "Split clip")
        history.record(faster, "Change speed")
        history.record(cleared, "Clear")
        assertEquals(faster, history.undo())
        assertEquals(split, history.undo())
        assertEquals(before, history.undo())
        assertEquals(split, history.redo())
        assertEquals(faster, history.redo())
        assertEquals(cleared, history.redo())
        assertEquals(listOf(fixed), history.current!!.layers.captions)
        assertEquals(listOf(cue), history.undo()!!.parts.first().clipCaptions)
    }

    @Test fun captionChangeIsAnExternalContentChangeAndNoOpDoesNotConsumeHistory() {
        val before = edit()
        val changed = before.copy(parts = listOf(part.copy(clipCaptions = listOf(cue.copy(id = "changed", text = "Changed")))))
        val history = TimelineHistory()
        history.open(before)
        history.record(changed, "Change caption")
        history.record(changed.copy(updated = 2), "No content change")
        assertEquals(before, history.undo())
        assertNull(history.undo())
        history.open(before.copy(parts = listOf(part.copy(clipCaptions = emptyList()))))
        assertNull(history.redoTarget)
    }

    @Test fun versionCopyKeepsAllAuthoringDataWhileKeepingEditIdentitySeparate() {
        val before = edit(List(3) { part })
        val version = before.copy(id = "version", name = "Caption test (version 2)")
        assertNotEquals(before.id, version.id)
        assertEquals(before.parts, version.parts)
        assertEquals(before.layers, version.layers)
        assertEquals(CaptionResolver.compile(before).cues.map { it.startUs to it.endUs },
            CaptionResolver.compile(version).cues.map { it.startUs to it.endUs })
    }
}
