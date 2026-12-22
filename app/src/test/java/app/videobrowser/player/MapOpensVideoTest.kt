package app.videobrowser.player

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.map.MapBackground
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.FlightMapActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/** 🗺 What the map opens in the player, and 🔒 that nobody else gets at a hidden video the same way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MapOpensVideoTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val open = ArrayList<ActivityController<PlayerActivity>>()
    /** A stand-in for the PC: every video of it is 7340032 bytes. */
    private val pc = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    @Before fun setUp() {
        Store.resetForTest(); Prefs.init(app); Store.init(app)
        Thread {
            runCatching {
                while (true) pc.accept().use { s ->
                    s.getInputStream().bufferedReader().readLine()
                    s.getOutputStream().apply { write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/7340032\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray()); flush() }
                }
            }
        }.apply { isDaemon = true; start() }
    }
    @After fun tearDown() {
        open.forEach { runCatching { it.pause().stop().destroy() } }; open.clear()
        pc.close(); Store.resetForTest()
    }

    private fun link(day: String, size: Long = -1) = VideoRef("http://127.0.0.1:${pc.localPort}/play/$day/Holiday%20Movie.mp4", "Holiday Movie.mp4", size)
    private fun start(i: Intent): PlayerActivity = Robolectric.buildActivity(PlayerActivity::class.java, i).also { open += it }.setup().get()
    private fun until(what: String, f: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!f() && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(what, f())
    }

    private val ways = mapOf<String, Intent.() -> Unit>(
        "a moment" to { putExtra(FlightMapActivity.EXTRA_AT, 5_000L) },
        "a clip" to { putExtra(PlayerActivity.EXTRA_LOOP_START, 1_000L).putExtra(PlayerActivity.EXTRA_LOOP_END, 4_000L) },
    )

    @Test fun aHiddenPcVideoOfUnknownSizeOpensNeitherAtAMomentNorAsAClip() {
        Store.setPrivate(listOf(link("old", 7_340_032)), true)
        for ((what, put) in ways) {
            val a = start(PlayerActivity.intent(app, listOf(link("new"))).apply(put))
            assertTrue("$what: not before it's known which video it is", a.tiles.all { it.ref == null })
            until("$what: turned down") { a.isFinishing }
            assertTrue(what, a.tiles.isEmpty())
        }
    }

    @Test fun aPublicOneOpensThere() {
        for ((what, put) in ways) for (size in listOf(-1L, 7_340_032L)) {
            val a = start(PlayerActivity.intent(app, listOf(link("new", size))).apply(put))
            until("$what $size") { a.tiles.singleOrNull()?.ref != null }
            assertEquals(what, 7_340_032L, a.tiles.single().ref!!.size)
            if (what == "a clip") assertEquals(4_000L, a.tiles.single().loop!!.end)
            else assertEquals(5_000L, a.tiles.single().player.currentPosition)
            assertFalse(a.isFinishing)
        }
    }

    @Test fun whatACopyOfAMapCutShortLeftGoesAsTheAppStarts() {
        val f = File(app.filesDir, "maps/incoming.part").apply { parentFile!!.mkdirs(); writeText("half") }
        (app as VBApp).onCreate()
        MapBackground.awaitForTest()
        assertFalse(f.exists())
    }
}
