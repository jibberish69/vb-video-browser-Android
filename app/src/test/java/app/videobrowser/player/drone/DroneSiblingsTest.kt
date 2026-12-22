package app.videobrowser.player.drone

import app.videobrowser.player.R
import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.drone.DroneSiblings.Kind
import app.videobrowser.player.ui.DroneSettingsActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** 🔒 What a hidden drone video leaves outside, listed only in the real private area (docs/ROADMAP-5.md §6.11). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DroneSiblingsTest {
    private val app get() = DroneRig.app
    @Before fun setUp() = DroneRig.setUp()
    @After fun tearDown() { DroneRig.tearDown(); ShadowDialog.reset() }

    private fun hidden(): VideoRef {
        val v = DroneRig.video("DJI_0042.MP4")
        DroneRig.srt("DJI_0042.SRT"); File(DroneRig.card, "DJI_0042.LRF").writeText("low"); File(DroneRig.card, "DJI_0043.LRF").writeText("another")
        DroneRig.hide(v)
        return v
    }

    @Test fun listedOnlyInTheRealPrivateArea() {
        hidden()
        assertTrue("locked", DroneSiblings.list(app).isEmpty())
        DroneRig.unlock(decoy = true)
        assertTrue("the decoy PIN", DroneSiblings.list(app).isEmpty())
        Privacy.lock(); DroneRig.unlock()
        assertEquals(setOf("DJI_0042.SRT" to Kind.SRT, "DJI_0042.LRF" to Kind.LRF), DroneSiblings.list(app).map { it.name to it.kind }.toSet())
    }

    @Test fun theAlbumsCopyToo() {
        val v = DroneRig.video("DJI_20261220143005_0042_D.MP4")
        val copy = DroneRig.video("dji_fly_20261220_143005_42_1765800000000_video.mp4")
        DroneRig.video("dji_fly_20261220_143205_43_1765800000000_video.mp4")
        DroneRig.hide(v); DroneRig.unlock()
        assertEquals(listOf(copy), DroneSiblings.list(app).map { it.ref })
        // A name without a time: by when the file says it was filmed.
        val n = DroneRig.video("DJI_0050.MP4", bytes = DroneKit.mp4(createdMs = 1_797_777_005_000))
        val c = DroneRig.video("dji_fly_20261220_143005_50_1765800000000_video.mp4")
        DroneRig.hide(n)
        assertTrue(c in DroneSiblings.list(app).map { it.ref })
        // The copy hidden as well: nothing left to say.
        DroneRig.hide(copy); DroneRig.hide(c)
        assertTrue(DroneSiblings.list(app).isEmpty())
    }

    @Test fun aNameAPublicVideoHasTooIsSaid() {
        hidden(); DroneRig.video("DJI_0042.MOV"); DroneRig.unlock()
        assertTrue(DroneSiblings.list(app).all { it.shared })
    }

    @Test fun movedIntoTheVaultAndItsFlightKept() {
        val v = hidden(); DroneRig.unlock()
        val s = DroneSiblings.list(app).first { it.kind == Kind.SRT }
        val text = File(DroneRig.card, s.name).readText()
        assertNull(DroneSiblings.moveIntoVault(app, s))
        assertFalse(File(DroneRig.card, s.name).exists())
        assertEquals("read before it went", 180, FlightStore.flight(app, v, DroneRig.PRIVATE)!!.size)
        val k = DroneSiblings.kept(app).single()
        assertEquals(s.name to text.length.toLong(), k.name to k.size)
        Privacy.lock(); DroneRig.unlock(decoy = true)
        assertTrue(DroneSiblings.kept(app).isEmpty()); assertFalse(DroneSiblings.deleteKept(k))
        Privacy.lock(); DroneRig.unlock()
        assertTrue(DroneSiblings.deleteKept(k)); assertTrue(DroneSiblings.kept(app).isEmpty())
    }

    @Test fun whatAndroidWontRemoveStaysWhereItIs() {
        hidden(); DroneRig.unlock()
        DroneSiblings.remover = { _, _ -> throw SecurityException() }
        val s = DroneSiblings.list(app).first()
        assertNotNull(DroneSiblings.moveIntoVault(app, s))
        assertNotNull(DroneSiblings.delete(app, s))
        assertTrue(File(DroneRig.card, s.name).exists())
        assertTrue("no second copy", DroneSiblings.kept(app).isEmpty())
    }

    @Test fun nothingIsDoneOnceLocked() {
        hidden(); DroneRig.unlock()
        val s = DroneSiblings.list(app).first()
        Privacy.lock()
        assertNotNull(DroneSiblings.delete(app, s)); assertNotNull(DroneSiblings.moveIntoVault(app, s))
        assertTrue(File(DroneRig.card, s.name).exists())
    }

    /* ---------- the list ---------- */

    private object NoActions : DroneSiblings.Actions { override fun hide(copies: List<VideoRef>) {}; override fun delete(copies: List<VideoRef>) {} }
    private fun words(v: android.view.View): String = when (v) {
        is android.widget.TextView -> v.text.toString() + "\n"
        is android.view.ViewGroup -> (0 until v.childCount).joinToString("") { words(v.getChildAt(it)) }
        else -> ""
    }
    private fun dialog(f: (android.app.Activity) -> Unit): String? {
        ShadowDialog.reset()
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).also { it.get().setTheme(R.style.Theme_VBPlayer) }.setup().get()
        f(a); DroneSiblings.awaitForTest(); DroneRig.settle()
        return ShadowDialog.getLatestDialog()?.let { words(it.window!!.decorView) }
    }

    @Test fun theDecoySeesWhatAnEmptyAreaShows() {
        DroneRig.unlock(); val empty = dialog { DroneSiblings.show(it, NoActions) }
        assertTrue(empty!!, "Nothing to do" in empty)
        hidden()
        val real = dialog { DroneSiblings.show(it, NoActions) }!!
        assertTrue(real, "DJI_0042.SRT" in real && "Move into the vault" in real)
        Privacy.lock(); DroneRig.unlock(decoy = true)
        assertEquals(empty, dialog { DroneSiblings.show(it, NoActions) })
        assertNull("never offered there", dialog { DroneSiblings.offer(it, NoActions) })
    }

    @Test fun offeredOnceForEachThing() {
        hidden(); DroneRig.unlock()
        assertNotNull(dialog { DroneSiblings.offer(it, NoActions) })
        assertNull(dialog { DroneSiblings.offer(it, NoActions) })
    }

    /* ---------- Settings ---------- */

    @Test fun settingsAskAndSetTheMainPart() {
        DronePrefs.setOn(app, false)
        org.robolectric.Shadows.shadowOf(app.packageManager).addOrUpdateActivity(android.content.pm.ActivityInfo().apply {
            packageName = app.packageName; name = DroneSettingsActivity::class.java.name; theme = R.style.Theme_VBPlayer
        })
        val a = Robolectric.buildActivity(DroneSettingsActivity::class.java).setup().get()
        fun tap(n: String) { a.window.decorView.findNamed(n)!!.performClick(); FlightTask.awaitForTest(); DroneRig.settle() }
        assertNull("off: nothing more is shown", a.window.decorView.findNamed("drone:folder"))
        tap("drone:on")
        val ask = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); repeat(3) { DroneRig.settle(); FlightTask.awaitForTest() }
        assertEquals(DronePrefs.Skip.ALWAYS, DronePrefs.skip(app))
        assertNotNull(MainPart.of(v.key))
        assertNotNull(a.window.decorView.findNamed("drone:folder"))
    }
}
