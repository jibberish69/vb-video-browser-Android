package app.videobrowser.desk.render

import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.float
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.Zoom
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 🎬 One of the phone's edits as its library answer sends it (docs/DESK.md §8.4): the shared [Edit]
 * with parts of the videos VB Desk knows, and the [videos] themselves, part by part.
 *
 * The phone never says which file an edit's music is, only whether there is some ([music]; null
 * when it doesn't say, an older VB Player), so an edit with music is saved on the phone.
 */
class DeskEdit(val edit: Edit, val videos: List<DeskVideo>, val music: Boolean?) {
    val id: String get() = edit.id
    val name: String get() = edit.name

    companion object {
        /** The edits in a library answer [o], with its videos [byMid]. One with a part VB Desk can't read whole is left out. */
        fun all(o: JsonObject, byMid: Map<String, DeskVideo>): List<DeskEdit> =
            o.arr("edits").mapNotNull { e -> (e as? JsonObject)?.let { one(it, byMid) } }

        private fun one(e: JsonObject, byMid: Map<String, DeskVideo>): DeskEdit? {
            val videos = ArrayList<DeskVideo>()
            val parts = e.arr("parts").map { x ->
                val p = x as? JsonObject ?: return null
                val v = byMid[p.str("mid")] ?: return null
                videos += v
                EditPart(
                    v.ref, p.long("start"), p.long("end"), p.float("speed", 1f),
                    p.obj("zoom")?.let { Zoom(it.float("s", 1f), it.float("x", .5f), it.float("y", .5f)) }, p.float("vol", 1f), cues(p) ?: return null,
                )
            }
            if (parts.isEmpty() || e.str("id").isEmpty()) return null
            val l = e.obj("layers")
            val captions = l?.arr("captions").orEmpty().map { c ->
                val a = (c as? JsonArray)?.map { it as? JsonPrimitive } ?: return null
                TimedCaption(a.getOrNull(0)?.longOrNull ?: return null, a.getOrNull(1)?.longOrNull ?: return null, a.getOrNull(2)?.takeIf { it.isString }?.content ?: return null)
            }
            return DeskEdit(
                Edit(e.str("id"), e.str("name"), parts, e.bool("loop", true), e.long("created"), e.long("updated"), e.long("fade"), e.bool("blend"),
                    TimelineLayers(l?.str("title").orEmpty(), captions, "", l?.float("volume", .3f) ?: .3f)),
                videos, l?.takeIf { "hasMusic" in it }?.bool("hasMusic"),
            )
        }

        /** A part's own captions (`ClipCaptionCodec`, version 1); null when they are of a kind VB Desk doesn't know. */
        private fun cues(p: JsonObject): List<ClipCaption>? {
            if ("clipCaptions" !in p) return emptyList()
            val c = p.obj("clipCaptions") ?: return null
            if (c.long("version") != 1L || c.str("timebase") != "source-ms") return null
            return c.arr("cues").map { x ->
                val q = x as? JsonObject ?: return null
                ClipCaption(q.str("id"), q.long("sourceStartMs", -1), q.long("sourceEndMs", -1), q.str("text"))
            }
        }
    }
}
