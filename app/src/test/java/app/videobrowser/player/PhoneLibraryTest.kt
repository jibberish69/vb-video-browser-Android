package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.PhoneLibrary
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 📚 What VB Desk's server reads on this phone: a file opens only when it's still the same size
 * (its key), any part of it can be read, and a folder left out of the library isn't public.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneLibraryTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val bytes = ByteArray(10_000) { (it * 13).toByte() }
    private lateinit var file: File

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(ctx)
        file = File(ctx.cacheDir, "desk-test/walk.mp4").apply { parentFile?.mkdirs(); writeBytes(bytes) }
    }

    @After fun tearDown() { Store.resetForTest(); Prefs.hiddenFolders = emptySet(); file.delete() }

    private fun ref(size: Long, folder: String = "") = VideoRef("file://" + file.path, "walk.mp4", size, 1000, folder = folder)

    @Test fun aFileOpensWhenItsSizeStillMatches() {
        val src = PhoneLibrary(ctx).open(ref(bytes.size.toLong()))!!
        assertEquals(bytes.size.toLong(), src.size)
        val buf = ByteArray(100)
        assertEquals(100, src.read(5000, buf, 100))
        assertArrayEquals(bytes.copyOfRange(5000, 5100), buf)
        src.close()
        assertNull("another file now", PhoneLibrary(ctx).open(ref(bytes.size + 1L)))
        val gone = VideoRef("file://" + File(ctx.cacheDir, "nothing.mp4").path, "nothing.mp4", 5)
        assertTrue("gone", runCatching { PhoneLibrary(ctx).open(gone) }.let { it.isFailure || it.getOrNull() == null })
    }

    @Test fun aFolderLeftOutOfTheLibraryIsNotPublic() {
        val lib = PhoneLibrary(ctx)
        val r = ref(bytes.size.toLong(), folder = "Screen recordings")
        assertTrue(lib.isPublic(r))
        Prefs.hiddenFolders = setOf("Screen recordings")
        assertFalse(lib.isPublic(r))
        Prefs.hiddenFolders = emptySet()
        Store.setPrivate(listOf(r), true)
        assertFalse(lib.isPublic(r))
    }
}
