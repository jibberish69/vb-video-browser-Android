package app.videobrowser.player.suggest

import android.Manifest
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import app.videobrowser.player.R
import app.videobrowser.player.ScreensTest
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.SuggestedActivity
import app.videobrowser.player.ui.SuggestedShelf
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** ✨ The Suggested shelf and screen (docs/ROADMAP-5.md §5.1, §5.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SuggestedScreensTest {
    private val app get() = SuggestRig.app
    private val v = SuggestRig.video(1); private val w = SuggestRig.video(2)
    private var open: ActivityController<SuggestedActivity>? = null

    @Before fun setUp() {
        SuggestRig.setUp()
        // Listed in the manifest by the lane that owns it; here either way.
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
            packageName = app.packageName
            name = SuggestedActivity::class.java.name
            theme = R.style.Theme_VBPlayer
        })
        Inbox.add(app, listOf(s(v, 0, 0.9), s(v, 20_000, 0.8), s(w, 0, 0.7)))
    }

    @After fun tearDown() {
        open?.let { runCatching { it.pause().stop().destroy() } }
        SuggestRig.tearDown()
    }

    private fun s(v: VideoRef, start: Long, score: Double) = Suggestion(v.key, start, start + 10_000, score, SuggestMath.WHY_LIVELY, System.currentTimeMillis())
    private fun host() = Robolectric.buildActivity(SuggestedActivity::class.java).also { open = it }.setup().get()
    private fun shelf(private: Boolean = false) = SuggestedShelf(host(), private).apply { refresh(listOf(v, w)) }

    /** The screen over [videos] (the phone's list, as Android gives it). */
    private fun screen(vararg videos: VideoRef): SuggestedActivity {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        ScreensTest.FakeMedia.reset()
        ScreensTest.FakeMedia.refs = videos.toList()
        Robolectric.setupContentProvider(ScreensTest.FakeMedia::class.java, "media")
        val a = host()
        repeat(200) { SuggestRig.idle(); if (a.window.decorView.findNamed("suggested:empty")?.let { (it as TextView).text != "Looking…" } != false) return a; Thread.sleep(10) }
        return a
    }

    @Test fun theShelfShowsThemWithTheirReasonsAndKeepsOrTurnsDown() {
        val sh = shelf()
        assertEquals(3, sh.count)
        assertEquals(View.VISIBLE, sh.visibility)
        assertTrue(sh.findNamed("suggest:card0")!!.contentDescription.toString().let { "video1" in it && "A lively part" in it })
        sh.findNamed("suggest:keep0")!!.performClick()
        assertEquals(2, sh.count)
        assertEquals(1, Store.clips(v.key).size)
        sh.findNamed("suggest:reject0")!!.performClick()
        assertEquals(1, sh.count)
        assertEquals(w.key, Inbox.all(app).single().key)
        sh.findNamed("suggest:reject0")!!.performClick()
        assertEquals("nothing left, nothing shown", View.GONE, sh.visibility)
    }

    @Test fun aTapPlaysThatPartOver() {
        shelf().findNamed("suggest:card0")!!.performClick()
        val i = shadowOf(open!!.get()).nextStartedActivity
        assertEquals(ComponentName(app, PlayerActivity::class.java), i.component)
        assertFalse(i.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
    }

    @Test fun hiddenInThePrivateAreaUnderEitherPinAndWhenTurnedOff() {
        Privacy.setPin("1234"); Privacy.setDecoyPin("9999")
        for (pin in listOf("1234", "9999")) {
            Privacy.lock(); assertTrue(Privacy.open(pin))
            val sh = shelf(private = true)
            assertEquals(0, sh.count); assertEquals(View.GONE, sh.visibility); assertEquals(0, sh.childCount)
        }
        Privacy.lock()
        SuggestGate.set(app, false)
        assertEquals(View.GONE, shelf().visibility)
    }

    @Test fun theScreenKeepsBySwipeAndAllOfOneVideo() {
        val a = screen(v, w)
        assertEquals(listOf(v.key, v.key, w.key), a.shownForTest().map { it.s.key })
        a.window.decorView.let { it.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(4000, View.MeasureSpec.EXACTLY)); it.layout(0, 0, 1080, 4000) }
        val all = a.window.decorView.findNamed("suggested:all0") as TextView
        assertEquals("✓ Keep all 2 from this video", all.text.toString())
        assertNull("once a video", a.window.decorView.findNamed("suggested:all1"))
        all.performClick()
        assertEquals(listOf(0L, 20_000L), Store.clips(v.key).map { it.start }.sorted())
        assertEquals(listOf(w.key), a.shownForTest().map { it.s.key })
        a.swiped(0, ItemTouchHelper.LEFT)
        assertTrue(a.shownForTest().isEmpty() && Store.clips(w.key).isEmpty())
        assertNotNull(a.window.decorView.findNamed("suggested:empty"))
    }

    @Test fun aSwipeRightKeepsAndAVideoHiddenMeanwhileGoesFromTheScreen() {
        val a = screen(v, w)
        a.swiped(1, ItemTouchHelper.RIGHT)
        assertEquals(listOf(20_000L), Store.clips(v.key).map { it.start })
        Store.setPrivate(listOf(v), true)
        SuggestRig.idle()
        assertEquals(listOf(w.key), a.shownForTest().map { it.s.key })
    }

    @Test fun videosInFoldersLeftOutOfTheLibraryAreOnNeither() {
        val left = v.copy(folder = "Work"); val seen = w.copy(folder = "Camera")
        Prefs.hiddenFolders = setOf("Work")
        val a = screen(left, seen)
        assertEquals(listOf(w.key), a.shownForTest().map { it.s.key })
        val sh = SuggestedShelf(a).apply { refresh(listOf(left, seen)) }
        assertEquals("the shelf and the screen agree", a.shownForTest().size, sh.count)
        // Shown again: they were only waiting.
        Prefs.hiddenFolders = emptySet()
        a.refresh(); sh.refresh(listOf(left, seen))
        assertEquals(3, a.shownForTest().size)
        assertEquals(3, sh.count)
    }

    @Test fun itDoesNotOpenForThePrivateAreaWhileThatIsLocked() {
        val c = Robolectric.buildActivity(SuggestedActivity::class.java, SuggestedActivity.intent(app).putExtra(PlayerActivity.EXTRA_PRIVATE, true)).also { open = it }
        assertTrue(c.create().start().get().isFinishing)
    }
}
