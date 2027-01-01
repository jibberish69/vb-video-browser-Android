package app.videobrowser.player.data

import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.MarkMath
import java.util.Locale

/**
 * 🧺 Changes a paired PC or TV asks for, made through the Store's own setters (docs/ROADMAP-5.md
 * §1.2, `POST /v1/ops`): every op of a batch is checked first, then every op's `expect`, and only
 * when all of them pass are they all made, inside one [Store.batch]. So a batch is made whole or
 * not at all, the phone's own screens hear of it once, and the Store's rules (privacy, the
 * decoy's empty area, mending edits on save) hold as they do for the phone's own screens.
 *
 * Every op names its target as the device resolved it ([Op] holds the [VideoRef], null when the
 * device's map for the area has no such media id). [applyOps] checks again that each target is in
 * the [Store.Viewer]'s area right now: a public batch never touches a private video or playlist,
 * and under the decoy (`Viewer(true, true)`) nothing is there at all, exactly as in an empty
 * real private area.
 *
 * Ops of one batch see each other: an op is checked against the Store as the ops before it in the
 * batch leave it (a clip's end set twice, say), except a playlist's `updated`, which only the
 * phone stamps, and so is always the one from before the batch.
 */
object StoreOps {
    /** One field set of a clip, for `clip.set` (what changes) and `expect` (what it should be now). Null: not given. */
    class ClipFields(
        val start: Long? = null,
        val end: Long? = null,
        val repeat: Int? = null,
        val rating: Int? = null,
        val name: String? = null,
        val tags: List<String>? = null,
        /** True when `zoom` was given (then [zoom] is its value, null for none). */
        val hasZoom: Boolean = false,
        val zoom: Zoom? = null,
        val on: Boolean? = null,
        /** ▦ Off the clip wall for good, or back on it. */
        val offWall: Boolean? = null,
    ) {
        val isEmpty: Boolean get() = start == null && end == null && repeat == null && rating == null && name == null && tags == null && !hasZoom && on == null && offWall == null
    }

    /** One op of a batch. [id] is the device's op id. */
    sealed class Op { abstract val id: String }

    class ClipAdd(
        override val id: String, val video: VideoRef?, val start: Long, val end: Long,
        val repeat: Int = 1, val rating: Int = 0, val name: String = "", val tags: List<String> = emptyList(),
        val zoom: Zoom? = null, val on: Boolean = true,
    ) : Op()
    class ClipSet(override val id: String, val video: VideoRef?, val clipId: String, val expect: ClipFields, val set: ClipFields) : Op()
    class ClipDelete(override val id: String, val video: VideoRef?, val clipId: String, val expect: ClipFields) : Op()
    class MarkAdd(override val id: String, val video: VideoRef?, val atMs: Long) : Op()
    class MarkDelete(override val id: String, val video: VideoRef?, val atMs: Long) : Op()
    class RemovalAdd(override val id: String, val video: VideoRef?, val first: Long, val last: Long) : Op()
    class RemovalDelete(override val id: String, val video: VideoRef?, val first: Long, val last: Long) : Op()
    class VideoSet(
        override val id: String, val video: VideoRef?, val fav: Boolean? = null, val tags: List<String>? = null,
        /** 🖼 How its picture is shown (whole: shape, turn and mirror). */
        val look: Look? = null,
        /** ⏯ Where watching it stopped, in ms. */
        val pos: Long? = null,
    ) : Op()
    /** 📁 Private videos into the area's folder [folder], made if there's none by that name ("" for no folder). */
    class FolderPut(override val id: String, val videos: List<VideoRef?>, val folder: String) : Op()
    /** 📁 The folder [from] is called [to]; one there is by that name already takes its videos. */
    class FolderRename(override val id: String, val from: String, val to: String) : Op()
    /** 📁 The folder goes; its videos stay in the private area. */
    class FolderDelete(override val id: String, val folder: String) : Op()
    /** [videos]: null where the device's map has no such media id. */
    class PlaylistAdd(override val id: String, val name: String, val videos: List<VideoRef?>) : Op()
    /**
     * [videos]: the playlist's whole new list, as the device sees it. [seen]: the keys of the
     * playlist's videos the device can see now (null: every one in the area); one it can't see
     * (in a folder left out of its library, say) is never taken out by it.
     */
    class PlaylistSet(
        override val id: String, val playlistId: String, val expectUpdated: Long, val name: String? = null,
        val videos: List<VideoRef?>? = null, val seen: Set<String>? = null,
    ) : Op()
    class PlaylistDelete(override val id: String, val playlistId: String, val expectUpdated: Long) : Op()
    /** An op that couldn't be read (unknown name, a field missing or of the wrong kind): always [INVALID]. */
    class Unreadable(override val id: String) : Op()

    /** What an op made, for its answer: the new clip's or playlist's id. */
    class Result(val id: String, val clipId: String? = null, val playlistId: String? = null)

    sealed class Outcome {
        /** All of them were made, in order. */
        class Applied(val results: List<Result>) : Outcome()
        /** Op [index] failed its check ([NOT_FOUND] or [INVALID]): nothing was made. */
        class Failed(val index: Int, val code: String) : Outcome()
        /** These ops' targets changed since the device read them: nothing was made. */
        class Conflict(val ids: List<String>) : Outcome()
        /**
         * Every op passed, but one of the Store's setters threw while they were made: the first
         * [made] ops were made (their results), the rest weren't. The Store has no undo, so a
         * device must not send these ops again as new ones.
         */
        class Broken(val made: List<Result>) : Outcome()
    }

    const val NOT_FOUND = "not_found"
    const val INVALID = "invalid"

    /** A clip is at least this long (what the phone's own clip tools save). */
    const val MIN_CLIP_MS = ClipPlan.MIN_CLIP_MS
    /** At most this many tags on a clip or video. */
    const val MAX_TAGS = 8
    /** A name (clip or playlist) or a tag is at most this many characters. */
    const val MAX_NAME = 200
    /** A clip repeats at most this often (what the phone's own clip tools play). */
    const val MAX_REPEAT = 100
    /** Ratings go from 0 (none) to this. */
    const val MAX_RATING = 5
    /** The most a saved zoom enlarges. */
    const val MAX_ZOOM = 20f
    /** The picture shapes a video can have (the phone's own menu, [Look.shape]). */
    val SHAPES: Set<String> = app.videobrowser.player.player.LookMath.shapes.mapTo(HashSet()) { it.first }

    /** Tests only: told each change's index just before it is made (to make one throw, or take long). */
    @Volatile internal var beforeChange: ((Int) -> Unit)? = null

    /** Tags as the Store keeps a clip's: trimmed, lower case, without a leading #, each once. */
    fun clipTags(tags: List<String>): List<String> =
        tags.map { it.trim().removePrefix("#").trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct()

    /** Tags as [Store.setTags] keeps a video's: trimmed, each once whatever its case. */
    fun videoTags(tags: List<String>): List<String> =
        tags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.ROOT) }
}

/** Is [ref] in [v]'s area now? Public: not private in any way, not in 🗑. Private: private now, not in 🗑, never under the decoy. */
private fun inArea(v: Store.Viewer, ref: VideoRef, index: Store.PrivateIndex): Boolean =
    if (v.private) {
        !v.decoy && index.isPrivateNow(ref) && !index.inBin(ref.key)
    } else {
        !(index.isPrivate(ref.key) || index.isPrivateNow(ref) || index.isPrivateUri(ref.uri) ||
            ref.name.lowercase(Locale.ROOT) in index.names || index.inBin(ref.key))
    }

/**
 * 🧺 Makes [ops] for [v] (docs/ROADMAP-5.md §1.2 steps 5 to 7): [StoreOps.Outcome.Failed] for the
 * first op that names nothing in [v]'s area or carries a bad value, else
 * [StoreOps.Outcome.Conflict] listing every op whose target no longer matches its `expect`, else
 * every op made, in order, inside one [Store.batch]. Nothing is made unless all pass. Call it on
 * the main thread, as the phone's listeners expect.
 */
fun Store.applyOps(v: Store.Viewer, ops: List<StoreOps.Op>): StoreOps.Outcome = batch { OpsPlan(v).run(ops) }

/** A picture is turned by quarter turns. */
private val LOOK_TURNS = setOf(0, 90, 180, 270)

/** One batch's checks against the Store as its earlier ops leave it, and then the changes. */
private class OpsPlan(val v: Store.Viewer) {
    private val index = Store.privateIndex()
    private val clips = HashMap<String, MutableList<Clip>>()
    private val marks = HashMap<String, MutableList<Long>>()
    private val removals = HashMap<String, MutableList<LongRange>>()
    /** Playlists as the batch leaves them (null: deleted in it). */
    private val lists = HashMap<String, Playlist?>()
    private val changes = ArrayList<() -> StoreOps.Result>()
    private val conflicts = ArrayList<String>()

    private class Fail(val code: String) : Exception(null, null, false, false)

    private fun notFound(): Nothing = throw Fail(StoreOps.NOT_FOUND)
    private fun invalid(): Nothing = throw Fail(StoreOps.INVALID)

    fun run(ops: List<StoreOps.Op>): StoreOps.Outcome {
        for ((i, op) in ops.withIndex()) {
            try { check(op) } catch (f: Fail) { return StoreOps.Outcome.Failed(i, f.code) }
        }
        if (conflicts.isNotEmpty()) return StoreOps.Outcome.Conflict(conflicts.distinct())
        val made = ArrayList<StoreOps.Result>(changes.size)
        for ((i, change) in changes.withIndex()) {
            try {
                StoreOps.beforeChange?.invoke(i)
                made += change()
            } catch (_: Exception) {
                return StoreOps.Outcome.Broken(made)
            }
        }
        return StoreOps.Outcome.Applied(made)
    }

    private fun video(ref: VideoRef?): VideoRef = ref?.takeIf { inArea(v, it, index) } ?: notFound()

    /*
     * A time is never refused for being past the length VB Player has for its video: a gallery,
     * vault or hidden-file length (a file header) can be short of what the player plays, and a
     * length the phone has short is never a reason to refuse a clip (4.21.1, [Store.mendLengths]).
     */

    /** A part to remove: from [first] to [last], in order. */
    private fun span(first: Long, last: Long) { if (first < 0 || last <= first) invalid() }

    /** A clip's A and B: in order, and at least [StoreOps.MIN_CLIP_MS] apart. */
    private fun clipSpan(start: Long, end: Long) {
        span(start, end)
        if (end - start < StoreOps.MIN_CLIP_MS) invalid()
    }

    private fun at(ms: Long) { if (ms < 0) invalid() }

    private fun name(n: String) { if (n.length > StoreOps.MAX_NAME) invalid() }

    private fun tags(t: List<String>) {
        if (t.size > StoreOps.MAX_TAGS || t.any { it.length > StoreOps.MAX_NAME }) invalid()
    }

    private fun repeat(r: Int) { if (r !in 1..StoreOps.MAX_REPEAT) invalid() }
    private fun rating(r: Int) { if (r !in 0..StoreOps.MAX_RATING) invalid() }
    private fun zoom(z: Zoom?) {
        if (z != null && (!(z.s >= 1f && z.s <= StoreOps.MAX_ZOOM) || !(z.x in 0f..1f) || !(z.y in 0f..1f))) invalid()
    }

    /** A new clip, whole. */
    private fun clip(c: Clip) {
        clipSpan(c.start, c.end)
        repeat(c.repeat); rating(c.rating); name(c.name); tags(c.tags); zoom(c.zoom)
    }

    /**
     * What `clip.set` sets ([s]; [next] is the clip with it set), and only that: the clip's other
     * fields stay as the phone saved them (its own clip tools put no cap on a clip's tags, say),
     * and are never a reason to refuse it.
     */
    private fun clipSet(s: StoreOps.ClipFields, next: Clip) {
        if (s.start != null || s.end != null) clipSpan(next.start, next.end)
        s.repeat?.let { repeat(it) }
        s.rating?.let { rating(it) }
        if (s.name != null) name(next.name)
        if (s.tags != null) tags(next.tags)
        if (s.hasZoom) zoom(s.zoom)
    }

    private fun clipsOf(ref: VideoRef) = clips.getOrPut(ref.key) { Store.clips(ref.key).toMutableList() }

    /** Does [c] have what [e] says (its start and end always, and each field [set] changes)? */
    private fun matches(c: Clip, e: StoreOps.ClipFields, set: StoreOps.ClipFields?): Boolean {
        if (e.start == null || e.end == null) invalid()
        if (set != null) {
            if ((set.repeat != null && e.repeat == null) || (set.rating != null && e.rating == null) ||
                (set.name != null && e.name == null) || (set.tags != null && e.tags == null) ||
                (set.hasZoom && !e.hasZoom) || (set.on != null && e.on == null) || (set.offWall != null && e.offWall == null)
            ) invalid()
        }
        return c.start == e.start && c.end == e.end &&
            (e.repeat == null || e.repeat == c.repeat) && (e.rating == null || e.rating == c.rating) &&
            (e.name == null || e.name == c.name) && (e.tags == null || sameTags(e.tags, c.tags)) &&
            (!e.hasZoom || sameZoom(e.zoom, c.zoom)) && (e.on == null || e.on == c.on) && (e.offWall == null || e.offWall == c.offWall)
    }

    /**
     * The tags a device read and the ones saved: the same as sent, or the same once both are in
     * the Store's form (saved ones from older data, a restore or an import may not be in it).
     */
    private fun sameTags(read: List<String>, saved: List<String>): Boolean =
        read == saved || StoreOps.clipTags(read) == StoreOps.clipTags(saved)

    private fun sameZoom(a: Zoom?, b: Zoom?): Boolean {
        val x = a?.takeIf { it.isZoomed }
        val y = b?.takeIf { it.isZoomed }
        if (x == null || y == null) return x == null && y == null
        fun near(p: Float, q: Float) = kotlin.math.abs(p - q) < 1e-4f
        return near(x.s, y.s) && near(x.x, y.x) && near(x.y, y.y)
    }

    private fun playlist(id: String): Playlist? {
        if (lists.containsKey(id)) return lists[id]
        val p = Store.playlist(id)?.takeIf { if (v.private) !v.decoy && Store.isPrivatePlaylist(it) else !Store.isPrivatePlaylist(it) }
        lists[id] = p
        return p
    }

    /** The playlist as it was before the batch (its `updated` is what `expect` is checked against). */
    private val before = HashMap<String, Playlist?>()

    private fun check(op: StoreOps.Op) {
        when (op) {
            is StoreOps.Unreadable -> invalid()
            is StoreOps.ClipAdd -> {
                val ref = video(op.video)
                val c = Clip(
                    id = "", start = op.start, end = op.end, repeat = op.repeat, rating = op.rating,
                    zoom = op.zoom, on = op.on, name = op.name.trim(), tags = StoreOps.clipTags(op.tags),
                )
                clip(c)
                clipsOf(ref) += c
                changes += { StoreOps.Result(op.id, clipId = Store.addClip(ref, c).id) }
            }
            is StoreOps.ClipSet -> {
                val ref = video(op.video)
                if (op.set.isEmpty) invalid()
                val list = clipsOf(ref)
                val i = list.indexOfFirst { it.id == op.clipId && it.id.isNotEmpty() }
                if (i < 0) { conflicts += op.id; matchesShape(op.expect, op.set); return }
                val cur = list[i]
                val ok = matches(cur, op.expect, op.set)
                val s = op.set
                val next = cur.copy(
                    start = s.start ?: cur.start, end = s.end ?: cur.end, repeat = s.repeat ?: cur.repeat,
                    rating = s.rating ?: cur.rating, name = s.name?.trim() ?: cur.name,
                    tags = s.tags?.let { StoreOps.clipTags(it) } ?: cur.tags,
                    zoom = if (s.hasZoom) s.zoom?.takeIf { it.isZoomed } else cur.zoom, on = s.on ?: cur.on,
                    offWall = s.offWall ?: cur.offWall,
                )
                clipSet(s, next)
                if (!ok) conflicts += op.id
                list[i] = next
                changes += { Store.updateClip(ref.key, next); StoreOps.Result(op.id) }
            }
            is StoreOps.ClipDelete -> {
                val ref = video(op.video)
                val list = clipsOf(ref)
                val i = list.indexOfFirst { it.id == op.clipId && it.id.isNotEmpty() }
                if (i < 0) { conflicts += op.id; matchesShape(op.expect, null); return }
                if (!matches(list[i], op.expect, null)) conflicts += op.id
                list.removeAt(i)
                changes += { Store.deleteClip(ref.key, op.clipId); StoreOps.Result(op.id) }
            }
            is StoreOps.MarkAdd -> {
                val ref = video(op.video)
                at(op.atMs)
                val m = marks.getOrPut(ref.key) { Store.marks(ref.key).toMutableList() }
                val now = MarkMath.add(m, op.atMs)
                if (now == null) {
                    // One that close already: done, and nothing changes.
                    changes += { StoreOps.Result(op.id) }
                } else {
                    m.clear(); m.addAll(now)
                    changes += { Store.addMark(ref, op.atMs); StoreOps.Result(op.id) }
                }
            }
            is StoreOps.MarkDelete -> {
                val ref = video(op.video)
                if (op.atMs < 0) invalid()
                val m = marks.getOrPut(ref.key) { Store.marks(ref.key).toMutableList() }
                if (m.remove(op.atMs)) changes += { Store.removeMark(ref.key, op.atMs); StoreOps.Result(op.id) }
                else changes += { StoreOps.Result(op.id) }
            }
            is StoreOps.RemovalAdd, is StoreOps.RemovalDelete -> {
                val add = op is StoreOps.RemovalAdd
                val (video, first, last) = if (op is StoreOps.RemovalAdd) Triple(op.video, op.first, op.last)
                    else (op as StoreOps.RemovalDelete).let { Triple(it.video, it.first, it.last) }
                val ref = video(video)
                span(first, last)
                val r = removals.getOrPut(ref.key) { Store.removals(ref.key).toMutableList() }
                val range = first..last
                val there = r.contains(range)
                if (add == there) {
                    // Already there (or already gone): done, and nothing changes.
                    changes += { StoreOps.Result(op.id) }
                    return
                }
                if (add) r.add(range) else r.remove(range)
                val now = r.toList()
                changes += { Store.setRemovals(ref, now); StoreOps.Result(op.id) }
            }
            is StoreOps.VideoSet -> {
                val ref = video(op.video)
                if (op.fav == null && op.tags == null && op.look == null && op.pos == null) invalid()
                op.look?.let { if (it.shape !in StoreOps.SHAPES || it.turn !in LOOK_TURNS) invalid() }
                op.pos?.let { at(it) }
                val tags = op.tags?.let { StoreOps.videoTags(it) }
                tags?.let { tags(it) }
                changes += {
                    if (op.fav != null && Store.isFavorite(ref.key) != op.fav) Store.setFavorite(ref, op.fav)
                    if (tags != null && Store.tags(ref.key) != tags) Store.setTags(ref, tags)
                    if (op.look != null && Store.look(ref.key) != op.look) Store.setLook(ref, op.look)
                    // (Near its end it counts as watched, as on the phone; nothing is kept with watch history off.)
                    if (op.pos != null) Store.savePosition(ref, op.pos, Store.get(ref.key)?.ref?.durationMs ?: ref.durationMs)
                    StoreOps.Result(op.id)
                }
            }
            is StoreOps.PlaylistAdd -> {
                name(op.name.trim())
                if (op.videos.isEmpty()) invalid()
                val refs = op.videos.map { video(it) }
                changes += { StoreOps.Result(op.id, playlistId = Store.newPlaylist(op.name, refs, v.private).id) }
            }
            is StoreOps.PlaylistSet -> {
                if (!before.containsKey(op.playlistId)) before[op.playlistId] = playlist(op.playlistId)
                val was = before[op.playlistId] ?: notFound()
                op.name?.let { n -> name(n.trim()); if (n.isBlank()) invalid() }
                val refs = op.videos?.map { video(it) }
                if (op.name == null && refs == null) invalid()
                if (refs != null && refs.isEmpty()) invalid()
                val cur = lists[op.playlistId]
                if (cur == null || was.updated != op.expectUpdated) conflicts += op.id
                if (cur == null) return
                // The videos the device sees in it: one in 🗑 or a hidden folder stays where it is.
                val seen = cur.videos.filter { inArea(v, it, index) && (op.seen == null || it.key in op.seen) }
                val want = refs?.distinctBy { it.key }
                val wantKeys = want?.mapTo(HashSet()) { it.key }
                val gone = if (wantKeys == null) emptySet() else seen.filter { it.key !in wantKeys }.mapTo(HashSet()) { it.key }
                val have = cur.videos.mapTo(HashSet()) { it.key }
                val added = want?.filter { it.key !in have }.orEmpty()
                // In the order sent; one the device can't see keeps its place among them.
                val kept = want?.filter { it.key in have }.orEmpty().iterator()
                val seenKeys = seen.mapTo(HashSet()) { it.key }
                val videos = if (want == null) cur.videos else
                    cur.videos.filter { it.key !in gone }.map { if (it.key in seenKeys && kept.hasNext()) kept.next() else it } + added
                val next = cur.copy(name = op.name?.trim() ?: cur.name, videos = videos)
                lists[op.playlistId] = next
                changes += {
                    if (next.name != cur.name || next.videos.map { it.key } != cur.videos.map { it.key }) Store.savePlaylist(next)
                    StoreOps.Result(op.id)
                }
            }
            is StoreOps.PlaylistDelete -> {
                if (!before.containsKey(op.playlistId)) before[op.playlistId] = playlist(op.playlistId)
                val was = before[op.playlistId] ?: notFound()
                val cur = lists[op.playlistId]
                if (cur == null || was.updated != op.expectUpdated) conflicts += op.id
                if (cur == null) return
                lists[op.playlistId] = null
                changes += { Store.deletePlaylist(op.playlistId); StoreOps.Result(op.id) }
            }
            // A new folder comes only with videos in it: one alone would tell an empty area from the decoy's.
            is StoreOps.FolderPut -> {
                if (!v.private || op.videos.isEmpty()) invalid()
                val refs = op.videos.map { video(it) }
                val name = folderName(op.folder)
                if (name.isNotEmpty() && folders.none { it.equals(name, ignoreCase = true) }) folders += name
                changes += { Store.fileInFolder(refs, name); StoreOps.Result(op.id) }
            }
            is StoreOps.FolderRename -> {
                if (!v.private) invalid()
                val to = folderName(op.to)
                if (to.isEmpty()) invalid()
                val from = folder(op.from)
                folders -= from
                if (folders.none { it.equals(to, ignoreCase = true) }) folders += to
                changes += { Store.renameFolder(from, to); StoreOps.Result(op.id) }
            }
            is StoreOps.FolderDelete -> {
                if (!v.private) invalid()
                val name = folder(op.folder)
                folders -= name
                changes += { Store.dropFolder(name); StoreOps.Result(op.id) }
            }
        }
    }

    /** The area's folders as the batch leaves them so far (none in the decoy's). */
    private val folders: MutableList<String> by lazy { if (v.private && !v.decoy) Store.vaultFolders(v).toMutableList() else ArrayList() }

    /** The area's folder [name], by its own capitals. */
    private fun folder(name: String): String = folders.firstOrNull { it.equals(name.trim(), ignoreCase = true) } ?: notFound()

    private fun folderName(n: String): String = n.trim().also { if (it.length > Store.MAX_FOLDER) invalid() }

    /** An `expect` must have a start and an end, and each field [set] changes, whether or not the target is there. */
    private fun matchesShape(e: StoreOps.ClipFields, set: StoreOps.ClipFields?) {
        matches(Clip("", 0, 0), e, set)
    }
}
