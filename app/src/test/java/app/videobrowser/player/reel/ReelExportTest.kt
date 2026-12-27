package app.videobrowser.player.reel

import android.view.View
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.edits.ExportStarter
import app.videobrowser.player.util.findNamed
import com.google.android.material.chip.Chip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ⬇ How a reel is offered to be saved: never "Same as source", without lowering what is saved beside it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class ReelExportTest {
    @Before fun setUp() = ReelRig.setUp()
    @After fun tearDown() = ReelRig.tearDown()

    @Test fun onlyReelsLoseSameAsSource() {
        val v = ReelRig.video("a.mp4", 0)
        fun reel(id: String) = Store.saveEdit(ReelMath.edit(id, id, listOf(EditPart(v, 0, 2_000, volume = 0f)), ReelRig.SONG))
        val one = reel("one"); val two = reel("two")
        val plain = Store.saveEdit(Edit("plain", "plain", listOf(EditPart(v, 0, 2_000))))
        val c = Robolectric.buildActivity(EditsActivity::class.java, EditsActivity.intent(ReelRig.app, false)).setup()
        val export = EditsActivity::class.java.getDeclaredField("export").apply { isAccessible = true }.get(c.get()) as ExportStarter
        /** The quality chosen at first, whether "Same as source" is there, and "Original". */
        fun offered(d: androidx.appcompat.app.AlertDialog): Triple<Int?, Boolean, Boolean> {
            val root = d.window!!.decorView
            val chips = ExportPlan.qualities.mapNotNull { root.findNamed("export:q${it.first}") as Chip? }
            val texts = ArrayList<View>().also { root.findViewsWithText(it, "Original", View.FIND_VIEWS_WITH_TEXT) }
            d.dismiss()
            return Triple(chips.single { it.isChecked }.tag as Int?, chips.any { it.tag == ExportPlan.SOURCE }, texts.isNotEmpty())
        }
        val anew = Triple(ExportPlan.STANDARD, false, false); val asItWas = Triple(ExportPlan.SOURCE, true, true)
        assertEquals(anew, offered(export.ask(one)))
        assertEquals(anew, offered(export.askMany(listOf(one, two), false)!!))
        assertEquals("the other keeps its quality", asItWas, offered(export.askMany(listOf(one, plain), false)!!))
        assertEquals(asItWas, offered(export.askMany(listOf(plain, one), false)!!))
        assertEquals(asItWas, offered(export.ask(plain)))
        c.pause().stop().destroy()
    }
}
