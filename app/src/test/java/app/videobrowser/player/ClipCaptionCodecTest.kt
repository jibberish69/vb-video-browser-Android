package app.videobrowser.player

import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.edits.ClipCaptionCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * JVM codec regressions. Store's atomic load/write behavior and Android rendering
 * have separate integration tests.
 */
class ClipCaptionCodecTest {
    private fun cue(
        id: String = "cue-1", start: Long = 1_000L, end: Long = 2_000L,
        text: String = "Caption",
    ) = ClipCaption(id, start, end, text)

    private fun rawCue(
        id: Any = "cue-1", start: Any = 1_000L, end: Any = 2_000L,
        text: Any = "Caption",
    ) = JSONObject().put("id", id).put("sourceStartMs", start)
        .put("sourceEndMs", end).put("text", text)

    private fun envelope(cues: JSONArray = JSONArray().put(rawCue())) = JSONObject()
        .put("version", 1L).put("timebase", "source-ms").put("cues", cues)

    private fun part(extension: Any) = JSONObject().put(ClipCaptionCodec.FIELD, extension)

    private fun valid(part: JSONObject): List<ClipCaption> {
        val decoded = ClipCaptionCodec.readPart(part)
        assertTrue("Expected valid captions; got $decoded", decoded is ClipCaptionCodec.DecodeResult.Valid)
        return (decoded as ClipCaptionCodec.DecodeResult.Valid).captions
    }

    private fun invalid(part: JSONObject) {
        val decoded = ClipCaptionCodec.readPart(part)
        assertTrue("Expected malformed data to fail; got $decoded", decoded is ClipCaptionCodec.DecodeResult.Invalid)
        assertTrue((decoded as ClipCaptionCodec.DecodeResult.Invalid).reason.isNotBlank())
    }

    private fun encoded(captions: List<ClipCaption>): JSONObject {
        val result = ClipCaptionCodec.encode(captions)
        assertTrue("Expected encodable captions; got $result", result is ClipCaptionCodec.EncodeResult.Valid)
        return (result as ClipCaptionCodec.EncodeResult.Valid).extension
    }

    @Test fun absentExtensionIsTheLegacyEmptyDefault() {
        val oldPart = JSONObject("""{"start":1000,"end":5000,"speed":2}""")
        assertEquals(emptyList<ClipCaption>(), valid(oldPart))
        assertFalse(oldPart.has(ClipCaptionCodec.FIELD))
    }

    @Test fun explicitEmptyExtensionIsValidAndCanBeOmittedByCaller() {
        val extension = encoded(emptyList())
        assertEquals(1L, extension.getLong("version"))
        assertEquals("source-ms", extension.getString("timebase"))
        assertEquals(0, extension.getJSONArray("cues").length())
        assertEquals(emptyList<ClipCaption>(), valid(part(extension)))
    }

    @Test fun roundTripPreservesExactTextWhitespaceUnicodePipesAndOrdering() {
        val captions = listOf(
            cue("second-authored", 3_000L, 4_000L, "  café | 日本語 | 🙂\n second line\t  "),
            cue("first-in-time", 1_000L, 2_000L, "  unchanged  "),
        )
        val bytes = part(encoded(captions)).toString()
        assertEquals(captions, valid(JSONObject(bytes)))
    }

    @Test fun aDormantCueOutsideTheCurrentTrimRemainsStored() {
        val captions = listOf(cue(start = 10_000L, end = 12_000L))
        val trimmedPart = part(encoded(captions)).put("start", 20_000L).put("end", 22_000L)
        assertEquals(captions, valid(trimmedPart))
        trimmedPart.put("start", 0L).put("end", 15_000L)
        assertEquals(captions, valid(trimmedPart))
    }

    @Test fun knownCueIdsMayRecurAcrossSeparateSplitChildParts() {
        val captions = listOf(cue())
        assertEquals(captions, valid(part(encoded(captions)).put("start", 0L).put("end", 1_500L)))
        assertEquals(captions, valid(part(encoded(captions)).put("start", 1_500L).put("end", 3_000L)))
    }

    @Test fun aFutureVersionIsUnsupportedWithoutParsingItsPayloadOrChangingInput() {
        val extension = JSONObject().put("version", 2L).put("timebase", "source-ms")
            .put("futurePayload", JSONObject().put("different", true))
        val input = part(extension)
        val before = input.toString()
        assertEquals(ClipCaptionCodec.DecodeResult.Unsupported(2L, "source-ms"), ClipCaptionCodec.readPart(input))
        assertEquals(before, input.toString())
    }

    @Test fun aFutureTimebaseIsUnsupportedWithoutConversionToOutputTimes() {
        val input = part(envelope().put("timebase", "source-frames"))
        assertEquals(ClipCaptionCodec.DecodeResult.Unsupported(1L, "source-frames"), ClipCaptionCodec.readPart(input))
        assertEquals("source-frames", input.getJSONObject(ClipCaptionCodec.FIELD).getString("timebase"))
    }

    @Test fun malformedEnvelopeTypesAreInvalidRatherThanEmpty() {
        listOf(JSONObject.NULL, JSONArray(), "{}", 1L, false).forEach { invalid(part(it)) }
        listOf("version", "timebase", "cues").forEach { field ->
            invalid(part(envelope().apply { remove(field) }))
        }
        invalid(part(envelope().put("cues", JSONObject())))
        invalid(part(envelope().put("timebase", 1L)))
        invalid(part(envelope().put("timebase", " \t")))
    }

    @Test fun malformedVersionDoesNotBecomeARecognizedVersion() {
        listOf("1", 1.0, 0L, -1L, JSONObject.NULL, true).forEach { version ->
            invalid(part(envelope().put("version", version)))
        }
    }

    @Test fun unknownVersionOneFieldsFailToPreventLossOnResave() {
        invalid(part(envelope().put("newFeature", true)))
        invalid(part(envelope(JSONArray().put(rawCue().put("style", "future-style")))))
    }

    @Test fun malformedCueObjectsAndMissingFieldsAreInvalid() {
        listOf(JSONObject.NULL, JSONArray(), "caption").forEach { value ->
            invalid(part(envelope(JSONArray().put(value))))
        }
        listOf("id", "sourceStartMs", "sourceEndMs", "text").forEach { field ->
            invalid(part(envelope(JSONArray().put(rawCue().apply { remove(field) }))))
        }
        invalid(part(envelope(JSONArray().put(rawCue(id = 5L)))))
        invalid(part(envelope(JSONArray().put(rawCue(text = false)))))
    }

    @Test fun parsedDecimalExponentAndNumericStringTimesAreRejected() {
        val tokens = listOf("1.0", "1e3", "\"1000\"", "true", "null", "9223372036854775808")
        for (token in tokens) {
            val raw = """{"clipCaptions":{"version":1,"timebase":"source-ms","cues":[{"id":"c","sourceStartMs":$token,"sourceEndMs":2000,"text":"x"}]}}"""
            invalid(JSONObject(raw))
        }
        invalid(part(envelope(JSONArray().put(rawCue(end = 2_000.0)))))
        invalid(part(envelope(JSONArray().put(rawCue(end = "2000")))))
    }

    @Test fun sourceTimesMustBeNonnegativeOrderedAndMicrosecondSafe() {
        invalid(part(envelope(JSONArray().put(rawCue(start = -1L)))))
        invalid(part(envelope(JSONArray().put(rawCue(start = 2_000L, end = 2_000L)))))
        invalid(part(envelope(JSONArray().put(rawCue(start = 2_001L, end = 2_000L)))))
        invalid(part(envelope(JSONArray().put(rawCue(end = ClipCaptionCodec.MAX_SOURCE_MS + 1L)))))
        invalid(part(envelope(JSONArray().put(rawCue(start = Long.MAX_VALUE - 1L, end = Long.MAX_VALUE)))))
        val lastSafe = cue(start = ClipCaptionCodec.MAX_SOURCE_MS - 1L, end = ClipCaptionCodec.MAX_SOURCE_MS)
        assertEquals(listOf(lastSafe), valid(JSONObject(part(encoded(listOf(lastSafe))).toString())))
        assertEquals(ClipCaptionCodec.MAX_SOURCE_MS * 1_000L, Math.multiplyExact(lastSafe.sourceEndMs, 1_000L))
    }

    @Test fun largeIntegersDoNotPassThroughDoubleAndLosePrecision() {
        val captions = listOf(cue(start = 9_007_199_254_740_992L, end = 9_007_199_254_740_993L))
        assertEquals(captions, valid(JSONObject(part(encoded(captions)).toString())))
    }

    @Test fun idsAreRequiredBoundedAndUniqueWithinEachPart() {
        listOf("", " \t", "i".repeat(129)).forEach { id ->
            invalid(part(envelope(JSONArray().put(rawCue(id = id)))))
        }
        val maximum = cue(id = "i".repeat(128))
        assertEquals(listOf(maximum), valid(part(encoded(listOf(maximum)))))
        invalid(part(envelope(JSONArray().put(rawCue()).put(rawCue(start = 3_000L, end = 4_000L)))))
    }

    @Test fun blankAndOversizedTextFailWithoutTruncation() {
        listOf("", " \n\t ", "x".repeat(401)).forEach { text ->
            val input = part(envelope(JSONArray().put(rawCue(text = text))))
            val before = input.toString()
            invalid(input)
            assertEquals(before, input.toString())
        }
        val maximum = cue(text = "x".repeat(400))
        assertEquals(listOf(maximum), valid(part(encoded(listOf(maximum)))))
    }

    @Test fun authoringLimitDoesNotSilentlyKeepOnlyFirstTwoHundredCues() {
        val maximum = List(200) { index -> cue(id = "c-$index") }
        assertEquals(maximum, valid(part(encoded(maximum))))
        val oversized = JSONArray()
        repeat(201) { index -> oversized.put(rawCue(id = "c-$index")) }
        invalid(part(envelope(oversized)))
    }

    @Test fun encodeRejectsInvalidDefinitionsWithTypedResults() {
        val invalidLists = listOf(
            listOf(cue(start = -1L)),
            listOf(cue(text = " ")),
            listOf(cue(id = "i".repeat(129))),
            listOf(cue(end = ClipCaptionCodec.MAX_SOURCE_MS + 1L)),
            listOf(cue(), cue()),
            List(201) { index -> cue(id = "c-$index") },
        )
        invalidLists.forEach { captions ->
            assertTrue(ClipCaptionCodec.encode(captions) is ClipCaptionCodec.EncodeResult.Invalid)
        }
    }

    @Test fun legacyFixedIntervalsAreNeverGuessedToBeClipRelative() {
        val fixed = JSONArray().put(JSONArray().put(1_000L).put(2_000L).put("legacy"))
        val oldPart = JSONObject().put("captions", fixed)
        assertEquals(emptyList<ClipCaption>(), valid(oldPart))
        invalid(part(fixed))
        val malformed = part(envelope(JSONArray().put(JSONArray().put(1_000L).put(2_000L).put("legacy"))))
        invalid(malformed)
        assertEquals(3, fixed.getJSONArray(0).length())
    }
}

