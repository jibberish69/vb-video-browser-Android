package app.videobrowser.player

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.AcceptedRender
import app.videobrowser.player.edits.ClipPreview
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.edits.Exporter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.edits.JobsActivity
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.MainActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Runs on a real Android device or emulator: real decoding, real touches, real media index.
 * Test videos are 20-second solid colours (red, green, blue, yellow) with a tone.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    private val scenarios = mutableListOf<ActivityScenario<*>>()
    private val inserted = mutableListOf<Uri>()
    private val made = mutableListOf<File>()
    private val colors = mapOf(
        // ffmpeg's colour names: its "green" is #008000, not #00FF00.
        "red.mp4" to Color.RED, "green.mp4" to Color.rgb(0, 128, 0), "blue.mp4" to Color.BLUE, "yellow.mp4" to Color.YELLOW,
        "purple43.mp4" to Color.rgb(128, 0, 128), // 4:3, so it has black bars to lose in a wide tile
    )

    @get:Rule
    val permissions: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.READ_MEDIA_VIDEO)
        else GrantPermissionRule.grant(Manifest.permission.READ_EXTERNAL_STORAGE)

    @Before fun setUp() {
        inst.runOnMainSync { Exports.resetForTest() }
        ctx.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false).putLong("seenVersion", Long.MAX_VALUE).commit()
        Store.resetForTest()
        File(ctx.filesDir, "videos.json").delete()
        Store.init(ctx)
        app.videobrowser.player.data.Prefs.init(ctx)
    }

    @After fun tearDown() {
        scenarios.forEach { runCatching { it.close() } }
        // Opened without a scenario (see [playerBusy]): closed here, and gone before the next test.
        opened.forEach { a ->
            runCatching {
                main { a.finish() }
                waitFor("closed", 20_000) { a.isDestroyed }
            }
        }
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        made.forEach { runCatching { it.deleteRecursively() } }
        app.videobrowser.player.data.Privacy.lock()
    }

    /* ---------- helpers ---------- */

    private fun video(name: String): VideoRef {
        val f = File(ctx.filesDir, name)
        if (!f.exists()) inst.context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return VideoRef(uri = Uri.fromFile(f).toString(), name = name, size = f.length(), durationMs = 20_000)
    }

    private fun <T> main(block: () -> T): T {
        var r: Result<T>? = null
        inst.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (main { runCatching(cond).getOrDefault(false) }) return
            Thread.sleep(100)
        }
        throw AssertionError("Timed out waiting for: $what")
    }

    /** Players opened by [playerBusy], closed after each test. */
    private val opened = ArrayList<Activity>()

    /**
     * Opens the player without waiting for the main thread to go idle, as [ActivityScenario] does
     * (in launch and onActivity). With many videos playing it hardly ever is: the twelve-video test
     * waited 4 to 8 minutes there, and once until the emulator ran its host out of memory.
     */
    private fun playerBusy(intent: Intent): PlayerActivity {
        val application = ctx.applicationContext as android.app.Application
        val got = java.util.concurrent.atomic.AtomicReference<PlayerActivity?>()
        val watch = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { if (activity is PlayerActivity) got.compareAndSet(null, activity) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        application.registerActivityLifecycleCallbacks(watch)
        try {
            ctx.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("the player open", 30_000) { got.get() != null }
        } finally {
            application.unregisterActivityLifecycleCallbacks(watch)
        }
        return got.get()!!.also { opened += it }
    }

    private fun player(intent: Intent): PlayerActivity {
        val s = ActivityScenario.launch<PlayerActivity>(intent)
        scenarios += s
        var a: PlayerActivity? = null
        s.onActivity { a = it }
        return a!!
    }

    private fun playing(t: VideoTile) = t.player.isPlaying && t.player.currentPosition > 500

    /** The colour in the middle of what the tile's picture shows. */
    private fun centreColour(t: VideoTile): Int = main {
        val bmp: Bitmap? = t.textureView().getBitmap(32, 18)
        bmp?.getPixel(16, 9) ?: 0
    }

    private fun near(a: Int, b: Int) =
        abs(Color.red(a) - Color.red(b)) < 70 && abs(Color.green(a) - Color.green(b)) < 70 && abs(Color.blue(a) - Color.blue(b)) < 70

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    /** The window the last [point] was in: taps go straight to it, through the activity, like a finger. */
    private var touchRoot: View? = null

    private fun tap(x: Float, y: Float) {
        val root = touchRoot!!
        main {
            val t = SystemClock.uptimeMillis()
            root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0))
        }
        Thread.sleep(60)
    }

    /** A point inside a tile, as shares of its width and height, in screen coordinates. */
    private fun point(t: VideoTile, fx: Float, fy: Float): Pair<Float, Float> = main {
        touchRoot = t.rootView
        val loc = IntArray(2)
        t.getLocationInWindow(loc)
        (loc[0] + t.width * fx) to (loc[1] + t.height * fy)
    }

    private fun screenshot(name: String) {
        runCatching {
            val bmp = inst.uiAutomation.takeScreenshot() ?: return
            val dir = File(ctx.getExternalFilesDir(null), "test-output").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun log(msg: String) = Log.i("VBPlayerTest", msg)

    /* ---------- tests ---------- */

    @Test fun oneVideoPlaysAndShowsItsPicture() {
        val a = player(PlayerActivity.intent(ctx, listOf(video("red.mp4"))))
        val t = main { a.tiles.single() }
        waitFor("red video playing") { playing(t) }
        Thread.sleep(500)
        val c = centreColour(t)
        log("one video: centre ${hex(c)} at ${main { t.player.currentPosition }} ms")
        assertTrue("picture should be red, was ${hex(c)}", near(c, Color.RED))
        screenshot("one-video")
    }

    @Test fun fourVideosPlayAtOnceAndRotate() {
        val names = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4")
        val a = player(PlayerActivity.intent(ctx, names.map { video(it) }))
        val tiles = main { a.tiles.toList() }
        assertEquals(4, tiles.size)
        waitFor("all four playing", 30_000) { tiles.all { playing(it) } }
        Thread.sleep(800)
        tiles.forEachIndexed { i, t ->
            val c = centreColour(t)
            log("four upright: tile $i ${names[i]} centre ${hex(c)} pos ${main { t.player.currentPosition }}")
            assertTrue("tile $i should show ${names[i]}, was ${hex(c)}", near(c, colors.getValue(names[i])))
        }
        // Only the first has sound.
        assertEquals(1f, main { tiles[0].player.volume }, 0f)
        assertTrue(tiles.drop(1).all { main { it.player.volume } == 0f })
        screenshot("four-upright")

        // Sideways: 2×2, same players, still playing.
        main { a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("2×2 layout after rotating", 15_000) { tiles[0].top == tiles[1].top && tiles[2].top > tiles[0].top && tiles[0].width > 0 }
        val before = tiles.map { main { it.player.currentPosition } }
        Thread.sleep(1500)
        tiles.forEachIndexed { i, t ->
            val now = main { t.player.currentPosition }
            log("four wide: tile $i pos ${before[i]} -> $now")
            assertTrue("tile $i should keep playing after rotation", now > before[i])
        }
        assertTrue(main { a.tiles.toList() } == tiles)
        screenshot("four-wide")
    }

    @Test fun controlsFadeAndVideosGrowInTwoByTwo() {
        val names = listOf("purple43.mp4", "green.mp4", "blue.mp4", "yellow.mp4")
        val a = player(PlayerActivity.intent(ctx, names.map { video(it) }))
        main { a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        val tiles = main { a.tiles.toList() }
        waitFor("2×2 and playing", 30_000) { tiles[0].top == tiles[1].top && tiles[0].width > tiles[0].height && tiles.all { playing(it) } }
        // Keep the controls up while measuring the starting size.
        main { a.onUserActivity() }
        val before = main { tiles[0].pictureWidth() }
        waitFor("controls fade (after 3 s)", 8_000) { tiles.none { it.controlsVisible() } }
        waitFor("pictures grow", 3_000) { tiles[0].pictureWidth() > before * 1.15f }
        Thread.sleep(500)
        val grown = main { tiles[0].pictureWidth() }
        log("2×2 picture width: $before with controls, $grown without (tile ${main { tiles[0].width }})")
        screenshot("four-wide-controls-away")
        // Still the right colour in each tile, and still playing.
        tiles.forEachIndexed { i, t -> assertTrue("tile $i colour", near(centreColour(t), colors.getValue(names[i]))) }
        // A touch brings the controls back and the pictures shrink back.
        val (x, y) = point(tiles[0], 0.5f, 0.5f)
        tap(x, y)
        waitFor("controls back", 3_000) { tiles.all { it.controlsVisible() } }
        waitFor("pictures shrink back", 3_000) { tiles[0].pictureWidth() < grown * 0.95f }
        assertTrue("first touch only wakes, doesn't pause", main { tiles[0].player.playWhenReady })
    }

    @Test fun sideDoubleTapsJumpAndAddUp() {
        val a = player(PlayerActivity.intent(ctx, listOf(video("green.mp4"))))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        val start = main { t.player.currentPosition }
        val (x, y) = point(t, 0.85f, 0.5f)
        tap(x, y); tap(x, y)
        waitFor("jumped ahead about 10 s", 5_000) { t.player.currentPosition >= start + 8_000 }
        val after = main { t.player.currentPosition }
        log("double-tap right: $start -> $after, bubble ${main { t.bubbleText() }}")
        // Back with the left side.
        val (lx, ly) = point(t, 0.15f, 0.5f)
        tap(lx, ly); tap(lx, ly)
        waitFor("jumped back", 5_000) { t.player.currentPosition < after - 7_000 }
        log("double-tap left: now ${main { t.player.currentPosition }}")
    }

    private fun swipe(x0: Float, y0: Float, x1: Float, y1: Float) {
        val root = touchRoot!!
        val t = SystemClock.uptimeMillis()
        main { root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y0, 0)) }
        for (i in 1..10) {
            val f = i / 10f
            main { root.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16L, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0)) }
        }
        main { root.dispatchTouchEvent(MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_UP, x1, y1, 0)) }
    }

    @Test fun swipeSeeksAndHoldPlaysFast() {
        val a = player(PlayerActivity.intent(ctx, listOf(video("yellow.mp4"))))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        val start = main { t.player.currentPosition }
        // Half the width of a 20-second video: about 10 seconds ahead.
        val (x0, y) = point(t, 0.25f, 0.5f)
        val (x1, _) = point(t, 0.75f, 0.5f)
        swipe(x0, y, x1, y)
        waitFor("swiped ahead about 10 s", 5_000) { t.player.currentPosition >= start + 8_000 }
        log("swipe: $start -> ${main { t.player.currentPosition }}")
        // Touch and hold: 2× until let go.
        val (hx, hy) = point(t, 0.5f, 0.5f)
        val root = touchRoot!!
        val down = SystemClock.uptimeMillis()
        main { root.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, hx, hy, 0)) }
        waitFor("playing fast", 3_000) { t.player.playbackParameters.speed == 2f }
        val p0 = main { t.player.currentPosition }
        Thread.sleep(1_000)
        val p1 = main { t.player.currentPosition }
        main { root.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, hx, hy, 0)) }
        log("hold: ${p1 - p0} ms of video in 1 s")
        assertTrue("about 2 s of video per second, was ${p1 - p0}", p1 - p0 > 1_500)
        waitFor("normal speed again", 2_000) { t.player.playbackParameters.speed == 1f }
        assertTrue("still playing", main { t.player.playWhenReady })
    }

    @Test fun abLoopStaysInside() {
        val ref = video("blue.mp4")
        val clip = Store.addClip(ref, 2_000, 3_500, 1, 3, null)
        val a = player(PlayerActivity.clipIntent(ctx, ClipRef(ref, clip), -1))
        val t = main { a.tiles.single() }
        waitFor("loop playing") { t.player.isPlaying }
        val seen = mutableListOf<Long>()
        repeat(30) { Thread.sleep(150); seen += main { t.player.currentPosition } }
        log("loop positions: ${seen.joinToString()}")
        assertTrue("stays between A and B: $seen", seen.drop(3).all { it in 1_700..3_800 })
        assertTrue("goes round more than once", seen.zipWithNext().any { (p, q) -> q < p })
    }

    @Test fun clipWallRepeatsEachClipUntilNext() {
        val names = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4")
        for (n in names) {
            val r = video(n)
            Store.addClip(r, 1_000, 2_500, 1, 3, null)
            Store.addClip(r, 6_000, 7_500, 1, 4, null)
        }
        val a = player(PlayerActivity.wallIntent(ctx, 0, "", inOrder = false))
        val tiles = main { a.tiles.toList() }
        waitFor("wall playing", 30_000) { tiles.all { it.player.isPlaying } }
        val first = tiles.map { main { it.wallClip!!.clip.id } }
        // Well over two rounds of the 1.5-second clips: every tile is still on its first clip, and playing.
        Thread.sleep(4_500)
        assertEquals("same clips, repeating", first, tiles.map { main { it.wallClip!!.clip.id } })
        assertTrue(tiles.all { main { it.player.isPlaying } })
        // ⏭ moves a tile on (each video has a second clip).
        main { tiles[0].next() }
        waitFor("tile 0 on another clip") { tiles[0].wallClip!!.clip.id != first[0] }
        log("wall repeat: ${first.size} tiles kept their clips for 4.5 s; ⏭ moved tile 0 on")
    }

    @Test fun clipsLoopGoesRoundTheClips() {
        val r = video("red.mp4")
        Store.addClip(r, 1_000, 2_500, 1, 0, null)
        Store.addClip(r, 6_000, 7_500, 1, 0, null)
        val a = player(PlayerActivity.loopIntent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        // A–B, then C–D, then A–B again: the parts it plays, in order.
        val seen = mutableListOf<Long>()
        val end = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < end && seen.size < 3) {
            val s = main { t.segment?.clip?.start }
            if (s != null && seen.lastOrNull() != s) seen += s
            Thread.sleep(100)
        }
        log("clips loop: $seen, centre ${hex(centreColour(t))}")
        assertEquals(listOf(1_000L, 6_000L, 1_000L), seen.take(3))
        assertTrue(main { t.player.isPlaying })
        assertTrue(near(centreColour(t), colors.getValue("red.mp4")))
    }

    @Test fun anEditPlaysItsPartsInOrderAtTheirSpeeds() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        // The middle part plays 3 s (6 s at 2×): long enough to measure through a hiccup. This is the
        // run's first test, and Android installs VB Player's start-up profile 5 s in, which can stall
        // the screen for a few hundred milliseconds (a 1 s part was left with one moment to measure).
        val lens = listOf(3_000L, 6_000L, 2_000L)
        val e = Store.saveEdit(Edit(Store.newEditId(), "Mix", listOf(
            EditPart(red, 0, 3_000),
            EditPart(green, 5_000, 11_000, speed = 2f),
            EditPart(red, 12_000, 14_000),
        )))
        val a = player(PlayerActivity.editIntent(ctx, e.id))
        val t = main { a.tiles.single() }
        waitFor("edit playing") { t.player.isPlaying }
        // Snapshots of which part plays, where in it, and at what speed, each taken at one moment, and
        // in which time round the edit (it loops).
        data class Snap(val at: Long, val part: Int, val pos: Long, val playing: Boolean, val speed: Float, val round: Int)
        val snaps = mutableListOf<Snap>()
        var greenSeen = false
        var round = 0
        val end = SystemClock.uptimeMillis() + 45_000
        while (SystemClock.uptimeMillis() < end) {
            val s = main { Snap(SystemClock.uptimeMillis(), t.editIndex(), t.player.currentPosition, t.player.isPlaying, t.player.playbackParameters.speed, round) }
            if (s.part == 0 && snaps.lastOrNull()?.part == 2) round++
            snaps += s.copy(round = round)
            if (!greenSeen && s.part == 1 && s.pos in 300..1_500) greenSeen = near(centreColour(t), colors.getValue("green.mp4"))
            // Done once it has come round to the first part after the last, twice.
            if (round == 2) break
            Thread.sleep(40)
        }
        val order = snaps.map { it.part }.fold(mutableListOf<Int>()) { acc, i -> if (acc.lastOrNull() != i) acc += i; acc }
        // Speeds are measured the second time round. The first is the run's first moments with video:
        // the emulator is still settling after starting (other apps busy, VB Player's code checked as it
        // is first used, its start-up profile installed), and the screen stood still for up to 2.4 s
        // at a time in the middle part (CI run on 650e17a: measured 1.5× for 2×).
        fun inside(s: Snap, part: Int) = s.round == 1 && s.part == part && s.playing && s.pos in 250..(lens[part] - 250)
        // Each moment (one snapshot to the next) inside a part.
        fun moments(part: Int) = snaps.zipWithNext().filter { (a, b) -> inside(a, part) && inside(b, part) }
        // Where the video's time stood still for a while. On the emulator the sound output now and
        // then runs dry ("underrun" in the log), and the video's time, which follows the sound, waits
        // for it: that says nothing about the part's speed. Short stops are kept: the player's clock
        // runs a little ahead and then waits for the sound, so they are part of how fast it plays.
        fun stalls(part: Int): List<List<Pair<Snap, Snap>>> {
            val out = mutableListOf<List<Pair<Snap, Snap>>>()
            var run = mutableListOf<Pair<Snap, Snap>>()
            fun close() { if (run.sumOf { (a, b) -> b.at - a.at } >= STALL_MS) out += run }
            for (m in moments(part)) {
                val still = m.second.pos <= m.first.pos
                if (still && (run.isEmpty() || run.last().second === m.first)) {
                    run.add(m)
                } else {
                    close()
                    run = if (still) mutableListOf(m) else mutableListOf()
                }
            }
            close()
            return out
        }
        // How fast the video's own time goes by in a part, against the clock (2.0 = twice as fast).
        fun rate(part: Int): Double {
            val stalled = stalls(part).flatten().toSet()
            val counted = moments(part).filter { it !in stalled }
            val clock = counted.sumOf { (a, b) -> b.at - a.at }
            if (clock < 300) return -1.0
            return counted.sumOf { (a, b) -> b.pos - a.pos }.toDouble() / clock
        }
        fun stalledMs(part: Int) = stalls(part).flatten().sumOf { (a, b) -> b.at - a.at }
        fun stoodStill(part: Int) = moments(part).filter { (a, b) -> b.pos <= a.pos }.sumOf { (a, b) -> b.at - a.at }
        val middle = snaps.filter { inside(it, 1) }
        val last = snaps.filter { inside(it, 2) }
        log("edit: parts $order, speeds ${middle.map { it.speed }.distinct()} / ${last.map { it.speed }.distinct()}, " +
            "rates ${rate(1)} / ${rate(2)}, stood still ${stoodStill(1)} / ${stoodStill(2)} ms " +
            "(left out as the sound running dry: ${stalledMs(1)} / ${stalledMs(2)} ms), green=$greenSeen")
        // Each part's moments, for a look when it fails: clock ms : video ms.
        for (p in 1..2) log("edit part $p: " + moments(p).joinToString(" ") { (a, b) -> "${b.at - a.at}:${b.pos - a.pos}" })
        assertEquals("in order, then round again, twice", listOf(0, 1, 2, 0, 1, 2, 0), order.take(7))
        assertTrue("the middle part shows the green video", greenSeen)
        assertTrue("the middle part is set to 2×: ${middle.map { it.speed }}", middle.isNotEmpty() && middle.all { it.speed == 2f })
        assertTrue("the last part is set back to 1×: ${last.map { it.speed }}", last.isNotEmpty() && last.all { it.speed == 1f })
        assertEquals("the middle part plays twice as fast", 2.0, rate(1), 0.5)
        assertEquals("the last part at its own speed", 1.0, rate(2), 0.35)
    }

    /** Makes a video file from [e] with the exporter itself, and waits for it. */
    private fun exportNow(e: Edit, size: Pair<Int, Int>): Pair<File, androidx.media3.transformer.ExportResult> {
        val out = File(ctx.cacheDir, "test-export.mp4").also { made += it }
        val done = java.util.concurrent.CountDownLatch(1)
        val got = arrayOfNulls<androidx.media3.transformer.ExportResult>(1)
        val error = arrayOfNulls<String>(1)
        // Kept until it has finished.
        val exporter = main { Exporter(ctx) }
        main {
            exporter.start(e, size, out, object : Exporter.Listener {
                override fun onDone(result: androidx.media3.transformer.ExportResult) { got[0] = result; done.countDown() }
                override fun onError(message: String) { error[0] = message; done.countDown() }
            })
        }
        assertTrue("export finished in time", done.await(180, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error[0])
        return out to got[0]!!
    }

    /** Copies [plan] as it is (⬇ Same as source) with the copier itself, and waits for it. */
    private fun copyNow(plan: app.videobrowser.player.edits.Copier.Plan): Pair<File, androidx.media3.transformer.ExportResult> {
        val out = File(ctx.cacheDir, "test-copy.mp4").also { made += it }
        val done = java.util.concurrent.CountDownLatch(1)
        val got = arrayOfNulls<androidx.media3.transformer.ExportResult>(1)
        val error = arrayOfNulls<String>(1)
        val copier = main { app.videobrowser.player.edits.Copier(ctx) }
        main {
            copier.start(plan, out, object : Exporter.Listener {
                override fun onDone(result: androidx.media3.transformer.ExportResult) { got[0] = result; done.countDown() }
                override fun onError(message: String) { error[0] = message; done.countDown() }
            })
        }
        assertTrue("copy finished in time", done.await(120, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error[0])
        return out to got[0]!!
    }

    /** FFmpeg's "green" (#008000), as ci/device-tests.sh makes the scenes video: not Android's #00FF00. */
    private val FFMPEG_GREEN = Color.rgb(0, 128, 0)

    /** The colour in the middle of [file]'s picture at [ms]. */
    private fun colourIn(file: File, ms: Long): Int {
        val m = android.media.MediaMetadataRetriever()
        return try {
            m.setDataSource(file.path)
            val b = m.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)!!
            b.getPixel(b.width / 2, b.height / 2)
        } finally {
            m.release()
        }
    }

    @Test fun aTimelineSavedAsTheSourceIsCopiedFromKeyframes() {
        // Made by ci/device-tests.sh: red, green, blue, 3 s each, a keyframe every second, no sound.
        val f = File("/sdcard/Movies/vbtest-scenes.mp4")
        assertTrue("the scenes test video is there", f.canRead() && f.length() > 0)
        val v = VideoRef(Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 9_000)
        // Green from 3.5 s to 5.5 s, then blue from 6.4 s to 8 s.
        val plan = app.videobrowser.player.edits.Copier.plan(ctx, listOf(EditPart(v, 3_500, 5_500), EditPart(v, 6_400, 8_000)), 0)
        log("copy plan: ok ${plan.ok} ${plan.why ?: ""}, starts ${plan.pieces.map { it.startUs }} us, earlier by ${plan.shiftMs} ms, sound ${plan.sound}")
        assertTrue(plan.why ?: "", plan.ok)
        assertEquals("each part from the keyframe at or before its start", listOf(3_000_000L, 6_000_000L), plan.pieces.map { it.startUs })
        assertEquals("the furthest moved", 500L, plan.shiftMs)
        val t0 = SystemClock.uptimeMillis()
        val (out, r) = copyNow(plan)
        log("copy: ${r.durationMs} ms of video in ${SystemClock.uptimeMillis() - t0} ms, video ${r.videoConversionProcess} (encoder ${r.videoEncoderName}), ${r.fileSizeBytes} bytes")
        assertEquals("copied, not made anew", androidx.media3.transformer.ExportResult.CONVERSION_PROCESS_TRANSMUXED, r.videoConversionProcess)
        assertEquals("3 to 5.5 s, then 6 to 8 s", 4_500.0, r.durationMs.toDouble(), 200.0)
        val seen = listOf(200L, 2_300L, 2_800L, 4_300L).map { hex(colourIn(out, it)) }
        log("copy colours at 0.2, 2.3, 2.8, 4.3 s: $seen")
        assertTrue("green from its keyframe: $seen", near(colourIn(out, 200), FFMPEG_GREEN) && near(colourIn(out, 2_300), FFMPEG_GREEN))
        assertTrue("then blue: $seen", near(colourIn(out, 2_800), Color.BLUE) && near(colourIn(out, 4_300), Color.BLUE))
    }

    @Test fun oneClipSavedAsTheSourceKeepsItsExactStart() {
        val f = File("/sdcard/Movies/vbtest-scenes.mp4")
        assertTrue("the scenes test video is there", f.canRead() && f.length() > 0)
        val v = VideoRef(Uri.fromFile(f).toString(), f.name, f.length(), durationMs = 9_000)
        // 2.5 s to 4.5 s: half a second of red, then green. One part keeps its start (no keyframe there).
        val plan = app.videobrowser.player.edits.Copier.plan(ctx, listOf(EditPart(v, 2_500, 4_500)), 0)
        assertTrue(plan.why ?: "", plan.ok)
        assertEquals(listOf(2_500_000L), plan.pieces.map { it.startUs })
        assertEquals(0L, plan.shiftMs)
        val (out, r) = copyNow(plan)
        log("one clip copied: ${r.durationMs} ms, video ${r.videoConversionProcess}, optimization ${r.optimizationResult}, encoder ${r.videoEncoderName}")
        assertEquals("2 s", 2_000.0, r.durationMs.toDouble(), 600.0)
        val seen = listOf(150L, 1_000L).map { hex(colourIn(out, it)) }
        log("one clip colours at 0.15 and 1 s: $seen")
        assertTrue("red at its start (2.65 s of the video): $seen", near(colourIn(out, 150), Color.RED))
        assertTrue("green after 3 s of the video: $seen", near(colourIn(out, 1_000), FFMPEG_GREEN))
    }

    @Test fun exportedTitleAndTimedCaptionAppearAtTheirOwnTimesWithAMusicTrack() {
        val red = video("red.mp4")
        val layers = app.videobrowser.player.data.TimelineLayers(
            title = "OPENING", captions = listOf(app.videobrowser.player.data.TimedCaption(3100, 4200, "CAPTION")),
            music = video("green.mp4").uri, musicVolume = .5f,
        )
        val edit = Edit("layers", "Layers", listOf(EditPart(red, 0, 5000, volume = 0f)), layers = layers)
        val (out, result) = exportNow(edit, 480 to 270)
        assertTrue("the music was encoded", result.audioMimeType != null)
        assertEquals(5000.0, result.durationMs.toDouble(), 300.0)
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(out.path)
            fun whites(ms: Long, top: Boolean): Int {
                val frame = requireNotNull(retriever.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST))
                try {
                    val start = if (top) 0 else frame.height / 2
                    val end = if (top) frame.height / 2 else frame.height
                    var count = 0
                    for (y in start until end) for (x in 0 until frame.width) {
                        val p = frame.getPixel(x, y)
                        if (Color.red(p) > 175 && Color.green(p) > 175 && Color.blue(p) > 175) count++
                    }
                    return count
                } finally { frame.recycle() }
            }
            assertTrue("opening title above the picture", whites(500, true) > 15)
            assertTrue("caption after the title", whites(3500, false) > 15)
            assertEquals("title ends", 0, whites(3500, true))
            assertEquals("caption ends", 0, whites(4650, false))
        } finally { retriever.release() }
    }

    @Test fun theGridIsSavedAsOneVideoWithEachInItsPlace() {
        val vs = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4").map { video(it) }
        val parts = vs.map { EditPart(it, 1_000, 3_000) }
        val out = File(ctx.cacheDir, "test-grid.mp4").also { made += it }
        val done = java.util.concurrent.CountDownLatch(1)
        val got = arrayOfNulls<androidx.media3.transformer.ExportResult>(1)
        val error = arrayOfNulls<String>(1)
        val maker = main { app.videobrowser.player.edits.GridMaker(ctx) }
        main {
            maker.start(parts, 2, out, object : Exporter.Listener {
                override fun onDone(result: androidx.media3.transformer.ExportResult) { got[0] = result; done.countDown() }
                override fun onError(message: String) { error[0] = message; done.countDown() }
            })
        }
        assertTrue("grid finished in time", done.await(180, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error[0])
        val r = got[0]!!
        log("grid: ${r.durationMs} ms, ${r.width}x${r.height}, video ${r.videoEncoderName}, audio ${r.audioEncoderName}")
        assertEquals("2 s", 2_000.0, r.durationMs.toDouble(), 300.0)
        val m = android.media.MediaMetadataRetriever()
        try {
            m.setDataSource(out.path)
            assertEquals("1920", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
            assertEquals("1080", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            assertEquals("with the third one's sound", "yes", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            val b = m.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)!!
            fun at(x: Float, y: Float) = b.getPixel((b.width * x).toInt(), (b.height * y).toInt())
            val seen = listOf(at(0.25f, 0.25f), at(0.75f, 0.25f), at(0.25f, 0.75f), at(0.75f, 0.75f))
            log("grid quarters: ${seen.map { hex(it) }}")
            listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4").forEachIndexed { i, name ->
                assertTrue("$name in its place: ${seen.map { hex(it) }}", near(seen[i], colors.getValue(name)))
            }
        } finally {
            m.release()
        }
    }

    @Test fun aVideoTurnedForGoodIsCopiedWithItsNewTurn() {
        val red = video("red.mp4")
        val out = File(ctx.cacheDir, "test-turned.mp4").also { made += it }
        val done = java.util.concurrent.CountDownLatch(1)
        val got = arrayOfNulls<androidx.media3.transformer.ExportResult>(1)
        val error = arrayOfNulls<String>(1)
        val copier = main { app.videobrowser.player.edits.Copier(ctx) }
        main {
            copier.startTurned(red, 90, out, object : Exporter.Listener {
                override fun onDone(result: androidx.media3.transformer.ExportResult) { got[0] = result; done.countDown() }
                override fun onError(message: String) { error[0] = message; done.countDown() }
            })
        }
        assertTrue("turned in time", done.await(120, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error[0])
        val r = got[0]!!
        val m = android.media.MediaMetadataRetriever()
        try {
            m.setDataSource(out.path)
            val rot = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            log("turned: video ${r.videoConversionProcess}, rotation $rot, ${r.fileSizeBytes} bytes from ${red.size}")
            assertEquals("copied, not made anew", androidx.media3.transformer.ExportResult.CONVERSION_PROCESS_TRANSMUXED, r.videoConversionProcess)
            assertEquals("a quarter turn to the right", "90", rot)
        } finally {
            m.release()
        }
    }

    @Test fun aQueuedVideoPlaysWhenTheOneBeforeEnds() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        main { app.videobrowser.player.player.PlayQueue.clear(false); app.videobrowser.player.player.PlayQueue.add(listOf(green), private = false, next = true) }
        val a = player(PlayerActivity.intent(ctx, listOf(red)))
        waitFor("playing", 20_000) { a.tiles.size == 1 && playing(a.tiles[0]) }
        val t = a.tiles[0]
        main { t.player.seekTo(maxOf(0L, t.player.duration - 1_000)) }
        try {
            waitFor("the queued one playing", 30_000) { t.ref?.key == green.key && playing(t) }
        } catch (e: AssertionError) {
            val state = main {
                "tile ${t.ref?.name} mode ${t.mode} state ${t.player.playbackState} repeat ${t.player.repeatMode} at ${t.player.currentPosition}/${t.player.duration} " +
                    "playing ${t.player.isPlaying}; waiting ${app.videobrowser.player.player.PlayQueue.size(false)}; hasQueue ${a.hasQueue()}"
            }
            log("queue: $state")
            throw AssertionError("${e.message}: $state")
        }
        log("queue: now ${main { t.ref?.name }}, waiting ${main { app.videobrowser.player.player.PlayQueue.size(false) }}")
        assertEquals(0, main { app.videobrowser.player.player.PlayQueue.size(false) })
    }

    @Test fun nightSoundWorksOnAVideosSound() {
        if (Build.VERSION.SDK_INT < 28) return
        main { app.videobrowser.player.data.Prefs.nightSound = true }
        try {
            val a = player(PlayerActivity.intent(ctx, listOf(video("red.mp4"))))
            waitFor("playing", 20_000) { a.tiles.size == 1 && playing(a.tiles[0]) }
            try {
                waitFor("night sound on", 10_000) { a.tiles[0].nightActive() }
            } catch (e: AssertionError) {
                val why = main { "session ${a.tiles[0].player.audioSessionId}, ${a.tiles[0].nightError}" }
                log("night sound: $why")
                throw AssertionError("${e.message}: $why")
            }
            log("night sound: on, session ${main { a.tiles[0].player.audioSessionId }}")
        } finally {
            main { app.videobrowser.player.data.Prefs.nightSound = false }
        }
    }

    @Test fun onAWideScreenTheLibraryAndThePlayerShareIt() {
        if (Build.VERSION.SDK_INT < 30) return
        val ui = inst.uiAutomation
        fun shell(cmd: String) = ui.executeShellCommand(cmd).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
        // The test emulator never turns its screen (it stays 320×640 however it's asked), so it's
        // given a wide screen instead, as a tablet or a phone held sideways has.
        shell("wm size 1280x720")
        try {
            val s = ActivityScenario.launch(MainActivity::class.java)
            scenarios += s
            var home: MainActivity? = null
            s.onActivity { home = it }
            try {
                waitFor("the library on a wide screen", 20_000) { home!!.resources.configuration.screenWidthDp > home!!.resources.configuration.screenHeightDp || home!!.window.decorView.width > home!!.window.decorView.height }
            } catch (e: AssertionError) {
                val state = main { "config ${home!!.resources.configuration.screenWidthDp}x${home!!.resources.configuration.screenHeightDp} dp, window ${home!!.window.decorView.width}x${home!!.window.decorView.height}, rotation ${home!!.display?.rotation}" } +
                    "; " + shell("wm size").trim() + "; " + shell("dumpsys window displays").lineSequence().filter { "mRotation" in it || "mDisplayRotation" in it || "rotation=" in it }.take(3).joinToString(" | ") { it.trim() }
                log("side by side: $state")
                throw AssertionError("${e.message}: $state")
            }
            val application = ctx.applicationContext as android.app.Application
            val got = java.util.concurrent.atomic.AtomicReference<PlayerActivity?>()
            val watch = object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) { if (activity is PlayerActivity) got.compareAndSet(null, activity) }
                override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
            application.registerActivityLifecycleCallbacks(watch)
            try {
                // As a tap on a tile does: the player opened from the library.
                main { home!!.startActivity(PlayerActivity.intent(home!!, listOf(video("red.mp4")))) }
                waitFor("the player open", 30_000) { got.get() != null }
            } finally {
                application.unregisterActivityLifecycleCallbacks(watch)
            }
            val p = got.get()!!.also { opened += it }
            waitFor("it plays", 20_000) { p.tiles.size == 1 && playing(p.tiles[0]) }
            val screen = main { p.windowManager.maximumWindowMetrics.bounds.width() }
            if (app.videobrowser.player.ui.SideBySide.supported(ctx)) {
                waitFor("the player beside the library", 10_000) { app.videobrowser.player.ui.SideBySide.isBeside(p) }
                val (pw, hw) = main { p.window.decorView.width to home!!.window.decorView.width }
                log("side by side: library $hw px, player $pw px of $screen px")
                assertTrue("the player has the right part: $pw of $screen", pw in (screen * 0.45).toInt()..(screen * 0.75).toInt())
                assertTrue("the library stays on the left: $hw of $screen", hw in (screen * 0.25).toInt()..(screen * 0.55).toInt())
                assertTrue("the library is still showing", main { !home!!.isFinishing } && s.state.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
                // Back closes the player: the library has the whole screen again.
                main { p.finish() }
                waitFor("the library fills the screen", 10_000) { home!!.window.decorView.width >= screen * 0.9 }
            } else {
                // No side-by-side on this phone: the player covers the screen, as before.
                log("side by side: not available on this device; the player covers the screen")
                assertTrue("not embedded", !app.videobrowser.player.ui.SideBySide.isBeside(p))
                assertTrue("whole width", main { p.window.decorView.width } >= screen * 0.9)
            }
        } finally {
            shell("wm size reset")
        }
    }

    @Test fun partsBlendedOneIntoTheNextMixInTheSavedFile() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        // 2 s of red, then 2 s of green, blended over 1 s: 3 s in all, both at once from 1 s to 2 s.
        val e = Edit(Store.newEditId(), "Blended", listOf(EditPart(red, 1_000, 3_000), EditPart(green, 1_000, 3_000)), fadeMs = 1_000, blend = true)
        val (out, r) = exportNow(e, ExportPlan.outputSize(320, 180))
        log("blend: ${r.durationMs} ms, ${r.width}x${r.height}")
        assertEquals("2 + 2 less the 1 s blend", 3_000.0, r.durationMs.toDouble(), 300.0)
        val seen = listOf(400L, 1_500L, 2_600L).map { hex(colourIn(out, it)) }
        log("blend colours at 0.4, 1.5, 2.6 s: $seen")
        val mid = colourIn(out, 1_500)
        assertTrue("red first: $seen", near(colourIn(out, 400), colors.getValue("red.mp4")))
        assertTrue("half and half in the middle of the blend: $seen", near(mid, Color.rgb(128, 64, 0)))
        assertTrue("then green: $seen", near(colourIn(out, 2_600), colors.getValue("green.mp4")))
    }

    @Test fun anEditIsSavedAsAVideoFile() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        val blue = video("blue.mp4")
        val e = Edit(Store.newEditId(), "Saved", listOf(
            EditPart(red, 1_000, 4_000),                                 // 3 s
            EditPart(green, 5_000, 9_000, speed = 2f),                   // 4 s at 2×: 2 s
            EditPart(blue, 2_000, 4_000, zoom = Zoom(2f, 0.5f, 0.5f)),   // 2 s, zoomed in
        ))
        val (out, r) = exportNow(e, ExportPlan.outputSize(320, 180))
        log("export: ${r.durationMs} ms, ${r.width}x${r.height}, ${r.fileSizeBytes} bytes, video ${r.videoEncoderName}, audio ${r.audioEncoderName}")
        assertEquals("3 s + 2 s + 2 s", 7_000.0, r.durationMs.toDouble(), 400.0)
        val m = android.media.MediaMetadataRetriever()
        try {
            m.setDataSource(out.path)
            assertEquals("yes", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
            assertEquals("sound all the way", "yes", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            assertEquals("320", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
            assertEquals("180", m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            fun colourAt(ms: Long): Int {
                val b = m.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)!!
                return b.getPixel(b.width / 2, b.height / 2)
            }
            val seen = listOf(1_500L, 4_000L, 6_000L).map { hex(colourAt(it)) }
            log("export colours at 1.5 s, 4 s, 6 s: $seen")
            assertTrue("red first: $seen", near(colourAt(1_500), colors.getValue("red.mp4")))
            assertTrue("then green: $seen", near(colourAt(4_000), colors.getValue("green.mp4")))
            assertTrue("then blue: $seen", near(colourAt(6_000), colors.getValue("blue.mp4")))
        } finally {
            m.release()
        }
    }

    @Test fun anEditWithFadesGoesDarkBetweenItsPartsInTheSavedFile() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        val e = Edit(Store.newEditId(), "Fades", listOf(EditPart(red, 1_000, 4_000), EditPart(green, 1_000, 4_000)), fadeMs = 1_000)
        val (out, r) = exportNow(e, ExportPlan.outputSize(320, 180))
        log("faded export: ${r.durationMs} ms, ${r.width}x${r.height}")
        val m = android.media.MediaMetadataRetriever()
        try {
            m.setDataSource(out.path)
            fun level(ms: Long): Int {
                val b = m.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)!!
                val c = b.getPixel(b.width / 2, b.height / 2)
                return maxOf(Color.red(c), Color.green(c), Color.blue(c))
            }
            val seen = listOf(1_500L, 2_900L, 3_100L, 4_500L).map { it to level(it) }
            log("faded export brightness (ms to brightest channel): $seen")
            val (mid1, end1, start2, mid2) = seen.map { it.second }
            assertTrue("red bright in the middle of its part: $seen", mid1 > 200)
            assertTrue("dark just before the change: $seen", end1 < mid1 / 2)
            assertTrue("dark just after it: $seen", start2 < mid2 / 2)
            assertTrue("green bright again: $seen", mid2 > 90)
        } finally {
            m.release()
        }
    }

    @Test fun anEditIsSavedAsAGifThatPlaysItsParts() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        val e = Edit(Store.newEditId(), "Moment", listOf(EditPart(red, 1_000, 2_000), EditPart(green, 1_000, 2_000)))
        val out = File(ctx.cacheDir, "test-export.gif").also { made += it }
        val done = java.util.concurrent.CountDownLatch(1)
        val error = arrayOfNulls<String>(1)
        val maker = main { app.videobrowser.player.edits.GifMaker(ctx) }
        val size = ExportPlan.gifSize(320, 180, ExportPlan.STANDARD)
        main {
            maker.start(e, size, ExportPlan.STANDARD, out, object : app.videobrowser.player.edits.GifMaker.Listener {
                override fun onDone() = done.countDown()
                override fun onError(message: String) { error[0] = message; done.countDown() }
            })
        }
        assertTrue("GIF made in time", done.await(120, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error[0])
        val bytes = out.readBytes()
        log("gif: ${bytes.size} bytes, $size")
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        @Suppress("DEPRECATION")
        val movie = android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size)!!
        assertEquals("20 pictures, a tenth of a second each", 2_000, movie.duration())
        assertEquals(size.first, movie.width())
        assertEquals(size.second, movie.height())
        @Suppress("DEPRECATION")
        fun colourAt(ms: Int): Int {
            val b = Bitmap.createBitmap(movie.width(), movie.height(), Bitmap.Config.ARGB_8888)
            movie.setTime(ms)
            movie.draw(android.graphics.Canvas(b), 0f, 0f)
            return b.getPixel(b.width / 2, b.height / 2)
        }
        val seen = listOf(500, 1_500).map { hex(colourAt(it)) }
        log("gif colours at 0.5 s and 1.5 s: $seen")
        assertTrue("red first: $seen", near(colourAt(500), colors.getValue("red.mp4")))
        assertTrue("then green: $seen", near(colourAt(1_500), colors.getValue("green.mp4")))
    }

    @Test fun twoVideosPlayInSync() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(red, green)))
        val (t0, t1) = main { a.tiles[0] to a.tiles[1] }
        waitFor("both playing") { playing(t0) && playing(t1) }
        // Far apart to begin with; in sync from the start brings them together.
        main { t1.player.seekTo(6_000) }
        main { a.startSync(fromStart = true) }
        Thread.sleep(1_500)
        val gaps = (0 until 15).map { Thread.sleep(200); main { abs(t0.player.currentPosition - t1.player.currentPosition) } }
        log("sync: gaps while playing (ms) $gaps")
        assertTrue("in step: $gaps", gaps.count { it < 300 } >= 12)
        // The first moves on: the other follows; paused, it pauses.
        main { t0.player.seekTo(10_000) }
        Thread.sleep(1_200)
        val after = main { abs(t0.player.currentPosition - t1.player.currentPosition) }
        log("sync: after a jump, ${after} ms apart")
        assertTrue("followed the jump: $after", after < 300)
        main { t0.player.playWhenReady = false }
        Thread.sleep(700)
        assertTrue("paused with it", !main { t1.player.playWhenReady })
    }

    @Test fun anEditWithFadesDarkensThePictureAsItChangesPart() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        val e = Store.saveEdit(Edit(Store.newEditId(), "Fades", listOf(EditPart(red, 0, 3_000), EditPart(green, 0, 3_000)), fadeMs = 1_000))
        val a = player(PlayerActivity.editIntent(ctx, e.id))
        val t = main { a.tiles.single() }
        waitFor("edit playing") { t.player.isPlaying }
        // A slow emulator can be well into the first part before looking starts: from just before its clear middle.
        main { t.player.seekTo(0, 500) }
        Thread.sleep(100)
        data class Snap(val part: Int, val pos: Long, val dark: Float)
        val snaps = mutableListOf<Snap>()
        val end = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < end) {
            val s = main { Snap(t.editIndex(), t.player.currentPosition, t.fadeForTest()) }
            snaps += s
            if (s.part == 1 && s.pos > 1_500) break
            Thread.sleep(30)
        }
        val darkest = snaps.maxOf { it.dark }
        log("playback fade: darkest $darkest, " + snaps.filter { it.dark > 0f }.joinToString(" ") { "${it.part}@${it.pos}:${"%.2f".format(it.dark)}" })
        assertTrue("reached the second part", snaps.any { it.part == 1 })
        assertTrue("darkens at the change: $darkest", darkest > 0.5f)
        assertTrue("clear in the middle of a part", snaps.any { it.part == 0 && it.pos in 1_000..2_000 && it.dark == 0f })
    }

    @Test fun savedEditsGoToMoviesAndPrivateOnesStayPrivate() {
        val red = video("red.mp4")
        val green = video("green.mp4")
        Store.setPrivate(listOf(green), true)
        val normal = Store.saveEdit(Edit(Store.newEditId(), "VB test edit", listOf(EditPart(red, 0, 2_000))))
        val secret = Store.saveEdit(Edit(Store.newEditId(), "VB test secret", listOf(EditPart(green, 0, 2_000))))
        val results = java.util.concurrent.ConcurrentHashMap<String, Exports.Done>()
        // From a screen of the app, as with the menu (an app in the background may not start this kind of work).
        val s = ActivityScenario.launch<EditsActivity>(EditsActivity.intent(ctx))
        scenarios += s
        main {
            Exports.addListener { Exports.last?.let { results[it.editId] = it } }
            app.videobrowser.player.data.Privacy.lock()
            assertTrue("public export is accepted while locked", Exports.start(ctx, normal))
            assertTrue("private export is refused while locked", !Exports.start(ctx, secret))
            assertEquals("refused private export is not queued", null, Exports.job(secret.id))
            app.videobrowser.player.data.Privacy.unlock()
            assertTrue("private export is accepted after unlocking", Exports.start(ctx, secret))
        }
        waitFor("both saved", 180_000) { results.size == 2 }
        val n = results.getValue(normal.id)
        val p = results.getValue(secret.id)
        log("saved: ${n.video} / ${p.video}, errors ${n.error} / ${p.error}")
        assertEquals(null, n.error)
        assertEquals(null, p.error)
        // The normal one is in the phone's Movies/VB Player, in Android's media library.
        val uri = Uri.parse(n.video!!.uri)
        inserted += uri
        assertEquals("content", uri.scheme)
        ctx.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION), null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Movies/VB Player/", c.getString(0))
            assertTrue(c.getString(1), c.getString(1).startsWith("VB test edit"))
        }
        // The private one is in VB Player's own storage, and private.
        val f = File(Uri.parse(p.video!!.uri).path!!)
        made += f
        assertTrue(f.isFile && f.length() > 0)
        assertTrue(VideoFiles.isPrivateFile(ctx, p.video!!.uri))
        assertTrue(main { Store.isPrivate(p.video!!.key) })
    }

    @Test fun aSaveCancelledWhileItIsCopiedLeavesNothingInMovies() {
        if (Build.VERSION.SDK_INT < 30) return
        video("red.mp4")
        val madeFile = File(ctx.cacheDir, "cancel-test.mp4").also { File(ctx.filesDir, "red.mp4").copyTo(it, overwrite = true); made += it }
        val r = runCatching { VideoFiles.publish(ctx, madeFile, "VB cancel test.mp4", 20_000, 320, 180) { true } }
        assertTrue("stopped: ${r.exceptionOrNull()}", r.exceptionOrNull() is java.util.concurrent.CancellationException)
        // A video it's made from hidden while it was copied: it isn't put out either, and the made
        // file is still there, to be kept privately instead.
        val hidden = runCatching { VideoFiles.publish(ctx, madeFile, "VB cancel test.mp4", 20_000, 320, 180, staysPrivate = { true }) }
        assertTrue("kept back: ${hidden.exceptionOrNull()}", hidden.exceptionOrNull() is VideoFiles.BecamePrivate)
        assertTrue(madeFile.exists())
        val kept = VideoFiles.keepPrivate(ctx, madeFile, "VB cancel test.mp4", 20_000, 320, 180)
        made += File(Uri.parse(kept.uri).path!!)
        assertTrue(VideoFiles.isPrivateFile(ctx, kept.uri))
        // Nothing like it in the media library, not even an unfinished (pending) entry.
        val args = android.os.Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("VB cancel test%"))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val found = ctx.contentResolver.query(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), arrayOf(MediaStore.Video.Media._ID), args, null)?.use { it.count } ?: -1
        assertEquals(0, found)
    }

    @Test fun aSubtitleFileShowsWhileTheVideoPlays() {
        val r = video("blue.mp4")
        val srt = File(ctx.filesDir, "blue.srt").apply {
            writeText("1\n00:00:00,500 --> 00:00:19,000\nBlue all the way\n")
            made += this
        }
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { t.player.isPlaying }
        var problem: String? = "not answered"
        main { t.loadSubtitleFile(Uri.fromFile(srt), "blue.srt") { problem = it } }
        waitFor("subtitles read") { problem != "not answered" }
        assertEquals(null, problem)
        waitFor("the line showing") { t.subtitleText() == "Blue all the way" }
        log("subtitles: '${main { t.subtitleText() }}' at ${main { t.player.currentPosition }} ms")
        screenshot("subtitles")
    }

    @Test fun aFrameIsSavedAsAPictureAndTheBoostTurnsOn() {
        val r = video("blue.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        // 🔊 Android's loudness effect on the tile's sound.
        main { t.setBoost(200) }
        assertTrue("boost on", main { t.boostActive() })
        main { t.setBoost(100) }
        assertTrue("and off", !main { t.boostActive() })
        // 📷 The exact frame, full size, into Pictures/VB Player.
        if (Build.VERSION.SDK_INT < 29) return
        var saved: Uri? = null
        var answered = false
        main { a.saveFrame(t, zoomed = false) { saved = it; answered = true } }
        waitFor("saved", 30_000) { answered }
        val uri = saved!!
        inserted += uri
        val bmp = ctx.contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
        log("frame: ${bmp.width}x${bmp.height}, centre ${hex(bmp.getPixel(bmp.width / 2, bmp.height / 2))}")
        assertEquals(320, bmp.width)
        assertEquals(180, bmp.height)
        assertTrue(near(bmp.getPixel(bmp.width / 2, bmp.height / 2), colors.getValue("blue.mp4")))
        ctx.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.RELATIVE_PATH), null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Pictures/VB Player/", c.getString(0))
        }
    }

    /**
     * The colour at a point of a view as VB Player's window shows it (its picture turned, scaled and
     * mirrored as drawn). Copied from the window rather than from a picture of the whole screen:
     * on the emulator, Android sometimes puts another app's "isn't responding" box over everything.
     */
    private fun windowColour(a: Activity, v: View, fx: Float, fy: Float): Int {
        val at = IntArray(2)
        val bmp = main {
            v.getLocationInWindow(at)
            Bitmap.createBitmap(a.window.decorView.width, a.window.decorView.height, Bitmap.Config.ARGB_8888)
        }
        val done = java.util.concurrent.CountDownLatch(1)
        var result = -1
        main {
            android.view.PixelCopy.request(a.window, bmp, { result = it; done.countDown() }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
        assertTrue("copied the window", done.await(5, java.util.concurrent.TimeUnit.SECONDS) && result == android.view.PixelCopy.SUCCESS)
        return bmp.getPixel((at[0] + v.width * fx).toInt(), (at[1] + v.height * fy).toInt())
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test fun jobsPreviewUsesTheAcceptedCropAndLookAcrossParts() {
        // Both sources have red on the left and blue on the right.
        val plain = video("halves.mp4").copy(durationMs = 10_000)
        val copy = File(ctx.cacheDir, "jobs-framing-halves.mp4").also { made += it }
        File(requireNotNull(Uri.parse(plain.uri).path)).copyTo(copy, overwrite = true)
        val framed = plain.copy(uri = Uri.fromFile(copy).toString(), name = copy.name)
        val edit = Edit("job-framing", "Framed parts", listOf(
            EditPart(plain, 0, 6_000),
            EditPart(framed, 0, 6_000, zoom = Zoom(2f, .75f, .5f)),
        ))
        main {
            // Mirroring puts red on the right. The off-centre crop keeps that half.
            Store.setLook(framed, Look(mirror = true))
            Exports.current = Exports.Job(edit.id, edit.name, false).apply { render = AcceptedRender.capture(edit) }
            Store.setLook(framed, Look())
        }
        val scenario = ActivityScenario.launch<JobsActivity>(JobsActivity.intent(ctx))
        scenarios += scenario
        lateinit var view: PlayerView
        scenario.onActivity { activity ->
            activity.window.decorView.findNamed("jobs:preview0")!!.performClick()
            val preview = activity.window.decorView.findNamed("jobs:preview") as ClipPreview
            view = preview.getChildAt(0) as PlayerView
        }
        val surface = main { view.videoSurfaceView as SurfaceView }
        val frame = Bitmap.createBitmap(48, 27, Bitmap.Config.ARGB_8888)
        fun expectPart(index: Int, left: Int, right: Int) {
            val deadline = SystemClock.uptimeMillis() + 25_000
            var seen = Color.BLACK to Color.BLACK
            while (SystemClock.uptimeMillis() < deadline) {
                if (main { view.player?.currentMediaItemIndex == index && surface.holder.surface.isValid }) {
                    val copied = CountDownLatch(1)
                    var status = -1
                    PixelCopy.request(surface, frame, { status = it; copied.countDown() }, Handler(Looper.getMainLooper()))
                    if (copied.await(2, TimeUnit.SECONDS) && status == PixelCopy.SUCCESS) {
                        seen = frame.getPixel(12, 13) to frame.getPixel(36, 13)
                        if (near(seen.first, left) && near(seen.second, right)) return
                    }
                }
                Thread.sleep(100)
            }
            throw AssertionError("Part $index expected ${hex(left)}/${hex(right)}, saw ${hex(seen.first)}/${hex(seen.second)}; " +
                "player error: ${main { view.player?.playerError }}")
        }
        try {
            expectPart(0, Color.RED, Color.BLUE)
            main { view.player!!.seekTo(1, 1_000) }
            expectPart(1, Color.RED, Color.RED)
            main { view.player!!.seekTo(0, 1_000) }
            expectPart(0, Color.RED, Color.BLUE)
        } finally {
            scenario.close()
            frame.recycle()
        }
    }

    @Test fun aTurnedPictureTurnsOnScreenInSavedFramesAndInSavedEdits() {
        // A video red on its left half and blue on its right: a quarter turn clockwise puts red on top.
        val r = video("halves.mp4").copy(durationMs = 10_000)
        Store.setLook(r, app.videobrowser.player.data.Look(turn = 90))
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        main { a.lockForKids() } // the controls out of the way
        Thread.sleep(800)
        val top = windowColour(a, t, 0.5f, 0.35f)
        val bottom = windowColour(a, t, 0.5f, 0.65f)
        log("turned in the window: above ${hex(top)}, below ${hex(bottom)}")
        assertTrue("red above: ${hex(top)}", near(top, Color.RED))
        assertTrue("blue below: ${hex(bottom)}", near(bottom, Color.BLUE))
        // 📷 A saved frame is turned the same way.
        if (Build.VERSION.SDK_INT >= 29) {
            var saved: Uri? = null
            var answered = false
            main { a.saveFrame(t, zoomed = false) { saved = it; answered = true } }
            waitFor("saved", 30_000) { answered }
            inserted += saved!!
            val bmp = ctx.contentResolver.openInputStream(saved!!)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
            log("turned frame: ${bmp.width}x${bmp.height}, top ${hex(bmp.getPixel(bmp.width / 2, bmp.height / 4))}")
            assertEquals(180, bmp.width)
            assertEquals(320, bmp.height)
            assertTrue(near(bmp.getPixel(bmp.width / 2, bmp.height / 4), Color.RED))
            assertTrue(near(bmp.getPixel(bmp.width / 2, bmp.height * 3 / 4), Color.BLUE))
        }
        // ⬇ A saved edit is turned the same way too, and upright in size.
        val e = Edit(Store.newEditId(), "Turned", listOf(EditPart(r, 1_000, 3_000)))
        val (out, res) = exportNow(e, ExportPlan.outputSize(180, 320))
        log("turned export: ${res.width}x${res.height}")
        val m = android.media.MediaMetadataRetriever()
        try {
            m.setDataSource(out.path)
            val f = m.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)!!
            log("turned export frame: ${f.width}x${f.height}, top ${hex(f.getPixel(f.width / 2, f.height / 4))}, bottom ${hex(f.getPixel(f.width / 2, f.height * 3 / 4))}")
            assertTrue("upright", f.height > f.width)
            assertTrue("red on top", near(f.getPixel(f.width / 2, f.height / 4), Color.RED))
            assertTrue("blue below", near(f.getPixel(f.width / 2, f.height * 3 / 4), Color.BLUE))
        } finally {
            m.release()
        }
    }

    /** One finger dragged from (x0, y0) to (x1, y1) in the window of the last [point], like a real touch (through the screen). */
    private fun dragTo(x0: Float, y0: Float, x1: Float, y1: Float) {
        val root = touchRoot!!
        val t = SystemClock.uptimeMillis()
        main { root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y0, 0)) }
        for (i in 1..12) {
            val f = i / 12f
            main { root.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16L, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0)) }
            Thread.sleep(16)
        }
        main { root.dispatchTouchEvent(MotionEvent.obtain(t, t + 220, MotionEvent.ACTION_UP, x1, y1, 0)) }
        Thread.sleep(400)
    }

    @Test fun aPictureCutOffAtItsSidesIsDraggedToShowTheRest() {
        // Fill on: a video red on its left half and blue on its right fills the upright screen,
        // its sides cut off, the two halves meeting in the middle.
        app.videobrowser.player.data.Prefs.fill = true
        val r = video("halves.mp4").copy(durationMs = 10_000)
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        Thread.sleep(500)
        assertTrue("cut off at the sides", main { t.zoom.slackX } > main { t.width } / 4f)
        val (x, y) = point(t, 0.5f, 0.5f)
        val w = main { t.width }.toFloat()
        // Dragged right a quarter of the tile: the middle shows the red half.
        dragTo(x - w / 8, y, x + w / 8, y)
        val right = windowColour(a, t, 0.5f, 0.5f)
        log("dragged right: middle ${hex(right)}, moved ${main { t.textureView().translationX }} px, zoom ${main { t.zoom.k }}")
        assertTrue("red in the middle: ${hex(right)}", near(right, Color.RED))
        assertEquals(1f, main { t.zoom.k }, 0.01f)
        // Then back past the middle: the blue half.
        dragTo(x + w / 4, y, x - w / 4, y)
        val left = windowColour(a, t, 0.5f, 0.5f)
        log("dragged left: middle ${hex(left)}")
        assertTrue("blue in the middle: ${hex(left)}", near(left, Color.BLUE))
        // With the controls away, a drag moves it and they stay away; a tap brings them back.
        main { a.javaClass.getDeclaredMethod("setControls", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, false) }
        Thread.sleep(500)
        dragTo(x - w / 4, y, x + w / 4, y)
        val away = main { t.controlsVisible() }
        val middle = windowColour(a, t, 0.5f, 0.5f)
        log("controls away, dragged right: controls ${if (away) "back" else "away"}, middle ${hex(middle)}")
        assertTrue("the controls stay away", !away)
        assertTrue("red in the middle again: ${hex(middle)}", near(middle, Color.RED))
        tap(x, y)
        Thread.sleep(500)
        assertTrue("a tap brings them back", main { t.controlsVisible() })
        assertTrue("and doesn't pause", main { t.player.playWhenReady })
    }

    @Test fun aVideoAndAClipStartAgainWhenTheyEnd() {
        // A video, near its end: it goes round to the start and plays on.
        val r = video("halves.mp4").copy(durationMs = 10_000)
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        main { t.player.seekTo(8_500) }
        waitFor("started again", 8_000) { t.player.currentPosition in 200..3_000 && t.player.isPlaying }
        log("video restart: at ${main { t.player.currentPosition }} ms, playing")
        main { a.finish() }
        // A clip set to play once: with "play it again" (as VB Player comes) it goes round too.
        val b = video("blue.mp4")
        val clip = Store.addClip(b, 2_000, 3_500, 1, 0, null)
        val p = player(PlayerActivity.clipIntent(ctx, ClipRef(b, clip), 1))
        val ct = main { p.tiles.single() }
        waitFor("clip playing") { ct.player.isPlaying }
        val seen = mutableListOf<Long>()
        repeat(34) { Thread.sleep(150); seen += main { ct.player.currentPosition } }
        val wraps = seen.zipWithNext().count { (x, y) -> y < x - 500 }
        log("clip restart: wrapped $wraps times, still looping ${main { ct.loop != null }}, playing ${main { ct.player.isPlaying }}")
        assertTrue("went round more than once: $seen", wraps >= 2)
        assertTrue("stays inside the clip", seen.all { it in 1_400..3_900 })
        assertTrue(main { ct.player.isPlaying })
        main { p.finish() }
        // Set to stop instead (⚙ Settings): it plays once and stops at B.
        app.videobrowser.player.data.Prefs.atEnd = "stop"
        val q = player(PlayerActivity.clipIntent(ctx, ClipRef(b, clip), 1))
        val st = main { q.tiles.single() }
        waitFor("clip playing") { st.player.isPlaying }
        waitFor("stopped at B", 8_000) { !st.player.playWhenReady && st.loop == null }
        log("clip, set to stop: stopped at ${main { st.player.currentPosition }} ms")
    }

    @Test fun thePracticeVideoPlaysAndTheGroupedMenuOpens() {
        // 👆 VB Player's own practice video (inside the app) plays, and a tap on it counts.
        val a = player(PlayerActivity.practiceIntent(ctx))
        val t = main { a.tiles.single() }
        waitFor("practice video playing") { playing(t) }
        val card = main { a.practiceCard()!! }
        assertEquals(app.videobrowser.player.player.Gesture.PAUSE, main { card.asking() })
        val (x, y) = point(t, 0.5f, 0.6f)
        tap(x, y)
        waitFor("tap counted as pause", 5_000) { card.asking() == app.videobrowser.player.player.Gesture.PLAY }
        assertTrue(!main { t.player.playWhenReady })
        // Double-tap the right side: jumps ahead.
        tap(x, y)
        waitFor("playing again", 5_000) { card.asking() == app.videobrowser.player.player.Gesture.SKIP_AHEAD }
        val before = main { t.player.currentPosition }
        val (rx, ry) = point(t, 0.9f, 0.6f)
        tap(rx, ry); tap(rx, ry)
        waitFor("jumped ahead", 5_000) { card.asking() == app.videobrowser.player.player.Gesture.SKIP_BACK }
        log("practice: jumped ${main { t.player.currentPosition } - before} ms ahead; nothing kept: ${Store.all().none { it.ref.name == "Gesture practice" }}")
        assertTrue(Store.all().none { it.ref.name == "Gesture practice" })
        // ⋯ opens the grouped panel inside the player's own window; a row works and closes it.
        main { a.onMore(t, t) }
        Thread.sleep(400)
        assertTrue(main { a.moreShowing() })
        val labels = main { a.morePanelLabels() }
        log("more panel: ${labels.filter { it.startsWith("#") }}")
        assertTrue(labels.contains("# ▶ Playback") && labels.any { it.startsWith("Speed") })
        screenshot("more-panel")
        main { a.onBackPressedDispatcher.onBackPressed() }
        assertTrue(!main { a.moreShowing() })
    }

    /** The step it's on, logged so a crash shows where it happened. */
    private fun step(s: String) = log("several videos: $s")

    @Test fun severalVideosPlayAsTheyDoForSomeoneUsingThem() {
        // As on a phone that has VB Player 2.3: the first-time tips on, four videos playing together.
        ctx.getSharedPreferences("prefs", 0).edit().putBoolean("tips", true).commit()
        val refs = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4").map { video(it) }
        val scenario = ActivityScenario.launch<PlayerActivity>(PlayerActivity.intent(ctx, refs))
        scenarios += scenario
        fun act(): PlayerActivity { var a: PlayerActivity? = null; scenario.onActivity { a = it }; return a!! }
        step("opened")
        waitFor("four playing", 30_000) { act().tiles.size == 4 && act().tiles.all { playing(it) } }
        step("four playing")
        // The tips, through to the end.
        Thread.sleep(1_500)
        repeat(6) { main { app.videobrowser.player.ui.Coach.of(act())?.let { c -> if (!c.press("Next")) c.press("Got it") } }; Thread.sleep(300) }
        step("tips done: ${main { app.videobrowser.player.ui.Coach.of(act()) == null }}")
        // Each near its end: round again by itself.
        main { act().tiles.forEach { it.player.seekTo(18_500) } }
        waitFor("all round again", 25_000) { act().tiles.all { it.player.currentPosition in 0..6_000 && it.player.isPlaying } }
        step("all went round")
        // ⋯ on each, and some of its rows.
        for (i in 0 until 4) {
            main { act().onMore(act().tiles[i], act().tiles[i]) }
            Thread.sleep(250)
            main { act().onBackPressedDispatcher.onBackPressed() }
        }
        for (id in listOf(22, 22, 4, 4, 13, 14, 36)) {
            main { act().tiles.firstOrNull()?.let { t -> if (id != 36) act().onMoreItem(t, id, t) } }
            Thread.sleep(200)
        }
        step("menus done")
        // The controls drop away; touches on the videos.
        Thread.sleep(4_500)
        val (x, y) = point(act().tiles[0], 0.5f, 0.5f)
        tap(x, y); Thread.sleep(400)
        dragTo(x - 80, y, x + 80, y)
        val (x2, y2) = point(act().tiles[3], 0.85f, 0.5f)
        tap(x2, y2); tap(x2, y2); Thread.sleep(600)
        step("touches done")
        // Turned sideways and back (the screen is made again with the four).
        scenario.recreate()
        waitFor("four again", 30_000) { act().tiles.size == 4 && act().tiles.count { it.player.playWhenReady } >= 1 }
        step("recreated with ${main { act().tiles.size }}")
        // Away and back (another app on top, then this one again).
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        Thread.sleep(1_500)
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        Thread.sleep(1_500)
        step("back: ${main { act().tiles.size }} tiles")
        // Left, they paused (as they should); Play on each, as someone coming back does.
        assertTrue("paused while away", main { act().tiles.none { it.player.playWhenReady } })
        main { act().tiles.forEach { it.player.play() } }
        waitFor("playing again", 20_000) { act().tiles.all { it.player.isPlaying } }
        // ＋ Add a video opens the picker; Back closes it. Then one video closed.
        main { act().onAdd(act().tiles[0]) }
        Thread.sleep(1_000)
        main { act().onBackPressedDispatcher.onBackPressed() }
        main { act().onClose(act().tiles[3]) }
        Thread.sleep(2_000)
        step("end: ${main { act().tiles.size }} tiles, playing ${main { act().tiles.count { it.player.isPlaying } }}")
        assertEquals(3, main { act().tiles.size })
        assertTrue(main { act().tiles.any { it.player.isPlaying } })
    }

    @Test fun aVideoFileOpenedThenASecondAddedFromThePicker() {
        // As reported: a video file played (opened as a file manager opens it), then ＋ and a video picked.
        var phone = emptyList<Uri>()
        for (round in 0 until 4) {
            ctx.getSharedPreferences("prefs", 0).edit().putBoolean("tips", round % 2 == 0).putStringSet("tipsSeen", emptySet()).commit()
            app.videobrowser.player.data.Prefs.backgroundSound = round >= 2
            if (Build.VERSION.SDK_INT < 29) return
            // In the phone's media library, as a file manager finds them.
            val uris = if (round == 0) listOf("red.mp4", "green.mp4", "blue.mp4").map { phoneVideo(it) }.also { phone = it } else phone
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uris[0], "video/mp4")
                .setClass(ctx, PlayerActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val scenario = ActivityScenario.launch<PlayerActivity>(view)
            scenarios += scenario
            fun act(): PlayerActivity { var a: PlayerActivity? = null; scenario.onActivity { a = it }; return a!! }
            waitFor("one playing ($round)", 30_000) { act().tiles.size == 1 && playing(act().tiles[0]) }
            Thread.sleep(1_200)
            main { app.videobrowser.player.ui.Coach.of(act())?.press("No more tips") }
            for (k in 0 until 3) {
                main { act().onAdd(act().tiles[0]) }
                waitFor("picker ($round.$k)", 10_000) { act().window.decorView.findNamed("lib:tile") != null }
                main { act().window.decorView.findNamed("lib:tile")!!.performClick() }
                waitFor("two playing ($round.$k)", 30_000) { act().tiles.size == 2 && act().tiles.all { playing(it) } }
                step("round $round.$k: two playing, tips ${round % 2 == 0}, background ${round >= 2}")
                Thread.sleep(1_500)
                main { act().onClose(act().tiles[1]) }
                waitFor("back to one ($round.$k)", 10_000) { act().tiles.size == 1 }
            }
            scenario.close()
        }
    }

    @Test fun theVideosOwnSubtitleTrackChosenIsKeptForNextTime() {
        val r = video("twosubs.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("its two subtitle tracks", 20_000) { t.subtitleTracks().size == 2 }
        log("subtitle tracks: ${main { t.subtitleTracks().map { "${it.label} ${it.selected}" } }}")
        main { t.chooseSubtitles(t.subtitleTracks()[1]) }
        waitFor("the second one showing") { t.subtitleTracks().getOrNull(1)?.selected == true }
        main { a.finish() }
        // Opened again: the same track, without choosing it again.
        val b = player(PlayerActivity.intent(ctx, listOf(r)))
        val u = main { b.tiles.single() }
        waitFor("the second one again", 20_000) { u.subtitleTracks().getOrNull(1)?.selected == true }
        log("subtitle tracks reopened: ${main { u.subtitleTracks().map { "${it.label} ${it.selected}" } }}")
    }

    @Test fun theClipStripShowsTheVideosPictures() {
        val r = video("halves.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        main { a.onClips(t) }
        val bar = main { findView(a.window.decorView, app.videobrowser.player.clips.ClipPanel::class.java)!!.trimBar() }
        waitFor("pictures in the strip", 20_000) { bar.framesReady() >= 3 }
        log("clip strip: ${main { bar.framesReady() }} pictures for ${main { bar.duration }} ms")
        screenshot("clip-strip")
    }

    @Test fun aPrivateVideosLinkReadsItUntilSharingIsStopped() {
        // A private video VB Player made, opened in Clip Cutter: the link Clip Cutter would get.
        val dir = File(VideoFiles.privateDir(ctx), "").apply { mkdirs() }
        val f = File(dir, "Vault test.mp4")
        inst.context.assets.open("red.mp4").use { i -> f.outputStream().use { i.copyTo(it) } }
        made += f
        app.videobrowser.player.data.VaultLinks.resetForTest(ctx)
        val link = app.videobrowser.player.data.VaultLinks.create(ctx, VideoRef(Uri.fromFile(f).toString(), f.name, f.length()), "com.robert.clipcutter", "video/mp4")
        val bytes = ctx.contentResolver.openFileDescriptor(link, "r")!!.use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).readBytes()
        }
        assertEquals(f.length(), bytes.size.toLong())
        assertEquals("video/mp4", ctx.contentResolver.getType(link))
        // It plays from the link (seeking too), as the other app's player would.
        val a = player(PlayerActivity.intent(ctx, listOf(VideoRef(link.toString(), "Vault test.mp4", f.length()))))
        val t = main { a.tiles.single() }
        waitFor("playing from the link") { playing(t) }
        main { t.player.seekTo(10_000) }
        waitFor("seeked in the link") { t.player.currentPosition in 10_000..15_000 }
        main { a.finish() }
        // ⏹ Stop sharing: no more reading.
        app.videobrowser.player.data.VaultLinks.revokeAll(ctx)
        assertTrue(runCatching { ctx.contentResolver.openFileDescriptor(link, "r")!!.close() }.isFailure)
    }

    @Test fun twelveVideosPlayTogether() {
        // Twelve different files (copies of the six test videos), as many as the player takes.
        val assets = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4", "purple43.mp4", "halves.mp4")
        val refs = (0 until 12).map { i ->
            val name = "twelve-$i-${assets[i % assets.size]}"
            val f = File(ctx.filesDir, name)
            inst.context.assets.open(assets[i % assets.size]).use { input -> f.outputStream().use { input.copyTo(it) } }
            made += f
            VideoRef(Uri.fromFile(f).toString(), name, f.length(), durationMs = 20_000)
        }
        val a = playerBusy(PlayerActivity.intent(ctx, refs))
        waitFor("twelve tiles", 10_000) { a.tiles.size == 12 }
        val tiles = main { a.tiles.toList() }
        // As many as the phone can decode: on this emulator, all twelve.
        // All twelve playing at the same moment, judged on the one look that found it (a second look
        // could catch a tile rebuffering for a moment, which the check after this allows for).
        val end = SystemClock.uptimeMillis() + 60_000
        var playingNow = main { tiles.count { playing(it) } }
        while (playingNow < 12 && SystemClock.uptimeMillis() < end) {
            Thread.sleep(500)
            playingNow = main { tiles.count { playing(it) } }
        }
        log("twelve: $playingNow playing; decoders ${main { tiles.map { it.decoderUsed() }.groupingBy { it }.eachCount() }}; " +
            "errors ${main { tiles.mapNotNull { it.messageText() } }}; read-ahead share ${app.videobrowser.player.player.BufferBudget.share() / 1024 / 1024} MB of ${Runtime.getRuntime().maxMemory() / 1024 / 1024} MB")
        screenshot("twelve-videos")
        assertEquals("all twelve playing", 12, playingNow)
        // Still going a while later (no stalls once they all read from the shared budget): each one's
        // place has moved on. Not "playing" at one instant: twelve decoders on this emulator make a tile
        // rebuffer for a moment now and then, which is not a stall.
        val before = main { tiles.map { it.player.currentPosition } }
        Thread.sleep(3_000)
        val after = main { tiles.map { it.player.currentPosition } }
        val moved = before.indices.map { abs(after[it] - before[it]) }
        // The one with the sound keeps time by it, and the emulator's sound output stalls now and then
        // ("device stall time corrected" in the log): it moved 487 to 836 ms in these 3 s on CI while
        // the silent eleven moved 3.3 s or more. It has to move on (a video starved of what it reads
        // stands still); the silent ones show that none is held back.
        val withSound = main { tiles.indexOfFirst { a.isAudible(it) } }
        log("twelve: moved over 3 s (ms) $moved; playing now ${main { tiles.count { it.player.isPlaying } }}; sound on tile $withSound")
        assertTrue("all twelve moved on: $moved", moved.withIndex().all { (i, m) -> m > if (i == withSound) 100 else 500 })
    }

    @Test fun theSceneFinderFindsWhereThePictureChanges() {
        // Made by ci/device-tests.sh: red, green, blue, 3 s each.
        val f = File("/sdcard/Movies/vbtest-scenes.mp4")
        assertTrue("the scenes test video is there", f.canRead() && f.length() > 0)
        app.videobrowser.player.clips.SceneFinder.resetForTest()
        val scan = main { app.videobrowser.player.clips.SceneFinder.find(ctx, Uri.fromFile(f).toString(), 9_000) {} }
        waitFor("scenes found", 60_000) { scan.done }
        val cuts = scan.cuts!!
        log("scenes: $cuts")
        assertEquals("two changes: $cuts", 2, cuts.size)
        assertEquals(3_000.0, cuts[0].toDouble(), 150.0)
        assertEquals(6_000.0, cuts[1].toDouble(), 150.0)
    }

    @Test fun aSecondBigVideoAddedToOnePlayingDoesNotRunOutOfMemory() {
        // As reported: one video playing, then a second added. With a phone camera's big files (made by
        // ci/device-tests.sh: 1080p at 60 Mbit/s), more than the decoder keeps up with: what's read piles up
        // while the sound plays on. Before the ceiling this ran VB Player out of memory (CI run 62).
        val big = listOf(1, 2).map { File("/sdcard/Movies/vbtest-big-$it.mp4") }
        assertTrue("the big test videos are there: ${big.map { it.length() }}", big.all { it.canRead() && it.length() > 50_000_000 })
        val refs = big.map { VideoRef(Uri.fromFile(it).toString(), it.name, it.length(), durationMs = 20_000) }
        val a = player(PlayerActivity.intent(ctx, listOf(refs[0])))
        waitFor("the first playing", 30_000) { a.tiles.size == 1 && playing(a.tiles[0]) }
        val pick = PlayerActivity::class.java.getDeclaredMethod("picked", VideoRef::class.java).apply { isAccessible = true }
        main { a.onAdd(a.tiles[0]) }
        Thread.sleep(800)
        main { pick.invoke(a, refs[1]) }
        waitFor("both playing", 60_000) { a.tiles.size == 2 && a.tiles.all { playing(it) } }
        // Two more (the same files again): four big videos reading ahead together.
        for (r in refs) { main { a.onAdd(a.tiles[0]) }; Thread.sleep(500); main { pick.invoke(a, r) } }
        val seen = HashSet<Int>()
        waitFor("each of the four playing", 60_000) {
            a.tiles.forEachIndexed { i, t -> if (t.player.isPlaying) seen += i }
            a.tiles.size == 4 && seen.size == 4
        }
        // Twenty seconds of it: the videos' read-ahead together never passes the ceiling (a chunk of
        // slack each: a load step runs on a little past its last check).
        val ceiling = app.videobrowser.player.player.BufferBudget.ceiling()
        val slack = 4L * 2 * 1024 * 1024
        var most = 0L
        repeat(20) {
            Thread.sleep(1_000)
            most = maxOf(most, main { app.videobrowser.player.player.BufferBudget.totalAllocated() })
        }
        val rt = Runtime.getRuntime()
        val used = main { System.gc(); rt.totalMemory() - rt.freeMemory() }
        val mb = 1024 * 1024
        log("big videos: 4 tiles; read-ahead at most ${most / mb} MB (ceiling ${ceiling / mb} MB, share ${app.videobrowser.player.player.BufferBudget.share() / mb} MB each); " +
            "memory used ${used / mb} MB of ${rt.maxMemory() / mb} MB; errors ${main { a.tiles.mapNotNull { it.messageText() } }}; decoders ${main { a.tiles.map { it.decoderUsed() } }}")
        assertTrue("read-ahead ${most / mb} MB stays under the ceiling ${ceiling / mb} MB", most <= ceiling + slack)
        assertTrue("still running, four videos, no errors", main { a.tiles.size == 4 && a.tiles.all { it.messageText() == null } })
        assertTrue("well inside the memory Android gives VB Player: ${used / mb} MB", used < rt.maxMemory() * 0.75)
    }

    @Test fun withBackgroundSoundLeavingKeepsTheSoundPlaying() {
        app.videobrowser.player.data.Prefs.backgroundSound = true
        val r = video("yellow.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(r)))
        val t = main { a.tiles.single() }
        waitFor("playing") { playing(t) }
        main { a.moveTaskToBack(true) }
        waitFor("left") { !a.hasWindowFocus() }
        Thread.sleep(2_000)
        val p1 = main { t.player.currentPosition }
        Thread.sleep(1_500)
        val p2 = main { t.player.currentPosition }
        log("background sound: $p1 -> $p2 ms")
        assertTrue("still playing in the background: $p1 -> $p2", p2 - p1 > 800)
        // Its controls are in the notification.
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        waitFor("media notification") {
            nm.activeNotifications.any { it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "yellow" }
        }
    }

    @Test fun clipWallMovesOnToOtherClips() {
        // With "Repeat each clip" off, tiles move on by themselves.
        app.videobrowser.player.data.Prefs.wallRepeat = false
        val names = listOf("red.mp4", "green.mp4", "blue.mp4", "yellow.mp4")
        for (n in names) {
            val r = video(n)
            Store.addClip(r, 1_000, 2_500, 1, 3, null)
            Store.addClip(r, 6_000, 7_500, 1, 4, null)
        }
        val a = player(PlayerActivity.wallIntent(ctx, 0, "", inOrder = false))
        val tiles = main { a.tiles.toList() }
        assertEquals(4, tiles.size)
        // Checked straight away, all four in one look: 1.5-second clips move on quickly.
        val shown = main { tiles.map { it.wallClip!!.video.name } }
        assertEquals("four different videos at first: $shown", 4, shown.toSet().size)
        val first = tiles.map { main { it.wallClip!!.clip.id } }
        waitFor("wall playing", 30_000) { tiles.all { it.player.isPlaying } }
        // Each tile has moved on at some point. (Not all at the same instant: each alternates between its
        // video's two clips, and tiles that started a moment apart may never all be off their first at once.)
        val movedOn = BooleanArray(tiles.size)
        waitFor("every tile moved on to another clip", 20_000) {
            tiles.forEachIndexed { i, t -> if (t.wallClip!!.clip.id != first[i]) movedOn[i] = true }
            movedOn.all { it }
        }
        tiles.forEachIndexed { i, t -> log("wall tile $i: ${main { t.wallClip?.video?.name }} ${main { t.wallClip?.clip?.start }}") }
        screenshot("clip-wall")
    }

    @Test fun resumesWhereItStopped() {
        val ref = video("yellow.mp4")
        val a = player(PlayerActivity.intent(ctx, listOf(ref)))
        val t = main { a.tiles.single() }
        waitFor("playing to 3 s", 20_000) { t.player.currentPosition > 3_000 }
        scenarios.removeAt(0).close()
        val saved = Store.position(ref.key)
        log("saved position $saved")
        assertTrue("position saved", saved > 2_500)
        val b = player(PlayerActivity.intent(ctx, listOf(ref)))
        val t2 = main { b.tiles.single() }
        waitFor("playing again") { t2.player.isPlaying }
        assertTrue("starts near $saved, was ${main { t2.player.currentPosition }}", main { t2.player.currentPosition } >= saved - 500)
    }

    @Test fun fileThatIsNotAVideoShowsAMessage() {
        val f = File(ctx.filesDir, "broken.mp4").apply { writeText("this is not a video") }
        val a = player(PlayerActivity.intent(ctx, listOf(VideoRef(Uri.fromFile(f).toString(), "broken.mp4", f.length()))))
        val t = main { a.tiles.single() }
        waitFor("error message") { t.messageText() != null }
        log("message: ${main { t.messageText() }}")
        assertTrue(main { t.messageText()!! }.contains("can't play"))
    }

    @Test fun aDeletedVideoWaitsInRecentlyDeletedAndComesBack() {
        if (Build.VERSION.SDK_INT < 30) return
        val uri = phoneVideo("red.mp4")
        // The same row by its number: the library lists it under external/, it was put in through external_primary/.
        val id = android.content.ContentUris.parseId(uri)
        val ref = app.videobrowser.player.data.MediaRepo.load(ctx).single { it.mediaId == id }
        main { Store.addMark(ref, 1_500); Store.toBin(listOf(ref)) }
        // VB Player made it, so it goes to Recently deleted without Android asking.
        assertTrue(app.videobrowser.player.data.Trash.setDirect(ctx, uri, true))
        assertTrue("out of the library", app.videobrowser.player.data.MediaRepo.load(ctx).none { it.mediaId == id })
        val bin = app.videobrowser.player.data.Trash.list(ctx)
        val item = bin.singleOrNull { it.ref.mediaId == id } ?: throw AssertionError("not in Recently deleted: ${bin.map { it.ref.uri }}")
        log("recently deleted: ${item.ref.name}, ${app.videobrowser.player.data.Trash.daysLeft(item.expiresAt)} days left")
        assertEquals("its own name, not Android's .trashed one", "vbtest_red.mp4", item.ref.name)
        assertEquals(ref.key, item.ref.key)
        assertTrue(app.videobrowser.player.data.Trash.daysLeft(item.expiresAt) in 29..31)
        // Restored: back in the library, with its mark.
        assertTrue(app.videobrowser.player.data.Trash.setDirect(ctx, uri, false))
        main { Store.fromBin(listOf(item.ref)) }
        assertTrue(app.videobrowser.player.data.MediaRepo.load(ctx).any { it.mediaId == id })
        assertEquals(listOf(1_500L), main { Store.marks(ref.key) })
    }

    /** A test video put into the phone's media index, the way a camera or download would. */
    private fun phoneVideo(n: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "vbtest_$n")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VBPlayerTest")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { out -> inst.context.assets.open(n).use { it.copyTo(out) } }
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    /** Rows the phone's media library (what WhatsApp, Photos and the Files app read) has with this name. */
    private fun inGallery(name: String): List<Pair<Uri, String?>> {
        val base = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val out = ArrayList<Pair<Uri, String?>>()
        ctx.contentResolver.query(base, arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.RELATIVE_PATH),
            "${MediaStore.Video.Media.DISPLAY_NAME} = ?", arrayOf(name), null)?.use { c ->
            while (c.moveToNext()) out += android.content.ContentUris.withAppendedId(base, c.getLong(0)) to c.getString(1)
        }
        return out
    }

    @Test fun aHiddenGalleryVideoLeavesTheMediaLibraryForTheVaultAndComesBack() {
        // As reported: hidden videos still showed in WhatsApp (Recent, Videos, Files), which reads the
        // phone's media library. Hiding now moves the file out of it, into VB Player's own storage.
        if (Build.VERSION.SDK_INT < 29) return
        val uri = phoneVideo("red.mp4")
        val name = "vbtest_red.mp4"
        assertEquals("in the gallery first", 1, inGallery(name).size)
        val ref = app.videobrowser.player.data.MediaRepo.load(ctx).first { it.name == name }
        val clip = main { Store.addClip(ref, 200, 800, 0, 0, null) }
        val s = ActivityScenario.launch(MainActivity::class.java)
        scenarios += s
        var home: MainActivity? = null
        s.onActivity { home = it }
        val actions = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }.get(home) as app.videobrowser.player.ui.VideoActions
        main { Store.setPrivate(listOf(ref), true); actions.moveIntoVault(listOf(ref), ask = false) }
        waitFor("gone from the media library", 30_000) { inGallery(name).isEmpty() }
        val e = app.videobrowser.player.data.Vault.entries(ctx).single { it.ref.key == ref.key }
        val original = inst.context.assets.open("red.mp4").use { it.readBytes() }
        assertTrue("the vault has the same video", original.contentEquals(e.file.readBytes()))
        assertTrue("in VB Player's own storage", e.file.canonicalPath.startsWith(ctx.filesDir.canonicalPath))
        assertTrue("no other app can open it by its old address", runCatching { ctx.contentResolver.openInputStream(uri)?.close() }.isFailure)
        assertEquals("its clip came along", listOf(clip.id), main { Store.get(e.ref.key)!!.clips.map { it.id } })
        assertEquals(e.ref.uri, main { Store.get(e.ref.key)!!.ref.uri })
        log("vault: moved $name out of the media library into ${e.file.parentFile?.name}")
        // It plays from the vault (in the private player, unlocked).
        main { app.videobrowser.player.data.Privacy.unlock() }
        val p = player(PlayerActivity.intent(ctx, listOf(e.ref)).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        waitFor("plays from the vault", 20_000) { p.tiles.size == 1 && playing(p.tiles[0]) }
        main { p.finish() }
        // 🔓 Unhide: back in the media library, in the folder it came from.
        main { app.videobrowser.player.data.Vault.start(ctx, listOf(e.ref), into = false) }
        waitFor("back in the media library", 30_000) { inGallery(name).isNotEmpty() && !app.videobrowser.player.data.Vault.busy() }
        val back = inGallery(name).single()
        inserted += back.first
        assertEquals("Movies/VBPlayerTest/", back.second)
        assertTrue("out of the vault", app.videobrowser.player.data.Vault.entries(ctx).none { it.ref.key == ref.key })
        assertTrue(original.contentEquals(ctx.contentResolver.openInputStream(back.first)!!.use { it.readBytes() }))
        assertTrue("not private now", main { !Store.isPrivate(ref.key) })
        log("vault: $name back in ${back.second}")
    }

    @Test fun aGalleryVideoRenamedInTheMediaLibraryKeepsItsClips() {
        if (Build.VERSION.SDK_INT < 30) return
        val uri = phoneVideo("blue.mp4")
        val ref = app.videobrowser.player.data.MediaRepo.load(ctx).first { it.name == "vbtest_blue.mp4" }
        val clip = main { Store.addClip(ref, 100, 600, 0, 0, null) }
        val s = ActivityScenario.launch(MainActivity::class.java)
        scenarios += s
        var home: MainActivity? = null
        s.onActivity { home = it }
        val actions = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }.get(home) as app.videobrowser.player.ui.VideoActions
        var now: app.videobrowser.player.data.VideoRef? = null
        main { actions.onRenamed = { _, to -> now = to }; actions.renameNow(ref, "vbtest_blue renamed.mp4", askAgain = false) }
        waitFor("renamed", 20_000) { now != null }
        assertEquals("the same video, renamed", listOf(uri.lastPathSegment), inGallery("vbtest_blue renamed.mp4").map { it.first.lastPathSegment })
        assertTrue("not under the old name", inGallery("vbtest_blue.mp4").isEmpty())
        assertEquals(listOf(clip.id), main { Store.clips(now!!.key).map { it.id } })
        log("rename: ${ref.name} → ${now!!.name}")
    }

    @Test fun libraryListsPhoneVideosAndPlaysOne() {
        if (Build.VERSION.SDK_INT < 29) return
        // Put two test videos into the phone's media index, the way a camera or download would.
        for (n in listOf("red.mp4", "blue.mp4")) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "vbtest_$n")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VBPlayerTest")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
            inserted += uri
            ctx.contentResolver.openOutputStream(uri)!!.use { out -> inst.context.assets.open(n).use { it.copyTo(out) } }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        }
        val monitor = inst.addMonitor(PlayerActivity::class.java.name, null, false)
        val s = ActivityScenario.launch(MainActivity::class.java)
        scenarios += s
        var home: Activity? = null
        s.onActivity { home = it }
        fun grid(): RecyclerView? = findView(home!!.window.decorView, RecyclerView::class.java)
        waitFor("library shows the test videos", 20_000) {
            val g = grid() ?: return@waitFor false
            (g.adapter?.itemCount ?: 0) > 0 && treeText(g).contains("vbtest_red.mp4")
        }
        screenshot("library")
        // Tap the first test tile.
        main {
            val g = grid()!!
            val tile = (0 until g.childCount).map { g.getChildAt(it) }.first { treeText(it).contains("vbtest_") }
            tile.performClick()
        }
        val p = inst.waitForMonitorWithTimeout(monitor, 10_000) as PlayerActivity?
        assertNotNull("player opened", p)
        val t = main { p!!.tiles.single() }
        waitFor("phone video playing") { playing(t) }
        log("library video playing: ${main { t.ref?.name }} ${main { t.ref?.uri }}")
        main { p!!.finish() }
    }

    @Test fun privateAreaFindsHiddenVideosAndPlaysThem() {
        // ci/device-tests.sh grants "All files access", as the user does on the phone.
        assertTrue("All files access", Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager())
        @Suppress("DEPRECATION") val root = Environment.getExternalStorageDirectory()
        // The two common ways hide apps hide a video: a dot folder, and a disguised name.
        val hiddenDir = File(root, ".vbtest_hidden").apply { mkdirs() }.also { made += it }
        val disguisedDir = File(root, "Documents/vbtest").apply { mkdirs() }.also { made += it }
        inst.context.assets.open("blue.mp4").use { i -> File(hiddenDir, "blue.mp4").outputStream().use { i.copyTo(it) } }
        inst.context.assets.open("red.mp4").use { i -> File(disguisedDir, "red.dat").outputStream().use { i.copyTo(it) } }

        app.videobrowser.player.data.Prefs.privateScanAll = true
        app.videobrowser.player.data.Privacy.unlock()
        val monitor = inst.addMonitor(PlayerActivity::class.java.name, null, false)
        val s = ActivityScenario.launch(app.videobrowser.player.ui.PrivateActivity::class.java)
        scenarios += s
        var area: Activity? = null
        s.onActivity { area = it }
        fun grid(): RecyclerView? = findView(area!!.window.decorView, RecyclerView::class.java)
        waitFor("private area lists both hidden videos", 90_000) {
            val text = grid()?.let { treeText(it) } ?: ""
            text.contains("blue.mp4") && text.contains("red.dat")
        }
        assertTrue("no screenshots", main { area!!.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE } != 0)
        screenshot("private-area")
        main {
            val g = grid()!!
            (0 until g.childCount).map { g.getChildAt(it) }.first { treeText(it).contains("red.dat") }.performClick()
        }
        val p = inst.waitForMonitorWithTimeout(monitor, 10_000) as PlayerActivity?
        assertNotNull("player opened", p)
        val t = main { p!!.tiles.single() }
        waitFor("disguised video playing") { playing(t) }
        Thread.sleep(500)
        val c = centreColour(t)
        log("private: red.dat playing, centre ${hex(c)}")
        assertTrue("picture should be red, was ${hex(c)}", near(c, Color.RED))
        main { p!!.finish() }
    }

    private fun <T : View> findView(root: View, type: Class<T>): T? {
        if (type.isInstance(root)) return type.cast(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) findView(root.getChildAt(i), type)?.let { return it }
        return null
    }

    private fun treeText(v: View): String = when (v) {
        is android.widget.TextView -> v.text.toString()
        is ViewGroup -> (0 until v.childCount).joinToString(" ") { treeText(v.getChildAt(it)) }
        else -> ""
    }

    private companion object {
        /** The video's time standing still this long is the sound running dry, not the player's clock settling. */
        const val STALL_MS = 150L
    }
}
