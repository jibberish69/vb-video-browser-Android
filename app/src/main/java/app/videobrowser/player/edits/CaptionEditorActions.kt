package app.videobrowser.player.edits

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.player.TimelineMath
import kotlin.math.roundToLong

/** Non-mutating authoring operations. The activity accepts their complete edit in one history step. */
internal object CaptionEditorActions {
    data class Draft(val previousId: String?, val sourceStartMs: Long, val sourceEndMs: Long, val text: String)

    data class FollowConversion(
        val fixedIndex: Int,
        val partIndex: Int,
        val blockIndex: Int,
        val sourceStartMs: Long,
        val sourceEndMs: Long,
        val text: String,
        val repeats: Int,
        val outputStartUs: Long,
        val outputEndUs: Long,
    )

    fun problem(edit: Edit): String? = (CaptionAuthoring.validate(edit) as? CaptionAuthoring.Result.Invalid)
        ?.problems?.firstOrNull()?.let { "${it.message} (${it.path})" }

    fun requireValid(edit: Edit): Edit {
        val message = problem(edit)
        require(message == null) { message.orEmpty() }
        return edit
    }

    /** A copied block consumes new authored identities only after the complete copy passes limits. */
    fun copyBlock(edit: Edit, index: Int, idFactory: () -> String = { java.util.UUID.randomUUID().toString() }): Edit {
        val blocks = TimelineMath.blocks(edit.parts)
        val ids = edit.parts.flatMap { it.clipCaptions }.mapTo(HashSet()) { it.id }
        var n = 0
        val staged = TimelineCommands.appendCopy(blocks, index) {
            var id: String
            do { id = "caption-copy-draft:${n++}" } while (id in ids)
            id
        }
        requireValid(edit.copy(parts = TimelineMath.parts(staged)))
        val copied = TimelineCommands.appendCopy(blocks, index) {
            idFactory().also { require(it.isNotBlank() && it.length <= 128 && ids.add(it)) { "A copied caption needs an independent, unique ID." } }
        }
        return requireValid(edit.copy(parts = TimelineMath.parts(copied)))
    }

    fun signedTime(ms: Long): String = if (ms < 0) "−${TimelineCaptionEditor.time(-ms)}" else TimelineCaptionEditor.time(ms)

    /** Authoring coordinates must round-trip exactly, including very large dormant source times. */
    fun parseTimeMs(value: String): Long {
        val clean = value.trim().replace(',', '.')
        require(clean.length in 1..64) { "Enter a time such as 0:02.500." }
        val parts = clean.split(':')
        require(parts.size in 1..3 && parts.all { it.isNotEmpty() }) { "Use seconds, minutes:seconds or hours:minutes:seconds." }
        val seconds = parts.last().split('.')
        require(seconds.size in 1..2 && seconds[0].all(Char::isDigit) && seconds[0].isNotEmpty() &&
            (seconds.size == 1 || seconds[1].length in 1..3 && seconds[1].all(Char::isDigit))) {
            "Use at most three decimal digits for millisecond times."
        }
        val whole = parts.dropLast(1).map {
            require(it.all(Char::isDigit)) { "Hours and minutes must be whole numbers." }
            requireNotNull(it.toLongOrNull()) { "Caption time is too large." }
        }
        val sec = requireNotNull(seconds[0].toLongOrNull()) { "Caption time is too large." }
        require(parts.size == 1 || sec < 60) { "Seconds after a colon must be less than 60." }
        require(whole.size < 2 || whole[1] < 60) { "Minutes after hours must be less than 60." }
        val fraction = seconds.getOrNull(1)?.padEnd(3, '0')?.toLong() ?: 0L
        val ms = try {
            val prefix = whole.fold(0L) { total, component -> Math.addExact(Math.multiplyExact(total, 60L), component) }
            val totalSeconds = Math.addExact(Math.multiplyExact(prefix, 60L), sec)
            Math.addExact(Math.multiplyExact(totalSeconds, 1000L), fraction)
        } catch (_: ArithmeticException) { throw IllegalArgumentException("Caption time is too large.") }
        CaptionClock.msToUs(ms, "caption time")
        return ms
    }

    private fun offset(text: String): Long {
        val clean = text.trim()
        val negative = clean.startsWith('-') || clean.startsWith('−')
        val magnitude = parseTimeMs(if (negative) clean.drop(1) else clean)
        return if (negative) -magnitude else magnitude
    }

    fun draft(part: EditPart, previousId: String?, start: String, end: String, text: String): Draft {
        val a = try { Math.addExact(part.start, offset(start)) } catch (_: ArithmeticException) { throw IllegalArgumentException("Caption start is too large.") }
        val b = try { Math.addExact(part.start, offset(end)) } catch (_: ArithmeticException) { throw IllegalArgumentException("Caption end is too large.") }
        val candidate = ClipCaption("validation", a, b, text)
        CaptionResolver.validate(candidate)
        require(part.video.durationMs <= 0 || b <= part.video.durationMs) { "The caption ends after the source video." }
        return Draft(previousId, a, b, text)
    }

    /** Validate the complete candidate before asking for any real cue IDs. */
    fun editClip(
        edit: Edit,
        blockIndex: Int,
        drafts: List<Draft>,
        idFactory: () -> String = { java.util.UUID.randomUUID().toString() },
    ): Edit {
        val blocks = TimelineMath.blocks(edit.parts)
        val block = requireNotNull(blocks.getOrNull(blockIndex)) { "This clip is no longer in the timeline." }
        require(drafts.size <= CaptionAuthoring.MAX_CLIP_CAPTIONS_PER_PART) { "At most 200 captions can belong to one clip." }
        val old = block.part.clipCaptions.associateBy { it.id }
        val previous = drafts.mapNotNull { it.previousId }
        require(previous.distinct().size == previous.size && previous.all { it in old }) { "The caption list changed. Open it again." }
        val allIds = edit.parts.flatMap { it.clipCaptions }.mapTo(HashSet()) { it.id }

        fun candidate(factory: () -> String): Edit {
            val used = allIds.toMutableSet()
            fun fresh(): String = factory().also {
                require(it.isNotBlank() && it.length <= 128 && used.add(it)) { "A new caption needs a unique ID." }
            }
            val cues = drafts.map { row ->
                val prior = row.previousId?.let(old::get)
                if (prior == null) ClipCaption(fresh(), row.sourceStartMs, row.sourceEndMs, row.text)
                else if (prior.sourceStartMs == row.sourceStartMs && prior.sourceEndMs == row.sourceEndMs && prior.text == row.text) prior
                else ClipCaptionEdits.replace(block.part, prior.id, row.sourceStartMs, row.sourceEndMs, row.text, ::fresh)
                    .clipCaptions.first { it.id != prior.id && it.id !in old }
            }
            val changed = blocks.toMutableList().also { it[blockIndex] = block.copy(part = block.part.copy(clipCaptions = immutableList(cues))) }
            return edit.copy(parts = TimelineMath.parts(TimelineMath.tidy(changed)))
        }

        var provisional = 0
        val staged = candidate {
            var id: String
            do { id = "caption-draft:${provisional++}" } while (id in allIds)
            id
        }
        requireValid(staged)
        if (TimelineHistory.sameContent(edit, staged)) return edit
        return requireValid(candidate(idFactory))
    }

    fun fixed(start: String, end: String, text: String, original: TimedCaption?, plan: EditRenderPlan): TimedCaption {
        val a = parseTimeMs(start)
        val b = parseTimeMs(end)
        require(b > a) { "Enter a start before the end, such as 0:01.000 to 0:03.500." }
        require(text.isNotBlank() && text.length <= 400) { "Caption text must contain 1 to 400 characters." }
        val unchangedRange = original?.let { it.startMs == a && it.endMs == b } == true
        require(unchangedRange || CaptionClock.msToUs(b, "caption end") <= plan.totalUs) {
            "New or changed caption times must fit this timeline. An existing outside-timeline range can be retained unchanged."
        }
        return TimedCaption(a, b, text)
    }

    /** Select an occurrence explicitly; an interval crossing its boundary is rejected, never clipped. */
    fun fixedToFollowPreview(edit: Edit, fixedIndex: Int, partIndex: Int): FollowConversion {
        requireValid(edit)
        val fixed = requireNotNull(edit.layers.captions.getOrNull(fixedIndex)) { "This fixed caption is no longer present." }
        val plan = EditRenderPlan.compile(edit)
        val span = requireNotNull(plan.spans.getOrNull(partIndex)) { "Choose a clip occurrence." }
        val a = CaptionClock.msToUs(fixed.startMs, "fixed caption start")
        val b = CaptionClock.msToUs(fixed.endMs, "fixed caption end")
        require(a >= span.startUs && b <= span.endUs) {
            "This caption is not wholly inside that play. Choose another occurrence or split the caption explicitly first."
        }
        fun source(us: Long) = Math.addExact(span.part.start, ((us - span.startUs).toDouble() * span.part.speed.toDouble() / 1000.0).roundToLong())
        val start = source(a)
        val end = source(b)
        require(start >= span.part.start && end <= span.part.end && end > start) { "This interval cannot be represented as source milliseconds without losing its duration." }
        val blocks = TimelineMath.blocks(edit.parts)
        var at = 0
        val index = blocks.indexOfFirst { block -> (partIndex in at until at + block.repeat).also { at += block.repeat } }
        require(index >= 0)
        return FollowConversion(fixedIndex, partIndex, index, start, end, fixed.text, blocks[index].repeat,
            span.mapSourceMsToOutputUs(start), span.mapSourceMsToOutputUs(end))
    }

    fun fixedToFollow(edit: Edit, conversion: FollowConversion, idFactory: () -> String = { java.util.UUID.randomUUID().toString() }): Edit {
        require(fixedToFollowPreview(edit, conversion.fixedIndex, conversion.partIndex) == conversion) { "The timeline changed. Open conversion again." }
        val part = TimelineMath.blocks(edit.parts)[conversion.blockIndex].part
        val drafts = part.clipCaptions.map { Draft(it.id, it.sourceStartMs, it.sourceEndMs, it.text) } +
            Draft(null, conversion.sourceStartMs, conversion.sourceEndMs, conversion.text)
        val withoutFixed = edit.copy(layers = edit.layers.copy(captions = edit.layers.captions.filterIndexed { index, _ -> index != conversion.fixedIndex }))
        return editClip(withoutFixed, conversion.blockIndex, drafts, idFactory)
    }

    fun occurrences(edit: Edit, cueId: String): List<ResolvedCaption> {
        requireValid(edit)
        return CaptionResolver.compile(edit).cues.filter { it.kind == ResolvedCaption.Kind.CLIP && it.cueId == cueId }
    }

    /** Nearest millisecond, displayed in the confirmation; never stretch a collapsed short interval. */
    fun asFixed(cue: ResolvedCaption): TimedCaption {
        fun ms(us: Long) = us / 1000 + if (us % 1000 >= 500) 1 else 0
        val a = ms(cue.startUs)
        val b = ms(cue.endUs)
        require(b > a) { "This occurrence is too short for fixed millisecond captions. Keep Follow clip or change the cue interval." }
        return TimedCaption(a, b, cue.text)
    }

    /** One selected occurrence or all. Removes the shared definition from every repeat/split descendant. */
    fun followToFixed(edit: Edit, cueId: String, occurrence: Int?): Edit {
        val visible = occurrences(edit, cueId)
        require(visible.isNotEmpty()) { "This caption is outside every current trim. Extend its clip before converting it." }
        val chosen = if (occurrence == null) visible else listOf(requireNotNull(visible.getOrNull(occurrence)) { "Choose a visible occurrence." })
        val fixed = chosen.map(::asFixed)
        val candidate = edit.copy(
            parts = edit.parts.map { part -> part.copy(clipCaptions = part.clipCaptions.filterNot { it.id == cueId }) },
            layers = edit.layers.copy(captions = edit.layers.captions + fixed),
        )
        return requireValid(candidate)
    }

    data class Counts(val fixed: Int, val authoredFollow: Int, val visibleFollow: Int, val dormantFollow: Int)

    fun counts(edit: Edit): Counts {
        val ids = edit.parts.flatMap { it.clipCaptions }.map { it.id }.toSet()
        val resolved = CaptionResolver.compile(edit).cues.filter { it.kind == ResolvedCaption.Kind.CLIP }
        return Counts(edit.layers.captions.size, ids.size, resolved.size, (ids - resolved.map { it.cueId }.toSet()).size)
    }
}
