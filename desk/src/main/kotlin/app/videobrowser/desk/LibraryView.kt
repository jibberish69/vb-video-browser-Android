package app.videobrowser.desk

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.SmartLists
import app.videobrowser.player.player.TagMath
import app.videobrowser.player.util.Format

/** ⇅ How the videos are sorted. A playlist always keeps its own order. */
enum class Sort(val label: String) {
    NEWEST("Newest first"), OLDEST("Oldest first"), NAME("Name"), LONGEST("Longest first"), SHORTEST("Shortest first"),
    BIGGEST("Biggest first"), LAST_PLAYED("Last played"), MOST_PLAYED("Most played");

    val order: Comparator<DeskVideo> get() = when (this) {
        NEWEST -> compareByDescending { it.ref.modified }
        OLDEST -> compareBy { it.ref.modified }
        NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.ref.name }
        LONGEST -> compareByDescending { it.ref.durationMs }
        SHORTEST -> compareBy { it.ref.durationMs }
        BIGGEST -> compareByDescending { it.ref.size }
        LAST_PLAYED -> compareByDescending<DeskVideo> { it.last }.thenByDescending { it.ref.modified }
        MOST_PLAYED -> compareByDescending<DeskVideo> { it.views }.thenByDescending { it.ref.modified }
    }
}

/** ☰ Headings between the videos. */
enum class Group(val label: String) { NONE("No headings"), MONTH("By month"), FOLDER("By folder") }

enum class Length(val label: String, val range: LongRange) {
    ANY("Any length", 0L..Long.MAX_VALUE), SHORT("Under 5 min", 0L until 5 * 60_000L),
    MEDIUM("5 to 60 min", 5 * 60_000L until SmartLists.LONG_MS), LONG("Over an hour", SmartLists.LONG_MS..Long.MAX_VALUE),
}

/** ⛃ What the videos are narrowed to. */
data class Filters(
    val fav: Boolean = false, val clips: Boolean = false, val started: Boolean = false, val never: Boolean = false,
    val length: Length = Length.ANY, val tag: String = "",
) {
    fun keep(v: DeskVideo): Boolean = (!fav || v.fav) && (!clips || v.clips.isNotEmpty()) && (!started || LibraryView.started(v)) &&
        (!never || v.views == 0) && v.ref.durationMs in length.range && (tag.isEmpty() || tag in v.tags)
}

/** ▦ Which clips a wall plays (all that are on the wall, when nothing is asked). */
data class WallPick(val stars: Int = 0, val tag: String = "", val playlist: String = "", val fav: Boolean = false, val clips: Set<String> = emptySet(), val edit: String = "") {
    val isAll: Boolean get() = this == WallPick()
}

/** A clip in the ✂ Clips list, with its video. */
class ClipRow(val video: DeskVideo, val clip: Clip) {
    /** The clip's own id is only unique within its video. */
    val id: String get() = id(video.mid, clip.id)
    val ref: ClipRef get() = ClipRef(video.ref, clip)

    companion object { fun id(mid: String, clipId: String) = "$mid/$clipId" }
}

enum class ClipSort(val label: String) {
    NEWEST("Newest first"), STARS("Most stars"), VIDEO("By video"), LONGEST("Longest first"), SHORTEST("Shortest first");

    val order: Comparator<ClipRow> get() = when (this) {
        NEWEST -> compareByDescending { it.clip.created }
        STARS -> compareByDescending<ClipRow> { it.clip.rating }.thenByDescending { it.clip.created }
        VIDEO -> compareBy<ClipRow, String>(String.CASE_INSENSITIVE_ORDER) { it.video.ref.name }.thenBy { it.clip.start }
        LONGEST -> compareByDescending { it.clip.length }
        SHORTEST -> compareBy { it.clip.length }
    }
}

/** 🎞 What the lists show, worked out from the library alone (with the phone's own search rule, [SmartLists.matches]). */
object LibraryView {
    /** Watched a little, and not to the end: "carry on". */
    fun started(v: DeskVideo): Boolean = v.pos >= 5_000 && (v.ref.durationMs <= 0 || v.pos < v.ref.durationMs * 95 / 100)

    private fun words(find: String) = find.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** The videos of [list] ("p<id>" a playlist, "f<name>" a private folder, null all), narrowed and sorted. */
    fun videos(lib: DeskLibrary, list: String?, find: String, filters: Filters, sort: Sort): List<DeskVideo> {
        val base = when {
            list?.startsWith("p") == true -> lib.playlists.firstOrNull { it.id == list.drop(1) }?.mids.orEmpty().mapNotNull { lib.byMid[it] }
            list?.startsWith("f") == true -> lib.videos.filter { it.vaultFolder == list.drop(1) }.sortedWith(sort.order)
            else -> lib.videos.sortedWith(sort.order)
        }
        val w = words(find)
        return base.filter { v -> filters.keep(v) && SmartLists.matches(w, v.ref.name, v.tags, v.clips.flatMap { listOf(it.name) + it.tags }) }.distinctBy { it.mid }
    }

    /** [videos] under headings, in the order they come ("" heading: none). */
    fun sections(videos: List<DeskVideo>, group: Group): List<Pair<String, List<DeskVideo>>> = when (group) {
        Group.NONE -> listOf("" to videos)
        Group.MONTH -> videos.groupBy { month(it.ref.modified) }.toList()
        Group.FOLDER -> videos.groupBy { it.vaultFolder.ifEmpty { it.ref.folder }.ifEmpty { "No folder" } }.toList()
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
    }

    private fun month(ms: Long): String = if (ms <= 0) "No date" else
        java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.ENGLISH).withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(ms))

    /** Every clip, off ones too, narrowed and sorted. */
    fun clips(lib: DeskLibrary, find: String, stars: Int, tag: String, sort: ClipSort): List<ClipRow> {
        val w = words(find)
        return lib.videos.flatMap { v -> v.clips.map { ClipRow(v, it) } }.filter { r ->
            r.clip.rating >= stars && (tag.isEmpty() || tag in r.clip.tags) &&
                SmartLists.matches(w, r.video.ref.name, r.video.tags, listOf(r.clip.name) + r.clip.tags)
        }.sortedWith(sort.order)
    }

    fun videoTags(lib: DeskLibrary): List<String> = lib.videos.flatMap { it.tags }.distinct().sorted()
    fun clipTags(lib: DeskLibrary): List<String> = lib.videos.flatMap { v -> v.clips.flatMap { it.tags } }.distinct().sorted()

    /** ⇅ Where a playlist's picked videos go. */
    enum class Move(val label: String) { FIRST("⏮ To the start"), EARLIER("◀ Earlier"), LATER("▶ Later"), LAST("⏭ To the end") }

    /**
     * [all] with its [picked] ones moved [way], in the order they have. A step goes past the nearest
     * one on screen ([shown]); what isn't on screen (narrowed away, or not on the phone now) keeps its place.
     */
    fun moved(all: List<String>, picked: Set<String>, way: Move, shown: Collection<String> = all): List<String> {
        val seen = shown.toSet()
        val l = all.filter { it in seen }.toMutableList()
        when (way) {
            Move.FIRST -> l.sortBy { it !in picked }
            Move.LAST -> l.sortBy { it in picked }
            Move.EARLIER -> for (i in 1 until l.size) if (l[i] in picked && l[i - 1] !in picked) l[i] = l.set(i - 1, l[i])
            Move.LATER -> for (i in l.size - 2 downTo 0) if (l[i] in picked && l[i + 1] !in picked) l[i] = l.set(i + 1, l[i])
        }
        val next = l.iterator()
        return all.map { if (it in seen) next.next() else it }
    }

    /**
     * The clips a wall plays for [pick]. Clips picked by hand play even when they are off the wall.
     * [gone]: taken off for good while this wall plays; they still count here, so it isn't built
     * again under the other tiles (the wall leaves them out itself).
     */
    fun wall(lib: DeskLibrary, pick: WallPick, gone: Set<String> = emptySet()): List<ClipRef> {
        // An edit's parts, one after another as they are in it.
        if (pick.edit.isNotEmpty()) return lib.edits.firstOrNull { it.id == pick.edit }?.let { e ->
            e.edit.parts.mapIndexed { i, p -> ClipRef(p.video, Clip("part$i", p.start, p.end, created = 0)) }
        }.orEmpty()
        if (pick.clips.isNotEmpty()) return lib.videos.flatMap { v -> v.clips.filter { ClipRow.id(v.mid, it.id) in pick.clips }.map { ClipRef(v.ref, it.copy(offWall = false)) } }
        val mids = if (pick.playlist.isEmpty()) null else lib.playlistById[pick.playlist]?.mids.orEmpty().toSet()
        val back = if (gone.isEmpty()) emptyList() else
            lib.videos.flatMap { v -> v.clips.filter { it.on && it.offWall && ClipRow.id(v.mid, it.id) in gone }.map { ClipRef(v.ref, it.copy(offWall = false)) } }
        return (lib.clips() + back).sortedByDescending { it.clip.created }.filter { c ->
            val v = lib.midOf(c.video)?.let { lib.byMid[it] } ?: return@filter false
            c.clip.rating >= pick.stars && (pick.tag.isEmpty() || pick.tag in c.clip.tags) && (!pick.fav || v.fav) && (mids == null || v.mid in mids)
        }
    }

    /** 🔁 Playing only a video's [clips]: where to go from [atMs], or null when it is inside one of them (or there are none). */
    fun toClip(clips: List<Clip>, atMs: Long): Long? {
        val on = clips.filter { it.on && it.length >= ClipPlan.MIN_CLIP_MS }.sortedBy { it.start }
        if (on.isEmpty() || on.any { atMs >= it.start - 50 && atMs < it.end }) return null
        return (on.firstOrNull { it.start > atMs } ?: on.first()).start
    }

    /** ℹ What is known about a video, row by row. */
    fun info(v: DeskVideo): List<Pair<String, String>> = listOfNotNull(
        "Name" to v.ref.name,
        v.vaultFolder.ifEmpty { v.ref.folder }.takeIf { it.isNotEmpty() }?.let { "Folder" to it },
        "Length" to Format.dur(v.ref.durationMs),
        v.ref.width.takeIf { it > 0 }?.let { "Picture" to "${v.ref.width} × ${v.ref.height}" },
        v.ref.size.takeIf { it > 0 }?.let { "Size" to Format.size(it) },
        v.ref.modified.takeIf { it > 0 }?.let { "Date" to Format.date(it) },
        "Played" to if (v.views == 0) "never" else if (v.views == 1) "once" else "${v.views} times",
        v.last.takeIf { it > 0 }?.let { "Last played" to Format.date(it) },
        "Clips" to "${v.clips.size}", "Marks" to "${v.marks.size}",
        v.tags.takeIf { it.isNotEmpty() }?.let { t -> "Tags" to t.joinToString(" ") { "#$it" } },
    )

    /** Tags as typed, at most what the phone takes. */
    fun tags(typed: String): List<String> = TagMath.parse(typed).take(Ops.MAX_TAGS)
}
