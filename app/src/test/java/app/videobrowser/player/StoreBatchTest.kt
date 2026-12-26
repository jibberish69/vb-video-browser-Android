package app.videobrowser.player

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🧺 [Store.batch] (docs/ROADMAP-5.md §1.2 step 7): the monitor held across the whole batch, the
 * listeners told once at its end on the main thread, and [Store.addClip] taking a whole clip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreBatchTest {
    private val ref = VideoRef("content://media/external/video/media/7", "Beach Day.mp4", 123456, 600_000)
    private val calls = CopyOnWriteArrayList<Thread>()
    private val listener: () -> Unit = { calls += Thread.currentThread() }

    @Before fun setUp() {
        Store.resetForTest()
        Store.init(ApplicationProvider.getApplicationContext())
        Store.addListener(listener)
    }

    @After fun tearDown() { Store.removeListener(listener); Store.resetForTest() }

    @Test fun listenersHearOfABatchOnceAtItsEnd() {
        var duringBatch = -1
        Store.batch {
            Store.addClip(ref, 0, 1000, 1, 0, null)
            Store.addMark(ref, 5000)
            Store.setFavorite(ref, true)
            Store.setTags(ref, listOf("sea"))
            duringBatch = calls.size
        }
        assertEquals("nobody told while it ran", 0, duringBatch)
        assertEquals("told once", 1, calls.size)
        assertEquals("on the main thread", Looper.getMainLooper().thread, calls.single())
        // Outside a batch every setter still tells them at once, as before.
        Store.addMark(ref, 9000)
        assertEquals(2, calls.size)
    }

    @Test fun nestedBatchesEndWithTheOuterOneAndABatchThatChangesNothingTellsNobody() {
        Store.batch {
            Store.batch { Store.addMark(ref, 1000) }
            assertEquals("the inner one ended inside the outer", 0, calls.size)
            Store.addMark(ref, 3000)
        }
        assertEquals(1, calls.size)
        val r = Store.batch { Store.marks(ref.key).size }
        assertEquals(2, r)
        assertEquals("only read: nobody told", 1, calls.size)
    }

    @Test fun aBatchThatThrowsStillTellsOfWhatItChangedAndEnds() {
        runCatching { Store.batch { Store.addMark(ref, 1000); error("boom") } }
        assertEquals(1, calls.size)
        Store.addMark(ref, 5000)
        assertEquals("not stuck in the batch", 2, calls.size)
    }

    @Test fun aBatchOffTheMainThreadTellsTheListenersOnTheMainThread() {
        val t = Thread { Store.batch { Store.addMark(ref, 1000); Store.addMark(ref, 4000) } }
        t.start(); t.join(5000)
        assertEquals("posted, not run on the worker", 0, calls.size)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls.size)
        assertEquals(Looper.getMainLooper().thread, calls.single())
    }

    @Test fun anotherThreadNeverSeesHalfABatch() {
        val stop = AtomicBoolean(false)
        val seen = CopyOnWriteArrayList<Int>()
        val started = CountDownLatch(1)
        val reader = Thread {
            started.countDown()
            while (!stop.get()) seen += Store.clips(ref.key).size
        }
        reader.start()
        started.await(5, TimeUnit.SECONDS)
        Store.batch { repeat(500) { i -> Store.addClip(ref, i * 1000L, i * 1000L + 500, 1, 0, null) } }
        // Give the reader a moment after the batch too.
        Thread.sleep(20)
        stop.set(true); reader.join(5000)
        assertTrue("the reader ran", seen.isNotEmpty())
        assertTrue("only before (0) or after (500): ${seen.distinct()}", seen.all { it == 0 || it == 500 })
    }

    @Test fun aWriterOnAnotherThreadWaitsForTheBatch() {
        val inside = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        val worker = Thread {
            Store.batch { inside.countDown(); letGo.await(5, TimeUnit.SECONDS); order += "batch end" }
        }
        worker.start()
        inside.await(5, TimeUnit.SECONDS)
        val writer = Thread { Store.addMark(ref, 1000); order += "writer" }
        writer.start()
        Thread.sleep(100)
        assertTrue("held back while the batch runs", order.isEmpty())
        letGo.countDown()
        worker.join(5000); writer.join(5000)
        assertEquals(listOf("batch end", "writer"), order)
        // The writer's own change told its listeners on its own thread, as before.
        assertTrue(calls.any { it == writer })
    }

    @Test fun addClipTakesTheWholeClipInOneWrite() {
        val c = Store.addClip(
            ref, Clip(id = "", start = 9000, end = 4000, repeat = 3, rating = 4, zoom = Zoom(1.5f, 0.2f, 0.3f), on = false, name = "Jump", tags = listOf("waves")),
        )
        assertEquals("one write, one telling", 1, calls.size)
        assertEquals(8, c.id.length)
        val saved = Store.clips(ref.key).single()
        assertEquals(c, saved)
        assertEquals("A and B put in order", 4000L to 9000L, saved.start to saved.end)
        assertEquals(listOf(3, 4), listOf(saved.repeat, saved.rating))
        assertEquals("Jump", saved.name)
        assertEquals(listOf("waves"), saved.tags)
        assertFalse(saved.on)
        assertEquals(Zoom(1.5f, 0.2f, 0.3f), saved.zoom)
        // Its own id kept when free; a new one when taken; a zoom that doesn't zoom dropped.
        val kept = Store.addClip(ref, Clip(id = "abcd1234", start = 0, end = 100))
        assertEquals("abcd1234", kept.id)
        val again = Store.addClip(ref, Clip(id = "abcd1234", start = 0, end = 200, zoom = Zoom(1f, 0.5f, 0.5f)))
        assertNotEquals("abcd1234", again.id)
        assertNull(again.zoom)
        assertEquals(3, Store.clips(ref.key).map { it.id }.distinct().size)
    }

    @Test fun theOldAddClipStillMakesWhatItMade() {
        val c = Store.addClip(ref, 5000, 2000, 2, 3, Zoom(1f, 0.5f, 0.5f))
        assertEquals(2000L to 5000L, c.start to c.end)
        assertEquals(listOf(2, 3), listOf(c.repeat, c.rating))
        assertNull(c.zoom)
        assertTrue(c.on)
        assertEquals("", c.name)
        assertTrue(c.tags.isEmpty())
        assertEquals(8, c.id.length)
    }

    @Test fun loadedOnlyOnceSavedDataIsRead() {
        assertTrue(Store.loaded)
        Store.resetForTest()
        assertFalse(Store.loaded)
        Store.init(ApplicationProvider.getApplicationContext())
        assertTrue(Store.loaded)
    }
}
