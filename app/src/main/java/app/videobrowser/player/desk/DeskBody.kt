package app.videobrowser.player.desk

import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

/** 📨 A request's JSON body, read as a stream: valid UTF-8, one object, no name twice, nested at most [MAX_DEPTH] deep. */
internal object DeskBody {
    /** The body's object, or null when it isn't one. Throws on malformed JSON. */
    fun read(body: InputStream): Map<*, *>? {
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val r = JsonReader(InputStreamReader(body, dec))
        r.isLenient = false
        val top = value(r, 0) as? Map<*, *> ?: return null
        return if (r.peek() == JsonToken.END_DOCUMENT) top else null
    }

    /** A JSON number as sent (its text). */
    class Num(val text: String) {
        fun long(): Long? = if (INT.matches(text)) text.toLongOrNull() else null
        fun float(): Float? = text.toDoubleOrNull()?.takeIf { it.isFinite() }?.toFloat()
    }

    /** One JSON value: a map (keys once each), a list, a string, a [Num], a Boolean or null. */
    private fun value(r: JsonReader, depth: Int): Any? {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("too deep")
        return when (r.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val m = LinkedHashMap<String, Any?>()
                r.beginObject()
                while (r.hasNext()) {
                    val k = r.nextName()
                    if (m.containsKey(k)) throw IllegalArgumentException("a name twice")
                    m[k] = value(r, depth + 1)
                }
                r.endObject()
                m
            }
            JsonToken.BEGIN_ARRAY -> {
                val l = ArrayList<Any?>()
                r.beginArray()
                while (r.hasNext()) l += value(r, depth + 1)
                r.endArray()
                l
            }
            JsonToken.STRING -> r.nextString()
            JsonToken.NUMBER -> Num(r.nextString())
            JsonToken.BOOLEAN -> r.nextBoolean()
            JsonToken.NULL -> { r.nextNull(); null }
            else -> throw IllegalArgumentException("not a value")
        }
    }

    /** How deep a body's JSON may nest (an op's `expect.zoom` is the deepest: 5). */
    private const val MAX_DEPTH = 8
    private val INT = Regex("-?(0|[1-9][0-9]*)")
}
