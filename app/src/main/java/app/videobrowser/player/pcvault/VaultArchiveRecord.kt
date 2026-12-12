package app.videobrowser.player.pcvault

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/** Only fields emitted by PcVaultExport.meta are copied. In particular, no URI, path, edit
 * or playlist supplied by a file can be opened, stored or used to choose a destination. */
internal class VaultArchiveRecord private constructor(
    val video: VideoRef,
    val clips: List<Clip>,
    val marks: List<Long>,
    val tags: List<String>,
    val favorite: Boolean,
) {
    fun at(destination: VideoRef): VideoRecord {
        require(destination.name == video.name && destination.size == video.size)
        return VideoRecord(destination, fav = favorite, tags = tags,
            clips = clips.toMutableList(), marks = marks.toMutableList())
    }

    companion object {
        private fun number(value: Any): Long {
            require(value is Int || value is Long)
            return (value as Number).toLong()
        }

        private fun JSONObject.num(field: String, default: Long = 0, max: Long = Long.MAX_VALUE): Long =
            (if (has(field)) number(get(field)) else default).also { require(it in 0..max) }

        private fun JSONObject.flag(field: String, default: Boolean): Boolean =
            if (has(field)) get(field) as Boolean else default

        private fun JSONObject.array(field: String): JSONArray = if (has(field)) getJSONArray(field) else JSONArray()

        private fun JSONObject.tags(): List<String> = array("tags").let { a ->
            List(a.length()) { (a.get(it) as String).also { tag -> require(tag.isNotBlank()) } }
        }

        private fun JSONObject.scale(field: String, range: ClosedFloatingPointRange<Float>): Float =
            (get(field) as Number).toFloat().also { require(it in range) }

        private fun clip(c: JSONObject): Clip {
            val id = c.get("id") as String
            val start = c.num("start", -1, Long.MAX_VALUE / 1000)
            val end = c.num("end", -1, Long.MAX_VALUE / 1000)
            require(id.isNotBlank() && end > start)
            val repeat = c.num("repeat", 1, 100).toInt()
            require(repeat > 0)
            val zoom = if (!c.has("zoom")) null else c.getJSONObject("zoom").run {
                Zoom(scale("s", 1f..100f), scale("x", 0f..1f), scale("y", 0f..1f))
            }
            return Clip(id, start, end, repeat, c.num("rating", max = 5).toInt(),
                zoom, c.flag("on", true), c.num("created"),
                if (c.has("name")) c.get("name") as String else "", c.tags())
        }

        /** A verified archive may still contain an unsupported description. Do not silently
         * discard a damaged clip or change the name used to reconnect a Settings backup. */
        fun parse(checked: VaultArchiveCheck.Result): VaultArchiveRecord {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(checked.metadata)).toString()
            val obj = JSONObject(text)
            val name = obj.get("name") as String
            require(name.isNotBlank() && name == name.trim() && !name.startsWith('.') &&
                name.toByteArray().size <= 255 && name.none {
                    it.isISOControl() || it in "\\/:\"*?<>|" || it.category == CharCategory.FORMAT
                })
            require(name.substringAfterLast('.', "").lowercase() in
                setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "ts", "avi"))
            val size = obj.num("size", -1)
            require(size > 0 && size == checked.mediaBytes)
            val ref = VideoRef("", name, size, obj.num("durationMs", max = Long.MAX_VALUE / 1000),
                obj.num("width", max = 65535).toInt(), obj.num("height", max = 65535).toInt(),
                modified = obj.num("modified"))
            val marks = obj.array("marks").let { a ->
                List(a.length()) { number(a.get(it)).also { ms -> require(ms in 0..Long.MAX_VALUE / 1000) } }.sorted()
            }
            val ids = hashSetOf<String>()
            val clips = obj.array("clips").let { a ->
                List(a.length()) { clip(a.getJSONObject(it)).also { item -> require(ids.add(item.id)) } }
            }
            return VaultArchiveRecord(ref, clips, marks, obj.tags(), obj.flag("fav", false))
        }
    }
}
