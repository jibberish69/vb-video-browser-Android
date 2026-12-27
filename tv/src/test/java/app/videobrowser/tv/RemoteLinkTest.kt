package app.videobrowser.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * 📱 The phone as the TV's remote (docs/ROADMAP-5.md §12), against the stand-in phone with the
 * mailbox and `/v1/remote/state`: every command, the state sent back, and when the TV listens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class RemoteLinkTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pub = M3Phone.PUBLIC_MID
    private val priv = M3Phone.PRIVATE_MID
    private val controllers = ArrayList<ActivityController<*>>()

    @Before fun setUp() { TvSession.resetScreens(); RemoteLink.reset() }

    @After fun tearDown() {
        controllers.forEach { c -> runCatching { if (!c.get().isDestroyed) c.pause().stop().destroy() } }
        RemoteLink.reset()
        RemoteLink.restMs = 30_000
        TvSession.clear()
        idle()
        TvSession.resetScreens()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Long enough for a busy build machine; a working TV takes a few ms. */
    private fun waitFor(what: String, ms: Long = 30_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > until) fail("timed out waiting for: $what")
            Thread.sleep(5)
            idle()
        }
    }

    private fun press(a: Activity, keyCode: Int) {
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        idle()
    }

    private fun <A : Activity> up(c: ActivityController<A>): ActivityController<A> { controllers += c; c.setup(); idle(); return c }

    /** Public Home in front, its wait open on the phone. */
    private fun home(p: M3Phone): ActivityController<HomeActivity> {
        p.stallMedia = true
        TvSession.use(p.offerRemote().link())
        val h = up(Robolectric.buildActivity(HomeActivity::class.java))
        waitFor("the wait") { p.eventsWaiting.get() == 1 && RemoteLink.ready }
        waitFor("the library") { TvSession.library != null }
        return h
    }

    /** The screen RemoteLink asks Android for, as Android brings it up: over [under]. */
    private fun opened(under: ActivityController<*>? = null): ActivityController<out Activity> {
        var i: Intent? = null
        waitFor("the screen") { i = shadowOf(context as android.app.Application).nextStartedActivity; i != null }
        val wall = i!!.component!!.className == WallActivity::class.java.name
        assertTrue("a move inside VB TV, not leaving", i!!.flags and Intent.FLAG_ACTIVITY_NO_USER_ACTION != 0)
        under?.pause()
        val c = up(if (wall) Robolectric.buildActivity(WallActivity::class.java, i) else Robolectric.buildActivity(PlayerActivity::class.java, i))
        under?.stop()
        return c
    }

    private fun item(mid: String, start: Long = 1000, end: Long = 5000, loop: Boolean = true) =
        """{"mid":"$mid","start":$start,"end":$end,"loop":$loop}"""

    private fun play(session: String, items: List<String>, mode: String = "player", tiles: Int = 1, sound: Int = 0, startAt: Int = 0) =
        """{"session":"$session","mode":"$mode","tiles":$tiles,"sound":$sound,"items":[${items.joinToString(",")}],"startAt":$startAt}"""

    private fun ctl(session: String, what: String, more: String = "") = """{"session":"$session","do":"$what"$more}"""

    private fun lastState(p: M3Phone): JSONObject? = p.states.lastOrNull()?.second
    /** As [waitState] while the TV's clock runs: Media3 tries a broken video a few times first. */
    private fun waitStateInTime(p: M3Phone, what: String, cond: (JSONObject) -> Boolean) =
        waitFor(what) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)); lastState(p)?.let(cond) == true }
    private fun waitState(p: M3Phone, what: String, cond: (JSONObject) -> Boolean) = waitFor("state $what, last ${lastState(p)}") { lastState(p)?.let(cond) == true }
    private fun JSONObject.tile(i: Int) = getJSONArray("tiles").getJSONObject(i)

    private val a = "Zq81AAAAAAAA"
    private val b = "Zq81BBBBBBBB"

    /* ---------- ▶ the player ---------- */

    @Test fun thePlayerDoesEverythingThePhoneAsks(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub), item(pub, 2000, 4000), item(pub, 0, 9000)), startAt = 1))
        val c = opened(home)
        val screen = c.get() as PlayerActivity
        val player = screen.player!!
        assertEquals(1, player.currentMediaItemIndex)
        assertTrue(player.playWhenReady)
        assertEquals("a clip loops until Next", Player.REPEAT_MODE_ONE, player.repeatMode)
        waitState(p, "playing the second") { it.getString("state") == "playing" && it.tile(0).getInt("item") == 1 }
        lastState(p)!!.let {
            assertEquals(1, it.getInt("v"))
            assertEquals(a, it.getString("session"))
            assertEquals("player", it.getString("mode"))
            assertEquals("", it.getString("error"))
            assertEquals(pub, it.tile(0).getString("mid"))
            assertEquals(2000, it.tile(0).getLong("durMs"))
            assertEquals(setOf("i", "mid", "item", "posMs", "durMs"), it.tile(0).keys().asSequence().toSet())
        }

        p.send("remote.ctl", ctl(a, "pause"))
        waitFor("paused") { !player.playWhenReady }
        waitState(p, "paused") { it.getString("state") == "paused" }
        p.send("remote.ctl", ctl(a, "play"))
        waitState(p, "playing") { it.getString("state") == "playing" }
        assertTrue(player.playWhenReady)
        p.send("remote.ctl", ctl(a, "seek", ""","toMs":1500,"tile":0"""))
        waitFor("the seek") { player.currentPosition == 1500L }
        waitState(p, "the seek") { it.tile(0).getLong("posMs") == 1500L }

        p.send("remote.ctl", ctl(a, "next"))
        waitState(p, "the third") { it.tile(0).getInt("item") == 2 }
        assertEquals(2, player.currentMediaItemIndex)
        // The last one: Next has nowhere to go. Previous goes back through the list.
        p.send("remote.ctl", ctl(a, "next"))
        p.send("remote.ctl", ctl(a, "prev"))
        waitState(p, "the second again") { it.tile(0).getInt("item") == 1 }
        // A tile the player hasn't got, and words that mean nothing, do nothing.
        p.send("remote.ctl", ctl(a, "pause", ""","tile":3"""))
        p.send("remote.ctl", ctl(a, "dance"))
        p.send("backup.due", """{"setId":"x"}""")
        p.send("remote.ctl", ctl(a, "prev"))
        waitState(p, "the first") { it.tile(0).getInt("item") == 0 }
        assertTrue(player.playWhenReady)

        p.send("remote.stop", """{"session":"$a"}""")
        waitFor("closing") { screen.isFinishing }
        waitState(p, "idle") { it.getString("state") == "idle" && it.getJSONArray("tiles").length() == 0 }
        assertNull(RemoteLink.session)
        // Every wait and every state is background: neither is the owner's use of a private area.
        assertTrue(p.fake.requests.filter { it.path.startsWith("/v1/events") || it.path == "/v1/remote/state" }.all { it.background })
    }

    @Test fun itemsThatDontLoopFollowOneAnotherAndTheEndIsIdle(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub, loop = false), item(pub, loop = true), item(pub, 0, 0, loop = false))))
        val player = (opened(home).get() as PlayerActivity).player!!
        assertEquals(Player.REPEAT_MODE_OFF, player.repeatMode)
        player.seekToNextMediaItem()
        idle()
        assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
        p.send("remote.ctl", ctl(a, "next"))
        waitState(p, "the whole video") { it.tile(0).getInt("item") == 2 }
        // No end was given: its length is the library's until the player knows better.
        assertEquals(93_000, lastState(p)!!.tile(0).getLong("durMs"))
        assertEquals(Player.REPEAT_MODE_OFF, player.repeatMode)
    }

    @Test fun backOnTheTvEndsItAndThePhoneHears(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        val c = opened(home)
        waitState(p, "playing") { it.getString("state") == "playing" }
        // The TV's own remote steers it too, and the phone hears.
        press(c.get(), KeyEvent.KEYCODE_DPAD_CENTER)
        waitState(p, "paused by the TV's remote") { it.getString("state") == "paused" }
        c.get().finish()
        home.restart().start().resume()
        c.pause().stop().destroy()
        waitState(p, "idle") { it.getString("state") == "idle" }
        val n = p.states.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        Thread.sleep(400)
        assertEquals("nothing more after idle", n, p.states.size)
    }

    @Test fun aStaleSessionIsIgnoredAndANewPlayReplacesTheOldOne(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        val first = opened(home).get() as PlayerActivity
        waitState(p, "playing") { it.getString("session") == a }
        p.send("remote.ctl", ctl(b, "pause"))
        p.send("remote.stop", """{"session":"$b"}""")
        p.send("remote.ctl", ctl(a, "seek", ""","toMs":700"""))
        waitFor("the seek after them") { first.player!!.currentPosition == 700L }
        assertTrue(first.player!!.playWhenReady)
        assertFalse(first.isFinishing)

        // The control comes in the same answer as the play, before the new screen is up: it is kept.
        p.send("remote.play", play(b, listOf(item(pub), item(pub, 0, 900))))
        p.send("remote.ctl", ctl(b, "next"))
        p.send("remote.ctl", ctl(b, "pause"))
        waitFor("the old one closing") { first.isFinishing }
        waitFor("the controls") { p.mailLeft() == 0 }
        val second = opened(controllers.last()).get() as PlayerActivity
        waitState(p, "the new one") { it.getString("session") == b && it.getString("state") == "paused" && it.tile(0).getInt("item") == 1 }
        assertFalse(second.isFinishing)
        assertEquals(b, RemoteLink.session!!.id)
        assertTrue("the replaced one isn't reported stopped", p.states.none { it.second.getString("session") == a && it.second.getString("state") == "idle" })
    }

    @Test fun aStopBeforeTheScreenIsUpClosesItAtOnce(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        p.send("remote.stop", """{"session":"$a"}""")
        waitState(p, "idle") { it.getString("state") == "idle" }
        val late = opened(home).get() as PlayerActivity
        assertTrue(late.isFinishing)
        assertNull(late.player)
    }

    /* ---------- 🧱 the wall ---------- */

    @Test fun theWallTakesTilesSoundAndControlsPerTile(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, (0 until 5).map { item(pub, it * 1000L, it * 1000L + 900, loop = it != 1) }, mode = "wall", tiles = 2, sound = 1))
        val wall = opened(home).get() as WallActivity
        assertEquals(2, wall.players.size)
        assertEquals(listOf(0f, 1f), wall.players.map { it.volume })
        assertEquals("a tile goes around", listOf(Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL), wall.players.map { it.repeatMode })
        waitState(p, "two tiles") { s -> s.getString("mode") == "wall" && s.getJSONArray("tiles").length() == 2 && s.tile(1).getInt("item") == 1 && s.tile(1).getInt("i") == 1 }

        // A seek with no tile is for the one with sound; everything else is for all of them.
        p.send("remote.ctl", ctl(a, "seek", ""","toMs":400"""))
        waitFor("the seek") { wall.players[1].currentPosition == 400L }
        assertEquals(0, wall.players[0].currentPosition)
        p.send("remote.ctl", ctl(a, "pause", ""","tile":0"""))
        waitFor("one paused") { !wall.players[0].playWhenReady }
        assertTrue(wall.players[1].playWhenReady)
        assertEquals("playing", lastState(p)!!.getString("state"))
        p.send("remote.ctl", ctl(a, "prev"))
        waitState(p, "around to the last of each") { s -> s.tile(0).getInt("item") == 4 && s.tile(1).getInt("item") == 3 }

        val before = WallActivity.tiles
        p.send("remote.ctl", ctl(a, "tiles", ""","n":4"""))
        waitFor("four tiles") { wall.players.size == 4 }
        waitState(p, "four tiles") { s -> s.getJSONArray("tiles").length() == 4 }
        assertEquals(4, wall.findViewById<android.widget.LinearLayout>(R.id.tiles).let { t -> (0 until t.childCount).sumOf { (t.getChildAt(it) as android.view.ViewGroup).childCount } })
        assertEquals("the TV's own Wall keeps its number", before, WallActivity.tiles)
        assertEquals("what played goes on", 4, lastState(p)!!.tile(0).getInt("item"))
        assertEquals(listOf(0f, 1f, 0f, 0f), wall.players.map { it.volume })
        // Every state of the wall was whole: 2 tiles, then 4, never some of them.
        assertTrue(p.states.all { it.second.getJSONArray("tiles").length() in setOf(2, 4) })
        press(wall, KeyEvent.KEYCODE_DPAD_DOWN)
        waitState(p, "the TV's remote took one away") { s -> s.getJSONArray("tiles").length() == 3 }
        p.send("remote.stop", """{"session":"$a"}""")
        waitFor("closing") { wall.isFinishing }
    }

    /* ---------- 📤 the state ---------- */

    @Test fun stateAtMostFiveASecondAndTheNewestWins(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub, 0, 90_000))))
        val player = (opened(home).get() as PlayerActivity).player!!
        val until = System.currentTimeMillis() + 2500
        var at = 0L
        while (System.currentTimeMillis() < until) { player.seekTo(++at); Thread.sleep(5); idle() }
        waitState(p, "the last seek") { it.tile(0).getLong("posMs") == at }
        val times = p.states.map { it.first }
        assertTrue("some came through: ${times.size}", times.size >= 5)
        times.windowed(6).forEach { w -> assertTrue("6 states in ${w.last() - w.first()} ms", w.last() - w.first() >= 1000) }
    }

    @Test fun thePhoneHearsEveryTwoSecondsWhileItLasts(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        opened(home)
        waitState(p, "playing") { true }
        p.send("remote.ctl", ctl(a, "pause"))
        waitState(p, "paused") { it.getString("state") == "paused" }
        Thread.sleep(600)
        // Paused too: 6 s of silence would mean the TV is gone.
        repeat(3) {
            val n = p.states.size
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RemoteLink.BEAT_MS))
            waitFor("the beat") { p.states.size > n }
        }
    }

    @Test fun theLastWordIsSentAgainWhenThePhoneWasBusy(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        opened(home)
        waitState(p, "playing") { true }
        Thread.sleep(600)
        p.stateBusy.set(2)
        p.send("remote.stop", """{"session":"$a"}""")
        waitState(p, "idle") { it.getString("state") == "idle" }
    }

    @Test fun anUnknownVideoIsMissingAndTheLibraryIsReadAgain(): Unit = M3Phone().use { p ->
        val home = home(p)
        val new = "n".repeat(21) + "A"
        p.publicLib = M3Phone.PUBLIC_LIB.replace("pubR1", "pubR2").replace(""""videos":[""", """"videos":[{"mid":"$new","name":"new.mp4","durationMs":5000,"clips":[]},""")
        p.send("remote.play", play(a, listOf(item(pub), item(new))))
        waitState(p, "missing") { it.getString("state") == "error" && it.getString("error") == "missing" }
        waitFor("the library again") { TvSession.library!!.rev == "pubR2" }
        val grid = home.get().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.videos)
        waitFor("Home shows it") { grid.adapter!!.itemCount == 2 }
        // It is there now: it plays after all.
        opened(home)
        waitState(p, "playing") { it.getString("session") == a && it.getString("state") == "playing" }
        // One that isn't stays missing, and its controls do nothing.
        p.send("remote.play", play(b, listOf(item("x".repeat(21) + "A"))))
        waitState(p, "missing") { it.getString("session") == b && it.getString("error") == "missing" }
        waitFor("letting go") { RemoteLink.session == null }
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)
    }

    @Test fun aLibraryThatHasntComeYetIsReadBeforeSayingMissing(): Unit = M3Phone().use { p ->
        val home = home(p)
        TvSession.library = null
        p.send("remote.play", play(a, listOf(item(pub))))
        opened(home)
        waitState(p, "playing") { true }
        assertTrue(p.states.none { it.second.getString("state") == "error" })
    }

    @Test fun aVideoThatCantPlayIsAnErrorAndTheNextOneTriesAgain(): Unit = M3Phone().use { p ->
        // What the stand-in sends as a video is no video.
        val home = home(p)
        p.stallMedia = false
        p.send("remote.play", play(a, listOf(item(pub, 0, 0), item(pub, 0, 0))))
        val osd = opened(home).get().findViewById<android.widget.TextView>(R.id.osd)
        waitStateInTime(p, "decode") { it.getString("state") == "error" && it.getString("error") == "decode" && it.tile(0).getInt("item") == 0 }
        p.first = { r -> if (r.path.startsWith("/v1/media/")) FakePhone.Response(404, "{}") else null }
        p.send("remote.ctl", ctl(a, "next"))
        waitStateInTime(p, "gone from the phone") { it.getString("error") == "missing" && it.tile(0).getInt("item") == 1 }
        assertTrue(osd.text.toString(), osd.text.startsWith("This video can't play here"))
        p.first = null
        p.stallMedia = true
        p.send("remote.ctl", ctl(a, "prev"))
        waitState(p, "playing again") { it.getString("state") == "playing" && it.tile(0).getInt("item") == 0 }
        assertEquals("the error is gone from the screen", "holiday.mp4", osd.text.toString())
    }

    /* ---------- 📬 when it listens ---------- */

    @Test fun itListensOnlyWhileAScreenIsInFront(): Unit = M3Phone().use { p ->
        val home = home(p)
        val label = home.get().findViewById<View>(R.id.remote_ready)
        assertEquals(View.VISIBLE, label.visibility)
        assertFalse(label.isFocusable)

        // A move inside VB TV isn't leaving: the same wait goes on.
        val asked = p.eventsAsked.get()
        home.pause()
        val wall = up(Robolectric.buildActivity(WallActivity::class.java))
        home.stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        Thread.sleep(200)
        assertEquals(asked, p.eventsAsked.get())
        assertTrue(RemoteLink.ready)

        // Something over it (paused, still started), then nothing in front: the wait is hung up.
        wall.pause()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertFalse(RemoteLink.ready)
        assertEquals(View.GONE, label.visibility)
        Thread.sleep(300)
        assertEquals("no new wait", asked, p.eventsAsked.get())
        // What comes meanwhile isn't done, and is still there when VB TV is back.
        p.send("remote.play", play(a, listOf(item(pub))))
        Thread.sleep(300)
        idle()
        assertNull(RemoteLink.session)
        wall.resume()
        waitFor("the wait again") { RemoteLink.session != null }
        assertEquals(a, RemoteLink.session!!.id)
    }

    @Test fun anAnswerThatComesAfterVbTvLeftIsntDone(): Unit = M3Phone().use { p ->
        val home = home(p)
        home.pause()
        // Past the grace but with the main thread's news not yet at the wait: the answer races the hanging up.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        home.stop()
        p.send("remote.play", play(a, listOf(item(pub))))
        Thread.sleep(400)
        idle()
        assertNull(RemoteLink.session)
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)
        assertEquals("the phone keeps it until it runs out", 1, p.mailLeft())
    }

    /**
     * "Use on a PC" went off while a backup window runs: the server is the store PC's alone, so this TV
     * is answered as if it weren't paired. Once it is on again the TV must find it by itself.
     */
    @Test fun aPhoneThatDidntKnowThisTvForAWhileIsFoundAgainInFront(): Unit = M3Phone().use { p ->
        RemoteLink.restMs = 200
        val home = home(p)
        val label = home.get().findViewById<View>(R.id.remote_ready)
        val hellos = java.util.concurrent.atomic.AtomicInteger()
        p.first = { r ->
            when {
                r.path == "/v1/hello" -> { hellos.incrementAndGet(); FakePhone.Response(200, UNPAIRED_HELLO) }
                r.path.startsWith("/v1/events") -> FakePhone.Response(401, NOT_PAIRED)
                else -> null
            }
        }
        // The wait's connection ends with the old server; this one is answered so the next one meets the new one.
        p.send("remote.stop", "{\"session\":\"$b\"}")
        waitFor("not ready") { !RemoteLink.ready && hellos.get() >= 2 }
        idle()
        assertEquals(View.GONE, label.visibility)
        assertTrue("what the phone offers a paired TV isn't forgotten", "private" in TvSession.features!!)
        // Asked at a slow, steady pace, and only hello: not the mailbox it was turned away from.
        val asked = p.fake.requests.count { it.path.startsWith("/v1/events") }
        val before = hellos.get()
        waitFor("hello again") { hellos.get() >= before + 2 }
        assertEquals(asked, p.fake.requests.count { it.path.startsWith("/v1/events") })

        p.first = null
        waitFor("ready again without leaving") { RemoteLink.ready }
        assertEquals(View.VISIBLE, label.visibility)
        p.send("remote.play", play(a, listOf(item(pub))))
        opened(home)
        waitState(p, "playing") { it.getString("session") == a && it.getString("state") == "playing" }
    }

    /** A hello that fails (too many asked, a server on its way down) doesn't end the wait for good either. */
    @Test fun aHelloThatFailsIsAskedAgain(): Unit = M3Phone().use { p ->
        RemoteLink.restMs = 200
        val no = java.util.concurrent.atomic.AtomicInteger()
        p.first = { r -> if (r.path == "/v1/hello") { no.incrementAndGet(); FakePhone.Response(401, NOT_PAIRED) } else null }
        TvSession.use(p.offerRemote().link())
        up(Robolectric.buildActivity(HomeActivity::class.java))
        // Home asks once, the wait asks too.
        waitFor("the noes") { no.get() >= 3 }
        assertFalse(RemoteLink.ready)
        p.first = null
        waitFor("ready") { RemoteLink.ready }
    }

    @Test fun aRestingWaitEndsWhenVbTvLeaves(): Unit = M3Phone().use { p ->
        RemoteLink.restMs = 200
        TvSession.use(p.link())
        val home = up(Robolectric.buildActivity(HomeActivity::class.java))
        waitFor("asking") { p.fake.requests.count { it.path == "/v1/hello" } >= 3 }
        home.pause()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        Thread.sleep(300)
        val asked = p.fake.requests.size
        Thread.sleep(800)
        assertEquals("nothing is asked while nothing is in front", asked, p.fake.requests.size)
    }

    @Test fun aPhoneWithoutTheRemoteIsNeverPolled(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val home = up(Robolectric.buildActivity(HomeActivity::class.java))
        waitFor("hello") { p.fake.requests.any { it.path == "/v1/hello" } && TvSession.features != null }
        Thread.sleep(300)
        idle()
        assertFalse(RemoteLink.ready)
        assertEquals(View.GONE, home.get().findViewById<View>(R.id.remote_ready).visibility)
        assertTrue(p.fake.requests.none { it.path.startsWith("/v1/events") })
        // Asked again only after a long rest.
        assertTrue(p.fake.requests.count { it.path == "/v1/hello" } <= 2)
        // VB Player was updated meanwhile: found at once when VB TV comes to the front.
        p.offerRemote()
        home.pause()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        home.resume()
        waitFor("the wait") { RemoteLink.ready }
    }

    @Test fun nothingIsDoneTwiceAndAPhoneStartedAgainIsFollowed(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub, 0, 60_000), item(pub, 0, 50_000), item(pub, 0, 40_000))))
        val player = (opened(home).get() as PlayerActivity).player!!
        p.send("remote.ctl", ctl(a, "next"))
        waitFor("next") { player.currentMediaItemIndex == 1 }
        waitFor("the wait") { p.eventsWaiting.get() == 1 && p.mailLeft() == 0 }
        val asked = p.fake.requests.filter { it.path.startsWith("/v1/events") }.map { it.path }
        assertEquals("/v1/events?run=&after=0", asked.first())
        assertEquals("/v1/events?run=${p.run}&after=42", asked.last())
        Thread.sleep(200)
        idle()
        assertEquals(1, player.currentMediaItemIndex)

        // The phone's server started again: its numbers start again too.
        p.restart("newRunNewRu")
        p.send("remote.ctl", ctl(a, "next"))
        waitFor("next in the new run") { player.currentMediaItemIndex == 2 }
    }

    /** One answer of the wait is all a command needs: no timer of ours and no second request sits between. */
    @Test fun aCommandReachesThePlayerWithinOneAnswer(): Unit = M3Phone().use { p ->
        val home = home(p)
        p.send("remote.play", play(a, listOf(item(pub))))
        val player = (opened(home).get() as PlayerActivity).player!!
        waitFor("the next wait") { p.eventsWaiting.get() == 1 && p.mailLeft() == 0 }
        val asked = p.eventsAsked.get()
        val clock = SystemClock.uptimeMillis()
        // The next wait is held up: the command can't be using it.
        p.first = { r -> if (r.path.startsWith("/v1/events")) { Thread.sleep(1500); null } else null }
        p.send("remote.ctl", ctl(a, "pause"))
        waitFor("the pause", ms = 1400) { !player.playWhenReady }
        assertEquals("the same answer", asked, p.eventsAsked.get())
        assertEquals("no time passed on the TV's clock", clock, SystemClock.uptimeMillis())
    }

    /* ---------- 🔒 the private area ---------- */

    private fun openPrivate(p: M3Phone): PrivateArea {
        p.openScope("real")
        val area = TvSession.openPrivate(context, TvSession.link!!, PhoneLink.Unlock.Open(System.currentTimeMillis() + 7_200_000, 60_000))
        TvSession.refreshPrivate()
        return area
    }

    @Test fun aPrivateClipPlaysOnlyWhileTheAreaIsOpenAndStopsWithIt(): Unit = M3Phone().use { p ->
        val home = home(p)
        // No scope: the TV knows no such video, and says what it says of any unknown one.
        p.send("remote.play", play(a, listOf(item(pub), item(priv))))
        waitState(p, "missing") { it.getString("error") == "missing" }
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)

        openPrivate(p)
        p.send("remote.play", play(b, listOf(item(priv), item(pub))))
        val c = opened(home)
        val screen = c.get() as PlayerActivity
        assertTrue(screen.intent.getBooleanExtra(HomeActivity.PRIVATE, false))
        assertTrue(RemoteLink.session!!.isPrivate)
        assertNotNull(TvSession.privateArea)
        waitState(p, "playing") { it.getString("session") == b && it.getString("state") == "playing" }
        assertTrue("never a name", p.fake.requests.filter { it.path == "/v1/remote/state" }.none { "trip" in it.text || "Dive" in it.text })

        p.endScope()
        waitFor("the wipe") { TvSession.privateArea == null }
        assertNull(screen.player)
        assertTrue(screen.isFinishing)
        waitState(p, "idle") { it.getString("session") == b && it.getString("state") == "idle" }
    }

    /** The phone says its library is busy: the area is open here, with no private library yet. */
    private fun openPrivateWithoutLibrary(p: M3Phone, busy: java.util.concurrent.atomic.AtomicBoolean) {
        // Made private on the phone since Home read the public library, which still has it here.
        p.publicLib = M3Phone.PUBLIC_LIB.replace("pubR1", "pubR2")
        TvSession.library = TvLibrary.parse(M3Phone.PUBLIC_LIB.replace("\"videos\":[", "\"videos\":[{\"mid\":\"$priv\",\"name\":\"old.mp4\",\"durationMs\":5000,\"clips\":[]},"))
        assertNotNull(TvSession.library!!.video(priv))
        // The watch gets no news, so only the remote's own reading is seen.
        p.first = { r ->
            when {
                r.path == "/v1/library?area=private" && busy.get() -> FakePhone.Response(503, "{\"error\":{\"code\":\"busy\",\"message\":\"Busy\"}}")
                r.path.startsWith("/v1/changes") -> { Thread.sleep(300); FakePhone.Response(503, "{\"error\":{\"code\":\"busy\",\"message\":\"Busy\"}}") }
                else -> null
            }
        }
        p.openScope("real")
        TvSession.openPrivate(context, TvSession.link!!, PhoneLink.Unlock.Open(System.currentTimeMillis() + 7_200_000, 60_000))
        assertNull(TvSession.privateArea!!.library)
    }

    @Test fun aVideoJustMadePrivatePlaysPrivateWhileThePrivateLibraryLoads(): Unit = M3Phone().use { p ->
        val home = home(p)
        openPrivateWithoutLibrary(p, java.util.concurrent.atomic.AtomicBoolean(false))
        p.send("remote.play", play(a, listOf(item(priv))))
        val screen = opened(home).get() as PlayerActivity
        assertTrue("a private screen", screen.intent.getBooleanExtra(HomeActivity.PRIVATE, false))
        assertTrue(RemoteLink.session!!.isPrivate)
        TvSession.lockPrivate(PrivateArea.IDLE)
        idle()
        assertNull("it goes with the area", screen.player)
        assertTrue(screen.isFinishing)
    }

    @Test fun aPrivateLibraryThatCantBeReadIsMissingNotPublic(): Unit = M3Phone().use { p ->
        home(p)
        openPrivateWithoutLibrary(p, java.util.concurrent.atomic.AtomicBoolean(true))
        p.send("remote.play", play(a, listOf(item(priv)), mode = "wall", tiles = 2))
        waitState(p, "missing") { it.getString("session") == a && it.getString("error") == "missing" }
        waitFor("letting go") { RemoteLink.session == null }
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)
    }

    @Test fun aPrivateWallThatOpensAfterTheAreaClosedNeverPlays(): Unit = M3Phone().use { p ->
        home(p)
        openPrivate(p)
        p.send("remote.play", play(a, listOf(item(priv)), mode = "wall", tiles = 2))
        waitFor("the session") { RemoteLink.session?.isPrivate == true }
        TvSession.lockPrivate(PrivateArea.IDLE)
        val wall = opened().get() as WallActivity
        assertTrue(wall.isFinishing)
        assertTrue(wall.players.isEmpty())
        waitState(p, "idle") { it.getString("state") == "idle" }
    }

    @Test fun aPrivateClipStopsWhenThePhoneCouldntStopItAnyMore(): Unit = M3Phone().use { p ->
        val home = home(p)
        openPrivate(p)
        p.send("remote.play", play(a, listOf(item(priv))))
        val c = opened(home)
        waitState(p, "playing") { true }
        // Covered by the TV's system panel: started, but not in front, so nothing listens to the phone.
        c.pause()
        idle()
        assertNotNull("not in a passing moment", RemoteLink.session)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertNull(RemoteLink.session)
        assertTrue(c.get().isFinishing)
        waitState(p, "idle") { it.getString("state") == "idle" }
    }

    @Test fun aControlFromThePhoneIsUseButTheWaitAndTheStateArent(): Unit = M3Phone().use { p ->
        val home = home(p)
        val area = openPrivate(p)
        p.send("remote.play", play(a, listOf(item(priv))))
        val player = (opened(home).get() as PlayerActivity).player!!
        waitState(p, "playing") { true }
        p.send("remote.ctl", ctl(a, "pause"))
        waitState(p, "paused") { it.getString("state") == "paused" }
        val used = area.lastUse
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        assertEquals("the beats aren't use", used, area.lastUse)
        p.send("remote.ctl", ctl(a, "seek", ""","toMs":900"""))
        waitFor("the seek") { player.currentPosition == 900L }
        assertTrue(area.lastUse > used)
        // Left alone, the area still closes at its own time.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(65))
        assertNull(TvSession.privateArea)
        waitState(p, "idle") { it.getString("state") == "idle" }
    }

    /* ---------- 📖 what is a command ---------- */

    @Test fun onlyWellFormedCommandsAreTaken() {
        fun parse(type: String, body: String) = RemoteCommand.parse(type, JSONObject(body))
        val ok = parse("remote.play", """{"session":"$a","mode":"wall","tiles":9,"sound":7,"items":[{"mid":"$pub"}],"startAt":5}""") as RemoteCommand.Play
        assertEquals(RemoteCommand.Play(a, true, 4, 0, listOf(RemoteItem(0, pub, -1, -1, false)), 0), ok)
        assertNull(parse("remote.play", play("short", listOf(item(pub)))))
        assertNull(parse("remote.play", play(a, emptyList())))
        assertNull(parse("remote.play", play(a, listOf(item("../etc")))))
        assertNull(parse("remote.play", play(a, listOf(item(pub, 5000, 1000)))))
        assertNull(parse("remote.play", play(a, listOf(item(pub)), mode = "cinema")))
        assertNull(parse("remote.play", play(a, List(RemoteCommand.MAX_ITEMS + 1) { item(pub) })))
        assertNull(parse("remote.ctl", ctl(a, "seek")))
        assertNull(parse("remote.ctl", ctl(a, "seek", ""","toMs":-4""")))
        assertNull(parse("remote.ctl", ctl(a, "tiles", ""","n":5""")))
        assertNull(parse("remote.ctl", ctl(a, "pause", ""","tile":-1""")))
        assertNull(parse("remote.other", ctl(a, "pause")))
        assertEquals(RemoteCommand.Stop(a), parse("remote.stop", """{"session":"$a"}"""))
        assertSame(null, parse("remote.stop", "{}"))
    }

    private companion object {
        /** What a server that is the store PC's alone tells this TV (docs/ROADMAP-5.md §1.6.3). */
        const val UNPAIRED_HELLO = """{"api":1,"phone":{"name":"VB-TEST","fp":""},"paired":false,"features":[]}"""
        const val NOT_PAIRED = """{"error":{"code":"not_paired","message":"Not paired"}}"""
    }
}
