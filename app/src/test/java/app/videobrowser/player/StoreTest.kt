package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreTest {
    private val ref = VideoRef(uri = "content://media/external/video/media/7", name = "Beach Day.mp4", size = 123456, durationMs = 600_000)

    @Before fun setUp() {
        Store.resetForTest()
        Store.init(ApplicationProvider.getApplicationContext())
    }

    @After fun tearDown() = Store.resetForTest()

    @Test fun noWatchHistoryWhileIncognito() {
        app.videobrowser.player.data.Prefs.init(ApplicationProvider.getApplicationContext())
        app.videobrowser.player.data.Prefs.incognito = true
        val r = VideoRef("content://y", "y.mp4", 456)
        Store.savePosition(r, 30_000, 600_000)
        Store.addView(r)
        Store.addPlayTime(r, 12_000)
        assertNull("nothing recorded", Store.get(r.key))
        // Favorites and clips are still kept.
        Store.setFavorite(r, true)
        assertTrue(Store.isFavorite(r.key))
        assertEquals(0L, Store.position(r.key))
        app.videobrowser.player.data.Prefs.incognito = false
        Store.savePosition(r, 30_000, 600_000)
        assertEquals(30_000L, Store.position(r.key))
    }

    @Test fun aVideoRemembersToLoopItsClips() {
        val r = app.videobrowser.player.data.VideoRef("content://x", "x.mp4", 123)
        Store.addClip(r, 1_000, 2_000, 1, 0, null)
        Store.addClip(r, 500, 900, 1, 0, null)
        val c3 = Store.addClip(r, 3_000, 4_000, 1, 0, null)
        Store.updateClip(r.key, c3.copy(on = false))
        assertEquals("on ones, in time order", listOf(500L, 1_000L), Store.loopableClips(r.key).map { it.start })
        assertTrue(!Store.loopsClips(r.key))
        Store.setLoopClips(r, true)
        assertTrue(Store.loopsClips(r.key))
        // Kept in the saved file.
        val back = Store.Codec.decode(Store.Codec.encode(mapOf(r.key to Store.get(r.key)!!)))
        assertTrue(back[r.key]!!.loopClips)
        Store.setLoopClips(r, false)
        assertTrue(!Store.loopsClips(r.key))
        assertTrue(!Store.Codec.decode(Store.Codec.encode(mapOf(r.key to Store.get(r.key)!!)))[r.key]!!.loopClips)
    }

    @Test fun keyFollowsNameAndSize() {
        assertEquals("beach day.mp4|123456", ref.key)
        assertEquals(ref.key, ref.copy(uri = "content://other/9").key)
    }

    @Test fun resumeNearTheEndStartsOver() {
        Store.savePosition(ref, 120_000, ref.durationMs)
        assertEquals(120_000, Store.position(ref.key))
        Store.savePosition(ref, 595_000, ref.durationMs)
        assertEquals(0, Store.position(ref.key))
    }

    @Test fun clipsAndHistory() {
        val c = Store.addClip(ref, 20_000, 10_000, repeat = 2, rating = 4, zoom = Zoom(2f, 0.25f, 0.75f))
        assertEquals(10_000, c.start) // A and B are put in order
        assertEquals(20_000, c.end)
        Store.addClip(ref, 1_000, 2_000, 1, 0, Zoom(1f, 0.5f, 0.5f)).let { assertNull(it.zoom) } // no zoom saved when not zoomed
        assertEquals(2, Store.allClips().size)
        Store.setFavorite(ref, true)
        Store.addView(ref)
        Store.clearHistory()
        val r = Store.get(ref.key)!!
        assertEquals(0, r.views)
        assertTrue(r.fav)
        assertEquals(2, r.clips.size)
        Store.deleteClip(ref.key, c.id)
        assertEquals(1, Store.clips(ref.key).size)
    }

    @Test fun movedVideoKeepsItsClips() {
        Store.addClip(ref, 1_000, 2_000, 1, 0, null)
        val moved = ref.copy(uri = "content://media/external/video/media/99", mediaId = 99, folder = "Movies")
        Store.syncWithLibrary(listOf(moved))
        val c = Store.allClips().single()
        assertEquals(moved.uri, c.video.uri)
        assertEquals("Movies", c.video.folder)
        // A link from the PC is left alone.
        val link = VideoRef("http://192.168.1.10:8787/play/t/Beach Day.mp4", "Beach Day.mp4")
        Store.addClip(link, 0, 1_000, 1, 0, null)
        Store.syncWithLibrary(listOf(VideoRef("content://x/1", "Beach Day.mp4")))
        assertTrue(Store.allClips().any { it.video.uri == link.uri })
    }

    @Test fun linksFromThePcGetTheirSizeSoSameNamesStayApart() {
        // A tiny stand-in for Video Browser: answers a one-byte range request with the total size.
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val serving = Thread {
            runCatching {
                while (true) {
                    server.accept().use { sock ->
                        val first = sock.getInputStream().bufferedReader().readLine() ?: ""
                        val total = if (first.contains("tokenA")) 111_111L else 222_222L
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/$total\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val base = "http://127.0.0.1:${server.localPort}/play"
            val a = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("$base/tokenA/Holiday.mp4", "Holiday.mp4"))
            val b = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("$base/tokenB/Holiday.mp4", "Holiday.mp4"))
            assertEquals(111_111L, a.size)
            assertEquals(222_222L, b.size)
            assertTrue(a.key != b.key)
            // A server that doesn't answer leaves the link as it was.
            val none = app.videobrowser.player.data.MediaRepo.withRemoteSize(VideoRef("http://127.0.0.1:1/play/x/Holiday.mp4", "Holiday.mp4"), 500)
            assertEquals(-1L, none.size)
        } finally {
            server.close()
            serving.interrupt()
        }
    }

    @Test fun jsonRoundTrip() {
        Store.addClip(ref, 10_000, 15_500, 3, 5, Zoom(2.5f, 0.4f, 0.6f))
        Store.savePosition(ref, 42_000, ref.durationMs)
        Store.setFavorite(ref, true)
        val text = Store.Codec.encode(Store.all().associateBy { it.ref.key })
        val back = Store.Codec.decode(text)
        val r = back[ref.key]!!
        assertEquals(ref, r.ref)
        assertEquals(42_000, r.pos)
        assertTrue(r.fav)
        val c = r.clips.single()
        assertEquals(10_000, c.start)
        assertEquals(15_500, c.end)
        assertEquals(3, c.repeat)
        assertEquals(5, c.rating)
        assertEquals(2.5f, c.zoom!!.s, 0.001f)
        assertEquals(0.4f, c.zoom!!.x, 0.001f)
    }

    @Test fun badFileIsIgnored() {
        assertTrue(runCatching { Store.Codec.decode("not json") }.isFailure)
        assertTrue(Store.Codec.decode("{}").isEmpty())
    }
}
