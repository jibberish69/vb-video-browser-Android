package app.videobrowser.player

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class TimelineWorkflow47Test {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val controllers = mutableListOf<ActivityController<TimelineActivity>>()
    private val source = VideoRef("content://fixture/one", "One.mp4", 100, durationMs = 20_000)
    private val other = VideoRef("content://fixture/two", "Two.mp4", 200, durationMs = 20_000)
    private val first = EditPart(source, 1000, 7000, speed = 2f, zoom = Zoom(2f, 0.3f, 0.7f), volume = 0.5f)
    private val second = EditPart(other, 2000, 6000)

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(app)
    }

    @After fun reset() {
        ShadowDialog.getLatestDialog()?.dismiss()
        controllers.forEach { it.pause().stop().destroy() }
        Store.resetForTest()
        Privacy.resetForTest()
    }

    private fun open(parts: List<EditPart> = listOf(first, first, second), private: Boolean = false): ActivityController<TimelineActivity> {
        if (private) { Store.setPrivate(listOf(source), true); Privacy.unlock() }
        val saved = Store.saveEdit(Edit("timeline-test", "My cut", parts, layers = TimelineLayers(title = "Title", music = "content://audio/song")))
        return Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, private, saved.id)).setup().also {
            controllers += it
            layout(it.get())
        }
    }

    private fun layout(activity: TimelineActivity) {
        val root = activity.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun editsAreUndoableAndRedoableWithoutDroppingFramingAudioOrLayers() {
        val c = open()
        val a = c.get()
        val original = Store.edit(a.editIdForTest())!!
        a.reverseOrder()
        assertEquals(listOf(second, first, first), Store.edit(original.id)!!.parts)
        a.normalSpeeds()
        assertTrue(Store.edit(original.id)!!.parts.all { it.speed == 1f })
        a.allSourceVolume(0f)
        assertTrue(Store.edit(original.id)!!.parts.all { it.volume == 0f })
        assertEquals(original.layers, Store.edit(original.id)!!.layers)
        a.undoChange()
        assertEquals(listOf(1f, 0.5f, 0.5f), Store.edit(original.id)!!.parts.map { it.volume })
        a.undoChange()
        assertEquals(listOf(1f, 2f, 2f), Store.edit(original.id)!!.parts.map { it.speed })
        a.undoChange()
        assertEquals(original.parts, Store.edit(original.id)!!.parts)
        a.redoChange()
        assertEquals(listOf(second, first, first), Store.edit(original.id)!!.parts)
        a.partVolume(0, 0.25f)
        a.redoChange()
        assertEquals(0.25f, Store.edit(original.id)!!.parts.first().volume, 0f)
        assertFalse(a.window.decorView.findNamed("timeline:redo")!!.isEnabled)
    }

    @Test fun aVersionCopyLeavesTheOriginalAndClearCanBeUndoneAfterRecreation() {
        val c = open()
        var a = c.get()
        val original = Store.edit(a.editIdForTest())!!
        val version = a.makeVersion("Alternative cut")!!
        assertNotEquals(original.id, version.id)
        assertEquals(original, Store.edit(original.id))
        assertEquals(original.parts, version.parts)
        assertEquals(original.layers, version.layers)
        a.clearTimeline()
        assertNull(Store.edit(version.id))
        c.recreate()
        a = c.get(); layout(a)
        assertEquals(version.id, a.editIdForTest())
        assertTrue(a.window.decorView.findNamed("timeline:undo")!!.isEnabled)
        a.undoChange()
        assertEquals(version.parts, Store.edit(version.id)!!.parts)
        assertEquals(version.layers, Store.edit(version.id)!!.layers)
        assertEquals(original, Store.edit(original.id))
    }

    @Test fun aDialogKeepsInvalidRepeatInputAndAppliesAnExactCountOnlyOnce() {
        val a = open(parts = listOf(first)).get()
        a.window.decorView.findNamed("timeline:repeats0")!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val field = dialog.window!!.decorView.findNamed("timeline:repeat-value") as EditText
        field.setText("0")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue(dialog.isShowing)
        assertEquals(1, Store.edit(a.editIdForTest())!!.parts.size)
        assertTrue((dialog.window!!.decorView.findNamed("timeline:value-error") as TextView).text.isNotEmpty())
        field.setText("5")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertFalse(dialog.isShowing)
        assertEquals(5, Store.edit(a.editIdForTest())!!.parts.size)
        a.undoChange()
        assertEquals(listOf(first), Store.edit(a.editIdForTest())!!.parts)
    }

    @Test fun externalChangesCannotBeOverwrittenByOldHistory() {
        val a = open().get()
        val id = a.editIdForTest()
        a.appendCopy(1)
        val external = Store.saveEdit(Store.edit(id)!!.copy(name = "Changed elsewhere", parts = listOf(second)))
        a.undoChange()
        assertEquals(external, Store.edit(id))
        assertEquals(listOf(second), a.blocksForTest().map { it.part })
        assertFalse(a.window.decorView.findNamed("timeline:undo")!!.isEnabled)
        Store.deleteEdit(id)
        a.clearTimeline()
        assertNull(Store.edit(id))
        assertNotEquals(id, a.editIdForTest())
    }

    @Test fun undoCannotBringAPrivatizedSourceBackIntoThePublicTimeline() {
        val a = open(parts = listOf(first)).get()
        val id = a.editIdForTest()
        a.partSpeed(0, 0.5f)
        Store.setPrivate(listOf(source), true)
        a.undoChange()
        assertTrue(Store.isPrivateEdit(Store.edit(id)!!))
        assertEquals(0.5f, Store.edit(id)!!.parts.single().speed, 0f)
        assertTrue(a.blocksForTest().isEmpty())
        assertFalse(a.window.decorView.findNamed("timeline:undo")!!.isEnabled)
    }

    @Test fun privateClearHistoryCannotRestoreAnythingAfterLockOrDecoyUnlock() {
        val a = open(parts = listOf(first), private = true).get()
        val id = a.editIdForTest()
        a.clearTimeline()
        assertNull(Store.edit(id))
        Privacy.lock()
        a.undoChange()
        assertNull(Store.edit(id))
        Privacy.unlock(decoy = true)
        a.redoChange()
        assertNull(Store.edit(id))
        assertTrue(a.blocksForTest().isEmpty())
    }
}
