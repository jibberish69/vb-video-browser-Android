package app.videobrowser.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRecord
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

/** Integration tests exercise acceptance and real Store bytes, not only the extension codec. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class CaptionStoreIntegrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val file: File get() = File(context.filesDir, "videos.json")
    private val video = VideoRef("content://media/external/video/media/48", "Practice.mp4", 48_000, durationMs = 30_000)
    private val secret = VideoRef("content://private/49", "Private practice.mp4", 49_000, durationMs = 30_000)
    private val cue = ClipCaption("cue-one", 1_100, 2_400, "  Focus | 日本語 👁  ")

    @Before fun setup() {
        Store.resetForTest()
        Store.awaitWritesForTest()
        file.delete()
        File(context.filesDir, "videos.json.tmp").delete()
        Privacy.resetForTest()
        Store.init(context)
    }

    @After fun cleanup() {
        Store.resetForTest()
        Store.awaitWritesForTest()
        file.delete()
        File(context.filesDir, "videos.json.tmp").delete()
        Privacy.resetForTest()
    }

    private fun edit(id: String = "caption-edit", ref: VideoRef = video, captions: List<ClipCaption> = listOf(cue)) = Edit(
        id, "Practice cut", listOf(EditPart(ref, 1_000, 5_000, clipCaptions = captions)),
        layers = TimelineLayers(captions = listOf(TimedCaption(500, 1_500, "Fixed | 日本語"))),
    )

    private fun document(edit: Edit = edit()): JSONObject = JSONObject(Store.Codec.encode(
        mapOf(video.key to VideoRecord(video)), edits = listOf(edit),
    ))

    private fun part(document: JSONObject): JSONObject = document.getJSONArray("edits").getJSONObject(0)
        .getJSONArray("parts").getJSONObject(0)

    private fun extension(document: JSONObject): JSONObject = part(document).getJSONObject("clipCaptions")

    private fun firstCue(document: JSONObject): JSONObject = extension(document).getJSONArray("cues").getJSONObject(0)

    private fun flush(): ByteArray {
        Store.flush()
        Store.awaitWritesForTest()
        return file.readBytes()
    }

    private fun rejectRestore(document: JSONObject, kind: Store.ProblemKind = Store.ProblemKind.INVALID_CAPTIONS) {
        assertNull(Store.restore(document.toString()))
        assertEquals(kind, Store.lastError?.kind)
        assertEquals("caption-edit", Store.lastError?.editId)
        assertEquals(0, Store.lastError?.partIndex)
        assertFalse("A failed import must not block an already valid local document", Store.writeBlocked)
    }

    @Test fun ownedDormantAndEmptyCuesRoundTripWithoutChangingFixedArrays() {
        val dormant = ClipCaption("later", 20_000, 22_000, "Dormant beyond this trim")
        val source = edit(captions = listOf(cue, dormant))
        val doc = document(source)
        assertEquals("[[500,1500,\"Fixed | 日本語\"]]", doc.getJSONArray("edits").getJSONObject(0)
            .getJSONObject("layers").getJSONArray("captions").toString())
        assertEquals(source, Store.Codec.decodeEdits(doc.toString()).single())
        val saved = Store.saveEdit(source)
        val bytes = flush()
        Store.resetForTest()
        Store.init(context)
        assertEquals(saved, Store.edit(source.id))
        assertArrayEquals(bytes, file.readBytes())

        val empty = document(edit(captions = emptyList()))
        assertFalse(part(empty).has("clipCaptions"))
        assertTrue(Store.Codec.decodeEdits(empty.toString()).single().parts.single().clipCaptions.isEmpty())
        part(empty).put("clipCaptions", JSONObject().put("version", 1).put("timebase", "source-ms").put("cues", JSONArray()))
        assertTrue(Store.Codec.decodeEdits(empty.toString()).single().parts.single().clipCaptions.isEmpty())
    }

    @Test fun unsupportedInitialLoadKeepsAllLiveCollectionsAndOriginalBytes() {
        Store.resetForTest()
        val retained = Store.saveEdit(edit("already-live"))
        Store.setFavorite(video, true)
        Store.addMark(video, 8_000)
        val original = document().also { extension(it).put("version", 9) }.toString().toByteArray()
        file.writeBytes(original)
        Store.init(context)

        assertTrue(Store.writeBlocked)
        assertEquals(Store.ProblemKind.UNSUPPORTED_CAPTIONS, Store.lastError?.kind)
        assertEquals("caption-edit", Store.lastError?.editId)
        assertEquals(0, Store.lastError?.partIndex)
        assertEquals(retained, Store.edit(retained.id))
        assertNull(Store.edit("caption-edit"))
        assertTrue(Store.isFavorite(video.key))
        assertEquals(listOf(8_000L), Store.marks(video.key))
        val rejected = Store.trySaveEdit(edit("new-edit"))
        assertTrue(rejected is Store.SaveEditResult.Rejected)
        assertNull(Store.edit("new-edit"))
        assertThrows(Store.PersistenceException::class.java) { Store.saveEdit(edit("throwing-save")) }
        // A screen saving now is told why, and stops: no crash, nothing saved.
        assertNull(app.videobrowser.player.edits.EditSaves.save(context, edit("screen-save")))
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().startsWith("Not saved:"))
        assertNull(Store.edit("screen-save"))
        assertThrows(Store.PersistenceException::class.java) { Store.backupText(false) }
        assertThrows(Store.PersistenceException::class.java) { Store.backupText(true) }
        Store.flush()
        Store.awaitWritesForTest()
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun malformedInitialExtensionBlocksDelayedAndExplicitWrites() {
        Store.resetForTest()
        val original = document().also { part(it).put("clipCaptions", JSONObject.NULL) }.toString().toByteArray()
        file.writeBytes(original)
        Store.init(context)
        assertTrue(Store.writeBlocked)
        assertEquals(Store.ProblemKind.INVALID_CAPTIONS, Store.lastError?.kind)
        assertTrue(Store.all().isEmpty())
        assertTrue(Store.edits().isEmpty())
        // Ordinary playback/favorite callbacks can still run after a failed load. They must
        // not schedule a replacement file from the incomplete in-memory document.
        Store.setFavorite(video, true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        Store.flush()
        Store.awaitWritesForTest()
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun invalidUtf8NeverGetsReencodedAsReplacementCharacters() {
        Store.resetForTest()
        val original = byteArrayOf(0x7b, 0x22, 0xc3.toByte(), 0x28, 0x22, 0x3a, 0x31, 0x7d)
        file.writeBytes(original)
        Store.init(context)
        assertTrue(Store.writeBlocked)
        Store.flush()
        Store.awaitWritesForTest()
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun failedRestoreDoesNotMergeRecordsPrivacyEditsPlaylistsDaysOrTrash() {
        val current = Store.saveEdit(edit("current"))
        Store.setFavorite(video, true)
        Store.addMark(video, 8_000)
        Store.setPrivate(listOf(secret), true)
        val playlist = Store.newPlaylist("Keep this", listOf(video), false)
        val trashed = video.copy(uri = "content://trash/50", name = "Trash.mp4", size = 50_000)
        Store.setRemovals(trashed, listOf(2_000L..3_000L))
        Store.toBin(listOf(trashed))
        val beforeBytes = flush()
        val beforeBackup = Store.backupText(true)
        val beforeRecord = Store.get(video.key)
        val incoming = document().apply {
            getJSONObject("videos").getJSONObject(video.key).put("views", 99).put("fav", false)
            put("private", JSONArray().put(video.key))
            put("days", JSONObject().put("2026-12-03", 99_000L))
            put("playlists", JSONArray().put(JSONObject().put("id", "new-list").put("name", "Imported").put("videos", JSONArray())))
        }
        extension(incoming).put("timebase", "future-clock")
        rejectRestore(incoming, Store.ProblemKind.UNSUPPORTED_CAPTIONS)

        assertSame(beforeRecord, Store.get(video.key))
        assertEquals(current, Store.edit(current.id))
        assertEquals(playlist, Store.playlist(playlist.id))
        assertNull(Store.playlist("new-list"))
        assertFalse(Store.isPrivate(video.key))
        assertTrue(Store.isPrivate(secret.key))
        assertTrue(Store.inBin(trashed.key))
        assertEquals(beforeBackup, Store.backupText(true))
        assertArrayEquals(beforeBytes, file.readBytes())
        assertArrayEquals(beforeBytes, flush())
    }

    @Test fun allStrictExtensionFailuresAbortBeforeAnyRecordMerge() {
        Store.setFavorite(video, true)
        val before = Store.backupText(true)
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { part(it).put("clipCaptions", JSONObject.NULL) },
            { part(it).put("clipCaptions", JSONArray()) },
            { extension(it).put("version", "1") },
            { extension(it).put("version", 1.5) },
            { extension(it).put("cues", JSONObject()) },
            { firstCue(it).put("sourceStartMs", "1100") },
            { firstCue(it).put("sourceStartMs", 1100.5) },
            { firstCue(it).put("sourceEndMs", Long.MAX_VALUE) },
            { firstCue(it).put("sourceEndMs", 1_100) },
            { firstCue(it).put("text", " ") },
            { firstCue(it).put("text", "x".repeat(401)) },
            { firstCue(it).put("id", "") },
            { extension(it).getJSONArray("cues").put(JSONObject(firstCue(it).toString())) },
        )
        for ((index, mutate) in mutations.withIndex()) {
            val candidate = document().also(mutate)
            candidate.getJSONObject("videos").getJSONObject(video.key).put("views", 99)
            rejectRestore(candidate)
            assertEquals("Mutation $index must not merge records", before, Store.backupText(true))
            assertNull(Store.edit("caption-edit"))
        }
    }

    @Test fun unknownSchemaFailsEvenWhenItsPartHasNoVideoObject() {
        val candidate = document()
        part(candidate).remove("v")
        extension(candidate).put("version", 2)
        rejectRestore(candidate, Store.ProblemKind.UNSUPPORTED_CAPTIONS)
    }

    @Test fun malformedOldSectionAlsoCannotPartiallyInstallCaptionedEdits() {
        val baseline = Store.saveEdit(edit("kept"))
        val candidate = document().put("bin", JSONArray())
        assertNull(Store.restore(candidate.toString()))
        assertEquals(Store.ProblemKind.INVALID_DOCUMENT, Store.lastError?.kind)
        assertEquals(baseline, Store.edit(baseline.id))
        assertNull(Store.edit("caption-edit"))
        assertTrue(Store.all().isEmpty())
    }

    @Test fun aRejectedRestoreDoesNotClearAnInitialLoadBlock() {
        Store.resetForTest()
        val original = document().also { extension(it).put("version", 8) }.toString().toByteArray()
        file.writeBytes(original)
        Store.init(context)
        assertNull(Store.restore(document().also { firstCue(it).put("text", "") }.toString()))
        assertTrue(Store.writeBlocked)
        Store.flush()
        Store.awaitWritesForTest()
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun aCompletelyValidRestoreCanResolveInitialLoadFailure() {
        Store.resetForTest()
        file.writeText(document().also { extension(it).put("version", 9) }.toString())
        Store.init(context)
        assertTrue(Store.writeBlocked)
        val accepted = edit("recovered")
        assertNotNull(Store.restore(document(accepted).toString()))
        assertFalse(Store.writeBlocked)
        assertNull(Store.lastError)
        assertEquals(accepted, Store.edit(accepted.id))
        assertEquals(accepted, Store.Codec.decodeEdits(flush().toString(Charsets.UTF_8)).single())
    }

    @Test fun invalidEditSaveDoesNotChangeTimestampListenersOrExistingEdit() {
        val saved = Store.saveEdit(edit())
        var events = 0
        val listener = { events++; Unit }
        Store.addListener(listener)
        try {
            val changed = saved.copy(parts = listOf(saved.parts.single().copy(
                clipCaptions = listOf(cue.copy(sourceEndMs = video.durationMs + 1)),
            )))
            val result = Store.trySaveEdit(changed)
            assertTrue(result is Store.SaveEditResult.Rejected)
            assertEquals("CUE_SOURCE_BOUNDS", (result as Store.SaveEditResult.Rejected).problem.code)
            assertEquals(0, result.problem.partIndex)
            assertEquals(saved, Store.edit(saved.id))
            assertEquals(0, events)
            assertThrows(Store.PersistenceException::class.java) { Store.Codec.encode(emptyMap(), edits = listOf(changed)) }
            assertEquals(saved, Store.edit(saved.id))
        } finally { Store.removeListener(listener) }
    }

    @Test fun crossPartIdentityConflictsAreRejectedOnImportAndSave() {
        val saved = Store.saveEdit(edit("existing"))
        val candidate = edit().copy(parts = listOf(
            EditPart(video, 1_000, 3_000, clipCaptions = listOf(cue)),
            EditPart(video, 3_000, 5_000, clipCaptions = listOf(cue.copy(text = "Different payload"))),
        ))
        assertTrue(Store.trySaveEdit(candidate) is Store.SaveEditResult.Rejected)
        assertEquals("CLIP_ID_CONFLICT", Store.lastError?.code)
        assertEquals(saved, Store.edit(saved.id))
        val raw = document()
        raw.getJSONArray("edits").getJSONObject(0).getJSONArray("parts").put(JSONObject(part(raw).toString()).apply {
            getJSONObject("clipCaptions").getJSONArray("cues").getJSONObject(0).put("text", "Conflicting imported payload")
        })
        assertNull(Store.restore(raw.toString()))
        assertEquals("CLIP_ID_CONFLICT", Store.lastError?.code)
        assertEquals(1, Store.lastError?.partIndex)
        assertNull(Store.edit(candidate.id))
    }

    @Test fun distinctAuthoringLimitAllowsSplitLineageAndRejectsThe201stCue() {
        val twoHundred = List(200) { n -> ClipCaption("cue-$n", 1_000, 2_000, "Cue $n") }
        val left = EditPart(video, 1_000, 3_000, clipCaptions = twoHundred)
        val right = left.copy(start = 3_000, end = 5_000)
        val allowed = edit().copy(parts = listOf(left, right))
        val saved = Store.saveEdit(allowed)
        assertEquals(200, Store.edit(saved.id)!!.parts.flatMap { it.clipCaptions }.map { it.id }.toSet().size)
        val tooMany = allowed.copy(parts = listOf(left, right.copy(clipCaptions = listOf(ClipCaption("cue-201", 3_100, 3_500, "Extra")))))
        assertTrue(Store.trySaveEdit(tooMany) is Store.SaveEditResult.Rejected)
        assertEquals("CLIP_TOTAL_LIMIT", Store.lastError?.code)
        assertEquals(saved, Store.edit(saved.id))

        val raw = JSONObject(Store.Codec.encode(emptyMap(), edits = listOf(allowed)))
        val second = raw.getJSONArray("edits").getJSONObject(0).getJSONArray("parts").getJSONObject(1)
        second.getJSONObject("clipCaptions").put("cues", JSONArray().put(JSONObject()
            .put("id", "cue-201").put("sourceStartMs", 3_100).put("sourceEndMs", 3_500).put("text", "Extra")))
        assertNull(Store.restore(raw.toString()))
        assertEquals("CLIP_TOTAL_LIMIT", Store.lastError?.code)
        assertEquals(saved, Store.edit(saved.id))
    }

    @Test fun fixedCueOverflowIsRejectedInsteadOfSilentlyTruncatingTheBackup() {
        val raw = document()
        val cues = JSONArray()
        repeat(201) { cues.put(JSONArray().put(0).put(1_000).put("Fixed $it")) }
        raw.getJSONArray("edits").getJSONObject(0).getJSONObject("layers").put("captions", cues)
        assertNull(Store.restore(raw.toString()))
        assertEquals("FIXED_LIMIT", Store.lastError?.code)
        assertTrue(Store.edits().isEmpty())
    }

    @Test fun knownSourceBoundsAreMendedNotRefusedWhenAnImportedDocumentIsInstalled() {
        // 4.21.1: a part or caption past the length recorded for its video (a backup, or a file
        // written before lengths were checked) means that recorded length was short: the copy is
        // raised to what it reaches, and nothing else changes. Refusing it paused every save.
        val raw = document()
        firstCue(raw).put("sourceEndMs", video.durationMs + 1)
        assertNotNull(Store.restore(raw.toString()))
        assertNull(Store.lastError)
        val restored = Store.edit("caption-edit")!!.parts.single()
        assertEquals(video.durationMs + 1, restored.clipCaptions.single().sourceEndMs)
        assertEquals(video.durationMs + 1, restored.video.durationMs)
        Store.resetForTest(); Store.init(context)
        val badPart = document()
        part(badPart).put("end", video.durationMs + 5_000)
        assertNotNull(Store.restore(badPart.toString()))
        assertEquals(video.durationMs + 5_000, Store.edit("caption-edit")!!.parts.single().let { assertEquals(it.end, it.video.durationMs); it.end })
        // What is impossible whatever the length still is: a part ending before it starts.
        Store.resetForTest(); Store.init(context)
        val backwards = document()
        part(backwards).put("end", 500)
        assertNull(Store.restore(backwards.toString()))
        assertEquals(Store.ProblemKind.INVALID_EDIT, Store.lastError?.kind)
        assertTrue(Store.edits().isEmpty())
    }

    @Test fun acceptedEditDoesNotKeepTheCallersMutableCaptionLists() {
        val owned = mutableListOf(cue)
        val fixed = mutableListOf(TimedCaption(0, 1_000, "Fixed"))
        val parts = mutableListOf(EditPart(video, 1_000, 5_000, clipCaptions = owned))
        val saved = Store.saveEdit(edit().copy(parts = parts, layers = TimelineLayers(captions = fixed)))
        owned.clear()
        fixed.clear()
        parts.clear()
        assertEquals(listOf(cue), Store.edit(saved.id)!!.parts.single().clipCaptions)
        assertEquals(listOf(TimedCaption(0, 1_000, "Fixed")), Store.edit(saved.id)!!.layers.captions)
        assertEquals(saved, Store.Codec.decodeEdits(Store.backupText(false)).single())
    }

    @Test fun publicBackupsExcludePrivateAndMixedEditCaptionsAndAllBackupsRoundTripThem() {
        Store.setPrivate(listOf(secret), true)
        Store.touch(video)
        val visible = Store.saveEdit(edit("public"))
        val hidden = Store.saveEdit(edit("private", secret, listOf(cue.copy(id = "secret-cue", text = "PRIVATE-CAPTION-TOKEN"))))
        val mixed = Store.saveEdit(edit("mixed").copy(parts = visible.parts + hidden.parts))
        val publicText = Store.backupText(false)
        val privateText = Store.backupText(true)
        assertFalse(publicText.contains("PRIVATE-CAPTION-TOKEN"))
        assertFalse(publicText.contains(secret.uri))
        assertEquals(listOf(visible.id), Store.Codec.decodeEdits(publicText).map { it.id })
        assertTrue(Store.Codec.decodePrivate(publicText).isEmpty())
        assertEquals(setOf(visible.id, hidden.id, mixed.id), Store.Codec.decodeEdits(privateText).map { it.id }.toSet())

        Store.resetForTest()
        assertNotNull(Store.restore(publicText))
        assertEquals(listOf(visible.id), Store.edits().map { it.id })
        assertNull(Store.edit(hidden.id))
        Store.resetForTest()
        assertNotNull(Store.restore(privateText))
        assertTrue(Store.isPrivate(secret.key))
        assertEquals(listOf(visible.id), Store.edits().map { it.id })
        assertEquals(setOf(hidden.id, mixed.id), Store.edits(private = true).map { it.id }.toSet())
        Privacy.unlock(decoy = true)
        assertTrue(Store.edits(private = true).isEmpty())
        assertFalse(Store.backupText(false).contains("PRIVATE-CAPTION-TOKEN"))
    }

    @Test fun successfulRestoreKeepsExistingMergePolicyAndSourceAnchorsOnRelink() {
        val current = Store.saveEdit(edit("same-id"))
        val oldClip = Store.addClip(video, 1_000, 2_000, 1, 0, null)
        Store.addMark(video, 8_000)
        Store.get(video.key)!!.views = 8
        val newAddress = video.copy(uri = "content://media/external/video/media/888")
        Store.syncWithLibrary(listOf(newAddress))
        val dormant = cue.copy(id = "dormant", sourceStartMs = 20_000, sourceEndMs = 22_000)
        val imported = edit("new-id", captions = listOf(dormant))
        val record = VideoRecord(video, views = 3, clips = mutableListOf(Clip("imported", 3_000, 4_000)), marks = mutableListOf(9_000))
        val raw = Store.Codec.encode(mapOf(video.key to record), edits = listOf(current.copy(name = "Do not replace"), imported))
        val count = Store.restore(raw)!!
        assertEquals(1, count.edits)
        assertEquals(current.name, Store.edit(current.id)!!.name)
        assertEquals(8, Store.get(video.key)!!.views)
        assertEquals(setOf(oldClip.id, "imported"), Store.clips(video.key).map { it.id }.toSet())
        assertEquals(listOf(8_000L, 9_000L), Store.marks(video.key))
        assertEquals(newAddress.uri, Store.edit(imported.id)!!.parts.single().video.uri)
        assertEquals(listOf(dormant), Store.edit(imported.id)!!.parts.single().clipCaptions)
    }

    @Test fun newPersistenceRetainsRemovalAndTrashStateButBackupsKeepTheirExistingOmission() {
        Store.setRemovals(video, listOf(8_000L..9_000L))
        val trashed = video.copy(uri = "content://trash/51", name = "Trashed source.mp4", size = 51_000)
        Store.setRemovals(trashed, listOf(1_000L..2_000L))
        Store.addMark(trashed, 6_000)
        Store.toBin(listOf(trashed))
        val saved = Store.saveEdit(edit())
        val bytes = flush()
        assertEquals(listOf(1_000L..2_000L), Store.Codec.decodeBin(bytes.toString(Charsets.UTF_8))[trashed.key]!!.removals)
        assertTrue(Store.Codec.decodeBin(Store.backupText(true)).isEmpty())
        Store.resetForTest()
        Store.init(context)
        assertEquals(saved, Store.edit(saved.id))
        assertEquals(listOf(8_000L..9_000L), Store.removals(video.key))
        assertTrue(Store.inBin(trashed.key))
        Store.fromBin(listOf(trashed))
        assertEquals(listOf(1_000L..2_000L), Store.removals(trashed.key))
        assertEquals(listOf(6_000L), Store.marks(trashed.key))
    }
}
