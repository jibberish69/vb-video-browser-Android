package app.videobrowser.player

import android.app.Application
import android.content.DialogInterface
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.clips.TrimBar
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.Walkthroughs
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration

/** UI wiring and delayed callbacks, separate from the selection arithmetic tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class ClipSelectionWorkflow47Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<PlayerActivity>>()

    @Before fun setup() {
        Privacy.resetForTest()
        Store.resetForTest()
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear()
            .putBoolean("helpSeen", true).putBoolean("tips", false)
            .putLong("seenVersion", Long.MAX_VALUE).commit()
        Prefs.askMainPart = false
        Prefs.compactClips = false
        Store.init(app)
        Walkthroughs.stop()
    }

    @After fun cleanup() {
        ShadowDialog.getShownDialogs().forEach { runCatching { it.dismiss() } }
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        Store.resetForTest()
        Privacy.resetForTest()
        Exports.resetForTest()
        PlayQueue.resetForTest()
    }

    // A deliberately unavailable source retains its supplied metadata, as in ScreensTest.longRef.
    private fun source(name: String = "Selection.mp4", duration: Long = 10_000) =
        VideoRef(Uri.fromFile(File(app.cacheDir, "missing-$name")).toString(), name,
            size = 1000, durationMs = duration, width = 1920, height = 1080)

    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun all(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()

    private data class Screen(val activity: PlayerActivity, val tile: VideoTile, val panel: ClipPanel)

    private fun open(ref: VideoRef = source(), private: Boolean = false): Screen {
        val intent = PlayerActivity.intent(app, listOf(ref)).putExtra(PlayerActivity.EXTRA_PRIVATE, private)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).also { controllers += it }
        val activity = controller.setup().get()
        idle()
        val tile = activity.tiles.single()
        tile.player.pause()
        activity.onClips(tile)
        idle()
        val panel = all(activity.window.decorView).filterIsInstance<ClipPanel>().single()
        assertEquals(View.VISIBLE, panel.visibility)
        return Screen(activity, tile, panel)
    }

    private fun latest() = ShadowDialog.getLatestDialog() as AlertDialog

    private fun setMarks(panel: ClipPanel, start: Long, end: Long) {
        panel.findNamed("clip:timeA")!!.performClick()
        idle()
        val dialog = latest()
        (dialog.window!!.decorView.findNamed("times:start") as EditText).setText(Format.exact(start))
        (dialog.window!!.decorView.findNamed("times:end") as EditText).setText(Format.exact(end))
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertFalse(dialog.isShowing)
        assertEquals(start to end, panel.marks())
    }

    private fun select(dialog: AlertDialog, label: String) {
        val adapter = dialog.listView.adapter
        val index = (0 until adapter.count).firstOrNull { adapter.getItem(it).toString().startsWith(label) }
            ?: throw AssertionError("No menu item '$label': ${(0 until adapter.count).map { adapter.getItem(it) }}")
        shadowOf(dialog.listView).performItemClick(index)
        idle()
    }

    private fun action(panel: ClipPanel, label: String) {
        panel.findNamed("clip:selectionTools")!!.performClick()
        idle()
        select(latest(), label)
    }

    private fun valueDialog(panel: ClipPanel, anchor: String = "Keep A fixed"): AlertDialog {
        action(panel, "Set exact selection length")
        select(latest(), anchor)
        return latest().also { assertNotNull(it.window!!.decorView.findNamed("selection:value")) }
    }

    private fun applyValue(dialog: AlertDialog, value: String) {
        (dialog.window!!.decorView.findNamed("selection:value") as EditText).setText(value)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
    }

    @Test fun lockingLengthLetsAFastDragMoveBothHandlesAndUndoRedoRestoreTheRange() {
        val screen = open()
        setMarks(screen.panel, 1000, 2000)
        action(screen.panel, "Lock length")
        val bar = all(screen.panel).filterIsInstance<TrimBar>().first()
        assertTrue(bar.moveTogether)
        assertTrue("the actual strip is laid out", bar.width > bar.dp(28))
        val left = bar.dp(14).toFloat()
        val right = bar.width - left
        fun x(ms: Long) = left + (right - left) * ms / 10_000f
        val down = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN to 1000L, MotionEvent.ACTION_MOVE to 5000L, MotionEvent.ACTION_UP to 5000L)
            .forEachIndexed { index, (action, ms) ->
                val event = MotionEvent.obtain(down, down + index * 20L, action, x(ms), bar.dp(20).toFloat(), 0)
                try { bar.dispatchTouchEvent(event) } finally { event.recycle() }
            }
        idle()
        val moved = screen.panel.marks()
        assertEquals("one fast move follows the finger", 5000.0, moved.first.toDouble(), 3.0)
        assertEquals(1000L, moved.second - moved.first)
        action(screen.panel, "Undo mark change")
        assertEquals(1000L to 2000L, screen.panel.marks())
        action(screen.panel, "Redo mark change")
        assertEquals(moved, screen.panel.marks())
    }

    @Test fun saveAndAdvanceKeepsTheSelectionFramingAndChosenCategory() {
        val ref = source()
        val screen = open(ref)
        setMarks(screen.panel, 1250, 2750)
        screen.tile.presetZoom(Zoom(2f, .4f, .5f))
        idle()
        val zoom = screen.tile.currentZoom()
        assertEquals(2f, zoom.s, .01f)
        screen.panel.findNamed("clip:category")!!.performClick()
        idle()
        val tags = latest()
        (tags.window!!.decorView.findNamed("tag:new") as EditText).setText("Keep, rehearsal")
        tags.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        action(screen.panel, "Save clip and select the next range")
        val clip = Store.clips(ref.key).single()
        assertEquals(1250L to 2750L, clip.start to clip.end)
        assertEquals(setOf("keep", "rehearsal"), clip.tags.toSet())
        assertEquals(zoom, clip.zoom)
        assertEquals(2750L to 4250L, screen.panel.marks())
    }

    @Test fun dividingThroughTheDialogCoversEveryMillisecondAndDoesNotDuplicateSavedRanges() {
        val ref = source()
        val screen = open(ref)
        setMarks(screen.panel, 1000, 2003)
        repeat(2) {
            action(screen.panel, "Divide selection into equal clips")
            val dialog = latest()
            applyValue(dialog, "4")
            assertFalse(dialog.isShowing)
        }
        val clips = Store.clips(ref.key).sortedBy { it.start }
        assertEquals(listOf(1000L to 1251L, 1251L to 1502L, 1502L to 1753L, 1753L to 2003L),
            clips.map { it.start to it.end })
        assertEquals(1003L, clips.sumOf { it.end - it.start })
        assertEquals(1000L to 2003L, screen.panel.marks())
    }

    @Test fun cancelingSelectionExportLeavesTheEditLibraryAndSelectionUntouched() {
        val screen = open()
        setMarks(screen.panel, 1000, 3000)
        assertTrue(Store.edits(false).isEmpty())
        action(screen.panel, "Export selection as a new video")
        val dialog = latest()
        assertTrue(dialog.isShowing)
        assertTrue("asking about quality must not persist an edit", Store.edits(false).isEmpty())
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertFalse(dialog.isShowing)
        assertTrue(Store.edits(false).isEmpty())
        assertTrue(Store.edits(true).isEmpty())
        assertEquals(1000L to 3000L, screen.panel.marks())
    }

    @Test fun anOldNumericDialogCannotChangeADifferentUriOrAReopenedOriginal() {
        for (reopenOriginal in listOf(false, true)) {
            val original = source("Ownership-$reopenOriginal.mp4")
            val other = original.copy(uri = Uri.fromFile(File(app.cacheDir, "other-$reopenOriginal.mp4")).toString())
            assertEquals(original.key, other.key)
            val screen = open(original)
            setMarks(screen.panel, 1000, 2000)
            val retained = valueDialog(screen.panel)
            screen.tile.open(other)
            screen.activity.onClips(screen.tile)
            idle()
            assertEquals("same-name replacement clears the prior source marks", -1L to -1L, screen.panel.marks())
            if (reopenOriginal) {
                screen.tile.open(original)
                screen.activity.onClips(screen.tile)
                idle()
            }
            // A delayed old window must not apply even after the new source has valid marks.
            setMarks(screen.panel, 3000, 4000)
            applyValue(retained, "4")
            assertFalse(retained.isShowing)
            assertEquals("old callback, reopened=$reopenOriginal", 3000L to 4000L, screen.panel.marks())
        }
    }

    @Test fun relockingThePrivateAreaRejectsAnOpenNumericDialogAndKeepsItsWindowSecure() {
        val ref = source("Private selection.mp4")
        Privacy.unlock()
        Store.setPrivate(listOf(ref), true)
        val screen = open(ref, private = true)
        setMarks(screen.panel, 1000, 2000)
        val dialog = valueDialog(screen.panel)
        assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        Privacy.lock()
        applyValue(dialog, "4")
        assertFalse(dialog.isShowing)
        assertEquals(1000L to 2000L, screen.panel.marks())
        assertTrue(Store.clips(ref.key).isEmpty())
        assertTrue(Store.edits(true).isEmpty())
    }

    @Test fun openingAndSavingUnchangedTimeFieldsPreservesAllMilliseconds() {
        val screen = open(source(duration = 300_000))
        setMarks(screen.panel, 168_801, 173_809)
        screen.panel.findNamed("clip:timeA")!!.performClick()
        idle()
        val dialog = latest()
        assertEquals("2:48.801", (dialog.window!!.decorView.findNamed("times:start") as EditText).text.toString())
        assertEquals("2:53.809", (dialog.window!!.decorView.findNamed("times:end") as EditText).text.toString())
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(168_801L to 173_809L, screen.panel.marks())
    }

    @Test fun durationValidationKeepsTheDialogOpenThenAppliesTheChosenAnchorAndSignedMovement() {
        val screen = open()
        setMarks(screen.panel, 1000, 3000)
        val dialog = valueDialog(screen.panel, anchor = "Keep B fixed")
        applyValue(dialog, "4")
        assertTrue(dialog.isShowing)
        assertTrue((dialog.window!!.decorView.findNamed("selection:problem") as TextView).text.isNotBlank())
        assertEquals(1000L to 3000L, screen.panel.marks())
        applyValue(dialog, "0.5")
        assertFalse(dialog.isShowing)
        assertEquals(2500L to 3000L, screen.panel.marks())
        action(screen.panel, "Move the whole selection")
        val move = latest()
        applyValue(move, "-0.25")
        assertFalse(move.isShowing)
        assertEquals(2250L to 2750L, screen.panel.marks())
    }
}
