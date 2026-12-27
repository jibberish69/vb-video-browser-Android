package app.videobrowser.player.suggest

import android.view.View
import android.widget.TextView
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.clips.FakeFrames
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTasks
import app.videobrowser.player.ui.SuggestedActivity
import app.videobrowser.player.util.findNamed
import com.google.android.material.materialswitch.MaterialSwitch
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File

/** 🔒 The overnight look at private videos: off until turned on in the private area, and what it finds shows only there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class VaultSuggestTest {
    private val app get() = SuggestRig.app
    private val read = java.util.Collections.synchronizedList(ArrayList<String>())
    private val hidden = SuggestRig.video(1, name = "hidden.mp4"); private val public = SuggestRig.video(2, name = "public.mp4")
    private var open: ActivityController<SuggestedActivity>? = null

    @Before fun setUp() {
        SuggestRig.setUp(openGate = false)
        Privacy.setPin("2468")
        Privacy.setDecoyPin("1357")
        Privacy.lock()
        PrivacyShift.start(app)
        SuggestStep.start(app)
        Store.setPrivate(listOf(hidden), true)
        SuggestRig.idle()
        for (t in listOf(SuggestTask, VaultSuggestTask)) {
            t.allSeen = { true }
            t.pause = { Thread.sleep(2) }
            t.videos = { listOf(hidden, public) }
            t.frames = { _, r -> read += r.name; FakeFrames(level = FakeFrames.scenes(10_000, 25_000, 40_000, life = 12)) }
        }
    }

    @After fun tearDown() {
        open?.let { runCatching { it.pause().stop().destroy() } }
        SuggestRig.tearDown()
    }

    private fun found() = VaultInbox.all(app)
    private fun files(name: String) = File(app.filesDir, name).walk().filter { it.isFile }.map { it.name + it.readText() }.toList()

    @Test fun offUntilTurnedOnThenOnlyPrivateVideosAreLookedAtWhileLocked() {
        assertEquals("suggest-vault", VaultSuggestTask.id)
        assertEquals("only while charging and not in use", setOf(Need.CHARGING, Need.IDLE), VaultSuggestTask.needs)
        assertTrue("run with the night's other work", VaultSuggestTask in NightTasks.all)
        assertFalse(VaultSuggestTask.due(app, 0))
        assertFalse(SuggestRig.run(VaultSuggestTask))
        assertTrue("off: nothing is looked at", read.isEmpty())
        VaultSuggestTask.set(app, true)
        assertTrue(VaultSuggestTask.due(app, 0))
        assertFalse("locked", Privacy.unlocked)
        assertFalse(SuggestRig.run(VaultSuggestTask))
        assertEquals(listOf(hidden.name), read)
        assertTrue(found().isNotEmpty() && found().all { it.key == hidden.key })
        assertEquals("the scene changes are kept", listOf(10_000L, 25_000L, 40_000L), VaultInbox.scenes(app).found(hidden.key)!!.cuts)
        // Nothing of it on the public side.
        assertTrue(Inbox.all(app).isEmpty())
        assertTrue(Inbox.shown(app, listOf(hidden, public)).isEmpty())
        assertNull(Inbox.scenes(app).found(hidden.key))
        assertTrue("${files("scenes")}", files("scenes").isEmpty())
        // And the public look goes on leaving private ones alone.
        read.clear()
        SuggestRig.rate(SuggestRig.video(900, name = "rated.mp4"), 5)
        assertFalse(SuggestRig.run())
        assertEquals(listOf(public.name), read)
        // No PIN, no private area: nothing to look at.
        app.getSharedPreferences("prefs", 0).edit().remove("pinHash").remove("pinSalt").commit()
        assertFalse(Privacy.hasPin())
        assertFalse(VaultSuggestTask.due(app, 0))
    }

    @Test fun unhiddenHiddenDeletedOrRenamedMeanwhileLeavesNothingBehindOnTheWrongSide() {
        VaultSuggestTask.set(app, true)
        SuggestRig.run(VaultSuggestTask)
        // Renamed inside the private area: what was found goes along.
        val renamed = hidden.copy(name = "renamed.mp4")
        Store.relocate(hidden, renamed, private = true)
        SuggestRig.idle()
        assertTrue(found().isNotEmpty() && found().all { it.key == renamed.key })
        assertNotNull(VaultInbox.scenes(app).found(renamed.key))
        // Out of the private area: gone.
        Store.setPrivate(listOf(renamed), false)
        SuggestRig.idle()
        assertTrue(found().isEmpty())
        assertNull(VaultInbox.scenes(app).found(renamed.key))
        // Unhidden while it's being looked at.
        Store.setPrivate(listOf(renamed), true)
        SuggestRig.idle()
        VaultSuggestTask.videos = { listOf(renamed) }
        VaultSuggestTask.frames = { _, r -> Store.setPrivate(listOf(r), false); FakeFrames(level = FakeFrames.scenes(10_000, 25_000)) }
        SuggestRig.run(VaultSuggestTask)
        SuggestRig.idle()
        assertTrue(found().isEmpty())
        assertTrue("${files("scenes-vault")}", files("scenes-vault").isEmpty())
        assertTrue(Inbox.all(app).isEmpty())
    }

    @Test fun theSceneChangesAreMarkedWhenTheClipToolsOpen() {
        VaultSuggestTask.set(app, true)
        SuggestRig.run(VaultSuggestTask)
        assertNull(SceneFinder.known(hidden.uri, hidden.durationMs))
        SceneFinder.fromTheNight(app, hidden, hidden.durationMs)
        assertEquals(listOf(10_000L, 25_000L, 40_000L), SceneFinder.known(hidden.uri, hidden.durationMs))
        // A length too far off isn't the same video; one never looked at has none.
        SceneFinder.resetForTest()
        SceneFinder.fromTheNight(app, hidden, hidden.durationMs + 60_000)
        assertNull(SceneFinder.known(hidden.uri, hidden.durationMs + 60_000))
        SceneFinder.fromTheNight(app, public, public.durationMs)
        assertNull(SceneFinder.known(public.uri, public.durationMs))
    }

    private fun screen(): SuggestedActivity {
        val c = Robolectric.buildActivity(SuggestedActivity::class.java, SuggestedActivity.intent(app, private = true)).also { open = it }
        val a = c.setup().get()
        repeat(200) { SuggestRig.idle(); if (a.isFinishing || (a.window.decorView.findNamed("suggested:empty") as? TextView)?.text != "Looking…") return a; Thread.sleep(10) }
        return a
    }
    private fun night(a: SuggestedActivity) = a.window.decorView.findNamed("suggested:night") as MaterialSwitch
    private fun line(a: SuggestedActivity) = (a.window.decorView.findNamed("suggested:nightline") as TextView).text.toString()

    @Test fun theScreenNeedsTheRealPinAndKeepingThereTeachesNothingOutside() {
        // Locked: it doesn't open.
        assertTrue(screen().isFinishing)
        Privacy.unlock()
        val a = screen()
        assertFalse(night(a).isChecked)
        night(a).isChecked = true
        assertTrue(VaultSuggestTask.on(app))
        SuggestRig.run(VaultSuggestTask)
        // Left, it locks; opened again, it says how far the look got.
        open!!.pause().stop().destroy()
        Privacy.unlock()
        val again = screen()
        assertTrue(night(again).isChecked)
        assertTrue(line(again), line(again).contains("Looked through 1 of 1"))
        val shown = VaultInbox.shown(app, listOf(hidden, public))
        assertTrue(shown.isNotEmpty() && shown.all { it.video.key == hidden.key })
        val clip = VaultInbox.keep(app, shown[0])!!
        assertEquals(listOf(clip.id), Store.clips(hidden.key).map { it.id })
        assertTrue("private like its video", Store.allClips(private = false).isEmpty())
        VaultInbox.shown(app, listOf(hidden)).firstOrNull()?.let { VaultInbox.reject(app, it) }
        assertTrue("🧠 learns nothing from it", Taste.verdicts().isEmpty())
    }

    @Test fun underTheDecoyPinTheScreenIsAnEmptyAreasAndItsSwitchIsItsOwn() {
        VaultSuggestTask.set(app, true)
        SuggestRig.run(VaultSuggestTask)
        Privacy.unlock(decoy = true)
        val a = screen()
        assertFalse(a.isFinishing)
        assertFalse("the real switch doesn't show", night(a).isChecked)
        assertFalse(line(a), line(a).contains("Looked through"))
        assertEquals(View.VISIBLE, a.window.decorView.findNamed("suggested:empty")!!.visibility)
        night(a).isChecked = true
        night(a).isChecked = false
        assertTrue("the real one is as it was", VaultSuggestTask.on(app))
        assertTrue(found().isNotEmpty())
    }
}
