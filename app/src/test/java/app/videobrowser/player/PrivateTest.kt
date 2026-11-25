package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.HiddenRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivateTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
    }

    /** Bytes that start like the given container, padded to [size]. */
    private fun bytes(head: ByteArray, size: Int = 100 * 1024) = head + ByteArray(size - head.size)
    private val mp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray() + ByteArray(12)
    private val m4a = byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray() + ByteArray(12)
    private val heic = byteArrayOf(0, 0, 0, 0x18) + "ftypheic".toByteArray() + ByteArray(12)
    private val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

    private fun file(path: String, content: ByteArray): File =
        File(tmp.root, path).apply { parentFile!!.mkdirs(); writeBytes(content) }

    @Test fun recognisesVideosByTheirFirstBytes() {
        assertTrue(HiddenRepo.isVideo(mp4))
        assertTrue(HiddenRepo.isVideo(mkv))
        assertTrue(HiddenRepo.isVideo("RIFF\u0000\u0000\u0000\u0000AVI LIST".toByteArray()))
        assertTrue(HiddenRepo.isVideo(byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11)))
        assertFalse(HiddenRepo.isVideo(m4a))
        assertFalse(HiddenRepo.isVideo(heic))
        assertFalse(HiddenRepo.isVideo(jpeg))
        assertFalse(HiddenRepo.isVideo(ByteArray(0)))
    }

    @Test fun findsWhatHideAppsHide() {
        file("DCIM/Camera/visible.mp4", bytes(mp4))                 // normal: already in the library
        file(".secret/a.mp4", bytes(mp4))                           // dot folder
        file("Vault/.nomedia", ByteArray(0))                        // .nomedia folder...
        file("Vault/b.mp4", bytes(mp4))
        file("Vault/deeper/c.mkv", bytes(mkv))                      // ...and everything under it
        file("Download/.d.mp4", bytes(mp4))                         // dot name
        file("Documents/renamed.dat", bytes(mp4))                   // renamed video
        file("Documents/12345", bytes(mkv))                         // no extension at all
        file("Documents/photo.dat", bytes(jpeg))                    // not a video
        file("Music/song.dat", bytes(m4a))                          // audio in an MP4 box
        file(".secret/tiny.mp4", bytes(mp4, 2_000))                 // too small to be a real video
        file(".secret/notes.txt", bytes(mp4))                       // a known non-video extension
        file("Android/data/other.app/v.mp4", bytes(mp4))            // other apps' storage: skipped
        val found = HiddenRepo.scanDir(tmp.root).associate { it.file.relativeTo(tmp.root).path to it.hiddenBy }
        assertEquals(
            setOf(".secret/a.mp4", "Vault/b.mp4", "Vault/deeper/c.mkv", "Download/.d.mp4", "Documents/renamed.dat", "Documents/12345"),
            found.keys,
        )
        assertTrue(found.getValue(".secret/a.mp4").contains(".secret"))
        assertTrue(found.getValue("Vault/b.mp4").contains(".nomedia"))
        assertTrue(found.getValue("Documents/renamed.dat").contains("renamed"))
    }

    @Test fun pinIsCheckedAndNeverStoredPlain() {
        assertFalse(Privacy.hasPin())
        assertFalse(Privacy.isValidPin("123"))
        assertFalse(Privacy.isValidPin("12a4"))
        assertTrue(Privacy.isValidPin("2468"))
        Privacy.setPin("2468")
        assertTrue(Privacy.hasPin())
        assertTrue(Privacy.check("2468"))
        assertFalse(Privacy.check("2469"))
        assertFalse(Privacy.check("246"))
        assertFalse(Prefs.pinHash.contains("2468"))
        // A new PIN replaces the old one.
        Privacy.setPin("13579")
        assertFalse(Privacy.check("2468"))
        assertTrue(Privacy.check("13579"))
    }
}
