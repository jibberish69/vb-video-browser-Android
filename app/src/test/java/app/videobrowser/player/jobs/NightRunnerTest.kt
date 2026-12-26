package app.videobrowser.player.jobs

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.catalog.AutoScan
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskPairing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 🌙 The background runner of docs/ROADMAP-5.md §1.6 on Robolectric's `JobScheduler`: both jobs
 * with their constraints, `AutoScan`'s left alone, tasks run only when their needs hold, stopped
 * within one slice, run again when more is left, the store window around store-PC work, and the
 * rules for the home Wi-Fi and the store PC.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NightRunnerTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val js get() = ctx.getSystemService(JobScheduler::class.java)

    /** A task for tests: [body] is one slice (it gets the stop check). */
    private class Task(
        override val id: String,
        override val needs: Set<Need>,
        var isDue: Boolean = true,
        val body: (() -> Boolean) -> Boolean = { false },
    ) : NightTask {
        val runs = AtomicInteger()
        override fun due(c: Context, now: Long) = isDue
        override fun run(c: Context, stop: () -> Boolean): Boolean { runs.incrementAndGet(); return body(stop) }
    }

    private val quiet = setOf(Need.CHARGING, Need.IDLE)
    private val home = setOf(Need.CHARGING, Need.HOME_WIFI, Need.STORE_PC)

    @Before fun setUp() {
        Prefs.init(ctx)
        js.cancelAll()
        NightState.clear(ctx)
    }

    @After fun tearDown() { js.cancelAll() }

    private fun all(vararg holds: Need) = NightRunner.Conditions { it in holds }
    private val everything = NightRunner.Conditions { true }
    private val noWindow = NightRunner.Windows { error("no window wanted") }

    /* ---------- the jobs ---------- */

    @Test fun bothJobsAreScheduledWithTheirConstraints() {
        NightRunner.apply(ctx, listOf(Task("suggest", quiet), Task("backup", home)))
        val q = js.getPendingJob(NightRunner.QUIET)!!
        assertTrue(q.isRequireCharging); assertTrue(q.isRequireBatteryNotLow); assertTrue(q.isRequireDeviceIdle)
        assertEquals(3 * 60 * 60_000L, q.intervalMillis)
        assertTrue(q.isPeriodic); assertTrue(q.isPersisted)
        assertEquals(NightJob::class.java.name, q.service.className)
        val h = js.getPendingJob(NightRunner.HOME)!!
        assertTrue(h.isRequireCharging)
        assertFalse("idle can wait for hours: the home job never asks for it", h.isRequireDeviceIdle)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, h.networkType)
        assertEquals(60 * 60_000L, h.intervalMillis)
        assertTrue(h.isPeriodic); assertTrue(h.isPersisted)
        assertEquals(NightJob::class.java.name, h.service.className)
    }

    @Test fun aJobIsScheduledOnlyWhileItHasATask() {
        NightRunner.apply(ctx, listOf(Task("suggest", quiet)))
        assertNotNull(js.getPendingJob(NightRunner.QUIET))
        assertNull(js.getPendingJob(NightRunner.HOME))
        NightRunner.apply(ctx, listOf(Task("backup", home)))
        assertNull(js.getPendingJob(NightRunner.QUIET))
        assertNotNull(js.getPendingJob(NightRunner.HOME))
        NightRunner.apply(ctx, emptyList())
        assertNull(js.getPendingJob(NightRunner.QUIET))
        assertNull(js.getPendingJob(NightRunner.HOME))
    }

    @Test fun theListedTasksAreTheBackupTheOwnersTapsAndTheSuggestions() {
        assertEquals(listOf("backup", "backup.now", "suggest", "suggest-vault", "copies", "flight", "reel"), NightTasks.all.map { it.id })
        assertEquals(listOf(NightRunner.HOME, NightRunner.HOME, NightRunner.QUIET, NightRunner.QUIET, NightRunner.QUIET, NightRunner.QUIET, NightRunner.QUIET), NightTasks.all.map { NightRunner.jobFor(it) })
        assertFalse("only a tap starts it", NightTasks.find("backup.now")!!.due(ctx, 0))
        NightRunner.apply(ctx)
        assertNotNull(js.getPendingJob(NightRunner.QUIET))
        assertNotNull(js.getPendingJob(NightRunner.HOME))
        NightRunner.apply(ctx, emptyList())
        assertNull(js.getPendingJob(NightRunner.QUIET))
        assertNull(js.getPendingJob(NightRunner.HOME))
    }

    @Test fun transfersGoToTheHomeJobAndCpuWorkToTheQuietOne() {
        assertEquals(NightRunner.HOME, NightRunner.jobFor(Task("a", setOf(Need.CHARGING, Need.UNMETERED))))
        assertEquals(NightRunner.HOME, NightRunner.jobFor(Task("b", home)))
        assertEquals(NightRunner.QUIET, NightRunner.jobFor(Task("c", quiet)))
        assertEquals(NightRunner.QUIET, NightRunner.jobFor(Task("d", setOf(Need.CHARGING))))
    }

    @Test fun autoScansJobIsLeftAsItIs() {
        Prefs.autoScan = true
        AutoScan.apply(ctx)
        NightRunner.apply(ctx, listOf(Task("suggest", quiet), Task("backup", home)))
        NightRunner.apply(ctx, emptyList())
        val a = js.getPendingJob(45110)!!
        assertTrue(a.isRequireCharging); assertTrue(a.isRequireBatteryNotLow)
        assertFalse("no idle requirement", a.isRequireDeviceIdle)
        assertEquals(6 * 60 * 60_000L, a.intervalMillis)
        assertEquals("app.videobrowser.player.catalog.AutoScanJob", a.service.className)
        Prefs.autoScan = false
    }

    /* ---------- one run ---------- */

    @Test fun aTaskRunsOnlyWhenItIsDueAndItsNeedsHold() {
        val t = Task("suggest", quiet)
        assertFalse(NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(t), all(Need.CHARGING), noWindow))
        assertEquals("not idle: not run", 0, t.runs.get())
        t.isDue = false
        NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(t), everything, noWindow)
        assertEquals("not due: not run", 0, t.runs.get())
        t.isDue = true
        NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(t), everything, noWindow)
        assertEquals(1, t.runs.get())
        assertEquals(NightState.Result.DONE, NightState.result(ctx, "suggest"))
        assertTrue(NightState.lastRun(ctx, "suggest") > 0)
    }

    @Test fun eachJobRunsOnlyItsOwnTasksInListOrder() {
        val order = CopyOnWriteArrayList<String>()
        val a = Task("copies", quiet) { order += "copies"; false }
        val b = Task("rules", quiet) { order += "rules"; false }
        val c = Task("offload", setOf(Need.CHARGING, Need.UNMETERED)) { order += "offload"; false }
        NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(b, c, a), everything, noWindow)
        assertEquals(listOf("rules", "copies"), order)
        order.clear()
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(b, c, a), everything, noWindow)
        assertEquals(listOf("offload"), order)
    }

    @Test fun moreLeftAsksToRunAgainSoonAndAFailureDoesNot() {
        val more = Task("suggest", quiet) { true }
        assertTrue(NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(more), everything, noWindow))
        assertEquals(NightState.Result.MORE, NightState.result(ctx, "suggest"))
        val done = Task("suggest", quiet) { false }
        assertFalse(NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(done), everything, noWindow))
        val boom = Task("reel", quiet) { error("boom") }
        val after = Task("copies", quiet) { false }
        assertFalse(NightRunner.run(ctx, NightRunner.QUIET, { false }, listOf(boom, after), everything, noWindow))
        assertEquals(NightState.Result.FAILED, NightState.result(ctx, "reel"))
        assertEquals("one failing task doesn't stop the next", 1, after.runs.get())
    }

    @Test fun aStopEndsTheRunWithinOneSlice() {
        val stop = AtomicBoolean(false)
        val checks = AtomicInteger()
        val slow = Task("suggest", quiet) { s -> while (!s()) { checks.incrementAndGet(); Thread.sleep(5) }; true }
        val next = Task("copies", quiet)
        Thread { Thread.sleep(150); stop.set(true) }.start()
        val t0 = System.nanoTime()
        val more = NightRunner.run(ctx, NightRunner.QUIET, stop::get, listOf(slow, next), everything, noWindow)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("stopped in $ms ms", ms < 2_000)
        assertTrue("work was left: run again", more)
        assertEquals(0, next.runs.get())
        assertEquals(NightState.Result.MORE, NightState.result(ctx, "suggest"))
    }

    @Test fun dueTasksShareTheTimeInSlices() {
        val clock = AtomicLong(0)
        val started = CopyOnWriteArrayList<Long>()
        fun busy(id: String) = Task(id, quiet) { s -> started += clock.get(); while (!s()) clock.addAndGet(1_000); true }
        val tasks = listOf(busy("suggest"), busy("copies"), busy("reel"))
        val more = NightRunner.run(ctx, NightRunner.QUIET, { false }, tasks, everything, noWindow, mono = clock::get, budgetMs = 9 * 60_000L)
        assertTrue(more)
        assertEquals("each its share of 9 minutes", listOf(0L, 180_000L, 360_000L), started.toList())
        assertEquals(540_000L, clock.get())
    }

    @Test fun storePcWorkRunsInsideTheWindowOpenedOnce() {
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val open = AtomicBoolean(false)
        val windows = NightRunner.Windows {
            opened.incrementAndGet(); open.set(true)
            AutoCloseable { closed.incrementAndGet(); open.set(false) }
        }
        val seenOpen = CopyOnWriteArrayList<Boolean>()
        val a = Task("backup", home) { seenOpen += open.get(); false }
        val b = Task("offload", home) { seenOpen += open.get(); false }
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(a, b), everything, windows)
        assertEquals(listOf(true, true), seenOpen)
        assertEquals(1, opened.get()); assertEquals(1, closed.get())
        // Home work that doesn't need the store PC opens nothing.
        val c = Task("flight", setOf(Need.CHARGING, Need.UNMETERED))
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(c), everything, windows)
        assertEquals(1, opened.get())
        // Closed even when a task throws.
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(Task("backup", home) { error("boom") }), everything, windows)
        assertEquals(2, closed.get())
    }

    @Test fun noWindowMeansNoStorePcWorkButTheRestGoesOn() {
        val store = Task("backup", home)
        val other = Task("flight", setOf(Need.CHARGING, Need.UNMETERED))
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(store, other), everything, NightRunner.Windows { null })
        assertEquals(0, store.runs.get())
        assertEquals(1, other.runs.get())
        assertEquals(NightState.Result.NO_WINDOW, NightState.result(ctx, "backup"))
    }

    @Test fun aTaskNeverRunsTwiceAtOnce() {
        val t = Task("backup", home)
        assertTrue(NightRunner.claim("backup"))
        try {
            assertTrue("busy elsewhere: try again soon", NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(t), everything, NightRunner.Windows { AutoCloseable {} }))
            assertEquals(0, t.runs.get())
        } finally { NightRunner.unclaim("backup") }
        NightRunner.run(ctx, NightRunner.HOME, { false }, listOf(t), everything, NightRunner.Windows { AutoCloseable {} })
        assertEquals(1, t.runs.get())
    }

    /* ---------- the job service ---------- */

    /** Android's JobParameters for [jobId] (its constructor is hidden; filled in by type). */
    private fun params(jobId: Int, extras: PersistableBundle = PersistableBundle()): JobParameters {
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

    @Test fun aColdStartedJobHasTheStoreLoadedBeforeItRuns() {
        Store.resetForTest()
        assertFalse(Store.loaded)
        val job = Robolectric.setupService(NightJob::class.java)
        val seen = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        job.runner = { _, _, _ -> seen.put(Store.loaded); false }
        assertTrue(job.onStartJob(params(NightRunner.HOME)))
        assertEquals(true, seen.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        Store.resetForTest()
    }

    @Test fun theJobStopsWhenAndroidSaysSoAndComesBack() {
        val job = Robolectric.setupService(NightJob::class.java)
        val inRun = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.CountDownLatch(1)
        job.runner = { _, id, stop -> assertEquals(NightRunner.QUIET, id); inRun.countDown(); while (!stop()) Thread.sleep(5); out.countDown(); true }
        val p = params(NightRunner.QUIET)
        assertEquals(NightRunner.QUIET, p.jobId)
        assertTrue(job.onStartJob(p))
        assertTrue(inRun.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("run again later", job.onStopJob(p))
        assertTrue("stopped within a slice", out.await(2, java.util.concurrent.TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Android stopped it: not finished by hand", shadowOf(job).isJobFinished)
    }

    @Test fun aFinishedRunSaysWhetherMoreIsLeft() {
        for (more in listOf(true, false)) {
            val job = Robolectric.setupService(NightJob::class.java)
            val done = java.util.concurrent.CountDownLatch(1)
            job.runner = { _, _, _ -> done.countDown(); more }
            assertTrue(job.onStartJob(params(NightRunner.HOME)))
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val until = System.currentTimeMillis() + 5000
            while (!shadowOf(job).isJobFinished && System.currentTimeMillis() < until) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
            assertTrue(shadowOf(job).isJobFinished)
            assertEquals(more, shadowOf(job).isRescheduleNeeded)
        }
        assertFalse("another job id isn't its", Robolectric.setupService(NightJob::class.java).onStartJob(params(45110)))
    }

    /* ---------- the home Wi-Fi and the store PC ---------- */

    private fun ip(s: String) = InetAddress.getByName(s)

    /* ---------- the network watched for a window's own server ---------- */

    private fun lp(at: InetAddress): android.net.LinkProperties {
        val lp = android.net.LinkProperties()
        val la = android.net.LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType).newInstance(at, 24)
        android.net.LinkProperties::class.java.getMethod("addLinkAddress", android.net.LinkAddress::class.java).invoke(lp, la)
        return lp
    }

    private val cm get() = ctx.getSystemService(android.net.ConnectivityManager::class.java)

    @Test fun theWatchSeesTheHotspotTurnedOn() {
        val at = InetAddress.getByName("192.168.1.20")
        val lost = AtomicInteger()
        val w = StoreWindow.watch(ctx, at, { lost.incrementAndGet() }, carried = { true })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("on the home Wi-Fi: nothing yet", 0, lost.get())
        @Suppress("DEPRECATION")
        ctx.sendStickyBroadcast(android.content.Intent("android.net.wifi.WIFI_AP_STATE_CHANGED").putExtra("wifi_state", 13))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, lost.get())
        w.close()
        assertEquals("the callback is gone", 0, shadowOf(cm).networkCallbacks.size)
        // Already a hotspot when it starts: lost at once.
        val again = AtomicInteger()
        StoreWindow.watch(ctx, at, { again.incrementAndGet() }, carried = { true }).close()
        assertEquals(1, again.get())
    }

    @Test fun theWatchSeesItsWifiGo() {
        val at = InetAddress.getByName("192.168.1.20")
        val lost = AtomicInteger()
        val w = StoreWindow.watch(ctx, at, { lost.incrementAndGet() }, carried = { true })
        val cb = shadowOf(cm).networkCallbacks.single()
        val home = org.robolectric.shadows.ShadowNetwork.newInstance(5)
        val other = org.robolectric.shadows.ShadowNetwork.newInstance(6)
        cb.onLinkPropertiesChanged(home, lp(at))
        cb.onLinkPropertiesChanged(other, lp(InetAddress.getByName("10.0.0.5")))
        cb.onLost(other)
        assertEquals("another Wi-Fi going is nothing", 0, lost.get())
        cb.onLost(home)
        assertEquals(1, lost.get())
        cb.onLost(home)
        assertEquals("once", 1, lost.get())
        w.close()
        // Its address changed on the same network: gone too.
        val moved = AtomicInteger()
        StoreWindow.watch(ctx, at, { moved.incrementAndGet() }, carried = { true }).use {
            val cb2 = shadowOf(cm).networkCallbacks.single()
            cb2.onLinkPropertiesChanged(home, lp(at))
            cb2.onLinkPropertiesChanged(home, lp(InetAddress.getByName("192.168.1.21")))
            assertEquals(1, moved.get())
        }
        // Gone before it started watching: lost at once.
        val late = AtomicInteger()
        StoreWindow.watch(ctx, at, { late.incrementAndGet() }, carried = { false }).close()
        assertEquals(1, late.get())
    }

    @Test fun homeWifiIsTheDeskServersOwnRules() {
        val lan = listOf(ip("192.168.1.20") to 24)
        assertEquals("192.168.1.20", StoreWindow.pickHome(true, lan, false)!!.address.hostAddress)
        assertNull("not Wi-Fi (an unmetered Ethernet or a paid hotspot)", StoreWindow.pickHome(false, lan, false))
        assertNull("the phone is a hotspot", StoreWindow.pickHome(true, lan, true))
        assertNull("a public address", StoreWindow.pickHome(true, listOf(ip("8.8.8.8") to 24), false))
        assertNull("carrier NAT", StoreWindow.pickHome(true, listOf(ip("100.64.3.4") to 10), false))
        assertNull("link-local", StoreWindow.pickHome(true, listOf(ip("169.254.1.1") to 16), false))
        val h = StoreWindow.pickHome(true, listOf(ip("fd00::5") to 64, ip("10.1.2.3") to 8), false)!!
        assertEquals("IPv6 is skipped", "10.1.2.3", h.address.hostAddress)
        assertEquals(8, h.prefix)
    }

    @Test fun theStorePcCountsWhilePairedAndSeenInTheLast30Days() {
        val now = 100L * 24 * 60 * 60_000
        val day = 24L * 60 * 60_000
        fun dev(seen: Long, kind: String = DeskPairing.PC) = DeskPairing.Device("id", "VB Desk on PC", "fp", ByteArray(32), 0, seen, kind)
        assertTrue(StoreWindow.usable(dev(now - day), now))
        assertTrue(StoreWindow.usable(dev(now - 30 * day), now))
        assertFalse(StoreWindow.usable(dev(now - 31 * day), now))
        assertFalse("a TV is never the store PC", StoreWindow.usable(dev(now, DeskPairing.TV), now))
        assertFalse("no longer paired", StoreWindow.usable(null, now))
        StoreWindow.setStorePc(ctx, "abc")
        assertEquals("abc", StoreWindow.storePcId(ctx))
        assertFalse("picked, but not paired", StoreWindow.storePcReady(ctx, now))
        StoreWindow.setStorePc(ctx, null)
        assertNull(StoreWindow.storePcId(ctx))
    }

    /* ---------- what's kept ---------- */

    @Test fun nightStateKeepsOneShortLinePerTask() {
        assertEquals(0L, NightState.lastRun(ctx, "backup"))
        assertFalse("never ran: nothing to warn about", NightState.quietFor(ctx, 1_000_000_000L))
        NightState.record(ctx, "backup", 1_000L, NightState.Result.DONE)
        assertEquals(1_000L, NightState.lastRun(ctx, "backup"))
        assertEquals(NightState.Result.DONE, NightState.result(ctx, "backup"))
        NightState.setStatus(ctx, "backup", "Last backup:\nSun 20 Dec " + "x".repeat(300))
        val s = NightState.status(ctx, "backup")!!
        assertFalse(s.contains('\n'))
        assertEquals(NightState.MAX_STATUS, s.length)
        val night = 24L * 60 * 60_000
        assertFalse(NightState.quietFor(ctx, 1_000L + 2 * night))
        assertTrue(NightState.quietFor(ctx, 1_000L + 3 * night))
        NightState.setStatus(ctx, "backup", null)
        assertNull(NightState.status(ctx, "backup"))
        assertTrue("its own file", java.io.File(ctx.dataDir, "shared_prefs/${NightState.FILE}.xml").exists() || ctx.getSharedPreferences(NightState.FILE, 0).all.isNotEmpty())
    }
}
