package app.videobrowser.player

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.CaptionAuthoring
import app.videobrowser.player.edits.CaptionResolver
import org.junit.Assert.*
import org.junit.Test

/** Regressions for the explicit whole-edit staging gate, separately from Store integration. */
class CaptionAuthoringTest {
    private val source = VideoRef("content://fixture/a", "A.mp4", 100, durationMs = 20_000)
    private fun cue(index: Int = 0) = ClipCaption("cue-$index", 100, 300, "Caption $index")
    private fun part(cues: List<ClipCaption> = listOf(cue())) = EditPart(source, 0, 1_000, clipCaptions = cues)
    private fun edit(parts: List<EditPart> = listOf(part()), fixed: List<TimedCaption> = emptyList()) =
        Edit("authoring-test", "Authoring test", parts, created = 1, updated = 1,
            layers = TimelineLayers(captions = fixed))

    private fun valid(edit: Edit) {
        assertEquals(CaptionAuthoring.Result.Valid, CaptionAuthoring.validate(edit))
    }

    private fun invalid(edit: Edit, code: CaptionAuthoring.Code): List<CaptionAuthoring.Problem> {
        val result = CaptionAuthoring.validate(edit)
        assertTrue("Expected Invalid, got $result", result is CaptionAuthoring.Result.Invalid)
        val problems = (result as CaptionAuthoring.Result.Invalid).problems
        assertTrue("Missing $code in $problems", problems.any { it.code == code })
        assertTrue(problems.all { it.path.isNotBlank() && it.message.isNotBlank() })
        return problems
    }

    @Test fun twoHundredDistinctClipIdsAcrossManyPartsAreValid() {
        valid(edit(List(200) { index -> part(listOf(cue(index))) }))
    }

    @Test fun twoHundredAndOneAcrossPartsFailWithoutTruncatingAnyCue() {
        val original = edit(List(201) { index -> part(listOf(cue(index))) })
        val before = original.parts.map { it.clipCaptions.toList() }
        invalid(original, CaptionAuthoring.Code.CLIP_TOTAL_LIMIT)
        assertEquals(before, original.parts.map { it.clipCaptions })
        assertEquals(201, original.parts.sumOf { it.clipCaptions.size })
    }

    @Test fun perPartLimitAllowsTwoHundredAndRejectsTwoHundredAndOne() {
        valid(edit(listOf(part(List(200, ::cue)))))
        invalid(edit(listOf(part(List(201, ::cue)))), CaptionAuthoring.Code.CLIP_PART_LIMIT)
    }

    @Test fun ninetyNineRepeatsOfThreeAuthoredCuesCanRenderTwoHundredAndNinetySevenOccurrences() {
        val template = part(listOf(cue(0), cue(1), cue(2)))
        val repeated = edit(List(99) { template })
        valid(repeated)
        assertEquals(297, CaptionResolver.compile(repeated).cues.size)
        assertEquals(3, repeated.parts.flatMap { it.clipCaptions }.map { it.id }.distinct().size)
    }

    @Test fun splitDescendantsWithTheSameSourceAndPayloadCountOnce() {
        val full = part(listOf(cue().copy(sourceStartMs = 400, sourceEndMs = 700)))
        val split = edit(listOf(full.copy(end = 500), full.copy(start = 500)))
        valid(split)
        assertEquals(1, CaptionResolver.compile(split).cues.size)
        assertEquals(full.clipCaptions, split.parts.last().clipCaptions)
    }

    @Test fun anIdReusedForDifferentTextOrSourceTimesIsRejected() {
        val original = part()
        listOf(cue().copy(text = "Different"), cue().copy(sourceStartMs = 101),
            cue().copy(sourceEndMs = 301)).forEach { conflicting ->
            invalid(edit(listOf(original, part(listOf(conflicting)))), CaptionAuthoring.Code.CLIP_ID_CONFLICT)
        }
    }

    @Test fun anIdReusedForADifferentUriOrSourceKeyIsRejected() {
        val original = part()
        val sameKeyOtherUri = original.copy(video = source.copy(uri = "content://fixture/other"))
        val sameUriOtherKey = original.copy(video = source.copy(name = "Other.mp4"))
        invalid(edit(listOf(original, sameKeyOtherUri)), CaptionAuthoring.Code.CLIP_ID_CONFLICT)
        invalid(edit(listOf(original, sameUriOtherKey)), CaptionAuthoring.Code.CLIP_ID_CONFLICT)
    }

    @Test fun duplicateIdInsideOnePartFailsEvenWhenPayloadMatches() {
        invalid(edit(listOf(part(listOf(cue(), cue())))), CaptionAuthoring.Code.DUPLICATE_ID_IN_PART)
    }

    @Test fun twoHundredFixedCaptionsAreAllowedAndTwoHundredAndOneAreRejected() {
        val fixed = List(200) { index -> TimedCaption(0, 1_000, "Fixed $index") }
        valid(edit(fixed = fixed))
        val tooMany = edit(fixed = fixed + TimedCaption(0, 1_000, "Extra"))
        invalid(tooMany, CaptionAuthoring.Code.FIXED_LIMIT)
        assertEquals(201, tooMany.layers.captions.size)
        assertEquals("Extra", tooMany.layers.captions.last().text)
    }

    @Test fun knownSourceBoundsApplyToTheMediaAndNotToTheCurrentTrim() {
        val shortSource = source.copy(durationMs = 5_000)
        invalid(edit(listOf(part().copy(video = shortSource, end = 5_001))), CaptionAuthoring.Code.PART_SOURCE_BOUNDS)
        val beyondSource = cue().copy(sourceStartMs = 4_000, sourceEndMs = 5_001)
        invalid(edit(listOf(part(listOf(beyondSource)).copy(video = shortSource))), CaptionAuthoring.Code.CUE_SOURCE_BOUNDS)
        val dormant = cue().copy(sourceStartMs = 4_000, sourceEndMs = 5_000)
        val trimmed = part(listOf(dormant)).copy(video = shortSource)
        valid(edit(listOf(trimmed)))
        assertTrue(CaptionResolver.compile(edit(listOf(trimmed))).cues.isEmpty())
        assertEquals(dormant, trimmed.clipCaptions.single())
    }

    @Test fun unknownMediaDurationDoesNotInventSourceBounds() {
        val cueBeyondCurrentTrim = cue().copy(sourceStartMs = 30_000, sourceEndMs = 31_000)
        valid(edit(listOf(part(listOf(cueBeyondCurrentTrim)).copy(video = source.copy(durationMs = 0)))))
        valid(edit(listOf(part(listOf(cueBeyondCurrentTrim)).copy(video = source.copy(durationMs = -1)))))
    }

    @Test fun malformedCueValuesBecomeTypedProblemsWithoutNormalizingTextOrTimes() {
        val malformed = cue().copy(text = "x".repeat(401))
        val original = edit(listOf(part(listOf(malformed))))
        invalid(original, CaptionAuthoring.Code.CLIP_SHAPE)
        assertEquals(401, original.parts.single().clipCaptions.single().text.length)
        assertEquals(malformed, original.parts.single().clipCaptions.single())
        invalid(edit(fixed = listOf(TimedCaption(0, Long.MAX_VALUE, "Too large"))), CaptionAuthoring.Code.FIXED_SHAPE)
        invalid(edit(listOf(part(listOf(cue().copy(sourceStartMs = -1))))), CaptionAuthoring.Code.CLIP_SHAPE)
    }

    @Test fun sourceSpeedAndOverflowFailuresAreReturnedAsTypedPlanProblems() {
        invalid(edit(listOf(part().copy(speed = Float.NaN))), CaptionAuthoring.Code.INVALID_RENDER_PLAN)
        invalid(edit(listOf(part().copy(end = 199))), CaptionAuthoring.Code.INVALID_RENDER_PLAN)
        invalid(edit(listOf(part().copy(end = Long.MAX_VALUE))), CaptionAuthoring.Code.INVALID_RENDER_PLAN)
        invalid(edit().copy(fadeMs = -1), CaptionAuthoring.Code.INVALID_RENDER_PLAN)
    }

    @Test fun exactValidValuesIncludingWhitespaceUnicodeAndDormantTimesArePreserved() {
        val exactCue = ClipCaption("  stable-id  ", 5_000, 6_000, "  café | 日本語 | 🙂\n next line\t  ")
        val exactFixed = TimedCaption(20_000, 30_000, "  still fixed  ")
        val original = edit(listOf(part(listOf(exactCue))), listOf(exactFixed))
        valid(original)
        assertEquals(listOf(exactCue), original.parts.single().clipCaptions)
        assertEquals(listOf(exactFixed), original.layers.captions)
    }

    @Test fun anEmptyEditRemainsValidForTheExistingClearAndUndoWorkflow() {
        valid(edit(parts = emptyList()))
        valid(edit(parts = emptyList(), fixed = listOf(TimedCaption(1_000, 2_000, "Retained by session history"))))
    }
}
