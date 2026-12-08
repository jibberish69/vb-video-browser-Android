package app.videobrowser.player.edits

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit

/**
 * Whole-edit authoring gate. Invoke after staged decoding and before committing
 * an editor change, accepting a Store/import write, or accepting a preview/export snapshot.
 *
 * EditRenderPlan.compile and CaptionResolver.compile deliberately DO NOT call this gate.
 * Their defensive timing/source behavior is useful independently, but successful render
 * compilation alone does not mean a project is valid authoring data. A staging caller must
 * reject Invalid without truncating cues, repairing IDs or mutating the original edit.
 *
 * Repeats and split descendants share authored IDs. Their expanded render occurrences are
 * not an authoring limit: three cues repeated 99 times legitimately resolve to 297 cues.
 */
internal object CaptionAuthoring {
    const val MAX_FIXED_CAPTIONS = 200
    const val MAX_DISTINCT_CLIP_CAPTIONS = 200
    const val MAX_CLIP_CAPTIONS_PER_PART = 200

    enum class Code {
        FIXED_LIMIT,
        FIXED_SHAPE,
        CLIP_PART_LIMIT,
        CLIP_TOTAL_LIMIT,
        CLIP_SHAPE,
        DUPLICATE_ID_IN_PART,
        CLIP_ID_CONFLICT,
        PART_SOURCE_BOUNDS,
        CUE_SOURCE_BOUNDS,
        INVALID_RENDER_PLAN,
    }

    data class Problem(val code: Code, val path: String, val message: String)

    sealed interface Result {
        data object Valid : Result
        data class Invalid(val problems: List<Problem>) : Result
    }

    /** Collect bounded-value/identity problems without modifying any authored values. */
    fun validate(edit: Edit): Result {
        val problems = ArrayList<Problem>()
        if (edit.layers.captions.size > MAX_FIXED_CAPTIONS) problems += Problem(
            Code.FIXED_LIMIT, "layers.captions", "At most $MAX_FIXED_CAPTIONS fixed captions are supported.",
        )
        edit.layers.captions.forEachIndexed { index, cue ->
            try {
                require(cue.startMs >= 0 && cue.endMs > cue.startMs) { "Fixed caption times must satisfy 0 <= start < end." }
                require(cue.text.isNotBlank() && cue.text.length <= 400) { "Fixed caption text must contain 1 to 400 characters and not be blank." }
                CaptionClock.msToUs(cue.startMs, "fixed caption start")
                CaptionClock.msToUs(cue.endMs, "fixed caption end")
            } catch (error: IllegalArgumentException) {
                problems += Problem(Code.FIXED_SHAPE, "layers.captions[$index]", error.message ?: "Invalid fixed caption.")
            }
        }

        val identities = LinkedHashMap<String, Identity>()
        edit.parts.forEachIndexed { partIndex, part ->
            val partPath = "parts[$partIndex]"
            if (part.clipCaptions.size > MAX_CLIP_CAPTIONS_PER_PART) problems += Problem(
                Code.CLIP_PART_LIMIT, "$partPath.clipCaptions",
                "At most $MAX_CLIP_CAPTIONS_PER_PART authored captions are supported in one part.",
            )
            val knownDurationMs = part.video.durationMs.takeIf { it > 0 }
            if (knownDurationMs != null && part.end > knownDurationMs) problems += Problem(
                Code.PART_SOURCE_BOUNDS, partPath, "The part ends after its known source duration.",
            )
            val localIds = HashSet<String>()
            part.clipCaptions.forEachIndexed { cueIndex, cue ->
                val cuePath = "$partPath.clipCaptions[$cueIndex]"
                try {
                    CaptionResolver.validate(cue)
                } catch (error: IllegalArgumentException) {
                    problems += Problem(Code.CLIP_SHAPE, cuePath, error.message ?: "Invalid clip caption.")
                }
                if (!localIds.add(cue.id)) problems += Problem(
                    Code.DUPLICATE_ID_IN_PART, cuePath, "A caption ID appears more than once in this part.",
                )
                val identity = Identity(part.video.key, part.video.uri, cue)
                val previous = identities.putIfAbsent(cue.id, identity)
                if (previous != null && previous != identity) problems += Problem(
                    Code.CLIP_ID_CONFLICT, cuePath,
                    "A shared caption ID has different authored content or a different source key/URI.",
                )
                if (knownDurationMs != null && cue.sourceEndMs > knownDurationMs) problems += Problem(
                    Code.CUE_SOURCE_BOUNDS, cuePath, "The caption ends after its known source duration.",
                )
            }
        }
        if (identities.size > MAX_DISTINCT_CLIP_CAPTIONS) problems += Problem(
            Code.CLIP_TOTAL_LIMIT, "parts[].clipCaptions",
            "At most $MAX_DISTINCT_CLIP_CAPTIONS distinct clip caption IDs are supported in an edit; repeats and split descendants count once.",
        )

        // Source/speed/transition and checked-duration errors become typed staging failures.
        // No cycle: neither render-plan compilation nor resolver compilation calls this gate.
        try {
            EditRenderPlan.compile(edit)
        } catch (error: IllegalArgumentException) {
            problems += Problem(Code.INVALID_RENDER_PLAN, "parts", error.message ?: "Invalid render plan.")
        } catch (error: IllegalStateException) {
            problems += Problem(Code.INVALID_RENDER_PLAN, "parts", error.message ?: "Invalid render plan.")
        }
        return if (problems.isEmpty()) Result.Valid else Result.Invalid(immutableList(problems))
    }

    private data class Identity(val sourceKey: String, val sourceUri: String, val cue: ClipCaption)
}
