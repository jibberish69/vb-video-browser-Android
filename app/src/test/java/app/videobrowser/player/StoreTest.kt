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
