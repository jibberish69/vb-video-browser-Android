package app.videobrowser.player.pcvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcCutClipPickerTest {
    @After fun reset() {
        Privacy.resetForTest()
        Store.resetForTest()
    }

    @Test fun listsEnabledRangesForTheMatchingPrivateSourceOnly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Prefs.init(app)
        Store.resetForTest()
        Store.init(app)
        Privacy.unlock()
        val ref = VideoRef("content://media/video/7", "Clip.mp4", 12345, durationMs = 8000, modified = 42)
        Store.setPrivate(listOf(ref), true)
        val second = Store.addClip(ref, 3579, 4567, 1, 0, null)
        val first = Store.addClip(ref, 1234, 2345, 1, 0, null)
        val off = Store.addClip(ref, 2000, 3000, 1, 0, null)
        Store.updateClip(ref.key, off.copy(on = false))
        Store.addClip(ref, 0, 8100, 1, 0, null)
        assertEquals(listOf(first, second), PcCutClipPicker.savedClips(ref))
        assertTrue(PcCutClipPicker.savedClips(ref.copy(uri = "content://media/video/8")).isEmpty())
        assertTrue(PcCutClipPicker.savedClips(ref.copy(modified = 43)).isEmpty())
        Privacy.unlock(decoy = true)
        assertTrue(PcCutClipPicker.savedClips(ref).isEmpty())
        Privacy.lock()
        assertTrue(PcCutClipPicker.savedClips(ref).isEmpty())
        Privacy.unlock()
        Store.setPrivate(listOf(ref), false)
        assertTrue(PcCutClipPicker.savedClips(ref).isEmpty())
    }
}
