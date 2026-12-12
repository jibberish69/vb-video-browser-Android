package app.videobrowser.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.VideoRef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class LegacyDurationRecoveryTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val file get() = File(context.filesDir, "videos.json")
    private val key = "demo.mp4|48000"

    // Handwritten v1 fixture. The first part overruns its own copied duration.
    // The second part has a dormant source caption beyond its current trim.
    private fun legacy() = JSONObject("""
        {
          "version":1,
          "videos":{"demo.mp4|48000":{
            "uri":"content://media/4","name":"Demo.mp4","size":48000,"dur":30000,
            "marks":[1000],"clips":[{"id":"a","start":1000,"end":8000}]
          }},
          "edits":[{"id":"old","name":"Session","created":22,"updated":33,
            "parts":[
              {"v":{"uri":"content://media/4","name":"Demo.mp4","size":48000,"dur":4000,"w":640},
               "start":1000,"end":8000,"speed":1.5,"vol":0.5},
              {"v":{"uri":"content://media/4","name":"Demo.mp4","size":48000,"dur":10000},
               "start":2000,"end":9000,"clipCaptions":{
                 "version":1,"timebase":"source-ms","cues":[
                   {"id":"later","sourceStartMs":12000,"sourceEndMs":20000,"text":"  後で  "}
                 ]
               }},
              {"v":{"uri":"content://media/4","name":"Demo.mp4","size":48000,"dur":12000},
               "start":10000,"end":12000}
            ],"layers":{"captions":[[100,500,"  Title  "]]}
          }]
        }
    """.trimIndent())

    private fun record(doc: JSONObject) = doc.getJSONObject("videos").getJSONObject(key)
    private fun parts(doc: JSONObject) = doc.getJSONArray("edits").getJSONObject(0).getJSONArray("parts")

    @Before fun setup() {
        clean()
        Store.init(context)
    }

    @After fun clean() {
        Store.resetForTest()
        Store.awaitWritesForTest()
        file.delete()
        Privacy.resetForTest()
    }

    @Test fun previewAndRestoreKeepTheEntireTimelineAndOnlyCorrectStaleDurations() {
        val doc = legacy()
        val original = doc.toString()
        assertEquals(1, Store.inspect(original)!!.edits)
        assertEquals(1, Store.previewRestore(original)!!.newEdits)
        assertTrue(Store.all().isEmpty())
        assertNull(Store.edit("old"))
        val decoded = Store.Codec.decodeEdits(doc).single()
        assertEquals(original, doc.toString())
        assertEquals(1, Store.restore(original)!!.edits)
        val edit = Store.edit("old")!!
        assertEquals(decoded, edit)
        assertEquals(listOf(30_000L, 30_000L, 12_000L), edit.parts.map { it.video.durationMs })
        assertEquals(listOf(1_000L to 8_000L, 2_000L to 9_000L, 10_000L to 12_000L), edit.parts.map { it.start to it.end })
        assertEquals(640, edit.parts.first().video.width)
        assertEquals(1.5f, edit.parts.first().speed, 0f)
        assertEquals(0.5f, edit.parts.first().volume, 0f)
        assertEquals(33L, edit.updated)
        assertEquals(listOf(ClipCaption("later", 12_000, 20_000, "  後で  ")), edit.parts[1].clipCaptions)
        assertEquals(listOf(TimedCaption(100, 500, "  Title  ")), edit.layers.captions)
        assertEquals(1, Store.clips(key).size)
        assertEquals(listOf(1_000L), Store.marks(key))
        assertEquals(edit, Store.Codec.decodeEdits(Store.backupText(true)).single())
    }

    @Test fun initialLoadOfAStalePrivateTimelineIsWritableAndDurable() {
        Store.resetForTest()
        val original = legacy().put("private", JSONArray().put(key)).toString()
        file.writeText(original)
        Store.init(context)
        assertFalse(Store.writeBlocked)
        assertEquals(original, file.readText())
        val edit = Store.edit("old")!!
        assertEquals(30_000L, edit.parts[1].video.durationMs)
        assertTrue(Store.isPrivate(key))
        assertFalse(Store.backupText(false).contains("後で"))
        Store.flush()
        Store.awaitWritesForTest()
        val saved = JSONObject(file.readText())
        assertEquals(30_000L, parts(saved).getJSONObject(1).getJSONObject("v").getLong("dur"))
        Store.resetForTest()
        Store.init(context)
        assertEquals(edit, Store.edit("old"))
    }

    @Test fun boundsStayStrictWithoutIndependentMatchingEvidence() {
        val local = VideoRef("content://media/4", "Demo.mp4", 48_000, 80_000)
        Store.setFavorite(local, true)
        val before = Store.backupText(true)
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { it.remove("videos") },
            { record(it).put("uri", "content://media/44") },
            { record(it).put("name", "DEMO.mp4") },
            { parts(it).getJSONObject(0).getJSONObject("v").put("size", 49_000) },
            { record(it).put("dur", 19_999) },
            { record(it).put("dur", Long.MAX_VALUE) },
            { record(it).put("dur", "30000") },
            { parts(it).getJSONObject(0).put("end", 30_001) },
            { parts(it).getJSONObject(1).getJSONObject("clipCaptions")
                .getJSONArray("cues").getJSONObject(0).put("sourceEndMs", 30_001) },
            { doc ->
                record(doc).put("uri", "https://example.invalid/video")
                repeat(3) { parts(doc).getJSONObject(it).getJSONObject("v").put("uri", "https://example.invalid/video") }
            },
        )
        for ((i, mutate) in mutations.withIndex()) {
            val raw = legacy().also(mutate).toString()
            assertNull("Preview mutation $i", Store.inspect(raw))
            assertNull("Restore mutation $i", Store.restore(raw))
            assertEquals(before, Store.backupText(true))
        }
    }

    @Test fun badSiblingOrMalformedSectionCannotGetDroppedDuringRecovery() {
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { parts(it).getJSONObject(2).remove("v") },
            { parts(it).getJSONObject(0).put("start", 1000.5) },
            { parts(it).getJSONObject(1).getJSONObject("clipCaptions").put("version", 2) },
            { parts(it).getJSONObject(1).getJSONObject("clipCaptions")
                .getJSONArray("cues").getJSONObject(0).put("text", " ") },
            { it.getJSONArray("edits").getJSONObject(0).getJSONObject("layers")
                .getJSONArray("captions").getJSONArray(0).put("extra") },
            { it.getJSONArray("edits").apply { put(getJSONObject(0)) } },
            { record(it).put("clips", JSONObject()) },
            { record(it).getJSONArray("clips").apply { put(getJSONObject(0)) } },
            { record(it).put("marks", JSONArray().put("invalid")) },
            { record(it).put("removals", JSONArray().put(JSONArray().put(5000).put(4999))) },
            { it.put("playlists", JSONArray().put(JSONObject().put("id", "p").put("videos", JSONArray().put(0)))) },
            { it.put("playlists", JSONArray().put(JSONObject().put("id", "p").put("private", 1))) },
        )
        for ((i, mutate) in mutations.withIndex()) {
            val raw = legacy().also(mutate).toString()
            assertNull("Restore mutation $i", Store.restore(raw))
            assertNull(Store.edit("old"))
            assertTrue(Store.all().isEmpty())
        }
    }

    @Test fun insufficientEvidenceAtStartupKeepsOriginalBytesAndBlocksAutosave() {
        Store.resetForTest()
        val original = legacy().apply { record(this).put("dur", 19_999) }.toString().toByteArray()
        file.writeBytes(original)
        Store.init(context)
        assertTrue(Store.writeBlocked)
        assertEquals("CUE_SOURCE_BOUNDS", Store.lastError?.code)
        assertNull(Store.edit("old"))
        Store.flush()
        Store.awaitWritesForTest()
        assertArrayEquals(original, file.readBytes())
    }
}
