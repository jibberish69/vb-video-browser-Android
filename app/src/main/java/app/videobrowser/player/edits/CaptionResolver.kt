package app.videobrowser.player.edits

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit

/** A rendered occurrence, derived from authoring data and never written back to the project. */
internal data class ResolvedCaption(
    val kind: Kind,
    val cueId: String,
    val runIndex: Int,
    val startUs: Long,
    val endUs: Long,
    val text: String,
    val displayOrder: Int,
    val sourcePartIndices: List<Int>,
) {
    enum class Kind { FIXED, CLIP }
    fun contains(outputUs: Long): Boolean = outputUs >= startUs && outputUs < endUs
}

/**
 * Immutable schedule with stateless, arbitrary-seek-safe queries. It has no forward-only
 * cursor to become stale after a backward seek, loop restart, pause or history restore.
 */
internal class CaptionSchedule internal constructor(
    val plan: EditRenderPlan,
    cues: List<ResolvedCaption>,
) {
    val cues: List<ResolvedCaption> = immutableList(cues.sortedWith(
        compareBy<ResolvedCaption> { it.startUs }.thenBy { it.endUs }.thenBy { it.displayOrder },
    ))
    private val index = IntervalNode.build(this.cues)

    /** Full-opacity overlays: fixed caption list order, then clip order. No text-only dedup. */
    fun activeAt(outputUs: Long): List<ResolvedCaption> {
        if (outputUs < 0 || outputUs >= plan.totalUs) return emptyList()
        val matches = ArrayList<ResolvedCaption>()
        index?.query(outputUs, matches)
        return immutableList(matches.sortedWith(
            compareBy<ResolvedCaption> { it.displayOrder }.thenBy { it.startUs }.thenBy { it.endUs },
        ))
    }

    /** Centered interval index: O(log n + active cues) query before display-order sorting. */
    private class IntervalNode(
        val center: Long,
        val crossingByStart: List<ResolvedCaption>,
        val crossingByEnd: List<ResolvedCaption>,
        val left: IntervalNode?,
        val right: IntervalNode?,
    ) {
        fun query(timeUs: Long, out: MutableList<ResolvedCaption>) {
            if (timeUs < center) {
                for (cue in crossingByStart) {
                    if (cue.startUs > timeUs) break
                    out += cue
                }
                left?.query(timeUs, out)
            } else {
                for (cue in crossingByEnd) {
                    if (cue.endUs <= timeUs) break
                    out += cue
                }
                right?.query(timeUs, out)
            }
        }

        companion object {
            fun build(cues: List<ResolvedCaption>): IntervalNode? {
                if (cues.isEmpty()) return null
                val midpoints = cues.map { it.startUs + (it.endUs - it.startUs) / 2 }.sorted()
                val center = midpoints[midpoints.size / 2]
                val before = ArrayList<ResolvedCaption>()
                val after = ArrayList<ResolvedCaption>()
                val crossing = ArrayList<ResolvedCaption>()
                for (cue in cues) when {
                    cue.endUs <= center -> before += cue
                    cue.startUs > center -> after += cue
                    else -> crossing += cue
                }
                return IntervalNode(
                    center,
                    immutableList(crossing.sortedBy { it.startUs }),
                    immutableList(crossing.sortedByDescending { it.endUs }),
                    build(before),
                    build(after),
                )
            }
        }
    }
}

/** Resolves both caption domains against one accepted composition snapshot. */
internal object CaptionResolver {
    fun compile(edit: Edit): CaptionSchedule = compile(EditRenderPlan.compile(edit))

    fun compile(plan: EditRenderPlan): CaptionSchedule {
        val edit = plan.edit
        val resolved = ArrayList<ResolvedCaption>()
        var displayOrder = 0
        edit.layers.captions.forEachIndexed { index, cue ->
            require(cue.startMs >= 0 && cue.endMs > cue.startMs && cue.text.isNotBlank() && cue.text.length <= 400) {
                "Invalid fixed caption ${index + 1}"
            }
            val startUs = CaptionClock.msToUs(cue.startMs, "fixed caption start").coerceAtMost(plan.totalUs)
            val endUs = CaptionClock.msToUs(cue.endMs, "fixed caption end").coerceAtMost(plan.totalUs)
            if (startUs < endUs) resolved += ResolvedCaption(
                ResolvedCaption.Kind.FIXED, "fixed:$index", -1,
                startUs, endUs, cue.text, displayOrder, emptyList(),
            )
            displayOrder++
        }

        val runs = ArrayList<Run>()
        var previousRuns = emptyMap<CueKey, Run>()
        plan.spans.forEach { span ->
            val part = span.part
            val priorPart = plan.spans.getOrNull(span.index - 1)?.part
            val sourceContinues = priorPart != null && priorPart.end == part.start &&
                priorPart.video.key == part.video.key && priorPart.video.uri == part.video.uri
            val currentRuns = LinkedHashMap<CueKey, Run>()
            val localIds = HashSet<String>()
            part.clipCaptions.forEach { cue ->
                validate(cue)
                require(localIds.add(cue.id)) { "Duplicate clip caption ID in part ${span.index}" }
                val key = CueKey(part.video.key, part.video.uri, cue)
                val run = (if (sourceContinues) previousRuns[key] else null) ?: Run(
                    key, runs.size, displayOrder++, ArrayList(),
                ).also(runs::add)
                currentRuns[key] = run
                val startMs = maxOf(part.start, cue.sourceStartMs)
                val endMs = minOf(part.end, cue.sourceEndMs)
                if (startMs < endMs) {
                    val startUs = span.mapSourceMsToOutputUs(startMs).coerceIn(span.startUs, span.endUs)
                    val endUs = span.mapSourceMsToOutputUs(endMs).coerceIn(span.startUs, span.endUs)
                    if (startUs < endUs) run.fragments += Fragment(startUs, endUs, span.index)
                }
            }
            // Only an immediately preceding part can carry a split-continuity run forward.
            previousRuns = currentRuns
        }

        runs.forEach { run ->
            val sorted = run.fragments.sortedWith(compareBy<Fragment> { it.startUs }.thenBy { it.endUs })
            var startUs = -1L
            var endUs = -1L
            val owners = linkedSetOf<Int>()
            fun flush() {
                if (startUs >= 0 && startUs < endUs) resolved += ResolvedCaption(
                    ResolvedCaption.Kind.CLIP, run.key.caption.id, run.index,
                    startUs, endUs, run.key.caption.text, run.displayOrder,
                    immutableList(owners.sorted()),
                )
            }
            for (fragment in sorted) {
                if (startUs < 0 || fragment.startUs > endUs) {
                    flush()
                    startUs = fragment.startUs
                    endUs = fragment.endUs
                    owners.clear()
                } else {
                    endUs = maxOf(endUs, fragment.endUs)
                }
                owners += fragment.partIndex
            }
            flush()
        }
        return CaptionSchedule(plan, resolved)
    }

    internal fun validate(cue: ClipCaption) {
        require(cue.id.isNotBlank() && cue.id.length <= 128) { "Invalid clip caption ID" }
        require(cue.sourceStartMs >= 0 && cue.sourceEndMs > cue.sourceStartMs) { "Invalid clip caption range" }
        require(cue.text.isNotBlank() && cue.text.length <= 400) { "Invalid clip caption text" }
        CaptionClock.msToUs(cue.sourceStartMs, "clip caption start")
        CaptionClock.msToUs(cue.sourceEndMs, "clip caption end")
    }

    private data class CueKey(val sourceKey: String, val sourceUri: String, val caption: ClipCaption)
    private data class Fragment(val startUs: Long, val endUs: Long, val partIndex: Int)
    private data class Run(
        val key: CueKey,
        val index: Int,
        val displayOrder: Int,
        val fragments: MutableList<Fragment>,
    )
}
