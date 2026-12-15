package app.videobrowser.desk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * 🧾 Reading the phone's JSON field by field. A field that's missing or of another kind means its
 * default (docs/DESK.md §8.1), and fields the PC doesn't know are skipped.
 */
internal object J {
    fun parse(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
    fun JsonObject.arr(k: String): JsonArray = this[k] as? JsonArray ?: JsonArray(emptyList())
    fun JsonObject.str(k: String, def: String = ""): String = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: def
    fun JsonObject.long(k: String, def: Long = 0): Long = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: def
    fun JsonObject.int(k: String, def: Int = 0): Int = long(k, def.toLong()).toInt()
    fun JsonObject.float(k: String, def: Float = 0f): Float = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.toFloat() ?: def
    fun JsonObject.bool(k: String, def: Boolean = false): Boolean = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: def
    fun JsonObject.strings(k: String): List<String> = arr(k).mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
    fun JsonObject.longs(k: String): List<Long> = arr(k).mapNotNull { (it as? JsonPrimitive)?.longOrNull }

    fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to el(v) })

    private fun el(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is List<*> -> JsonArray(v.map(::el))
        else -> error("Not JSON: ${v::class.simpleName}")
    }
}
