package app.videobrowser.player.edits

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Store
import java.util.Collections

/** The accepted media choices. Authorization and source availability remain live checks. */
internal class AcceptedRender private constructor(
    val plan: EditRenderPlan,
    val captions: CaptionSchedule,
    val looks: Map<String, Look>,
) {
    val edit: Edit get() = plan.edit

    /** Metadata learned after acceptance may reveal invalid anchors; it never rewrites them. */
    fun validateSourceDurations(durationsMs: Map<String, Long>) {
        edit.parts.forEachIndexed { index, part ->
            val duration = durationsMs[part.video.uri] ?: return@forEachIndexed
            require(duration > 0) { "Part ${index + 1} has no readable source duration" }
            require(part.end <= duration) { "Part ${index + 1} ends after its source duration" }
            require(part.clipCaptions.all { it.sourceEndMs <= duration }) {
                "A caption in part ${index + 1} ends after its source duration"
            }
        }
    }

    /** Explicit byte-preserving relocation or expiring PC URL renewal, never a new timeline. */
    fun withSourceReferences(parts: List<EditPart>): AcceptedRender {
        require(parts.size == edit.parts.size) { "A source renewal cannot change the timeline" }
        val movedLooks = looks.toMutableMap()
        parts.zip(edit.parts).forEach { (fresh, original) ->
            require(fresh.copy(video = original.video) == original) { "A source renewal changed an edit" }
            movedLooks[fresh.video.key] = looks[original.video.key] ?: Look()
        }
        return capture(edit.copy(parts = parts), movedLooks)
    }

    companion object {
        fun capture(edit: Edit, looks: Map<String, Look> = edit.parts.associate { it.video.key to Store.look(it.video.key) }): AcceptedRender {
            val result = CaptionAuthoring.validate(edit)
            require(result is CaptionAuthoring.Result.Valid) {
                (result as CaptionAuthoring.Result.Invalid).problems.joinToString("\n") { "${it.path}: ${it.message}" }
            }
            val plan = EditRenderPlan.compile(edit)
            return AcceptedRender(plan, CaptionResolver.compile(plan), Collections.unmodifiableMap(LinkedHashMap(looks)))
        }
    }
}
