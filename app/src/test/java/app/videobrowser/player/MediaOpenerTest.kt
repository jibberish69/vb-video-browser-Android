package app.videobrowser.player

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredMedia
import app.videobrowser.player.data.StoredSource
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.VideoRef
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** 📂 One way to open a video wherever its file is (ROADMAP-5 §13.5): on the phone as before, on the PC through the stored source. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaOpenerTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val data = ByteArray(50_000) { (it * 31 + it / 256).toByte() }
    private val local = StoredStub.ref(data)
    private val stored = local.asStored(StoredStub.ID)
    private val pc = StoredStub(mapOf(StoredStub.ID to data))

    @Before fun setUp() {
        Prefs.init(app)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(app)
        MediaOpener.stored = pc
    }

    @After fun tearDown() { MediaOpener.resetForTest(); Store.resetForTest(); Privacy.resetForTest() }

    private fun read(uri: String, from: Long = 0, length: Long = C.LENGTH_UNSET.toLong()): ByteArray {
        val d = MediaOpener.dataSourceFactory(app).createDataSource()
        val out = ByteArrayOutputStream()
        val said = d.open(DataSpec.Builder().setUri(Uri.parse(uri)).setPosition(from).setLength(length).build())
        try {
            val buf = ByteArray(8_192)
            while (true) { val n = d.read(buf, 0, buf.size); if (n == C.RESULT_END_OF_INPUT) break; out.write(buf, 0, n) }
            assertEquals(uri, d.uri.toString())
        } finally { d.close() }
        assertEquals("as many as it said", said, out.size().toLong())
        return out.toByteArray()
    }

    @Test fun aStoredVideoIsReadWholeAndFromAnyPlaceInIt() {
        Store.touch(stored)
        assertArrayEquals(data, read(stored.uri))
        assertArrayEquals(data.copyOfRange(40_000, 50_000), read(stored.uri, 40_000))
        assertArrayEquals(data.copyOfRange(100, 9_100), read(stored.uri, 100, 9_000))
        assertEquals("at its very end: nothing, not an error", 0, read(stored.uri, 50_000).size)
        assertEquals("each one let go", 0, pc.open.get())
        assertTrue(pc.asks.none { it.private })
        try { read(stored.uri, 50_001); fail("past the end") } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
        }
    }

    @Test fun aPhoneFileIsReadAsBeforeAndOneReaderDoesBoth() {
        Store.touch(stored)
        val f = File(app.cacheDir, "here.mp4").apply { writeBytes(data.reversedArray()) }
        assertArrayEquals(data.reversedArray(), read(Uri.fromFile(f).toString()))
        assertTrue("the PC isn't asked", pc.asks.isEmpty())
        // The same reader, one after the other (a playlist of both kinds).
        val d = MediaOpener.dataSourceFactory(app).createDataSource()
        for (uri in listOf(stored.uri, Uri.fromFile(f).toString(), stored.uri)) {
            assertEquals(50_000L, d.open(DataSpec(Uri.parse(uri))))
            val b = ByteArray(1)
            d.read(b, 0, 1)
            assertEquals(if (uri == stored.uri) data.first() else data.last(), b[0])
            d.close()
        }
    }

    @Test fun whenThePcCantBeReachedItSaysSoOnce() {
        Store.touch(stored)
        fun refused(why: String) {
            try { read(stored.uri); fail(why) } catch (e: IOException) {
                assertTrue(why, e is StoredUnavailable)
                assertEquals("This video is on your PC. Open VB Desk there.", e.message)
                assertTrue(MediaOpener.unavailable(PlaybackException("x", IOException(e), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
            }
        }
        pc.away = true
        refused("away")
        MediaOpener.resetForTest()
        refused("no source yet")
        MediaOpener.stored = StoredSource { _, _ -> throw java.net.ConnectException("no route") }
        refused("any failure of the PC's")
        assertFalse(MediaOpener.unavailable(IOException("other")))
    }

    @Test fun onlyASavedVideoOfTheRightSizeIsOpened() {
        fun refused(uri: String) = assertTrue(uri, runCatching { MediaOpener.openStored(uri) }.exceptionOrNull() is StoredUnavailable)
        refused(stored.uri)
        assertTrue("an address nobody saved never reaches the PC", pc.asks.isEmpty())
        Store.touch(stored.copy(size = 49_999))
        refused(stored.uri)
        assertEquals("another file: closed again", 0, pc.open.get())
        // An address that names no file (in a backup someone changed, say).
        val odd = stored.copy(uri = "vbstore:../../databases", name = "odd.mp4")
        Store.touch(odd)
        assertTrue(odd.isStored)
        assertEquals(null, odd.storedId)
        refused(odd.uri)
    }

    @Test fun aPrivateStoredVideoIsAskedForAsPrivate() {
        Store.setPrivate(listOf(stored), true)
        assertArrayEquals(data, read(stored.uri))
        assertTrue(pc.asks.single().private)
    }

    @Test fun aFileThatEndsEarlyIsAnErrorNotAShortVideo() {
        Store.touch(stored)
        MediaOpener.stored = StoredSource { _, _ ->
            object : StoredMedia {
                override val size = data.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) = if (position >= 10) -1 else 10
                override fun close() {}
            }
        }
        assertTrue(runCatching { read(stored.uri) }.exceptionOrNull() is java.io.EOFException)
    }

    @Test fun framePicturesOfAStoredVideoAreReadThroughTheSource() {
        Store.touch(stored)
        val r = android.media.MediaMetadataRetriever()
        // Robolectric's reader only keeps the source it's given: that it was opened, for this file.
        runCatching { MediaOpener.setSource(r, app, stored.uri) }
        r.release()
        assertEquals(StoredStub.ID, pc.asks.single().fileId)
        assertTrue(VideoRef.isStoredId(StoredStub.ID))
    }
}
