package app.videobrowser.player

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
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
import app.videobrowser.player.data.ClipCaption
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.CaptionResolver
import app.videobrowser.player.edits.CaptionSchedule
import app.videobrowser.player.edits.EditRenderPlan
import app.videobrowser.player.edits.LayerPreviewActivity
import app.videobrowser.player.edits.TimelineText
import app.videobrowser.player.player.PlayerActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual decoder coverage: constructing an export never exercised the new preview activity. */
@OptIn(UnstableApi::class, ExperimentalApi::class)
@RunWith(AndroidJUnit4::class)
class LayerPreviewDeviceTest {
    // The preview composes these fixtures at their source size. Export at the same size
    // so the compositor rasterizes both captions at the same scale.
    private val captionVideoSize = 320 to 180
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
        TimelineText.observer = null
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

    private fun launch(edit: Edit, at: Long = 0, private: Boolean = false): Pair<ActivityScenario<LayerPreviewActivity>, LayerPreviewActivity> {
        main { Store.saveEdit(edit) }
        val scenario = ActivityScenario.launch<LayerPreviewActivity>(
            Intent(context, LayerPreviewActivity::class.java).putExtra(PlayerActivity.EXTRA_EDIT, edit.id)
                .putExtra(PlayerActivity.EXTRA_EDIT_AT, at).putExtra(PlayerActivity.EXTRA_PRIVATE, private),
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

    private data class CaptionDraw(val timeUs: Long, val ids: List<String>)

    private class CaptionTrace {
        private val draws = Collections.synchronizedList(ArrayList<CaptionDraw>())
        fun record(timeUs: Long, ids: List<String>) { draws += CaptionDraw(timeUs, ids.toList()) }
        fun snapshot(): List<CaptionDraw> = synchronized(draws) { draws.toList() }
        fun clear() = draws.clear()
    }

    private data class Glyphs(val pixels: Int, val coverage: Int, val width: Int, val height: Int, val top: Int, val bottom: Int) {
        val fraction: Double get() = coverage.toDouble() / ((255 - GLYPH_THRESHOLD) * width * height)
        val topFraction: Double get() = top.toDouble() / height
        val bottomFraction: Double get() = bottom.toDouble() / height
        val glyphHeight: Int get() = if (pixels == 0) 0 else bottom - top + 1
    }

    /** Measure white glyphs against the solid red picture and dark caption background. */
    private fun glyphs(bitmap: Bitmap): Glyphs {
        var pixels = 0
        var coverage = 0
        var top = bitmap.height
        var bottom = -1
        for (y in bitmap.height / 2 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            val brightness = minOf(Color.red(p), Color.green(p), Color.blue(p))
            if (brightness > GLYPH_THRESHOLD) {
                // Weight antialiased edges by brightness. Counting only near-white pixels
                // makes small scale or compression differences erase most of a thin stroke.
                pixels++
                coverage += brightness - GLYPH_THRESHOLD
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
        return Glyphs(pixels, coverage, bitmap.width, bitmap.height, top, bottom)
    }

    private data class PreviewProbe(val glyphs: Glyphs, val surfaceWidth: Int, val surfaceHeight: Int, val videoBounds: Rect)

    /**
     * CompositionPlayer can letterbox its picture inside a portrait SurfaceView. Preserve
     * that surface's aspect ratio while reading it, then locate the generated red video's
     * actual bounds. Caption coordinates are relative to the video, not the phone window.
     */
    private fun captionPixels(activity: LayerPreviewActivity, evidence: String? = null): PreviewProbe? {
        val (surface, surfaceWidth, surfaceHeight) = main {
            val surface = view(activity).videoSurfaceView as SurfaceView
            Triple(surface, surface.holder.surfaceFrame.width(), surface.holder.surfaceFrame.height())
        }
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return null
        val captureWidth = minOf(480, surfaceWidth)
        val captureHeight = ((surfaceHeight.toLong() * captureWidth + surfaceWidth / 2) / surfaceWidth).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        val status = AtomicInteger(-1)
        return try {
            PixelCopy.request(surface, bitmap, { status.set(it); copied.countDown() }, Handler(Looper.getMainLooper()))
            if (!copied.await(3, TimeUnit.SECONDS) || status.get() != PixelCopy.SUCCESS) return null
            evidence?.let { saveProbeBitmap("$it-surface", bitmap) }
            val bounds = redVideoBounds(bitmap) ?: return null
            // These three fixtures all render the same 16:9 solid-red source. Reject an
            // incomplete/wrong picture instead of accepting any white pixels on the screen.
            val (videoWidth, videoHeight) = captionVideoSize
            val ratio = bounds.width().toDouble() / bounds.height()
            if (kotlin.math.abs(ratio - videoWidth.toDouble() / videoHeight) > .035) return null
            val picture = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
            val normalized = Bitmap.createScaledBitmap(picture, videoWidth, videoHeight, true)
            try {
                evidence?.let { saveProbeBitmap("$it-video", normalized) }
                PreviewProbe(glyphs(normalized), surfaceWidth, surfaceHeight, bounds)
            } finally {
                if (normalized !== picture) normalized.recycle()
                if (picture !== bitmap) picture.recycle()
            }
        } finally { bitmap.recycle() }
    }

    private fun redVideoBounds(bitmap: Bitmap): Rect? {
        var left = bitmap.width
        var right = -1
        var top = bitmap.height
        var bottom = -1
        var redPixels = 0
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            if (Color.red(p) > 120 && Color.green(p) < 80 && Color.blue(p) < 80) {
                redPixels++
                left = minOf(left, x); right = maxOf(right, x)
                top = minOf(top, y); bottom = maxOf(bottom, y)
            }
        }
        if (right < left || bottom < top) return null
        val bounds = Rect(left, top, right + 1, bottom + 1)
        return bounds.takeIf { redPixels > it.width() * it.height() / 2 }
    }

    private fun saveProbeBitmap(name: String, bitmap: Bitmap) {
        val folder = requireNotNull(context.getExternalFilesDir("test-output")).apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Wait for a newly drawn frame near the requested source-independent output position. */
    private fun seekCaption(
        activity: LayerPreviewActivity,
        trace: CaptionTrace,
        schedule: CaptionSchedule,
        atUs: Long,
        expectedCues: Int,
        frameToleranceUs: Long = 60_000L,
    ): Glyphs {
        val atMs = atUs / 1_000L
        val evidence = "${activity.intent.getStringExtra(PlayerActivity.EXTRA_EDIT)}-$atMs"
        trace.clear()
        main {
            view(activity).useController = false
            requireNotNull(player(activity)).apply { pause(); seekTo(atMs) }
        }
        var picture: PreviewProbe? = null
        var previous: Glyphs? = null
        var stableFrames = 0
        waitFor("caption frame at ${atMs}ms with $expectedCues cue(s)", diagnostics = {
            runCatching { captionPixels(activity, "$evidence-failed") }
            "pixels=$picture, draws=${trace.snapshot().takeLast(8)}, player=" + main {
                player(activity)?.let { "${it.currentPosition}/${it.duration} state=${it.playbackState} ${it.playerError}" }
            }
        }) {
            val active = trace.snapshot().filter { kotlin.math.abs(it.timeUs - atUs) <= frameToleranceUs }
            val expectedDraw = active.any { draw ->
                draw.ids == schedule.activeAt(draw.timeUs).map { it.cueId } && draw.ids.size == expectedCues
            }
            picture = captionPixels(activity)
            val measured = picture?.glyphs
            val rendered = expectedDraw && measured?.let { if (expectedCues == 0) it.pixels <= 3 else it.pixels > 25 } == true &&
                main { player(activity)?.let { it.playbackState == Player.STATE_READY && !it.playWhenReady } == true }
            // An overlay callback precedes surface presentation. Require two matching paused
            // captures so a just-drawn two-line caption cannot return the old one-line picture.
            stableFrames = if (rendered && measured == previous) stableFrames + 1 else 0
            previous = measured
            rendered && stableFrames >= 1
        }
        captionPixels(activity, evidence)
        return requireNotNull(picture).glyphs
    }

    private fun exportCaptionEdit(edit: Edit, timeoutSeconds: Long = 180): Pair<File, ExportResult> {
        val output = File(context.cacheDir, "${edit.id}-caption-export.mp4").also { files += it }
        val done = CountDownLatch(1)
        var result: ExportResult? = null
        var error: String? = null
        var exporter: Exporter? = null
        main {
            exporter = Exporter(context).also { value ->
                value.start(edit, captionVideoSize, output, object : Exporter.Listener {
                    override fun onDone(value: ExportResult) { result = value; done.countDown() }
                    override fun onError(message: String) { error = message; done.countDown() }
                })
            }
        }
        try {
            if (!done.await(timeoutSeconds, TimeUnit.SECONDS)) {
                fail("Caption export timed out after ${timeoutSeconds}s at ${main { exporter?.progress() }}% (${output.length()} bytes)")
            }
            assertNull("caption export error", error)
            return output to requireNotNull(result)
        } finally { main { exporter?.cancel() } }
    }

    /** Actual encoded sample PTS, sorted into presentation order (the fixture includes B frames). */
    private fun frameTimes(file: File): List<Long> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            val videoTrack = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            extractor.selectTrack(videoTrack)
            val values = ArrayList<Long>()
            do {
                val at = extractor.sampleTime
                if (at < 0) break
                values += at
            } while (extractor.advance())
            values.distinct().sorted()
        } finally { extractor.release() }
    }

    private fun decodedGlyphs(file: File, requestedUs: Long): Pair<Long, Glyphs> {
        val pts = frameTimes(file)
        val actual = requireNotNull(pts.minByOrNull { kotlin.math.abs(it - requestedUs) })
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.path)
            val bitmap = requireNotNull(reader.getFrameAtTime(actual, MediaMetadataRetriever.OPTION_CLOSEST))
            try {
                assertEquals("export keeps the fixture resolution", captionVideoSize, bitmap.width to bitmap.height)
                actual to glyphs(bitmap)
            } finally { bitmap.recycle() }
        } finally { reader.release() }
    }

    private fun assertDecodedCaption(
        file: File,
        schedule: CaptionSchedule,
        atUs: Long,
        expectedCues: Int,
        preview: Glyphs? = null,
    ): Glyphs {
        val (actualUs, picture) = decodedGlyphs(file, atUs)
        assertEquals("cue count at actual decoded PTS ${actualUs}us", expectedCues, schedule.activeAt(actualUs).size)
        if (expectedCues == 0) assertTrue("no stale caption pixels at ${actualUs}us: $picture", picture.pixels <= 3)
        else {
            assertTrue("encoded caption glyphs at ${actualUs}us: $picture", picture.pixels > 25)
            preview?.let {
                assertEquals("caption top agrees in preview/export", it.topFraction, picture.topFraction, .025)
                assertEquals("caption baseline agrees in preview/export", it.bottomFraction, picture.bottomFraction, .025)
                assertEquals("caption glyph coverage agrees at ${actualUs}us: preview=$it, export=$picture",
                    it.fraction, picture.fraction, maxOf(.00035, it.fraction * .35))
            }
        }
        return picture
    }

    private fun recordCaptionEvidence(name: String, lines: List<String>) {
        val folder = requireNotNull(context.getExternalFilesDir("test-output")).apply { mkdirs() }
        File(folder, "$name.txt").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    @Test fun ownedCaptionSurvivesNinetyNineFractionalRepeatsInPreviewAndDecodedExport() {
        val cue = ClipCaption("fractional-cue", 300, 700, "FOLLOW THIS CLIP")
        val part = EditPart(source("red.mp4"), 0, 1_001, speed = 3f, volume = 0f, clipCaptions = listOf(cue))
        val edit = Edit("caption-99", "Caption timing across 99 plays", List(99) { part }, loop = true)
        val plan = EditRenderPlan.compile(edit)
        val schedule = CaptionResolver.compile(plan)
        assertEquals(33_032_934L, plan.totalUs)
        assertEquals(99, schedule.cues.size)
        val trace = CaptionTrace()
        TimelineText.observer = trace::record
        val (scenario, activity) = launch(edit)
        val samplePlays = listOf(0, 49, 98)
        val previews = LinkedHashMap<Int, Glyphs>()
        samplePlays.forEach { index ->
            val start = plan.spans[index].startUs
            seekCaption(activity, trace, schedule, start + 50_000, 0)
            previews[index] = seekCaption(activity, trace, schedule, start + 165_000, 1)
            seekCaption(activity, trace, schedule, start + 285_000, 0)
        }
        // Go backward over almost the entire edit, then restart at its first blank frame.
        seekCaption(activity, trace, schedule, 165_000, 1)
        seekCaption(activity, trace, schedule, 0, 0)
        scenario.close()
        trace.clear()
        // The Android 14 CI emulator was still processing new clips at the three-minute mark.
        val (output, result) = exportCaptionEdit(edit, timeoutSeconds = 360)
        val times = frameTimes(output)
        val maxFrameGap = times.zipWithNext { a, b -> b - a }.maxOrNull() ?: error("No video frame intervals")
        val evidence = arrayListOf("planTotalUs=${plan.totalUs}", "exportDurationMs=${result.durationMs}",
            "encodedFrameCount=${times.size}", "maximumActualFrameIntervalUs=$maxFrameGap")
        samplePlays.forEach { index ->
            val start = plan.spans[index].startUs
            assertDecodedCaption(output, schedule, start + 50_000, 0)
            val picture = assertDecodedCaption(output, schedule, start + 165_000, 1, previews[index])
            assertDecodedCaption(output, schedule, start + 285_000, 0)
            val (actual, _) = decodedGlyphs(output, start + 165_000)
            evidence += "play=${index + 1}, requestedUs=${start + 165_000}, actualPtsUs=$actual, glyphs=$picture"
        }
        val draws = trace.snapshot()
        assertTrue("export invokes the caption overlay", draws.isNotEmpty())
        draws.forEach { draw -> assertEquals("same plan at overlay PTS ${draw.timeUs}",
            schedule.activeAt(draw.timeUs).map { it.cueId }, draw.ids) }
        // The end may lie between frames; its error must fit one measured encoded frame, not an assumed FPS.
        assertTrue("output reaches the final planned frame without accumulating drift", times.last() >= plan.totalUs - maxFrameGap - 1_000)
        assertTrue("output does not accumulate excess duration across repeats", times.last() < plan.totalUs + maxFrameGap + 1_000)
        recordCaptionEvidence("caption-99-evidence", evidence)
    }

    @Test fun splitBlendCaptionRendersOnceWhileIndependentSameTextStacksAndSeeksCleanly() {
        val red = source("red.mp4")
        val shared = ClipCaption("split-lineage", 12_000, 14_000, "SAME WORDS")
        val independent = ClipCaption("independent", 13_400, 14_000, "SAME WORDS")
        val full = EditPart(red, 10_000, 16_000, speed = 2f, clipCaptions = listOf(shared))
        val edit = Edit("caption-split-blend", "Split captions", listOf(full.copy(end = 13_000),
            full.copy(start = 13_000, clipCaptions = listOf(shared, independent))),
            loop = true, fadeMs = 1_000, blend = true)
        val schedule = CaptionResolver.compile(EditRenderPlan.compile(edit))
        assertEquals(2, schedule.cues.size)
        assertEquals(2_250_000L, schedule.plan.totalUs)
        val trace = CaptionTrace()
        TimelineText.observer = trace::record
        val (scenario, activity) = launch(edit)
        seekCaption(activity, trace, schedule, 500_000, 0)
        val one = seekCaption(activity, trace, schedule, 850_000, 1)
        val two = seekCaption(activity, trace, schedule, 1_100_000, 2)
        assertTrue("independent equal text is a second visible line", two.coverage > one.coverage * 1.5)
        assertTrue("split descendants alone do not create a second line", two.glyphHeight > one.glyphHeight * 1.5)
        seekCaption(activity, trace, schedule, 1_400_000, 1)
        seekCaption(activity, trace, schedule, 1_800_000, 0)
        seekCaption(activity, trace, schedule, 1_100_000, 2)
        seekCaption(activity, trace, schedule, 850_000, 1)
        seekCaption(activity, trace, schedule, 0, 0)
        scenario.close()
        trace.clear()
        val (output, _) = exportCaptionEdit(edit)
        assertDecodedCaption(output, schedule, 500_000, 0)
        val encodedOne = assertDecodedCaption(output, schedule, 850_000, 1, one)
        val encodedTwo = assertDecodedCaption(output, schedule, 1_100_000, 2, two)
        assertTrue("both independent captions survive encoding", encodedTwo.coverage > encodedOne.coverage * 1.5)
        assertDecodedCaption(output, schedule, 1_400_000, 1, one)
        assertDecodedCaption(output, schedule, 1_800_000, 0)
        recordCaptionEvidence("caption-split-blend-evidence", listOf(
            "onePreview=$one", "twoPreview=$two", "oneExport=$encodedOne", "twoExport=$encodedTwo",
            "resolved=${schedule.cues}", "draws=${trace.snapshot()}"))
    }

    @Test fun silentVfrSourceWithNonKeyframeCutKeepsCaptionInPrivateRecreatedPreviewAndMusicExport() {
        val ref = source("caption-vfr-silent.mp4")
        val sourceFile = File(requireNotNull(Uri.parse(ref.uri).path))
        val sourceTimes = frameTimes(sourceFile)
        val sourceIntervals = sourceTimes.zipWithNext { a, b -> b - a }
        assertTrue("fixture has genuinely different frame intervals, beyond rounding", sourceIntervals.max() > sourceIntervals.min() * 2)
        val metadata = MediaMetadataRetriever()
        try {
            metadata.setDataSource(sourceFile.path)
            assertNotEquals("fixture has no source audio", "yes", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
        } finally { metadata.release() }
        val cue = ClipCaption("vfr-owned", 800, 1_600, "PRIVATE SYNTHETIC CAPTION")
        val edit = Edit("caption-vfr", "Private synthetic VFR", listOf(
            EditPart(ref, 350, 3_150, speed = 1.25f, volume = 0f, clipCaptions = listOf(cue))),
            layers = TimelineLayers(music = source("green.mp4").uri, musicVolume = .25f))
        val schedule = CaptionResolver.compile(EditRenderPlan.compile(edit))
        val trace = CaptionTrace()
        TimelineText.observer = trace::record
        main {
            Store.setPrivate(listOf(ref), true)
            // This fixture contains only a generated red frame. Use the normal screenshot preference
            // so PixelCopy can inspect its private preview without weakening the secure default.
            Prefs.privateScreenshots = true
            Privacy.unlock()
        }
        val (scenario, activity) = launch(edit, private = true)
        seekCaption(activity, trace, schedule, 200_000, 0, frameToleranceUs = 120_000)
        val before = seekCaption(activity, trace, schedule, 600_000, 1, frameToleranceUs = 120_000)
        scenario.recreate()
        var recreated: LayerPreviewActivity? = null
        scenario.onActivity { recreated = it }
        ready(requireNotNull(recreated))
        main { assertFalse("recreation preserves pause", requireNotNull(player(recreated!!)).playWhenReady) }
        val after = seekCaption(recreated!!, trace, schedule, 650_000, 1, frameToleranceUs = 120_000)
        assertEquals("recreation preserves the caption layout", before.fraction, after.fraction, .001)
        seekCaption(recreated!!, trace, schedule, 1_300_000, 0, frameToleranceUs = 120_000)
        seekCaption(recreated!!, trace, schedule, 600_000, 1, frameToleranceUs = 120_000)
        scenario.close()
        main { assertFalse("private preview locks when closed", Privacy.unlocked) }
        trace.clear()
        main { Privacy.unlock() }
        // Direct renderer acceptance uses only synthetic test data; service authorization is tested separately.
        val (output, result) = exportCaptionEdit(edit)
        assertNotNull("music is encoded with a silent source", result.audioMimeType)
        assertDecodedCaption(output, schedule, 200_000, 0)
        val encoded = assertDecodedCaption(output, schedule, 600_000, 1, before)
        assertDecodedCaption(output, schedule, 1_300_000, 0)
        recordCaptionEvidence("caption-vfr-evidence", listOf(
            "sourcePresentationTimesUs=$sourceTimes", "sourceCutMs=350..3150", "sourceSpeed=1.25",
            "preview=$before", "recreated=$after", "export=$encoded", "exportAudio=${result.audioMimeType}",
            "exportPresentationTimesUs=${frameTimes(output)}"))
    }

    private companion object {
        const val GLYPH_THRESHOLD = 64
    }
}
