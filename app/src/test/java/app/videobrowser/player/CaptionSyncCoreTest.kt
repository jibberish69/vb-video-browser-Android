package app.videobrowser.player

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.CaptionResolver
import app.videobrowser.player.edits.CaptionSchedule
import app.videobrowser.player.edits.ClipCaptionEdits
import app.videobrowser.player.edits.EditRenderPlan
import app.videobrowser.player.edits.ResolvedCaption
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** JVM timing/ownership regressions. Actual decoder acceptance is tested separately. */
class CaptionSyncCoreTest {
    private val source = VideoRef("content://fixture/a", "A.mp4", 100, durationMs = 20_000)
    private val cue = ClipCaption("cue-a", 12_000, 14_000, "Follow the action")
    private val first = EditPart(source, 10_000, 16_000, speed = 2f, clipCaptions = listOf(cue))
    private val fixed = TimedCaption(1_000, 2_000, "Fixed on timeline")

    private fun edit(
        parts: List<EditPart> = listOf(first),
        captions: List<TimedCaption> = emptyList(),
        blend: Boolean = false,
        fadeMs: Long = 0,
    ) = Edit("caption-test", "Caption test", parts, loop = true, created = 1, updated = 1,
        blend = blend, fadeMs = fadeMs, layers = TimelineLayers(captions = captions))

    private fun clipIntervals(schedule: CaptionSchedule): List<Pair<Long, Long>> =
        schedule.cues.filter { it.kind == ResolvedCaption.Kind.CLIP }.map { it.startUs to it.endUs }

    private fun invalid(block: () -> Unit) {
        try {
            block()
            fail("Expected an explicit validation failure")
        } catch (_: IllegalArgumentException) {
            // Expected. Input must not be saturated, reinterpreted or partially accepted.
        }
    }

    @Test fun sourceCueChangesWithSpeedWithoutChangingAuthoringTimes() {
        val original = edit(captions = listOf(fixed))
        assertEquals(listOf(1_000_000L to 2_000_000L), clipIntervals(CaptionResolver.compile(original)))
        val slower = original.copy(parts = listOf(first.copy(speed = 0.5f)))
        assertEquals(listOf(4_000_000L to 8_000_000L), clipIntervals(CaptionResolver.compile(slower)))
        assertEquals(cue, slower.parts.single().clipCaptions.single())
        assertEquals(listOf(fixed), slower.layers.captions)
        assertEquals(1_000_000L to 2_000_000L, CaptionResolver.compile(slower).cues
            .single { it.kind == ResolvedCaption.Kind.FIXED }.let { it.startUs to it.endUs })
    }

    @Test fun reorderAndRemovalFollowContainmentWhileFixedTimesStayUnchanged() {
        val other = EditPart(source.copy(uri = "content://fixture/b", name = "B.mp4"), 0, 2_000)
        val original = edit(listOf(first, other), listOf(fixed))
        val moved = original.copy(parts = original.parts.reversed())
        assertEquals(listOf(3_000_000L to 4_000_000L), clipIntervals(CaptionResolver.compile(moved)))
        val removed = moved.copy(parts = listOf(other))
        assertTrue(clipIntervals(CaptionResolver.compile(removed)).isEmpty())
        assertEquals(listOf(fixed), removed.layers.captions)
        assertEquals(listOf(cue), original.parts.first().clipCaptions)
    }

    @Test fun repeatsGenerateSeparateOccurrencesWithoutPersistingDuplicatedCues() {
        val repeated = edit(List(3) { first })
        val schedule = CaptionResolver.compile(repeated)
        assertEquals(listOf(1_000_000L to 2_000_000L, 4_000_000L to 5_000_000L,
            7_000_000L to 8_000_000L), clipIntervals(schedule))
        assertEquals(3, schedule.cues.map { it.runIndex }.distinct().size)
        assertTrue(repeated.parts.all { it.clipCaptions == listOf(cue) })
        assertEquals(listOf(1_000_000L to 2_000_000L), clipIntervals(CaptionResolver.compile(
            repeated.copy(parts = repeated.parts.take(1)))))
    }

    @Test fun repeatedFullClipCuesRemainIndependentDuringTheirBlend() {
        val full = first.copy(clipCaptions = listOf(cue.copy(sourceStartMs = 10_000, sourceEndMs = 16_000)))
        val schedule = CaptionResolver.compile(edit(listOf(full, full), blend = true, fadeMs = 1_000))
        assertEquals(listOf(0L to 3_000_000L, 2_000_000L to 5_000_000L), clipIntervals(schedule))
        assertEquals(2, schedule.activeAt(2_500_000).size)
        assertEquals(2, schedule.activeAt(2_500_000).map { it.runIndex }.distinct().size)
    }

    @Test fun splitCueUnionsOnlyItsSourceContiguousFragments() {
        val left = first.copy(end = 13_000)
        val right = first.copy(start = 13_000)
        val schedule = CaptionResolver.compile(edit(listOf(left, right)))
        assertEquals(listOf(1_000_000L to 2_000_000L), clipIntervals(schedule))
        assertEquals(listOf(0, 1), schedule.cues.single().sourcePartIndices)
        assertEquals(listOf(cue), left.clipCaptions)
        assertEquals(listOf(cue), right.clipCaptions)
        assertEquals(1, schedule.activeAt(1_500_000).size)
    }

    @Test fun splitWithOneSecondRequestedBlendUsesActualCappedOverlap() {
        val original = edit(listOf(first.copy(end = 13_000), first.copy(start = 13_000)),
            captions = listOf(fixed), blend = true, fadeMs = 1_000)
        val plan = EditRenderPlan.compile(original)
        assertEquals(listOf(0L, 750_000L), plan.spans.map { it.startUs })
        assertEquals(listOf(0L, 750_000L), plan.spans.map { it.overlapInUs })
        assertEquals(listOf(750_000L, 0L), plan.spans.map { it.overlapOutUs })
        assertEquals(2_250_000L, plan.totalUs)
        val schedule = CaptionResolver.compile(plan)
        assertEquals(listOf(750_000L to 1_500_000L), clipIntervals(schedule))
        assertEquals(listOf(fixed), original.layers.captions)
        assertEquals(1_000_000L to 2_000_000L, schedule.cues.single {
            it.kind == ResolvedCaption.Kind.FIXED
        }.let { it.startUs to it.endUs })
        assertEquals(1, schedule.activeAt(1_250_000).count { it.kind == ResolvedCaption.Kind.CLIP })
    }

    @Test fun repeatedSplitPairsKeepTwoRunsInLeftRightOrder() {
        val pair = listOf(first.copy(end = 13_000), first.copy(start = 13_000))
        val schedule = CaptionResolver.compile(edit(pair + pair, blend = true, fadeMs = 1_000))
        assertEquals(listOf(750_000L to 1_500_000L, 2_250_000L to 3_000_000L), clipIntervals(schedule))
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), schedule.cues.map { it.sourcePartIndices })
        assertNotEquals(schedule.cues[0].runIndex, schedule.cues[1].runIndex)
    }

    @Test fun sourceGapOrUriChangePreventsAccidentalSplitDeduplication() {
        val left = first.copy(end = 13_000)
        val gapRight = first.copy(start = 13_200)
        val gap = CaptionResolver.compile(edit(listOf(left, gapRight), blend = true, fadeMs = 1_000))
        assertEquals(2, gap.cues.size)
        val differentUri = first.copy(start = 13_000, video = source.copy(uri = "content://fixture/another-copy"))
        val changedSource = CaptionResolver.compile(edit(listOf(left, differentUri), blend = true, fadeMs = 1_000))
        assertEquals(2, changedSource.cues.size)
        assertEquals(2, changedSource.activeAt(1_100_000).size)
    }

    @Test fun sourceKeyChangeAlsoPreventsAccidentalSplitDeduplication() {
        val left = first.copy(end = 13_000)
        val right = first.copy(start = 13_000, video = source.copy(name = "Different.mp4"))
        val schedule = CaptionResolver.compile(edit(listOf(left, right), blend = true, fadeMs = 1_000))
        assertEquals(2, schedule.cues.size)
        assertEquals(2, schedule.activeAt(1_100_000).size)
    }

    @Test fun sameTextWithDifferentIdsIsNotDeduplicated() {
        val independentlyAuthored = first.copy(clipCaptions = listOf(cue, cue.copy(id = "another-cue")))
        val schedule = CaptionResolver.compile(edit(listOf(independentlyAuthored)))
        assertEquals(2, schedule.cues.size)
        assertEquals(listOf(cue.id, "another-cue"), schedule.activeAt(1_100_000).map { it.cueId })
    }

    @Test fun independentEditOfOneSplitChildForksIdentityAndKeepsBothTexts() {
        val left = first.copy(end = 13_000)
        val right = ClipCaptionEdits.replace(first.copy(start = 13_000), cue.id,
            12_000, 14_000, "Independent right caption") { "forked-cue" }
        val schedule = CaptionResolver.compile(edit(listOf(left, right), blend = true, fadeMs = 1_000))
        assertEquals(listOf(cue.text, "Independent right caption"), schedule.activeAt(1_100_000).map { it.text })
        assertEquals(cue.id, left.clipCaptions.single().id)
        assertEquals("forked-cue", right.clipCaptions.single().id)
    }

    @Test fun trimAndReextendPreserveOriginalSourceAnchorsIncludingDormantCues() {
        val trimmed = first.copy(start = 13_000)
        assertEquals(listOf(0L to 500_000L), clipIntervals(CaptionResolver.compile(edit(listOf(trimmed)))))
        val outside = first.copy(start = 14_000)
        assertTrue(clipIntervals(CaptionResolver.compile(edit(listOf(outside)))).isEmpty())
        assertEquals(cue, outside.clipCaptions.single())
        val extended = outside.copy(start = 10_000)
        assertEquals(listOf(1_000_000L to 2_000_000L), clipIntervals(CaptionResolver.compile(edit(listOf(extended)))))
        assertEquals(cue, extended.clipCaptions.single())
    }

    @Test fun fixedOutOfRangeCuesAreOnlyClippedInTheDerivedSchedule() {
        val beyond = TimedCaption(2_500, 8_000, "Runs beyond this edit")
        val absent = TimedCaption(5_000, 7_000, "Outside edit")
        val original = edit(captions = listOf(beyond, absent))
        val schedule = CaptionResolver.compile(original)
        val visible = schedule.cues.filter { it.kind == ResolvedCaption.Kind.FIXED }
        assertEquals(listOf(2_500_000L to 3_000_000L), visible.map { it.startUs to it.endUs })
        assertEquals(listOf(beyond, absent), original.layers.captions)
    }

    @Test fun fadeThroughBlackDoesNotCreateOverlap() {
        val plan = EditRenderPlan.compile(edit(listOf(first, first), fadeMs = 1_000, blend = false))
        assertEquals(0L, plan.requestedBlendUs)
        assertEquals(listOf(0L, 3_000_000L), plan.spans.map { it.startUs })
        assertTrue(plan.spans.all { it.overlapInUs == 0L && it.overlapOutUs == 0L })
        assertEquals(6_000_000L, plan.totalUs)
    }

    @Test fun highSpeedShortPartsCapOverlapAtHalfOfActualMicrosecondDuration() {
        val tiny = EditPart(source, 0, 200, speed = 16f)
        val plan = EditRenderPlan.compile(edit(listOf(tiny, tiny), blend = true, fadeMs = 2_000))
        assertEquals(listOf(12_500L, 12_500L), plan.spans.map { it.durationUs })
        assertEquals(6_250L, plan.spans[1].startUs)
        assertEquals(6_250L, plan.spans[1].overlapInUs)
        assertEquals(18_750L, plan.totalUs)
    }

    @Test fun blendEnvelopeUsesTheSameMicrosecondSpansAsCaptionPlacement() {
        val plan = EditRenderPlan.compile(edit(listOf(first, first), blend = true, fadeMs = 1_000))
        val outgoing = plan.spans[0]
        val incoming = plan.spans[1]
        assertEquals(1f, outgoing.blendWeightAtLocalUs(0), 0f)
        assertEquals(0.5f, outgoing.blendWeightAtLocalUs(2_500_000), 0f)
        assertEquals(0f, incoming.blendWeightAtLocalUs(0), 0f)
        assertEquals(0.5f, incoming.blendWeightAtLocalUs(500_000), 0f)
        assertEquals(1f, incoming.blendWeightAtLocalUs(1_000_000), 0f)
        assertEquals(0f, incoming.blendWeightAtLocalUs(-1), 0f)
        assertEquals(0f, incoming.blendWeightAtLocalUs(incoming.durationUs), 0f)
    }

    @Test fun ninetyNineFractionalSpeedPartsDoNotAccumulateMillisecondRoundingDrift() {
        val fractional = EditPart(source, 0, 1_001, speed = 3f,
            clipCaptions = listOf(ClipCaption("last-ms", 1_000, 1_001, "Last millisecond")))
        val plan = EditRenderPlan.compile(edit(List(99) { fractional }))
        assertTrue(plan.spans.all { it.durationUs == 333_666L })
        assertEquals(33_032_934L, plan.totalUs)
        val last = CaptionResolver.compile(plan).cues.last()
        assertEquals(plan.spans.last().startUs + 333_333L, last.startUs)
        assertEquals(plan.totalUs, last.endUs)
    }

    @Test fun uiDurationAndSeekBoundsConvertOnlyTheFinalMicrosecondClock() {
        val fractional = EditPart(source, 0, 1_001, speed = 3f)
        val plan = EditRenderPlan.compile(edit(List(99) { fractional }))
        assertEquals(33_032_934L, plan.totalUs)
        assertEquals(33_033L, plan.durationMs)
        assertEquals(33_032L, plan.seekMaxMs)
        assertTrue(plan.seekMaxMs * 1_000L < plan.totalUs)
        assertTrue((plan.seekMaxMs + 1L) * 1_000L >= plan.totalUs)
        val integral = EditRenderPlan.compile(edit())
        assertEquals(3_000L, integral.durationMs)
        assertEquals(2_999L, integral.seekMaxMs)
        val empty = EditRenderPlan.compile(edit(parts = emptyList()))
        assertEquals(0L, empty.durationMs)
        assertEquals(0L, empty.seekMaxMs)
    }

    @Test fun halfOpenEndpointsAndArbitrarySeeksHaveNoStickyCaptionState() {
        val schedule = CaptionResolver.compile(edit())
        assertTrue(schedule.activeAt(999_999).isEmpty())
        assertEquals(1, schedule.activeAt(1_000_000).size)
        assertEquals(1, schedule.activeAt(1_999_999).size)
        assertTrue(schedule.activeAt(2_000_000).isEmpty())
        assertEquals(1, schedule.activeAt(1_250_000).size)
        assertTrue(schedule.activeAt(-1).isEmpty())
        assertTrue(schedule.activeAt(schedule.plan.totalUs).isEmpty())
        assertTrue(schedule.activeAt(0).isEmpty())
        assertEquals(1, schedule.activeAt(1_000_000).size)
    }

    @Test fun fixedCaptionsStackBeforeClipCaptionsInAuthoredOrder() {
        val firstFixed = TimedCaption(1_100, 1_900, "First fixed")
        val secondFixed = TimedCaption(0, 3_000, "Second fixed")
        val schedule = CaptionResolver.compile(edit(captions = listOf(firstFixed, secondFixed)))
        assertEquals(listOf("First fixed", "Second fixed", cue.text), schedule.activeAt(1_200_000).map { it.text })
    }

    @Test fun intervalIndexMatchesHalfOpenSpecificationAcrossRandomBackwardSeeks() {
        val random = Random(47)
        val captions = List(200) { index ->
            val start = random.nextInt(15_000).toLong()
            TimedCaption(start, start + random.nextInt(1_000) + 1, "caption-$index")
        }
        val schedule = CaptionResolver.compile(edit(listOf(EditPart(source, 0, 20_000)), captions))
        repeat(500) {
            val timeUs = random.nextInt(20_001).toLong() * 1_000 + random.nextInt(1_000)
            val expected = captions.filter { timeUs >= it.startMs * 1_000 && timeUs < it.endMs * 1_000 }.map { it.text }
            assertEquals("seek at $timeUs", expected, schedule.activeAt(timeUs).map { it.text })
        }
    }

    @Test fun acceptedPlanIsIsolatedFromLaterMutationsOfCallerLists() {
        val mutableCues = mutableListOf(cue)
        val mutableParts = mutableListOf(first.copy(clipCaptions = mutableCues))
        val mutableFixed = mutableListOf(fixed)
        val plan = EditRenderPlan.compile(edit(mutableParts, mutableFixed))
        mutableCues.clear()
        mutableParts.clear()
        mutableFixed.clear()
        val schedule = CaptionResolver.compile(plan)
        assertEquals(1, plan.spans.size)
        assertEquals(listOf(fixed), plan.edit.layers.captions)
        assertEquals(listOf(cue), plan.edit.parts.single().clipCaptions)
        assertEquals(listOf(fixed.text, cue.text), schedule.activeAt(1_250_000).map { it.text })
    }

    @Test fun copyingRemintsOncePerTemplateAndLeavesOriginalAndRepeatedCopiesIndependent() {
        var calls = 0
        val copied = ClipCaptionEdits.remintCopy(first) { "copy-${++calls}" }
        assertEquals(1, calls)
        assertEquals("copy-1", copied.clipCaptions.single().id)
        assertEquals(cue.id, first.clipCaptions.single().id)
        assertTrue(List(3) { copied }.all { it.clipCaptions.single().id == "copy-1" })
        val edited = ClipCaptionEdits.replace(copied, "copy-1", 12_000, 14_000, "Changed copy") { "changed-copy" }
        assertEquals(cue.text, first.clipCaptions.single().text)
        assertEquals(cue.text, copied.clipCaptions.single().text)
        assertEquals("Changed copy", edited.clipCaptions.single().text)
    }

    @Test fun captionFreeCopiesAndUnchangedCaptionEditsAreTrueNoOps() {
        val plain = first.copy(clipCaptions = emptyList())
        assertSame(plain, ClipCaptionEdits.remintCopy(plain) { error("Factory must not be called") })
        assertSame(first, ClipCaptionEdits.replace(first, cue.id, cue.sourceStartMs, cue.sourceEndMs, cue.text) {
            error("Factory must not be called")
        })
    }

    @Test fun invalidSpeedsSourceRangesAndTransitionInputsFailExplicitly() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1f, 16.1f).forEach { speed ->
            invalid { EditRenderPlan.compile(edit(listOf(first.copy(speed = speed)))) }
        }
        invalid { EditRenderPlan.compile(edit(listOf(first.copy(start = -1)))) }
        invalid { EditRenderPlan.compile(edit(listOf(first.copy(end = first.start)))) }
        invalid { EditRenderPlan.compile(edit(listOf(first.copy(end = first.start + 199)))) }
        invalid { EditRenderPlan.compile(edit(fadeMs = -1)) }
        invalid { EditRenderPlan.compile(edit(fadeMs = 2_001)) }
        assertTrue(EditRenderPlan.compile(edit(listOf(first.copy(speed = 0.1f)))).totalUs > 0)
    }

    @Test fun timestampScalingAndAccumulationOverflowFailWithoutSaturation() {
        invalid { EditRenderPlan.compile(edit(listOf(first.copy(start = 0, end = Long.MAX_VALUE)))) }
        val huge = EditPart(source, 0, 9_000_000_000_000_000L, speed = 0.1f)
        invalid { EditRenderPlan.compile(edit(listOf(huge))) }
        val large = EditPart(source, 0, 4_000_000_000_000_000L)
        invalid { EditRenderPlan.compile(edit(List(3) { large })) }
        invalid { CaptionResolver.compile(edit(captions = listOf(TimedCaption(0, Long.MAX_VALUE, "bad")))) }
        invalid { CaptionResolver.compile(edit(listOf(first.copy(clipCaptions = listOf(cue.copy(sourceEndMs = Long.MAX_VALUE)))))) }
    }

    @Test fun malformedCuesAndCollidingIdFactoriesFailExplicitly() {
        val malformed = listOf(cue.copy(id = ""), cue.copy(sourceStartMs = -1),
            cue.copy(sourceEndMs = cue.sourceStartMs), cue.copy(text = " "), cue.copy(text = "x".repeat(401)))
        malformed.forEach { bad -> invalid { CaptionResolver.compile(edit(listOf(first.copy(clipCaptions = listOf(bad))))) } }
        invalid { CaptionResolver.compile(edit(listOf(first.copy(clipCaptions = listOf(cue, cue))))) }
        invalid { ClipCaptionEdits.remintCopy(first) { cue.id } }
        invalid { ClipCaptionEdits.replace(first, "missing", 12_000, 14_000, "changed") { "new" } }
    }

    @Test fun emptyEditAndUncaptionedLegacyEditProduceEmptySchedules() {
        val empty = CaptionResolver.compile(edit(parts = emptyList(), captions = listOf(fixed)))
        assertEquals(0L, empty.plan.totalUs)
        assertTrue(empty.cues.isEmpty())
        assertTrue(empty.activeAt(0).isEmpty())
        val legacy = CaptionResolver.compile(edit(listOf(first.copy(clipCaptions = emptyList()))))
        assertTrue(legacy.cues.isEmpty())
        assertEquals(3_000_000L, legacy.plan.totalUs)
    }
}
