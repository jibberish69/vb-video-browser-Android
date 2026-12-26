package app.videobrowser.player.desk

import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinKind
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

enum class ScopeState { NONE, PENDING, REAL, DECOY }

/** Why a scope ended. Internal only: a device just sees `locked:true`, and none of these is ever logged. */
enum class EndReason { IDLE, CAP, CLIENT, PHONE_LOCK, SCREEN_OFF, PIN_CHANGED, UNPAIRED, STOPPED, REPLACED, DENIED, TIMEOUT }

/** One device's private scope as seen from outside (never its PIN kind while it's PENDING). */
class Scope(
    val state: ScopeState,
    val deviceId: String,
    /** A new random 63-bit number each time a scope starts or ends. */
    val epoch: Long,
    /** When Allow was tapped (REAL, DECOY); when the request came (PENDING). */
    val startedAt: Long,
    val lastUsed: Long,
    /** How long unused it may stay open, fixed when it started. */
    val idleMs: Long,
)

/**
 * 🔒 Which paired PC or TV has the private area open (docs/DESK.md §8.7): NONE, PENDING (the PIN
 * was right, the phone's owner hasn't tapped Allow yet), REAL or DECOY. Memory only, never written
 * anywhere: a restart means every device is back to NONE. Keyed by the device's fingerprint, and
 * only in scope while the device id it was opened for still matches (paired again means NONE).
 *
 * Plain Kotlin with its own [clock], so tests drive it. It never touches the phone's own
 * `Privacy` state.
 */
class DeskScopes(
    /**
     * A clock that never jumps (the service gives it `SystemClock.elapsedRealtime`, which counts
     * deep sleep too): idle, the 2 h cap and the 60 s wait are durations, and a wall clock set
     * back would hold a scope open.
     */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The ⚙ Lock timer: a device gets at least [DeskMath.MIN_IDLE_MS] of it. */
    private val lockAfterMs: () -> Long = { 0L },
    val confirmMs: Long = DeskMath.CONFIRM_MS,
    val capMs: Long = DeskMath.SCOPE_CAP_MS,
    private val rnd: SecureRandom = SecureRandom(),
) {
    /** A request waiting for the owner's tap. [token] goes in the phone's notification. */
    class Pending internal constructor(val token: ByteArray, val deadline: Long) {
        internal val decided = CountDownLatch(1)
        /** Waits (real time) until it's allowed, denied, timed out or ended; true when it was decided in time. */
        fun await(ms: Long): Boolean = decided.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private class Entry(
        var state: ScopeState, val deviceId: String, var epoch: Long, var startedAt: Long, var lastUsed: Long,
        var idleMs: Long, val kind: PinKind?, val pending: Pending?,
    )

    private val scopes = HashMap<String, Entry>()

    /** Told (after the lock is let go) on every end: the server cuts streams and wakes `/changes`. */
    val listeners = CopyOnWriteArrayList<(fp: String, epoch: Long, why: EndReason) -> Unit>()
    /** Told on every change at all (a scope opened too): the phone's notification redraws. */
    val changeListeners = CopyOnWriteArrayList<() -> Unit>()
    /**
     * Told (after the lock is let go) on every end with the epoch that ENDED, so what was bound to
     * it (replay entries, render ids, private events, docs/ROADMAP-5.md §0.3) goes with it.
     * [listeners] gets the new number instead, as docs/DESK.md §8.7 has it.
     */
    val endedListeners = CopyOnWriteArrayList<(fp: String, ended: Long, why: EndReason) -> Unit>()

    private class Ended(val fp: String, val epoch: Long, val ended: Long, val why: EndReason)

    private fun newEpoch(): Long = rnd.nextLong() ushr 1

    fun idleMs(): Long = maxOf(lockAfterMs(), DeskMath.MIN_IDLE_MS)

    /** Now on this scopes' own clock (only for durations: compare it with [Scope.startedAt]). */
    fun now(): Long = clock()

    /** Under the lock: takes away what has run out, noting each end in [out]. */
    private fun expire(fp: String, e: Entry, now: Long, out: MutableList<Ended>) {
        val why = when (e.state) {
            ScopeState.PENDING -> if (now - e.startedAt >= confirmMs) EndReason.TIMEOUT else null
            ScopeState.REAL, ScopeState.DECOY -> when {
                now - e.startedAt >= capMs -> EndReason.CAP
                now - e.lastUsed >= e.idleMs -> EndReason.IDLE
                else -> null
            }
            ScopeState.NONE -> null
        } ?: return
        endLocked(fp, why, out)
    }

    private fun endLocked(fp: String, why: EndReason, out: MutableList<Ended>) {
        val e = scopes.remove(fp) ?: return
        e.pending?.decided?.countDown()
        out += Ended(fp, newEpoch(), e.epoch, why)
    }

    private fun tell(ended: List<Ended>, changed: Boolean = ended.isNotEmpty()) {
        for (x in ended) {
            listeners.forEach { l -> runCatching { l(x.fp, x.epoch, x.why) } }
            endedListeners.forEach { l -> runCatching { l(x.fp, x.ended, x.why) } }
        }
        if (changed) changeListeners.forEach { l -> runCatching { l() } }
    }

    private inline fun <T> locked(changed: Boolean = false, block: (MutableList<Ended>) -> T): T {
        val out = ArrayList<Ended>()
        val r = synchronized(this) { block(out) }
        tell(out, changed || out.isNotEmpty())
        return r
    }

    /** The state of [fp]'s scope for [deviceId], what has run out taken away first. */
    fun state(fp: String, deviceId: String): ScopeState = scope(fp, deviceId)?.state ?: ScopeState.NONE

    /** [fp]'s scope for [deviceId], or null for NONE. */
    fun scope(fp: String, deviceId: String): Scope? = locked { out ->
        val e = scopes[fp] ?: return@locked null
        expire(fp, e, clock(), out)
        val now = scopes[fp]?.takeIf { it.deviceId == deviceId } ?: return@locked null
        Scope(now.state, now.deviceId, now.epoch, now.startedAt, now.lastUsed, now.idleMs)
    }

    /**
     * A right PIN of [kind] from [fp]: its open scope ends (REPLACED) and it waits for the owner's
     * tap. Null when it already waits.
     */
    fun begin(fp: String, deviceId: String, kind: PinKind): Pending? {
        require(kind != PinKind.WRONG)
        return locked(changed = true) { out ->
            val now = clock()
            scopes[fp]?.let { expire(fp, it, now, out) }
            val old = scopes[fp]
            if (old != null && old.state == ScopeState.PENDING) return@locked null
            if (old != null) endLocked(fp, EndReason.REPLACED, out)
            val p = Pending(ByteArray(16).also { rnd.nextBytes(it) }, now + confirmMs)
            scopes[fp] = Entry(ScopeState.PENDING, deviceId, newEpoch(), now, now, 0L, kind, p)
            p
        }
    }

    /** The owner tapped Allow for [token]: PENDING turns REAL or DECOY. False when unknown or too late. */
    fun confirm(token: ByteArray?): Boolean = locked(changed = true) { out ->
        val now = clock()
        val (fp, e) = byToken(token) ?: return@locked false
        expire(fp, e, now, out)
        if (scopes[fp] !== e) return@locked false
        e.state = if (e.kind == PinKind.DECOY) ScopeState.DECOY else ScopeState.REAL
        e.epoch = newEpoch()
        e.startedAt = now; e.lastUsed = now; e.idleMs = idleMs()
        // A new entry without the token: it can't be confirmed twice.
        scopes[fp] = Entry(e.state, e.deviceId, e.epoch, e.startedAt, e.lastUsed, e.idleMs, e.kind, null)
        e.pending?.decided?.countDown()
        true
    }

    /** The owner tapped Deny (or the request ran out): PENDING → NONE. */
    fun deny(token: ByteArray?, why: EndReason = EndReason.DENIED): Boolean = locked { out ->
        val (fp, _) = byToken(token) ?: return@locked false
        endLocked(fp, why, out)
        true
    }

    /** Is [token] a request still waiting (for the confirming screen)? */
    fun waiting(token: ByteArray?): Boolean = locked { out ->
        val (fp, e) = byToken(token) ?: return@locked false
        expire(fp, e, clock(), out)
        scopes[fp] === e
    }

    /** Constant time over every waiting token. */
    private fun byToken(token: ByteArray?): Pair<String, Entry>? {
        if (token == null || token.size != 16) return null
        var hit: Pair<String, Entry>? = null
        for ((fp, e) in scopes) {
            val p = e.pending ?: continue
            if (e.state == ScopeState.PENDING && DeskMath.same(p.token, token)) hit = fp to e
        }
        return hit
    }

    /**
     * The epoch of [fp]'s open scope (REAL or DECOY) for [deviceId], or null (NONE, PENDING, run
     * out, or opened for another device id). What a route binds to it lives only while [isOpen].
     */
    fun epochOf(fp: String, deviceId: String): Long? =
        scope(fp, deviceId)?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY }?.epoch

    /** Is [fp]'s scope still open (REAL or DECOY) and the one of [epoch]? What has run out is taken away first. */
    fun isOpen(fp: String, epoch: Long): Boolean = openState(fp, epoch) != null

    /** Is [fp]'s scope still REAL and the one of [epoch]? */
    fun isReal(fp: String, epoch: Long): Boolean = openState(fp, epoch) == ScopeState.REAL

    private fun openState(fp: String, epoch: Long): ScopeState? = locked { out ->
        val e = scopes[fp] ?: return@locked null
        expire(fp, e, clock(), out)
        scopes[fp]?.takeIf { it.epoch == epoch && (it.state == ScopeState.REAL || it.state == ScopeState.DECOY) }?.state
    }

    /**
     * [fp]'s scope was used now, unless the request was [background] (`X-VB-Bg: 1`,
     * docs/ROADMAP-5.md §1.9): work nobody watches never keeps a scope open.
     */
    fun touch(fp: String, background: Boolean) { if (!background) touch(fp) }

    /** [fp]'s scope was used now (a private library answer, picture or stream). */
    fun touch(fp: String) = locked { out ->
        val e = scopes[fp] ?: return@locked
        val now = clock()
        expire(fp, e, now, out)
        val live = scopes[fp] ?: return@locked
        if (live.state == ScopeState.REAL || live.state == ScopeState.DECOY) live.lastUsed = now
    }

    fun end(fp: String, why: EndReason) = locked { out -> endLocked(fp, why, out) }

    fun endAll(why: EndReason) = locked { out -> scopes.keys.toList().forEach { endLocked(it, why, out) } }

    /** Every REAL and DECOY scope ends; a request still waiting for the owner's tap keeps waiting. */
    fun endOpen(why: EndReason) = locked { out ->
        scopes.entries.filter { it.value.state == ScopeState.REAL || it.value.state == ScopeState.DECOY }.map { it.key }.forEach { endLocked(it, why, out) }
    }

    /** Takes away whatever has run out (the server does this every 15 s). */
    fun sweep() = locked { out ->
        val now = clock()
        scopes.entries.toList().forEach { (fp, e) -> expire(fp, e, now, out) }
    }

    /** The fingerprints with REAL or DECOY open now (for the phone's notification; the same for both). */
    fun open(): List<String> = synchronized(this) {
        scopes.filter { it.value.state == ScopeState.REAL || it.value.state == ScopeState.DECOY }.keys.toList()
    }

    /** For tests only: the kind a PENDING scope will turn into. */
    internal fun pendingKindForTest(fp: String): PinKind? = synchronized(this) { scopes[fp]?.takeIf { it.state == ScopeState.PENDING }?.kind }

    companion object {
        /** The header a device sends on work the owner isn't watching (docs/ROADMAP-5.md §1.9). */
        const val BG_HEADER = "X-VB-Bg"

        /** Does [value] of [BG_HEADER] mark the request as background work? Only the exact "1" does. */
        fun background(value: String?): Boolean = value?.trim() == "1"

        /** The phone's notification line while devices ([labels]) have it open; the same for REAL and DECOY. */
        fun noteLine(labels: List<String>): String? = when (labels.size) {
            0 -> null
            1 -> "🔒 Private area open on ${labels[0]}"
            else -> "🔒 Private area open on ${labels.size} devices"
        }

        /**
         * The hook the service adds to `Privacy.lockHooks`: [reasonFor], then every scope ends;
         * on screen off only the open ones, as a request still waits its 60 s then (§8.8.1).
         */
        fun phoneLockHook(scopes: DeskScopes, lockOnScreenOff: () -> Boolean): (LockCause) -> Unit = { cause ->
            when (val why = reasonFor(cause, lockOnScreenOff())) {
                null -> {}
                EndReason.SCREEN_OFF -> scopes.endOpen(why)
                else -> scopes.endAll(why)
            }
        }

        /**
         * What the phone's own lock does to devices' scopes: its lock button and quick lock, and
         * a PIN change, end them; the screen turning off only when [lockOnScreenOff]; leaving the
         * private screens (AUTO) never does.
         */
        fun reasonFor(cause: LockCause, lockOnScreenOff: Boolean): EndReason? = when (cause) {
            LockCause.MANUAL -> EndReason.PHONE_LOCK
            LockCause.SCREEN_OFF -> if (lockOnScreenOff) EndReason.SCREEN_OFF else null
            LockCause.PIN_CHANGED -> EndReason.PIN_CHANGED
            LockCause.AUTO -> null
        }
    }
}

/**
 * What a route keeps per device for one scope epoch (docs/ROADMAP-5.md §0.3: replay entries,
 * render ids, private events): put only while that epoch is open, read back only while it still
 * is, and dropped the moment it ends, whatever the reason. Memory only.
 */
class ScopeBound<K, V>(private val scopes: DeskScopes) {
    private class Slot<K, V>(val epoch: Long, val values: LinkedHashMap<K, V> = LinkedHashMap())
    private val slots = HashMap<String, Slot<K, V>>()
    private val onEnd: (String, Long, EndReason) -> Unit = { fp, ended, _ ->
        synchronized(this) { if (slots[fp]?.epoch == ended) slots.remove(fp) }
    }

    init { scopes.endedListeners += onEnd }

    /** Stops listening (the server holding it stopped); everything goes. */
    fun close() {
        scopes.endedListeners -= onEnd
        synchronized(this) { slots.clear() }
    }

    /** Keeps [value] under [key] for [fp]'s scope of [epoch]. False (not kept) when that scope isn't open now. */
    fun put(fp: String, epoch: Long, key: K, value: V): Boolean {
        if (!scopes.isOpen(fp, epoch)) return false
        synchronized(this) {
            val slot = slots[fp]?.takeIf { it.epoch == epoch } ?: Slot<K, V>(epoch).also { slots[fp] = it }
            slot.values[key] = value
        }
        // Ended meanwhile: the end listener may have run before the put, so look again.
        if (!scopes.isOpen(fp, epoch)) { synchronized(this) { if (slots[fp]?.epoch == epoch) slots.remove(fp) }; return false }
        return true
    }

    /** What was kept under [key] for [fp]'s scope of [epoch], while that scope is still open. */
    fun get(fp: String, epoch: Long, key: K): V? {
        if (!scopes.isOpen(fp, epoch)) { synchronized(this) { if (slots[fp]?.epoch == epoch) slots.remove(fp) }; return null }
        return synchronized(this) { slots[fp]?.takeIf { it.epoch == epoch }?.values?.get(key) }
    }

    /** Everything kept for [fp]'s scope of [epoch], oldest first (empty once it has ended). */
    fun all(fp: String, epoch: Long): List<Pair<K, V>> {
        if (!scopes.isOpen(fp, epoch)) return emptyList()
        return synchronized(this) { slots[fp]?.takeIf { it.epoch == epoch }?.values?.map { it.key to it.value }.orEmpty() }
    }

    fun remove(fp: String, epoch: Long, key: K): V? = synchronized(this) { slots[fp]?.takeIf { it.epoch == epoch }?.values?.remove(key) }

    /** How many devices have something kept (tests). */
    internal fun size(): Int = synchronized(this) { slots.size }
}
