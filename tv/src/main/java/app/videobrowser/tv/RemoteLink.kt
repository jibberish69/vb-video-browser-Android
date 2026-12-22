package app.videobrowser.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A screen playing what the phone asked for ([RemoteLink]). Main thread. */
interface RemoteScreen {
    fun control(c: RemoteCommand.Ctl)
    /** The players now: what the phone is told. */
    fun remoteTiles(): List<RemoteTile>
    /** The phone stopped it, or plays something else: leave. */
    fun closeRemote()
}

/** One "Play on TV" while it lasts, in memory only. Main thread. */
class RemoteSession(val play: RemoteCommand.Play) {
    val id: String get() = play.session
    /** It holds a private item, so its screen is a private one and closes with the private area. */
    var isPrivate = false
        internal set
    /** How many tiles now: the phone, or up and down on the TV's own remote, change it. */
    var tiles = play.tiles
    var paused = false
    /** Where each item was (by its place in the phone's list) when the players were last let go: picked up when they are built again. */
    var resume: Map<Int, Long> = emptyMap()
    internal var screen: RemoteScreen? = null
    /** What the phone asked before the screen was up. */
    internal val waiting = ArrayList<RemoteCommand.Ctl>()

    /** Remembers where [now] are and whether they all wait, for the players built next. */
    fun remember(now: List<RemoteTile>) {
        if (now.isEmpty()) return
        resume = now.associate { it.state().let { s -> s.item to s.posMs } }
        paused = now.none { it.player.playWhenReady }
    }
}

/**
 * 📱 The phone as the TV's remote (docs/ROADMAP-5.md §12). The phone is the only server, so while
 * a VB TV screen is in front this keeps one long poll open on `GET /v1/events`, which the phone
 * answers the moment there is a command, and tells the phone how it goes with
 * `POST /v1/remote/state`: at every change and every [BEAT_MS], at most 5 a second.
 *
 * - It polls only while VB TV is in front ([TvSession.addFrontListener]) and only a phone whose
 *   hello has `events` and `remote`. When VB TV leaves, the wait is hung up, so the phone soon
 *   stops listing this TV; a command that waits there meanwhile runs out on the phone (30 s).
 * - A phone that says it doesn't know this TV or offers no remote is asked again every [restMs]: it
 *   says so too while only its store PC may use it (§1.6.3), and nobody touches the TV when that ends.
 * - A control or a stop for a session this TV isn't playing is ignored.
 * - Items are looked up in the libraries this TV holds. Private ones are known only while the
 *   private area is open, and play in a private screen that closes with it; the phone then hears
 *   `idle`. An unknown one is `error: missing`, and the libraries are read again: if it is there
 *   now, it plays. A private one also stops when VB TV isn't in front, as the phone's `remote.stop`
 *   (sent when the phone's own private area locks) couldn't reach it there.
 * - Both requests are marked background: neither the wait nor the state keeps a private scope
 *   open. A control from the phone is the owner's own doing, as a key on the TV's remote is.
 *
 * Nothing of it is logged or written anywhere.
 */
@SuppressLint("StaticFieldLeak") // Only the application's context, which lives as long as this does.
object RemoteLink {
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var front = false
    private var poll: Poll? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** What the phone plays on this TV now; null when nothing. Main thread. */
    var session: RemoteSession? = null
        private set

    /** The phone's wait is open: "Play on TV" on the phone finds this TV. Main thread. */
    var ready = false
        private set(value) {
            if (field == value) return
            field = value
            tell()
        }

    private val onFront: (Boolean) -> Unit = { now ->
        front = now
        if (now) startPoll()
        else {
            stopPoll()
            // Something covers it (the TV's system panel): the phone's lock could no longer stop a private one.
            session?.takeIf { it.isPrivate && it.screen != null }?.let(::end)
        }
    }

    /** From every screen that may be in front with a phone paired. Doing it again is harmless. */
    fun attach(context: Context) {
        app = context.applicationContext
        TvSession.addFrontListener(onFront)
        // Front already, but with a phone just paired.
        if (front && poll?.link !== TvSession.link) startPoll()
    }

    /** [l] hears that [ready] changed or that a library was read again, on the main thread. */
    fun addListener(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun tell() = listeners.forEach { runCatching { it() } }

    /* ---------- 📬 the wait ---------- */

    private fun startPoll() {
        val link = TvSession.link ?: return
        poll?.let { if (it.link === link && it.isAlive && !it.stopped) return }
        val old = poll
        stopPoll()
        // The same phone: go on after the last event handled, so nothing is done twice.
        poll = Poll(link, old?.takeIf { it.link === link }).also { it.start() }
    }

    private fun stopPoll() {
        poll?.quit()
        ready = false
    }

    private class Poll(val link: PhoneLink, before: Poll?) : Thread("vbtv-remote") {
        @Volatile var stopped = false
            private set
        @Volatile private var hold: PhoneLink.Hold? = null
        private var run: String = before?.run.orEmpty()
        private var after: Long = before?.after ?: 0
        /** The phone turned this TV away: what it offered before no longer counts. */
        private var turnedAway = false

        init { isDaemon = true }

        fun quit() {
            // Either an answer is handled whole before this, or not at all (the phone sends it again).
            synchronized(this) { stopped = true }
            interrupt()
            // Hanging up may write to the socket: never on the main thread.
            hold?.let { h -> Thread({ h.hangUp() }, "vbtv-hangup").apply { isDaemon = true }.start() }
        }

        private fun live() = !stopped && TvSession.link === link

        private fun ready(now: Boolean) { main.post { if (poll === this && (!now || live())) RemoteLink.ready = now } }

        override fun run() {
            var wait = RETRY_MS
            while (live()) {
                try {
                    if (!offered()) { rest(); continue }
                    val began = System.nanoTime()
                    val h = PhoneLink.Hold { ready(true) }
                    hold = h
                    if (!live()) break
                    val a = link.request("GET", "$EVENTS?run=$run&after=$after", readTimeoutMs = PhoneLink.CHANGES_READ_MS,
                        maxBytes = MAX_EVENTS, longWait = true, background = true, hold = h)
                    if (!live()) break
                    if (a.status == 401 || a.status == 404) { turnedAway = true; rest(a.retryAfterS * 1000); continue }
                    if (!a.ok) throw Busy(a.retryAfterS * 1000)
                    val n = handle(JSONObject(a.text))
                    wait = RETRY_MS
                    // An empty answer at once (another wait of this TV's took over): don't spin on it.
                    if (n == 0 && System.nanoTime() - began < QUICK_MS * 1_000_000) sleep(QUICK_MS)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    try {
                        // hello itself was refused.
                        if (e is PhoneLink.PhoneError) { rest(); continue }
                        ready(false)
                        sleep(maxOf(wait, (e as? Busy)?.ms ?: 0))
                    } catch (_: InterruptedException) { break }
                    wait = (wait * 2).coerceAtMost(RETRY_MAX_MS)
                }
            }
            ready(false)
        }

        /** Not now, says the phone: ask again after [restMs], or [atLeast] when that is longer. */
        private fun rest(atLeast: Long = 0) {
            ready(false)
            sleep(maxOf(restMs, atLeast))
        }

        /** Whether the phone has both features; asked again when it didn't, as VB Player may have been updated since. */
        private fun offered(): Boolean {
            fun has(f: List<String>?) = f != null && "events" in f && "remote" in f
            if (!turnedAway && has(TvSession.features)) return true
            val h = link.hello()
            // An unpaired hello names no features: that isn't what the phone offers this TV.
            if (!h.paired) return false
            if (live()) TvSession.features = h.features
            turnedAway = false
            return has(h.features)
        }

        @Synchronized private fun handle(o: JSONObject): Int {
            if (!live()) return 0
            val events = o.getJSONArray("events")
            val newRun = o.getString("run")
            val next = o.getLong("next")
            val commands = (0 until events.length()).mapNotNull { i ->
                events.optJSONObject(i)?.let { e -> e.optJSONObject("body")?.let { RemoteCommand.parse(e.optString("type"), it) } }
            }
            run = newRun
            after = next
            if (commands.isNotEmpty()) main.post { if (TvSession.link === link) commands.forEach(RemoteLink::take) }
            return events.length()
        }
    }

    private class Busy(val ms: Long) : IOException("busy")

    /* ---------- ▶ what the phone asked ---------- */

    /** Does [c]. Main thread. */
    internal fun take(c: RemoteCommand) {
        when (c) {
            is RemoteCommand.Play -> {
                val old = session
                val s = RemoteSession(c)
                session = s
                find(s, old?.screen, fetched = false)
            }
            is RemoteCommand.Ctl -> {
                val s = session?.takeIf { it.id == c.session } ?: return
                if (s.isPrivate) TvSession.touchPrivate()
                val screen = s.screen
                if (screen != null) screen.control(c) else s.waiting += c
            }
            is RemoteCommand.Stop -> session?.takeIf { it.id == c.session }?.let { end(it) }
        }
    }

    /** What this TV knows of [mid], in either area it may show now. */
    fun video(mid: String): TvVideo? = TvSession.libraryOf(true)?.video(mid) ?: TvSession.library?.video(mid)

    /** Looks [s]'s items up and opens its screen; [old] is the one it replaces. */
    private fun find(s: RemoteSession, old: RemoteScreen?, fetched: Boolean) {
        val area = TvSession.privateArea
        when {
            known(s) -> open(s, old)
            // A library that hasn't come yet isn't one that lacks the video: read it first.
            !fetched && (TvSession.library == null || (area != null && area.library == null)) ->
                fetch(onlyMissing = true) { if (session === s) find(s, old, fetched = true) else old?.closeRemote() }
            else -> {
                old?.closeRemote()
                report(RemoteState(s.id, RemoteState.ERROR, s.play.wall, error = RemoteState.MISSING))
                // An item newer than the library here plays after all, unless the phone moved on.
                fetch(onlyMissing = false) {
                    tell()
                    if (session === s) { if (known(s)) open(s, null) else session = null }
                }
            }
        }
    }

    /**
     * Whether this TV knows every item of [s] now; a private one among them makes it a private
     * session. While the private area is open but its library hasn't come, nothing is known: the
     * public library here may be older than the video's move to the private area.
     */
    private fun known(s: RemoteSession): Boolean {
        TvSession.privateArea?.let { if (it.library == null) return false }
        val mids = s.play.items.map { it.mid }.toSet()
        val secret = TvSession.libraryOf(true)?.videos.orEmpty().mapTo(HashSet()) { it.mid }
        s.isPrivate = mids.any { it in secret }
        return TvSession.library?.videos.orEmpty().mapTo(HashSet(secret)) { it.mid }.containsAll(mids)
    }

    private fun fetch(onlyMissing: Boolean, then: () -> Unit) {
        Thread({
            if (!onlyMissing || TvSession.library == null) runCatching { TvSession.refresh() }
            // The phone's news, not a key here: a background read (docs/ROADMAP-5.md §1.9).
            val area = TvSession.privateArea
            if (area != null && (!onlyMissing || area.library == null)) runCatching { TvSession.refreshPrivate(background = true) }
            main.post(then)
        }, "vbtv-remote-lib").apply { isDaemon = true }.start()
    }

    private fun open(s: RemoteSession, old: RemoteScreen?) {
        val c = app
        // VB TV left the screen meanwhile: Android wouldn't show it, and nothing may start unseen.
        if (c == null || !TvSession.onScreen) { end(s); old?.closeRemote(); return }
        c.startActivity(
            Intent(c, if (s.play.wall) WallActivity::class.java else PlayerActivity::class.java)
                .putExtra(SESSION, s.id).putExtra(HomeActivity.PRIVATE, s.isPrivate)
                // Within VB TV: not the user leaving, so the private area stays open.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        )
        old?.closeRemote()
    }

    /** The session a screen was opened for, or null when it ended meanwhile (the screen closes). */
    fun join(id: String): RemoteSession? = session?.takeIf { it.id == id }

    /** [screen] plays [s] now: what the phone asked meanwhile is done, and the phone hears how it goes. */
    fun opened(s: RemoteSession, screen: RemoteScreen) {
        if (session !== s) { screen.closeRemote(); return }
        s.screen = screen
        val waiting = s.waiting.toList()
        s.waiting.clear()
        waiting.forEach { screen.control(it) }
        changed(s)
        main.removeCallbacks(beat)
        main.postDelayed(beat, BEAT_MS)
    }

    /** [screen] is made again (a change of configuration): the session waits for the next one. */
    fun paused(s: RemoteSession, screen: RemoteScreen) { if (s.screen === screen) s.screen = null }

    /** [s] is over (stopped, played through, closed on the TV, locked): the phone hears `idle` once. */
    fun end(s: RemoteSession) {
        if (session !== s) return
        session = null
        main.removeCallbacks(beat)
        val screen = s.screen
        s.screen = null
        report(RemoteState(s.id, RemoteState.IDLE, s.play.wall))
        screen?.closeRemote()
    }

    /** Something of [s] changed: the phone hears it. */
    fun changed(s: RemoteSession) {
        val tiles = s.takeIf { session === it }?.screen?.remoteTiles()?.ifEmpty { null } ?: return
        val states = tiles.map { it.state() }
        val failed = tiles.all { it.error.isNotEmpty() }
        report(RemoteState(
            s.id,
            when {
                failed -> RemoteState.ERROR
                tiles.any { it.error.isEmpty() && it.player.playWhenReady } -> RemoteState.PLAYING
                else -> RemoteState.PAUSED
            },
            s.play.wall, states, if (failed) tiles.first().error else "",
        ))
    }

    /** Every [BEAT_MS] while a session lasts, paused too: the phone takes 6 s of silence for a TV that is gone. */
    private val beat = object : Runnable {
        override fun run() {
            val s = session ?: return
            changed(s)
            main.postDelayed(this, BEAT_MS)
        }
    }

    /* ---------- 📤 the state ---------- */

    private class Outgoing(val link: PhoneLink, val state: RemoteState, val tries: Int)

    private val sender = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbtv-remote-state").apply { isDaemon = true } }
    /** The newest state not sent yet: an older one is never worth sending. */
    private var next: Outgoing? = null
    private var planned = false
    private var sentAt = 0L

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun report(state: RemoteState) { TvSession.link?.let { offer(Outgoing(it, state, 0), 0) } }

    private fun offer(o: Outgoing, notBefore: Long) = synchronized(sender) {
        // Tried again only while nothing newer waits.
        if (o.tries > 0 && next != null) return@synchronized
        next = o
        if (planned) return@synchronized
        planned = true
        sender.schedule({ send() }, maxOf(notBefore, if (sentAt == 0L) 0 else sentAt + GAP_MS - nowMs()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        Unit
    }

    private fun send() {
        val o = synchronized(sender) {
            planned = false
            sentAt = nowMs()
            next.also { next = null }
        } ?: return
        if (TvSession.link !== o.link) return
        val a = runCatching { o.link.request("POST", STATE, o.state.json(), readTimeoutMs = 10_000, background = true) }.getOrNull()
        val again = a == null || a.status == 429 || a.status >= 500
        // Any other state is followed by a newer one within 2 s, except when the phone only asked for patience.
        if (again && (o.state.last || a?.status == 429) && o.tries < TRIES) offer(Outgoing(o.link, o.state, o.tries + 1), maxOf(1000, (a?.retryAfterS ?: 0) * 1000))
    }

    /** For tests: nothing playing, nothing asked, as when VB TV starts. */
    internal fun reset() {
        TvSession.removeFrontListener(onFront)
        front = false
        stopPoll()
        poll = null
        main.removeCallbacks(beat)
        session = null
        listeners.clear()
        synchronized(sender) { next = null }
    }

    /** An extra: the session a player or wall was opened for. */
    const val SESSION = "remote_session"
    private const val EVENTS = "/v1/events"
    private const val STATE = "/v1/remote/state"
    private const val MAX_EVENTS = 4 * 1024 * 1024
    /** How often the phone hears where the players are. */
    const val BEAT_MS = 2000L
    /** Between two states: a little over a fifth of a second, so the phone never counts more than 5 in one. */
    const val GAP_MS = 250L
    private const val TRIES = 3
    private const val QUICK_MS = 500L
    private const val RETRY_MS = 1000L
    private const val RETRY_MAX_MS = 10_000L
    /** How long until a phone that doesn't offer the remote, or doesn't know this TV, is asked again. Tests shorten it. */
    @Volatile internal var restMs = 30_000L
}
