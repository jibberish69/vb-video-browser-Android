package app.videobrowser.player.offload

import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.offload.GalleryFake.Companion.there
import app.videobrowser.player.offload.GalleryFake.Companion.trashed
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.offload.OffloadPc.Companion.until
import app.videobrowser.player.offload.OffloadRig.Companion.BIG
import app.videobrowser.player.offload.OffloadRig.Companion.bytes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 🗑 The phone's own file goes only when every one of the rules P1 and P2 holds, and whatever happens meanwhile, the video isn't lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class OffloadDeleteTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var r: OffloadRig
    private lateinit var pc: OffloadPc
    private lateinit var v: VideoRef
    private lateinit var e: OffloadIndex.Entry
    private val a = bytes(BIG, 1)
    private val go = { false }

    @Before fun setUp() {
        OffloadRig.fresh(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        r = OffloadRig(tmp.newFolder()); pc = OffloadPc(r).start()
        v = GalleryFake.add(1, "Lake.mp4", a)
        Store.touch(v); Store.addClip(v, 1_000, 5_000, 1, 0, null)
        r.hub.choose(listOf(v)); assertEquals(OffloadHub.End.DONE, r.hub.copy(go))
        assertEquals(OffloadHub.End.DONE to 1, r.hub.confirm(setOf(r.entry(v)!!.id), go))
        e = r.entry(v)!!
    }
    @After fun tearDown() { pc.stop(); r.stop() }

    private fun trash() = r.hub.delete.trash(listOf(e.id)).also { why = it.left.joinToString { x -> x.second } }
    private var why = ""
    private fun saved() = File(r.c.filesDir, "videos.json").readText().replace("\\/", "/")
    private fun file(state: String, sha: String = e.sha) = JSONObject().put("fileId", e.id).put("state", state).put("sha256", sha).put("size", a.size)
    private fun say(epoch: String, seq: Long, vararg f: JSONObject) { assertEquals(204, pc.inventory(JSONObject().put("epoch", epoch).put("seq", seq).put("folder", true).put("files", JSONArray(f.toList())).put("deleted", JSONArray()).put("forgotten", JSONArray()))) }

    /** Nothing went, and the video is what it was. */
    private fun stays(why: String) {
        val res = trash()
        assertTrue(why, res.gone.isEmpty() && res.ask == null && res.left.size == 1)
        assertTrue(why, there(v)); assertEquals(why, v.uri, Store.get(v.key)!!.ref.uri); assertEquals(why, 1, Store.clips(v.key).size)
        assertTrue(why, GalleryFake.requests.isEmpty()); assertEquals(why, State.CHECKED, r.state(v))
        assertFalse(why, StoredRepo.index.holds(e.id)); assertTrue(why, e.id in pc.disk)
    }

    @Test fun itGoesToRecentlyDeletedOnceAllIsOnDisk() {
        var then = ""; var held = false; var picture = false
        GalleryFake.atGo = { then = saved(); held = StoredRepo.index.holds(e.id); picture = File(r.c.noBackupFilesDir, "offload/posters").list()!!.size == 1 }
        val res = trash()
        assertEquals(why, 1, res.gone.size)
        assertTrue(trashed(v)); assertTrue("the saved data named the PC's file before the phone's went", e.id in then && v.uri !in then); assertTrue(held && picture)
        assertEquals(State.MOVED, r.state(v))
        val s = Store.get(v.key)!!
        assertEquals(v.asStored(e.id).uri, s.ref.uri); assertEquals(1, Store.clips(v.key).size); assertFalse(Store.inBin(v.key))
        assertEquals("the PC goes on having it", "[\"${e.id}\"]", r.hub.plan(r.d).getJSONArray("expect").toString())
    }

    /* ---------- P1 ---------- */

    @Test fun aFileChangedToTheSameSizeStays() {
        GalleryFake.change(1, bytes(BIG, 7), quiet = true); stays("same size and date, another generation")
        assertEquals("changed", r.entry(v)!!.problem)
    }

    @Test fun aNewMediaIndexMeansReadingTheFileAgain() {
        // S7: the generation is the same number and says nothing any more.
        File(GalleryFake.dir, "1.mp4").writeBytes(bytes(BIG, 7)); GalleryFake.version = "v2"
        stays("another build of Android's index")
    }

    @Test fun anOldChallengeCountsForNothingWhateverTheClockSays() {
        r.skip += OffloadHub.FRESH_MS - 60_000; r.wall -= 40L * 86_400_000
        assertTrue(r.hub.fresh(e.id))
        r.skip += 61_000
        stays("an hour old, with the clock set back 40 days")
        r.hub.confirm(setOf(e.id), go)
        trash().let { assertEquals(why, 1, it.gone.size) }
    }

    @Test fun aChallengeFromBeforeARestartCountsForNothing() {
        r.restart(); stays("a new run of the app")
        assertEquals(OffloadHub.End.DONE to 1, r.hub.confirm(setOf(e.id), go)); trash().let { assertEquals(why, 1, it.gone.size) }
    }

    @Test fun everythingButOkInTheNewestListKeepsTheFile() {
        pc.lists = true
        var n = 5_000L
        for (s in listOf("unchecked", "damaged", "missing", "away", "elsewhere", "unknown", "newer")) { say("e1", ++n, file(s)); stays(s) }
        say("e1", ++n, file("ok", "0".repeat(64))); stays("another file's hash")
        say("e1", ++n); stays("not listed in the newest one, though an older one said ok")
        say("e1", ++n, file("ok"))
        say("e1", n - 3, file("damaged")); say("e0", 1, file("ok")); say("e1", n + 9, file("ok"))
        // e0 replaced e1, so what e1 says since is nothing; e0 said ok.
        assertEquals("ok", r.entry(v)!!.said); assertEquals("e0:1", r.entry(v)!!.saidIn)
        trash().let { assertEquals(why, 1, it.gone.size) }
    }

    @Test fun anotherPcPickedMeanwhileKeepsTheFile() {
        val spare = app.videobrowser.player.desk.DeskIdentity.software("VB Desk SPARE"); r.rig.conn(spare).close(); r.store = spare
        stays("its copy is on the other PC")
        r.store = null; stays("no store PC")
    }

    @Test fun aRetiredIdIsNeverProof() {
        r.hub.keepOnPhone(e.id)
        val res = trash()
        assertTrue(res.gone.isEmpty() && res.ask == null && there(v))
    }

    @Test fun aHiddenVideoStays() {
        Store.setPrivate(listOf(v), true)
        val res = trash()
        assertTrue(res.gone.isEmpty()); assertTrue(there(v)); assertTrue(Store.isPrivate(v.key)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }

    @Test fun aVideoInUseStays() {
        val screen = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).create()
        stays("a screen that may have it open"); screen.destroy()
        app.videobrowser.player.edits.Exports.takeName[v.key] = v to "x.mp4"
        try { stays("an export is to take its name") } finally { app.videobrowser.player.edits.Exports.takeName.clear() }
        trash().let { assertEquals(why, 1, it.gone.size) }
    }

    @Test fun savedDataThatCantBeWrittenKeepsTheFile() {
        val f = File(r.c.filesDir, "videos.json"); f.delete(); f.mkdirs(); File(f, "x").writeText("x")
        val tmpFile = File(r.c.filesDir, "videos.json.tmp")
        val res = trash()
        f.deleteRecursively(); tmpFile.delete()
        assertTrue(res.gone.isEmpty()); assertTrue(there(v)); assertFalse(trashed(v))
        // The record in memory may name the PC's file still; the next look puts it right.
        r.hub.delete.settle(); assertEquals(v.uri, Store.get(v.key)!!.ref.uri); assertEquals(State.CHECKED, r.state(v))
    }

    @Test fun anIndexThatCantBeWrittenKeepsTheFile() {
        val f = OffloadIndex.file(r.c); val kept = f.readBytes()
        f.delete(); f.mkdirs(); File(f, "x").writeText("x")
        val res = trash()
        f.deleteRecursively(); f.writeBytes(kept)
        assertTrue(res.gone.isEmpty()); assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }

    @Test fun aRefusedDeleteLeavesTheVideoOnThePhone() {
        GalleryFake.deaf = true
        val res = trash()
        assertEquals(1, res.left.size); assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri); assertEquals(State.CHECKED, r.state(v))
        assertTrue("written down too", v.uri in saved())
    }

    /* ---------- P2: Android's question ---------- */

    private fun asked(): OffloadDelete.Result { GalleryFake.asks = true; return trash().also { assertNotNull(why, it.ask); assertEquals(1, GalleryFake.requests.size); GalleryFake.asks = false } }

    @Test fun aNoLeavesEverythingAsItWas() {
        asked()
        assertEquals("the record is right already, should the app end here", v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
        r.hub.delete.answered(listOf(e.id))
        assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri); assertEquals(State.CHECKED, r.state(v))
    }

    @Test fun aYesCountsOnlyOnceTheFileInTheTrashIsReadAgain() {
        asked(); GalleryFake.trash(1); r.hub.delete.answered(listOf(e.id))
        assertEquals(State.MOVED, r.state(v)); assertNull(r.entry(v)!!.problem)
    }

    @Test fun anotherVideoNeedsNoWordOfTheAnswerToBeLookedAt() {
        // A night's copy meanwhile doesn't take the file for one that stays.
        asked(); r.hub.delete.settle(); r.hub.copy(go)
        assertEquals(State.LEAVING, r.state(v)); assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
    }

    @Test fun aFileChangedWhileTheQuestionWasOpenComesBack() {
        asked(); GalleryFake.change(1, bytes(BIG, 7)); GalleryFake.trash(1)
        r.hub.delete.answered(listOf(e.id))
        assertTrue("taken out of the trash by itself where Android lets it", there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
        assertEquals("bytes only this phone has", State.CHECKED, r.state(v)); r.hub.tidy(); assertEquals("changed", r.entry(v)!!.problem)
    }

    @Test fun aCopyThatWentBadWhileTheQuestionWasOpenBringsTheFileBack() {
        for (s in listOf("damaged", "missing")) {
            asked(); say("bad$s", 1, file(s)); GalleryFake.trash(1)
            r.hub.delete.answered(listOf(e.id))
            assertTrue(s, there(v)); assertEquals(s, State.CHECKED, r.state(v))
            GalleryFake.requests.clear(); say("good$s", 1, file("ok"))
        }
    }

    @Test fun whereAndroidWontGiveItBackTheOwnerIsTold() {
        asked(); say("bad", 1, file("damaged")); GalleryFake.trash(1); GalleryFake.asks = true
        r.hub.delete.answered(listOf(e.id))
        assertEquals(State.LEAVING, r.state(v)); assertEquals(OffloadDelete.RESTORE, r.entry(v)!!.problem)
        assertEquals(1, OffloadNotice.wrong(r.hub.index).size); assertNotNull(r.hub.delete.restore())
        val n = org.robolectric.Shadows.shadowOf(r.c.getSystemService(android.app.NotificationManager::class.java)).getNotification(OffloadNotice.NOTE)
        assertFalse("it names no video", "Lake" in n.extras.toString())
        GalleryFake.untrash(1); r.hub.delete.answered(listOf(e.id))
        assertEquals(State.CHECKED, r.state(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }

    @Test fun aQuestionLeftOpenForHoursWaitsForThePc() {
        asked(); r.skip += 3 * OffloadHub.FRESH_MS; GalleryFake.trash(1)
        r.hub.delete.answered(listOf(e.id))
        assertEquals("the PC has to prove it again first", State.LEAVING, r.state(v)); assertNull(r.entry(v)!!.problem); assertTrue(r.hub.due())
        r.hub.copy(go)
        assertEquals(State.MOVED, r.state(v))
    }

    @Test fun ifThePcTurnsOutNotToHaveItAfterHoursTheFileComesBack() {
        asked(); r.skip += 3 * OffloadHub.FRESH_MS; GalleryFake.trash(1); pc.disk[e.id] = bytes(BIG, 8); pc.says[e.id] = "ok"
        r.hub.delete.answered(listOf(e.id)); r.hub.copy(go)
        assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }

    @Test fun hiddenWhileTheQuestionWasOpenNothingIsLostAndNothingShown() {
        asked(); Store.setPrivate(listOf(v.asStored(e.id)), true)
        r.hub.delete.answered(listOf(e.id))
        assertTrue(there(v)); assertTrue(Store.isPrivate(v.key)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri); assertTrue(r.hub.shown().isEmpty())
    }

    @Test fun theAppEndingUnderTheQuestionLosesNothingWhateverIsAnswered() {
        asked(); var h = r.restart()
        h.delete.settle()
        assertEquals("the file is there", State.CHECKED, h.index.get(e.id)!!.state); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
        GalleryFake.trash(1); h.delete.answered(listOf(e.id))
        assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri); assertEquals(State.LEAVING, h.index.get(e.id)!!.state)
        h = r.restart(); h.copy(go)
        assertEquals(State.MOVED, h.index.get(e.id)!!.state); assertEquals(1, Store.clips(v.key).size)
    }

    @Test fun anIndexThatDoesntAnswerSaysNothing() {
        asked(); GalleryFake.down = true; r.hub.delete.answered(listOf(e.id))
        assertEquals(State.LEAVING, r.state(v)); assertTrue(StoredRepo.index.holds(e.id))
        GalleryFake.down = false; r.hub.delete.settle(); assertEquals(State.CHECKED, r.state(v))
    }

    @Test fun atMostAFewAtATime() {
        val more = (2L..8L).map { GalleryFake.add(it, "V$it.mp4", bytes(300_000, it)).also { x -> Store.touch(x) } }
        assertEquals(7, r.hub.choose(more)); r.hub.copy(go)
        val ids = more.map { r.entry(it)!!.id }; assertEquals(7, r.hub.confirm(ids.toSet(), go).second)
        GalleryFake.asks = true
        val x = r.hub.delete.trash(ids); assertEquals(x.left.map { it.second }.toString(), OffloadDelete.AT_ONCE, x.asked.size)
    }

    /* ---------- gone without VB Player, and back ---------- */

    @Test fun aFileDeletedInAnotherAppIsKeptOnThePcOnlyWhenTheOwnerSaysSo() {
        GalleryFake.trash(1); r.hub.tidy()
        assertEquals(State.CHECKED, r.state(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
        assertTrue(r.hub.delete.keepOnPc(e.id)); assertEquals(State.MOVED, r.state(v)); assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
        GalleryFake.untrash(1); assertFalse(r.hub.delete.keepOnPc(e.id))
        r.hub.tidy()
        assertEquals("taken out of Recently deleted: it plays from the phone again", v.uri, Store.get(v.key)!!.ref.uri); assertEquals(State.BACK, r.state(v))
    }

    @Test fun anotherFileAtItsPlaceIsNotTakenForIt() {
        trash(); GalleryFake.untrash(1); GalleryFake.change(1, bytes(BIG, 3)); r.hub.tidy()
        assertEquals(State.MOVED, r.state(v)); assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
    }

    /* ---------- Android 10 and earlier ---------- */

    @Test @Config(sdk = [28]) fun withoutATrashItIsDeletedOnlyWithThePcThere() {
        assertEquals("its picture can't be kept", r.hub.delete.deleteNow(e.id, go)); assertTrue(there(v))
        r.hub.delete.picture = { _, _ -> android.graphics.Bitmap.createBitmap(384, 216, android.graphics.Bitmap.Config.ARGB_8888) }
        var then = ""; GalleryFake.atGo = { then = saved() }
        val n = pc.types().count { it == "verify" }
        assertNull(r.hub.delete.deleteNow(e.id, go))
        assertEquals("a new challenge, though the last was minutes old", n + 1, pc.types().count { it == "verify" })
        assertFalse(GalleryFake.items.containsKey(1)); assertTrue(e.id in then); assertEquals(State.MOVED, r.state(v)); assertEquals(1, Store.clips(v.key).size)
    }

    @Test @Config(sdk = [28]) fun withoutATrashNothingGoesWhileThePcDoesntAnswerOrTheFileChanged() {
        pc.answers = false; var stop = false; Thread { Thread.sleep(1_500); stop = true }.start()
        assertNotNull(r.hub.delete.deleteNow(e.id) { stop }); assertTrue(there(v)); pc.answers = true
        // Same size, same date: there is no generation here, so only reading it says so.
        File(GalleryFake.dir, "1.mp4").writeBytes(bytes(BIG, 7))
        assertNotNull(r.hub.delete.deleteNow(e.id, go)); assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }

    @Test @Config(sdk = [28]) fun withoutATrashABadCopyOrAPcThatIsGoneKeepsTheFile() {
        pc.disk[e.id] = bytes(BIG, 8)
        assertNotNull(r.hub.delete.deleteNow(e.id, go)); assertTrue(there(v))
        pc.disk[e.id] = a; pc.stop(); r.skip += 31_000
        assertEquals("your PC didn't answer", r.hub.delete.deleteNow(e.id, go)); assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
    }
}
