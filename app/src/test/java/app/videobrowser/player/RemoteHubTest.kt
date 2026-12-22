package app.videobrowser.player

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.remote.RemoteHub
import app.videobrowser.player.remote.RemoteHub.Command
import app.videobrowser.player.remote.RemoteHub.Kind
import app.videobrowser.player.remote.RemoteHub.Mode
import app.videobrowser.player.remote.RemoteHub.Phase
import app.videobrowser.player.remote.RemoteHub.Why
import app.videobrowser.player.remote.RemoteItem
import app.videobrowser.player.remote.RemoteStateRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

/** 📺 The phone as the TV's remote (docs/ROADMAP-5.md §12): the hub and its state route, over real TLS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteHubTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = AtomicLong(1_000_000)
    private val events = DeskEvents(clock = { now.get() }).apply { waitMs = 50 }
    private val kinds = HashMap<String, Kind>()
    /** How often the library was asked. */
    private var asked = 0
    private var phoneReal = false
    private lateinit var rig: DeskRig
    private lateinit var hub: RemoteHub
    private var conn: DeskRig.Conn? = null
    private var after = 0L

    private val beach = VideoRef("content://media/1", "Beach.mp4", 100, 60_000)
    private val goal = VideoRef("content://media/2", "Goal.mp4", 200, 60_000)
    private val secret = VideoRef("file:///vault/3", "Secret trip.mp4", 300, 60_000)

    @After fun tearDown() { conn?.close(); if (::rig.isInitialized) rig.stop() }

    private fun start() {
        kinds[secret.key] = Kind.PRIVATE
        val library = object : RemoteHub.Library {
            override fun kinds(refs: List<VideoRef>): List<Kind> { asked++; return refs.map { this@RemoteHubTest.kinds[it.key] ?: Kind.PUBLIC } }
            override fun changes() = this@RemoteHubTest.kinds.hashCode().toLong()
        }
        lateinit var h: RemoteHub
        rig = DeskRig(tmp.root, listOf(events, RemoteStateRoute({ now.get() }) { h }))
        h = RemoteHub(events, { rig.pairing.devices() }, library, { phoneReal }, { now.get() })
        hub = h
        events.attach(rig.scopes)
        conn = rig.conn(rig.tv)
    }

    private val tv: DeskPairing.Device get() = rig.device(rig.tv)

    /** The TV's poll: what came since the last one. */
    private fun poll(c: DeskRig.Conn = conn!!): List<JSONObject> {
        val r = c.request("GET", "/v1/events?run=${events.run}&after=$after").json
        after = r.getLong("next")
        val a = r.getJSONArray("events")
        return List(a.length()) { a.getJSONObject(it) }
    }

    private fun open(kind: PinKind, d: DeskPairing.Device = tv) {
        val p = rig.scopes.begin(d.fp, d.id, kind)!!
        assertTrue(rig.scopes.confirm(p.token))
    }

    private fun play(items: List<RemoteItem>, mode: Mode = Mode.PLAYER, tiles: Int = 1, at: Long = 0) = hub.play(tv, items, mode, tiles, at)
    private fun started(items: List<RemoteItem>, mode: Mode = Mode.PLAYER, tiles: Int = 1, at: Long = 0): String =
        (play(items, mode, tiles, at) as RemoteHub.Result.Started).session
    private fun refusal(items: List<RemoteItem>) = (play(items) as RemoteHub.Result.Refused).message

    private fun tile(ref: VideoRef, item: Int, pos: Long, dur: Long, i: Int = 0, d: DeskPairing.Device = tv) =
        JSONObject().put("i", i).put("mid", DeskMath.mid(d.midKey, ref.key)).put("item", item).put("posMs", pos).put("durMs", dur)

    private fun body(session: String, state: String, vararg tiles: JSONObject, error: String = "") =
        JSONObject().put("v", 1).put("session", session).put("state", state).put("mode", "player").put("tiles", JSONArray(tiles.toList())).put("error", error)

    private fun post(o: JSONObject, c: DeskRig.Conn = conn!!) =
        c.request("POST", "/v1/remote/state", mapOf("Content-Type" to "application/json"), o.toString().toByteArray())

    @Test fun onlyTvsWithVbTvOpenAreListed() {
        start()
        rig.conn().request("GET", "/v1/events") // a PC, online
        assertTrue("paired, but VB TV isn't open", hub.tvs().isEmpty())
        assertEquals(RemoteHub.NOT_OPEN, refusal(listOf(RemoteItem.of(beach))))
        poll()
        assertEquals(listOf(tv.id), hub.tvs().map { it.id })
        now.addAndGet(DeskEvents.ONLINE_MS)
        assertTrue("closed for 30 s", hub.tvs().isEmpty())
    }

    @Test fun aWallGoesOutExactlyAsWrittenDown() {
        start(); poll()
        val clip = ClipRef(goal, Clip("c", 1_000, 5_000, name = "Corner kick"))
        val id = started(listOf(RemoteItem.of(clip), RemoteItem.of(beach)), Mode.WALL, 2)
        assertEquals(12, id.length)
        val e = poll().single()
        assertEquals("remote.play", e.getString("type"))
        val g = DeskMath.mid(tv.midKey, goal.key); val b = DeskMath.mid(tv.midKey, beach.key)
        assertEquals("""{"session":"$id","mode":"wall","tiles":2,"sound":0,"items":[{"mid":"$g","start":1000,"end":5000,"loop":true},""" +
            """{"mid":"$b","start":0,"end":0,"loop":true}],"startAt":0}""", e.getJSONObject("body").toString())
        assertFalse("names never go in events", e.toString().contains("Corner") || e.toString().contains("Goal") || e.toString().contains("Beach"))
    }

    @Test fun controlsGoOutExactlyAsWrittenDownAndOnlyToItsOwnTv() {
        start(); poll()
        val pc = rig.conn().also { it.request("GET", "/v1/events") }
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(goal)), at = 30_000)
        assertEquals(listOf("""{"session":"$id","do":"seek","toMs":30000,"tile":0}"""), poll().drop(1).map { it.getJSONObject("body").toString() })
        listOf(Command.Pause, Command.Next, Command.Prev, Command.Seek(5_000, 1), Command.Tiles(9)).forEach { assertTrue(hub.control(id, it)) }
        assertEquals(listOf(
            """{"session":"$id","do":"pause"}""", """{"session":"$id","do":"next"}""", """{"session":"$id","do":"prev"}""",
            """{"session":"$id","do":"seek","toMs":5000,"tile":1}""", """{"session":"$id","do":"tiles","n":4}""",
        ), poll().map { assertEquals("remote.ctl", it.getString("type")); it.getJSONObject("body").toString() })
        assertTrue(hub.control(id, Command.Stop))
        poll().single().let { assertEquals("remote.stop", it.getString("type")); assertEquals("""{"session":"$id"}""", it.getJSONObject("body").toString()) }
        assertEquals(Phase.ENDED, hub.view(id)!!.phase)
        assertFalse(hub.control(id, Command.Play))
        assertEquals("nothing for the PC", 0, pc.request("GET", "/v1/events").json.getJSONArray("events").length())
    }

    @Test fun oneClipRepeatsAListGoesOnAndAWholeVideoEnds() {
        start(); poll()
        val clip = RemoteItem.of(ClipRef(goal, Clip("c", 1_000, 5_000)))
        fun loops() = poll().first().getJSONObject("body").getJSONArray("items").let { a -> List(a.length()) { a.getJSONObject(it).getBoolean("loop") } }
        started(listOf(clip)); assertEquals(listOf(true), loops())
        started(listOf(RemoteItem.of(beach))); assertEquals(listOf(false), loops())
        started(listOf(clip, clip)); assertEquals(listOf(false, false), loops())
    }

    @Test fun aNewPlayReplacesTheOldAndOldCommandsAreTakenBack() {
        start(); poll()
        val a = started(listOf(RemoteItem.of(beach)))
        hub.control(a, Command.Next)
        val b = started(listOf(RemoteItem.of(goal)))
        assertNotEquals(a, b)
        assertEquals(listOf(b), hub.live().map { it.id })
        assertEquals(listOf(b), poll().map { it.getJSONObject("body").getString("session") })
    }

    @Test fun aCommandThatSatThirtySecondsIsNeverPlayedLate() {
        start(); poll()
        started(listOf(RemoteItem.of(beach)))
        now.addAndGet(30_000)
        assertTrue(poll().isEmpty())
    }

    @Test fun aPcsLinkOrADeletedVideoIsLeftOut() {
        start(); poll()
        kinds[goal.key] = Kind.NONE
        assertEquals(RemoteHub.NOT_HERE, refusal(listOf(RemoteItem.of(goal))))
        started(listOf(RemoteItem.of(goal), RemoteItem.of(beach)))
        assertEquals(1, poll().single().getJSONObject("body").getJSONArray("items").length())
    }

    @Test fun theWallHasNoMoreTilesThanVideosThatCanPlay() {
        start(); poll()
        val link = beach.copy(uri = "http://pc/a.mp4", name = "PC a.mp4"); val other = beach.copy(uri = "http://pc/b.mp4", name = "PC b.mp4")
        kinds[link.key] = Kind.NONE; kinds[other.key] = Kind.NONE
        val r = play(listOf(beach, link, goal, other).map { RemoteItem.of(it) }, Mode.WALL, 4) as RemoteHub.Result.Started
        val e = poll().single().getJSONObject("body")
        assertEquals(2, e.getInt("tiles")); assertEquals(2, e.getJSONArray("items").length())
        assertEquals(2, hub.view(r.session)!!.tileCount)
        assertEquals("Playing 2 of 4 on the TV. The phone can't send the others.", r.note)
        assertEquals("Playing 1 of 2 on the TV. The phone can't send the other one.", (play(listOf(beach, link).map { RemoteItem.of(it) }) as RemoteHub.Result.Started).note)
        assertEquals("", (play(listOf(RemoteItem.of(beach))) as RemoteHub.Result.Started).note)
    }

    @Test fun theStartPositionIsOnlyForTheVideoItWasMeantFor() {
        start(); poll()
        kinds[goal.key] = Kind.NONE
        started(listOf(RemoteItem.of(goal), RemoteItem.of(beach)), at = 30_000)
        assertEquals(listOf("remote.play"), poll().map { it.getString("type") })
        started(listOf(RemoteItem.of(beach), RemoteItem.of(goal)), at = 30_000)
        assertEquals(listOf("remote.play", "remote.ctl"), poll().map { it.getString("type") })
    }

    @Test fun pastTwoHundredItSaysSo() {
        start(); poll()
        val many = List(203) { RemoteItem.of(beach) }
        val r = play(many) as RemoteHub.Result.Started
        assertEquals(200, poll().single().getJSONObject("body").getJSONArray("items").length())
        assertEquals("Only the first 200 play on the TV.", r.note)
        kinds[goal.key] = Kind.NONE
        assertEquals("Playing 200 of 204 on the TV, the most it takes. The phone can't send some of the others.",
            (play(many + RemoteItem.of(goal)) as RemoteHub.Result.Started).note)
        assertEquals(200, hub.playable(many + RemoteItem.of(goal)))
    }

    @Test fun namingAWallDoesntAskTheLibraryEachTime() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(goal)), Mode.WALL, 2)
        val before = asked
        repeat(20) { assertEquals("Beach.mp4", hub.label(id, 0, false)); assertEquals("Goal.mp4", hub.label(id, 1, false)) }
        assertEquals("what play found out is kept", before, asked)
        kinds[goal.key] = Kind.PRIVATE
        repeat(20) { assertEquals("Beach.mp4", hub.label(id, 0, false)); assertEquals("Clip 2 of 2", hub.label(id, 1, false)) }
        assertEquals("asked once for all, when the library changed", before + 1, asked)
    }

    /* ---------- 🔒 private ---------- */

    @Test fun aPrivateVideoOnlyFromTheRealAreaToARealTvAndEveryNoSoundsTheSame() {
        start(); poll()
        val items = listOf(RemoteItem.of(beach), RemoteItem.of(secret))
        phoneReal = true
        val said = ArrayList<String>()
        said += refusal(items) // NONE
        val p = rig.scopes.begin(tv.fp, tv.id, PinKind.REAL)!!
        said += refusal(items) // PENDING
        rig.scopes.deny(p.token)
        open(PinKind.DECOY)
        said += refusal(items)
        open(PinKind.REAL)
        phoneReal = false
        said += refusal(items) // the phone isn't in the REAL area
        assertEquals(List(4) { RemoteHub.PRIVATE_CLOSED }, said)
        assertTrue("nothing of it went out", poll().isEmpty())
        assertTrue(hub.live().isEmpty())
        phoneReal = true
        val id = started(items)
        val e = poll().single()
        assertEquals("remote.play", e.getString("type"))
        assertFalse(e.toString().contains("Secret"))
        assertTrue(hub.view(id)!!.private)
        // Public ones need no scope at all.
        rig.scopes.end(tv.fp, EndReason.IDLE); phoneReal = false
        started(listOf(RemoteItem.of(beach)))
        assertEquals("remote.play", poll().single().getString("type"))
    }

    @Test fun aPrivateSessionsEventsGoWithTheScopeAndNothingFollows() {
        start(); poll(); open(PinKind.REAL); phoneReal = true
        val id = started(listOf(RemoteItem.of(secret)))
        rig.scopes.end(tv.fp, EndReason.IDLE)
        assertTrue(poll().isEmpty())
        assertEquals(Phase.ENDED, hub.view(id)!!.phase)
        assertEquals(Why.TV_STOPPED, hub.view(id)!!.why)
        // A new REAL scope is another one: the old session stays over.
        open(PinKind.REAL)
        assertFalse(hub.control(id, Command.Play))
        assertTrue(poll().isEmpty())
    }

    @Test fun everyPhoneLockStopsAPrivateSessionAndLeavesAPublicOne() {
        start(); poll()
        for (cause in LockCause.entries) {
            open(PinKind.REAL); phoneReal = true
            val id = started(listOf(RemoteItem.of(secret)))
            poll()
            hub.phoneLocked()
            val e = poll().single()
            assertEquals("$cause", "remote.stop", e.getString("type"))
            assertEquals(id, e.getJSONObject("body").getString("session"))
            assertEquals(Why.LOCKED, hub.view(id)!!.why)
            assertEquals("its name is gone from memory", "Clip 1 of 1", hub.label(id, 0, privateScreen = true))
        }
        val public = started(listOf(RemoteItem.of(beach)))
        hub.phoneLocked()
        assertTrue(hub.view(public)!!.live)
    }

    @Test fun aLockThatEndsTheTvsScopeTooStillClosesTheRemote() {
        start(); poll(); open(PinKind.REAL); phoneReal = true
        val id = started(listOf(RemoteItem.of(secret)))
        // The service's hook ran first (docs/DESK.md §8.7): the scope is gone, and so are its events.
        DeskScopes.phoneLockHook(rig.scopes) { true }(LockCause.MANUAL)
        hub.phoneLocked()
        assertEquals(Why.LOCKED, hub.view(id)!!.why)
        assertTrue(poll().isEmpty())
    }

    @Test fun theLockTimerRunningOutUnseenStopsIt() {
        start(); poll(); open(PinKind.REAL); phoneReal = true
        val id = started(listOf(RemoteItem.of(secret))); poll()
        hub.tick(); assertTrue(hub.view(id)!!.live)
        phoneReal = false
        hub.tick()
        assertEquals(Why.LOCKED, hub.view(id)!!.why)
        assertEquals("remote.stop", poll().single().getString("type"))
    }

    @Test fun aVideoMadePrivateWhileItPlaysStops() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(goal))); poll()
        kinds[goal.key] = Kind.PRIVATE
        assertEquals("not named for a moment longer", "Clip 2 of 2", hub.label(id, 1, privateScreen = false))
        hub.tick()
        assertFalse(hub.view(id)!!.live)
        assertEquals("remote.stop", poll().single().getString("type"))
    }

    @Test fun privateNamesOnlyOnAPrivateScreenInTheRealArea() {
        start(); poll(); open(PinKind.REAL); phoneReal = true
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(secret)))
        assertEquals("Secret trip.mp4", hub.label(id, 1, privateScreen = true))
        assertEquals("Clip 2 of 2", hub.label(id, 1, privateScreen = false))
        assertEquals("Beach.mp4", hub.label(id, 0, privateScreen = false))
        phoneReal = false
        assertEquals("Clip 2 of 2", hub.label(id, 1, privateScreen = true))
    }

    /* ---------- 📡 the TV's state ---------- */

    @Test fun theStateMovesTheSeekBarAndStepsCountFromThere() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(goal))); poll()
        assertEquals(Phase.STARTING, hub.view(id)!!.phase)
        assertEquals(204, post(body(id, "playing", tile(goal, 1, 20_000, 60_000))).code)
        now.addAndGet(1_000)
        hub.view(id)!!.let { v ->
            assertEquals(Phase.PLAYING, v.phase); assertEquals(1, v.main!!.item)
            assertEquals(21_000L, v.main!!.posMs); assertEquals(60_000L, v.main!!.durMs)
        }
        // Two quick taps add up, though a state from before them comes in between.
        hub.control(id, Command.Step(10_000))
        post(body(id, "playing", tile(goal, 1, 21_100, 60_000)))
        hub.control(id, Command.Step(10_000))
        assertEquals("the last seek only", 41_000L, poll().single().getJSONObject("body").getLong("toMs"))
        hub.control(id, Command.Step(60_000))
        assertEquals("never past the end", 60_000L, poll().single().getJSONObject("body").getLong("toMs"))
        now.addAndGet(RemoteHub.HOLD_MS)
        post(body(id, "paused", tile(goal, 1, 100, 60_000)))
        now.addAndGet(2_000)
        assertEquals("paused: it stands still, where the TV says", 100L, hub.view(id)!!.main!!.posMs)
        assertEquals(Phase.PAUSED, hub.view(id)!!.phase)
        post(body(id, "idle"))
        assertEquals(Why.TV_STOPPED, hub.view(id)!!.why)
    }

    @Test fun stateFromAnotherDeviceChangesNothingAndLearnsNothing() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        val pc = rig.conn()
        val theirs = post(body(id, "idle"), pc)
        val nobodys = post(body("AAAAAAAAAAAA", "idle"), pc)
        val mine = post(body(id, "playing", tile(beach, 0, 5, 10)))
        assertEquals(204, theirs.code)
        assertEquals(theirs.bytes, nobodys.bytes)
        assertEquals(theirs.bytes, mine.bytes)
        assertEquals(Phase.PLAYING, hub.view(id)!!.phase)
    }

    @Test fun midsAreLookedUpOnlyInTheSessionsOwnList() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        // A video the phone has, by its right mid for this TV, but not in this session.
        post(body(id, "playing", tile(goal, 0, 5_000, 60_000)))
        assertTrue(hub.view(id)!!.tiles.isEmpty())
        // The right mid with a wrong place in the list: the list decides.
        post(body(id, "playing", tile(beach, 7, 5_000, 60_000)))
        assertEquals(0, hub.view(id)!!.main!!.item)
    }

    @Test fun fiveStatesASecondAndNoMore() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        repeat(5) { assertEquals(204, post(body(id, "playing", tile(beach, 0, it.toLong(), 100))).code) }
        val r = post(body(id, "idle"))
        assertEquals(429, r.code)
        assertEquals("1", r.headers["retry-after"])
        assertTrue(hub.view(id)!!.live)
        assertEquals("another device has its own five", 204, post(body(id, "idle"), rig.conn()).code)
        now.addAndGet(1_000)
        assertEquals(204, post(body(id, "idle")).code)
        assertFalse(hub.view(id)!!.live)
    }

    @Test fun malformedStatesAre400AndTooBigIs413() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        fun code(o: JSONObject): Int { now.addAndGet(1_000); return post(o).code }
        assertEquals(400, code(body(id, "dancing")))
        assertEquals(400, code(body(id, "playing").put("v", 2)))
        assertEquals(400, code(body(id, "playing").put("tiles", "x")))
        assertEquals(400, code(body(id, "playing", tile(beach, 0, 1, 1, i = 4))))
        assertEquals(400, code(body(id, "playing").apply { remove("session") }))
        now.addAndGet(1_000)
        assertEquals(400, conn!!.request("POST", "/v1/remote/state", mapOf("Content-Type" to "text/plain"), body(id, "idle").toString().toByteArray()).code)
        assertTrue(hub.view(id)!!.live)
        assertEquals(413, conn!!.request("POST", "/v1/remote/state", mapOf("Content-Type" to "application/json"), ByteArray(4097)).code)
    }

    @Test fun anErrorIsShownAndTheNextStateClearsIt() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        post(body(id, "error", tile(beach, 0, 0, 0), error = "missing"))
        assertEquals(Phase.ERROR, hub.view(id)!!.phase); assertEquals("missing", hub.view(id)!!.error)
        post(body(id, "playing", tile(beach, 0, 0, 60_000)))
        assertEquals(Phase.PLAYING, hub.view(id)!!.phase); assertEquals("", hub.view(id)!!.error)
    }

    @Test fun theWallsTilesFollowTheTvsOwnRemoteToo() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach), RemoteItem.of(goal)), Mode.WALL, 2)
        val three = body(id, "playing", tile(beach, 0, 1, 100), tile(goal, 1, 1, 100, i = 1), tile(beach, 0, 1, 100, i = 2))
        post(three)
        assertEquals(3, hub.view(id)!!.tileCount)
        assertEquals(listOf(0, 1, 0), hub.view(id)!!.tiles.map { it.item })
        // Just asked for one from the phone: a state from before it doesn't take that back.
        hub.control(id, Command.Tiles(1))
        post(three)
        assertEquals(1, hub.view(id)!!.tileCount)
        now.addAndGet(RemoteHub.HOLD_MS)
        post(three)
        assertEquals(3, hub.view(id)!!.tileCount)
    }

    /** Each stop that came, by session; nothing but stops may have come. */
    private fun stops() = poll().map { assertEquals("remote.stop", it.getString("type")); it.getJSONObject("body").getString("session") }

    @Test fun aPrivateStopTheTvNeverGotGoesAgainWhenItStillPlays() {
        start(); poll(); open(PinKind.REAL); phoneReal = true
        val id = started(listOf(RemoteItem.of(secret))); poll()
        post(body(id, "playing", tile(secret, 0, 0, 60_000)))
        phoneReal = false
        hub.phoneLocked() // AUTO: the TV's scope stays REAL
        now.addAndGet(30_000) // the TV's poll was down: the stop expired
        assertEquals(0, events.queued(tv.id))
        repeat(3) { assertEquals(204, post(body(id, "playing", tile(secret, 0, 1_000, 60_000))).code) }
        assertEquals("one, however often it says so", listOf(id), stops())
        assertEquals("it never comes back to life", Why.LOCKED, hub.view(id)!!.why)
        assertTrue(hub.live().isEmpty()); assertTrue(hub.view(id)!!.tiles.isEmpty())
        // Once it stopped, nothing more; and another device can't have one sent.
        now.addAndGet(1_000)
        post(body(id, "idle"))
        post(body(id, "playing"), rig.conn())
        assertTrue(stops().isEmpty())
    }

    @Test fun aStopIsMadeGoodAfterStopAndAfterTheTvWasLetGo() {
        start(); poll()
        val a = started(listOf(RemoteItem.of(beach))); poll()
        hub.control(a, Command.Stop); now.addAndGet(30_000)
        post(body(a, "paused", tile(beach, 0, 0, 60_000)))
        assertEquals(listOf(a), stops())
        val b = started(listOf(RemoteItem.of(beach))); poll()
        now.addAndGet(RemoteHub.START_MS); hub.tick()
        assertEquals(Why.NO_ANSWER, hub.view(b)!!.why)
        now.addAndGet(30_000)
        post(body(b, "error", error = "decode"))
        assertEquals(listOf(b), stops())
    }

    @Test fun aSilentTvIsSaidSoThenLetGo() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        post(body(id, "playing", tile(beach, 0, 0, 60_000)))
        now.addAndGet(5_999); assertFalse(hub.view(id)!!.quiet)
        now.addAndGet(1); assertTrue(hub.view(id)!!.quiet)
        now.addAndGet(20_000); hub.tick()
        assertTrue(hub.view(id)!!.live)
        assertEquals("the bar doesn't run on without the TV", 6_000L, hub.view(id)!!.main!!.posMs)
        now.addAndGet(RemoteHub.GIVE_UP_MS); hub.tick()
        assertEquals(Why.NO_ANSWER, hub.view(id)!!.why)
        // One that never answered goes once its command can't be picked up any more.
        poll()
        val b = started(listOf(RemoteItem.of(beach)))
        now.addAndGet(RemoteHub.START_MS); hub.tick()
        assertEquals(Why.NO_ANSWER, hub.view(b)!!.why)
    }

    @Test fun aForgottenTvsSessionGoes() {
        start(); poll()
        val id = started(listOf(RemoteItem.of(beach)))
        assertEquals(setOf(tv.id), hub.deviceIds())
        hub.forgotten(tv.id)
        assertNull(hub.view(id))
    }

    @Test fun theRouteIsAFeatureOfItsOwnAndNotForTheStoreWindow() {
        val r = RemoteStateRoute { null }
        assertEquals("remote", r.feature)
        assertEquals(4096L, r.bodyCap)
        assertFalse(r.storeOnly)
        assertTrue(r.matches("POST", "/v1/remote/state"))
        assertFalse(r.matches("GET", "/v1/remote/state"))
        assertTrue(r.deviceIds().isEmpty())
    }
}
