package app.videobrowser.player.offload

import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject

/** 📦 What the PC is given and what it answers (docs/DESK.md §8.23), and which videos are worth offering. Pure. */
object OffloadPlan {
    /** A video this big is offered. */
    const val BIG = 200L * 1024 * 1024
    /** One not opened for this long. */
    const val IDLE_MS = 30L * 24 * 60 * 60_000

    /** A video of the phone's as it is asked about: [last] opened (0: never, then its date counts), [used]: it has clips or is in an edit. */
    class Video(val ref: VideoRef, val last: Long, val used: Boolean)

    /** The ones the owner has finished with: used, not opened for 30 days, 200 MB or more. Biggest first. */
    fun candidates(videos: List<Video>, now: Long): List<VideoRef> = videos.filter { v ->
        v.used && v.ref.onPhone && OffloadFiles.inGallery(v.ref) && v.ref.size >= BIG && now - maxOf(v.last, v.ref.modified) >= IDLE_MS
    }.map { it.ref }.sortedByDescending { it.size }

    /**
     * `GET /v1/offload/plan`. [items]: whole files whose hash is known, each public now. [expect]: every file
     * the phone relies on this PC having.
     */
    fun json(items: List<OffloadIndex.Entry>, midKey: ByteArray, expect: List<String>, ackDeleted: List<String>, ackForgotten: List<String>): JSONObject =
        JSONObject().put("items", JSONArray().apply {
            items.take(OffloadIndex.MAX).forEach { e ->
                put(JSONObject().put("fileId", e.id).put("kind", "plain").put("area", "public").put("mid", DeskMath.mid(midKey, e.ref.key)).put("size", e.ref.size).put("sha256", e.sha))
            }
        }).put("expect", JSONArray(expect)).put("ackDeleted", JSONArray(ackDeleted)).put("ackForgotten", JSONArray(ackForgotten))
}

/** 📋 `POST /v1/offload/inventory`: what the PC says it has. An id it doesn't list means nothing. */
class OffloadInventory(val epoch: String, val seq: Long, val folder: Boolean, val freeBytes: Long, val files: List<File>, val deleted: List<String>, val forgotten: List<String>) {
    /** [sha]: null when the PC doesn't say. */
    class File(val id: String, val state: String, val sha: String?, val size: Long, val checkedAt: Long)

    companion object {
        const val OK = "ok"
        const val UNCHECKED = "unchecked"
        const val DAMAGED = "damaged"
        const val MISSING = "missing"
        const val AWAY = "away"
        const val ELSEWHERE = "elsewhere"
        const val UNKNOWN = "unknown"
        val STATES = setOf(OK, UNCHECKED, DAMAGED, MISSING, AWAY, ELSEWHERE, UNKNOWN)
        /** The file is there, whatever its bytes. */
        val THERE = setOf(OK, UNCHECKED, DAMAGED)

        /** Throws when it isn't one. A state this version doesn't know is [UNKNOWN]: never good, never lost. */
        fun parse(o: JSONObject): OffloadInventory {
            val epoch = o.get("epoch").toString()
            require(epoch.length in 1..64)
            fun ids(name: String): List<String> = o.optJSONArray(name)?.let { a -> List(a.length()) { a.getString(it).also { id -> require(TransferMath.validId(id)) } } }.orEmpty()
            val a = o.getJSONArray("files")
            return OffloadInventory(epoch, o.getLong("seq"), o.getBoolean("folder"), o.optLong("freeBytes", -1), List(a.length()) { i ->
                val f = a.getJSONObject(i)
                File(f.getString("fileId").also { require(TransferMath.validId(it)) }, f.getString("state").takeIf { it in STATES } ?: UNKNOWN,
                    f.optString("sha256").takeIf { it.length == 64 }, f.optLong("size", -1), f.optLong("checkedAt"))
            }, ids("deleted"), ids("forgotten"))
        }
    }
}
