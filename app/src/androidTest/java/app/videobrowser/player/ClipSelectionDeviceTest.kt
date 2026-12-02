package app.videobrowser.player

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.SeekParameters
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses the actual decoder and the real selection menu, without a mock playback clock. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class ClipSelectionDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private val files = mutableListOf<File>()
    private var scenario: ActivityScenario<PlayerActivity>? = null

    @Before fun setup() = main {
        Exports.resetForTest()
        PlayQueue.resetForTest()
        Privacy.resetForTest()
        Store.resetForTest()
        File(context.filesDir, "videos.json").delete()
        context.getSharedPreferences("prefs", 0).edit().clear()
            .putBoolean("helpSeen", true).putBoolean("tips", false)
            .putLong("seenVersion", Long.MAX_VALUE).commit()
        Prefs.init(context)
        Prefs.askMainPart = false
        Prefs.compactClips = false
        Store.init(context)
    }

    @After fun cleanup() {
        runCatching { scenario?.close() }
        main { Store.resetForTest(); Privacy.resetForTest(); Exports.resetForTest(); PlayQueue.resetForTest() }
        files.forEach { it.delete() }
    }

    private fun source(name: String): VideoRef {
        val file = File(context.cacheDir, "selection-$name").also { files += it }
        inst.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return VideoRef(Uri.fromFile(file).toString(), name, file.length(), durationMs = 0)
    }

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        inst.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(description: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < until) {
            if (condition()) return
            Thread.sleep(75)
        }
        fail("Timed out waiting for $description")
    }

    private fun panel(view: View): ClipPanel? {
        if (view is ClipPanel) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) panel(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun color(tile: VideoTile): Int = main {
        val picture = tile.textureView().getBitmap(24, 14) ?: return@main Color.BLACK
        try { picture.getPixel(12, 7) } finally { picture.recycle() }
    }

    private fun setMarks(panel: ClipPanel, tile: VideoTile, start: Long, end: Long) = main {
        tile.player.pause()
        tile.player.setSeekParameters(SeekParameters.EXACT)
        tile.player.seekTo(start)
        panel.findNamed("clip:a")!!.performClick()
        tile.player.seekTo(end)
        panel.findNamed("clip:b")!!.performClick()
        assertEquals(start to end, panel.marks())
    }

    private fun playOnce(panel: ClipPanel) {
        main { panel.findNamed("clip:selectionTools")!!.performClick() }
        // The app's AlertDialog is a separate window. Accessibility locates its actual row;
        // a normal input tap then travels through ListView's real item-click handling.
        var point: Pair<Float, Float>? = null
        waitFor("the Play the selection once menu row") {
            val root = inst.uiAutomation.rootInActiveWindow ?: return@waitFor false
            val nodes = root.findAccessibilityNodeInfosByText("Play the selection once")
            val row = nodes.firstOrNull { it.text?.toString() == "Play the selection once" }
            if (row != null) {
                val bounds = Rect()
                row.getBoundsInScreen(bounds)
                if (!bounds.isEmpty) point = bounds.exactCenterX() to bounds.exactCenterY()
            }
            nodes.forEach { it.recycle() }
            root.recycle()
            point != null
        }
        val (x, y) = point!!
        val down = SystemClock.uptimeMillis()
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 30)) {
            val event = MotionEvent.obtain(down, time, action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
    }

    @Test fun selectionPlaysOnceStopsInsideItsBoundsAndCannotSeekTheNextVideo() {
        val red = source("red.mp4")
        val blue = source("blue.mp4")
        var activity: PlayerActivity? = null
        scenario = ActivityScenario.launch<PlayerActivity>(PlayerActivity.intent(context, listOf(red)))
        scenario!!.onActivity { activity = it }
        val a = activity!!
        val tile = main { a.tiles.single() }
        waitFor("the red source ready") {
            main { assertNull(tile.player.playerError); tile.player.playbackState == Player.STATE_READY && tile.duration() >= 10_000 }
        }
        waitFor("a decoded red frame") {
            val c = color(tile)
            Color.red(c) > 160 && Color.green(c) < 80 && Color.blue(c) < 80
        }
        val tools = main { a.onClips(tile); requireNotNull(panel(a.window.decorView)) }
        setMarks(tools, tile, 1000, 3000)
        playOnce(tools)
        waitFor("playback moving inside A-B") {
            main { tile.player.isPlaying && tile.position() in 1100..2900 }
        }
        waitFor("one pass stopping on the last selected millisecond") {
            main { !tile.player.playWhenReady && tile.position() == 2999L }
        }
        main {
            assertNull(tile.player.playerError)
            assertEquals(1000L to 3000L, tools.marks())
        }

        setMarks(tools, tile, 6000, 9000)
        playOnce(tools)
        waitFor("the second preview running") {
            main { tile.player.isPlaying && tile.position() in 6100..8900 }
        }
        // Replace the same tile while a preview poll is pending, then hold a different position.
        main { tile.open(blue, startMs = 2500); tile.player.pause() }
        waitFor("the new video paused at its own position") {
            main {
                assertNull(tile.player.playerError)
                tile.ref?.uri == blue.uri && tile.player.playbackState == Player.STATE_READY &&
                    !tile.player.playWhenReady && tile.position() == 2500L
            }
        }
        waitFor("a decoded blue frame") {
            val c = color(tile)
            Color.blue(c) > 160 && Color.red(c) < 80 && Color.green(c) < 80
        }
        Thread.sleep(600) // Several old 50ms polling deadlines pass while the new source is paused.
        main {
            assertEquals(blue.uri, tile.ref!!.uri)
            assertEquals("the old A-B callback cannot seek this source", 2500L, tile.position())
            assertFalse(tile.player.playWhenReady)
            assertNull(tile.player.playerError)
        }
    }
}
