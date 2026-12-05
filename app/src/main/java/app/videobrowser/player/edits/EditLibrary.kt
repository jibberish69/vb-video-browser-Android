package app.videobrowser.player.edits

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import java.util.Locale

/** The saved-edit browser's ordering and selection rules, independent of its views. */
internal object EditLibrary {
    enum class Sort(val label: String) {
        RECENT("Recently changed"), NAME("Name A–Z"), SHORTEST("Shortest first"), LONGEST("Longest first")
    }

    enum class Filter(val label: String) {
        ALL("All edits"), LOOPING("Looping edits"), LAYERS("Titles, captions or music"),
        MULTI_SOURCE("Several source videos"), FRAMED("Custom zoom")
    }

    fun duration(e: Edit): Long = EditRenderPlan.compile(e).durationMs
    fun sourceCount(e: Edit): Int = e.parts.map { it.video.uri }.distinct().size

    fun show(edits: List<Edit>, query: String, sort: Sort, filter: Filter): List<Edit> {
        val terms = query.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        val matching = edits.filter { e ->
            val matchesFilter = when (filter) {
                Filter.ALL -> true
                Filter.LOOPING -> e.loop
                Filter.LAYERS -> e.hasLayers
                Filter.MULTI_SOURCE -> sourceCount(e) > 1
                Filter.FRAMED -> e.parts.any { it.zoom?.isZoomed == true }
            }
            matchesFilter && (terms.isEmpty() || buildString {
                append(e.name); append('\n'); append(e.layers.title)
                e.layers.captions.forEach { append('\n'); append(it.text) }
                e.parts.forEach { part ->
                    append('\n'); append(part.video.name)
                    part.clipCaptions.forEach { append('\n'); append(it.text) }
                }
            }.lowercase(Locale.ROOT).let { text -> terms.all(text::contains) })
        }
        val order: Comparator<Edit> = when (sort) {
            Sort.RECENT -> compareByDescending<Edit> { it.updated }.thenByDescending { it.created }
            Sort.NAME -> compareBy { it.name.lowercase(Locale.ROOT) }
            Sort.SHORTEST -> compareBy<Edit> { duration(it) }
            Sort.LONGEST -> compareByDescending<Edit> { duration(it) }
        }
        return matching.sortedWith(order.thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.id })
    }

    /** Always resolve IDs again, including after a dialog or Android permission question. */
    fun accessible(ids: Collection<String>, privateScreen: Boolean, sourceUri: String? = null): List<Edit> {
        if (privateScreen && (!Privacy.unlocked || Privacy.decoy)) return emptyList()
        val current = Store.edits(privateScreen, sourceUri).associateBy { it.id }
        return ids.distinct().mapNotNull(current::get)
    }

    fun copyName(name: String, taken: Collection<String>): String {
        val names = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        var n = 2
        while ("$name ($n)".lowercase(Locale.ROOT) in names) n++
        return "$name ($n)"
    }
}
