package app.videobrowser.desk.secure

import app.videobrowser.desk.DeskFiles
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.Wtsapi32
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 📐 When Windows says the private area must lock (docs/DESK.md §8.13), as a pure state machine:
 * fed the codes Windows sends and what the 2 s poll sees, it answers the `/v1/lock` reason, or
 * null. [SessionWatch] feeds it; the tests feed it by hand.
 */
class SessionRules(
    /** How often [poll] is called. */
    private val pollMs: Long = SessionWatch.POLL_MS,
    /** A clock jump bigger than this means the PC slept. */
    private val jumpMs: Long = SessionWatch.JUMP_MS,
) {
    private var lastWall = Long.MIN_VALUE
    private var lastMono = Long.MIN_VALUE

    /** `WM_WTSSESSION_CHANGE`'s code: locked, logged off, or disconnected (a user switch, a remote session left). */
    fun wts(code: Int): String? = when (code) {
        WTS_SESSION_LOCK, WTS_CONSOLE_DISCONNECT, WTS_REMOTE_DISCONNECT, WTS_SESSION_LOGOFF -> "session"
        else -> null
    }

    /** `WM_POWERBROADCAST`'s code: about to sleep. */
    fun power(code: Int): String? = if (code == PBT_APMSUSPEND) "sleep" else null

    /** `WM_QUERYENDSESSION`: Windows is shutting down or signing out. */
    fun queryEnd(): String = "quit"

    /**
     * The poll: [inputDesktopOpen] false means the input desktop can't be opened (the PC is
     * locked, or another user's or the secure desktop is up); null when that can't be told here.
     * A wall clock that moved more than [jumpMs] apart from the monotonic one, or a poll that
     * came [jumpMs] late, means the PC slept between two polls.
     */
    @Synchronized
    fun poll(inputDesktopOpen: Boolean?, wallMs: Long, monoMs: Long): String? {
        val first = lastMono == Long.MIN_VALUE
        val slept = !first && (abs((wallMs - lastWall) - (monoMs - lastMono)) > jumpMs || monoMs - lastMono > pollMs + jumpMs)
        lastWall = wallMs
        lastMono = monoMs
        return when {
            inputDesktopOpen == false -> "session"
            slept -> "sleep"
            else -> null
        }
    }

    companion object {
        const val WTS_CONSOLE_DISCONNECT = 2
        const val WTS_REMOTE_DISCONNECT = 4
        const val WTS_SESSION_LOGOFF = 6
        const val WTS_SESSION_LOCK = 7
        const val PBT_APMSUSPEND = 4
    }
}

/**
 * ⏱ The PC's own idle timer for an open private area (docs/DESK.md §8.13): the owner's input and
 * private playback the owner watches start it again; [idleMs] without either and it has
 * [expired].
 *
 * Background work (private indexing, a private render, a filmstrip read ahead) never counts
 * (ROADMAP-5 §1.9): its [Use.BACKGROUND] is taken and dropped, so work nobody watches can't keep
 * the private area open.
 */
class IdleTimer(val idleMs: Long, private val now: () -> Long) {
    /** What happened. Only [INPUT] and [PLAYBACK] count. */
    enum class Use {
        /** A key, a click, a move or the wheel. */
        INPUT,
        /** A private video playing on a window the owner can see. */
        PLAYBACK,
        /** A request or a read nobody watches (it carries `X-VB-Bg: 1` to the phone). */
        BACKGROUND,
    }

    @Volatile var lastUse: Long = now(); private set
    fun use(u: Use) { if (u != Use.BACKGROUND) lastUse = now() }
    fun touch() = use(Use.INPUT)
    fun expired(at: Long = now()): Boolean = at - lastUse >= idleMs
}

/**
 * 👁 Watches Windows for a session lock, a user switch, sleep and sign-out, and calls [onLock]
 * with the `/v1/lock` reason (docs/DESK.md §8.13).
 *
 * - [Platform.listen]: Windows' own messages, through a hidden window on its own thread
 *   ([WindowsPlatform]).
 * - The poll every [pollMs], always run alongside it (and alone when listening failed): the input
 *   desktop can't be opened (locked), or the clocks jumped apart (slept).
 *
 * [onLock] may be called on any thread, and more than once for one event.
 */
class SessionWatch(
    private val platform: Platform,
    private val onLock: (String) -> Unit,
    private val pollMs: Long = POLL_MS,
    private val wall: () -> Long = System::currentTimeMillis,
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Where the poll runs every [pollMs]; null for none (the tests then call [pollNow] alone). */
    private val poller: ScheduledExecutorService? = POLLER,
) : SessionWatch.Sink {
    /** What Windows tells (the codes as they come). */
    interface Sink {
        fun wts(code: Int)
        fun power(code: Int)
        fun queryEnd()
    }

    /** The PC's side: messages from Windows, and the input desktop check. */
    interface Platform {
        /** Starts sending Windows' messages to [sink]; false when that can't be done here. */
        fun listen(sink: Sink): Boolean
        /** Whether the input desktop can be opened now; null when that can't be told here. */
        fun inputDesktopOpen(): Boolean?
        fun stop()
    }

    /** Not Windows: nothing to listen to (the clock check still runs). */
    object NoPlatform : Platform {
        override fun listen(sink: Sink) = false
        override fun inputDesktopOpen(): Boolean? = null
        override fun stop() {}
    }

    private val rules = SessionRules(pollMs)
    private var timer: ScheduledFuture<*>? = null
    private var started = false
    /** Whether Windows' messages come in (false: the poll alone). */
    @Volatile var listening = false; private set

    @Synchronized
    fun start() {
        if (started) return
        started = true
        listening = runCatching { platform.listen(this) }.getOrDefault(false)
        timer = poller?.scheduleWithFixedDelay({ pollNow() }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        timer?.cancel(false)
        timer = null
        started = false
        runCatching { platform.stop() }
        listening = false
    }

    /** One poll (the timer's; the tests call it). */
    fun pollNow() {
        val open = runCatching { platform.inputDesktopOpen() }.getOrNull()
        rules.poll(open, wall(), mono())?.let(::fire)
    }

    override fun wts(code: Int) { rules.wts(code)?.let(::fire) }
    override fun power(code: Int) { rules.power(code)?.let(::fire) }
    override fun queryEnd() = fire(rules.queryEnd())

    private fun fire(reason: String) { runCatching { onLock(reason) } }

    companion object {
        const val POLL_MS = 2_000L
        const val JUMP_MS = 15_000L
        private val POLLER = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-session-poll").apply { isDaemon = true } }

        fun forThisPc(): Platform = if (DeskFiles.isWindows) WindowsPlatform() else NoPlatform
    }
}

/**
 * 🪟 Windows' messages for [SessionWatch], through JNA: a hidden window (never shown, titled
 * "VB Desk" like every window) on its own thread, registered with
 * `WTSRegisterSessionNotification(NOTIFY_FOR_THIS_SESSION)`. It's a hidden top-level window
 * rather than a message-only one because message-only windows get no broadcasts, and
 * `WM_POWERBROADCAST` and `WM_QUERYENDSESSION` are broadcasts.
 */
class WindowsPlatform : SessionWatch.Platform {
    @Suppress("FunctionName")
    private interface Desktops : StdCallLibrary {
        fun OpenInputDesktop(dwFlags: Int, fInherit: Boolean, dwDesiredAccess: Int): Pointer?
        fun CloseDesktop(hDesktop: Pointer): Boolean
    }

    private val desktops by lazy { Native.load("user32", Desktops::class.java, W32APIOptions.DEFAULT_OPTIONS) }
    @Volatile private var hwnd: WinDef.HWND? = null
    // Kept reachable while Windows may call it.
    private var proc: WinUser.WindowProc? = null
    private var thread: Thread? = null

    override fun inputDesktopOpen(): Boolean? {
        val h = desktops.OpenInputDesktop(0, false, DESKTOP_SWITCHDESKTOP) ?: return false
        desktops.CloseDesktop(h)
        return true
    }

    override fun listen(sink: SessionWatch.Sink): Boolean {
        val ready = CountDownLatch(1)
        var ok = false
        val t = Thread({
            val u = User32.INSTANCE
            val p = WinUser.WindowProc { w, msg, wParam, lParam ->
                when (msg) {
                    WM_WTSSESSION_CHANGE -> { sink.wts(wParam.toInt()); WinDef.LRESULT(0) }
                    WM_POWERBROADCAST -> { sink.power(wParam.toInt()); WinDef.LRESULT(1) }
                    WM_QUERYENDSESSION -> { sink.queryEnd(); WinDef.LRESULT(1) }
                    WM_DESTROY -> {
                        runCatching { Wtsapi32.INSTANCE.WTSUnRegisterSessionNotification(w) }
                        u.PostQuitMessage(0)
                        WinDef.LRESULT(0)
                    }
                    else -> u.DefWindowProc(w, msg, wParam, lParam)
                }
            }
            proc = p
            val inst = Kernel32.INSTANCE.GetModuleHandle(null)
            val cls = WinUser.WNDCLASSEX().apply { hInstance = inst; lpszClassName = CLASS; lpfnWndProc = p }
            u.RegisterClassEx(cls)
            val w = u.CreateWindowEx(WS_EX_TOOLWINDOW, CLASS, "VB Desk", 0, 0, 0, 0, 0, null, null, inst, null)
            if (w == null) { ready.countDown(); return@Thread }
            hwnd = w
            ok = Wtsapi32.INSTANCE.WTSRegisterSessionNotification(w, Wtsapi32.NOTIFY_FOR_THIS_SESSION)
            ready.countDown()
            val m = WinUser.MSG()
            while (u.GetMessage(m, null, 0, 0) > 0) {
                u.TranslateMessage(m)
                u.DispatchMessage(m)
            }
        }, "vbdesk-session").apply { isDaemon = true }
        thread = t
        t.start()
        ready.await(3, TimeUnit.SECONDS)
        return ok
    }

    override fun stop() {
        hwnd?.let { User32.INSTANCE.PostMessage(it, WM_CLOSE, WinDef.WPARAM(0), WinDef.LPARAM(0)) }
        hwnd = null
    }

    private companion object {
        const val CLASS = "VBDeskSessionWatch"
        const val WM_DESTROY = 0x0002
        const val WM_CLOSE = 0x0010
        const val WM_QUERYENDSESSION = 0x0011
        const val WM_POWERBROADCAST = 0x0218
        const val WM_WTSSESSION_CHANGE = 0x02B1
        const val WS_EX_TOOLWINDOW = 0x00000080
        const val DESKTOP_SWITCHDESKTOP = 0x0100
    }
}
