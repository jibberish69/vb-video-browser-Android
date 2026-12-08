package app.videobrowser.player.edits

import app.videobrowser.player.data.ClipCaption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Codec for the optional EditPart.clipCaptions extension.
 *
 * STAGING REQUIREMENT: callers must use a transactional whole-document load/import result.
 * Unsupported or Invalid must preserve the original bytes, block writes to that
 * unreadable document, and leave current in-memory state untouched. Never turn either
 * result into an empty list inside a broad runCatching/fallback path.
 *
 * Source coordinates are authored milliseconds, independent of current trim/speed.
 * Empty or currently out-of-trim definitions are not a reason to discard valid data.
 * The caller omits FIELD when encoding an empty caption list. Full-edit authored-ID
 * limits and cross-part lineage validation are enforced by CaptionAuthoring.validate;
 * staging must call that gate before accepting an edit.
 *
 * Limits use Kotlin String.length (UTF-16 code units), matching the existing editor.
 * Text and IDs are preserved verbatim. No trimming, truncating, coercing numeric strings,
 * interpreting legacy output intervals, or guessing a future schema is permitted.
 */
internal object ClipCaptionCodec {
    const val FIELD = "clipCaptions"
    const val VERSION = 1L
    const val TIMEBASE = "source-ms"
    const val MAX_CUES_PER_PART = 200
    const val MAX_ID_LENGTH = 128
    const val MAX_TEXT_LENGTH = 400
    const val MAX_SOURCE_MS = Long.MAX_VALUE / 1_000L

    sealed interface DecodeResult {
        data class Valid(val captions: List<ClipCaption>) : DecodeResult
        data class Unsupported(val version: Long, val timebase: String) : DecodeResult
        data class Invalid(val reason: String) : DecodeResult
    }

    sealed interface EncodeResult {
        data class Valid(val extension: JSONObject) : EncodeResult
        data class Invalid(val reason: String) : EncodeResult
    }

    /** Absence is the legacy, caption-free default; an explicit JSON null is malformed. */
    fun readPart(part: JSONObject): DecodeResult {
        if (!part.has(FIELD)) return DecodeResult.Valid(emptyList())
        val extension = part.opt(FIELD) as? JSONObject
            ?: return DecodeResult.Invalid("clipCaptions must be an object.")
        val version = strictInteger(extension.opt("version"))
            ?: return DecodeResult.Invalid("clipCaptions.version must be a JSON integer.")
        if (version < 1L) return DecodeResult.Invalid("clipCaptions.version must be positive.")
        val timebase = extension.opt("timebase") as? String
            ?: return DecodeResult.Invalid("clipCaptions.timebase must be a string.")
        if (timebase.isBlank()) return DecodeResult.Invalid("clipCaptions.timebase must not be blank.")

        // Do not inspect unknown-schema payloads. The caller retains the original file bytes.
        if (version != VERSION || timebase != TIMEBASE) {
            return DecodeResult.Unsupported(version, timebase)
        }
        if (hasUnknownFields(extension, setOf("version", "timebase", "cues"))) {
            return DecodeResult.Invalid("Unexpected field in clipCaptions.")
        }
        val cues = extension.opt("cues") as? JSONArray
            ?: return DecodeResult.Invalid("clipCaptions.cues must be an array.")
        if (cues.length() > MAX_CUES_PER_PART) {
            return DecodeResult.Invalid("A part supports at most $MAX_CUES_PER_PART authored captions.")
        }

        val captions = ArrayList<ClipCaption>(cues.length())
        val seen = HashSet<String>()
        for (index in 0 until cues.length()) {
            val number = index + 1
            val cue = cues.opt(index) as? JSONObject
                ?: return DecodeResult.Invalid("Caption $number must be an object.")
            if (hasUnknownFields(cue, setOf("id", "sourceStartMs", "sourceEndMs", "text"))) {
                return DecodeResult.Invalid("Unexpected field in caption $number.")
            }
            val id = cue.opt("id") as? String
                ?: return DecodeResult.Invalid("Caption $number id must be a string.")
            val start = strictInteger(cue.opt("sourceStartMs"))
                ?: return DecodeResult.Invalid("Caption $number sourceStartMs must be a JSON integer.")
            val end = strictInteger(cue.opt("sourceEndMs"))
                ?: return DecodeResult.Invalid("Caption $number sourceEndMs must be a JSON integer.")
            val text = cue.opt("text") as? String
                ?: return DecodeResult.Invalid("Caption $number text must be a string.")
            invalidValues(id, start, end, text, number)?.let { return DecodeResult.Invalid(it) }
            if (!seen.add(id)) return DecodeResult.Invalid("Duplicate caption id in part at caption $number.")
            captions += ClipCaption(id, start, end, text)
        }
        return DecodeResult.Valid(captions.toList())
    }

    /**
     * Builds an extension without mutating the supplied part or Store.
     * The caller inserts it only after the complete edit/document has passed validation.
     * For empty captions this returns a valid empty envelope; omit FIELD when saving it.
     */
    fun encode(captions: List<ClipCaption>): EncodeResult {
        if (captions.size > MAX_CUES_PER_PART) {
            return EncodeResult.Invalid("A part supports at most $MAX_CUES_PER_PART authored captions.")
        }
        val seen = HashSet<String>()
        captions.forEachIndexed { index, caption ->
            invalidCue(caption, index + 1)?.let { return EncodeResult.Invalid(it) }
            if (!seen.add(caption.id)) return EncodeResult.Invalid("Duplicate caption id in part at caption ${index + 1}.")
        }
        return try {
            val cues = JSONArray()
            captions.forEach { caption ->
                cues.put(JSONObject()
                    .put("id", caption.id)
                    .put("sourceStartMs", caption.sourceStartMs)
                    .put("sourceEndMs", caption.sourceEndMs)
                    .put("text", caption.text))
            }
            EncodeResult.Valid(JSONObject()
                .put("version", VERSION)
                .put("timebase", TIMEBASE)
                .put("cues", cues))
        } catch (_: JSONException) {
            // A construction failure is reported to the staging caller, never an empty extension.
            EncodeResult.Invalid("Clip captions could not be encoded.")
        }
    }

    private fun invalidCue(caption: ClipCaption, number: Int): String? =
        invalidValues(caption.id, caption.sourceStartMs, caption.sourceEndMs, caption.text, number)

    private fun invalidValues(id: String, start: Long, end: Long, text: String, number: Int): String? = when {
        id.isBlank() || id.length > MAX_ID_LENGTH ->
            "Caption $number id must contain 1 to $MAX_ID_LENGTH characters and not be blank."
        start < 0L || end <= start ->
            "Caption $number source times must satisfy 0 <= start < end."
        start > MAX_SOURCE_MS || end > MAX_SOURCE_MS ->
            "Caption $number source time is too large for microsecond conversion."
        text.isBlank() || text.length > MAX_TEXT_LENGTH ->
            "Caption $number text must contain 1 to $MAX_TEXT_LENGTH characters and not be blank."
        else -> null
    }

    /** Reject doubles, decimals, exponents, booleans, numeric strings and out-of-range integers. */
    private fun strictInteger(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        else -> null
    }

    private fun hasUnknownFields(value: JSONObject, allowed: Set<String>): Boolean {
        val keys = value.keys()
        while (keys.hasNext()) if (keys.next() !in allowed) return true
        return false
    }
}

