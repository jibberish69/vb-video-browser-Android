package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import org.json.JSONArray
import org.json.JSONObject

/** 🎞 One public video as the phone lists it (docs/DESK.md §8.4), by its [mid]: never a path. */
data class TvVideo(
    val mid: String,
    val name: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val clips: List<TvClip>,
)

/** ✂ A saved clip of a video: [start] to [end] in ms. */
data class TvClip(val id: String, val mid: String, val start: Long, val end: Long, val name: String, val on: Boolean) {
    val lengthMs: Long get() = end - start
}

/**
 * 📚 The phone's public library, or its private one (M3, §8.10.1), held in memory only: nothing of
 * it is written on the TV. Read from `GET /v1/library?area=public|private`, with the phone's own
 * field shapes; unknown fields (a private video's `vaultFolder`, the private `folders`) are
 * ignored and missing ones take their defaults (§8.1).
 */
class TvLibrary(val rev: String, val videos: List<TvVideo>) {
    /** Every clip that is switched on, in the order the videos come. */
    val clips: List<TvClip> = videos.flatMap { v -> v.clips.filter { it.on && it.lengthMs > 0 } }

    fun video(mid: String): TvVideo? = videos.firstOrNull { it.mid == mid }

    companion object {
        /** The library of [area] from the phone's answer, or null when it isn't one. */
        fun parse(json: String, area: String = "public"): TvLibrary? = runCatching {
            val o = JSONObject(json)
            if (o.optString("area") != area) return null
            val arr = o.optJSONArray("videos") ?: JSONArray()
            val videos = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::video) }
            TvLibrary(o.optString("rev"), videos)
        }.getOrNull()

        private fun video(v: JSONObject): TvVideo? {
            val mid = v.optString("mid").takeIf(DeskMath::validMid) ?: return null
            val clips = v.optJSONArray("clips") ?: JSONArray()
            return TvVideo(
                mid = mid,
                name = v.optString("name"),
                durationMs = v.optLong("durationMs"),
                width = v.optInt("width"),
                height = v.optInt("height"),
                clips = (0 until clips.length()).mapNotNull { i ->
                    val c = clips.optJSONObject(i) ?: return@mapNotNull null
                    TvClip(c.optString("id"), mid, c.optLong("start"), c.optLong("end"), c.optString("name"), c.optBoolean("on", true))
                },
            )
        }
    }
}
