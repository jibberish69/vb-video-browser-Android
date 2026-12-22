package app.videobrowser.player.drone

import app.videobrowser.player.R
import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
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
        DroneRig.srt("DJI_0042.SRT"); File(DroneRig.card, "DJI_0042.LRF").writeBytes(DroneKit.mp4(durationMs = 90_040)); File(DroneRig.card, "DJI_0043.LRF").writeText("another")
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

    /** DJI starts its numbers again on each card: the same name on another one is another flight. */
    @Test fun anotherFlightsFilesAreNotTakenForIts() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.hide(v)
        DroneRig.srt("DJI_0042.SRT", 40); File(DroneRig.card, "DJI_0042.LRF").writeBytes(DroneKit.mp4(durationMs = 40_000))
        DroneRig.unlock()
        assertTrue("${DroneSiblings.list(app)}", DroneSiblings.list(app).isEmpty())
        // Two hidden videos of that name: it goes with the one it fits.
        val w = DroneRig.video("DJI_0042.MP4", 40_000); DroneRig.hide(w)
        assertEquals(listOf(w, w), DroneSiblings.list(app).map { it.video })
    }

    @Test fun aHiddenVideoRenamedKeepsWhatItLeft() {
        val v = hidden()
        val to = v.copy(name = "Lake.mp4")
        Store.relocate(v, to, true); DroneRig.settle(); DroneRig.unlock()
        assertEquals(setOf("DJI_0042.SRT" to to, "DJI_0042.LRF" to to), DroneSiblings.list(app).map { it.name to it.video }.toSet())
        // Renamed first and hidden after.
        val x = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT")
        val y = x.copy(name = "Hills.mp4")
        Store.relocate(x, y, false); DroneRig.settle(); DroneRig.hide(y)
        assertTrue(DroneSiblings.list(app).any { it.name == "DJI_0050.SRT" && it.video == y })
    }

    /** A folder that deletes a file and then says it couldn't: what is in the vault is all there is of it. */
    @Test fun theOnlyCopyIsNeverDropped() {
        hidden(); DroneRig.unlock()
        DroneSiblings.remover = { _, u -> File(u.path!!).delete(); false }
        val s = DroneSiblings.list(app).first { it.kind == Kind.SRT }
        DroneSiblings.moveIntoVault(app, s)
        assertEquals(listOf(s.name), DroneSiblings.kept(app).map { it.name })
        // Or leaves half of it.
        DroneSiblings.remover = { _, u -> File(u.path!!).let { it.writeBytes(it.readBytes().copyOf(10)) }; throw IllegalStateException() }
        val l = DroneSiblings.list(app).first { it.kind == Kind.LRF }
        assertNotNull(DroneSiblings.moveIntoVault(app, l))
        assertEquals(2, DroneSiblings.kept(app).size)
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
        hidden(); DroneRig.video("DJI_0042.MOV", 40_000); DroneRig.unlock()
        assertTrue("it's another flight", DroneSiblings.list(app).all { it.proven && !it.shared })
        DroneRig.video("DJI_0042.MOV")
        assertTrue(DroneSiblings.list(app).all { it.shared && !it.proven })
    }

    /** Only its name says it's the video's: it can be moved, and put back, but isn't offered for deletion. */
    @Test fun whatCantBeCheckedIsNeverDeleted() {
        val v = hidden()
        DroneRig.srt("DJI_0042.SRT", text = "not a flight at all"); DroneRig.unlock()
        val s = DroneSiblings.list(app).first { it.kind == Kind.SRT }
        assertEquals(v, s.video); assertFalse(s.proven); assertTrue(DroneSiblings.list(app).first { it.kind == Kind.LRF }.proven)
        assertNotNull(DroneSiblings.delete(app, s))
        assertTrue(File(DroneRig.card, s.name).exists())
        val said = dialog { DroneSiblings.show(it, NoActions) }!!
        assertEquals(said, 2, said.lines().count { it == "Move into the vault" })
        assertEquals("the other one's only", 1, said.lines().count { it == "Delete" })
        assertNull(DroneSiblings.moveIntoVault(app, s))
        assertFalse(DroneSiblings.kept(app).single().proven)
    }

    @Test fun whereAFileIsIsSaid() {
        hidden(); DroneRig.unlock()
        val lister = DroneFiles.lister
        DroneFiles.lister = { c, u -> lister(c, u)!!.map { it.copy(folder = "101MEDIA") } }
        val said = dialog { DroneSiblings.show(it, NoActions) }!!
        assertTrue(said, "In 101MEDIA." in said)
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

    private fun settings(): DroneSettingsActivity {
        org.robolectric.Shadows.shadowOf(app.packageManager).addOrUpdateActivity(android.content.pm.ActivityInfo().apply {
            packageName = app.packageName; name = DroneSettingsActivity::class.java.name; theme = R.style.Theme_VBPlayer
        })
        return Robolectric.buildActivity(DroneSettingsActivity::class.java).setup().get()
    }

    @Test fun aVideoHiddenSinceIsNoLongerShown() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        DroneRig.run()
        val a = settings()
        a.showWaiting(FlightTask.proposals(app, listOf(v)))
        assertTrue("DJI_0042" in words(a.window.decorView))
        DroneRig.hide(v)
        assertFalse("DJI_0042" in words(a.window.decorView))
        a.showWaiting(listOf(FlightTask.Proposal(v, 0L..20_000L)))
        assertFalse("found before it was hidden, shown after", "DJI_0042" in words(a.window.decorView))
    }

    /** How long "Looking…" stays says nothing of private videos: they are looked at after it's gone. */
    @Test fun lookNowIsDoneBeforeThePrivateHalf() {
        val v = DroneRig.video("DJI_0042.MP4"); DroneRig.srt("DJI_0042.SRT")
        val p = DroneRig.video("DJI_0050.MP4"); DroneRig.srt("DJI_0050.SRT"); DroneRig.hide(p)
        val go = java.util.concurrent.CountDownLatch(1)
        val lister = DroneFiles.lister
        var calls = 0
        DroneFiles.lister = { c, u -> if (++calls > 1) go.await(20, java.util.concurrent.TimeUnit.SECONDS); lister(c, u) }
        var done = 0
        FlightTask.now(app) { done++ }
        fun waitFor(n: Int) { val until = System.currentTimeMillis() + 15_000; while (done < n && System.currentTimeMillis() < until) { DroneRig.settle(); Thread.sleep(5) } }
        waitFor(1)
        assertEquals(1, done)
        assertEquals("the public ones are", 180, FlightStore.flight(app, v, DroneRig.PUBLIC)?.size)
        assertNull("the private ones wait", FlightStore.flight(app, p, DroneRig.PRIVATE))
        go.countDown(); FlightTask.awaitForTest(); DroneRig.settle()
        assertEquals(180, FlightStore.flight(app, p, DroneRig.PRIVATE)?.size)
    }

    @Test fun settingsAskAndSetTheMainPart() {
        DronePrefs.setOn(app, false)
        val a = settings()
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
