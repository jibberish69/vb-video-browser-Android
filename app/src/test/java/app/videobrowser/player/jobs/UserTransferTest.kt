package app.videobrowser.player.jobs

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskServerHolder
import app.videobrowser.player.desk.DeskService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 💾 Transfers the owner taps (docs/ROADMAP-5.md §1.6.2): a user-initiated data transfer job on
 * Android 14 and later, `DeskService` before; either way the task runs slice after slice, inside
 * the store window, until it's done or stopped.
 *
 * Android 13 isn't among the platforms here, so the older path is checked on Android 11.
 */
@RunWith(RobolectricTestRunner::class)
class UserTransferTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** A transfer for tests: [slices] slices, the window open in each. */
    private class Transfer(val slices: Int, override val id: String = "backup", val onSlice: (() -> Boolean) -> Unit = {}) : NightTask {
        override val needs = setOf(Need.CHARGING, Need.HOME_WIFI, Need.STORE_PC)
        val runs = AtomicInteger()
        override fun due(c: Context, now: Long) = false
        override fun run(c: Context, stop: () -> Boolean): Boolean { onSlice(stop); return runs.incrementAndGet() < slices }
    }

    private val opened = AtomicInteger()
    private val closed = AtomicInteger()
    @Volatile private var windowOpens = true

    @Before fun setUp() {
        Prefs.init(ctx)
        NightState.clear(ctx)
        UserTransferJob.windows = { if (windowOpens) { opened.incrementAndGet(); AutoCloseable { closed.incrementAndGet() } } else null }
    }

    @After fun tearDown() {
        Store.resetForTest()
        UserTransferJob.tasks = { NightTasks.all }
        UserTransferJob.windows = { c -> StoreWindow.open(c, DeskServerHolder.User.TRANSFER) }
        ctx.getSystemService(JobScheduler::class.java).cancelAll()
        DeskServerHolder.resetForTest()
    }

    @Config(sdk = [34])
    @Test fun onAndroid14AUserInitiatedJobIsScheduled() {
        val t = Transfer(3)
        UserTransferJob.tasks = { listOf(t) }
        assertEquals(UserTransferJob.Companion.Started.JOB, UserTransferJob.start(ctx, "backup", upBytes = 5_000_000_000L))
        val j = ctx.getSystemService(JobScheduler::class.java).getPendingJob(UserTransferJob.JOB)!!
        assertTrue(j.isUserInitiated)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, j.networkType)
        assertEquals(5_000_000_000L, j.estimatedNetworkUploadBytes)
        assertEquals("backup", j.extras.getString(UserTransferJob.EXTRA_TASK))
        assertFalse(j.isPeriodic)
        assertEquals(UserTransferJob::class.java.name, j.service.className)
        assertNull("not through the service", shadowOf(app).nextStartedService)
        assertEquals("an unknown transfer starts nothing", UserTransferJob.Companion.Started.NOT, UserTransferJob.start(ctx, "nothing"))
    }

    @Config(sdk = [30])
    @Test fun beforeAndroid14DeskServiceRunsIt() {
        UserTransferJob.tasks = { listOf(Transfer(1)) }
        assertEquals(UserTransferJob.Companion.Started.SERVICE, UserTransferJob.start(ctx, "backup"))
        val i = shadowOf(app).nextStartedService
        assertEquals(DeskService::class.java.name, i.component!!.className)
        assertEquals(DeskService.ACTION_TRANSFER, i.action)
        assertEquals("backup", i.getStringExtra(DeskService.EXTRA_TASK))
        assertNull("no job", ctx.getSystemService(JobScheduler::class.java).getPendingJob(UserTransferJob.JOB))
    }

    @Config(sdk = [30])
    @Test fun deskServiceRunsTheTransferToItsEndWithItsOwnNotificationThenStops() {
        val t = Transfer(3)
        UserTransferJob.tasks = { listOf(t) }
        val intent = Intent(ctx, DeskService::class.java).setAction(DeskService.ACTION_TRANSFER).putExtra(DeskService.EXTRA_TASK, "backup")
        val ctl = Robolectric.buildService(DeskService::class.java, intent).create().startCommand(0, 1)
        val svc = ctl.get()
        val note = shadowOf(svc).lastForegroundNotification!!
        assertEquals("VB Player is working with your PC", note.extras.getString("android.title"))
        assertFalse("Desktop access stays off", DeskService.running)
        val until = System.currentTimeMillis() + 5000
        while (DeskService.transferring && System.currentTimeMillis() < until) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
        assertFalse(DeskService.transferring)
        assertEquals(3, t.runs.get())
        assertEquals(1, opened.get()); assertEquals(1, closed.get())
        assertTrue("done: the service ends", shadowOf(svc).isStoppedBySelf)
        ctl.destroy()
    }

    @Config(sdk = [34])
    @Test fun theWorkRunsSliceAfterSliceInsideTheWindow() {
        val t = Transfer(4)
        UserTransferJob.tasks = { listOf(t) }
        assertTrue(UserTransferJob.work(ctx, "backup") { false })
        assertEquals(4, t.runs.get())
        assertEquals(1, opened.get()); assertEquals(1, closed.get())
        assertEquals(NightState.Result.DONE, NightState.result(ctx, "backup"))
    }

    @Config(sdk = [34])
    @Test fun stoppedFailedOrWithoutAWindowItEndsAndSaysSo() {
        val stop = AtomicBoolean(false)
        val t = Transfer(1000) { _ -> stop.set(true) }
        UserTransferJob.tasks = { listOf(t) }
        assertFalse(UserTransferJob.work(ctx, "backup") { stop.get() })
        assertEquals(1, t.runs.get())
        assertEquals(NightState.Result.MORE, NightState.result(ctx, "backup"))
        assertEquals(1, closed.get())

        UserTransferJob.tasks = { listOf(Transfer(2) { _ -> error("boom") }) }
        assertFalse(UserTransferJob.work(ctx, "backup") { false })
        assertEquals(NightState.Result.FAILED, NightState.result(ctx, "backup"))
        assertEquals("closed after a failure too", 2, closed.get())

        windowOpens = false
        val t2 = Transfer(1)
        UserTransferJob.tasks = { listOf(t2) }
        assertFalse(UserTransferJob.work(ctx, "backup") { false })
        assertEquals("no window: not run", 0, t2.runs.get())

        windowOpens = true
        assertTrue(NightRunner.claim("backup"))
        try { assertFalse("running at night already", UserTransferJob.work(ctx, "backup", claimWaitMs = 0) { false }) } finally { NightRunner.unclaim("backup") }
        assertEquals(0, t2.runs.get())
    }

    private fun params(jobId: Int, extras: PersistableBundle): JobParameters {
        val k = JobParameters::class.java.declaredConstructors.maxByOrNull { it.parameterCount }!!
        k.isAccessible = true
        var ints = 0
        val args = k.parameterTypes.map { t ->
            when (t) {
                Int::class.javaPrimitiveType -> if (ints++ == 0) jobId else 0
                Boolean::class.javaPrimitiveType -> false
                Long::class.javaPrimitiveType -> 0L
                PersistableBundle::class.java -> extras
                Bundle::class.java -> Bundle()
                else -> null
            }
        }
        return k.newInstance(*args.toTypedArray()) as JobParameters
    }

    @Config(sdk = [34])
    @Test fun theJobRunsTheTransferAndFinishes() {
        val gate = CountDownLatch(1)
        val t = Transfer(2) { _ -> gate.await(5, TimeUnit.SECONDS) }
        UserTransferJob.tasks = { listOf(t) }
        val job = Robolectric.setupService(UserTransferJob::class.java)
        val p = params(UserTransferJob.JOB, PersistableBundle().apply { putString(UserTransferJob.EXTRA_TASK, "backup") })
        assertTrue(job.onStartJob(p))
        gate.countDown()
        val until = System.currentTimeMillis() + 5000
        while (!shadowOf(job).isJobFinished && System.currentTimeMillis() < until) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
        assertTrue(shadowOf(job).isJobFinished)
        assertFalse(shadowOf(job).isRescheduleNeeded)
        assertEquals(2, t.runs.get())
        assertFalse("no task: nothing to do", Robolectric.setupService(UserTransferJob::class.java).onStartJob(params(UserTransferJob.JOB, PersistableBundle())))
    }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what")
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun jobParams(taskId: String) =
        params(UserTransferJob.jobId(taskId)!!, PersistableBundle().apply { putString(UserTransferJob.EXTRA_TASK, taskId) })

    @Config(sdk = [34])
    @Test fun eachTransferHasItsOwnJobId() {
        UserTransferJob.tasks = { listOf(Transfer(1, "backup"), Transfer(1, "restore")) }
        assertEquals(UserTransferJob.JOB, UserTransferJob.jobId("backup"))
        assertEquals(UserTransferJob.JOB + 1, UserTransferJob.jobId("restore"))
        assertNull(UserTransferJob.jobId("nothing"))
        assertEquals(UserTransferJob.Companion.Started.JOB, UserTransferJob.start(ctx, "backup"))
        assertEquals(UserTransferJob.Companion.Started.JOB, UserTransferJob.start(ctx, "restore"))
        val js = ctx.getSystemService(JobScheduler::class.java)
        assertEquals("backup", js.getPendingJob(UserTransferJob.JOB)!!.extras.getString(UserTransferJob.EXTRA_TASK))
        assertEquals("restore", js.getPendingJob(UserTransferJob.JOB + 1)!!.extras.getString(UserTransferJob.EXTRA_TASK))
    }

    /**
     * Android 14 stops a running job scheduled again under its id: a second tap (or another
     * transfer) while one runs must not, and the first runs to its end.
     */
    @Config(sdk = [34])
    @Test fun twoTapsWhileATransferRunsLeaveItRunningToItsEnd() {
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val stopSeen = AtomicBoolean(false)
        val backup = Transfer(3, "backup") { stop -> inside.countDown(); gate.await(5, TimeUnit.SECONDS); if (stop()) stopSeen.set(true) }
        val restoreIn = CountDownLatch(1)
        val restore = Transfer(1, "restore") { _ -> restoreIn.countDown() }
        UserTransferJob.tasks = { listOf(backup, restore) }
        assertEquals(UserTransferJob.Companion.Started.JOB, UserTransferJob.start(ctx, "backup"))
        val job = Robolectric.setupService(UserTransferJob::class.java)
        assertTrue(job.onStartJob(jobParams("backup")))
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        assertTrue(UserTransferJob.running("backup"))
        assertEquals("pressed twice", UserTransferJob.Companion.Started.RUNNING, UserTransferJob.start(ctx, "backup"))
        assertEquals(UserTransferJob.Companion.Started.RUNNING, UserTransferJob.start(ctx, "backup"))
        // Another transfer meanwhile: its own job, on the same service, without stopping the first.
        assertEquals(UserTransferJob.Companion.Started.JOB, UserTransferJob.start(ctx, "restore"))
        assertTrue(job.onStartJob(jobParams("restore")))
        assertTrue(restoreIn.await(5, TimeUnit.SECONDS))
        gate.countDown()
        until("the backup ended") { !UserTransferJob.running("backup") }
        assertEquals("every slice ran", 3, backup.runs.get())
        assertEquals(NightState.Result.DONE, NightState.result(ctx, "backup"))
        assertEquals(NightState.Result.DONE, NightState.result(ctx, "restore"))
        assertFalse("never told to stop", stopSeen.get())
        until("the restore ended") { !UserTransferJob.running("restore") }
        assertTrue(shadowOf(job).isJobFinished)
        assertFalse(shadowOf(job).isRescheduleNeeded)
    }

    @Config(sdk = [34])
    @Test fun aNightRunOfTheSameTaskIsWaitedFor() {
        val t = Transfer(1)
        UserTransferJob.tasks = { listOf(t) }
        assertTrue(NightRunner.claim("backup"))
        val night = Thread { Thread.sleep(400); NightRunner.unclaim("backup") }
        night.start()
        try {
            assertTrue("ran once the night slice ended", UserTransferJob.work(ctx, "backup", claimWaitMs = 5000) { false })
        } finally { night.join(); NightRunner.unclaim("backup") }
        assertEquals(1, t.runs.get())
        // Stopped while waiting: it gives up.
        assertTrue(NightRunner.claim("backup"))
        try { assertFalse(UserTransferJob.work(ctx, "backup", claimWaitMs = 60_000) { true }) } finally { NightRunner.unclaim("backup") }
    }

    @Config(sdk = [34])
    @Test fun aColdStartedTransferHasTheStoreLoaded() {
        Store.resetForTest()
        assertFalse(Store.loaded)
        var loaded: Boolean? = null
        UserTransferJob.tasks = { listOf(Transfer(1) { _ -> loaded = Store.loaded }) }
        assertTrue(UserTransferJob.work(ctx, "backup") { false })
        assertEquals(true, loaded)
    }

    @Config(sdk = [30])
    @Test fun beforeAndroid14ATapWhileTheServiceRunsATransferStartsNothing() {
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val t = Transfer(1) { _ -> inside.countDown(); gate.await(5, TimeUnit.SECONDS) }
        UserTransferJob.tasks = { listOf(t, Transfer(1, "restore")) }
        val intent = Intent(ctx, DeskService::class.java).setAction(DeskService.ACTION_TRANSFER).putExtra(DeskService.EXTRA_TASK, "backup")
        val ctl = Robolectric.buildService(DeskService::class.java, intent).create().startCommand(0, 1)
        try {
            assertTrue(inside.await(5, TimeUnit.SECONDS))
            shadowOf(app).clearStartedServices()
            assertEquals(UserTransferJob.Companion.Started.RUNNING, UserTransferJob.start(ctx, "backup"))
            assertEquals(UserTransferJob.Companion.Started.RUNNING, UserTransferJob.start(ctx, "restore"))
            assertNull(shadowOf(app).nextStartedService)
        } finally { gate.countDown() }
        until("the transfer ended") { !DeskService.transferring }
        assertEquals(1, t.runs.get())
        ctl.destroy()
    }

    @Config(sdk = [30])
    @Test fun aTransfersWakeLockIsRenewedUntilItsWindowClosesAndANightWindowsIsNot() {
        val transfer = StoreWindow.Locks(ctx, renewing = true)
        val wake = ShadowPowerManager.getLatestWakeLock()!!
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofHours(4))
        assertTrue("held 4 hours into a transfer", wake.isHeld)
        transfer.release()
        assertFalse(wake.isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofHours(1))
        assertFalse("not renewed once released", wake.isHeld)
        StoreWindow.Locks(ctx)
        val night = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(night.isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11))
        assertFalse("a night window's times out", night.isHeld)
    }
}
