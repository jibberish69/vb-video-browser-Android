package app.videobrowser.player

import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 👀 The Store's [Store.Viewer] forms for PCs and TVs: the phone's own (no-argument and Boolean)
 * forms answer as they did before them, locked, open and under the 🎭 decoy PIN; the Viewer forms
 * never read or change the phone's lock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreViewerTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val pub = VideoRef("content://media/external/video/media/1", "holiday.mp4", 1000)
    private val hidden = VideoRef("content://media/external/video/media/2", "trip.mp4", 2000)
    private val vaulted = VideoRef("file:///x/private-videos/moved/work.mp4", "work.mp4", 3000)

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(ctx)
        Store.addClip(pub, 0, 1000, 1, 0, null)
        Store.setPrivate(listOf(hidden, vaulted), true)
        Store.addClip(hidden, 0, 500, 1, 0, null)
        Privacy.unlock()
        Store.fileInVaultFolder(listOf(vaulted), "Work")
        Store.fileInVaultFolder(listOf(hidden), "Trips")
        Privacy.lock()
        Store.saveEdit(Edit("pub00001", "P", listOf(EditPart(pub, 0, 500))))
        Store.saveEdit(Edit("prv00001", "Q", listOf(EditPart(hidden, 0, 500))))
        Store.newPlaylist("Open", listOf(pub), private = false)
        Store.newPlaylist("Shut", listOf(hidden), private = false)
    }

    @After fun tearDown() { Store.resetForTest(); Privacy.resetForTest() }

    private fun keys(l: List<app.videobrowser.player.data.VideoRecord>) = l.map { it.ref.key }.toSet()

    /** What the phone's own forms gave before the Viewer forms existed, for the state now. */
    private fun check(state: String) {
        val decoy = Privacy.decoy
        assertEquals(state, setOf(pub.key), keys(Store.all()))
        assertEquals(state, setOf(pub.key), keys(Store.all(false)))
        assertEquals(state, if (decoy) emptySet() else setOf(hidden.key, vaulted.key), keys(Store.all(true)))
        assertEquals(state, listOf("pub00001"), Store.edits().map { it.id })
        assertEquals(state, if (decoy) emptyList() else listOf("prv00001"), Store.edits(true).map { it.id })
        assertEquals(state, listOf("Open"), Store.playlists().map { it.name })
        assertEquals(state, if (decoy) emptyList() else listOf("Shut"), Store.playlists(true).map { it.name })
        assertEquals(state, if (decoy) emptyList() else listOf("prv00001"), Store.edits(true, hidden.uri).map { it.id })
        assertEquals(state, listOf("pub00001"), Store.edits(false, pub.uri).map { it.id })
        val open = Privacy.unlocked
        assertEquals(state, if (open && !decoy) listOf("Trips", "Work") else emptyList<String>(), Store.vaultFolders())
    }

    @Test fun thePhonesOwnFormsAnswerAsBefore() {
        check("locked")
        Privacy.unlock()
        check("open")
        Privacy.lock(); Privacy.unlock(decoy = true)
        check("decoy")
        Privacy.lock()
        check("locked again")
    }

    @Test fun theViewerFormsNeverTouchThePhonesLock() {
        val real = Store.Viewer(private = true, decoy = false)
        val decoy = Store.Viewer(private = true, decoy = true)
        val public = Store.Viewer(private = false, decoy = false)
        for (phone in listOf("locked", "open", "decoy")) {
            Privacy.resetForTest()
            when (phone) { "open" -> Privacy.unlock(); "decoy" -> Privacy.unlock(decoy = true) }
            val was = Privacy.unlocked to Privacy.decoy
            assertEquals(phone, setOf(hidden.key, vaulted.key), keys(Store.all(real)))
            assertEquals(phone, listOf("prv00001"), Store.edits(real).map { it.id })
            assertEquals(phone, listOf("Shut"), Store.playlists(real).map { it.name })
            assertEquals(phone, listOf("Trips", "Work"), Store.vaultFolders(real))
            assertEquals(phone, setOf(pub.key), keys(Store.all(public)))
            assertEquals(phone, listOf("pub00001"), Store.edits(public).map { it.id })
            assertEquals(phone, emptyList<String>(), Store.vaultFolders(public))
            // The decoy viewer: empty, like the phone's decoy private area.
            assertTrue(Store.all(decoy).isEmpty() && Store.edits(decoy).isEmpty() && Store.playlists(decoy).isEmpty() && Store.vaultFolders(decoy).isEmpty())
            assertEquals(phone, was, Privacy.unlocked to Privacy.decoy)
        }
        Privacy.resetForTest()
        assertFalse(Privacy.unlocked)
    }
}
