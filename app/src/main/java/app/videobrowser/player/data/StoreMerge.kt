package app.videobrowser.player.data

import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.player.MarkMath
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/**
 * 🛩 What was saved for a smaller copy of a video moves to its original (docs/ROADMAP-5.md §7.3).
 * Works on [Store]'s own maps, which it gets from [Store.mergeInto] and [Store.undoMerge] with the
 * Store held, so all of a move happens or none of it is seen.
 *
 * Nothing is ever lost by it: a clip that has no place in the original stays on the copy, a
 * timeline that wouldn't be valid any more is left as it is, and everything taken or changed is in
 * the [Undo], which is saved in the same write as the move itself.
 */
internal object StoreMerge {
    /** A clip cut shorter than this by the original's ends isn't moved. */
    const val MIN_MS = 300L
    /** Both ends this close: the original has that clip already. */
    const val SAME_MS = 100L
    /** How long a move can be undone. */
    const val KEEP_MS = 24 * 60 * 60_000L
    /** Far more than any copy starts late or early by; anything over it is a mistake. */
    const val MAX_OFFSET_MS = 60_000L

    /** 📏 The copy's Main part, when the original has another of its own: the original's stays the Main part, and nothing is lost. */
    const val COPY_MAIN = "Main part of the copy"

    /** What a move did. [undoId]: null when there was nothing to move. */
    class Result(
        val undoId: String?,
        /** Clips now on the original (those it had already counted too). */
        val clips: Int,
        val marks: Int,
        val edits: Int,
        val playlists: Int,
        /** Still on the copy: clips and removals with no place in the original, and timelines left using it. */
        val clipsLeft: Int,
        val editsLeft: Int,
        /** Of [editsLeft], private ones, for a move of public videos: whoever looks at those isn't to learn of them. */
        val editsHidden: Int,
        /** The original has its own Main part: the copy's is an ordinary clip there now, named [COPY_MAIN]. */
        val mainKept: Boolean,
    ) {
        /** Something of the owner's still needs the copy: it must not be deleted along with the move. */
        val copyNeeded: Boolean get() = clipsLeft > 0 || editsLeft > 0
    }

    /** One clip: as it [was] on the copy, as it is [now] on the original, and the original's own clip [before] it took this one's name or stars in (null: added). */
    class MovedClip(val was: Clip, val now: Clip, val before: Clip?)
    class MovedPart(val index: Int, val was: EditPart, val now: EditPart)
    class MovedEdit(val id: String, val parts: List<MovedPart>)
    /** The copy was at [index]; [both]: the original was in the playlist as well. */
    class MovedInList(val id: String, val index: Int, val both: Boolean)

    /** What was watched: goes when the history is cleared. */
    class History(val views: Int, val playMs: Long, val was: LongArray, val now: LongArray)

    class Undo(
        val id: String,
        val at: Long,
        var from: VideoRef,
        var to: VideoRef,
        val clips: List<MovedClip>,
        val marksWas: List<Long>, var marksNow: List<Long>,
        val removalsWas: List<LongRange>, var removalsNow: List<LongRange>,
        var tagsAdded: List<String>, var favAdded: Boolean,
        /** A choice the original never made, taken from the copy (0 and "": none taken). */
        var speed: Float, var subs: String, val subsShiftMs: Long,
        var history: History?,
        val edits: List<MovedEdit>, val playlists: List<MovedInList>,
    ) {
        fun live(now: Long) = now - at < KEEP_MS
    }

    /** [r] moved by [offset] and kept inside 0..[length] ([length] 0: not known). Null: no place for it there. */
    fun place(r: LongRange, offset: Long, length: Long): LongRange? {
        val a = maxOf(0L, r.first + offset)
        val b = (r.last + offset).let { if (length > 0) minOf(it, length) else it }
        // One that was that short to begin with, and fits, is the owner's own choice.
        val cut = b - a < r.last - r.first
        return if (b <= a || (cut && b - a < MIN_MS)) null else a..b
    }

    private fun same(a: LongRange, b: LongRange) = abs(a.first - b.first) <= SAME_MS && abs(a.last - b.last) <= SAME_MS

    /** [have] with what [more] (the same stretch) says as well; null when that would lose something of either. */
    private fun join(have: Clip, more: Clip): Clip? {
        if (have.name.isNotEmpty() && more.name.isNotEmpty() && have.name != more.name) return null
        if (have.zoom != null && more.zoom != null && have.zoom != more.zoom) return null
        return have.copy(
            name = have.name.ifEmpty { more.name }, zoom = have.zoom ?: more.zoom,
            rating = maxOf(have.rating, more.rating), on = have.on || more.on,
            repeat = if (have.repeat == 1) more.repeat else have.repeat,
            tags = (have.tags + more.tags).distinctBy { it.lowercase() },
        )
    }

    /**
     * Moves [from]'s data to [to], [offset] later, in a video [length] long. [valid]: whether a
     * timeline may be saved like that; [newId]: a clip id not among those given.
     */
    fun move(
        id: String, at: Long, from: VideoRecord, to: VideoRecord, offset: Long, length: Long,
        edits: MutableMap<String, Edit>, playlists: MutableMap<String, Playlist>,
        valid: (Edit) -> Edit?, newId: (List<Clip>) -> String, hidden: (Edit) -> Boolean = { false },
    ): Pair<Result, Undo?> {
        val moved = ArrayList<MovedClip>()
        // Only what the original had before: two clips over the same moments on the copy both move.
        val had = to.clips.filter { it.name != ClipNames.MAIN }.toMutableList()
        val main = to.clips.firstOrNull { it.name == ClipNames.MAIN }
        var mainKept = false
        var clipsLeft = 0
        for (c in from.clips.toList()) {
            val isMain = c.name == ClipNames.MAIN
            val r = place(c.start..c.end, offset, length) ?: run { clipsLeft++; null } ?: continue
            val twin = if (isMain) main?.takeIf { same(it.start..it.end, r) } else had.firstOrNull { same(it.start..it.end, r) }
            val joined = twin?.let { join(it, c) }
            if (twin != null && joined != null) {
                to.clips[to.clips.indexOfFirst { it.id == twin.id }] = joined
                if (!isMain) had[had.indexOf(twin)] = joined
                moved += MovedClip(c, joined, twin)
            } else {
                val now = c.copy(id = if (c.id.isEmpty() || to.clips.any { it.id == c.id }) newId(to.clips) else c.id, start = r.first, end = r.last,
                    name = if (isMain && main != null) { mainKept = true; COPY_MAIN } else c.name)
                to.clips += now
                moved += MovedClip(c, now, null)
            }
            from.clips.remove(c)
        }

        val marksWas = from.marks.toList()
        val marksNow = ArrayList<Long>()
        for (m in marksWas) {
            val t = (m + offset).coerceAtLeast(0).let { if (length > 0) minOf(it, length) else it }
            MarkMath.add(to.marks, t)?.let { to.marks.clear(); to.marks.addAll(it); marksNow += t }
        }
        from.marks.clear()

        val removalsWas = ArrayList<LongRange>()
        val removalsNow = ArrayList<LongRange>()
        for (r in from.removals.toList()) {
            val p = place(r, offset, length) ?: run { clipsLeft++; null } ?: continue
            if (to.removals.none { same(it, p) }) { to.removals += p; removalsNow += p }
            removalsWas += r
            from.removals.remove(r)
        }

        // Tags and the star stay on the copy too: having them twice does no harm.
        val tagsAdded = from.tags.filter { t -> to.tags.none { it.equals(t, ignoreCase = true) } }.distinctBy { it.lowercase() }
        to.tags = to.tags + tagsAdded
        val favAdded = from.fav && !to.fav
        if (favAdded) to.fav = true
        // Choices about the picture and the sound track belong to the file, not to the video.
        val speed = if (to.speed == 0f) from.speed else 0f
        if (speed != 0f) to.speed = speed
        val subs = if (to.subs.isEmpty() && !from.subs.startsWith(VideoRecord.SUBS_TRACK)) from.subs else ""
        val shift = if (subs.isEmpty()) 0L else from.subsShiftMs + offset
        if (subs.isNotEmpty()) { to.subs = subs; to.subsShiftMs = shift }

        val was = longArrayOf(to.pos, to.last, to.done)
        if (from.last > to.last || (from.last == to.last && to.pos <= 0)) {
            to.last = from.last
            to.pos = if (from.pos <= 0) 0 else (from.pos + offset).coerceAtLeast(0).let { if (length > 0) minOf(it, length) else it }
        }
        to.done = maxOf(to.done, from.done)
        to.views += from.views
        to.playMs += from.playMs
        val now = longArrayOf(to.pos, to.last, to.done)
        val history = if (from.views > 0 || from.playMs > 0 || !was.contentEquals(now)) History(from.views, from.playMs, was, now) else null
        from.views = 0
        from.playMs = 0

        val key = from.ref.key
        val movedEdits = ArrayList<MovedEdit>()
        var editsLeft = 0
        var editsHidden = 0
        for ((eid, e) in edits.entries.toList()) {
            if (e.parts.none { it.video.key == key }) continue
            val parts = ArrayList<MovedPart>()
            var fits = true
            val next = e.parts.mapIndexed { i, p ->
                if (p.video.key != key) return@mapIndexed p
                val q = part(p, to.ref, offset, length)
                if (q == null) { fits = false; p } else { parts += MovedPart(i, p, q); q }
            }
            // All of a timeline or none of it: its parts can share captions.
            val ok = if (fits) valid(e.copy(parts = next)) else null
            if (ok == null) { editsLeft++; if (hidden(e)) editsHidden++; continue }
            edits[eid] = ok
            movedEdits += MovedEdit(eid, parts)
        }
        val lists = ArrayList<MovedInList>()
        for ((pid, p) in playlists.entries.toList()) {
            val i = p.videos.indexOfFirst { it.key == key }
            if (i < 0) continue
            lists += MovedInList(pid, i, p.videos.any { it.key == to.ref.key })
            playlists[pid] = p.copy(videos = p.videos.map { if (it.key == key) to.ref else it }.distinctBy { it.key })
        }

        val any = moved.isNotEmpty() || marksWas.isNotEmpty() || removalsWas.isNotEmpty() || tagsAdded.isNotEmpty() || favAdded ||
            speed != 0f || subs.isNotEmpty() || history != null || movedEdits.isNotEmpty() || lists.isNotEmpty()
        val undo = if (!any) null else Undo(id, at, from.ref, to.ref, moved, marksWas, marksNow, removalsWas, removalsNow,
            tagsAdded, favAdded, speed, subs, shift, history, movedEdits, lists)
        return Result(undo?.id, moved.size, marksWas.size, movedEdits.size, lists.size, clipsLeft, editsLeft, editsHidden, mainKept) to undo
    }

    private fun part(p: EditPart, to: VideoRef, offset: Long, length: Long): EditPart? {
        val r = place(p.start..p.end, offset, length) ?: return null
        val cues = p.clipCaptions.map { c ->
            val q = place(c.sourceStartMs..c.sourceEndMs, offset, length) ?: return null
            c.copy(sourceStartMs = q.first, sourceEndMs = q.last)
        }
        return p.copy(video = to, start = r.first, end = r.last, clipCaptions = cues)
    }

    /**
     * Takes [u] back. The copy gets everything it had. The original loses only what the move gave it
     * and nobody changed since: a clip the owner has worked on there stays there as well.
     * [to]: null when nothing is saved for the original any more.
     */
    fun undo(
        u: Undo, from: VideoRecord, to: VideoRecord?, edits: MutableMap<String, Edit>, playlists: MutableMap<String, Playlist>,
        valid: (Edit) -> Edit?, newId: (List<Clip>) -> String,
    ) {
        for (m in u.clips.asReversed()) if (to != null) {
            val i = to.clips.indexOfFirst { it.id == m.now.id }
            if (i >= 0 && to.clips[i] == m.now) { if (m.before == null) to.clips.removeAt(i) else to.clips[i] = m.before }
        }
        for (m in u.clips) {
            val there = from.clips.firstOrNull { it.id == m.was.id }
            if (there == m.was) continue
            from.clips += if (there == null) m.was else m.was.copy(id = newId(from.clips))
        }
        to?.marks?.removeAll(u.marksNow)
        val marks = (from.marks + u.marksWas).distinct().sorted()
        from.marks.clear(); from.marks.addAll(marks)
        to?.removals?.removeAll(u.removalsNow)
        from.removals.addAll(u.removalsWas.filter { it !in from.removals })
        if (to != null) {
            to.tags = to.tags.filterNot { it in u.tagsAdded }
            if (u.favAdded) to.fav = false
            if (u.speed != 0f && to.speed == u.speed) to.speed = 0f
            if (u.subs.isNotEmpty() && to.subs == u.subs && to.subsShiftMs == u.subsShiftMs) { to.subs = ""; to.subsShiftMs = 0 }
        }
        u.history?.let { h ->
            from.views += h.views
            from.playMs += h.playMs
            if (to != null) {
                to.views = maxOf(0, to.views - h.views)
                to.playMs = maxOf(0L, to.playMs - h.playMs)
                if (longArrayOf(to.pos, to.last, to.done).contentEquals(h.now)) { to.pos = h.was[0]; to.last = h.was[1]; to.done = h.was[2] }
            }
        }
        for (m in u.edits) {
            val e = edits[m.id] ?: continue
            val parts = e.parts.toMutableList()
            val done = HashSet<Int>()
            for (p in m.parts) {
                fun isIt(i: Int) = i in parts.indices && i !in done && like(parts[i], p.now, u.to.key)
                // Where it was, or wherever it has been moved to since.
                val i = if (isIt(p.index)) p.index else parts.indices.firstOrNull(::isIt) ?: continue
                parts[i] = p.was.copy(video = from.ref)
                done += i
            }
            if (done.isEmpty()) continue
            val back = valid(e.copy(parts = parts)) ?: run {
                // A caption shared with a part that stays with the original has other times there now: these become captions of their own.
                val ids = HashMap<String, String>()
                valid(e.copy(parts = parts.mapIndexed { i, p ->
                    if (i !in done) p else p.copy(clipCaptions = p.clipCaptions.map { it.copy(id = ids.getOrPut(it.id) { UUID.randomUUID().toString() }) })
                }))
            }
            if (back != null) edits[m.id] = back
        }
        for (m in u.playlists) {
            val p = playlists[m.id] ?: continue
            if (p.videos.any { it.key == from.ref.key }) continue
            val vids = p.videos.toMutableList()
            val i = vids.indexOfFirst { it.key == u.to.key }
            // The original taken out of it since: the owner wanted neither there.
            if (i < 0) continue
            if (m.both) vids.add(m.index.coerceIn(0, vids.size), from.ref) else vids[i] = from.ref
            playlists[m.id] = p.copy(videos = vids)
        }
    }

    /**
     * [other] is another record of the original, about to be joined with it (a duplicate under another
     * name, a backup): what it has of its own is the original's, whatever [u] gave that as well.
     */
    fun owned(u: Undo, other: VideoRecord) {
        u.tagsAdded = u.tagsAdded.filter { t -> other.tags.none { it.equals(t, ignoreCase = true) } }
        if (other.fav) u.favAdded = false
        // (Two marks this close are one: MarkMath.)
        u.marksNow = u.marksNow.filter { m -> MarkMath.add(other.marks, m) != null }
        u.removalsNow = u.removalsNow.filter { it !in other.removals }
        if (u.speed != 0f && other.speed == u.speed) u.speed = 0f
        if (u.subs.isNotEmpty() && other.subs == u.subs) u.subs = ""
        u.history?.let { h -> if (other.last > h.was[1]) h.was.let { it[0] = other.pos; it[1] = other.last; it[2] = maxOf(it[2], other.done) } }
    }

    /** The owner changed [now], the original's record: what [u] gave it that isn't there any more is no longer [u]'s. */
    fun handled(u: Undo, now: VideoRecord) {
        u.tagsAdded = u.tagsAdded.filter { it in now.tags }
        if (!now.fav) u.favAdded = false
        u.marksNow = u.marksNow.filter { it in now.marks }
    }

    /** The same part, whatever has been learned of its video's address and length since. */
    private fun like(a: EditPart, b: EditPart, key: String) = a.video.key == key && a.copy(video = b.video) == b

    /* ---------- kept in the saved document ---------- */

    private fun ranges(l: List<LongRange>) = JSONArray(l.map { JSONArray(listOf(it.first, it.last)) })
    private fun rangesOf(a: JSONArray?) = a.items { it.getJSONArray(this).let { p -> p.getLong(0)..p.getLong(1) } }
    private fun <T> JSONArray?.items(f: Int.(JSONArray) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { it.f(this) }

    /** Throws for one that can't be written (a caption that isn't valid): the caller leaves that one out. */
    fun encode(u: Undo): JSONObject = JSONObject().put("id", u.id).put("at", u.at)
        .put("from", Store.Codec.putRef(JSONObject(), u.from)).put("to", Store.Codec.putRef(JSONObject(), u.to))
        .put("was", Store.Codec.clipsJson(u.clips.map { it.was })).put("now", Store.Codec.clipsJson(u.clips.map { it.now }))
        .put("before", JSONArray(u.clips.map { m -> if (m.before == null) JSONArray() else Store.Codec.clipsJson(listOf(m.before)) }))
        .put("marksWas", JSONArray(u.marksWas)).put("marksNow", JSONArray(u.marksNow))
        .put("removalsWas", ranges(u.removalsWas)).put("removalsNow", ranges(u.removalsNow))
        .put("tags", JSONArray(u.tagsAdded)).put("fav", u.favAdded).put("speed", u.speed.toDouble())
        .put("subs", u.subs).put("subsShift", u.subsShiftMs)
        .apply {
            u.history?.let { h ->
                put("history", JSONObject().put("views", h.views).put("playMs", h.playMs).put("was", JSONArray(h.was.toList())).put("now", JSONArray(h.now.toList())))
            }
        }
        .put("edits", JSONArray(u.edits.map { e ->
            JSONObject().put("id", e.id).put("parts", JSONArray(e.parts.map { p ->
                JSONObject().put("i", p.index).put("was", Store.Codec.partJson(p.was, e.id, p.index)).put("now", Store.Codec.partJson(p.now, e.id, p.index))
            }))
        }))
        .put("playlists", JSONArray(u.playlists.map { JSONObject().put("id", it.id).put("i", it.index).put("both", it.both) }))

    /** Throws for one that can't be read: the caller leaves that one out, and the document loads all the same. */
    fun decode(o: JSONObject): Undo {
        val was = Store.Codec.clipsOf(o.getJSONArray("was"))
        val now = Store.Codec.clipsOf(o.getJSONArray("now"))
        val before = o.getJSONArray("before")
        require(was.size == now.size && was.size == before.length())
        fun longs(a: JSONArray?) = a.items { it.getLong(this) }
        return Undo(
            id = o.getString("id"), at = o.getLong("at"),
            from = Store.Codec.refOf(o.getJSONObject("from")), to = Store.Codec.refOf(o.getJSONObject("to")),
            clips = was.indices.map { MovedClip(was[it], now[it], Store.Codec.clipsOf(before.getJSONArray(it)).firstOrNull()) },
            marksWas = longs(o.optJSONArray("marksWas")), marksNow = longs(o.optJSONArray("marksNow")),
            removalsWas = rangesOf(o.optJSONArray("removalsWas")), removalsNow = rangesOf(o.optJSONArray("removalsNow")),
            tagsAdded = o.optJSONArray("tags").items { it.getString(this) }, favAdded = o.optBoolean("fav"),
            speed = o.optDouble("speed", 0.0).toFloat(), subs = o.optString("subs"), subsShiftMs = o.optLong("subsShift"),
            history = o.optJSONObject("history")?.let { h ->
                History(h.getInt("views"), h.getLong("playMs"), longs(h.getJSONArray("was")).toLongArray(), longs(h.getJSONArray("now")).toLongArray())
                    .also { require(it.was.size == 3 && it.now.size == 3) }
            },
            edits = o.optJSONArray("edits").items { a ->
                val e = a.getJSONObject(this)
                val eid = e.getString("id")
                MovedEdit(eid, e.getJSONArray("parts").items { b ->
                    val p = b.getJSONObject(this)
                    val i = p.getInt("i")
                    MovedPart(i, requireNotNull(Store.Codec.partOf(p.getJSONObject("was"), eid, i)), requireNotNull(Store.Codec.partOf(p.getJSONObject("now"), eid, i)))
                })
            },
            playlists = o.optJSONArray("playlists").items { a -> a.getJSONObject(this).let { MovedInList(it.getString("id"), it.getInt("i"), it.getBoolean("both")) } },
        )
    }
}
