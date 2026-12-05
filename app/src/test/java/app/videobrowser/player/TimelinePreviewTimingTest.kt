package app.videobrowser.player

import android.app.Application
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimelinePreviewTimingTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Before fun setup() {
        Prefs.init(app)
        Privacy.resetForTest()
        Store.resetForTest()
        Store.init(app)
    }

    @After fun cleanup() { Store.resetForTest(); Privacy.resetForTest() }

    private fun edit(blend: Boolean): Edit = Edit("timing", "Timing", listOf(
        EditPart(VideoRef("content://fixture/1", "One.mp4", 0), 1000, 5000),
        EditPart(VideoRef("content://fixture/2", "Two.mp4", 0), 1000, 5000, speed = 2f),
        EditPart(VideoRef("content://fixture/3", "Three.mp4", 0), 2000, 5000),
    ), blend = blend, fadeMs = 1000)

    private fun checkTimeline(blend: Boolean, expectedSeconds: String, thirdStarts: Long, widths: List<Float>) {
        val edit = Store.saveEdit(edit(blend))
        val controller = Robolectric.buildActivity(TimelineActivity::class.java, TimelineActivity.intent(app, editId = edit.id)).setup()
        try {
            val activity = controller.get()
            val root = activity.window.decorView
            val summary = root.findNamed("timeline:summary") as TextView
            assertTrue(summary.text.toString(), summary.text.endsWith(expectedSeconds))
            val strip = root.findNamed("timeline:strip") as LinearLayout
            assertEquals(widths, (0 until strip.childCount).map { (strip.getChildAt(it).layoutParams as LinearLayout.LayoutParams).weight })
            strip.getChildAt(2).performClick()
            val launched = shadowOf(activity).nextStartedActivity
            assertEquals(edit.id, launched.getStringExtra(PlayerActivity.EXTRA_EDIT))
            assertEquals("tap seeks to the displayed clip's position after joins and speed", thirdStarts, launched.getLongExtra(PlayerActivity.EXTRA_EDIT_AT, -1))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun blendedStripUsesOverlapTimesAtEachClipsSpeed() =
        checkTimeline(blend = true, expectedSeconds = "0:07", thirdStarts = 4000, widths = listOf(3000f, 1000f, 3000f))

    @Test fun fadesThroughBlackKeepFullClipDurations() =
        checkTimeline(blend = false, expectedSeconds = "0:09", thirdStarts = 6000, widths = listOf(4000f, 2000f, 3000f))
}
