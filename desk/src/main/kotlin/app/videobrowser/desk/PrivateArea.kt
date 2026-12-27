package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.videobrowser.desk.secure.CaptureGuard
import app.videobrowser.desk.secure.IdleTimer
import app.videobrowser.desk.secure.PinPad
import app.videobrowser.player.desk.DeskMath
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/** Players made for a screen, stopped by whoever owns that screen's content. */
interface Players {
    fun register(t: VlcTile)
    fun unregister(t: VlcTile)
}

/**
 * 🔒 The private area on the PC (docs/DESK.md §8.7 to §8.13): the PIN pad, the wait for the tap
 * on the phone, and, once open, the private library in a [PrivateMirror] (memory only).
 *
 * The PC can't tell the real PIN from the decoy one, and never tries: both come back as
 * [PhoneClient.Unlock.Open], and an empty private area looks the same whichever it is.
 *
 * **Every way it locks** ends in [wipe], in this order: every private player is stopped and
 * released, the private views close, the pictures' bytes are zeroed, the mirror is let go, and
 * capture blocking is lifted. Then, unless the phone started it, `POST /v1/lock` with the reason
 * (best effort; kept for the next time the phone answers when it can't be reached now):
 * - the 🔒 Lock button (`user`), the PC's own idle timer (`idle`), the 2 h cap (`idle`, counted
 *   on this PC's monotonic clock from the 200, never by comparing its wall clock with the phone's);
 * - Windows locked, a user switch, sleep or sign-out ([lockFromAnyThread], from SessionWatch);
 * - quitting, forgetting the phone, a new address ([dropClient]);
 * - the phone: `locked:true` from `/v1/changes`, a 404 on a private route, or the phone gone
 *   (two failed long polls in a row; then `stopped`).
 *
 * Its state is read and changed on the window's thread ([scope]'s); network work runs on [io].
 *
 * **Work nobody watches** (ROADMAP-5 §1.9) gets the scope's [privateClient] and reads with
 * `background = true`, or through [links]: its requests carry `X-VB-Bg: 1`, and neither the
 * phone's idle timer nor this PC's counts them. Only the owner's input and private playback on a
 * window the owner can see ([watching]) keep the area open. What such work keeps goes in a slot
 * of the [mirror] ([PrivateMirror.slot]), so the wipe takes it too.
 */
class PrivateArea(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val client: () -> PhoneClient?,
    /** What the phone's hello says it serves. */
    private val features: () -> List<String>,
    /** The public rev the PC holds, for `/v1/changes`. */
    private val publicRev: () -> String,
    /** The public library changed on the phone: read it again. */
    private val publicChanged: () -> Unit,
    val guard: CaptureGuard,
    private val decode: (ByteArray) -> ImageBitmap? = PrivateMirror::decodeJpeg,
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
    /** libVLC's cover-art cache, blocked while private media may play (null: left alone). */
    private val art: VlcArtCache? = null,
    /** How long a scope may stay open here at most (the phone's own cap is the same). */
    private val capMs: Long = DeskMath.SCOPE_CAP_MS,
    /** How often the idle timer and the cap are looked at (shorter in tests). */
    private val tickMs: Long = TICK_MS,
) : Players {
    enum class Step { LOCKED, PAD, WAITING, OPEN }
    enum class Tab { VIDEOS, CLIPS, WALL, JOBS }

    var step by mutableStateOf(Step.LOCKED); private set
    /** What to tell the user (on the locked screen or above the pad), null for nothing. */
    var message by mutableStateOf<String?>(null); private set
    /** While waiting: when the phone stops waiting for the tap (on [mono]'s clock). */
    var waitingUntil by mutableStateOf(0L); private set
    /** The pad takes no PIN before this ([mono]'s clock), after a 429 or a wrong PIN with a wait. */
    var padBlockedUntil by mutableStateOf(0L); private set
    /** The private library and pictures while open; null otherwise. */
    var mirror by mutableStateOf<PrivateMirror?>(null); private set
    var playing by mutableStateOf<DeskVideo?>(null)
    /** 🎭 What is on here besides the lists; cleared on every lock. */
    val stage = Stage()
    var tab by mutableStateOf(Tab.VIDEOS)
    /** Windows refused to keep these windows out of screen captures (the banner shows). */
    var captureNotBlocked by mutableStateOf(false); private set
    /**
     * Whether the owner can see the window (not minimized). Private playback counts as use only
     * then: a video left playing in a minimized window doesn't keep the area open.
     */
    @Volatile var watching = true
    /** Whether a private player is playing now (the tests stand in for libVLC). */
    internal var playbackSeen: () -> Boolean = { tiles.any { it.isPlaying } }

    val pad = PinPad()
    private var gen = 0
    /** How many PINs were sent; a queued `/v1/lock` belongs to the try it was queued under. */
    @Volatile private var tries = 0
    /** When this open scope ends here whatever happens ([mono]'s clock). */
    private var capAt = Long.MAX_VALUE
    private var unlockJob: Job? = null
    private var watchJob: Job? = null
    private var tickJob: Job? = null
    private val tiles = LinkedHashSet<VlcTile>()
    private var idle: IdleTimer? = null
    /** The private routes for the scope open now. */
    @Volatile private var current: PrivateClient? = null
    /** The scope's own loopback links (opaque, background reads), made on first use. */
    private var scopeLinks: LoopbackProxy? = null
    private val linksLock = Any()
    /** A lock the owner started, waiting for the slots to send what they owe. */
    private var ownerLock: Job? = null
    /** When the phone last counted this PC's private use (a library answer, a picture, a read). */
    @Volatile private var phoneUsedAt = 0L
    /**
     * A `/v1/lock` that couldn't be sent, and the try ([tries]) it was meant for: sent the next
     * time the phone answers ([flushLock]), or before the next PIN goes ([submit]). Once another
     * PIN has been sent it's never sent on its own: it would end that newer scope on the phone.
     */
    private class Unsent(val reason: String, val tryNo: Int)
    private val unsent = AtomicReference<Unsent?>(null)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val pictureIo = io.limitedParallelism(2)
    /** Where every `/v1/lock` goes, one after another, and the next `/v1/unlock` waits its turn. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val lockLane = io.limitedParallelism(1)

    val isOpen: Boolean get() = step == Step.OPEN
    /** Open, or waiting for the tap: a lock then has something to end on the phone. */
    private val holding: Boolean get() = step == Step.OPEN || step == Step.WAITING

    /** The phone serves the private area (and its long poll). */
    val supported: Boolean get() = features().containsAll(NEEDED)

    /* ---------- unlocking ---------- */

    /** 🔒 Unlock: the pad. */
    fun openPad() {
        if (step != Step.LOCKED) return
        if (client() == null) { message = "Not connected to the phone."; return }
        if (!supported) { message = UPDATE; return }
        pad.clear()
        message = null
        step = Step.PAD
    }

    /** Cancel on the pad. */
    fun cancelPad() {
        if (step != Step.PAD) return
        pad.clear()
        message = null
        step = Step.LOCKED
    }

    /** OK on the pad: the PIN goes to the phone, and the PC waits for the tap there. */
    fun submit() {
        if (step != Step.PAD || mono() < padBlockedUntil) return
        val c = client() ?: return
        val pin = pad.take() ?: return
        val g = ++gen
        val t = ++tries
        message = null
        waitingUntil = mono() + DeskMath.CONFIRM_MS
        step = Step.WAITING
        unlockJob = scope.launch {
            // unlock zeroes the PIN; so does this, should the request never start (a quit meanwhile).
            val a = try {
                // A lock still owed to the phone goes first (and any still on its way arrives
                // first): it was meant for the scope before this one, and must never end this one.
                withContext(lockLane) { flushLockNow(c) }
                withContext(io) { c.unlock(pin) }
            } finally { pin.fill('\u0000') }
            if (g != gen || client() !== c || step != Step.WAITING) {
                // Cancelled meanwhile: a scope that opened anyway is ended at once.
                if (a is PhoneClient.Unlock.Open) sendLock(c, "cancel", t)
                return@launch
            }
            answer(c, a)
        }
    }

    /** Cancel while waiting for the tap: the phone stops waiting too (`/v1/lock` cancel). */
    fun cancelWait() {
        if (step != Step.WAITING) return
        gen++
        step = Step.LOCKED
        message = null
        client()?.let { sendLock(it, "cancel") }
    }

    private fun answer(c: PhoneClient, a: PhoneClient.Unlock) {
        when (a) {
            is PhoneClient.Unlock.Open -> open(c, a)
            is PhoneClient.Unlock.WrongPin -> {
                step = Step.PAD
                if (a.retryS > 0) {
                    padBlockedUntil = mono() + a.retryS * 1000
                    message = "Wrong PIN. Try again in ${a.retryS} s"
                } else message = "Wrong PIN"
            }
            is PhoneClient.Unlock.TooMany -> {
                step = Step.PAD
                padBlockedUntil = mono() + a.retryS * 1000
                message = "Too many tries. Try again in ${a.retryS} s"
            }
            PhoneClient.Unlock.NotConfirmed -> locked("Not allowed on the phone")
            PhoneClient.Unlock.Pending -> locked("Answer the request on your phone first")
            PhoneClient.Unlock.Update -> locked(UPDATE)
            PhoneClient.Unlock.NotPaired -> locked("The phone doesn't know this PC any more. Pair again.")
            PhoneClient.Unlock.TryAgain -> locked("Try again")
            PhoneClient.Unlock.NoAnswer -> {
                locked("No answer from the phone")
                // The phone may still be waiting (or have opened): end it once it can be reached.
                sendLock(c, "cancel")
            }
        }
    }

    private fun locked(text: String) {
        step = Step.LOCKED
        message = text
    }

    /** 200: capture is blocked first, then the private views open and the library is read. */
    private fun open(c: PhoneClient, a: PhoneClient.Unlock.Open) {
        captureNotBlocked = guard.protect() == CaptureGuard.Level.NONE
        val idleMs = if (a.idleMs <= 0) DeskMath.MIN_IDLE_MS else a.idleMs.coerceAtMost(DeskMath.SCOPE_CAP_MS)
        // Before any private media can play: libVLC can't cache a private cover from now on.
        art?.block()
        val m = PrivateMirror(a.until, idleMs, decode)
        idle = IdleTimer(idleMs, mono)
        phoneUsedAt = mono()
        // The phone's `until` is its own wall clock: compared with this PC's, any skew between
        // the two would move the cap. The phone keeps its own 2 h cap.
        capAt = mono() + capMs
        mirror = m
        current = clientFor(c, m)
        message = null
        tab = Tab.VIDEOS
        step = Step.OPEN
        watchJob = scope.launch { fetch(c, m); watch(c, m) }
        tickJob = scope.launch { while (isActive && mirror === m) { delay(tickMs); tick(c, m) } }
    }

    /* ---------- while open ---------- */

    /** User input on the window (any key, click or move): the PC's idle timer starts again. */
    fun touch() { if (step == Step.OPEN) idle?.touch() }

    private fun tick(c: PhoneClient, m: PrivateMirror) {
        if (mirror !== m) return
        val t = idle ?: return
        // Playback counts only on a window the owner can see; background reads never do.
        if (watching && playbackSeen()) t.use(IdleTimer.Use.PLAYBACK)
        val now = mono()
        if (t.expired(now) || now >= capAt) return lock("idle")
        // In use here but not lately on the phone (only cached things were looked at): a cheap
        // 304 keeps the phone's idle timer in step with this one.
        if (t.lastUse > phoneUsedAt && now - phoneUsedAt >= m.idleMs / 2) {
            phoneUsedAt = now
            scope.launch { fetch(c, m) }
        }
    }

    /** Reads the private library (an unchanged one costs a 304). A 404 means the scope ended. */
    private suspend fun fetch(c: PhoneClient, m: PrivateMirror) {
        val r = withContext(io) { runCatching { c.privateLibrary(m.rev.ifEmpty { null }) } }
        if (mirror !== m) return
        r.onSuccess { a ->
            when (a) {
                is PhoneClient.PrivateAnswer.Changed -> { m.library = a.library; phoneUsedAt = mono() }
                PhoneClient.PrivateAnswer.Same -> phoneUsedAt = mono()
                PhoneClient.PrivateAnswer.Gone -> wipe()
            }
        }
    }

    /**
     * `/v1/changes` while open: `locked:true` wipes at once, a new private rev is read, a new
     * public rev reads the public library again. Two failed polls in a row (the phone left the
     * Wi-Fi, went off, ...) lock with `stopped`.
     */
    private suspend fun watch(c: PhoneClient, m: PrivateMirror) {
        var failures = 0
        while (scope.isActive && mirror === m) {
            val t0 = mono()
            val r = withContext(io) { runCatching { c.changes(publicRev(), m.rev, open = true) } }
            if (mirror !== m) return
            val ch = r.getOrElse { e ->
                when {
                    e is PhoneClient.PhoneError && (e.status == 503 || e.status == 429) -> { delay(5_000); null }
                    e is PhoneClient.PhoneError -> { wipe(); return }
                    else -> {
                        failures++
                        if (failures >= 2) { lock("stopped"); return }
                        delay(500)
                        null
                    }
                }
            } ?: continue
            failures = 0
            if (ch.locked) { wipe(); return }
            if (ch.privateRev != m.rev) fetch(c, m)
            if (mirror !== m) return
            if (ch.rev != publicRev()) publicChanged()
            // An answer that came at once: not straight back to the phone.
            if (mono() - t0 < MIN_POLL_MS) delay(MIN_POLL_MS)
        }
    }

    /** [mid]'s picture (at [atMs]; -1: its own), from the mirror or the phone (2 at a time). A 404 means the scope ended. */
    suspend fun picture(mid: String, atMs: Long = -1): ImageBitmap? {
        val m = mirror ?: return null
        val c = client() ?: return null
        val key = if (atMs < 0) mid else "$mid@$atMs"
        m.image(key)?.let { return it }
        var gone = false
        val img = withContext(pictureIo) {
            if (!m.alive) return@withContext null
            val b = try { c.privateThumb(mid, atMs = atMs) } catch (e: PhoneClient.ScopeGone) { gone = true; null } catch (e: Exception) { null }
            b?.let { phoneUsedAt = mono(); m.put(key, it) }
        }
        if (gone && mirror === m) wipe()
        return if (mirror === m) img else null
    }

    /**
     * Where the private players read from: the phone through [c], but only while [m] is alive.
     * After the wipe, every read fails here, before anything reaches the phone; a 404 from the
     * phone wipes. Each read counts as use on the phone (the owner is watching).
     */
    fun upstream(c: PhoneClient, m: PrivateMirror): LoopbackProxy.Upstream = clientFor(c, m).playback

    /** The private routes for [m]'s scope through [c]. */
    private fun clientFor(c: PhoneClient, m: PrivateMirror) = PrivateClient(
        c, m,
        used = { phoneUsedAt = mono() },
        gone = { scope.launch { if (mirror === m) wipe() } },
    )

    /**
     * 🔒 The private routes of the scope open now, for features working in the private area
     * (null when it isn't open). Dead once the area locks: every call then fails before it
     * reaches the phone. Callable from any thread.
     */
    fun privateClient(): PrivateClient? = current?.takeIf { it.alive }

    /**
     * 🔁 Loopback links for private media read by tools nobody watches (ffmpeg, ROADMAP-5 §1.8):
     * `…/<token>/<id>` from [LoopbackProxy.alias], never a mid, read with `X-VB-Bg: 1`. Made for
     * this scope alone, on first use, and closed by the wipe (every link dies, every connection is
     * cut). Never for the private player, which reads through callbacks (docs/DESK.md §8.13).
     * Null when the area isn't open. Callable from any thread.
     */
    fun links(): LoopbackProxy? {
        val pc = privateClient() ?: return null
        synchronized(linksLock) {
            if (current !== pc || !pc.alive) return null
            scopeLinks?.let { return it }
            val l = LoopbackProxy(pc.background, opaque = true)
            l.start()
            scopeLinks = l
            // A wipe that came meanwhile: the new links go at once.
            if (!pc.alive) { closeLinks(); return null }
            return l
        }
    }

    /** 🙋 What this open area asks of the phone about its files; null once it has locked. */
    fun asks(): PhoneAsk? {
        val m = mirror ?: return null
        m.peek(ASKS)?.let { return it }
        val pc = privateClient()?.takeIf { it.mirror === m } ?: return null
        return m.slot(ASKS) {
            PhoneAsk(
                scope, io, DeskLibrary.PRIVATE,
                // Asking counts as use, looking how it stands doesn't. A request the phone has forgotten isn't a lock.
                call = { method, path, body -> pc.call(method, path, body, background = method == "GET", timeoutMs = 10_000, goneOn404 = path == PhoneAsk.PATH) },
                first = { app.videobrowser.desk.clip.PrivateMarks.of(this)?.queue?.sendAll() },
                changed = { scope.launch { client()?.let { c -> if (mirror === m) fetch(c, m) }; publicChanged() } },
            )
        }
    }

    private fun closeLinks() {
        val l = synchronized(linksLock) { scopeLinks.also { scopeLinks = null } }
        l?.close()
    }

    override fun register(t: VlcTile) { if (mirror == null) t.close() else tiles += t }
    override fun unregister(t: VlcTile) { tiles -= t; t.close() }

    /* ---------- locking ---------- */

    /** 🔒 Locks here and tells the phone [reason], when anything was open or waiting. */
    fun lock(reason: String) {
        val c = client()
        val had = holding
        if (step == Step.PAD) cancelPad()
        if (!had) return
        wipe()
        c?.let { sendLock(it, reason) }
    }

    /**
     * 🔒 The owner's own lock (the Lock button, Ctrl+L): what the mirror's slots still owe the
     * phone (queued clip changes, ROADMAP-5 §4.5) goes first, for at most [FLUSH_MS], then [lock]
     * with `user`. With nothing owed it locks at once. Any other lock meanwhile wins.
     *
     * The area locks at [FLUSH_MS] even while a flush is stuck in a blocking call (a phone that
     * doesn't answer): the lock waits for the flush's job, never for the flush itself. That flush
     * may then still be running when the slots are wiped; whatever it gets back afterwards is
     * dropped ([PrivateClient] refuses every answer once the mirror is dead).
     */
    fun lockByOwner() {
        // Where the open videos are goes with the changes still owed.
        if (step == Step.OPEN) stage.leaveNow()
        val m = mirror
        val owed = m?.flushables().orEmpty()
        if (m == null || owed.isEmpty() || step != Step.OPEN) return lock("user")
        if (ownerLock?.isActive == true) return
        ownerLock = scope.launch {
            // Its own job on io (a child, so any other lock cancels it too): join() can be
            // cancelled at FLUSH_MS, a blocking send can't.
            val sending = launch(io) {
                for (f in owed) {
                    if (!isActive || !m.alive) break
                    try { f.flush() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
            }
            withTimeoutOrNull(FLUSH_MS) { sending.join() }
            sending.cancel()
            if (mirror === m) lock("user")
        }
    }

    /**
     * Ctrl+L on the window: the owner's lock ([lockByOwner]) while the area is open. True when
     * it locked (the key is used up); false when there was nothing to lock.
     */
    fun lockKey(): Boolean {
        if (!isOpen) return false
        lockByOwner()
        return true
    }

    /** [lock], from any thread (Windows' messages, the poll). */
    fun lockFromAnyThread(reason: String) { scope.launch { lock(reason) } }

    /**
     * The client is about to go (quit, forget, a new address): wipe, and tell the phone right
     * now, waiting a moment for it, since the client won't be there later.
     */
    fun dropClient(c: PhoneClient, reason: String) {
        if (step == Step.PAD) cancelPad()
        if (holding) {
            wipe()
            unsent.set(null)
            // One short try, off the window's thread; the window waits for it at most
            // LOCK_WAIT_MS, and the client is closed right after (which cuts it).
            val t = Thread({ runCatching { c.lock(reason, timeoutMs = LOCK_WAIT_MS, tries = 1) } }, "vbdesk-lock")
            t.isDaemon = true
            t.start()
            runCatching { t.join(LOCK_WAIT_MS) }
        }
    }

    /**
     * The phone answered again: a lock that couldn't be sent before goes now, unless another PIN
     * has been sent since (then it's dropped: it would end that newer scope).
     */
    fun flushLock(c: PhoneClient) {
        val u = unsent.get() ?: return
        if (u.tryNo != tries) { unsent.compareAndSet(u, null); return }
        scope.launch(lockLane) {
            val now = unsent.get() ?: return@launch
            if (now.tryNo != tries) { unsent.compareAndSet(now, null); return@launch }
            if (!unsent.compareAndSet(now, null)) return@launch
            if (!runCatching { c.lock(now.reason) }.getOrDefault(false)) unsent.compareAndSet(null, now)
        }
    }

    /** On [lockLane], before a new `/v1/unlock`: whatever is owed goes now, once (dropped if it fails). */
    private fun flushLockNow(c: PhoneClient) {
        val u = unsent.getAndSet(null) ?: return
        runCatching { c.lock(u.reason) }
    }

    /** `/v1/lock` [reason] for try [tryNo] (the current one unless said), kept if it can't be sent. */
    private fun sendLock(c: PhoneClient, reason: String, tryNo: Int = tries) {
        scope.launch(lockLane) {
            if (!runCatching { c.lock(reason) }.getOrDefault(false)) unsent.set(Unsent(reason, tryNo))
        }
    }

    /** Everything private goes, in the order §8.13 gives. The phone isn't told here. */
    private fun wipe() {
        gen++
        watchJob?.cancel(); watchJob = null
        tickJob?.cancel(); tickJob = null
        unlockJob = null
        ownerLock?.cancel(); ownerLock = null
        // 1. Every private player stops and is released (its bytes are cut first); so does every
        // private read nobody watches: the scope's client dies, the bodies it is still streaming
        // are cut (PrivateClient's onWipe), and its links are closed.
        current = null
        mirror?.stop()
        for (t in tiles.toList()) t.close()
        tiles.clear()
        closeLinks()
        // 2. The private views close.
        playing = null
        stage.clear()
        step = Step.LOCKED
        message = null
        // 3. and 4. The pictures' bytes are zeroed, and the mirror is let go.
        val m = mirror
        mirror = null
        m?.wipe()
        idle = null
        capAt = Long.MAX_VALUE
        pad.clear()
        // libVLC's art cache comes back once the players above have been let go (they are
        // released, in order, on the same thread).
        art?.let { a -> if (m != null) Vlc.afterReleases { a.release() } }
        // Capture blocking is lifted only now.
        guard.release()
        captureNotBlocked = false
    }

    companion object {
        val NEEDED = listOf("private", "changes")
        private val ASKS = PrivateMirror.Key<PhoneAsk>("asks")
        const val UPDATE = "Update VB Player on your phone"
        const val TICK_MS = 1_000L
        const val MIN_POLL_MS = 1_000L
        /** How long quitting, forgetting the phone or a new address wait for `/v1/lock`. */
        const val LOCK_WAIT_MS = 2_000L
        /** How long a lock the owner starts waits for what the slots owe the phone. */
        const val FLUSH_MS = 2_000L
        /** Said inside the private area wherever private work runs on the PC (ROADMAP-5 §1.9). */
        const val BACKGROUND_NOTE = "Private work stops when the private area locks. Stay at the PC, or render on the phone."
    }
}
