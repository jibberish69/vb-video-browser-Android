package app.videobrowser.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.EditPlan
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
class SavedEditReviewTest {
    private val source = VideoRef("content://media/video/1", "Movie.mp4", 1_000)
    private val other = source.copy(uri = "content://media/video/2")
    private val privateVideo = VideoRef("content://media/video/3", "Private.mp4", 2_000)

    @Before fun prepare() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Prefs.init(app)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(app)
    }

    @After fun reset() {
        Store.resetForTest()
        Privacy.resetForTest()
    }

    private fun save(name: String, vararg refs: VideoRef) {
        Store.saveEdit(Edit(name, name, refs.map { EditPart(it, 0, 1_000) }))
    }

    @Test fun sourceLookupSeparatesLookalikesAndPrivateEditsAndCountsEachEditOnce() {
        save("Short", source)
        save("Repeated", source, source, other)
        save("Different file", other)
        save("Mixed private", source, privateVideo)
        Store.setPrivate(listOf(privateVideo), true)

        assertEquals(listOf("Repeated", "Short"), Store.edits(false, source.uri).map { it.name })
        assertEquals(listOf("Different file", "Repeated"), Store.edits(false, other.uri).map { it.name })
        Privacy.unlock()
        assertEquals(listOf("Mixed private"), Store.edits(true, source.uri).map { it.name })
        Privacy.unlock(decoy = true)
        assertTrue(Store.edits(true, source.uri).isEmpty())
    }

    @Test fun lookupSurvivesRenewalWhileAnEditWasPlaying() {
        val initial = source.copy(uri = "https://example.invalid/play/first")
        val renewed = initial.copy(uri = "https://example.invalid/play/second")
        save("PC cut", initial)
        Store.relocate(initial, renewed, private = false)
        assertEquals(renewed, Store.edits(false, initial.uri).single().parts.single().video)
        Store.relocate(renewed, initial, private = false)
        assertEquals(initial, Store.edits(false, renewed.uri).single().parts.single().video)
    }

    @Test fun joinLeadInUsesTwoSecondsOfPlaybackOrTheEntireShortPart() {
        val parts = listOf(
            EditPart(source, 10_000, 18_000, speed = 2f),
            EditPart(other, 40_000, 40_300, speed = 0.5f),
            EditPart(source, 20_000, 29_000),
        )
        assertEquals(EditPlan.Mark(0, 14_000), EditPlan.leadIntoPart(parts, 1))
        assertEquals(EditPlan.Mark(1, 40_000), EditPlan.leadIntoPart(parts, 2))
        assertNull(EditPlan.leadIntoPart(parts, 0))
        assertNull(EditPlan.leadIntoPart(parts, 3))
        assertNull(EditPlan.leadIntoPart(emptyList(), 0))
    }
}
