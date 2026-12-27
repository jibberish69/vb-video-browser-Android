package app.videobrowser.player.offload

import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.UserTransferJob
import app.videobrowser.player.offload.GalleryFake.Companion.there
import app.videobrowser.player.offload.GalleryFake.Companion.trashed
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.offload.OffloadPc.Companion.until
import app.videobrowser.player.offload.OffloadRig.Companion.BIG
import app.videobrowser.player.offload.OffloadRig.Companion.bytes
import app.videobrowser.player.ui.FreeUpActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** 📦 The screen (docs/ROADMAP-5.md §13.1): nothing goes without the owner's word, twice, and the private area shows nothing of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class FreeUpActivityTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var r: OffloadRig
    private lateinit var pc: OffloadPc
    private lateinit var v: VideoRef
    private val a = bytes(BIG, 1)
    private val go = { false }
    private val open = ArrayList<ActivityController<*>>()

    @Before fun setUp() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        OffloadRig.fresh(app)
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply { packageName = app.packageName; name = FreeUpActivity::class.java.name; theme = R.style.Theme_VBPlayer })
        r = OffloadRig(tmp.newFolder()); pc = OffloadPc(r).start()
        v = GalleryFake.add(1, "Lake.mp4", a); Store.touch(v); Store.addClip(v, 1_000, 5_000, 1, 0, null)
        // What a tap starts runs on a thread here, as the transfer would.
        OffloadNow.alive = { true }
        OffloadNow.start = { c -> Thread { while (OffloadNow.run(c, go)) Unit }.apply { isDaemon = true }.start(); UserTransferJob.Companion.Started.JOB }
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
    }
    @After fun tearDown() { open.forEach { runCatching { it.pause().stop().destroy() } }; pc.stop(); r.stop() }

    private fun settle() { repeat(12) { OffloadRig.idle(); shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50)); Thread.sleep(25) } }
    private fun wait(f: () -> Boolean) = until(20_000) { settle(); f() }
    private fun screen(private: Boolean = false): FreeUpActivity = Robolectric.buildActivity(FreeUpActivity::class.java, FreeUpActivity.intent(r.c, private)).also { open += it }.setup().get().also { settle() }
    private fun FreeUpActivity.named(n: String): View? = window.decorView.findNamed(n)
    private fun texts(v: View): List<String> = listOfNotNull((v as? TextView)?.text?.toString()) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())
    private fun FreeUpActivity.says() = texts(window.decorView).joinToString("\n")
    private fun dialog() = ShadowDialog.getLatestDialog() as AlertDialog
    private fun message() = dialog().findViewById<TextView>(android.R.id.message)!!.text.toString()
    private fun yes() { dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick(); settle() }
    private fun entry() = r.entry(v)!!
    private fun copied() { r.hub.choose(listOf(v)); assertEquals(OffloadHub.End.DONE, r.hub.copy(go)) }

    @Test fun twoTapsAndTwoPlainWarningsThenItIsOnThePcOnly() {
        copied()
        val s = screen(); val id = entry().id
        assertTrue(there(v)); s.named("freeup:delete")!!.performClick()
        val m = message()
        assertTrue(m, "The only copy is then on VB Desk on DESKTOP-1" in m && "gone" in m && "Recently deleted for 30 days" in m && "Lake.mp4" in m)
        dialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick(); settle()
        assertTrue(there(v)); assertEquals(State.CHECKED, entry().state)
        s.named("freeup:delete")!!.performClick(); yes()
        wait { entry().state == State.MOVED }
        assertTrue(trashed(v)); wait { "Only on your PC" in s.says() }
        s.named("freeup:back:$id")!!.performClick()
        wait { entry().state == State.BACK && "still on your PC" in s.says() }
        s.named("freeup:pccopy:$id")!!.performClick(); yes()
        wait { id !in pc.disk && r.hub.index.drops().isEmpty() }
        assertNotNull(Store.get(v.key)); assertEquals(1, Store.clips(v.key).size)
    }

    @Test fun candidatesAreChosenOneByOneWithTheirPriceSaid() {
        // Sparse: 210 MB that take no room.
        val big = GalleryFake.add(2, "Big trip.mp4", ByteArray(0)).copy(size = 210_000_000)
        java.io.RandomAccessFile(GalleryFake.file(2), "rw").use { it.setLength(210_000_000) }
        Store.touch(big); Store.addClip(big, 1_000, 5_000, 1, 0, null)
        // Last opened long ago.
        val f = java.io.File(r.c.filesDir, "videos.json"); Store.saveNow()
        f.writeText(f.readText().replace(Regex("\"last\":\\d+"), "\"last\":1700000000000")); Store.resetForTest(); Store.init(r.c); until { Store.loaded }
        OffloadNow.start = { UserTransferJob.Companion.Started.JOB }
        val s = screen()
        assertTrue(s.says(), "Big trip.mp4" in s.says() && "Lake.mp4" !in s.says())
        s.named("freeup:choose")!!.performClick(); settle(); assertTrue("nothing picked, nothing done", r.hub.index.all().isEmpty())
        (s.named("freeup:pick:Big trip.mp4") as CheckBox).isChecked = true; settle()
        s.named("freeup:choose")!!.performClick()
        val m = message()
        assertTrue(m, "They stay on the phone until you delete them here" in m && "If that PC or its drive is lost or breaks, the videos are gone" in m)
        yes(); assertEquals(State.WAITING, r.entry(big)!!.state); assertTrue(OffloadNow.busy(OffloadNow.Ask.Copy))
        assertFalse("—" in s.says() + m)
    }

    @Test fun aDamagedOrLostOneIsSaidPlainlyAndStays() {
        copied(); r.hub.confirm(setOf(entry().id), go); r.hub.delete.trash(listOf(entry().id)); GalleryFake.delete(1)
        val id = entry().id
        pc.says[id] = "damaged"; pc.inventory()
        val s = screen(); assertTrue(s.says(), "is damaged. Nothing was deleted" in s.says())
        pc.disk.remove(id); pc.says[id] = "missing"; pc.inventory(); settle()
        assertTrue(s.says(), "can't find this video. Nothing was deleted" in s.says()); assertNotNull(Store.get(v.key))
        s.named("freeup:giveup:$id")!!.performClick(); assertTrue("with its clips" in message()); assertNotNull(Store.get(v.key)); yes()
        wait { Store.get(v.key) == null }
    }

    @Test fun aDeletionThatCannotBeDoneIsSaidAndTheOwnerMayStopWaiting() {
        copied(); val id = entry().id
        pc.says[id] = "away"; r.hub.keepOnPhone(id); r.hub.copy(go)
        val s = screen(); assertTrue(s.says(), "Still to be deleted on your PC" in s.says())
        s.named("freeup:quit:$id")!!.performClick(); assertTrue("A copy may stay on that drive" in message()); yes()
        wait { s.named("freeup:adrift") != null && r.hub.index.drops().isEmpty() }
        s.named("freeup:adrift:ok")!!.performClick(); wait { s.named("freeup:adrift") == null }
        assertTrue(there(v))
    }

    @Test fun thePrivateAreaSaysTheSameUnderBothPinsAndNamesNothing() {
        copied(); r.hub.confirm(setOf(entry().id), go); r.hub.delete.trash(listOf(entry().id))
        val said = listOf("1234", "9999").map { pin ->
            Privacy.lock(); Privacy.open(pin)
            val s = screen(private = true); assertFalse(s.isFinishing)
            s.says().also { open.removeLast().pause().stop().destroy(); assertFalse("Lake" in it) }
        }
        assertEquals(said[0], said[1]); assertTrue(FreeUpActivity.NOTHING in said[0])
        // One hidden after all while it was only on the PC: the real area can take it back, the other shows nothing.
        Store.setPrivate(listOf(v.asStored(entry().id)), true)
        assertFalse("not outside either", "Lake" in screen().says())
        Privacy.lock(); Privacy.open("9999"); assertEquals(said[1], screen(private = true).says())
        Privacy.lock(); Privacy.open("1234"); val s = screen(private = true)
        s.named("freeup:back:${r.hub.index.all().single().id}")!!.performClick()
        wait { Store.get(v.key)!!.ref.uri.startsWith("file:") }
    }

    @Test fun lockedItShowsNothing() { Privacy.lock(); assertTrue(screen(private = true).isFinishing) }

    @Test fun withoutAPcItAsksForOne() {
        r.store = null
        val s = screen(); assertNotNull(s.named("freeup:pc")); assertNull(s.named("freeup:choose"))
    }
}
