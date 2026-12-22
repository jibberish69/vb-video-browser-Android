package app.videobrowser.player.reel

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.ui.ReelDialog
import app.videobrowser.player.ui.WeeklyReelSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File

class ReelHost : AppCompatActivity() {
    var left = 0
    val reel = ReelDialog(this) { left++ }
    val weekly = WeeklyReelSettings(this)
}

/** 🎵 Beat reel from these, and ⚙ Weekly reel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReelDialogTest {
    private val app get() = ReelRig.app
    private lateinit var c: ActivityController<ReelHost>
    private val host get() = c.get()

    @Before fun setUp() {
        ReelRig.setUp()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
            name = ReelHost::class.java.name; packageName = app.packageName; theme = app.applicationInfo.theme.takeIf { it != 0 } ?: androidx.appcompat.R.style.Theme_AppCompat
        })
        c = Robolectric.buildActivity(ReelHost::class.java).setup()
    }
    @After fun tearDown() { runCatching { c.pause().stop().destroy() }; ReelRig.tearDown() }

    private fun ref(v: VideoRef) = ClipRef(v, Store.clips(v.key)[0])
    private fun said() = ShadowToast.getTextOfLatestToast()
    private fun edits(private: Boolean) = Store.edits(Store.Viewer(private, decoy = false))

    private fun askSong(d: AlertDialog, length: Int = 0) {
        d.listView.let { l: ListView -> l.performItemClick(null, length, length.toLong()) }
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); ReelRig.idle()
    }

    private fun answer(uri: String = ReelRig.SONG, to: ReelHost = host) {
        val i = shadowOf(host).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, i.action)
        assertTrue("only songs kept on the phone", i.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        shadowOf(to).receiveResult(i, Activity.RESULT_OK, Intent().setData(Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
    }

    private fun waitFor(what: String, f: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!f()) { ReelRig.idle(); Thread.sleep(5); check(System.nanoTime() < end) { "never: $what" } }
    }

    @Test fun pickedClipsBecomeAReelOpenedInTheTimeline() {
        val a = ReelRig.video("a.mp4", 0, stars = 2); val b = ReelRig.video("b.mp4", 0, stars = 5)
        val pc = ReelRig.video("pc.mp4", 0, uri = "vbstore:" + "cd".repeat(16))
        val d = host.reel.start(listOf(ref(a), ref(b), ref(pc)), private = false)!!
        askSong(d)
        assertEquals("told before the picker", 1, host.left)
        answer()
        waitFor("a reel") { edits(false).isNotEmpty() }
        val e: Edit = edits(false).single()
        assertEquals("the best first, none that is only on the PC", listOf("b.mp4", "a.mp4"), e.parts.map { it.video.name })
        assertTrue(ReelMath.isReel(e))
        ReelRig.idle()
        val next = shadowOf(host).nextStartedActivity
        assertEquals(ComponentName(app, TimelineActivity::class.java), next.component)
        assertEquals(e.id, next.getStringExtra("timelineEdit"))
    }

    @Test fun theDecoyAreaSaysWhatAnEmptyOneSays() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        Privacy.unlock()
        val picked = ref(secret)
        assertNull(host.reel.start(emptyList(), private = true)); val empty = said()
        assertEquals("No clips here yet", empty)
        Privacy.unlock(decoy = true); ShadowToast.reset()
        assertNull(host.reel.start(emptyList(), private = true)); assertEquals(empty, said())
        ShadowToast.reset()
        assertNull(host.reel.start(listOf(picked), private = true)); assertEquals(empty, said())
        Privacy.lock(); ShadowToast.reset()
        assertNull("nor on a public screen", host.reel.start(listOf(picked), private = false)); assertEquals(empty, said())
    }

    /** 🎭 Public clips picked with "show private clips" on: from the first question to the saved reel, the decoy PIN does all an empty real area does. */
    @Test fun publicPicksGoTheSameWayUnderTheDecoyPin() {
        fun go(open: () -> Unit): List<Any?> {
            c.pause().stop().destroy(); tearDown(); setUp()
            val a = ReelRig.video("a.mp4", 0, stars = 2); val b = ReelRig.video("b.mp4", 0)
            open(); ShadowToast.reset()
            val d = host.reel.start(listOf(ref(a), ref(b)), private = true)
            val said = mutableListOf<Any?>(d != null, said())
            if (d == null) return said
            said += shadowOf(d).title
            askSong(d); said += host.left; answer()
            waitFor("a reel") { edits(false).isNotEmpty() }
            ReelRig.idle()
            val e = edits(false).single(); val next = shadowOf(host).nextStartedActivity
            return said + listOf(e.name, e.parts.map { listOf(it.video.name, it.start, it.end) }, e.layers.music, said(), next.component,
                next.getStringExtra("timelineEdit") == e.id, next.extras!!.keySet().toSet(), File(app.filesDir, "beats").listFiles()?.size)
        }
        val empty = go { Privacy.unlock() }
        assertEquals(empty, go { ReelRig.video("secret.mp4", 0, private = true); Privacy.unlock(decoy = true) })
        assertEquals(true, empty[0])
    }

    @Test fun publicPicksAreMadeEvenIfTheAreaLocksMeanwhile() {
        val a = ReelRig.video("a.mp4", 0)
        Privacy.unlock()
        askSong(host.reel.start(listOf(ref(a)), private = true)!!)
        Privacy.lock(); answer()
        waitFor("a reel") { edits(false).isNotEmpty() }
    }

    @Test fun lockedUnderThePickerAPrivateReelDoesntEvenBegin() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        val heard = java.util.concurrent.atomic.AtomicInteger()
        AudioDecode.listen = { _, _, _, _ -> heard.incrementAndGet() }
        for (decoy in listOf(false, true)) {
            Privacy.unlock()
            val d = host.reel.start(listOf(ref(secret)), private = true)!!
            askSong(d)
            Privacy.lock(); if (decoy) Privacy.unlock(decoy = true)
            ShadowToast.reset(); answer()
            assertTrue("no Finding the beat", ShadowDialog.getLatestDialog() === d || !ShadowDialog.getLatestDialog().isShowing)
            repeat(30) { ReelRig.idle(); Thread.sleep(5) }
            assertEquals(0, heard.get()); assertNull(ShadowToast.getLatestToast())
            assertTrue("the song isn't held on to", app.contentResolver.persistedUriPermissions.isEmpty())
        }
    }

    @Test fun aPrivateReelStaysPrivateAndItsSongLeavesNoTrace() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        Privacy.unlock()
        askSong(host.reel.start(listOf(ref(secret)), private = true)!!); answer()
        waitFor("a reel") { edits(true).isNotEmpty() }
        assertTrue(edits(false).isEmpty())
        assertNull(File(app.filesDir, "beats").listFiles())
        // One hidden clip among others makes it private too.
        val a = ReelRig.video("a.mp4", 0)
        askSong(host.reel.start(listOf(ref(a), ref(secret)), private = true)!!); answer()
        waitFor("another") { edits(true).size == 2 }
        assertTrue(edits(false).isEmpty())
        assertNull(File(app.filesDir, "beats").listFiles())
        assertTrue(app.getSharedPreferences("prefs", 0).all.none { "Summer" in "${it.value}" })
    }

    @Test fun lockedWhileTheSongIsListenedToNothingIsMadeOrSaid() {
        val secret = ReelRig.video("secret.mp4", 0, private = true)
        Privacy.unlock()
        askSong(host.reel.start(listOf(ref(secret)), private = true)!!)
        val heard = java.util.concurrent.CountDownLatch(1); val ended = java.util.concurrent.CountDownLatch(1)
        AudioDecode.listen = { _, _, _, stop -> heard.countDown(); while (!stop()) Thread.sleep(2); ended.countDown() }
        answer(); waitFor("heard") { heard.count == 0L }
        val finding = ShadowDialog.getLatestDialog(); assertTrue(finding.isShowing)
        ShadowToast.reset(); Privacy.lock()
        waitFor("listening ends with the lock") { ended.count == 0L && !finding.isShowing }
        repeat(50) { ReelRig.idle(); Thread.sleep(5) }
        assertTrue(edits(true).isEmpty() && edits(false).isEmpty())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test fun aSongThatCantBeUsedIsSaid() {
        val a = ReelRig.video("a.mp4", 0)
        AudioDecode.listen = { _, _, _, _ -> throw java.io.IOException() }
        askSong(host.reel.start(listOf(ref(a)), private = false)!!); answer()
        waitFor("the word") { said() == "This song can't be used" }
        assertTrue(edits(false).isEmpty())
    }

    @Test fun thePickSurvivesTheScreenBeingMadeAgain() {
        val a = ReelRig.video("a.mp4", 0)
        askSong(host.reel.start(listOf(ref(a)), private = false)!!)
        val code = shadowOf(host).nextStartedActivityForResult.requestCode
        // Turned, and turned back, under the picker.
        repeat(2) {
            val state = Bundle(); c.pause().stop().saveInstanceState(state).destroy()
            c = Robolectric.buildActivity(ReelHost::class.java).create(state).start().restoreInstanceState(state).resume()
        }
        // The answer comes to the new screen, which has the old one's request.
        host.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, Intent().setData(Uri.parse(ReelRig.SONG)))
        waitFor("a reel") { edits(false).isNotEmpty() }
        assertEquals(listOf(a.name), edits(false).single().parts.map { it.video.name })
    }

    @Test fun beingMadeItCarriesOnWhenTheScreenIsMadeAgain() {
        val a = ReelRig.video("a.mp4", 0)
        val go = java.util.concurrent.CountDownLatch(1)
        AudioDecode.listen = { _, _, out, stop -> while (!stop() && go.count > 0) Thread.sleep(2); if (!stop()) Sounds().drums(120.0, 10.0).samples.let { out.feed(it, it.size) } }
        askSong(host.reel.start(listOf(ref(a)), private = false)!!); answer(); ReelRig.idle()
        val state = Bundle(); c.pause().stop().saveInstanceState(state).destroy()
        c = Robolectric.buildActivity(ReelHost::class.java).create(state).start().restoreInstanceState(state).resume()
        go.countDown()
        waitFor("a reel") { edits(false).isNotEmpty() }
        repeat(20) { ReelRig.idle(); Thread.sleep(5) }
        assertEquals("once", 1, edits(false).size)
    }

    @Test fun weeklyReelSettings() {
        assertFalse(ReelSettings.on(app))
        val d = host.weekly.show()
        assertEquals(listOf("Choose a song", "Length: 60 s"), (0 until d.listView.count).map { d.listView.getItemAtPosition(it) })
        d.listView.performItemClick(null, 0, 0); ReelRig.idle(); answer()
        assertTrue(ReelSettings.on(app))
        assertEquals(ReelRig.SONG, ReelSettings.song(app)); assertEquals("Summer hit", ReelSettings.songName(app))
        val again = host.weekly.show()
        assertEquals(listOf("Song: Summer hit", "Length: 60 s", "Turn off"), (0 until again.listView.count).map { again.listView.getItemAtPosition(it) })
        again.listView.performItemClick(null, 2, 2)
        assertFalse(ReelSettings.on(app)); assertEquals("Off.", ReelSettings.hint(app))
        assertEquals("a reset takes every setting", emptySet<String>(), setOf("reelOn", "reelSong", "reelSongName", "reelLength") - ReelSettings.KEYS.toSet())
    }
}
