package app.videobrowser.player

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.NightJob
import app.videobrowser.player.jobs.NightRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🚀 What VB Player starts before any screen (ROADMAP-5 §0.5, §1.6): PrivacyShift listens from the
 * start, a video moved into the private area takes what was kept for it along (Store.relocateHook),
 * and the night jobs follow NightTasks, which is safe on a cold start with no task listed.
 * Robolectric creates [VBApp] for every test, so its onCreate has run when each test starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VBAppWiringTest {
    private val app: VBApp get() = ApplicationProvider.getApplicationContext()
    private val js get() = app.getSystemService(JobScheduler::class.java)

    private val calls = CopyOnWriteArrayList<String>()
    private val step = object : PrivacyShift.Step {
        override val name = "wiring-test"
        override fun becamePrivate(context: Context, keys: Set<String>) { keys.forEach { calls += "private:$it" } }
        override fun becamePublic(context: Context, keys: Set<String>) { keys.forEach { calls += "public:$it" } }
        override fun gone(context: Context, keys: Set<String>) { keys.forEach { calls += "gone:$it" } }
    }

    private val a = VideoRef("content://media/71", "beach.mp4", 1_000_000, 60_000)
    private val moved = VideoRef("content://media/72", "beach-2.mp4", 1_000_000, 60_000)

    @Before fun setUp() {
        Store.resetForTest()
        Store.init(app)
    }

    @After fun tearDown() {
        PrivacyShift.unregister(step)
        // Left as other tests expect it: not listening, nothing remembered.
        PrivacyShift.resetForTest()
        Store.resetForTest()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PrivacyShift.awaitIdle())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `PrivacyShift listens from the app's start`() {
        PrivacyShift.register(step)
        idle()
        calls.clear()
        Store.setPrivate(listOf(a), true)
        idle()
        assertTrue("a video hidden after start is shifted: $calls", "private:${a.key}" in calls)
    }

    @Test fun `a video moved into the private area takes what was kept for it along`() {
        PrivacyShift.register(step)
        // Its new name is private already, and the Store has no record of the old one.
        Store.setPrivate(listOf(moved), true)
        idle()
        calls.clear()
        // Only the relocate hook can say what moved: nothing in the Store changes here.
        val hook = Store.relocateHook
        assertTrue("VBApp sets the hook", hook != null)
        hook!!(a, moved, true)
        idle()
        assertEquals(listOf("private:${moved.key}", "gone:${a.key}"), calls.toList())
    }

    @Test fun `a follower that fails keeps none of the others from following`() {
        val src = File(System.getProperty("user.dir"), "src/main/java/app/videobrowser/player/VBApp.kt").readText()
        val hook = src.substringAfter("Store.relocateHook = { from, to, private ->").substringBefore("\n        }\n")
        val lines = hook.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }
        assertTrue(lines.any { "PrivacyShift.relocated(from.key, to.key)" in it })
        lines.forEach { assertTrue("each follower in its own runCatching: $it", it.startsWith("runCatching {") && it.endsWith("}")) }
        // PrivacyShift starts after Prefs, on its own, and so does the night runner.
        val prefs = src.indexOf("Prefs.init(this)")
        val shift = src.indexOf("runCatching { app.videobrowser.player.data.PrivacyShift.start(this) }")
        val night = src.indexOf("runCatching { app.videobrowser.player.jobs.NightRunner.apply(this) }")
        assertTrue(prefs in 0 until shift)
        assertTrue(prefs in 0 until night)
    }

    @Test fun `a cold start with no night task schedules nothing and cancels what an older build left`() {
        // Nothing listed: the app's own start scheduled neither job.
        assertNull(js.getPendingJob(NightRunner.QUIET))
        assertNull(js.getPendingJob(NightRunner.HOME))
        // A job left scheduled (persisted) by a build that had a task goes at the next start.
        js.schedule(JobInfo.Builder(NightRunner.QUIET, ComponentName(app, NightJob::class.java))
            .setRequiresCharging(true).setPeriodic(NightRunner.QUIET_EVERY_MS).build())
        js.schedule(JobInfo.Builder(NightRunner.HOME, ComponentName(app, NightJob::class.java))
            .setRequiresCharging(true).setPeriodic(NightRunner.HOME_EVERY_MS).build())
        app.onCreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(js.getPendingJob(NightRunner.QUIET))
        assertNull(js.getPendingJob(NightRunner.HOME))
        // Starting again is safe: nothing new, nothing thrown.
        app.onCreate()
        assertNull(js.getPendingJob(NightRunner.QUIET))
    }
}
