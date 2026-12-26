package app.videobrowser.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🧠 What VB TV knows while it runs: the link to the paired phone, the phone's public library and
 * the pictures. All of it is in memory: it is fetched again each time Home opens after Back.
 *
 * 🔒 While the private area is open, [privateArea] holds its library and pictures, also in memory
 * only, and [lockPrivate] wipes them (docs/DESK.md §8.13).
 *
 * 🌙 Its idle timer counts only the owner's keys and the private playback the owner watches. The
 * private requests the owner didn't ask for (reading the private library again because the phone
 * said it changed, or to check after a 404, and the pictures fetched when no key came lately, such
 * as those of an item that just arrived) go as background requests, which the phone doesn't count
 * as use either (docs/ROADMAP-5.md §1.9), so neither side's scope outlives the owner.
 *
 * 📺 [onScreen] says whether a VB TV screen is started (what the private area's lock follows), and
 * [addScreenListener] hears when that changes. [inFront] says whether one is resumed, and
 * [addFrontListener] hears when that changes: for work that runs only while VB TV is in front and
 * nothing covers it, such as the phone's remote (docs/ROADMAP-5.md §12.7).
 */
object TvSession {
    @Volatile var link: PhoneLink? = null
        private set
    @Volatile var library: TvLibrary? = null
    @Volatile var thumbs: Thumbs? = null
        private set
    /** What the phone offers (`hello.features`), once asked; null until then. */
    @Volatile var features: List<String>? = null

    /** The private area while it is open on this TV; null when it is closed. */
    @Volatile var privateArea: PrivateArea? = null
        private set

    /** Durations (idle, the cap) count on this clock, which never jumps. Tests may replace it. */
    @Volatile internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    private val main = Handler(Looper.getMainLooper())
    /** The private screens now open: told to let go when the area closes. */
    private val screens = CopyOnWriteArrayList<PrivateScreen>()
    /** How many VB TV screens are started (main thread only); 0 means VB TV left the screen. */
    private var started = 0
    private var receiver: Pair<Context, BroadcastReceiver>? = null
    private val screenListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    /** What [screenListeners] were last told (main thread only). */
    private var told = false
    /** How many VB TV screens are resumed (main thread only); 0 means none is in front. */
    private var resumed = 0
    private val frontListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    /** What [frontListeners] were last told (main thread only). */
    private var toldFront = false
    private val leftFront = Runnable { if (resumed == 0) tellFront(false) }
    private val idleCheck = Runnable { checkIdle() }

    /** The link to the paired phone, made once; null when the TV isn't paired yet. */
    fun connect(context: Context): PhoneLink? {
        link?.let { return it }
        val phone = PairedPhone.load(context) ?: return null
        return use(PhoneLink(TvIdentity.get(context), phone))
    }

    /** Starts using [l] (after pairing, or in tests), dropping whatever was known before. */
    fun use(l: PhoneLink): PhoneLink {
        clear()
        link = l
        thumbs = Thumbs(l)
        return l
    }

    /** Reads the library again, sending the rev we have so an unchanged one costs nothing. */
    fun refresh(): TvLibrary? {
        val l = link ?: return null
        l.library(library?.rev)?.let { library = it }
        return library
    }

    /** What the phone offers, asked once per link (off the main thread). */
    fun features(): List<String> {
        features?.let { return it }
        val l = link ?: return emptyList()
        return l.hello().features.also { if (link === l) features = it }
    }

    /**
     * Lets go of the library and the pictures but keeps the link (which holds no names): for when
     * the user leaves VB TV with Back, so nothing of the phone's stays in memory meanwhile.
     */
    fun dropContent() {
        lockPrivate(PrivateArea.STOPPED)
        thumbs?.clear()
        thumbs = link?.let { Thumbs(it) }
        library = null
    }

    fun clear() {
        lockPrivate(PrivateArea.STOPPED)
        thumbs?.clear()
        thumbs = null
        library = null
        link = null
        features = null
    }

    /* ---------- 🔒 the private area ---------- */

    /** The library of the area a screen shows: the private one when [private]. */
    fun libraryOf(private: Boolean): TvLibrary? = if (private) privateArea?.library else library

    /** The pictures of the area a screen shows. */
    fun thumbsOf(private: Boolean): Thumbs? = if (private) privateArea?.thumbs else thumbs

    /**
     * The phone allowed it ([open]): the private area is now open on this TV. Main thread. It
     * starts watching for the screen going off, the phone ending it (`/changes`), and idle.
     */
    fun openPrivate(context: Context, l: PhoneLink, open: PhoneLink.Unlock.Open): PrivateArea {
        // An older area (there shouldn't be one) is wiped here; the phone already replaced its scope.
        lockPrivate(PrivateArea.STOPPED, tellPhone = false)
        val area = PrivateArea(l, open.idleMs, open.until, clock())
        privateArea = area
        l.picturesInBackground = area::quiet
        val app = context.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { lockPrivate(PrivateArea.STOPPED) }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_DREAMING_STARTED) }
        ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = app to r
        main.postDelayed(idleCheck, IDLE_TICK_MS)
        Thread({ watch(area) }, "vbtv-changes").apply { isDaemon = true }.start()
        return area
    }

    /**
     * Reads the private library again (off the main thread). A 404 means the phone has no open
     * scope for this TV any more: the area is wiped. Null when the area is closed.
     */
    fun refreshPrivate(background: Boolean = false): TvLibrary? {
        val area = privateArea ?: return null
        try {
            area.link.privateLibrary(area.library?.rev, background)?.let { if (area.open) area.library = it }
            // A 200 or a 304: the phone counted it as use (§8.7), unless it was a background one.
            if (!background) area.phoneUsedAt = clock()
        } catch (e: PhoneLink.PhoneError) {
            if (e.status == 404) lockPrivate(PrivateArea.STOPPED, tellPhone = false)
            throw e
        }
        return if (area.open) area.library else null
    }

    /**
     * A private picture or video got a 404: ask the phone whether the area is still open (a 404
     * there wipes it). Only a question, so a background one: it never keeps the scope open.
     */
    fun checkPrivate() {
        if (privateArea == null) return
        Thread({ runCatching { refreshPrivate(background = true) } }, "vbtv-check").apply { isDaemon = true }.start()
    }

    /** Someone used the private area (a key on the remote): the idle timer starts again. */
    fun touchPrivate() {
        privateArea?.let { it.lastUse = clock() }
    }

    /**
     * 🔒 Closes the private area, from any thread, in the contract's order (§8.13): every private
     * player stops and is released, the private screens close, the pictures are blanked, the
     * library is dropped, and then (when [tellPhone], best effort) `POST /v1/lock` with [reason].
     */
    fun lockPrivate(reason: String, tellPhone: Boolean = true) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { lockPrivate(reason, tellPhone) }
            return
        }
        val area = privateArea ?: return
        privateArea = null
        area.open = false
        area.link.picturesInBackground = { false }
        main.removeCallbacks(idleCheck)
        receiver?.let { (c, r) -> runCatching { c.unregisterReceiver(r) } }
        receiver = null
        val now = screens.toList()
        now.forEach { runCatching { it.releasePrivatePlayers() } }
        now.forEach { runCatching { it.closePrivate() } }
        area.thumbs.wipe()
        area.library = null
        if (tellPhone) {
            Thread({ runCatching { area.link.lock(reason) } }, "vbtv-lock").apply { isDaemon = true }.start()
        }
    }

    fun register(s: PrivateScreen) { screens.addIfAbsent(s) }
    fun unregister(s: PrivateScreen) { screens.remove(s) }

    /** A VB TV screen started (main thread). */
    internal fun screenStarted() {
        started++
        tellScreen(true)
    }

    /** A VB TV screen stopped: when none is left on the screen (Home, another app, the screen saver, the TV off), the private area locks. */
    internal fun screenStopped(changingConfigurations: Boolean) {
        started = (started - 1).coerceAtLeast(0)
        if (started == 0 && !changingConfigurations) {
            lockPrivate(PrivateArea.STOPPED)
            tellScreen(false)
        }
    }

    /**
     * True while a VB TV screen is started, which is what "on the screen" means for the private
     * area's lock. A move inside VB TV starts the next screen before the last one stops, so it
     * never reads false meanwhile. A turn of the screen (a configuration change) does read false
     * for a moment, between the old screen's onStop and the new one's onStart, but the listeners
     * aren't told. Main thread.
     *
     * Started is not resumed: a screen under a see-through overlay (the TV's system panel, the
     * Assistant) is paused but still started, so this stays true there. Work that must run only
     * while VB TV is in front uses [inFront].
     */
    val onScreen: Boolean get() = started > 0

    /**
     * [l] hears `true` when VB TV comes onto the screen and `false` when it leaves (the same moments
     * the private area locks), on the main thread. It is told the current state at once when VB TV
     * is on the screen already.
     */
    fun addScreenListener(l: (Boolean) -> Unit) {
        if (screenListeners.addIfAbsent(l) && told) main.post { if (told && l in screenListeners) l(true) }
    }

    fun removeScreenListener(l: (Boolean) -> Unit) { screenListeners.remove(l) }

    private fun tellScreen(now: Boolean) {
        if (now == told) return
        told = now
        screenListeners.forEach { runCatching { it(now) } }
    }

    /** A VB TV screen resumed (main thread): from SecureActivity.onResume. */
    internal fun screenResumed() {
        resumed++
        main.removeCallbacks(leftFront)
        tellFront(true)
    }

    /** A VB TV screen paused (main thread): from SecureActivity.onPause. */
    internal fun screenPaused() {
        resumed = (resumed - 1).coerceAtLeast(0)
        if (resumed == 0) {
            main.removeCallbacks(leftFront)
            main.postDelayed(leftFront, FRONT_GRACE_MS)
        }
    }

    /**
     * True while a VB TV screen is resumed: in front, with nothing over it. It reads false at once
     * when the last one pauses (a see-through overlay such as the TV's system panel or the
     * Assistant, Home, another app, the screen saver, the TV off), and also for a moment during a
     * move inside VB TV or a turn of the screen, between one screen's onPause and the next one's
     * onResume. A poll that must run only while an activity is resumed checks this before each
     * request. Main thread.
     */
    val inFront: Boolean get() = resumed > 0

    /**
     * [l] hears `true` when a VB TV screen resumes with none resumed before, and `false` once none
     * has been resumed for [FRONT_GRACE_MS], so a move inside VB TV or a turn of the screen doesn't
     * stop and start the work it drives. On the main thread. It is told `true` at once when VB TV
     * is in front already.
     */
    fun addFrontListener(l: (Boolean) -> Unit) {
        if (frontListeners.addIfAbsent(l) && toldFront) main.post { if (toldFront && l in frontListeners) l(true) }
    }

    fun removeFrontListener(l: (Boolean) -> Unit) { frontListeners.remove(l) }

    private fun tellFront(now: Boolean) {
        if (now == toldFront) return
        toldFront = now
        frontListeners.forEach { runCatching { it(now) } }
    }

    /** For tests: no screen counted, none registered, no listener. */
    internal fun resetScreens() {
        started = 0
        told = false
        resumed = 0
        toldFront = false
        main.removeCallbacks(leftFront)
        screens.clear()
        screenListeners.clear()
        frontListeners.clear()
    }

    private fun checkIdle() {
        val area = privateArea ?: return
        val now = clock()
        // Private playback counts as use, as a key does.
        if (screens.any { runCatching { it.playingPrivate() }.getOrDefault(false) }) area.lastUse = now
        if (now - area.lastUse >= area.idleMs || now >= area.capAt) { lockPrivate(PrivateArea.IDLE); return }
        // In use here (keys, playback) but the phone hasn't been asked for anything lately (the
        // pictures were all in memory): a cheap If-None-Match 304 keeps the phone's idle timer,
        // which counts only private library, picture and media requests, in step with this one.
        if (area.lastUse > area.phoneUsedAt && now - area.phoneUsedAt >= area.idleMs / 2) {
            area.phoneUsedAt = now
            Thread({ runCatching { refreshPrivate() } }, "vbtv-keepalive").apply { isDaemon = true }.start()
        }
        main.postDelayed(idleCheck, IDLE_TICK_MS)
    }

    /**
     * ⏳ While [area] is open: the phone's long poll (§8.11) with `open=1`. `locked:true` or a 404
     * wipes at once (the phone already ended it); losing the phone wipes too. A new private rev
     * reads the private library again and tells the screens.
     */
    private fun watch(area: PrivateArea) {
        var since = library?.rev.orEmpty()
        var privateSince = area.library?.rev.orEmpty()
        // A phone that offers `private` offers `changes` too; not knowing yet counts as yes.
        val hasChanges = runCatching { features() }.getOrNull()?.contains("changes") != false
        while (area.open) {
            try {
                if (!hasChanges) {
                    // An older phone: look at the private library every 30 s instead.
                    Thread.sleep(pollMs)
                    if (!area.open) return
                    if (refreshPrivate(background = true) != null) main.post { screens.forEach { s -> runCatching { s.privateChanged() } } }
                    continue
                }
                val ch = area.link.changes(since, privateSince, open = true)
                if (!area.open) return
                if (ch.locked) { lockPrivate(PrivateArea.STOPPED, tellPhone = false); return }
                // Each rev moves on only once its read worked: a failed one (a 503 while the phone
                // is busy) is asked for again on the next loop, instead of waiting for more news.
                var publicFailed = false
                if (ch.rev != since) {
                    if (runCatching { refresh() }.isSuccess) since = ch.rev else publicFailed = true
                }
                if (ch.privateRev != privateSince) {
                    // The phone's news, not the owner's doing: a background read. A PhoneError goes
                    // to the catch below, which waits and asks again.
                    refreshPrivate(background = true)
                    privateSince = ch.privateRev
                    if (area.open) main.post { screens.forEach { s -> runCatching { s.privateChanged() } } }
                }
                // The next /changes answers at once while the public rev differs: don't spin on it.
                if (publicFailed) Thread.sleep(busyMs)
            } catch (e: PhoneLink.PhoneError) {
                if (!area.open) return
                if (e.status == 404 || e.status == 401) { lockPrivate(PrivateArea.STOPPED, tellPhone = false); return }
                runCatching { Thread.sleep(busyMs) }
            } catch (e: IOException) {
                // The phone can't be reached: nothing private stays on the TV meanwhile.
                if (area.open) lockPrivate(PrivateArea.STOPPED)
                return
            } catch (_: InterruptedException) {
                return
            } catch (_: RuntimeException) {
                // An answer that makes no sense: close rather than guess.
                lockPrivate(PrivateArea.STOPPED)
                return
            }
        }
    }

    private const val IDLE_TICK_MS = 1000L
    /** How long to wait after the phone was too busy to answer a read. Tests shorten it. */
    @Volatile internal var busyMs = 5000L
    /** How long after the last VB TV screen pauses the front listeners hear `false`. */
    internal const val FRONT_GRACE_MS = 1000L
    /** How often the private library is read on a phone that doesn't offer `changes`. Tests shorten it. */
    @Volatile internal var pollMs = 30_000L
}

/**
 * 🔒 The private area while it is open on this TV: the link, the private library and its own
 * pictures, held in memory only and never written anywhere (docs/DESK.md §8.13). Nothing here
 * says whether the phone took the real PIN or the decoy: the TV can't tell, and never tries.
 */
class PrivateArea internal constructor(
    val link: PhoneLink,
    /** Locks after this long without a key or private playback (the phone's own idle limit). */
    val idleMs: Long,
    /** The phone's 2 h cap, as wall time. */
    val until: Long,
    openedAt: Long,
) {
    @Volatile var library: TvLibrary? = null
    @Volatile var lastUse: Long = openedAt
    /**
     * When the phone last counted a request as use (the unlock, a private library 200 or 304, a
     * private picture): its own idle timer runs from here, so the TV keeps it in step (§8.7).
     */
    @Volatile var phoneUsedAt: Long = openedAt
    /** A picture sent as a background one ([quiet]) wasn't counted by the phone, so it doesn't move [phoneUsedAt]. */
    val thumbs = Thumbs(link, secret = true, gone = { TvSession.checkPrivate() }, fetched = {
        if (!link.lastThumbWasBackground()) phoneUsedAt = TvSession.clock()
    })

    /**
     * True when no key (or watched private playback) came for [QUIET_MS]: a picture fetched now is
     * nobody's doing (the redraw after the phone's news), so it goes as a background request.
     */
    internal fun quiet(): Boolean = open && TvSession.clock() - lastUse >= QUIET_MS
    /** The cap on the TV's own clock, so a wrong wall clock can't stretch it. */
    val capAt: Long = openedAt + app.videobrowser.player.desk.DeskMath.SCOPE_CAP_MS
    @Volatile var open = true
        internal set

    companion object {
        const val USER = "user"
        const val IDLE = "idle"
        const val CANCEL = "cancel"
        const val STOPPED = "stopped"
        /** How long after the last key a picture still counts as the owner's doing. */
        internal const val QUIET_MS = 5_000L
    }
}

/** A screen showing the private area: it lets go of its players and closes when the area locks. */
interface PrivateScreen {
    /** Stop and release every private player (step 1 of the wipe). */
    fun releasePrivatePlayers() {}
    /** Close (step 2 of the wipe). */
    fun closePrivate()
    /** The private library changed on the phone. */
    fun privateChanged() {}
    /** A private video is playing now (counts as use for the idle timer). */
    fun playingPrivate(): Boolean = false
}
