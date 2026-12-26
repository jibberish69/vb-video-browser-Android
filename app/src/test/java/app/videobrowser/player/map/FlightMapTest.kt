package app.videobrowser.player.map

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.drone.DroneKit
import app.videobrowser.player.drone.DronePrefs
import app.videobrowser.player.drone.DroneRig
import app.videobrowser.player.drone.FlightSample
import app.videobrowser.player.drone.FlightStore
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.FlightMapActivity
import app.videobrowser.player.ui.MapFlights
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
import java.io.File
import kotlin.math.abs

/** 🗺 The map, and 🔒 whose flights are on it (docs/ROADMAP-5.md §6.5, §6.7). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlightMapTest {
    private val app get() = DroneRig.app
    private val open = ArrayList<ActivityController<*>>()

    @Before fun setUp() { DroneRig.setUp(); MapBackground.resetForTest(app); MapFlights.phone = { DroneRig.videos } }
    @After fun tearDown() {
        open.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; open.clear()
        MapFlights.resetForTest(); MapBackground.resetForTest(app)
        DroneRig.tearDown()
    }

    /** A video flown at [lat], [lon] and 400 m on to the north. */
    private fun flown(name: String, lat: Double, lon: Double): VideoRef {
        val v = DroneRig.video("$name.MP4")
        DroneRig.srt("$name.SRT", text = DroneKit.srt(90_000) { ms -> DroneKit.At(lat + DroneKit.north(ms / 1000.0 * 5), lon, 30.0) })
        return v
    }
    private fun idle() = repeat(40) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20)); Thread.sleep(5) }
    private fun start(private: Boolean = false, i: android.content.Intent = FlightMapActivity.intent(app, private)): ActivityController<FlightMapActivity> =
        Robolectric.buildActivity(FlightMapActivity::class.java, i).also { open += it; it.setup(); idle() }

    /** All there is to read on the screen, and where the map is. */
    private fun shown(a: FlightMapActivity): List<Any?> {
        fun texts(v: View): List<String> = if (v.visibility != View.VISIBLE) emptyList() else
            listOfNotNull(v.contentDescription?.toString(), (v as? TextView)?.text?.toString()) + ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())
        return texts(a.window.decorView) + listOf(a.map.midX, a.map.midY, a.map.zoom, a.map.flights.size)
    }
    private fun text(a: FlightMapActivity, tag: String) = (a.window.decorView.findNamed(tag) as? TextView)?.text?.toString()

    @Test fun thePublicMapIsTheSameWithAndWithoutPrivateFlights() {
        flown("DJI_0042", 47.0, 8.0)
        DroneRig.run()
        val before = shown(start().get())
        assertTrue("$before", before.any { "47.00" in "$it" && "8.00000° E" in "$it" })
        val p = flown("DJI_0050", -33.0, 151.0)
        DroneRig.hide(p); DroneRig.run()
        assertEquals("(it is known)", 180, FlightStore.flight(app, p, DroneRig.PRIVATE)!!.size)
        assertEquals(before, shown(start().get()))
        // Also with the private area open.
        DroneRig.unlock(); assertEquals(before, shown(start().get()))
    }

    @Test fun thePrivateMapHasPrivateFlightsOnly() {
        flown("DJI_0042", 47.0, 8.0); val p = flown("DJI_0050", -33.0, 151.0)
        DroneRig.hide(p); DroneRig.run(); DroneRig.unlock()
        val a = start(private = true).get()
        assertEquals(listOf(p), a.map.flights.map { it.video })
        assertTrue(text(a, "map:place")!!.contains("S, 151.0"))
        assertTrue("no picture of it anywhere", a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
    }

    @Test fun lockedThePrivateMapDoesNotOpen() {
        val p = flown("DJI_0050", -33.0, 151.0); DroneRig.hide(p); DroneRig.run()
        val c = start(private = true)
        assertTrue(c.get().isFinishing); assertTrue(c.get().map.flights.isEmpty())
    }

    @Test fun withTheDecoyPinItIsAnEmptyRealOne() {
        flown("DJI_0042", 47.0, 8.0); DroneRig.run(); DroneRig.unlock()
        val realEmpty = shown(start(private = true).get())
        Privacy.lock(LockCause.MANUAL)
        val p = flown("DJI_0050", -33.0, 151.0); DroneRig.hide(p); DroneRig.run()
        DroneRig.unlock(decoy = true)
        assertEquals(realEmpty, shown(start(private = true).get()))
        assertNull(FlightMapActivity.forVideo(app, p))
        Privacy.lock(LockCause.MANUAL); assertNull(FlightMapActivity.forVideo(app, p))
        DroneRig.unlock(); assertTrue(FlightMapActivity.forVideo(app, p)!!.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
    }

    /** Left open under the real PIN, locked, and the area opened again with the decoy one: nothing of it is there. */
    @Test fun lockingTakesItAwayAtOnce() {
        val p = flown("DJI_0050", -33.0, 151.0); DroneRig.hide(p); DroneRig.run(); DroneRig.unlock()
        val a = start(private = true).get()
        assertEquals(1, a.map.flights.size)
        Privacy.lock(LockCause.AUTO)
        assertTrue(a.map.flights.isEmpty() && a.isFinishing)
        assertFalse(text(a, "map:place")!!.contains("151"))
        DroneRig.unlock(decoy = true); idle()
        assertTrue(a.map.flights.isEmpty())
    }

    /** ⚙ Allow screenshots in the private area: still no place in the recent apps. */
    @Test @Config(shadows = [Recents::class]) fun recentsNeverShowsAPrivatePlace() {
        Recents.enabled = null
        Prefs.privateScreenshots = true
        try {
            DroneRig.unlock()
            val a = start(private = true).get()
            assertEquals("screenshots as the owner chose", 0, a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals(false, Recents.enabled)
        } finally { Prefs.privateScreenshots = false }
    }
    @Implements(Activity::class)
    class Recents : ShadowActivity() {
        @Implementation(minSdk = 33) fun setRecentsScreenshotEnabled(on: Boolean) { enabled = on }
        companion object { var enabled: Boolean? = null }
    }

    @Test @Config(sdk = [30]) fun recentsNeverShowsAPrivatePlaceOnOlderAndroid() {
        Prefs.privateScreenshots = true
        try {
            DroneRig.unlock()
            assertTrue(start(private = true).get().window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        } finally { Prefs.privateScreenshots = false }
    }

    @Test fun hiddenWhileItShows() {
        val v = flown("DJI_0042", 47.0, 8.0); val p = flown("DJI_0050", -33.0, 151.0)
        DroneRig.run()
        val a = start().get()
        assertEquals(2, a.map.flights.size)
        a.map.goTo(a.map.flights.first { it.video == p })
        assertTrue(text(a, "map:place")!!.contains("151.0"))
        Store.setPrivate(listOf(p), true); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("at once", listOf(v), a.map.flights.map { it.video })
        assertFalse("and the map isn't left where it was", text(a, "map:place")!!.contains("151"))
    }

    /** 🔒 Nobody tells a map that isn't showing: it looks for itself, before it is drawn again. */
    @Test fun hiddenWhileItIsAway() {
        val v = flown("DJI_0042", 47.0, 8.0); val p = flown("DJI_0050", -33.0, 151.0)
        DroneRig.run()
        val c = start(); val a = c.get()
        a.map.goTo(a.map.flights.first { it.video == p })
        a.map.onTap(a.map.flights.sortedBy { it.video != p }.map { FlightMapView.Hit(it, null, 5) })
        assertTrue(shown(a).any { "DJI_0050" in "$it" })
        c.pause().stop()
        Store.setPrivate(listOf(p), true); shadowOf(Looper.getMainLooper()).idle()
        c.restart().start().resume()
        assertEquals("at once", listOf(v), a.map.flights.map { it.video })
        for (later in listOf(false, true)) {
            if (later) idle()
            assertTrue("${shown(a)}", shown(a).none { "DJI_0050" in "$it" || "151" in "$it" })
        }
    }

    /** Tapped before the map has heard: nothing opens, and its name goes. */
    @Test fun aTapOnOneHiddenMeanwhileTakesItAway() {
        flown("DJI_0042", 47.0, 8.0); val p = flown("DJI_0050", -33.0, 151.0)
        DroneRig.run()
        val a = start().get()
        a.map.onTap(a.map.flights.sortedBy { it.video != p }.map { FlightMapView.Hit(it, null, 5) })
        val row = a.window.decorView.findNamed("map:hit0")!!
        Thread { Store.setPrivate(listOf(p), true) }.apply { start(); join() }
        row.performClick()
        assertNull(shadowOf(a).nextStartedActivity)
        assertTrue("${shown(a)}", shown(a).none { "DJI_0050" in "$it" })
    }

    /** ℹ️ Android keeps the intent that opens a map: no name, no address in it. */
    @Test fun theIntentForAVideoDoesNotSayWhich() {
        val p = flown("DJI_0050", -33.0, 151.0); DroneRig.hide(flown("DJI_0051", -34.0, 152.0)); DroneRig.hide(p); DroneRig.run(); DroneRig.unlock()
        val i = FlightMapActivity.forVideo(app, p)!!
        val said = i.extras!!.let { b -> b.keySet().map { "${b.get(it)}" } } + "${i.data}"
        assertTrue("$said", said.none { "DJI" in it || "content" in it || p.key in it })
        assertTrue("shown first", text(start(i = i).get(), "map:place")!!.contains("151."))
        // Locked, it stands for nothing.
        val late = FlightMapActivity.forVideo(app, p)!!
        Privacy.lock(LockCause.MANUAL); DroneRig.unlock()
        assertEquals(shown(start(private = true).get()), shown(start(i = late).get()))
    }

    /** 🖼 */
    @Test fun aCopyThatEndsWhileTheMapIsAwayIsSeenOnReturn() {
        val go = java.util.concurrent.CountDownLatch(1)
        val bytes = MbtilesTest.make(File(app.cacheDir, "c.mbtiles")).readBytes()
        val u = android.net.Uri.parse("content://files/slow")
        shadowOf(app.contentResolver).registerInputStream(u, object : java.io.FilterInputStream(java.io.ByteArrayInputStream(bytes)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int { go.await(); return super.read(b, off, len) }
        })
        val c = start(i = FlightMapActivity.backgroundIntent(app)); val a = c.get()
        try {
            MapBackground.pick(app, u); idle()
            assertNotNull(a.window.decorView.findNamed("map:stop"))
            c.pause().stop()
        } finally { go.countDown() }
        MapBackground.awaitForTest(); idle()
        c.restart().start().resume(); idle()
        assertNull(a.window.decorView.findNamed("map:stop")); assertNotNull(a.window.decorView.findNamed("map:now"))
        assertNotNull("and it is behind the flights", a.map.tiles)
    }

    @Test fun onlyFilesOnThePhoneAreOffered() {
        val a = start(i = FlightMapActivity.backgroundIntent(app)).get()
        a.window.decorView.findNamed("map:pick")!!.performClick()
        assertTrue(shadowOf(a).nextStartedActivityForResult.intent.getBooleanExtra(android.content.Intent.EXTRA_LOCAL_ONLY, false))
    }

    /** Filmed from one place: every clip begins there, and the whole video is there as well. */
    @Test fun allThatIsAtOnePlaceCanBeReached() {
        val v = DroneRig.video("DJI_0042.MP4")
        DroneRig.srt("DJI_0042.SRT", text = DroneKit.srt(90_000) { DroneKit.At(47.0, 8.0, 30.0) })
        repeat(45) { Store.addClip(v, 1_000L * it, 1_000L * it + 900, 1, 0, null) }
        DroneRig.run()
        val a = start().get(); val m = a.map
        val hits = at(m, m.flights.single().line.x[0], m.flights.single().line.y[0]).let { (x, y) -> m.under(x, y) }
        assertEquals(45, hits.count { it.clip != null }); assertEquals(1, hits.count { it.clip == null })
        m.onTap(hits)
        repeat(10) { a.window.decorView.findNamed("map:more")?.performClick() }
        val opened = hits.indices.map { n -> a.window.decorView.findNamed("map:hit$n")!!.performClick(); shadowOf(a).nextStartedActivity }
        assertEquals(45, opened.map { it.getLongExtra(PlayerActivity.EXTRA_LOOP_START, -1) }.filter { it >= 0 }.distinct().size)
        assertEquals(1, opened.count { it.hasExtra(FlightMapActivity.EXTRA_AT) })
        // One clip alone, on a flight that is no wider than its pin: asked, or the video couldn't be opened.
        Store.clips(v.key).drop(1).forEach { Store.deleteClip(v.key, it.id) }
        val one = start().get().map
        assertEquals(2, at(one, one.midX, one.midY).let { (x, y) -> one.under(x, y) }.size)
    }

    @Test fun turnedOffNothingIsRead() {
        flown("DJI_0042", 47.0, 8.0); DroneRig.run()
        DronePrefs.setOn(app, false)
        var asked = false
        MapFlights.phone = { asked = true; DroneRig.videos }
        val a = start().get()
        assertFalse(asked); assertTrue(a.map.flights.isEmpty())
        assertNotNull(a.window.decorView.findNamed("map:turnOn"))
        (a.window.decorView.findNamed("map:off") as TextView).let { assertTrue("all of it can be read", it.layout.height <= it.height) }
        assertNull(FlightMapActivity.forVideo(app, DroneRig.videos[0]))
        DroneRig.unlock(); assertNull("the private one has no way to change it", start(private = true).get().window.decorView.findNamed("map:turnOn"))
    }

    @Test fun aFolderLeftOutOfTheLibraryIsNotOnTheMap() {
        flown("DJI_0042", 47.0, 8.0); DroneRig.run()
        Prefs.hiddenFolders = setOf("DJI")
        try { assertTrue(start().get().map.flights.isEmpty()) } finally { Prefs.hiddenFolders = emptySet() }
    }

    /* ---------- taps ---------- */

    private fun at(f: FlightMapView, x: Double, y: Double) = f.run {
        val w = 256.0 * resources.displayMetrics.density * Math.pow(2.0, zoom)
        (((MercatorMath.near(x, midX) - midX) * w + width / 2.0).toFloat()) to (((y - midY) * w + height / 2.0).toFloat())
    }

    @Test fun aPinPlaysItsClipAndALineOpensTheVideoThere() {
        val v = flown("DJI_0042", 47.0, 8.0)
        val clip = Store.addClip(v, 30_000, 36_000, 1, 0, null)
        DroneRig.run()
        val a = start().get(); val m = a.map; val f = m.flights.single()
        val pin = f.pins.single()
        assertEquals("150 m on", 47.0 + DroneKit.north(150.0), MercatorMath.lat(pin.y), 1e-5)
        val hit = at(m, pin.x, pin.y).let { (x, y) -> m.under(x, y) }
        assertEquals(clip.id, hit.single().clip!!.id)
        m.onTap(hit)
        shadowOf(a).nextStartedActivity.let { i ->
            assertEquals(30_000L, i.getLongExtra(PlayerActivity.EXTRA_LOOP_START, -1)); assertFalse(i.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
        }
        val there = f.line.at(70_000).let { (x, y) -> at(m, x, y) }.let { (x, y) -> m.under(x + 10, y) }
        assertNull(there.single().clip); assertEquals(70_000.0, there.single().atMs.toDouble(), 1_000.0)
        m.onTap(there)
        assertEquals(70_000.0, shadowOf(a).nextStartedActivity.getLongExtra(FlightMapActivity.EXTRA_AT, -1).toDouble(), 1_000.0)
        assertTrue(m.under(3f, 3f).isEmpty())
        // Two in one place: asked which.
        val two = m.under(at(m, pin.x, pin.y).first, at(m, pin.x, pin.y).second) + FlightMapView.Hit(f, null, 5)
        m.onTap(two)
        assertNull(shadowOf(a).nextStartedActivity); assertNotNull(a.window.decorView.findNamed("map:hit1"))
        // Hidden since: nothing opens.
        Store.setPrivate(listOf(v), true); m.onTap(there); assertNull(shadowOf(a).nextStartedActivity)
        assertEquals(v, ClipRef(v, clip).video)
    }

    /* ---------- the view ---------- */

    private fun flight(n: Int, samples: List<FlightSample>) = MapFlight(VideoRef("content://v/$n", "v$n.mp4", 1000L + n, 60_000), FlightLine.of(samples)!!, emptyList())
    private fun view(list: List<MapFlight>) = FlightMapView(app).apply { layout(0, 0, 800, 1200); show(list, anew = true) }
    private fun draw(v: FlightMapView): Bitmap = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
    private fun s(t: Long, lat: Double, lon: Double) = FlightSample(t, (lat * 1e7).toInt(), (lon * 1e7).toInt())

    @Test fun oddPlacesAreDrawn() {
        val lines = mapOf(
            "one place" to listOf(s(0, 47.0, 8.0)),
            "the 180th meridian" to List(100) { s(it * 500L, -17.0, (179.995 + it * 1e-4).let { l -> if (l > 180) l - 360 else l }) },
            "a pole" to List(100) { s(it * 500L, 89.9 + it * 1e-3, 40.0 + it) },
            "round the pole" to List(100) { s(it * 500L, 89.95, -180 + it * 3.6) },
            "a jump of the GPS" to listOf(s(0, 47.0, 8.0), s(500, -47.0, -170.0), s(1000, 47.0, 8.001)),
        )
        for ((what, l) in lines) {
            val v = view(listOf(flight(1, l)))
            for (z in 0..25) { // From where it opens to as near as it goes, and out again.
                assertTrue("$what at ${v.zoom}", v.midX.isFinite() && v.midY.isFinite() && v.zoom.isFinite())
                val b = draw(v)
                if (z == 0) assertTrue("$what is seen", (0 until b.width step 2).any { x -> (0 until b.height step 2).any { y -> b.getPixel(x, y).let { c -> Color.blue(c) > 240 && Color.red(c) < 100 } } })
                v.zoomBy(if (z < 22) 1.0 else -9.0)
            }
        }
        val across = view(listOf(flight(1, lines["the 180th meridian"]!!)))
        assertTrue("near by: ${across.zoom}", across.zoom > 13); assertEquals(180.0, abs(MercatorMath.lon(across.midX)), 0.01)
        draw(view(emptyList()))
    }

    @Test fun thousandsOfPointsDrawInAMoment() {
        val r = java.util.Random(3)
        // 300 flights of 40 minutes: over a million points.
        val list = List(300) { n ->
            var la = 47.0 + r.nextDouble() * 0.05; var lo = 8.0 + r.nextDouble() * 0.05
            flight(n, List(4_800) { la += r.nextGaussian() * 3e-5; lo += r.nextGaussian() * 3e-5; s(it * 500L, la, lo) })
        }
        val v = view(list)
        repeat(12) {
            val at = System.nanoTime(); val n = v.linesForTest(); val ms = (System.nanoTime() - at) / 1e6
            assertTrue("$n lines at ${v.zoom}", n <= 60_000)
            if (it > 3) assertTrue("$ms ms", ms < 400) // (Well under 20 on its own; other builds run here.)
            v.zoomBy(if (it % 2 == 0) 1.0 else -0.3)
        }
        val at = System.nanoTime(); v.under(400f, 600f); assertTrue((System.nanoTime() - at) / 1e6 < 800)
    }

    @Test fun theOwnersMapIsBehindTheFlights() {
        MbtilesTest.make(File(app.filesDir, "maps/background.mbtiles").apply { parentFile!!.mkdirs() }, meta = mapOf("attribution" to "Made by me", "minzoom" to "1", "maxzoom" to "1"))
        val v = flown("DJI_0042", 47.0, -100.0); DroneRig.run()
        val a = start().get(); idle()
        assertEquals("Made by me", text(a, "map:credit"))
        val b = draw(a.map).also { idle() }.let { draw(a.map) }
        assertEquals("the north-west square, wide enlarged", Color.RED, b.getPixel(200, b.height / 2 + 77))
        assertEquals(v, a.map.flights.single().video)
        // Taken away, and a damaged one: the plain grid again.
        MapBackground.remove(app); MapBackground.awaitForTest(); idle()
        assertNull(a.map.tiles)
        MapBackground.file(app).writeBytes("SQLite format 3\u0000".toByteArray() + ByteArray(5000) { 9 })
        val c = start().get(); idle()
        assertNull(c.map.tiles); assertNotNull(c.window.decorView.findNamed("map:unreadable")); draw(c.map)
    }

    /** The map and all it is made of have no way to the internet. */
    @Test fun nothingHereCanAskTheInternet() {
        val src = File("src/main/java/app/videobrowser/player").takeIf { it.isDirectory } ?: File("app/src/main/java/app/videobrowser/player")
        val files = File(src, "map").listFiles()!!.toList() + File(src, "ui/FlightMapActivity.kt")
        assertEquals(5, files.size)
        for (f in files) f.readText().let { t ->
            for (w in listOf("java.net", "http://", "https://", "openConnection", "WebView", "okhttp", "Log.", "CrashLog", "println", "Notification")) assertFalse("$w in ${f.name}", w in t)
        }
    }
}
