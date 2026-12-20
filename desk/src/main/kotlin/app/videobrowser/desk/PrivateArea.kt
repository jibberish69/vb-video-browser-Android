package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.videobrowser.desk.secure.CaptureGuard
import app.videobrowser.desk.secure.IdleTimer
import app.videobrowser.desk.secure.PinPad
import app.videobrowser.player.desk.DeskMath
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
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
 * - the 🔒 Lock button (`user`), the PC's own idle timer (`idle`), the 2 h cap (`idle`);
 * - Windows locked, a user switch, sleep or sign-out ([lockFromAnyThread], from SessionWatch);
 * - quitting, forgetting the phone, a new address ([dropClient]);
 * - the phone: `locked:true` from `/v1/changes`, a 404 on a private route, or the phone gone
 *   (two failed long polls in a row; then `stopped`).
 *
 * Its state is read and changed on the window's thread ([scope]'s); network work runs on [io].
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
    private val wall: () -> Long = System::currentTimeMillis,
) : Players {
    enum class Step { LOCKED, PAD, WAITING, OPEN }
    enum class Tab { VIDEOS, WALL }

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
    var tab by mutableStateOf(Tab.VIDEOS)
    /** Windows refused to keep these windows out of screen captures (the banner shows). */
    var captureNotBlocked by mutableStateOf(false); private set

    val pad = PinPad()
    private var gen = 0
    private var unlockJob: Job? = null
    private var watchJob: Job? = null
    private var tickJob: Job? = null
    private val tiles = LinkedHashSet<VlcTile>()
    private var idle: IdleTimer? = null
    /** When the phone last counted this PC's private use (a library answer, a picture, a read). */
    @Volatile private var phoneUsedAt = 0L
    /** A `/v1/lock` that couldn't be sent: sent the next time the phone answers ([flushLock]). */
    private val unsent = AtomicReference<String?>(null)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val pictureIo = io.limitedParallelism(2)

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
        message = null
        waitingUntil = mono() + DeskMath.CONFIRM_MS
        step = Step.WAITING
        unlockJob = scope.launch {
            // unlock zeroes the PIN; so does this, should the request never start (a quit meanwhile).
            val a = try { withContext(io) { c.unlock(pin) } } finally { pin.fill('\u0000') }
            if (g != gen || client() !== c || step != Step.WAITING) {
                // Cancelled meanwhile: a scope that opened anyway is ended at once.
                if (a is PhoneClient.Unlock.Open) sendLock(c, "cancel")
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
        val m = PrivateMirror(a.until, idleMs, decode)
        idle = IdleTimer(idleMs, mono)
        phoneUsedAt = mono()
        mirror = m
        message = null
        tab = Tab.VIDEOS
        step = Step.OPEN
        watchJob = scope.launch { fetch(c, m); watch(c, m) }
        tickJob = scope.launch { while (isActive && mirror === m) { delay(TICK_MS); tick(c, m) } }
    }

    /* ---------- while open ---------- */

    /** User input on the window (any key, click or move): the PC's idle timer starts again. */
    fun touch() { if (step == Step.OPEN) idle?.touch() }

    private fun tick(c: PhoneClient, m: PrivateMirror) {
        if (mirror !== m) return
        val t = idle ?: return
        if (tiles.any { it.isPlaying }) t.touch()
        val now = mono()
        if (t.expired(now) || wall() >= m.until) return lock("idle")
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

    /** [mid]'s picture, from the mirror or the phone (2 at a time). A 404 means the scope ended. */
    suspend fun picture(mid: String): ImageBitmap? {
        val m = mirror ?: return null
        val c = client() ?: return null
        m.image(mid)?.let { return it }
        var gone = false
        val img = withContext(pictureIo) {
            if (!m.alive) return@withContext null
            val b = try { c.privateThumb(mid) } catch (e: PhoneClient.ScopeGone) { gone = true; null } catch (e: Exception) { null }
            b?.let { phoneUsedAt = mono(); m.put(mid, it) }
        }
        if (gone && mirror === m) wipe()
        return if (mirror === m) img else null
    }

    /**
     * Where the private players read from: the phone through [c], but only while [m] is alive.
     * After the wipe, every read fails here, before anything reaches the phone; a 404 from the
     * phone wipes.
     */
    fun upstream(c: PhoneClient, m: PrivateMirror): LoopbackProxy.Upstream = LoopbackProxy.Upstream { mid, range, head ->
        if (!m.alive) throw IOException("Locked")
        val a = c.open(mid, range, head)
        if (!m.alive) { a?.close(); throw IOException("Locked") }
        if (a == null) { scope.launch { if (mirror === m) wipe() }; return@Upstream null }
        phoneUsedAt = mono()
        a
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
            // On the window's thread, so only one short try.
            runCatching { c.lock(reason, timeoutMs = 2_000, tries = 1) }
        }
    }

    /** The phone answered again: a lock that couldn't be sent before goes now. */
    fun flushLock(c: PhoneClient) {
        if (unsent.get() == null) return
        scope.launch(io) { flushLockNow(c) }
    }

    private fun flushLockNow(c: PhoneClient) {
        val r = unsent.getAndSet(null) ?: return
        if (!runCatching { c.lock(r) }.getOrDefault(false)) unsent.compareAndSet(null, r)
    }

    private fun sendLock(c: PhoneClient, reason: String) {
        scope.launch(io) {
            if (!runCatching { c.lock(reason) }.getOrDefault(false)) unsent.set(reason)
        }
    }

    /** Everything private goes, in the order §8.13 gives. The phone isn't told here. */
    private fun wipe() {
        gen++
        watchJob?.cancel(); watchJob = null
        tickJob?.cancel(); tickJob = null
        unlockJob = null
        // 1. Every private player stops and is released (its bytes are cut first).
        for (t in tiles.toList()) t.close()
        tiles.clear()
        // 2. The private views close.
        playing = null
        step = Step.LOCKED
        message = null
        // 3. and 4. The pictures' bytes are zeroed, and the mirror is let go.
        val m = mirror
        mirror = null
        m?.wipe()
        idle = null
        pad.clear()
        // Capture blocking is lifted only now.
        guard.release()
        captureNotBlocked = false
    }

    companion object {
        val NEEDED = listOf("private", "changes")
        const val UPDATE = "Update VB Player on your phone"
        const val TICK_MS = 1_000L
        const val MIN_POLL_MS = 1_000L
    }
}
