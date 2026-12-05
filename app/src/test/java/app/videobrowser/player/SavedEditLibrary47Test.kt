package app.videobrowser.player

import android.Manifest
import android.app.Application
import android.content.DialogInterface
import android.content.pm.PackageManager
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
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.EditLibrary
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.edits.ExportStarter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class SavedEditLibrary47Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<EditsActivity>>()
    private val dialogs = mutableListOf<AlertDialog>()
    private val source = VideoRef("content://fixture/one", "Race.mp4", 1_000, durationMs = 20_000)
    private val second = VideoRef("content://fixture/two", "Interview.mp4", 2_000, durationMs = 20_000)

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).commit()
        Store.resetForTest(); Store.init(app); Privacy.resetForTest(); Exports.resetForTest()
    }

    @After fun clean() {
        dialogs.forEach { if (it.isShowing) it.dismiss() }
        controllers.forEach { it.pause().stop().destroy() }
        Exports.resetForTest(); Store.resetForTest(); Privacy.resetForTest()
    }

    private fun edit(id: String, name: String = id, source: VideoRef = this.source) =
        Edit(id, name, listOf(EditPart(source, 1_000, 5_000)), loop = false, created = 1, updated = 1)

    private fun open(private: Boolean = false): ActivityController<EditsActivity> =
        Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(app, private)).also {
            controllers += it; it.setup(); idle()
        }

    private fun idle() { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80)) }
    private fun view(a: EditsActivity, name: String): View = a.window.decorView.findNamed(name) ?: error("Missing $name")
    private fun latest(): AlertDialog = (ShadowDialog.getLatestDialog() as AlertDialog).also { dialogs += it }
    private fun choose(d: AlertDialog, index: Int) { d.listView.performItemClick(d.listView, index, index.toLong()); idle() }
    private fun selectAll(a: EditsActivity) {
        view(a, "edits:select").performClick(); view(a, "edits:selectShown").performClick(); idle()
    }
    private fun starter(a: EditsActivity) = EditsActivity::class.java.getDeclaredField("export").apply { isAccessible = true }.get(a) as ExportStarter

    @Test fun searchCombinesWordsAcrossTitleSourceAndCaptionsAndFiltersFeatures() {
        val race = edit("race", "Sunday final").copy(layers = TimelineLayers(captions = listOf(TimedCaption(0, 1000, "Red helmet wins"))))
        val interview = edit("interview", "Sunday recap", second)
        assertEquals(listOf(race), EditLibrary.show(listOf(interview, race), "SUNDAY helmet race", EditLibrary.Sort.NAME, EditLibrary.Filter.ALL))
        assertEquals(listOf(race), EditLibrary.show(listOf(interview, race), "", EditLibrary.Sort.RECENT, EditLibrary.Filter.LAYERS))
        assertTrue(EditLibrary.show(listOf(interview, race), "not present", EditLibrary.Sort.NAME, EditLibrary.Filter.ALL).isEmpty())
        val framed = race.copy(id = "framed", parts = listOf(race.parts.single().copy(zoom = Zoom(2f, .2f, .4f))))
        assertEquals(listOf(framed), EditLibrary.show(listOf(race, framed), "", EditLibrary.Sort.NAME, EditLibrary.Filter.FRAMED))
    }

    @Test fun durationAndSortingAccountForSpeedAndBlendedOverlap() {
        val blended = edit("blend").copy(parts = listOf(EditPart(source, 0, 8_000, 2f), EditPart(second, 0, 4_000)), fadeMs = 1_000, blend = true)
        val middle = edit("middle").copy(parts = listOf(EditPart(source, 0, 7_500)))
        assertEquals(7_000L, EditLibrary.duration(blended))
        assertEquals(8_000L, EditLibrary.duration(blended.copy(blend = false)))
        assertEquals(listOf("blend", "middle"), EditLibrary.show(listOf(middle, blended), "", EditLibrary.Sort.SHORTEST, EditLibrary.Filter.ALL).map { it.id })
        assertEquals(listOf("middle", "blend"), EditLibrary.show(listOf(blended, middle), "", EditLibrary.Sort.LONGEST, EditLibrary.Filter.ALL).map { it.id })
        assertEquals(2, EditLibrary.sourceCount(blended))
        val lookalike = second.copy(name = source.name, size = source.size)
        assertEquals(2, EditLibrary.sourceCount(blended.copy(parts = listOf(EditPart(source, 0, 1000), EditPart(lookalike, 0, 1000)))))
    }

    @Test fun freshSelectionDropsDeletedMovedPrivateAndDecoyEdits() {
        Store.saveEdit(edit("a")); Store.saveEdit(edit("b", source = second))
        val ids = listOf("a", "b", "a", "missing")
        assertEquals(listOf("a", "b"), EditLibrary.accessible(ids, false).map { it.id })
        Store.setPrivate(listOf(source), true)
        assertEquals(listOf("b"), EditLibrary.accessible(ids, false).map { it.id })
        assertTrue(EditLibrary.accessible(ids, true).isEmpty())
        Privacy.unlock()
        assertEquals(listOf("a"), EditLibrary.accessible(ids, true).map { it.id })
        Privacy.unlock(decoy = true)
        assertTrue(EditLibrary.accessible(ids, true).isEmpty())
        Store.deleteEdit("b")
        assertTrue(EditLibrary.accessible(ids, false).isEmpty())
    }

    @Test fun copiesRetainEditingChoicesAndAvoidExistingNames() {
        val original = Store.saveEdit(edit("a", "Final").copy(loop = true, fadeMs = 500, blend = true,
            parts = listOf(EditPart(source, 1000, 5000, 2f, Zoom(2f, .2f, .4f), .4f)),
            layers = TimelineLayers(title = "Finish")))
        Store.saveEdit(edit("b", "FINAL (2)", second))
        val c = open(); val a = c.get()
        (view(a, "edits:search") as EditText).setText("Finish"); idle()
        selectAll(a); view(a, "edits:actions").performClick(); choose(latest(), 1)
        val copied = Store.edits().single { it.name == "Final (3)" }
        assertEquals(original.parts, copied.parts); assertEquals(original.layers, copied.layers)
        assertEquals(original.fadeMs, copied.fadeMs); assertTrue(copied.blend && copied.loop)
        assertNotEquals(original.id, copied.id)
        assertEquals(original.parts, Store.edit(original.id)!!.parts)
    }

    @Test fun filterSearchLayoutAndSelectionSurviveRotationAndHiddenSelectionIsDropped() {
        Store.saveEdit(edit("a", "Race final").copy(loop = true))
        Store.saveEdit(edit("b", "Interview", second))
        val c = open(); var a = c.get()
        (view(a, "edits:search") as EditText).setText("Race"); idle()
        view(a, "edits:layout").performClick()
        view(a, "edits:sort").performClick(); choose(latest(), EditLibrary.Sort.LONGEST.ordinal)
        view(a, "edits:filter").performClick(); choose(latest(), EditLibrary.Filter.LOOPING.ordinal)
        selectAll(a)
        c.recreate(); idle(); a = c.get()
        assertEquals("Race", (view(a, "edits:search") as EditText).text.toString())
        assertEquals("Grid", (view(a, "edits:layout") as TextView).text.toString())
        assertEquals("Longest", (view(a, "edits:sort") as TextView).text.toString())
        assertEquals("Loops", (view(a, "edits:filter") as TextView).text.toString())
        assertTrue((view(a, "edits:summary") as TextView).text.startsWith("1 selected"))
        (view(a, "edits:search") as EditText).setText("Interview"); idle()
        assertTrue((view(a, "edits:summary") as TextView).text.startsWith("0 selected"))
    }

    @Test fun batchDeleteRechecksPrivacyAtConfirmationAndKeepsSourceRecords() {
        Store.touch(source); Store.touch(second)
        Store.saveEdit(edit("a")); Store.saveEdit(edit("b", source = second))
        val a = open().get(); selectAll(a)
        view(a, "edits:actions").performClick(); choose(latest(), 4)
        val confirm = latest()
        Store.setPrivate(listOf(source), true)
        confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        assertNotNull(Store.edit("a")); assertNull(Store.edit("b"))
        assertNotNull(Store.get(source.key)); assertNotNull(Store.get(second.key))
    }

    @Test fun batchLoopSettingChangesOnlyTheVisibleSelection() {
        Store.saveEdit(edit("a", "Keep this")); Store.saveEdit(edit("b", "Leave this", second))
        val a = open().get()
        (view(a, "edits:search") as EditText).setText("Keep"); idle(); selectAll(a)
        view(a, "edits:actions").performClick(); choose(latest(), 2)
        assertTrue(Store.edit("a")!!.loop); assertFalse(Store.edit("b")!!.loop)
        view(a, "edits:actions").performClick(); choose(latest(), 3)
        assertFalse(Store.edit("a")!!.loop)
    }

    @Test fun batchExportSurvivesPermissionRecreationAndRevalidatesEveryId() {
        val one = Store.saveEdit(edit("a"))
        val two = Store.saveEdit(edit("b", source = second))
        val thirdSource = second.copy(uri = "content://fixture/three", name = "Third.mp4", size = 3000)
        val three = Store.saveEdit(edit("c", source = thirdSource))
        val c = open(); val a = c.get()
        val d = starter(a).askMany(listOf(one, two, three), false)!!; dialogs += d
        d.window!!.decorView.findNamed("export:q${ExportPlan.STANDARD}")!!.performClick()
        d.window!!.decorView.findNamed("export:size720")!!.performClick()
        d.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val asked = shadowOf(a).lastRequestedPermission
        assertTrue(asked.requestedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS))
        assertNull(Exports.job("c"))
        Store.setPrivate(listOf(source), true); Store.deleteEdit("b")
        c.recreate(); idle(); c.recreate(); idle()
        c.get().onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED)); idle()
        assertNull(Exports.job("a")); assertNull(Exports.job("b"))
        assertEquals(ExportPlan.Options(720, ExportPlan.STANDARD, false), Exports.job("c")!!.options)
    }

    @Test fun gifEligibilityAndEstimateUseUnblendedGifDuration() {
        val tooLong = Store.saveEdit(edit("long").copy(
            parts = List(4) { EditPart(source, 0, 4_000) }, fadeMs = 1_000, blend = true))
        val short = Store.saveEdit(edit("short").copy(
            parts = List(2) { EditPart(source, 0, 4_000) }, fadeMs = 1_000, blend = true))
        val a = open().get()
        val longDialog = starter(a).ask(tooLong); dialogs += longDialog
        assertEquals(13_000L, EditLibrary.duration(tooLong))
        assertFalse("GIF is 16 seconds even though MP4 overlaps to 13", longDialog.window!!.decorView.findNamed("export:gif")!!.isEnabled)
        longDialog.dismiss()
        val shortDialog = starter(a).ask(short); dialogs += shortDialog
        fun estimate() = (shortDialog.window!!.decorView.findNamed("export:estimate") as TextView).text.toString()
        assertTrue(estimate(), estimate().endsWith("0:07"))
        shortDialog.window!!.decorView.findNamed("export:gif")!!.performClick()
        assertTrue(estimate(), estimate().endsWith("0:08"))
    }

    @Test fun privateBatchCannotStartAfterLockOrDecoyPermissionReturn() {
        val e = Store.saveEdit(edit("secret")); Store.setPrivate(listOf(source), true); Privacy.unlock()
        val a = open(private = true).get()
        val d = starter(a).askMany(listOf(e), true)!!; dialogs += d
        assertTrue(d.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        d.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
        val asked = shadowOf(a).lastRequestedPermission
        Privacy.lock(); Privacy.unlock(decoy = true)
        a.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED)); idle()
        assertNull(Exports.job("secret"))
    }
}
