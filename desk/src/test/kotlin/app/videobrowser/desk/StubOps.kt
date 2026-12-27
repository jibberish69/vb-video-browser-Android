package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.player.desk.DeskMath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 📱 The phone's side of `POST /v1/ops` (ROADMAP-5 §1.2) for [StubPhone]: a small store with the
 * phone's rules, in their order (private scope, replay, check every op, check every `expect` in
 * order, apply all or nothing), and the public and private libraries built from it.
 */
class StubOps {
    class Clip(var id: String, var start: Long, var end: Long, var repeat: Int = 1, var rating: Int = 0, var name: String = "",
               var tags: List<String> = emptyList(), var zoom: JsonElement = JsonNull, var on: Boolean = true, val created: Long = 0, var offWall: Boolean = false)
    class Video(val mid: String, val name: String, val durationMs: Long) {
        var fav = false
        var size = 1000L
        var folder = "Camera"
        var modified = 0L
        var pos = 0L
        var views = 0
        var look: JsonObject? = null
        var vaultFolder = ""
        var tags: List<String> = emptyList()
        val clips = ArrayList<Clip>()
        val marks = sortedSetOf<Long>()
        val removals = ArrayList<Pair<Long, Long>>()
    }
    class Playlist(val id: String, var name: String, var mids: List<String>, var updated: Long)
    class Area(val name: String) {
        val videos = LinkedHashMap<String, Video>()
        val playlists = LinkedHashMap<String, Playlist>()
        val folders = sortedSetOf<String>(String.CASE_INSENSITIVE_ORDER)
        var rev = 0
        fun copy(): Area = Area(name)
    }

    val pub = Area(DeskLibrary.PUBLIC)
    val priv = Area(DeskLibrary.PRIVATE)
    /** Answer 503 to every batch. */
    @Volatile var busy = false
    /** How many batches were applied. */
    @Volatile var applied = 0
    /** Every batch body, as received. */
    val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var clock = 1_000L
    private var nextClip = 0
    /** Replay entries per (device, area, scope epoch): op id → result. */
    private val replay = HashMap<String, LinkedHashMap<String, JsonObject>>()
    private val replayAnswers = HashMap<String, String>()

    fun video(area: Area, mid: String, name: String = "v.mp4", durationMs: Long = 60_000): Video =
        Video(mid, name, durationMs).also { area.videos[mid] = it; area.rev++ }

    fun clip(v: Video, start: Long, end: Long): Clip = Clip("c%07d".format(nextClip++), start, end, created = clock++).also { v.clips += it }

    /** Something changes on the phone itself (another device, or its own clip tools). */
    @Synchronized fun phoneEdit(area: Area, f: () -> Unit) { f(); area.rev++ }

    @Synchronized fun serve(phone: StubPhone, body: String, client: String, scope: StubPhone.Scope, epoch: Int): StubPhone.Reply {
        bodies += body
        if (body.length > 256 * 1024) return StubPhone.Reply.error(413, "too_large", close = true)
        val o = J.parse(body) ?: return StubPhone.Reply.error(400, "bad_request")
        val areaName = o.str("area")
        val area = when (areaName) {
            DeskLibrary.PUBLIC -> pub
            DeskLibrary.PRIVATE -> when (scope) {
                StubPhone.Scope.REAL -> priv
                StubPhone.Scope.DECOY -> Area(DeskLibrary.PRIVATE) // nothing private under DECOY
                else -> return StubPhone.Reply.error(404, "not_found")
            }
            else -> return StubPhone.Reply.error(400, "bad_request")
        }
        if (busy) return StubPhone.Reply.error(503, "busy")
        val ops = o.arr("ops").map { it as? JsonObject ?: return StubPhone.Reply.error(400, "bad_request") }
        if (o.int("v") != 1 || ops.isEmpty() || ops.size > 500) return StubPhone.Reply.error(400, "bad_request")
        val key = "$client|$areaName|${if (areaName == DeskLibrary.PRIVATE) epoch else 0}"
        val seen = replay.getOrPut(key) { LinkedHashMap() }
        val known = ops.count { it.str("id") in seen }
        if (known == ops.size) return StubPhone.Reply.json(200, replayAnswers.getValue(key + "|" + ops.joinToString(",") { it.str("id") }))
        if (known > 0) return StubPhone.Reply.error(400, "bad_request")
        // Check every op, each against the folders as the ones before it leave them.
        val folders = java.util.TreeSet(area.folders)
        ops.forEachIndexed { i, op ->
            val why = if (!ops2(phone) && usesOps2(op)) "invalid" else check(area, op, folders)
            if (why != null) return StubPhone.Reply.json(422, """{"error":{"code":"op_failed","message":"Not applied"},"failed":$i,"opCode":"$why"}""")
        }
        val conflicts = conflicts(area, ops)
        if (conflicts.isNotEmpty()) {
            return StubPhone.Reply.json(409, """{"error":{"code":"conflict","message":"Changed on the phone"},"conflicts":[${conflicts.joinToString(",") { "\"$it\"" }}]}""")
        }
        val results = ops.map { apply(area, it) }
        area.rev++
        applied++
        publish(phone)
        val answer = J.obj("rev" to revOf(area), "results" to JsonArray(results)).toString()
        for ((op, r) in ops.zip(results)) seen[op.str("id")] = r
        replayAnswers[key + "|" + ops.joinToString(",") { it.str("id") }] = answer
        return StubPhone.Reply.json(200, answer)
    }

    /** The phone's feature `ops2` (docs/DESK.md §8.15). */
    private fun ops2(phone: StubPhone) = "ops2" in phone.features
    private fun usesOps2(op: JsonObject) = op.str("op").startsWith("folder.") || (op.str("op") == "video.set" && ("look" in op || "pos" in op)) || (op.str("op") == "clip.set" && "offWall" in op)

    private fun check(a: Area, op: JsonObject, folders: MutableSet<String>): String? {
        val kind = op.str("op")
        if (op.str("id").length != 22) return "invalid"
        if (kind.startsWith("folder.")) return when {
            a.name != DeskLibrary.PRIVATE || (op["folder"] as? JsonPrimitive)?.isString != true || op.str("folder").length > 80 || op.str("name").length > 80 -> "invalid"
            kind == "folder.put" -> op.strings("mids").let { m -> if (m.isEmpty()) "invalid" else if (m.any { it !in a.videos }) "not_found" else null.also { folders += op.str("folder") } }
            kind == "folder.rename" && op.str("name").isBlank() -> "invalid"
            else -> if (folders.remove(op.str("folder"))) null.also { if (kind == "folder.rename") folders += op.str("name") } else "not_found"
        }
        if (kind.startsWith("playlist.")) {
            val mids = op.strings("mids")
            if ((kind == "playlist.add" || "mids" in op) && (mids.isEmpty() || mids.any { it !in a.videos })) return if (mids.isEmpty()) "invalid" else "not_found"
            if (kind != "playlist.add" && op.str("playlistId") !in a.playlists) return "not_found"
            if (op.str("name").length > 200) return "invalid"
            return null
        }
        val v = a.videos[op.str("mid")] ?: return "not_found"
        return when (kind) {
            "clip.add" -> clipValues(v, op.long("start"), op.long("end"), op)
            "clip.set", "clip.delete" -> {
                val c = v.clips.firstOrNull { it.id == op.str("clipId") } ?: return null // a clip that's gone is a conflict, as on the phone
                if (kind == "clip.set") clipValues(v, if ("start" in op) op.long("start") else c.start, if ("end" in op) op.long("end") else c.end, op) else null
            }
            "mark.add", "mark.delete" -> if (op.long("atMs", -1) < 0) "invalid" else null
            "removal.add", "removal.delete" -> if (op.long("first") < 0 || op.long("last") < op.long("first")) "invalid" else null
            "video.set" -> if (op.strings("tags").size > 8) "invalid" else null
            else -> "invalid"
        }
    }

    private fun clipValues(v: Video, start: Long, end: Long, op: JsonObject): String? = when {
        end - start < 200 || start < 0 -> "invalid" // past the known length is fine (4.21.1)
        op.strings("tags").size > 8 || op.str("name").length > 200 -> "invalid"
        else -> null
    }

    /**
     * The ops whose `expect` doesn't hold, checked as the phone's StoreOps checks them: a clip op
     * against the clip as the ops before it in the batch left it (a working copy each op changes,
     * conflicting or not; a delete takes it out), a playlist op against the playlist before the batch.
     */
    private fun conflicts(a: Area, ops: List<JsonObject>): List<String> {
        val work = HashMap<String, Clip?>()
        val out = ArrayList<String>()
        for (op in ops) {
            val e = op.obj("expect")
            when (op.str("op")) {
                "clip.set", "clip.delete" -> {
                    val key = op.str("mid") + "/" + op.str("clipId")
                    val c = if (work.containsKey(key)) work[key] else a.videos[op.str("mid")]?.clips?.firstOrNull { it.id == op.str("clipId") }?.let(::copy)
                    if (c == null) { out += op.str("id"); continue }
                    if (e == null || !e.all { (k, v) -> field(c, k) == v }) out += op.str("id")
                    if (op.str("op") == "clip.delete") work[key] = null else { set(c, op); work[key] = c }
                }
                "playlist.set", "playlist.delete" -> if (a.playlists[op.str("playlistId")]?.updated != e?.long("updated")) out += op.str("id")
            }
        }
        return out
    }

    private fun copy(c: Clip) = Clip(c.id, c.start, c.end, c.repeat, c.rating, c.name, c.tags, c.zoom, c.on, c.created, c.offWall)

    private fun set(c: Clip, op: JsonObject) {
        if ("start" in op) c.start = op.long("start"); if ("end" in op) c.end = op.long("end")
        if ("repeat" in op) c.repeat = op.int("repeat"); if ("rating" in op) c.rating = op.int("rating")
        if ("name" in op) c.name = op.str("name").trim(); if ("tags" in op) c.tags = op.strings("tags")
        if ("zoom" in op) c.zoom = op["zoom"]!!; if ("on" in op) c.on = op.bool("on", true)
        if ("offWall" in op) c.offWall = op.bool("offWall")
    }

    private fun field(c: Clip, k: String): JsonElement = when (k) {
        "start" -> JsonPrimitive(c.start); "end" -> JsonPrimitive(c.end); "repeat" -> JsonPrimitive(c.repeat)
        "rating" -> JsonPrimitive(c.rating); "name" -> JsonPrimitive(c.name); "tags" -> JsonArray(c.tags.map(::JsonPrimitive))
        "zoom" -> c.zoom; "on" -> JsonPrimitive(c.on); "offWall" -> JsonPrimitive(c.offWall); else -> JsonNull
    }

    private fun apply(a: Area, op: JsonObject): JsonObject {
        val id = op.str("id")
        val kind = op.str("op")
        val v = a.videos[op.str("mid")]
        when (kind) {
            "clip.add" -> {
                val c = Clip("c%07d".format(nextClip++), op.long("start"), op.long("end"), op.int("repeat", 1), op.int("rating"),
                    op.str("name"), op.strings("tags"), op["zoom"] ?: JsonNull, op.bool("on", true), clock++)
                v!!.clips += c
                return J.obj("id" to id, "clipId" to c.id)
            }
            "clip.set" -> {
                set(v!!.clips.first { it.id == op.str("clipId") }, op)
            }
            "clip.delete" -> v!!.clips.removeIf { it.id == op.str("clipId") }
            "mark.add" -> v!!.marks += op.long("atMs")
            "mark.delete" -> v!!.marks -= op.long("atMs")
            "removal.add" -> (op.long("first") to op.long("last")).let { if (it !in v!!.removals) v.removals += it }
            "removal.delete" -> v!!.removals -= (op.long("first") to op.long("last"))
            "video.set" -> { if ("fav" in op) v!!.fav = op.bool("fav"); if ("tags" in op) v!!.tags = op.strings("tags"); op.obj("look")?.let { v!!.look = it }; if ("pos" in op) v!!.pos = op.long("pos") }
            "folder.put" -> {
                val to = op.str("folder").let { n -> a.folders.firstOrNull { it.equals(n, true) } ?: n }
                if (to.isNotEmpty()) a.folders += to
                for (m in op.strings("mids")) a.videos.getValue(m).vaultFolder = to
            }
            "folder.rename" -> { val (from, to) = op.str("folder") to op.str("name"); a.folders -= from; a.folders += to; for (x in a.videos.values) if (x.vaultFolder == from) x.vaultFolder = to }
            "folder.delete" -> { a.folders -= op.str("folder"); for (x in a.videos.values) if (x.vaultFolder == op.str("folder")) x.vaultFolder = "" }
            "playlist.add" -> {
                val p = Playlist("p%07d".format(nextClip++), op.str("name"), op.strings("mids"), clock++)
                a.playlists[p.id] = p
                return J.obj("id" to id, "playlistId" to p.id)
            }
            "playlist.set" -> a.playlists.getValue(op.str("playlistId")).let { p ->
                if ("name" in op) p.name = op.str("name"); if ("mids" in op) p.mids = op.strings("mids"); p.updated = clock++
            }
            "playlist.delete" -> a.playlists.remove(op.str("playlistId"))
        }
        return J.obj("id" to id)
    }

    private fun revOf(a: Area) = DeskMath.b64u(DeskMath.sha256("${a.name}${a.rev}".toByteArray())).take(22)

    fun json(a: Area): String = J.obj(
        "area" to a.name, "rev" to revOf(a), "generated" to 1,
        "videos" to JsonArray(a.videos.values.map { v ->
            J.obj("mid" to v.mid, "name" to v.name, "durationMs" to v.durationMs, "size" to v.size, "folder" to v.folder, "modified" to v.modified, "pos" to v.pos, "views" to v.views, "fav" to v.fav, "tags" to v.tags, "look" to v.look, "vaultFolder" to v.vaultFolder,
                "marks" to v.marks.toList(), "removals" to JsonArray(v.removals.map { JsonArray(listOf(JsonPrimitive(it.first), JsonPrimitive(it.second))) }),
                "clips" to JsonArray(v.clips.map { c ->
                    J.obj("id" to c.id, "start" to c.start, "end" to c.end, "repeat" to c.repeat, "rating" to c.rating, "on" to c.on,
                        "created" to c.created, "name" to c.name, "tags" to c.tags, "zoom" to c.zoom, "offWall" to c.offWall)
                }))
        }),
        "playlists" to JsonArray(a.playlists.values.map { p -> J.obj("id" to p.id, "name" to p.name, "created" to 1, "updated" to p.updated, "videos" to p.mids) }),
        "edits" to JsonArray(emptyList()), "folders" to a.folders.toList(),
    ).toString()

    /** Puts the libraries built from this store into [phone]. */
    @Synchronized fun publish(phone: StubPhone) {
        phone.library = json(pub); phone.rev = revOf(pub)
        phone.privateLibrary = json(priv); phone.privateRev = revOf(priv)
        phone.poke()
    }
}
