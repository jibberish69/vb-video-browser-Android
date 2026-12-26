package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import org.json.JSONArray
import org.json.JSONObject

/** One thing the phone plays on this TV: [mid] from [start] to [end] ms ([end] 0 or less: to the video's end). [index] is its place in the phone's list. */
data class RemoteItem(val index: Int, val mid: String, val start: Long, val end: Long, val loop: Boolean)

/**
 * 📱 What the phone, as the TV's remote, asks through the mailbox (docs/ROADMAP-5.md §12.3).
 * [parse] gives null for anything that isn't one of these: the TV then does nothing.
 */
sealed class RemoteCommand {
    abstract val session: String

    /**
     * Play [items]: one at a time in order, or ([wall]) side by side on [tiles] tiles with sound
     * from tile [sound]. [startAt] is the place in [items] to start with.
     */
    data class Play(
        override val session: String, val wall: Boolean, val tiles: Int, val sound: Int,
        val items: List<RemoteItem>, val startAt: Int,
    ) : RemoteCommand()

    enum class Do { PAUSE, PLAY, NEXT, PREV, SEEK, TILES }

    /** [what] for [tile], or (null) for all of them; a seek without one is for the tile with sound. */
    data class Ctl(override val session: String, val what: Do, val toMs: Long = 0, val n: Int = 0, val tile: Int? = null) : RemoteCommand()

    data class Stop(override val session: String) : RemoteCommand()

    companion object {
        /** The most items in one play, so a broken answer can't fill the TV's memory. */
        const val MAX_ITEMS = 1000
        /** 9 random bytes, `b64u`. */
        private val SESSION = Regex("^[A-Za-z0-9_-]{12}$")

        fun parse(type: String, body: JSONObject): RemoteCommand? {
            val id = body.optString("session").takeIf { SESSION.matches(it) } ?: return null
            return when (type) {
                "remote.play" -> play(id, body)
                "remote.ctl" -> ctl(id, body)
                "remote.stop" -> Stop(id)
                else -> null
            }
        }

        private fun play(id: String, o: JSONObject): Play? {
            val wall = when (o.optString("mode")) { "wall" -> true; "player" -> false; else -> return null }
            val arr = o.optJSONArray("items") ?: return null
            if (arr.length() !in 1..MAX_ITEMS) return null
            val items = (0 until arr.length()).map { i ->
                val it = arr.optJSONObject(i) ?: return null
                val mid = it.optString("mid").takeIf(DeskMath::validMid) ?: return null
                val start = it.optLong("start", -1).coerceAtLeast(-1)
                val end = it.optLong("end", -1).coerceAtLeast(-1)
                if (end > 0 && end <= start) return null
                RemoteItem(i, mid, start, end, it.optBoolean("loop", false))
            }
            val tiles = if (wall) o.optInt("tiles", 1).coerceIn(1, WallActivity.MAX_TILES) else 1
            return Play(id, wall, tiles, o.optInt("sound", 0).takeIf { it in 0 until tiles } ?: 0, items,
                o.optInt("startAt", 0).takeIf { it in items.indices } ?: 0)
        }

        private fun ctl(id: String, o: JSONObject): Ctl? {
            val tile = if (o.has("tile") && !o.isNull("tile")) {
                o.optInt("tile", -1).takeIf { it in 0 until WallActivity.MAX_TILES } ?: return null
            } else null
            return when (o.optString("do")) {
                "pause" -> Ctl(id, Do.PAUSE, tile = tile)
                "play" -> Ctl(id, Do.PLAY, tile = tile)
                "next" -> Ctl(id, Do.NEXT, tile = tile)
                "prev" -> Ctl(id, Do.PREV, tile = tile)
                "seek" -> o.optLong("toMs", -1).takeIf { it >= 0 }?.let { Ctl(id, Do.SEEK, toMs = it, tile = tile) }
                "tiles" -> o.optInt("n", 0).takeIf { it in 1..WallActivity.MAX_TILES }?.let { Ctl(id, Do.TILES, n = it) }
                else -> null
            }
        }
    }
}

/** Where one tile is: [item] is the place in the phone's list, times count from the clip's own start. */
data class RemoteTileState(val i: Int, val mid: String, val item: Int, val posMs: Long, val durMs: Long)

/** The body of `POST /v1/remote/state` (docs/ROADMAP-5.md §12.3). It names nothing: only the TV's own mids. */
data class RemoteState(val session: String, val state: String, val wall: Boolean, val tiles: List<RemoteTileState> = emptyList(), val error: String = "") {
    /** The last word on its session: it is sent again when it didn't get through. */
    val last: Boolean get() = state == IDLE || error == MISSING && tiles.isEmpty()

    fun json(): ByteArray = JSONObject().put("v", 1).put("session", session).put("state", state)
        .put("mode", if (wall) "wall" else "player")
        .put("tiles", JSONArray().also { a ->
            tiles.forEach { a.put(JSONObject().put("i", it.i).put("mid", it.mid).put("item", it.item).put("posMs", it.posMs).put("durMs", it.durMs)) }
        })
        .put("error", error).toString().toByteArray()

    companion object {
        const val PLAYING = "playing"
        const val PAUSED = "paused"
        const val IDLE = "idle"
        const val ERROR = "error"
        /** A mid isn't in the TV's library. */
        const val MISSING = "missing"
        /** The TV can't play it. */
        const val DECODE = "decode"
    }
}
