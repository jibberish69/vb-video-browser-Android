package app.videobrowser.player.offload

import app.videobrowser.player.data.VideoRef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 📋 What is offered to the owner, and the two lists as they go over the wire (one name each, S1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OffloadPlanTest {
    private val day = 86_400_000L
    private val now = 1_800_000_000_000L
    private fun v(n: Int, mb: Long, uri: String = "content://media/external/video/media/$n") = VideoRef(uri, "V$n.mp4", mb * 1_000_000, 1, 1, 1, "Camera", now - 90 * day, n.toLong())

    @Test fun offeredAreBigOnesTheOwnerUsedAndHasLeftAlone() {
        val l = listOf(
            OffloadPlan.Video(v(1, 400), now - 40 * day, true), OffloadPlan.Video(v(2, 900), now - 31 * day, true),
            OffloadPlan.Video(v(3, 900), now - 40 * day, false), OffloadPlan.Video(v(4, 900), now - 3 * day, true), OffloadPlan.Video(v(5, 50), now - 40 * day, true),
            OffloadPlan.Video(v(6, 900, "content://com.android.externalstorage/x"), now - 40 * day, true), OffloadPlan.Video(v(7, 900, "vbstore:" + "ab".repeat(16)), now - 40 * day, true),
        )
        assertEquals(listOf("V2.mp4", "V1.mp4"), OffloadPlan.candidates(l, now).map { it.name })
    }

    private fun inv(vararg p: Pair<String, Any?>) = JSONObject().put("epoch", "e").put("seq", 3).put("folder", true).put("files", JSONArray()).put("deleted", JSONArray()).put("forgotten", JSONArray()).apply { p.forEach { (k, x) -> put(k, x) } }

    @Test fun aListIsReadStrictly() {
        val id = "ab".repeat(16)
        val f = JSONArray().put(JSONObject().put("fileId", id).put("state", "ok").put("sha256", "0".repeat(64)).put("size", 5).put("checkedAt", 9)).put(JSONObject().put("fileId", "cd".repeat(16)).put("state", "away"))
        val i = OffloadInventory.parse(inv("files" to f, "deleted" to JSONArray().put(id)))
        assertEquals("e 3 true", "${i.epoch} ${i.seq} ${i.folder}"); assertEquals("can't be read", -1L, i.freeBytes); assertEquals(listOf("ok", "away"), i.files.map { it.state }); assertNull(i.files[1].sha); assertTrue(id in i.deleted)
        assertEquals("one this version doesn't know is never taken for missing", "unknown", OffloadInventory.parse(inv("files" to JSONArray().put(JSONObject().put("fileId", id).put("state", "lost")))).files[0].state)
        for (bad in listOf(inv("epoch" to ""), inv("epoch" to null), inv("seq" to null), inv("files" to null), inv("deleted" to JSONArray().put("x")), inv("files" to JSONArray().put(JSONObject().put("id", id).put("state", "ok")))))
            assertThrows(bad.toString(), Exception::class.java) { OffloadInventory.parse(bad) }
    }

    /**
     * `fixtures/offload-inventories.txt`: one of each shape VB Desk's own `OffloadWorker` sent in its tests (991f423),
     * as it was on the wire. Every one is read whole, with nothing left as unknown that isn't.
     */
    @Test fun whatVbDeskReallySendsIsRead() {
        val lines = javaClass.getResourceAsStream("/fixtures/offload-inventories.txt")!!.bufferedReader().readLines()
        val states = HashSet<String>(); var deleted = 0; var forgotten = 0; var shut = 0
        for (l in lines) {
            val o = JSONObject(l); val i = OffloadInventory.parse(o); val a = o.getJSONArray("files")
            assertEquals(l, listOf(o.getString("epoch"), o.getLong("seq"), o.getBoolean("folder")), listOf(i.epoch, i.seq, i.folder))
            assertEquals(l, if (o.has("freeBytes")) o.getLong("freeBytes") else -1L, i.freeBytes)
            assertEquals(l, a.length(), i.files.size)
            i.files.forEachIndexed { n, f ->
                val x = a.getJSONObject(n)
                assertEquals(l, listOf(x.getString("fileId"), x.getString("state")), listOf(f.id, f.state)); states += f.state
                assertEquals(l, if (x.has("sha256")) x.getString("sha256") else null, f.sha); assertEquals(l, x.optLong("size", -1), f.size)
            }
            assertEquals(l, o.getJSONArray("deleted").length(), i.deleted.size); assertEquals(l, o.getJSONArray("forgotten").length(), i.forgotten.size)
            deleted += i.deleted.size; forgotten += i.forgotten.size; if (!i.folder) shut++
        }
        assertEquals(OffloadInventory.STATES, states); assertTrue(deleted > 0 && forgotten > 0 && shut > 0)
    }
}
