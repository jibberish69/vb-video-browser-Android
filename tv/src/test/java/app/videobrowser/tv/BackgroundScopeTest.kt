package app.videobrowser.tv

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 🌙 Background work never keeps a private scope open (docs/ROADMAP-5.md §1.9): the private
 * requests the owner didn't ask for carry `X-VB-Bg: 1`, the phone doesn't count them as use, and
 * the TV's own idle timer counts only keys and watched playback. Also the pieces later lanes build
 * on: [PhoneLink.request], [TvSession.onScreen] and [TvSession.inFront]. A read the phone was too
 * busy for is asked for again, not dropped until more news.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class BackgroundScopeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun setUp() = TvSession.resetScreens()

    @After fun tearDown() {
        TvSession.clear()
        idle()
        TvSession.resetScreens()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > until) fail("timed out waiting for: $what")
            Thread.sleep(10)
            idle()
        }
    }

    private fun privateReads(p: M3Phone) = p.fake.requests.filter { it.path == "/v1/library?area=private" }

    /** The area opened as after the PIN and the tap: the phone's scope lasts [phoneIdleMs] without use, the TV's [tvIdleMs]. */
    private fun open(p: M3Phone, phoneIdleMs: Long, tvIdleMs: Long): PrivateArea {
        p.idleMs = phoneIdleMs
        p.clock = { SystemClock.elapsedRealtime() }
        val link = TvSession.use(p.link())
        p.openScope("real")
        return TvSession.openPrivate(context, link, PhoneLink.Unlock.Open(System.currentTimeMillis() + 7_200_000, tvIdleMs))
    }

    /**
     * Five minutes with no key: every 10 s the private library changes on the phone and the TV
     * reads it again. Returns how long after opening the area was wiped (-1: never).
     */
    private fun fiveMinutesOfBackgroundReads(p: M3Phone): Long {
        val openedAt = SystemClock.elapsedRealtime()
        for (i in 1..30) {
            val before = p.backgroundSkips.get()
            p.privateLib = M3Phone.PRIVATE_LIB.replace("privR1", "privR${i + 1}")
            waitFor("a background read, or the wipe") { p.backgroundSkips.get() > before || TvSession.privateArea == null || p.touches.get() > 0 }
            if (TvSession.privateArea == null) return SystemClock.elapsedRealtime() - openedAt
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            if (TvSession.privateArea == null) return SystemClock.elapsedRealtime() - openedAt
        }
        return -1
    }

    private fun thumbsOf(p: M3Phone, mid: String) = p.fake.requests.filter { it.path.startsWith("/v1/thumb/$mid") }

    /** The private library with one more video, [mid], at the front, as rev [rev]. */
    private fun withVideo(mid: String, rev: String) = M3Phone.PRIVATE_LIB.replace("privR1", rev)
        .replace(""""videos":[""", """"videos":[{"mid":"$mid","name":"new.mp4","durationMs":30000,"clips":[]},""")

    @Test fun picturesOfItemsThatArriveWithNoKeyAreBackground(): Unit = M3Phone().use { p ->
        val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 600_000)
        val home = Robolectric.buildActivity(HomeActivity::class.java, Intent(context, HomeActivity::class.java).putExtra(HomeActivity.PRIVATE, true)).setup()
        idle()
        waitFor("the first private picture") { thumbsOf(p, M3Phone.PRIVATE_MID).isNotEmpty() }
        assertFalse("a picture as the private Home opens is the owner's", thumbsOf(p, M3Phone.PRIVATE_MID).first().background)
        Thread.sleep(300)
        idle()

        // Ten seconds with no key, then a video arrives on the phone: its picture is nobody's doing.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        val touches = p.touches.get()
        val usedAt = area.phoneUsedAt
        val arrived = "nEw1q2vX8sY1nC4dE5fG6h"
        p.privateLib = withVideo(arrived, "privR2")
        waitFor("the new video's picture") { thumbsOf(p, arrived).isNotEmpty() }
        Thread.sleep(300)
        idle()
        assertTrue("the new video's picture is background", thumbsOf(p, arrived).all { it.background })
        assertEquals("the phone counted nothing", touches, p.touches.get())
        assertEquals("the TV knows the phone didn't count it", usedAt, area.phoneUsedAt)
        assertNotNull(TvSession.privateArea)

        // Right after a key, a picture is the owner's again.
        TvSession.touchPrivate()
        val next = "nExT1q2vX8sY1nC4dE5fG6"
        p.privateLib = withVideo(next, "privR3")
        waitFor("the next video's picture") { thumbsOf(p, next).isNotEmpty() }
        waitFor("the phone counting it") { p.touches.get() > touches }
        assertFalse(thumbsOf(p, next).first().background)
        waitFor("the TV knowing the phone counted it") { area.phoneUsedAt > usedAt }
        home.pause().stop().destroy()
    }

    @Test fun anOlderPhonesPollIsBackground(): Unit = M3Phone().use { p ->
        // No `changes` in hello: the TV reads the private library on a timer instead.
        p.features = listOf("library", "media", "thumb", "private")
        val poll = TvSession.pollMs
        TvSession.pollMs = 50
        try {
            val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 600_000)
            val usedAt = area.phoneUsedAt
            waitFor("two polls") { privateReads(p).size >= 2 }
            assertTrue("every poll is background", privateReads(p).all { it.background })
            assertTrue("no long poll on a phone that doesn't offer it", p.fake.requests.none { it.path.startsWith("/v1/changes") })
            assertEquals("the TV knows the phone didn't count them", usedAt, area.phoneUsedAt)
            assertEquals(0, p.touches.get())
            assertTrue(p.backgroundSkips.get() >= 2)
        } finally {
            TvSession.pollMs = poll
        }
    }

    @Test fun backgroundRequestsCarryTheMarkAndTheOwnersDont(): Unit = M3Phone().use { p ->
        p.openScope("real")
        val link = p.link()
        link.privateLibrary(null)
        link.privateLibrary(null, background = true)
        link.thumb(M3Phone.PRIVATE_MID)
        link.thumb(M3Phone.PRIVATE_MID, background = true)
        link.media(M3Phone.PRIVATE_MID, 0, null).disconnect()
        link.media(M3Phone.PRIVATE_MID, 0, null, background = true).disconnect()
        val marks = p.fake.requests.map { it.path.substringBefore('?') to it.headers["x-vb-bg"] }
        assertEquals(
            listOf(
                "/v1/library" to null, "/v1/library" to "1",
                "/v1/thumb/${M3Phone.PRIVATE_MID}" to null, "/v1/thumb/${M3Phone.PRIVATE_MID}" to "1",
                "/v1/media/${M3Phone.PRIVATE_MID}" to null, "/v1/media/${M3Phone.PRIVATE_MID}" to "1",
            ),
            marks,
        )
        assertEquals(3, p.touches.get())
        assertEquals(3, p.backgroundSkips.get())
    }

    @Test fun thePhonesNewsIsReadInTheBackgroundAndDoesntMoveThePhonesTimer(): Unit = M3Phone().use { p ->
        val area = open(p, phoneIdleMs = 60_000, tvIdleMs = 60_000)
        val usedAt = area.phoneUsedAt
        p.privateLib = M3Phone.PRIVATE_LIB.replace("privR1", "privR2")
        waitFor("the new private library") { area.library?.rev == "privR2" }
        assertTrue(privateReads(p).isNotEmpty())
        assertTrue("every read the phone's news caused is background", privateReads(p).all { it.background })
        assertEquals("the TV knows the phone didn't count it", usedAt, area.phoneUsedAt)
        assertEquals(0, p.touches.get())
    }

    @Test fun theCheckAfterA404IsBackground(): Unit = M3Phone().use { p ->
        open(p, phoneIdleMs = 60_000, tvIdleMs = 60_000)
        waitFor("the first read") { privateReads(p).isNotEmpty() }
        val before = privateReads(p).size
        TvSession.checkPrivate()
        waitFor("the check") { privateReads(p).size > before }
        assertTrue(privateReads(p).drop(before).all { it.background })
    }

    @Test fun theKeepaliveIsTheOwnersUseAndIsNotMarked(): Unit = M3Phone().use { p ->
        val area = open(p, phoneIdleMs = 60_000, tvIdleMs = 60_000)
        waitFor("the first read") { privateReads(p).isNotEmpty() }
        val before = privateReads(p).size
        // A key 5 s in, then nothing reaches the phone for half its idle time: the keepalive goes.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        TvSession.touchPrivate()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(26))
        waitFor("the keepalive") { privateReads(p).drop(before).any { !it.background } }
        assertTrue(p.touches.get() >= 1)
        assertNotNull(TvSession.privateArea)
        assertTrue("the TV knows the phone heard of use", area.phoneUsedAt >= area.lastUse)
    }

    @Test fun backgroundReadsAloneLetThePhoneEndItsScopeAtItsIdleTime(): Unit = M3Phone().use { p ->
        // The TV's own limit is far off: only the phone's timer can end it here.
        open(p, phoneIdleMs = 60_000, tvIdleMs = 600_000)
        val touchedAt = p.touchedAt
        val wipedAfter = fiveMinutesOfBackgroundReads(p)
        assertTrue("the phone's scope ended despite the reads (after $wipedAfter ms)", wipedAfter in 60_000..70_000)
        assertTrue(p.backgroundSkips.get() >= 6)
        assertEquals("nothing the owner didn't do counted as use", 0, p.touches.get())
        assertEquals(touchedAt, p.touchedAt)
        assertEquals("none", p.scope)
        Thread.sleep(200)
        assertTrue("the phone started it: no /lock", p.locks.isEmpty())
    }

    @Test fun backgroundReadsAloneLetTheTvLockAtItsIdleTime(): Unit = M3Phone().use { p ->
        // The phone's own limit is far off: only the TV's timer can end it here.
        val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 60_000)
        val wipedAfter = fiveMinutesOfBackgroundReads(p)
        assertTrue("the TV locked despite the reads (after $wipedAfter ms)", wipedAfter in 60_000..70_000)
        assertFalse(area.open)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.IDLE), p.locks)
        assertEquals(0, p.touches.get())
    }

    @Test fun requestReachesOtherRoutesWithBodiesMarksAndErrors(): Unit = M3Phone().use { p ->
        val posted = mutableListOf<String>()
        p.more = { r ->
            when {
                r.path.startsWith("/v1/events?") -> FakePhone.Response(200, """{"run":"r1","events":[],"next":0}""")
                r.path == "/v1/remote/state" && r.method == "POST" -> { posted += r.text; FakePhone.Response(204) }
                r.path == "/v1/busy" -> FakePhone.Response(503, """{"error":{"code":"busy","message":"Busy"}}""", "application/json")
                    .let { FakePhone.Response(it.status, it.body, it.headers + ("Retry-After" to "3")) }
                else -> null
            }
        }
        val link = p.link()
        val ev = link.request("GET", "/v1/events?run=&after=0", longWait = true, background = true, readTimeoutMs = 40_000)
        assertEquals(200, ev.status)
        assertTrue(ev.ok)
        assertEquals("", ev.code)
        assertEquals("""{"run":"r1","events":[],"next":0}""", ev.text)
        assertTrue(p.fake.requests.last().background)

        val st = link.request("POST", "/v1/remote/state", """{"v":1,"state":"idle"}""".toByteArray())
        assertEquals(204, st.status)
        assertEquals(listOf("""{"v":1,"state":"idle"}"""), posted)
        assertEquals("application/json", p.fake.requests.last().headers["content-type"])
        assertFalse(p.fake.requests.last().background)

        val busy = link.request("GET", "/v1/busy")
        assertEquals(503, busy.status)
        assertEquals("busy", busy.code)
        assertEquals(3L, busy.retryAfterS)
        assertFalse(busy.ok)
        assertEquals("not_found", link.request("GET", "/v1/nothing").code)

        for (bad in listOf("GET" to "/v2/hello", "GET" to "/v1/a b", "DELETE" to "/v1/hello", "GET" to "http://x/v1/hello")) {
            try { link.request(bad.first, bad.second); fail("$bad") } catch (_: IllegalArgumentException) { }
        }
        try { link.request("GET", "/v1/hello", ByteArray(1)); fail("a GET with a body") } catch (_: IllegalArgumentException) { }
    }

    @Test fun longPollsHoldNoPlaceSoPicturesNeverQueueBehindThem(): Unit = M3Phone().use { p ->
        val release = CountDownLatch(1)
        p.more = { r -> if (r.path.startsWith("/v1/events?")) { release.await(20, TimeUnit.SECONDS); FakePhone.Response(200, """{"events":[]}""") } else null }
        val link = p.link()
        // More long polls than there are places (two).
        val polls = (1..PhoneLink.MAX_OPENING + 1).map {
            Thread { link.request("GET", "/v1/events?run=&after=0", longWait = true, readTimeoutMs = 30_000) }.apply { start() }
        }
        waitFor("the polls waiting") { p.fake.requests.count { it.path.startsWith("/v1/events?") } == polls.size }
        val t0 = System.currentTimeMillis()
        assertNotNull(link.thumb(M3Phone.PUBLIC_MID))
        assertTrue("the picture didn't wait for the polls", System.currentTimeMillis() - t0 < 5000)
        release.countDown()
        polls.forEach { it.join(10_000) }
    }

    @Test fun onScreenFollowsVbTvComingAndGoingNotMovesInsideIt() {
        val heard = mutableListOf<Boolean>()
        val l: (Boolean) -> Unit = { heard += it }
        TvSession.addScreenListener(l)
        assertFalse(TvSession.onScreen)
        TvSession.screenStarted()
        assertTrue(TvSession.onScreen)
        // A move inside VB TV: the next screen starts before the last one stops.
        TvSession.screenStarted()
        TvSession.screenStopped(false)
        // A turn of the screen: stopped and started again.
        TvSession.screenStopped(true)
        TvSession.screenStarted()
        assertEquals(listOf(true), heard)
        TvSession.screenStopped(false)
        assertFalse(TvSession.onScreen)
        assertEquals(listOf(true, false), heard)

        // A listener added while VB TV is on the screen hears so at once.
        TvSession.screenStarted()
        val late = mutableListOf<Boolean>()
        TvSession.addScreenListener { late += it }
        idle()
        assertEquals(listOf(true), late)
        TvSession.removeScreenListener(l)
        TvSession.screenStopped(false)
        assertEquals(listOf(true, false, true), heard)
        assertEquals(listOf(true, false), late)
    }

    @Test fun onScreenFollowsRealScreens(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val heard = mutableListOf<Boolean>()
        TvSession.addScreenListener { heard += it }
        val ctl = Robolectric.buildActivity(PinActivity::class.java).setup()
        idle()
        assertTrue(TvSession.onScreen)
        ctl.pause().stop()
        idle()
        assertFalse(TvSession.onScreen)
        assertEquals(listOf(true, false), heard)
        ctl.destroy()
    }

    @Test fun inFrontFollowsResumedScreensNotStartedOnes() {
        val heard = mutableListOf<Boolean>()
        val l: (Boolean) -> Unit = { heard += it }
        TvSession.addFrontListener(l)
        assertFalse(TvSession.inFront)
        TvSession.screenStarted()
        TvSession.screenResumed()
        assertTrue(TvSession.inFront)
        assertEquals(listOf(true), heard)

        // A see-through overlay (the TV's system panel, the Assistant): paused, still started.
        TvSession.screenPaused()
        assertTrue("still started", TvSession.onScreen)
        assertFalse("not in front", TvSession.inFront)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS))
        assertEquals(listOf(true, false), heard)
        TvSession.screenResumed()
        assertEquals(listOf(true, false, true), heard)

        // A move inside VB TV: this screen pauses, the next resumes, then this one stops.
        TvSession.screenPaused()
        idle()
        TvSession.screenStarted()
        TvSession.screenResumed()
        TvSession.screenStopped(false)
        // A turn of the screen: paused, stopped, started and resumed again.
        TvSession.screenPaused()
        TvSession.screenStopped(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS / 2))
        TvSession.screenStarted()
        TvSession.screenResumed()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS * 2))
        assertEquals("neither stops the work", listOf(true, false, true), heard)

        // A listener added while VB TV is in front hears so at once.
        val late = mutableListOf<Boolean>()
        TvSession.addFrontListener { late += it }
        idle()
        assertEquals(listOf(true), late)
        TvSession.removeFrontListener(l)
        TvSession.screenPaused()
        TvSession.screenStopped(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TvSession.FRONT_GRACE_MS))
        assertFalse(TvSession.inFront)
        assertEquals(listOf(true, false, true), heard)
        assertEquals(listOf(true, false), late)
    }

    /** The phone answers 503 (busy, Retry-After 5) to the first read that [what] matches. */
    private fun busyOnce(p: M3Phone, what: (FakePhone.Request) -> Boolean): java.util.concurrent.atomic.AtomicBoolean {
        val done = java.util.concurrent.atomic.AtomicBoolean()
        p.first = { r ->
            if (what(r) && done.compareAndSet(false, true))
                FakePhone.Response(503, """{"error":{"code":"busy","message":"Busy"}}""".toByteArray(), mapOf("Content-Type" to "application/json", "Retry-After" to "5"))
            else null
        }
        return done
    }

    @Test fun aPrivateReadThePhoneWasTooBusyForIsAskedAgain(): Unit = M3Phone().use { p ->
        val was = TvSession.busyMs
        TvSession.busyMs = 50
        try {
            val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 600_000)
            waitFor("the first private library") { area.library?.rev == "privR1" }
            val busy = busyOnce(p) { it.path == "/v1/library?area=private" }
            p.privateLib = M3Phone.PRIVATE_LIB.replace("privR1", "privR2")
            waitFor("the busy answer") { busy.get() }
            waitFor("the new private library, on a later loop", 5_000) { area.library?.rev == "privR2" }
            assertTrue(area.open)
        } finally {
            TvSession.busyMs = was
        }
    }

    @Test fun aPublicReadThePhoneWasTooBusyForIsAskedAgain(): Unit = M3Phone().use { p ->
        val was = TvSession.busyMs
        TvSession.busyMs = 50
        try {
            val busy = busyOnce(p) { it.path == "/v1/library?area=public" }
            val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 600_000)
            waitFor("the busy answer") { busy.get() }
            waitFor("the public library, on a later loop", 5_000) { TvSession.library?.rev == "pubR1" }
            p.publicLib = M3Phone.PUBLIC_LIB.replace("pubR1", "pubR2")
            busy.set(false)
            waitFor("the second busy answer") { busy.get() }
            waitFor("the new public library, on a later loop", 5_000) { TvSession.library?.rev == "pubR2" }
            assertTrue(area.open)
        } finally {
            TvSession.busyMs = was
        }
    }

    @Test fun backgroundReadsAreNotTheOwnersUse(): Unit = M3Phone().use { p ->
        val area = open(p, phoneIdleMs = 600_000, tvIdleMs = 60_000)
        waitFor("the first read") { privateReads(p).isNotEmpty() }
        val openedUse = area.lastUse
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        p.privateLib = M3Phone.PRIVATE_LIB.replace("privR1", "privR9")
        waitFor("the new private library") { area.library?.rev == "privR9" }
        assertEquals("the TV's idle timer didn't move", openedUse, area.lastUse)
        // A key does move it.
        TvSession.touchPrivate()
        assertTrue(area.lastUse > openedUse)
    }
}
