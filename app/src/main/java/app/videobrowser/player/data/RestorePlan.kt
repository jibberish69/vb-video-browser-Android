package app.videobrowser.player.data

import app.videobrowser.player.edits.immutableList
import java.util.UUID

/** An exact local address wins. Never choose between different files by gallery order. */
internal class LibraryLinks(videos: List<VideoRef>?) {
    private val byKey = videos.orEmpty().filterNot { it.isRemote }.groupBy { it.key }
        .mapValues { (_, files) -> files.associateBy { it.uri } }

    enum class Match { FOUND, MISSING, AMBIGUOUS }

    private fun resolve(ref: VideoRef): VideoRef? {
        if (ref.isRemote) return null
        val options = byKey[ref.key] ?: return null
        return options[ref.uri] ?: options.values.singleOrNull()?.takeIf { ref.size > 0 }
    }

    fun match(ref: VideoRef): Match = when {
        resolve(ref) != null -> Match.FOUND
        (byKey[ref.key]?.size ?: 0) > 1 -> Match.AMBIGUOUS
        else -> Match.MISSING
    }

    fun link(ref: VideoRef): VideoRef {
        val found = resolve(ref) ?: return ref
        if (found.uri == ref.uri) return ref
        return ref.copy(uri = found.uri, mediaId = found.mediaId, folder = found.folder, modified = found.modified)
    }

    fun link(edit: Edit): Edit {
        val parts = edit.parts.map { p ->
            val found = link(p.video)
            if (found === p.video) p else p.copy(video = found)
        }
        return if (parts == edit.parts) edit else edit.copy(parts = immutableList(parts))
    }

    fun link(playlist: Playlist): Playlist {
        val videos = playlist.videos.map { link(it) }
        return if (videos == playlist.videos) playlist else playlist.copy(videos = videos)
    }
}

/** The candidate owns every mutable list. A preview or failed write must leave the live store untouched. */
internal fun VideoRecord.detached() = VideoRecord(
    ref = ref, pos = pos, last = last, views = views, fav = fav, playMs = playMs, done = done,
    speed = speed, tags = tags.toList(), log = log.toMutableList(), clips = clips.toMutableList(),
    loopClips = loopClips, subs = subs, subsShiftMs = subsShiftMs, look = look, sound = sound,
    marks = marks.toMutableList(), vaultFolder = vaultFolder, removals = removals.toMutableList(),
)

internal class RestorePlan(
    val records: MutableMap<String, VideoRecord>,
    val privateKeys: MutableSet<String>,
    val edits: MutableMap<String, Edit>,
    val playlists: MutableMap<String, Playlist>,
    val days: MutableMap<String, Long>,
    val bin: Map<String, VideoRecord>,
    private val library: List<VideoRef>?,
) {
    private var conflicts = 0

    /**
     * Same id and same content means the item is already here. For diverging versions
     * use a repeatable copy id so a second import can find its own copy. An occupied
     * id with other content (including a locally modified copy) is never overwritten.
     */
    private fun <T : Any> add(
        items: MutableMap<String, T>, id: String, item: T, keepBoth: Boolean,
        duplicate: (String) -> T,
    ): Boolean {
        val here = items[id]
        if (here == null) {
            items[id] = item
            return true
        }
        if (here == item) return false
        var i = 0
        while (true) {
            val next = UUID.nameUUIDFromBytes("vb-restore:$id:${i++}".toByteArray()).toString()
            val copy = duplicate(next)
            val existing = items[next]
            if (existing == copy) return false
            if (existing == null) {
                conflicts++
                if (keepBoth) items[next] = copy
                return keepBoth
            }
        }
    }

    private fun copyName(name: String) = if (name.isEmpty()) "Restored copy" else "$name (restored)"

    /** Both the preview and the real restore run this exact policy on a disposable copy. */
    fun merge(source: Store.StagedDocument, keepBoth: Boolean): Store.RestorePreview {
        val contents = source.contents()
        val links = LibraryLinks(library)
        val refs = sequence {
            source.records.values.forEach { yield(it.ref) }
            source.edits.forEach { e -> e.parts.forEach { yield(it.video) } }
            source.playlists.forEach { p -> yieldAll(p.videos) }
        }.distinctBy { it.key to it.uri }.toList()
        val counts = if (library == null) emptyMap() else refs.filterNot { it.isRemote }
            .groupingBy { links.match(it) }.eachCount()
        privateKeys.addAll(source.privateKeys)
        val hasPrivate = source.privateKeys.isNotEmpty() || refs.any { it.key in privateKeys } ||
            source.playlists.any { p ->
                val current = playlists[p.id]
                p.private || current?.private == true || current?.videos?.any { it.key in privateKeys } == true
            } || source.edits.any { e -> edits[e.id]?.parts?.any { it.video.key in privateKeys } == true }

        var newVideos = 0
        var newClips = 0
        var newMarks = 0
        var newRemovals = 0
        for ((key, incoming) in source.records) {
            val local = records[key]
            if (local == null) {
                incoming.ref = links.link(incoming.ref)
                records[key] = incoming
                newVideos++
                newClips += incoming.clips.size
                newMarks += incoming.marks.size
                newRemovals += incoming.removals.size
            } else {
                val clips = local.clips.associateByTo(LinkedHashMap()) { it.id }
                for (clip in incoming.clips) {
                    if (add(clips, clip.id, clip, keepBoth) { clip.copy(id = it, name = copyName(clip.name)) }) {
                        newClips++
                    }
                }
                local.clips.clear()
                local.clips.addAll(clips.values)
                // Restoring an existing mark is a no-op. Keep even close-but-distinct saved times.
                val before = local.marks.size
                val marks = (local.marks + incoming.marks).distinct().sorted()
                local.marks.clear()
                local.marks.addAll(marks)
                newMarks += marks.size - before
                val removed = local.removals.toMutableSet()
                for (range in incoming.removals) if (removed.add(range)) {
                    local.removals.add(range)
                    newRemovals++
                }
                local.views = maxOf(local.views, incoming.views)
                local.playMs = maxOf(local.playMs, incoming.playMs)
                local.done = maxOf(local.done, incoming.done)
                Store.absorbDetails(local, incoming)
            }
            if (key !in privateKeys) records.getValue(key).vaultFolder = ""
        }
        val addedEdits = source.edits.count { incoming ->
            val item = links.link(incoming)
            add(edits, item.id, item, keepBoth) { item.copy(id = it, name = copyName(item.name)) }
        }
        val addedPlaylists = source.playlists.count { incoming ->
            val item = links.link(incoming)
            add(playlists, item.id, item, keepBoth) { item.copy(id = it, name = copyName(item.name)) }
        }
        for ((day, ms) in source.days) days[day] = maxOf(days[day] ?: 0L, ms)
        return Store.RestorePreview(
            contents, newVideos, newClips, addedEdits, addedPlaylists, newMarks, newRemovals, conflicts,
            counts[LibraryLinks.Match.FOUND] ?: 0, counts[LibraryLinks.Match.MISSING] ?: 0,
            counts[LibraryLinks.Match.AMBIGUOUS] ?: 0, library != null, hasPrivate,
        )
    }
}
