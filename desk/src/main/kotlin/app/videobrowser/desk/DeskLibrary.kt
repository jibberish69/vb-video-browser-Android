package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.float
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.longs
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.desk.DeskMath
import kotlinx.serialization.json.JsonObject

/**
 * 🎞 One of the phone's public videos as the PC knows it: the phone's own [VideoRef] (its `uri`
 * is `vbdesk:<mid>`, a name for the PC only: the phone's addresses never leave it) and what the
 * phone remembers about it.
 */
class DeskVideo(
    val mid: String,
    val ref: VideoRef,
    val fav: Boolean = false,
    val pos: Long = 0,
    val views: Int = 0,
    val last: Long = 0,
    val tags: List<String> = emptyList(),
    val look: Look = Look(),
    val clips: List<Clip> = emptyList(),
    val marks: List<Long> = emptyList(),
    /** The private area's virtual folder it's in ("" for none, and always for public videos). */
    val vaultFolder: String = "",
    /** Parts cut out of it, `[first, last]` in ms (`Store.removals`), as the phone sorts them. */
    val removals: List<Pair<Long, Long>> = emptyList(),
    /** Kept only on this PC (ROADMAP-5 §13.5): its id in the store, "" for every other video. */
    val storeId: String = "",
) {
    /** The clip called [clipId], or null. */
    fun clip(clipId: String): Clip? = clips.firstOrNull { it.id == clipId }

    /** The same video with some of what the owner can change here changed. */
    fun with(
        fav: Boolean = this.fav, tags: List<String> = this.tags, clips: List<Clip> = this.clips, look: Look = this.look, pos: Long = this.pos,
        vaultFolder: String = this.vaultFolder,
    ) = DeskVideo(mid, ref, fav, pos, views, last, tags, look, clips, marks, vaultFolder, removals, storeId)
}

/**
 * 📃 A public playlist: its videos by mid (some may be missing from [DeskLibrary.videos]).
 * [updated] is what a change or delete sent through `/v1/ops` expects (ROADMAP-5 §1.2).
 */
data class DeskPlaylist(val id: String, val name: String, val mids: List<String>, val created: Long = 0, val updated: Long = 0)

/**
 * 📚 The phone's public library (docs/DESK.md §8.4), read from `/v1/library?area=public`, or its
 * private area (§8.10.1, `area=private`, with [folders]), which lives only in a [PrivateMirror].
 * Kept in memory only. [rev] goes back as `If-None-Match` so an unchanged library costs nothing.
 */
class DeskLibrary(
    val rev: String,
    val generated: Long,
    val videos: List<DeskVideo>,
    val playlists: List<DeskPlaylist>,
    /** The private area's virtual folders, as the phone sorts them (empty for public). */
    val folders: List<String> = emptyList(),
    /** The phone's edits whose videos are all here (ROADMAP-5 §9). */
    val edits: List<app.videobrowser.desk.render.DeskEdit> = emptyList(),
) {
    val byMid: Map<String, DeskVideo> = videos.associateBy { it.mid }
    val playlistById: Map<String, DeskPlaylist> = playlists.associateBy { it.id }

    /** Every clip that's on and not taken off the wall, newest first, as the phone's wall takes them (`Store.wallClips`). */
    fun clips(): List<ClipRef> =
        videos.flatMap { v -> v.clips.filter { it.on && !it.offWall }.map { ClipRef(v.ref, it) } }.sortedByDescending { it.clip.created }

    /** The mid behind a [VideoRef] made here. */
    fun midOf(ref: VideoRef): String? = ref.uri.removePrefix(SCHEME).takeIf { ref.uri.startsWith(SCHEME) && DeskMath.validMid(it) }

    companion object {
        const val SCHEME = "vbdesk:"
        const val PUBLIC = "public"
        const val PRIVATE = "private"
        val EMPTY = DeskLibrary("", 0, emptyList(), emptyList())

        /**
         * The library of [area] in [text], or null when it isn't one. Videos whose mid isn't well
         * formed are skipped.
         */
        fun parse(text: String, area: String = PUBLIC): DeskLibrary? {
            val o = J.parse(text) ?: return null
            if (o.str("area") != area) return null
            val videos = o.arr("videos").mapNotNull { (it as? JsonObject)?.let(::video) }
            val playlists = o.arr("playlists").mapNotNull { e ->
                (e as? JsonObject)?.let { p ->
                    DeskPlaylist(p.str("id"), p.str("name"), p.strings("videos").filter(DeskMath::validMid), p.long("created"), p.long("updated"))
                }
            }
            return DeskLibrary(o.str("rev"), o.long("generated"), videos, playlists, if (area == PRIVATE) o.strings("folders") else emptyList(),
                app.videobrowser.desk.render.DeskEdit.all(o, videos.associateBy { it.mid }))
        }

        private fun video(v: JsonObject): DeskVideo? {
            val mid = v.str("mid").takeIf(DeskMath::validMid) ?: return null
            val ref = VideoRef(
                uri = SCHEME + mid, name = v.str("name"), size = v.long("size", -1), durationMs = v.long("durationMs"),
                width = v.int("width"), height = v.int("height"), folder = v.str("folder"), modified = v.long("modified"),
            )
            val look = v.obj("look")?.let { Look(it.str("shape"), it.int("turn"), it.bool("mirror")) } ?: Look()
            return DeskVideo(
                mid, ref, fav = v.bool("fav"), pos = v.long("pos"), views = v.int("views"), last = v.long("last"),
                tags = v.strings("tags"), look = look, clips = v.arr("clips").mapNotNull { (it as? JsonObject)?.let(::clip) },
                marks = v.longs("marks"), vaultFolder = v.str("vaultFolder"), removals = removals(v), storeId = v.str("storeId"),
            )
        }

        /** `[[first, last], ...]`; pairs that aren't two numbers in order are skipped. */
        private fun removals(v: JsonObject): List<Pair<Long, Long>> = v.arr("removals").mapNotNull { e ->
            val a = (e as? kotlinx.serialization.json.JsonArray)?.takeIf { it.size == 2 } ?: return@mapNotNull null
            val first = (a[0] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
            val last = (a[1] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
            if (first == null || last == null || last < first) null else first to last
        }

        private fun clip(c: JsonObject): Clip? {
            val start = c.long("start"); val end = c.long("end")
            if (end <= start) return null
            val zoom = c.obj("zoom")?.let { Zoom(it.float("s", 1f), it.float("x", 0.5f), it.float("y", 0.5f)) }
            return Clip(
                id = c.str("id"), start = start, end = end, repeat = c.int("repeat", 1), rating = c.int("rating"),
                zoom = zoom, on = c.bool("on", true), created = c.long("created"), name = c.str("name"), tags = c.strings("tags"),
                offWall = c.bool("offWall"),
            )
        }
    }
}
