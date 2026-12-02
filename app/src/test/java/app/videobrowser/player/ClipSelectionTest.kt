package app.videobrowser.player

import app.videobrowser.player.clips.ClipSelection
import app.videobrowser.player.clips.ClipSelection.Range
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.util.Format
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ClipSelectionTest {
    @Test fun shiftingPreservesLengthAndClampsTheWholeSelectionAtEitherEdge() {
        val original = Range(400, 1200)
        assertEquals(Range(650, 1450), ClipSelection.shift(original, 250, 2000))
        assertEquals(Range(0, 800), ClipSelection.shift(original, Long.MIN_VALUE, 2000))
        assertEquals(Range(1200, 2000), ClipSelection.shift(original, Long.MAX_VALUE, 2000))
        assertEquals(original, ClipSelection.shift(original, 0, 2000))
        for (delta in listOf(-1000L, -400L, -1L, 0L, 1L, 800L, 1000L)) {
            val moved = requireNotNull(ClipSelection.shift(original, delta, 2000))
            assertEquals(original.length, moved.length)
            assertTrue(moved.start >= 0)
            assertTrue(moved.end <= 2000)
        }
    }

    @Test fun shiftRejectsInvalidMarksAndASourceShorterThanTheSelection() {
        for (range in listOf(Range(-1, 1000), Range(1000, 1000), Range(1000, 1100))) {
            assertNull(range.toString(), ClipSelection.shift(range, 0, 2000))
        }
        assertNull(ClipSelection.shift(Range(400, 1200), -400, 1000))
    }

    @Test fun durationEntryKeepsTheChosenHandleFixed() {
        val original = Range(1000, 3000)
        assertEquals(Range(1000, 4500), ClipSelection.resize(original, 3500, true, 5000))
        assertEquals(Range(500, 3000), ClipSelection.resize(original, 2500, false, 5000))
        assertEquals(Range(1000, 1200), ClipSelection.resize(original, 200, true, 5000))
        assertEquals(Range(2800, 3000), ClipSelection.resize(original, 200, false, 5000))
    }

    @Test fun impossibleDurationEntryIsRejectedInsteadOfClampedOrOverflowed() {
        val original = Range(1000, 3000)
        for (length in listOf(Long.MIN_VALUE, -1L, 0L, 199L)) {
            assertNull(ClipSelection.resize(original, length, true, 5000))
            assertNull(ClipSelection.resize(original, length, false, 5000))
        }
        assertNull(ClipSelection.resize(original, 4001, true, 5000))
        assertNull(ClipSelection.resize(original, 3001, false, 5000))
        assertNull(ClipSelection.resize(original, Long.MAX_VALUE, true, Long.MAX_VALUE))
        assertNull(ClipSelection.resize(original, Long.MAX_VALUE, false, Long.MAX_VALUE))
        assertNull(ClipSelection.resize(original, 200, true, 2999))
        assertNull(ClipSelection.resize(Range(-1, 2000), 500, true, 5000))
    }

    @Test fun theNextSelectionUsesItsExistingLengthOrTheRemainingTail() {
        assertEquals(Range(2000, 3000), ClipSelection.next(Range(1000, 2000), 5000))
        assertEquals(Range(2000, 2400), ClipSelection.next(Range(1000, 2000), 2400))
        assertEquals(Range(2000, 2200), ClipSelection.next(Range(1000, 2000), 2200))
        assertNull(ClipSelection.next(Range(1000, 2000), 2199))
        assertNull(ClipSelection.next(Range(1000, 2000), 2000))
    }

    @Test fun theNextSelectionRejectsUnavailableOrOverflowingSourceBounds() {
        val range = Range(1000, 2000)
        for (duration in listOf(Long.MIN_VALUE, -1L, 0L, 1999L)) {
            assertNull("duration $duration", ClipSelection.next(range, duration))
        }
        assertNull(ClipSelection.next(Range(-1, 1000), 5000))
    }

    @Test fun divisionProducesAdjacentClipsWithExactCoverageIncludingTheRemainder() {
        val selection = Range(100, 1103)
        val divided = ClipSelection.divide(selection, 4)
        assertEquals(listOf(Range(100, 351), Range(351, 602), Range(602, 853), Range(853, 1103)), divided)
        assertEquals(selection.length, divided.sumOf { it.length })
        assertEquals(selection.start, divided.first().start)
        assertEquals(selection.end, divided.last().end)
        divided.zipWithNext().forEach { (before, after) -> assertEquals(before.end, after.start) }
        assertTrue(divided.all { it.valid })
        assertTrue(divided.maxOf { it.length } - divided.minOf { it.length } <= 1)
    }

    @Test fun divisionHonorsTheMinimumDurationAndTheFiftyClipLimit() {
        val min = ClipPlan.MIN_CLIP_MS
        assertEquals(listOf(Range(0, min), Range(min, min * 2)), ClipSelection.divide(Range(0, min * 2), 2))
        assertTrue(ClipSelection.divide(Range(0, min * 2 - 1), 2).isEmpty())
        val fifty = ClipSelection.divide(Range(0, min * 50), 50)
        assertEquals(50, fifty.size)
        assertTrue(fifty.all { it.length == min })
        for (count in listOf(Int.MIN_VALUE, -1, 0, 1, 51, Int.MAX_VALUE)) {
            assertTrue("count $count", ClipSelection.divide(Range(0, 100_000), count).isEmpty())
        }
        assertTrue(ClipSelection.divide(Range(-1, 1000), 2).isEmpty())
    }

    @Test fun divisionDoesNotOverflowWhenTheSelectionEndsAtTheLargestTimestamp() {
        val selection = Range(Long.MAX_VALUE - 10_001, Long.MAX_VALUE)
        val divided = ClipSelection.divide(selection, 50)
        assertEquals(50, divided.size)
        assertEquals(selection.start, divided.first().start)
        assertEquals(selection.end, divided.last().end)
        assertEquals(10_001L, divided.sumOf { it.length })
        assertTrue(divided.all { it.valid })
        divided.zipWithNext().forEach { (before, after) -> assertEquals(before.end, after.start) }
    }

    @Test fun theBookmarkIntervalUsesTheFloorAndCeilingAroundThePlayhead() {
        val bookmarks = listOf(800L, 200L, 200L, -100L, 1200L)
        assertEquals(Range(0, 200), ClipSelection.betweenBookmarks(0, 1000, bookmarks))
        assertEquals(Range(0, 200), ClipSelection.betweenBookmarks(199, 1000, bookmarks))
        assertEquals(Range(200, 800), ClipSelection.betweenBookmarks(200, 1000, bookmarks))
        assertEquals(Range(200, 800), ClipSelection.betweenBookmarks(799, 1000, bookmarks))
        assertEquals(Range(800, 1000), ClipSelection.betweenBookmarks(800, 1000, bookmarks))
        assertEquals(Range(800, 1000), ClipSelection.betweenBookmarks(1000, 1000, bookmarks))
    }

    @Test fun bookmarkSelectionRejectsUnavailablePlayheadsAndTooShortIntervals() {
        assertNull(ClipSelection.betweenBookmarks(500, 1000, emptyList()))
        assertNull(ClipSelection.betweenBookmarks(-1, 1000, listOf(500)))
        assertNull(ClipSelection.betweenBookmarks(1001, 1000, listOf(500)))
        assertNull(ClipSelection.betweenBookmarks(0, 199, listOf(100)))
        assertNull(ClipSelection.betweenBookmarks(550, 1000, listOf(500, 600)))
    }

    @Test fun explicitPreviousAndNextCuesMoveOnlyTheRequestedUnlockedHandle() {
        val selection = Range(1000, 4000)
        val cues = listOf(4500L, 3500L, 1500L, 500L, 500L, -1L, 7000L)
        assertEquals(Range(500, 4000), ClipSelection.snap(selection, 'A', false, cues, 6000, false))
        assertEquals(Range(1500, 4000), ClipSelection.snap(selection, 'A', true, cues, 6000, false))
        assertEquals(Range(1000, 3500), ClipSelection.snap(selection, 'B', false, cues, 6000, false))
        assertEquals(Range(1000, 4500), ClipSelection.snap(selection, 'B', true, cues, 6000, false))
    }

    @Test fun lockedCueMovementCarriesBothHandlesAndKeepsTheLength() {
        val selection = Range(1000, 4000)
        val cues = listOf(500L, 1500L, 3500L, 4500L)
        assertEquals(Range(500, 3500), ClipSelection.snap(selection, 'A', false, cues, 6000, true))
        assertEquals(Range(1500, 4500), ClipSelection.snap(selection, 'A', true, cues, 6000, true))
        assertEquals(Range(500, 3500), ClipSelection.snap(selection, 'B', false, cues, 6000, true))
        assertEquals(Range(1500, 4500), ClipSelection.snap(selection, 'B', true, cues, 6000, true))
        // Source edges are usable cues even if no bookmarks were saved.
        assertEquals(Range(0, 3000), ClipSelection.snap(selection, 'A', false, emptyList(), 6000, true))
        assertEquals(Range(3000, 6000), ClipSelection.snap(selection, 'B', true, emptyList(), 6000, true))
    }

    @Test fun cueMovementDoesNotCrossTheOtherHandleOrInventAMissingCue() {
        val selection = Range(1000, 2000)
        assertNull(ClipSelection.snap(selection, 'A', true, listOf(1900), 5000, false))
        assertNull(ClipSelection.snap(selection, 'B', false, listOf(1100), 5000, false))
        assertNull(ClipSelection.snap(Range(0, 2000), 'A', false, emptyList(), 5000, false))
        assertNull(ClipSelection.snap(Range(1000, 5000), 'B', true, emptyList(), 5000, false))
        assertNull(ClipSelection.snap(selection, 'A', false, listOf(500), 1999, true))
    }

    @Test fun lockedCueMovementRejectsACueThatWouldPushTheOtherHandlePastTheSource() {
        val selection = Range(1000, 4000)
        // Clamping would keep the length but would no longer put A or B at the selected cue.
        assertNull(ClipSelection.snap(selection, 'A', true, listOf(5500), 6000, true))
        assertNull(ClipSelection.snap(selection, 'B', false, listOf(500), 6000, true))
        assertEquals(Range(3000, 6000), ClipSelection.snap(selection, 'A', true, listOf(3000), 6000, true))
        assertEquals(Range(0, 3000), ClipSelection.snap(selection, 'B', false, listOf(3000), 6000, true))
    }

    @Test fun markHistoryUndoesAndRedoesTheActualSelectionOrder() {
        val history = ClipSelection.History()
        val first = Range(1000, 2000)
        val second = Range(1200, 2400)
        val third = Range(1500, 2600)
        history.reset(first)
        history.record(second)
        history.record(third)
        assertEquals(second, history.undo())
        assertEquals(first, history.undo())
        assertNull(history.undo())
        assertEquals(second, history.redo())
        assertEquals(third, history.redo())
        assertNull(history.redo())
        assertEquals(third, history.current)
    }

    @Test fun aNewSelectionAfterUndoDropsTheOldRedoBranch() {
        val history = ClipSelection.History()
        val first = Range(0, 1000)
        val abandoned = Range(1000, 2000)
        val replacement = Range(2000, 3000)
        history.reset(first)
        history.record(abandoned)
        assertEquals(first, history.undo())
        assertTrue(history.canRedo)
        history.record(replacement)
        assertFalse(history.canRedo)
        assertNull(history.redo())
        assertEquals(first, history.undo())
        assertEquals(replacement, history.redo())
    }

    @Test fun recordingAnUnchangedSelectionDoesNotConsumeHistoryOrDiscardRedo() {
        val history = ClipSelection.History()
        val first = Range(0, 1000)
        val second = Range(1000, 2000)
        history.reset(first)
        history.record(first)
        assertFalse(history.canUndo)
        history.record(second)
        history.undo()
        history.record(first)
        assertFalse(history.canUndo)
        assertTrue(history.canRedo)
        assertEquals(second, history.redo())
    }

    @Test fun markHistoryKeepsOnlyTheConfiguredNumberOfPreviousSelections() {
        val history = ClipSelection.History(capacity = 2)
        val ranges = (0L..3L).map { Range(it * 1000, it * 1000 + 500) }
        history.reset(ranges[0])
        ranges.drop(1).forEach(history::record)
        assertEquals(ranges[2], history.undo())
        assertEquals(ranges[1], history.undo())
        assertNull(history.undo())
        assertEquals(ranges[2], history.redo())
        assertEquals(ranges[3], history.redo())
    }

    @Test fun changingSourceOrPrivateSessionErasesAllOldMarksIncludingRedo() {
        val history = ClipSelection.History()
        val privateFirst = Range(10_000, 20_000)
        val privateSecond = Range(15_000, 25_000)
        history.reset(privateFirst)
        history.record(privateSecond)
        history.undo()
        assertTrue(history.canRedo)
        history.reset()
        assertEquals(Range(-1, -1), history.current)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)
        assertNull(history.undo())
        assertNull(history.redo())
        val otherVideo = Range(200, 500)
        history.record(otherVideo)
        assertEquals(Range(-1, -1), history.undo())
        assertNull(history.undo())
        assertEquals(otherVideo, history.redo())
        history.reset(Range(0, 2000))
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)
    }

    @Test fun editableTimesRoundTripEveryMillisecondAndKeepTheExistingTenthsStyle() {
        assertEquals("2:48.8", Format.exact(168_800))
        assertEquals("0:00.001", Format.exact(1))
        assertEquals("0:00.01", Format.exact(10))
        assertEquals("0:00.1", Format.exact(100))
        assertEquals("0:01.0", Format.exact(1000))
        for (fraction in 0L..999L) {
            val position = 3_600_000L + fraction
            assertEquals("$position", position, Format.parseTime(Format.exact(position)))
        }
        for (position in listOf(0L, 59_999L, 60_000L, 168_800L, 86_399_999L, 2_147_483_647L)) {
            assertEquals("$position", position, Format.parseTime(Format.exact(position)))
        }
    }

    @Test fun editableTimesUseStableDecimalPunctuationAndClampUnknownNegativeTimes() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("2:48.801", Format.exact(168_801))
            assertEquals(168_801L, Format.parseTime(Format.exact(168_801)))
            assertEquals("0:00.0", Format.exact(-1))
            assertEquals("0:00.0", Format.exact(Long.MIN_VALUE))
        } finally {
            Locale.setDefault(before)
        }
    }
}
