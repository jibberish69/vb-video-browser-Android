package app.videobrowser.player

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.desk.DeskConfirm
import app.videobrowser.player.desk.DeskConfirmActivity
import app.videobrowser.player.desk.DeskDenyReceiver
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.desk.ScopeState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 🔒 The phone's prompt for a PC's or TV's request: its name only, no answer from the lock screen but Deny. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskConfirmTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var scopes: DeskScopes
    private lateinit var confirm: DeskConfirm
    private val device = DeskPairing.Device("dev1", "VB Desk on DESKTOP-1", "fp1", ByteArray(32), 1, 1)

    @Before fun setUp() {
        Prefs.init(app)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        scopes = DeskScopes()
        confirm = DeskConfirm(app, scopes)
        DeskConfirm.current = confirm
    }

    @After fun tearDown() { DeskConfirm.current = null }

    private fun ask(kind: PinKind = PinKind.REAL): String {
        val p = scopes.begin(device.fp, device.id, kind)!!
        confirm.ask(device, p.token)
        return DeskMath.b64u(p.token)
    }

    private fun state() = scopes.state(device.fp, device.id)

    private fun keyguard(locked: Boolean) = shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(locked)

    private fun screen(token: String, allow: Boolean) = Robolectric.buildActivity(DeskConfirmActivity::class.java,
        Intent(app, DeskConfirmActivity::class.java).putExtra(DeskConfirm.EXTRA_TOKEN, token).putExtra(DeskConfirm.EXTRA_ALLOW, allow)).setup().get()

    @Test fun theNotificationNamesTheDeviceOnlyAndNothingOnTheLockScreen() {
        val token = ask()
        val nm = shadowOf(app.getSystemService(NotificationManager::class.java))
        val n = nm.allNotifications.single()
        assertEquals("Open the private area?", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Asked by PC VB Desk on DESKTOP-1", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(DeskConfirm.CHANNEL, n.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, app.getSystemService(NotificationManager::class.java).getNotificationChannel(DeskConfirm.CHANNEL).importance)
        assertEquals(60_000L, n.timeoutAfter)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals(listOf("Allow", "Deny"), n.actions.map { it.title.toString() })
        assertTrue("Allow needs the phone unlocked", n.actions[0].isAuthenticationRequired)
        val pub = n.publicVersion
        assertEquals("VB Player — Unlock your phone to answer a request", pub.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("no actions on the lock screen", pub.actions.isNullOrEmpty())
        assertFalse(pub.extras.toString().contains("DESKTOP"))
        // The decoy PIN asks the very same.
        confirm.dismiss(device)
        assertTrue(nm.allNotifications.isEmpty())
        scopes.deny(DeskMath.unb64u(token))
        ask(PinKind.DECOY)
        val d = nm.allNotifications.single()
        assertEquals(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString(), d.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(n.actions.map { it.title.toString() }, d.actions.map { it.title.toString() })
    }

    @Test fun theConfirmingScreenNeverShowsOverTheLockScreen() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, DeskConfirmActivity::class.java), 0)
        assertFalse(info.exported)
        assertEquals(0, info.flags and 0x800000) // ActivityInfo.FLAG_SHOW_WHEN_LOCKED (hidden)
        assertEquals(0, info.flags and 0x1000000) // ActivityInfo.FLAG_TURN_SCREEN_ON (hidden)
        assertTrue(info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        val receiver = app.packageManager.getReceiverInfo(ComponentName(app, DeskDenyReceiver::class.java), 0)
        assertFalse(receiver.exported)

        val token = ask()
        keyguard(true)
        val a = screen(token, allow = true)
        assertTrue(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertEquals("still locked: nothing allowed", ScopeState.PENDING, state())
        keyguard(false)
        a.window.decorView.findViewWithTag<View>("desk:allow").performClick()
        assertEquals(ScopeState.REAL, state())
        assertTrue(a.isFinishing)
    }

    @Test fun aTapThroughAnotherAppsWindowIsNoAllow() {
        val token = ask()
        keyguard(false)
        val a = screen(token, allow = false)
        val allow = a.window.decorView.findViewWithTag<View>("desk:allow")
        assertTrue(allow.filterTouchesWhenObscured)
        assertTrue((allow.parent as View).filterTouchesWhenObscured)
        fun touch(action: Int, flags: Int): android.view.MotionEvent {
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { x = 5f; y = 5f })
            return android.view.MotionEvent.obtain(0, 0, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, flags)
        }
        for (flag in listOf(android.view.MotionEvent.FLAG_WINDOW_IS_OBSCURED, android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) {
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val ev = touch(action, flag)
                assertTrue(DeskConfirmActivity.obscured(ev))
                allow.dispatchTouchEvent(ev)
                ev.recycle()
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("an overlay's tap allows nothing", ScopeState.PENDING, state())
        }
        val plain = touch(android.view.MotionEvent.ACTION_DOWN, 0)
        assertFalse(DeskConfirmActivity.obscured(plain))
        plain.recycle()
        // The owner's own tap still allows.
        allow.performClick()
        assertEquals(ScopeState.REAL, state())
    }

    @Test fun aChannelTurnedOffMeansNoRequestCanBeAnswered() {
        assertTrue(DeskConfirm.canAsk(app))
        DeskConfirm.channel(app)
        assertTrue(DeskConfirm.canAsk(app))
        // The owner turned off just "Requests from your PCs and TVs".
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel(DeskConfirm.CHANNEL)
        nm.createNotificationChannel(android.app.NotificationChannel(DeskConfirm.CHANNEL, "Requests from your PCs and TVs", NotificationManager.IMPORTANCE_NONE))
        assertFalse(DeskConfirm.canAsk(app))
        nm.deleteNotificationChannel(DeskConfirm.CHANNEL)
        assertTrue(DeskConfirm.canAsk(app))
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(DeskConfirm.canAsk(app))
    }

    @Test fun anOldTokenDoesNothing() {
        val token = ask()
        keyguard(false)
        assertTrue(confirm.allow(token))
        scopes.end(device.fp, EndReason.CLIENT)
        val again = ask()
        val a = screen(token, allow = true)
        val texts = ArrayList<String>()
        fun walk(v: View) { if (v is TextView) texts += v.text.toString(); if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        walk(a.window.decorView)
        assertTrue(texts.toString(), texts.contains("This request has ended"))
        assertEquals("the new request still waits", ScopeState.PENDING, state())
        a.window.decorView.findViewWithTag<View>("desk:allow").performClick()
        assertEquals(ScopeState.PENDING, state())
        assertTrue(confirm.allow(again))
        assertFalse("a made-up token", confirm.allow(DeskMath.b64u(ByteArray(16))))
    }

    @Test fun denyNeedsNoUnlock() {
        val token = ask()
        keyguard(true)
        DeskDenyReceiver().onReceive(app, Intent(app, DeskDenyReceiver::class.java).setAction(DeskConfirm.ACTION_DENY).putExtra(DeskConfirm.EXTRA_TOKEN, token))
        assertEquals(ScopeState.NONE, state())
    }

    @Test fun withoutNotificationsNothingIsPostedAndTheRequestRunsOut() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ask()
        assertTrue(shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
        assertEquals(ScopeState.PENDING, state())
    }
}
