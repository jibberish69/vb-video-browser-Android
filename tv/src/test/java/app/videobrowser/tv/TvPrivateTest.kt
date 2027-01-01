package app.videobrowser.tv

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import androidx.media3.common.C
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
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
 * 🔒 The private area on the TV (docs/DESK.md §8.8 to §8.13), against the stand-in phone with the
 * M3 routes: the PIN pad, each answer to `/unlock`, the decoy looking like an empty real area,
 * and every way the area locks and wipes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvPrivateTest {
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

    private fun press(a: android.app.Activity, keyCode: Int) {
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        idle()
    }

    private fun type(a: PinActivity, digits: String) = digits.forEach { press(a, KeyEvent.KEYCODE_0 + (it - '0')) }

    private fun pinScreen(): ActivityController<PinActivity> = Robolectric.buildActivity(PinActivity::class.java).setup().also { idle() }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    /** Types [digits] and OK, waits for the phone's answer; the next screen's intent when it opened. */
    private fun unlock(pin: PinActivity, digits: String): Intent? {
        type(pin, digits)
        pin.pad.key(PadKey.OK).performClick()
        idle()
        waitFor("the phone's answer") { !pin.waiting }
        return shadowOf(pin).nextStartedActivity
    }

    private fun privateHome(intent: Intent): ActivityController<HomeActivity> =
        Robolectric.buildActivity(HomeActivity::class.java, intent).setup().also { idle() }

    private fun flagSecure(a: android.app.Activity) =
        a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == WindowManager.LayoutParams.FLAG_SECURE

    @Test fun theRealPinAndATapOpenThePrivateLibraryAndStoppingLocksAndWipesIt(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val pinCtl = pinScreen()
        val pin = pinCtl.get()
        assertTrue(flagSecure(pin))
        val next = unlock(pin, p.realPin)!!
        // The body is the PIN as typed, sent once; the pad was cleared on send.
        assertEquals(listOf("""{"v":1,"pin":"2468"}"""), p.unlockBodies)
        assertEquals(0, pin.pin.length)
        assertTrue(pin.pin.isZeroed())
        assertEquals(0, pin.dots.count)
        assertTrue(next.getBooleanExtra(HomeActivity.PRIVATE, false))
        assertTrue("a move inside VB TV, not leaving", next.flags and Intent.FLAG_ACTIVITY_NO_USER_ACTION != 0)
        val area = TvSession.privateArea!!
        assertEquals(60_000L, area.idleMs)

        // As Android does it: the private Home starts before the pad stops.
        val homeCtl = privateHome(next)
        pinCtl.pause().stop().destroy()
        val home = homeCtl.get()
        assertTrue(flagSecure(home))
        assertNotNull("not locked by the pad's own stop", TvSession.privateArea)
        waitFor("the private library") { home.findViewById<RecyclerView>(R.id.videos).adapter!!.itemCount == 1 }
        assertEquals(1, home.findViewById<RecyclerView>(R.id.clips).adapter!!.itemCount)
        assertEquals(context.getString(R.string.title_private), home.findViewById<TextView>(R.id.title).text.toString())
        assertEquals(View.GONE, home.findViewById<View>(R.id.forget).visibility)
        // The public library is not mixed in, and the pictures are the private area's own.
        assertEquals(listOf(M3Phone.PRIVATE_MID), TvSession.libraryOf(true)!!.videos.map { it.mid })
        val bmp = area.thumbs.fetch(M3Phone.PRIVATE_MID)!!
        assertNull(TvSession.thumbs?.cached(M3Phone.PRIVATE_MID))
        bmp.eraseColor(Color.RED)

        // Home button, screen saver, TV off: the last screen stops.
        homeCtl.pause().stop()
        idle()
        assertNull(TvSession.privateArea)
        assertTrue(home.isFinishing)
        assertFalse(area.open)
        assertNull(area.library)
        assertNull(area.thumbs.cached(M3Phone.PRIVATE_MID))
        assertEquals("the picture's pixels are blanked", 0, bmp.getPixel(0, 0))
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.STOPPED), p.locks)
        assertEquals("none", p.scope)
    }

    /** Everything a person sees on a screen, as text. */
    private fun look(root: View): List<String> = views(root).map { v ->
        val text = (v as? TextView)?.text?.toString().orEmpty()
        val items = (v as? RecyclerView)?.adapter?.itemCount ?: -1
        "${v.javaClass.simpleName}#${v.id}:${v.visibility}:${v.isEnabled}:$text:$items"
    }

    private fun openAndLook(p: M3Phone, digits: String): Triple<String, List<String>, List<String>> {
        TvSession.use(p.link())
        val pinCtl = pinScreen()
        val pin = pinCtl.get()
        type(pin, digits)
        pin.pad.key(PadKey.OK).performClick()
        idle()
        val waitingText = pin.status.text.toString()
        waitFor("the phone's answer") { !pin.waiting }
        val next = shadowOf(pin).nextStartedActivity!!
        val homeCtl = privateHome(next)
        pinCtl.pause().stop().destroy()
        val home = homeCtl.get()
        val empty = context.getString(R.string.empty_private)
        waitFor("the private library") { TvSession.libraryOf(true) != null && home.findViewById<TextView>(R.id.status).text.toString() == empty }
        val homeLook = look(home.window.decorView)
        val wallCtl = Robolectric.buildActivity(WallActivity::class.java, Intent(context, WallActivity::class.java).putExtra(HomeActivity.PRIVATE, true)).setup()
        idle()
        val wallLook = look(wallCtl.get().window.decorView)
        wallCtl.pause().stop().destroy()
        homeCtl.pause().stop().destroy()
        idle()
        assertNull(TvSession.privateArea)
        return Triple(waitingText, homeLook, wallLook)
    }

    @Test fun theDecoyPinLooksExactlyLikeAnEmptyRealArea() {
        val real = M3Phone(privateLib = M3Phone.EMPTY_PRIVATE).use { openAndLook(it, it.realPin) }
        TvSession.clear(); idle(); TvSession.resetScreens()
        val decoy = M3Phone().use { openAndLook(it, it.decoyPin) }
        assertEquals(real, decoy)
        // And what it shows is what the phone's empty private area says, with no hint of a decoy.
        assertTrue(real.second.any { it.endsWith(":" + context.getString(R.string.empty_private) + ":-1") })
        assertTrue(real.third.any { it.contains(context.getString(R.string.empty_private_clips)) })
    }

    @Test fun eachOtherAnswerSaysWhatTheContractSays(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val pinCtl = pinScreen()
        val pin = pinCtl.get()

        assertNull(unlock(pin, "9999"))
        assertEquals(context.getString(R.string.pin_wrong), pin.status.text.toString())
        assertTrue(pin.pad.isEnabled)

        p.wrongRetryAfter = 20
        unlock(pin, "9999")
        assertEquals(context.getString(R.string.pin_wrong_wait, 20), pin.status.text.toString())
        assertFalse(pin.pad.isEnabled)
        type(pin, "12")
        assertEquals("no typing while it must wait", 0, pin.pin.length)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(pin.pad.isEnabled)
        p.wrongRetryAfter = 0

        p.tap = M3Phone.Tap.DENY
        assertNull(unlock(pin, p.realPin))
        assertEquals(context.getString(R.string.pin_not_allowed), pin.status.text.toString())

        p.limitedFor = 30
        assertNull(unlock(pin, p.decoyPin))
        assertEquals(context.getString(R.string.pin_limited, 30), pin.status.text.toString())
        assertFalse(pin.pad.isEnabled)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        p.limitedFor = 0

        // Waiting for the tap: Back calls it off on the phone, and nothing opens.
        p.tap = M3Phone.Tap.NONE
        type(pin, p.realPin)
        pin.pad.key(PadKey.OK).performClick()
        idle()
        assertTrue(pin.waiting)
        assertEquals(context.getString(R.string.pin_wait, 60), pin.status.text.toString())
        waitFor("the request at the phone") { p.scope == "pending" }
        press(pin, KeyEvent.KEYCODE_BACK)
        assertFalse(pin.isFinishing)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.CANCEL), p.locks)
        Thread.sleep(300)
        idle()
        assertEquals(context.getString(R.string.pin_cancelled), pin.status.text.toString())
        assertNull(TvSession.privateArea)
        assertNull(shadowOf(pin).nextStartedActivity)
        assertEquals(5, p.unlockBodies.size)
        pinCtl.pause().stop().destroy()
    }

    @Test fun theUnlockCallZeroesThePinAndNeverAsksTwice(): Unit = M3Phone().use { p ->
        val link = p.link()
        val typed = "1357".toCharArray()
        val got = link.unlock(typed)
        assertTrue(got is PhoneLink.Unlock.Open)
        assertTrue(typed.all { it == '\u0000' })
        val wrong = "0000".toCharArray()
        assertEquals(PhoneLink.Unlock.WrongPin(0), link.unlock(wrong))
        assertTrue(wrong.all { it == '\u0000' })
        p.tap = M3Phone.Tap.DENY
        assertEquals(PhoneLink.Unlock.NotConfirmed, link.unlock("2468".toCharArray()))
        assertEquals("one request per try", 3, p.unlockBodies.size)
        assertEquals(PhoneLink.UNLOCK_READ_MS, 75_000)
    }

    @Test fun thePadIsMovedThroughWithTheDpadAndNeverATextField(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        val ctl = pinScreen()
        val pin = ctl.get()
        val all = views(pin.window.decorView)
        assertTrue("no EditText", all.none { it is EditText })
        assertTrue("nothing a keyboard would type into", all.none { it.onCheckIsTextEditor() })
        assertEquals(12, all.count { it is PadKey })

        fun k(label: String) = pin.pad.key(label)
        assertSame(k("2"), k("1").focusSearch(View.FOCUS_RIGHT))
        assertSame(k("1"), k("3").focusSearch(View.FOCUS_RIGHT))
        assertSame(k("4"), k("1").focusSearch(View.FOCUS_DOWN))
        assertSame(k("0"), k("8").focusSearch(View.FOCUS_DOWN))
        assertSame(k(PadKey.BACK), k("1").focusSearch(View.FOCUS_UP))
        assertSame(k(PadKey.OK), k("0").focusSearch(View.FOCUS_RIGHT))

        // 2, 5, 8, 0 with the arrows and OK on the remote.
        var at: View = k("1")
        assertTrue(at.requestFocus())
        for (dir in listOf(View.FOCUS_RIGHT, View.FOCUS_DOWN, View.FOCUS_DOWN, View.FOCUS_DOWN)) {
            at = at.focusSearch(dir)
            assertTrue(at.requestFocus())
            press(pin, KeyEvent.KEYCODE_DPAD_CENTER)
        }
        assertEquals(4, pin.pin.length)
        assertEquals(4, pin.dots.count)
        // The remote's number keys type too; DEL and ⌫ delete; never more than 8.
        press(pin, KeyEvent.KEYCODE_9)
        press(pin, KeyEvent.KEYCODE_NUMPAD_3)
        assertEquals(6, pin.pin.length)
        press(pin, KeyEvent.KEYCODE_DEL)
        k(PadKey.BACK).performClick()
        assertEquals(4, pin.pin.length)
        type(pin, "1234567")
        assertEquals(PinBuffer.MAX, pin.pin.length)
        // Too short: OK says so, and sends nothing.
        repeat(5) { k(PadKey.BACK).performClick() }
        k(PadKey.OK).performClick()
        assertEquals(context.getString(R.string.pin_short), pin.status.text.toString())
        assertTrue(p.unlockBodies.isEmpty())

        // Losing focus or stopping clears it.
        pin.onWindowFocusChanged(false)
        assertEquals(0, pin.pin.length)
        assertTrue(pin.pin.isZeroed())
        type(pin, "2468")
        ctl.pause().stop()
        assertEquals(0, pin.pin.length)
        assertTrue(pin.pin.isZeroed())
        assertEquals(0, pin.dots.count)
        ctl.destroy()
    }

    /** Opens the area straight away, as after the PIN and the tap, with the private Home on the screen. */
    private fun opened(p: M3Phone, kind: String = "real"): ActivityController<HomeActivity> {
        val link = TvSession.use(p.link())
        p.openScope(kind)
        TvSession.openPrivate(context, link, PhoneLink.Unlock.Open(System.currentTimeMillis() + 7_200_000, p.idleMs))
        val home = privateHome(Intent(context, HomeActivity::class.java).putExtra(HomeActivity.PRIVATE, true))
        waitFor("the private library") { TvSession.libraryOf(true) != null }
        return home
    }

    @Test fun leavingTheScreenSendsLockAndWipes(): Unit = M3Phone().use { p ->
        val home = opened(p)
        home.userLeaving()
        idle()
        assertNull(TvSession.privateArea)
        assertTrue(home.get().isFinishing)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.STOPPED), p.locks)
        home.pause().stop().destroy()
    }

    @Test fun theScreenGoingOffOrTheScreenSaverLocks(): Unit = M3Phone().use { p ->
        for (action in listOf(Intent.ACTION_SCREEN_OFF, Intent.ACTION_DREAMING_STARTED)) {
            p.locks.clear()
            val home = opened(p)
            context.sendBroadcast(Intent(action))
            idle()
            assertNull(action, TvSession.privateArea)
            assertTrue(home.get().isFinishing)
            waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
            assertEquals(listOf(PrivateArea.STOPPED), p.locks)
            home.pause().stop().destroy()
            idle()
            TvSession.resetScreens()
        }
    }

    @Test fun backOutOfThePrivateAreaLocks(): Unit = M3Phone().use { p ->
        val home = opened(p)
        home.get().finish()
        home.pause().stop().destroy()
        idle()
        assertNull(TvSession.privateArea)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
    }

    @Test fun theLockButtonLocks(): Unit = M3Phone().use { p ->
        val home = opened(p)
        home.get().findViewById<View>(R.id.private_area).performClick()
        idle()
        assertNull(TvSession.privateArea)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.USER), p.locks)
        home.pause().stop().destroy()
    }

    @Test fun thePhoneEndingItWipesWithinOnePoll(): Unit = M3Phone().use { p ->
        val home = opened(p)
        val area = TvSession.privateArea!!
        p.endScope()
        waitFor("locked:true from /changes") { TvSession.privateArea == null }
        assertTrue(home.get().isFinishing)
        assertNull(area.library)
        Thread.sleep(200)
        assertTrue("the phone started it: no /lock sent", p.locks.isEmpty())
        home.pause().stop().destroy()
    }

    @Test fun losingThePhoneWipes(): Unit = M3Phone().use { p ->
        p.changesWaitMs = 100
        val home = opened(p)
        // The phone leaves the Wi-Fi: the next long poll can't connect.
        p.fake.close()
        waitFor("the phone gone", 20_000) { TvSession.privateArea == null }
        assertTrue(home.get().isFinishing)
        home.pause().stop().destroy()
    }

    @Test fun idleForTheContractsTimeLocksButPlaybackCounts(): Unit = M3Phone().use { p ->
        p.idleMs = 60_000
        val home = opened(p)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        // A key on the remote counts as use.
        press(home.get(), KeyEvent.KEYCODE_DPAD_DOWN)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(45))
        assertNotNull(TvSession.privateArea)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        assertNull(TvSession.privateArea)
        waitFor("POST /v1/lock") { p.locks.isNotEmpty() }
        assertEquals(listOf(PrivateArea.IDLE), p.locks)
        home.pause().stop().destroy()
    }

    @Test fun keysAloneKeepThePhonesIdleTimerInStep(): Unit = M3Phone().use { p ->
        // The phone ends the scope 60 s after the last request it counts as use, on the TV's clock.
        p.idleMs = 60_000
        p.clock = { SystemClock.elapsedRealtime() }
        val home = opened(p)
        waitFor("the pictures") { TvSession.privateArea!!.thumbs.cached(M3Phone.PRIVATE_MID) != null }
        // Two minutes of moving through the tiles, reading names: every picture is in memory
        // already, so nothing would reach the phone but the TV's own keepalive.
        repeat(12) { i ->
            press(home.get(), if (i % 2 == 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertNotNull("still open after ${(i + 1) * 10} s of keys", TvSession.privateArea)
            // The keepalive went out at half the phone's idle time: the phone heard of use lately.
            waitFor("the phone kept in step") { SystemClock.elapsedRealtime() - p.touchedAt < p.idleMs / 2 + 10_000 }
        }
        // A whole /changes poll later, the phone still holds the scope and the area is open.
        Thread.sleep(p.changesWaitMs + 200)
        idle()
        assertEquals("real", p.scope)
        assertNotNull(TvSession.privateArea)
        assertTrue(p.locks.isEmpty())
        home.pause().stop().destroy()
    }

    /** A private [Thumbs] for [p], with a cache of [cacheOf] pictures and [retiredOf] let-go ones kept. */
    private fun smallThumbs(p: M3Phone, cacheOf: Int, retiredOf: Int): Pair<Thumbs, Int> {
        val size = BitmapFactory.decodeByteArray(M3Phone.JPEG, 0, M3Phone.JPEG.size).byteCount
        assertTrue(size > 0)
        p.openScope("real")
        return Thumbs(p.link(), secret = true, maxBytes = size * cacheOf, retiredBytes = size * retiredOf) to size
    }

    @Test fun theWipeBlanksPicturesTheCacheAlreadyLetGo(): Unit = M3Phone().use { p ->
        val (th, _) = smallThumbs(p, cacheOf = 2, retiredOf = 1000)
        val all = (0L until 5L).map { th.fetch(M3Phone.PRIVATE_MID, it * 1000)!!.also { b -> b.eraseColor(Color.RED) } }
        // Fetched again while cached: the same picture, not a second copy.
        assertSame(all[4], th.fetch(M3Phone.PRIVATE_MID, 4000))
        assertNull("evicted", th.cached(M3Phone.PRIVATE_MID, 0))
        assertEquals(3, th.retiredCount())
        th.wipe()
        all.forEachIndexed { i, b -> assertEquals("picture $i blanked", 0, b.getPixel(0, 0)) }
        assertEquals(0, th.retiredCount())
        assertNull("nothing fetched after the wipe", th.fetch(M3Phone.PRIVATE_MID, 9000))
    }

    @Test fun letGoPicturesAreBlankedOnceTooManyPileUpUnlessATileShowsThem(): Unit = M3Phone().use { p ->
        val (th, _) = smallThumbs(p, cacheOf = 1, retiredOf = 1)
        val b0 = th.fetch(M3Phone.PRIVATE_MID, 0)!!.also { it.eraseColor(Color.RED) }
        val tile = ImageView(context)
        th.into(tile, M3Phone.PRIVATE_MID, 0)
        val b1 = th.fetch(M3Phone.PRIVATE_MID, 1000)!!.also { it.eraseColor(Color.RED) }
        val b2 = th.fetch(M3Phone.PRIVATE_MID, 2000)!!.also { it.eraseColor(Color.RED) }
        // b0 and b1 left the cache; b1 is on no tile, so it is blanked; b0 is still on one.
        assertEquals(0, b1.getPixel(0, 0))
        assertEquals(Color.RED, b0.getPixel(0, 0))
        assertEquals(1, th.retiredCount())
        th.wipe()
        assertEquals(0, b0.getPixel(0, 0))
        assertEquals(0, b2.getPixel(0, 0))
    }

    @Test fun onlyPrivatePlayersRefusePlaybackCapture(): Unit = M3Phone().use { p ->
        val link = p.link()
        val priv = TvPlayers.make(context, link, isPrivate = true)
        val pub = TvPlayers.make(context, link)
        try {
            assertEquals(C.ALLOW_CAPTURE_BY_NONE, priv.audioAttributes.allowedCapturePolicy)
            assertEquals(C.USAGE_MEDIA, priv.audioAttributes.usage)
            assertEquals(C.ALLOW_CAPTURE_BY_ALL, pub.audioAttributes.allowedCapturePolicy)
        } finally {
            priv.release()
            pub.release()
        }
    }

    @Test fun aPrivatePlayerCarriesNoTitleAndIsReleasedOnLock(): Unit = M3Phone().use { p ->
        val home = opened(p)
        val player = Robolectric.buildActivity(
            PlayerActivity::class.java,
            Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.MID, M3Phone.PRIVATE_MID)
                .putExtra(PlayerActivity.START, -1L).putExtra(PlayerActivity.END, -1L).putExtra(HomeActivity.PRIVATE, true),
        ).setup()
        idle()
        val pl = player.get().player!!
        assertTrue(flagSecure(player.get()))
        // No media session of any kind, so nothing to show a title on the TV's system screens.
        assertNull(player.get().mediaController)
        assertNull(pl.mediaMetadata.title)
        assertNull(pl.currentMediaItem!!.mediaMetadata.title)
        assertNull(pl.currentMediaItem!!.mediaMetadata.displayTitle)
        assertEquals(PhoneDataSource.uriOf(M3Phone.PRIVATE_MID), pl.currentMediaItem!!.localConfiguration!!.uri)
        // FLAG_SECURE blacks out only the picture: no other app may record the sound either.
        assertEquals(C.ALLOW_CAPTURE_BY_NONE, pl.audioAttributes.allowedCapturePolicy)
        for (absent in listOf("androidx.media3.session.MediaSession", "android.support.v4.media.session.MediaSessionCompat",
            "androidx.tvprovider.media.tv.TvContractCompat")) {
            try { Class.forName(absent); fail("$absent must not be in VB TV") } catch (_: ClassNotFoundException) { }
        }
        // No Watch Next or recommendation rows: VB TV may not write the TV's channel data.
        @Suppress("DEPRECATION")
        val perms = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toList()
        assertTrue(perms.toString(), "android.permission.INTERNET" in perms)
        assertTrue(perms.toString(), perms.none { "providers.tv" in it || "EPG" in it })

        // Playing from the private Home: Home stops, but VB TV is still on the screen.
        home.pause().stop()
        idle()
        assertNotNull(TvSession.privateArea)

        TvSession.lockPrivate(PrivateArea.USER)
        idle()
        assertNull(player.get().player)
        assertTrue(player.get().isFinishing)
        assertTrue(home.get().isFinishing)
        player.pause().stop().destroy()
        home.destroy()
    }

    @Test fun thePrivateEntryOpensThePadOnlyWhenThePhoneOffersIt(): Unit = M3Phone().use { p ->
        TvSession.use(p.link())
        TvSession.library = TvLibrary("pubR1", emptyList())
        val ctl = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val home = ctl.get()
        val priv = home.findViewById<TextView>(R.id.private_area)
        waitFor("hello's features") { priv.isEnabled }
        assertTrue(priv.isFocusable)
        assertEquals(context.getString(R.string.tab_private), priv.text.toString())
        priv.performClick()
        val next = shadowOf(home).nextStartedActivity!!
        assertEquals(PinActivity::class.java.name, next.component!!.className)
        assertTrue(next.flags and Intent.FLAG_ACTIVITY_NO_USER_ACTION != 0)
        ctl.pause().stop().destroy()
    }
}
