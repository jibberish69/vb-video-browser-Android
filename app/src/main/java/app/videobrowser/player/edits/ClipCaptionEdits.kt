package app.videobrowser.player.edits

import app.videobrowser.player.data.EditPart

/** Pure authoring operations. Apply their result in the existing single whole-Edit commit. */
internal object ClipCaptionEdits {
    /**
     * An independent block copy has independent cue identities. Call once for the template
     * part before expanding its repeat count, not once for each repeated occurrence.
     * The caller supplies globally fresh IDs; tests can supply a deterministic factory.
     */
    fun remintCopy(part: EditPart, idFactory: () -> String): EditPart {
        if (part.clipCaptions.isEmpty()) return part
        val used = part.clipCaptions.mapTo(HashSet()) { it.id }
        val replacements = LinkedHashMap<String, String>()
        val copied = part.clipCaptions.map { cue ->
            CaptionResolver.validate(cue)
            val id = replacements.getOrPut(cue.id) { freshId(idFactory, used) }
            cue.copy(id = id)
        }
        return part.copy(clipCaptions = immutableList(copied))
    }

    /**
     * Fork a cue edited only on one split child. Unchanged payload is a true no-op, so it
     * retains identity and does not consume an undo entry when the whole edit is compared.
     */
    fun replace(
        part: EditPart,
        captionId: String,
        sourceStartMs: Long,
        sourceEndMs: Long,
        text: String,
        idFactory: () -> String,
    ): EditPart {
        require(part.clipCaptions.count { it.id == captionId } == 1) { "Caption ID is missing or ambiguous" }
        val index = part.clipCaptions.indexOfFirst { it.id == captionId }
        val before = part.clipCaptions[index]
        val candidate = before.copy(sourceStartMs = sourceStartMs, sourceEndMs = sourceEndMs, text = text)
        CaptionResolver.validate(candidate)
        if (candidate == before) return part
        val used = part.clipCaptions.mapTo(HashSet()) { it.id }
        val replacement = candidate.copy(id = freshId(idFactory, used))
        val updated = part.clipCaptions.toMutableList().also { it[index] = replacement }
        return part.copy(clipCaptions = immutableList(updated))
    }

    private fun freshId(factory: () -> String, used: MutableSet<String>): String {
        val id = factory()
        require(id.isNotBlank() && id.length <= 128 && used.add(id)) { "Caption ID factory must return a fresh bounded ID" }
        return id
    }
}
