package app.videobrowser.player

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.suggest.Inbox
import app.videobrowser.player.suggest.SuggestMath
import app.videobrowser.player.suggest.SuggestRig
import app.videobrowser.player.suggest.Suggestion
import app.videobrowser.player.ui.LibraryPanel
import app.videobrowser.player.ui.MainActivity
import app.videobrowser.player.ui.PrivateActivity
import app.videobrowser.player.ui.SuggestedActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowDialog

/** 🚪 Where wave 2's features are opened from (docs/ROADMAP-5.md §14.5, Z2): 📺 Play on TV and ✨ Suggested. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class Wave2EntriesTest {
    private val app get() = SuggestRig.app
    private val v = SuggestRig.video(1)
    private val controllers = mutableListOf<ActivityController<*>>()

    @Before fun setUp() {
        SuggestRig.setUp()
        app.getSharedPreferences("prefs", 0).edit().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        ScreensTest.FakeMedia.reset()
        ScreensTest.FakeMedia.refs = listOf(v)
        Robolectric.setupContentProvider(ScreensTest.FakeMedia::class.java, "media")
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        SuggestRig.tearDown()
    }

    private fun <T : Activity> open(c: ActivityController<T>): T { controllers += c; return c.setup().get().also { idle() } }
    private fun idle(rounds: Int = 30) = repeat(rounds) { SuggestRig.idle(); Thread.sleep(10) }
    private fun panel(v: View): LibraryPanel? = v as? LibraryPanel ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { panel(g.getChildAt(it)) } }

    private fun grid(v: View): RecyclerView? = v as? RecyclerView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { grid(g.getChildAt(it)) } }

    @Test fun theLibraryPlaysPickedVideosOnATv() {
        val a = open(Robolectric.buildActivity(MainActivity::class.java))
        val p = panel(a.window.decorView)!!
        p.selectForTest(listOf(v))
        p.selectionMenu(p); idle(3)
        val row = ShadowDialog.getLatestDialog()!!.window!!.decorView.findNamed("sheet:${LibraryPanel.MENU_TV}")
        assertNotNull("in the menu of the picked videos", row)
        ShadowDialog.reset()
        p.onSelectionAction(LibraryPanel.MENU_TV); idle(3)
        assertNotNull("no TV is there: it says how", ShadowDialog.getLatestDialog())
    }

    @Test fun thePlayersMenuAndThePickedClipsHaveItToo() {
        val player = open(Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))))
        val t = player.tiles[0]
        player.onMore(t, t); idle(3)
        assertTrue(player.morePanelLabels().toString(), player.morePanelLabels().any { it.startsWith("Play on TV") })
        ShadowDialog.reset()
        player.onMoreItem(t, 82, t); idle(3)
        assertNotNull(ShadowDialog.getLatestDialog())
        player.finish()

        Store.addClip(v, 1_000, 5_000, 1, 4, null)
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        val root = clips.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2000)
        grid(root)!!.getChildAt(0).performLongClick(); idle(3)
        ShadowDialog.reset()
        root.findNamed("clips:picktv")!!.performClick(); idle(3)
        assertNotNull(ShadowDialog.getLatestDialog())
    }

    @Test fun suggestedIsOnTheLibrarysHomeAndInClipsAndThePrivateAreaHasItsOwn() {
        Inbox.add(app, listOf(Suggestion(v.key, 0, 10_000, 0.9, SuggestMath.WHY_LIVELY, System.currentTimeMillis())))
        val a = open(Robolectric.buildActivity(MainActivity::class.java))
        val shelf = a.window.decorView.findNamed("lib:suggested")
        assertEquals(View.VISIBLE, shelf?.visibility)
        assertTrue("its bar shows with nothing else on it", shelf!!.parent.let { (it as View).visibility == View.VISIBLE })
        val clips = open(Robolectric.buildActivity(ClipsActivity::class.java))
        shadowOf(app).clearNextStartedActivities()
        clips.window.decorView.findNamed("clips:suggested")!!.performClick()
        assertEquals(SuggestedActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)

        Privacy.setPin("2468"); Privacy.setDecoyPin("1357")
        for (pin in listOf("2468", "1357")) {
            assertTrue(Privacy.open(pin))
            val private = open(Robolectric.buildActivity(PrivateActivity::class.java))
            assertNull(private.window.decorView.findNamed("lib:suggested"))
            // Its button there opens the private area's own, alike under both PINs, and nothing public is in it.
            shadowOf(app).clearNextStartedActivities()
            open(Robolectric.buildActivity(ClipsActivity::class.java, Intent(app, ClipsActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true))).window.decorView.findNamed("clips:suggested")!!.performClick()
            val to = shadowOf(app).nextStartedActivity
            assertEquals(SuggestedActivity::class.java.name, to.component!!.className)
            assertTrue(to.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false))
            val s = open(Robolectric.buildActivity(SuggestedActivity::class.java, to))
            repeat(20) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(5) }
            assertTrue(s.shownForTest().isEmpty())
            controllers.takeLast(3).forEach { c -> runCatching { c.pause().stop().destroy() } }
            Privacy.lock()
        }
    }
}
