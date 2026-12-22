package app.videobrowser.player

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskRoutes
import app.videobrowser.player.jobs.NightRunner
import app.videobrowser.player.remote.RemoteNotification
import app.videobrowser.player.ui.BackupActivity
import app.videobrowser.player.ui.SettingsActivity
import app.videobrowser.player.ui.SuggestedActivity
import app.videobrowser.player.ui.TvRemoteActivity
import app.videobrowser.player.ui.UpdateActivity
import app.videobrowser.player.update.UpdateStatusReceiver
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🚀 What VB Player starts before any screen (ROADMAP-5 §0.5, §1.6): PrivacyShift listens from the
 * start, a video moved into the private area takes what was kept for it along (Store.relocateHook),
 * and the night jobs follow NightTasks, which has the backup and the suggestions. What wave 2
 * hangs on the app is in place.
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

    @Test fun `a cold start schedules both night jobs, and starting again leaves them`() {
        // The app's own start: a backup task for the home job, suggestions for the quiet one.
        val quiet = js.getPendingJob(NightRunner.QUIET)
        val home = js.getPendingJob(NightRunner.HOME)
        assertNotNull(quiet); assertNotNull(home)
        app.onCreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(quiet, js.getPendingJob(NightRunner.QUIET))
        assertEquals(home, js.getPendingJob(NightRunner.HOME))
    }

    @Test fun `the desk's routes have the app's context, and the wave 2 steps are registered`() {
        assertTrue(DeskRoutes.appContext === app)
        val src = File(System.getProperty("user.dir"), "src/main/java/app/videobrowser/player/VBApp.kt").readText()
        val shift = src.indexOf("PrivacyShift.start(this)")
        for (line in listOf("PrivacyShift.register(app.videobrowser.player.backup.BackupPrivacyStep)", "suggest.SuggestStep.start(this)", "dedupe.CopiesStep.start(this)",
            "KeyDependents.register(app.videobrowser.player.backup.BackupIndex.keyDependents)"))
            assertTrue(line, src.indexOf(line) > shift)
    }

    @Test fun `every screen and receiver wave 2 added is in the manifest, closed to other apps`() {
        val pm = app.packageManager
        for (a in listOf(SuggestedActivity::class.java, BackupActivity::class.java, TvRemoteActivity::class.java, UpdateActivity::class.java))
            assertFalse(a.name, pm.getActivityInfo(ComponentName(app, a), 0).exported)
        for (r in listOf(RemoteNotification.Receiver::class.java, UpdateStatusReceiver::class.java))
            assertFalse(r.name, pm.getReceiverInfo(ComponentName(app, r), 0).exported)
        val asked = pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toList()
        assertTrue(android.Manifest.permission.REQUEST_INSTALL_PACKAGES in asked)
    }

    @Test fun `Settings has the backups, the suggestions and the update, and Reset takes their settings back`() {
        val p = app.getSharedPreferences("prefs", 0)
        p.edit().putBoolean("suggestClips", false).commit()
        Prefs.init(app)
        val c = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val root = c.get().window.decorView
        assertNotNull(root.findNamed("settings:pcBackups"))
        assertNotNull(root.findNamed("settings:update"))
        assertTrue(texts(root).any { it == "✨ Suggest clips from new videos" })
        root.findNamed("settings:pcBackups")!!.performClick()
        assertEquals(BackupActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)
        root.findNamed("settings:update")!!.performClick()
        assertEquals(UpdateActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)
        Prefs.resetSettings()
        assertFalse(p.contains("suggestClips"))
        c.pause().stop().destroy()
    }

    private fun texts(v: View): List<String> = when (v) {
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        is TextView -> listOf(v.text.toString())
        else -> emptyList()
    }
}
