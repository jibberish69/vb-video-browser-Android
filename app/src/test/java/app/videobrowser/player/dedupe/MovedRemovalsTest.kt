package app.videobrowser.player.dedupe

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.data.Store
import app.videobrowser.player.dedupe.CopiesRig.app
import app.videobrowser.player.dedupe.CopiesRig.video
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.Walkthroughs
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

/** ✂ An open player's own list of parts to remove never writes over what was moved or added meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class MovedRemovalsTest {
    private val big = video(1, "Trip.mp4", 3840, 2160)
    private val small = video(2, "Trip small.mp4", 1280, 720)
    private var open: ActivityController<PlayerActivity>? = null

    @Before fun setUp() {
        CopiesRig.setUp()
        app.getSharedPreferences("prefs", 0).edit().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        Walkthroughs.stop()
    }

    @After fun tearDown() {
        runCatching { open?.pause()?.stop()?.destroy() }
        PlayQueue.resetForTest()
        CopiesRig.tearDown()
    }

    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    private fun panel(v: app.videobrowser.player.data.VideoRef): ClipPanel {
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intent(app, listOf(v))).also { open = it }
        val a = c.setup().get(); idle()
        val t = a.tiles.single(); t.player.pause(); a.onClips(t); idle()
        return all(a.window.decorView).filterIsInstance<ClipPanel>().single()
    }

    private fun ClipPanel.remove(a: Long, b: Long) { setMarksForTest(a, b); findNamed("clip:remove")!!.performClick(); idle() }

    @Test fun onTheCopyItDoesntBringBackWhatMoved() {
        val p = panel(small)
        p.remove(1_000, 2_000)
        Store.mergeInto(small, big, 0)
        p.remove(5_000, 6_000)
        assertEquals(listOf(5_000L..6_000L), Store.removals(small.key)); assertEquals(listOf(1_000L..2_000L), Store.removals(big.key))
        assertEquals(listOf(5_000L..6_000L), p.removalsForTest())
        p.findNamed("clip:removeUndo")!!.performClick(); idle()
        assertTrue(Store.removals(small.key).isEmpty())
    }

    @Test fun onTheOriginalItKeepsWhatCame() {
        Store.setRemovals(small, listOf(1_000L..2_000L))
        val p = panel(big)
        p.remove(8_000, 9_000)
        Store.mergeInto(small, big, 0)
        p.remove(5_000, 6_000)
        assertEquals(setOf(1_000L..2_000L, 5_000L..6_000L, 8_000L..9_000L), Store.removals(big.key).toSet())
        p.findNamed("clip:removeUndo")!!.performClick(); idle()
        assertEquals(setOf(1_000L..2_000L, 8_000L..9_000L), Store.removals(big.key).toSet())
    }
}
