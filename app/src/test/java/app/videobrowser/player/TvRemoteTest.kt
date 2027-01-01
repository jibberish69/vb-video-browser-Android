package app.videobrowser.player

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.remote.PhoneRemoteLibrary
import app.videobrowser.player.remote.RemoteHub
import app.videobrowser.player.remote.RemoteHub.Kind
import app.videobrowser.player.remote.RemoteItem
import app.videobrowser.player.remote.RemoteLockStop
import app.videobrowser.player.remote.RemoteNotification
import app.videobrowser.player.remote.RemoteStateRoute
import app.videobrowser.player.ui.StatsActivity
import app.videobrowser.player.ui.TvRemoteActivity
import app.videobrowser.player.util.findNamed
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

/** 📺 The remote on the phone's side: its screen, its notification, and the phone's own lock (docs/ROADMAP-5.md §12.4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvRemoteTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<*>>()
    private val clock = { android.os.SystemClock.elapsedRealtime() }
    private val events = DeskEvents().apply { waitMs = 20 }
    private lateinit var rig: DeskRig
    private lateinit var hub: RemoteHub
    private lateinit var watch: RemoteLockStop
    private lateinit var conn: DeskRig.Conn
    private var after = 0L
    /** The route's own clock: never five in a second here (RemoteHubTest has that). */
    private val rate = java.util.concurrent.atomic.AtomicLong()

    private val beach = VideoRef("content://media/1", "Beach.mp4", 100, 60_000)
    private val secret = VideoRef("content://media/2", "Secret trip.mp4", 200, 60_000)

    @Before fun setUp() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putLong("seenVersion", Long.MAX_VALUE).commit()
        Store.resetForTest()
        Store.init(app)
        Privacy.resetForTest()
        Privacy.lockHooks.clear()
        Privacy.setPin("2468")
        Store.setPrivate(listOf(secret), true)
        RemoteNotification.resetForTest()
        shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
            packageName = app.packageName; name = TvRemoteActivity::class.java.name; theme = app.applicationInfo.theme; applicationInfo = app.applicationInfo
        })
        rig = DeskRig(tmp.root, listOf(events, RemoteStateRoute({ rate.addAndGet(1_000) }) { hub }))
        hub = RemoteHub(events, { rig.pairing.devices() }, PhoneRemoteLibrary(app), { Privacy.unlocked && !Privacy.decoy }, clock)
        RemoteHub.installForTest(hub)
        watch = RemoteLockStop.follow(app, hub)
        events.attach(rig.scopes)
        conn = rig.conn(rig.tv)
        poll()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        watch.stop()
        RemoteHub.installForTest(null)
        conn.close(); rig.stop()
        Privacy.lockHooks.clear()
        Privacy.resetForTest()
        Store.resetForTest()
    }

    private val tv: DeskPairing.Device get() = rig.device(rig.tv)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun poll(): List<String> {
        val r = conn.request("GET", "/v1/events?run=${events.run}&after=$after").json
        after = r.getLong("next")
        val a = r.getJSONArray("events")
        return List(a.length()) { a.getJSONObject(it).getString("type") }
    }

    private fun openTv() { assertTrue(rig.scopes.confirm(rig.scopes.begin(tv.fp, tv.id, PinKind.REAL)!!.token)) }

    private fun play(vararg refs: VideoRef, mode: RemoteHub.Mode = RemoteHub.Mode.PLAYER): String =
        (hub.play(tv, refs.map { RemoteItem.of(it) }, mode, refs.size) as RemoteHub.Result.Started).session.also { idle() }

    private fun state(session: String, ref: VideoRef, item: Int, pos: Long = 5_000, state: String = "playing") {
        val t = JSONObject().put("i", 0).put("mid", DeskMath.mid(tv.midKey, ref.key)).put("item", item).put("posMs", pos).put("durMs", 60_000)
        val o = JSONObject().put("v", 1).put("session", session).put("state", state).put("mode", "player").put("tiles", JSONArray().put(t)).put("error", "")
        assertEquals(204, conn.request("POST", "/v1/remote/state", mapOf("Content-Type" to "application/json"), o.toString().toByteArray()).code)
        idle()
    }

    private fun screen(session: String, private: Boolean): TvRemoteActivity {
        val c = Robolectric.buildActivity(TvRemoteActivity::class.java, TvRemoteActivity.intent(app, session, private))
        controllers += c
        return c.setup().get()
    }
    private fun Activity.said(name: String) = (window.decorView.findNamed(name) as TextView).text.toString()
    private fun Activity.secure() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    private fun note(): Notification? = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.lastOrNull()
    private fun Notification.line() = "${extras.getCharSequence(Notification.EXTRA_TITLE)} / ${extras.getCharSequence(Notification.EXTRA_TEXT)}"
    private fun press(n: Notification, label: String) {
        val a = n.actions.first { it.title == label }
        RemoteNotification.Receiver().onReceive(app, shadowOf(a.actionIntent).savedIntent)
        idle()
    }

    @Test fun thePhonesLibraryRulesDecideWhatATvMayHave() {
        val link = VideoRef("http://192.168.1.5/x.mp4", "PC film.mp4", 5)
        val hidden = VideoRef("content://media/9", "Hidden folder.mp4", 6, folder = "Work")
        Prefs.hiddenFolders = setOf("Work")
        assertEquals(listOf(Kind.PUBLIC, Kind.PRIVATE, Kind.NONE, Kind.NONE), PhoneRemoteLibrary(app).kinds(listOf(beach, secret, link, hidden)))
    }

    @Test fun theLibrarySaysWhenWhatATvMayHaveChanged() {
        val id = play(beach); state(id, beach, 0)
        assertEquals("Beach.mp4", hub.label(id, 0, privateScreen = false))
        Prefs.hiddenFolders = setOf("Work")
        assertEquals("Beach.mp4", hub.label(id, 0, privateScreen = false))
        Store.setPrivate(listOf(beach), true)
        assertEquals("at once, before any tick", "Clip 1 of 1", hub.label(id, 0, privateScreen = false))
        Store.setPrivate(listOf(beach), false)
        assertEquals("Beach.mp4", hub.label(id, 0, privateScreen = false))
        val filed = beach.copy(name = "Filed.mp4", folder = "Family")
        val f = play(filed)
        assertEquals("Filed.mp4", hub.label(f, 0, privateScreen = false))
        Prefs.hiddenFolders = setOf("Family")
        assertEquals("Clip 1 of 1", hub.label(f, 0, privateScreen = false))
    }

    @Test fun playOnTvSaysWhatWasLeftOut() {
        val from = Robolectric.buildActivity(StatsActivity::class.java).also { controllers += it }.setup().get()
        val link = VideoRef("http://192.168.1.5/x.mp4", "PC film.mp4", 5)
        TvRemoteActivity.playOnTv(from, listOf(beach, link, link).map { RemoteItem.of(it) }, private = false)!!
        fun tap(i: Int) {
            val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            d.listView.performItemClick(d.listView.adapter.getView(i, null, d.listView), i, i.toLong())
            idle()
        }
        tap(0)
        assertEquals("1 of 3 on VB TV 1A2B", ShadowDialog.getLatestDialog().findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        tap(1)
        assertEquals("Playing 1 of 3 on the TV. The phone can't send the others.", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertEquals(1, hub.live().single().tileCount)
    }

    @Test fun thePublicRemoteShowsAndControls() {
        val id = play(beach, beach, mode = RemoteHub.Mode.WALL); poll()
        val a = screen(id, private = false)
        assertEquals("📺 VB TV 1A2B", a.said("remote:tv"))
        assertEquals("Starting on the TV…", a.said("remote:status"))
        assertFalse(a.secure())
        state(id, beach, 0)
        assertEquals("Beach.mp4", a.said("remote:title"))
        assertEquals("0:05 / 1:00", a.said("remote:time"))
        assertEquals("", a.said("remote:status"))
        for (n in listOf("remote:play", "remote:forward", "remote:next", "remote:prev", "remote:back", "remote:tiles3")) assertTrue(a.window.decorView.findNamed(n)!!.performClick())
        assertEquals(6, poll().size + 1) // forward and back were one seek in the end
        assertEquals("Play", a.window.decorView.findNamed("remote:play")!!.contentDescription)
        assertTrue(a.window.decorView.findNamed("remote:stop")!!.performClick())
        assertEquals(listOf("remote.stop"), poll())
        assertTrue(a.isFinishing)
        idle()
        assertEquals("no session, no notification", null, note())
    }

    @Test fun thePublicNotificationNamesItAndItsButtonsWork() {
        val id = play(beach); poll()
        state(id, beach, 0)
        val n = note()!!
        assertEquals("Playing on VB TV 1A2B / Beach.mp4", n.line())
        assertEquals(listOf("Back 10 seconds", "Pause", "Forward 10 seconds", "Stop"), n.actions.map { it.title.toString() })
        assertFalse(n.actions.any { it.isAuthenticationRequired })
        assertEquals("the same buttons on the lock screen, no name", 4, n.publicVersion.actions.size)
        assertEquals("Playing on VB TV 1A2B / null", n.publicVersion.line())
        press(n, "Pause")
        assertEquals(listOf("remote.ctl"), poll())
        assertEquals("Play", note()!!.actions[1].title)
        press(n, "Stop")
        assertEquals(listOf("remote.stop"), poll())
        assertEquals(null, note())
    }

    @Test fun aPrivateSessionsNotificationNamesNothingAndNeedsThePhoneUnlocked() {
        openTv(); Privacy.unlock()
        val id = play(beach, secret); poll()
        state(id, secret, 1)
        val n = note()!!
        assertEquals("Playing on VB TV 1A2B / Clip 2 of 2", n.line())
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertTrue(n.publicVersion.actions.isNullOrEmpty())
        assertEquals("Playing on VB TV 1A2B / null", n.publicVersion.line())
        assertEquals(listOf("Previous", "Pause", "Next", "Stop"), n.actions.map { it.title.toString() })
        assertTrue(n.actions.all { it.isAuthenticationRequired })
        // Before Android 12 the system doesn't ask: the receiver does.
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        press(n, "Next")
        assertTrue(poll().isEmpty())
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        press(n, "Next")
        assertEquals(listOf("remote.ctl"), poll())
        // No name, whatever plays: not even a public one's.
        state(id, beach, 0)
        assertFalse(note()!!.line().contains("Beach"))
    }

    @Test @Config(sdk = [28]) fun beforeAndroid12ThePrivateNotificationStillShowsNoLockScreenButtons() {
        openTv(); Privacy.unlock()
        val id = play(secret); state(id, secret, 0)
        assertEquals(Notification.VISIBILITY_PRIVATE, note()!!.visibility)
        assertTrue(note()!!.publicVersion.actions.isNullOrEmpty())
    }

    @Test fun aPrivateNameOnlyOnThePrivateScreenAndNoScreenshotsOnEither() {
        openTv(); Privacy.unlock()
        val id = play(beach, secret); state(id, secret, 1)
        val a = screen(id, private = true)
        assertEquals("Secret trip.mp4", a.said("remote:title"))
        assertTrue(a.secure())
        val b = screen(id, private = false)
        assertEquals("Clip 2 of 2", b.said("remote:title"))
        assertTrue(b.secure())
    }

    @Test fun everyWayThePhoneLocksStopsTheTvAndClosesTheRemote() {
        for (cause in LockCause.entries) {
            openTv(); Privacy.unlock()
            val id = play(secret); poll(); state(id, secret, 0)
            val a = screen(id, private = false)
            Privacy.lock(cause)
            idle()
            assertEquals("$cause", listOf("remote.stop"), poll())
            assertTrue("$cause", a.isFinishing)
            assertEquals("$cause", null, note())
        }
    }

    @Test fun leavingThePrivateRemoteLocksAndStops() {
        openTv(); Privacy.unlock()
        val id = play(secret); poll()
        val c = Robolectric.buildActivity(TvRemoteActivity::class.java, TvRemoteActivity.intent(app, id, true)).setup()
        assertTrue(hub.view(id)!!.live)
        c.pause().stop()
        assertFalse(Privacy.unlocked)
        assertEquals(listOf("remote.stop"), poll())
    }

    @Test fun theLockTimerIsWatchedWithNobodyInVbPlayer() {
        Prefs.lockAfterMs = 60_000
        openTv(); Privacy.unlock()
        val id = play(secret); poll()
        val c = Robolectric.buildActivity(TvRemoteActivity::class.java, TvRemoteActivity.intent(app, id, true)).setup()
        c.pause().stop()
        assertTrue("the timer hasn't run out", hub.view(id)!!.live)
        // The TV goes on saying it plays; nobody reads the lock but the watch.
        repeat(35) { state(id, secret, 0); shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS) }
        assertEquals(RemoteHub.Why.LOCKED, hub.view(id)!!.why)
        assertEquals(listOf("remote.stop"), poll())
    }

    @Test fun theDecoyAreaSeesNoneOfItAndSaysTheSame() {
        openTv(); Privacy.unlock(decoy = true)
        val r = hub.play(tv, listOf(RemoteItem.of(secret)), RemoteHub.Mode.PLAYER) as RemoteHub.Result.Refused
        assertEquals("The TV's private area isn't open. Open it on the TV first.", r.message)
        assertTrue(poll().isEmpty())
    }

    @Test fun playOnTvPicksATvThenOpensTheRemote() {
        val from = Robolectric.buildActivity(StatsActivity::class.java).also { controllers += it }.setup().get()
        TvRemoteActivity.playOnTv(from, listOf(RemoteItem.of(beach)), private = false)!!
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("VB TV 1A2B", d.listView.adapter.getItem(0))
        d.listView.performItemClick(d.listView.adapter.getView(0, null, d.listView), 0, 0)
        idle()
        assertEquals(listOf("remote.play"), poll())
        val next = shadowOf(from).nextStartedActivity
        assertEquals(ComponentName(app, TvRemoteActivity::class.java), next.component)
        assertEquals(hub.live().single().id, next.getStringExtra("session"))
    }

    @Test fun playOnTvWithoutATvSaysWhatToDo() {
        rig.pairing.forgetAll()
        val from = Robolectric.buildActivity(StatsActivity::class.java).also { controllers += it }.setup().get()
        TvRemoteActivity.playOnTv(from, listOf(RemoteItem.of(beach)), private = false)!!
        val said = (ShadowDialog.getLatestDialog().findViewById<View>(android.R.id.message) as TextView).text.toString()
        assertTrue(said, said.contains("Desktop access"))
    }

    @Test fun aButtonOfASessionNobodyKnowsTakesTheNotificationAway() {
        val id = play(beach)
        val n = note()!!
        RemoteHub.installForTest(null)
        press(n, "Pause")
        assertEquals(null, note())
        assertNotNull(id)
    }
}
