package app.videobrowser.player.drone

import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** 🔒 Where the owner flew: on its own side of the private area, and never off the phone (docs/ROADMAP-5.md §6.7). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FlightPrivacyTest {
    private val app get() = DroneRig.app
    @Before fun setUp() = DroneRig.setUp()
    @After fun tearDown() = DroneRig.tearDown()

    @Test fun eachSideSeesItsOwnAndTheDecoyNone() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val p = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        DroneRig.hide(p)
        DroneRig.run()
        val all = listOf(v, p)
        assertEquals(listOf(v), FlightStore.flights(app, all, DroneRig.PUBLIC).map { it.video })
        assertEquals(listOf(p), FlightStore.flights(app, all, DroneRig.PRIVATE).map { it.video })
        assertTrue(FlightStore.flights(app, all, DroneRig.DECOY).isEmpty())
        assertNull(FlightStore.flight(app, p, DroneRig.PUBLIC))
        assertNull("locked", FlightStore.info(app, p))
        DroneRig.unlock(decoy = true); assertNull(FlightStore.info(app, p))
        Privacy.lock(); DroneRig.unlock(); assertNotNull(FlightStore.info(app, p))
    }

    @Test fun theFlightMovesWithTheVideoBothWays() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        assertEquals(listOf(FlightStore.nameOf(v.key)), DroneRig.files(false))
        DroneRig.hide(v)
        assertTrue("nothing public names it", DroneRig.files(false).isEmpty())
        assertEquals(1, DroneRig.files(true).size)
        assertFalse(DroneRig.files(true).single() == FlightStore.nameOf(v.key))
        assertEquals(180, FlightStore.flight(app, v, DroneRig.PRIVATE)!!.size)
        DroneRig.show(v)
        assertTrue(DroneRig.files(true).isEmpty())
        assertEquals(180, FlightStore.flight(app, v, DroneRig.PUBLIC)!!.size)
        DroneRig.hide(v)
        Store.forget(listOf(v)); DroneRig.settle()
        assertTrue("deleted", DroneRig.files(true).isEmpty() && DroneRig.files(false).isEmpty())
    }

    @Test fun hiddenWhileItIsRead() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        // Hidden after the task has made its list, with its privacy shift long over before anything is written.
        val lister = DroneFiles.lister
        DroneFiles.lister = { c, u -> lister(c, u).also { DroneRig.hide(v) } }
        DroneRig.run()
        assertTrue(DroneRig.files(false).isEmpty())
        assertEquals(1, DroneRig.files(true).size)
    }

    /** Hidden and given a new name while a look is under way: under what it's called now, or nowhere. */
    @Test fun hiddenAndRenamedWhileItIsRead() {
        DronePrefs.setSkip(app, DronePrefs.Skip.ALWAYS)
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val to = v.copy(name = "Lake.mp4")
        val lister = DroneFiles.lister
        DroneFiles.lister = { c, u -> lister(c, u).also { if (Store.get(to.key) == null) { DroneRig.hide(v); Store.relocate(v, to, true); DroneRig.settle() } } }
        DroneRig.run()
        assertTrue("nothing public", DroneRig.files(false).isEmpty())
        assertNull("no record of it by its old name", Store.get(v.key))
        assertEquals("under its name now", 180, FlightStore.flight(app, to, DroneRig.PRIVATE)?.size)
        assertEquals(1, DroneRig.files(true).size)
    }

    /** The same at the last moment: after it was looked up where the file goes, before it gets its name. */
    @Test fun hiddenAndRenamedWhileItIsWritten() {
        val v = DroneRig.video("DJI_0042.MP4"); val to = v.copy(name = "Lake.mp4")
        val bytes = FlightCodec.encode(Flight(FlightSource.SRT, DroneKit.whole(90)))
        var n = 0
        assertTrue(FlightStore.files.edit(app, v) { if (n++ == 0) { Store.setPrivate(listOf(v), true); Store.relocate(v, to, true) }; bytes })
        assertTrue("${DroneRig.files(false)}", DroneRig.files(false).isEmpty())
        assertEquals(180, FlightStore.flight(app, to, DroneRig.PRIVATE)?.size)
        DroneRig.settle()
        assertEquals(180, FlightStore.flight(app, to, DroneRig.PRIVATE)?.size)
        assertEquals(1, DroneRig.files(true).size)
    }

    @Test fun deletedFromThePrivateAreaWhileItIsRead() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.hide(v)
        val lister = DroneFiles.lister
        DroneFiles.lister = { c, u -> lister(c, u).also { Store.forget(listOf(v)); DroneRig.settle() } }
        DroneRig.run()
        assertTrue("${DroneRig.files(false)}", DroneRig.files(false).isEmpty() && DroneRig.files(true).isEmpty())
    }

    /** Renamed, and deleted before anybody hears of the new name: nothing of it is filed as a public video's. */
    @Test fun aHiddenVideoRenamedAndDeletedLeavesNothing() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.hide(v); DroneRig.run()
        val to = v.copy(name = "Lake.mp4")
        val stored = FlightStore.files.read(app, v.key, true)!!
        // The privacy thread is busy with something else meanwhile.
        val go = java.util.concurrent.CountDownLatch(1)
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "slow"
            override fun becamePrivate(context: android.content.Context, keys: Set<String>) { go.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        })
        Store.relocate(v, to, true); Store.forget(listOf(to))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("${DroneRig.files(false)}", DroneRig.files(false).isEmpty())
        go.countDown()
        DroneRig.settle()
        assertTrue(stored.isNotEmpty() && DroneRig.files(false).isEmpty() && DroneRig.files(true).isEmpty())
        assertTrue("nor what it was called", FlightStore.sha(to.key) !in File(app.filesDir, "drone-names").walk().joinToString { it.name })
    }

    /** The privacy thread hears of a rename before the main one does: the flight still goes along, whichever is first. */
    @Test fun aHiddenVideosFlightSurvivesARename() {
        for (workerFirst in listOf(true, false)) {
            val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
            DroneRig.hide(v); DroneRig.run()
            val to = v.copy(name = "Lake$workerFirst.mp4")
            Store.relocate(v, to, true)
            if (workerFirst) PrivacyShift.awaitIdle()
            DroneRig.settle()
            assertEquals("$workerFirst", 180, FlightStore.flight(app, to, DroneRig.PRIVATE)?.size)
            assertTrue(DroneRig.files(false).isEmpty())
            // Out of the private area under another name still.
            val out = v.copy(name = "Out$workerFirst.mp4")
            Store.relocate(to, out, false)
            if (workerFirst) PrivacyShift.awaitIdle()
            DroneRig.settle()
            assertEquals("$workerFirst", 180, FlightStore.flight(app, out, DroneRig.PUBLIC)?.size)
            assertTrue(DroneRig.files(true).isEmpty())
            FlightStore.forget(app, setOf(out.key))
        }
    }

    /** An extra copy deleted onto the one kept: the better flight stays, with what was done with it. */
    @Test fun aMergeKeepsTheBetterFlight() {
        val kept = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val copy = DroneRig.video("dji_fly_20261220_143005_42_1765800000000_video.mp4")
        DroneRig.run()
        FlightStore.mark(app, kept, Flight.MAIN_DONE)
        assertEquals("(looked at, nothing there)", FlightSource.NONE, FlightStore.header(app, copy.key, false)?.source)
        Store.relocate(copy, kept, false); DroneRig.settle()
        assertEquals(180, FlightStore.flight(app, kept, DroneRig.PUBLIC)?.size)
        assertTrue(FlightStore.header(app, kept.key, false)!!.has(Flight.MAIN_DONE))
        // The other way round too: what the copy knew comes along.
        val poor = DroneRig.video("dji_fly_20261220_150005_44_1765800000000_video.mp4")
        DroneRig.run()
        FlightStore.mark(app, poor, Flight.SUGGESTED)
        Store.relocate(kept, poor, false); DroneRig.settle()
        assertEquals(180, FlightStore.flight(app, poor, DroneRig.PUBLIC)?.size)
        val h = FlightStore.header(app, poor.key, false)!!
        assertTrue(h.has(Flight.MAIN_DONE) && h.has(Flight.SUGGESTED))
    }

    @Test fun aRenamedVideoKeepsItsFlight() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        val to = v.copy(name = "Lake.mp4")
        Store.addMark(v, 5); Store.relocate(v, to, false); DroneRig.settle()
        assertEquals(listOf(FlightStore.nameOf(to.key)), DroneRig.files(false))
        assertEquals(180, FlightStore.flight(app, to, DroneRig.PUBLIC)!!.size)
    }

    @Test fun whatSettingsShowsIsTheSameWithAndWithoutPrivateVideos() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        val before = FlightTask.proposals(app, DroneRig.videos)
        assertEquals(listOf(v), before.map { it.video })
        val p = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        DroneRig.hide(p); DroneRig.run()
        assertEquals(before, FlightTask.proposals(app, DroneRig.videos))
        // Hidden after it was proposed: a yes no longer touches it.
        DroneRig.hide(v)
        assertFalse(FlightTask.answer(app, before.single(), true))
        assertNull(MainPart.of(v.key))
    }

    @Test fun noPlaceLeavesThePhone() {
        val v = DroneRig.video("DJI_0042.MP4")
        DroneRig.srt("DJI_0042.SRT", text = DroneKit.srt(90_000) { ms -> DroneKit.At(47.123456, 8.765432, minOf(40.0, ms / 500.0)) })
        DronePrefs.setSkip(app, DronePrefs.Skip.ALWAYS)
        DroneRig.run()
        assertEquals("(it was read)", 471_234_560, FlightStore.flight(app, v, DroneRig.PUBLIC)!!.first().lat)
        assertNotNull(MainPart.of(v.key))
        val out = listOf(DeskSnapshot.encode(DeskSnapshot.collect(listOf(v)) { false }, ByteArray(32)).body.decodeToString(), Store.backupText(withPrivate = true),
            File(app.applicationInfo.dataDir, "shared_prefs").walk().filter { it.isFile }.joinToString { it.readText() })
        assertTrue("the video itself is listed", "DJI_0042" in out[0])
        for (t in out) for (s in listOf("47.123", "471234", "8.7654", "876543", "latitude", "\"lat\"")) assertFalse("$s in $t", s in t)
    }

    @Test fun turnedOffNothingIsKept() {
        DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val p = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT"); DroneRig.hide(p)
        DroneRig.run()
        FlightStore.clear(app)
        assertFalse(File(app.filesDir, "flight").exists())
    }
}
