package app.videobrowser.player.drone

import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.Privacy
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
