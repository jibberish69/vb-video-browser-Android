package app.videobrowser.player.drone

import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.drone.DronePrefs.Skip
import app.videobrowser.player.suggest.Inbox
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

/** 🛩 Drone videos looked at by night: their flight read, their Main part set as chosen (docs/ROADMAP-5.md §6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FlightTaskTest {
    private val app get() = DroneRig.app
    @Before fun setUp() = DroneRig.setUp()
    @After fun tearDown() = DroneRig.tearDown()

    private fun flight(v: app.videobrowser.player.data.VideoRef) = FlightStore.flight(app, v, DroneRig.PUBLIC)

    @Test fun theFlightIsReadAndTheMainPartSet() {
        DronePrefs.setSkip(app, Skip.ALWAYS)
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        assertFalse(DroneRig.run())
        assertEquals(180, flight(v)!!.size)
        val m = MainPart.of(v.key)!!
        assertTrue("$m", m.start in 7_000..8_500 && m.end in 81_500..83_500)
        assertEquals("Main part", m.name)
        assertTrue(FlightStore.info(app, v)!!.toString(), FlightStore.info(app, v)!!.second.contains("in the air, up to 40 m"))
    }

    @Test fun nothingHappensWithDroneFeaturesOff() {
        DronePrefs.setOn(app, false)
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        assertFalse(FlightTask.due(app, 0))
        DroneRig.run()
        assertTrue(DroneRig.files(false).isEmpty())
        assertNull(FlightStore.info(app, v))
    }

    @Test fun aMainPartThereIsNeverReplacedAndOneRemovedStaysAway() {
        DronePrefs.setSkip(app, Skip.ALWAYS)
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val w = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        MainPart.set(v, 1_000, 50_000)
        DroneRig.run()
        assertEquals(1_000L..50_000L, MainPart.range(v.key))
        Store.deleteClip(v.key, MainPart.of(v.key)!!.id)
        Store.deleteClip(w.key, MainPart.of(w.key)!!.id)
        DroneRig.run()
        assertNull(MainPart.of(v.key)); assertNull("the owner took it away", MainPart.of(w.key))
    }

    @Test fun askedFirstUntilTheOwnerSaysHow() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val w = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        DroneRig.run()
        assertNull("not without asking", MainPart.of(v.key))
        val p = FlightTask.proposals(app, DroneRig.videos)
        assertEquals(setOf(v, w), p.map { it.video }.toSet())
        assertTrue(FlightTask.answer(app, p.first { it.video == v }, true))
        assertFalse(FlightTask.answer(app, p.first { it.video == w }, false))
        assertNotNull(MainPart.of(v.key)); assertNull(MainPart.of(w.key))
        assertTrue("both answered", FlightTask.proposals(app, DroneRig.videos).isEmpty())
        DronePrefs.setSkip(app, Skip.ALWAYS); DroneRig.run()
        assertNull("a no stands", MainPart.of(w.key))
    }

    @Test fun noMeansNo() {
        DronePrefs.setSkip(app, Skip.NEVER)
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        assertNull(MainPart.of(v.key))
        assertTrue(FlightTask.proposals(app, DroneRig.videos).isEmpty())
        assertNotNull("the flight is known all the same", FlightStore.info(app, v))
    }

    @Test fun theFirstFilesStartAndTheLastFilesEnd() {
        DronePrefs.setSkip(app, Skip.ALWAYS)
        val a = DroneRig.video("DJI_20261220143005_0042_D.MP4"); DroneRig.srt("DJI_20261220143005_0042_D.SRT")
        val b = DroneRig.video("DJI_20261220143135_0043_D.MP4"); DroneRig.srt("DJI_20261220143135_0043_D.SRT")
        DroneRig.run()
        assertEquals(90_000L, MainPart.of(a.key)!!.end); assertTrue(MainPart.of(a.key)!!.start > 5_000)
        assertEquals(0L, MainPart.of(b.key)!!.start); assertTrue(MainPart.of(b.key)!!.end < 85_000)
        // One of the two hidden: the other is a flight by itself, and says nothing of it.
        val c = DroneRig.video("DJI_20261220160000_0050_D.MP4"); DroneRig.srt("DJI_20261220160000_0050_D.SRT")
        val d = DroneRig.video("DJI_20261220160130_0051_D.MP4"); DroneRig.srt("DJI_20261220160130_0051_D.SRT")
        DroneRig.hide(d)
        DroneRig.run()
        assertTrue(MainPart.of(c.key)!!.end < 85_000)
    }

    @Test fun momentsAreSuggestedOnceAndOnlyFromPublicVideos() {
        fun fast(ms: Long) = DroneKit.At(47.0 + DroneKit.north(ms / 1000.0 * 14), 8.0, 12.0)
        val text = DroneKit.srt(60_000) { fast(it) }
        val v = DroneRig.video("DJI_0042.MP4", 60_000); DroneRig.srt("DJI_0042.SRT", text = text)
        val p = DroneRig.video("DJI_0050.MP4", 60_000); DroneRig.srt("DJI_0050.SRT", text = text)
        DroneRig.hide(p)
        DroneRig.run()
        val s = Inbox.all(app).single()
        assertEquals(v.key to "🛩 Fast pass", s.key to s.why)
        assertFalse(Inbox.file(app).readText().contains("0050"))
        Inbox.remove(app, s)
        DroneRig.run()
        assertTrue("turned down: not again", Inbox.all(app).isEmpty())
    }

    @Test fun suggestionsWaitForTheirSwitch() {
        app.getSharedPreferences("prefs", 0).edit().putBoolean("suggestClips", false).commit()
        DroneRig.video("DJI_0042.MP4", 60_000)
        DroneRig.srt("DJI_0042.SRT", text = DroneKit.srt(60_000) { DroneKit.At(47.0 + DroneKit.north(it / 1000.0 * 14), 8.0, 12.0) })
        DroneRig.run()
        assertTrue(Inbox.all(app).isEmpty())
        app.getSharedPreferences("prefs", 0).edit().putBoolean("suggestClips", true).commit()
        DroneRig.run()
        assertEquals(1, Inbox.all(app).size)
    }

    @Test fun aFileThatCantBeReadIsSaidAndReadAgainOnceItChanges() {
        val v = DroneRig.video("DJI_0042.MP4"); val f = DroneRig.srt("DJI_0042.SRT", text = "garbage")
        DroneRig.run()
        assertEquals("🛩 Flight" to "Couldn't read the flight data", FlightStore.info(app, v))
        assertNull(flight(v))
        f.writeText(DroneRig.whole(90))
        DroneRig.run()
        assertEquals(180, flight(v)!!.size)
        // The card is taken out: what is known stays.
        f.delete()
        DroneRig.run()
        assertEquals(180, flight(v)!!.size)
        DroneFiles.lister = { _, _ -> null }
        DroneRig.run()
        assertEquals(180, flight(v)!!.size)
    }

    @Test fun ofTwoFilesWithOneNameTheOneAsLong() {
        val v = DroneRig.video("DJI_0042.MP4")
        DroneRig.srt("DJI_0042.SRT", 40); File(DroneRig.card, "dji_0042.srt").writeText(DroneRig.whole(90))
        DroneRig.run()
        assertEquals(180, flight(v)!!.size)
        val w = DroneRig.video("DJI_0050.MP4", 300_000); DroneRig.srt("DJI_0050.SRT", 40)
        DroneRig.run()
        assertNull("another card's", flight(w))
        assertNull("and no failure", FlightStore.info(app, w))
    }

    @Test fun onlyAPlaceIsAPinAndNoMainPart() {
        DronePrefs.setSkip(app, Skip.ALWAYS)
        val v = DroneRig.video("dji_fly_20261220_143005_42_1765800000000_video.mp4", bytes = DroneKit.mp4(place = "+47.1234+008.1234/"))
        val w = DroneRig.video("beach.mp4", bytes = DroneKit.mp4(place = "+48.0+009.0/"))
        val x = DroneRig.video("renamed.mp4", bytes = DroneKit.mp4(place = "+49.0+009.0/", format = "djmd", samples = listOf(byteArrayOf(1))))
        DroneRig.run()
        assertEquals(listOf(FlightSample(0, 471_234_000, 81_234_000)), flight(v))
        assertNull(MainPart.of(v.key)); assertNull(FlightStore.info(app, v))
        assertNull("no drone's", flight(w))
        assertEquals("a drone's by its track", 490_000_000, flight(x)!!.single().lat)
        // A better source later takes over; a lesser one never does.
        val f = Flight(FlightSource.PC, DroneKit.whole(90), stamp = 5, flags = 0xFF)
        assertTrue(FlightStore.put(app, v, FlightCodec.encode(f)))
        assertEquals(180, flight(v)!!.size)
        DroneRig.run()
        assertEquals(180, flight(v)!!.size)
        assertNotNull("what the PC says was done isn't believed", MainPart.of(v.key))
    }

    @Test fun whatThePcSendsIsChecked() {
        val v = DroneRig.video("DJI_0042.MP4")
        assertFalse(FlightStore.put(app, v, ByteArray(10)))
        assertFalse(FlightStore.put(app, v, ByteArray(FlightCodec.MAX_BYTES + 1)))
        assertFalse(FlightStore.put(app, v, FlightCodec.encode(Flight(FlightSource.PC, emptyList()))))
        DronePrefs.setOn(app, false)
        assertFalse(FlightStore.put(app, v, FlightCodec.encode(Flight(FlightSource.PC, DroneKit.whole(30)))))
        assertTrue(DroneRig.files(false).isEmpty())
    }

    @Test fun stoppingAndVideosGone() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        assertTrue("more is left", DroneRig.run { true })
        assertNull(flight(v))
        DroneRig.run()
        assertEquals(1, DroneRig.files(false).size)
        val other = DroneRig.video("DJI_0050.MP4")
        DroneRig.videos = listOf(other)
        DroneRig.run()
        assertEquals(listOf(FlightStore.nameOf(other.key)), DroneRig.files(false))
    }

    /** As soon as Android says a video went, by whatever app, and also when only some videos are shared with VB Player. */
    @Test fun aDeletedVideosFlightGoes() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val w = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        val p = DroneRig.video("DJI_0060.MP4"); DroneRig.srt("DJI_0060.SRT"); DroneRig.hide(p)
        DroneRig.run()
        assertEquals(2, DroneRig.files(false).size)
        DroneRig.videos = listOf(w)
        Store.forget(listOf(v))
        app.contentResolver.notifyChange(MediaRepo.collection(), null)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(30, java.util.concurrent.TimeUnit.SECONDS); FlightTask.awaitForTest()
        assertEquals(listOf(FlightStore.nameOf(w.key)), DroneRig.files(false))
        assertEquals("a private one's isn't touched", 1, DroneRig.files(true).size)
    }

    @Test fun aVideoOnlyOnThePcKeepsItsFlight() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        Store.addMark(v, 5)
        Store.relocate(v, v.asStored("ab".repeat(16)), false); DroneRig.settle()
        DroneRig.videos = listOf(DroneRig.video("other.mp4"))
        DroneRig.run()
        assertEquals(180, FlightStore.flight(app, v.asStored("ab".repeat(16)), DroneRig.PUBLIC)!!.size)
    }

    @Test fun oneMainPartPerVideo() {
        val v = DroneRig.video("DJI_0042.MP4")
        Store.addClip(v, Clip("", 1, 500, name = "Goal"))
        MainPart.set(v, 5_000, 1_000)
        assertEquals(1_000L..5_000L, MainPart.range(v.key))
        MainPart.set(v, 2_000, 6_000)
        assertEquals(listOf("Goal", "Main part"), Store.clips(v.key).map { it.name })
        assertFalse(MainPart.setIfNone(v, 1L..9_000L))
        assertEquals(2_000L..6_000L, MainPart.range(v.key))
        assertFalse(Privacy.unlocked)
    }
}
