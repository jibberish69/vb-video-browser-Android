package app.videobrowser.player

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.transformer.ExportResult
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.LayerPreviewActivity
import app.videobrowser.player.player.PlayerActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual decoder coverage: constructing an export never exercised the new preview activity. */
@OptIn(UnstableApi::class, ExperimentalApi::class)
@RunWith(AndroidJUnit4::class)
class LayerPreviewDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private val files = mutableListOf<File>()
    private val scenarios = mutableListOf<ActivityScenario<LayerPreviewActivity>>()

    @Before fun setup() = main {
        Privacy.resetForTest()
        Store.resetForTest()
        File(context.filesDir, "videos.json").delete()
        context.getSharedPreferences("prefs", 0).edit().clear().commit()
        Prefs.init(context)
        Store.init(context)
    }

    @After fun cleanup() {
        scenarios.forEach { runCatching { it.close() } }
        main { Store.resetForTest(); Privacy.resetForTest() }
        files.forEach { it.delete() }
    }

    private fun source(name: String): VideoRef {
        val file = File(context.cacheDir, "preview-$name").also { files += it }
        inst.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        // Deliberately no cached dimensions/duration: document and network sources may lack them.
        return VideoRef(Uri.fromFile(file).toString(), name, file.length(), 0)
    }

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        inst.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(description: String, timeoutMs: Long = 20_000,
                        diagnostics: () -> String = { "" }, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail("Timed out waiting for $description ${diagnostics()}")
    }

    private fun findPlayerView(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findPlayerView(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun launch(edit: Edit, at: Long = 0): Pair<ActivityScenario<LayerPreviewActivity>, LayerPreviewActivity> {
        main { Store.saveEdit(edit) }
        val scenario = ActivityScenario.launch<LayerPreviewActivity>(
            Intent(context, LayerPreviewActivity::class.java).putExtra(PlayerActivity.EXTRA_EDIT, edit.id)
                .putExtra(PlayerActivity.EXTRA_EDIT_AT, at),
        ).also { scenarios += it }
        var activity: LayerPreviewActivity? = null
        scenario.onActivity { activity = it }
        ready(activity!!)
        return scenario to activity!!
    }

    private fun view(activity: LayerPreviewActivity) = requireNotNull(findPlayerView(activity.window.decorView))
    private fun player(activity: LayerPreviewActivity) = view(activity).player as? CompositionPlayer

    private fun ready(activity: LayerPreviewActivity) = waitFor("preview ready") {
        main {
            assertFalse("preview closed before it could play", activity.isFinishing || activity.isDestroyed)
            player(activity)?.let { assertNull(it.playerError); it.playbackState == Player.STATE_READY } == true
        }
    }

    /** PixelCopy reads the decoded SurfaceView picture, rather than the surrounding controls. */
    private fun centerColor(activity: LayerPreviewActivity): Int {
        val surface = main { view(activity).videoSurfaceView as SurfaceView }
        val bitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        val status = AtomicInteger(-1)
        return try {
            PixelCopy.request(surface, bitmap, { status.set(it); copied.countDown() }, Handler(Looper.getMainLooper()))
            if (!copied.await(3, TimeUnit.SECONDS) || status.get() != PixelCopy.SUCCESS) Color.BLACK
            else bitmap.getPixel(32, 18)
        } finally { bitmap.recycle() }
    }

    private fun mostly(color: Int, expected: Int) = when (expected) {
        Color.RED -> Color.red(color) > 160 && Color.blue(color) < 70 && Color.green(color) < 70
        Color.BLUE -> Color.blue(color) > 160 && Color.red(color) < 70 && Color.green(color) < 70
        else -> false
    }

    @Test fun clippedSpeedAndMusicPreviewLoopsAndExportsAtTheSameDuration() {
        val red = source("red.mp4")
        val edit = Edit("preview-speed", "Preview speed", listOf(EditPart(red, 1000, 7000, speed = 2f)),
            layers = TimelineLayers(title = "PREVIEW", music = source("green.mp4").uri))
        val (scenario, activity) = launch(edit, at = 1200)
        val repeats = AtomicInteger()
        main {
            val p = requireNotNull(player(activity))
            assertEquals("duration after source clipping and 2x speed", 3000L, p.duration)
            assertTrue("starts at the chosen timeline position", p.currentPosition >= 1200)
            p.addListener(object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) repeats.incrementAndGet()
                }
            })
        }
        waitFor("a decoded red picture") { mostly(centerColor(activity), Color.RED) }
        waitFor("the timeline to repeat") { repeats.get() > 0 }
        main { player(activity)!!.pause(); player(activity)!!.seekTo(1400) }
        scenario.recreate()
        var recreated: LayerPreviewActivity? = null
        scenario.onActivity { recreated = it }
        ready(recreated!!)
        main {
            assertFalse("pause survives recreation", player(recreated!!)!!.playWhenReady)
            assertEquals("timeline position survives recreation", 1400L, player(recreated!!)!!.currentPosition)
        }
        scenario.close()

        val out = File(context.cacheDir, "preview-speed-export.mp4").also { files += it }
        val done = CountDownLatch(1)
        var result: ExportResult? = null
        var error: String? = null
        var exporter: Exporter? = null
        main {
            exporter = Exporter(context).also { ex ->
                ex.start(edit, 480 to 270, out, object : Exporter.Listener {
                    override fun onDone(value: ExportResult) { result = value; done.countDown() }
                    override fun onError(message: String) { error = message; done.countDown() }
                })
            }
        }
        try {
            assertTrue("export finishes", done.await(60, TimeUnit.SECONDS))
            assertNull(error)
            assertNotNull(result)
            if (kotlin.math.abs(result!!.durationMs - 3000L) > 150L) runCatching {
                context.getExternalFilesDir("test-output")?.let { folder ->
                    folder.mkdirs()
                    out.copyTo(File(folder, "preview-speed-duration-failure.mp4"), overwrite = true)
                }
            }
            assertEquals("export duration matches preview (${result!!.videoFrameCount} video frames)",
                3000.0, result!!.durationMs.toDouble(), 150.0)
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(out.path)
                val frame = requireNotNull(retriever.getFrameAtTime(500_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST))
                try { assertTrue("export decodes the same picture", mostly(frame.getPixel(frame.width / 2, frame.height / 2), Color.RED)) }
                finally { frame.recycle() }
            } finally { retriever.release() }
        } finally { main { exporter?.cancel() } }
    }

    @Test fun layeredBlendPreviewShowsBothVideosAndTheJoin() {
        val edit = Edit("preview-blend", "Preview blend",
            listOf(EditPart(source("red.mp4"), 1000, 3000), EditPart(source("blue.mp4"), 1000, 5000, speed = 2f)),
            loop = true, fadeMs = 500, blend = true, layers = TimelineLayers(title = "BLEND"))
        val (_, activity) = launch(edit)
        main {
            assertEquals(3500L, player(activity)!!.duration)
            player(activity)!!.pause()
            player(activity)!!.seekTo(750)
        }
        waitFor("the first decoded video") { mostly(centerColor(activity), Color.RED) }
        main {
            // A rapid scrub must end at the last requested position, including while paused.
            val p = requireNotNull(player(activity))
            p.seekTo(500)
            p.seekTo(2250)
            p.seekTo(1750)
        }
        val observedColors = linkedSetOf<String>()
        waitFor("both videos visible during the blend", diagnostics = {
            "colors=$observedColors; " + main {
                val p = requireNotNull(player(activity))
                "position=${p.currentPosition}, state=${p.playbackState}, error=${p.playerError}"
            }
        }) {
            val c = centerColor(activity)
            observedColors += "#%06x".format(c and 0xffffff)
            Color.red(c) in 60..195 && Color.blue(c) in 60..195 && Color.green(c) < 50
        }
        ready(activity)
        main {
            assertEquals("latest rapid seek wins", 1750L, player(activity)!!.currentPosition)
            assertFalse("seeking preserves pause", player(activity)!!.playWhenReady)
        }
        main { player(activity)!!.seekTo(2750) }
        waitFor("the second decoded video") { mostly(centerColor(activity), Color.BLUE) }
        main { assertNull(player(activity)!!.playerError) }
        ready(activity)
        val endingPlayer = main { requireNotNull(player(activity)).also { it.play() } }
        waitFor("a fresh blended preview after looping") {
            main {
                val p = player(activity)
                p != null && p !== endingPlayer && p.playbackState == Player.STATE_READY && p.currentPosition < 1500
            }
        }
        main {
            assertTrue("looping preserves play", player(activity)!!.playWhenReady)
            player(activity)!!.pause()
        }
        waitFor("the first video after the blend loops") { mostly(centerColor(activity), Color.RED) }
    }
}
