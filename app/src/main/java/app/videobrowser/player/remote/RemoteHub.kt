package app.videobrowser.player.remote

import android.content.Context
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.util.Format
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** 📺 One thing to play on a TV: a clip ([start] to [end], ms in the video), or a whole video ([end] 0). */
data class RemoteItem(val ref: VideoRef, val start: Long = 0, val end: Long = 0, val name: String = ref.name) {
    val isClip: Boolean get() = end > 0

    companion object {
        fun of(ref: VideoRef) = RemoteItem(ref)
        fun of(c: ClipRef) = RemoteItem(c.video, c.clip.start, c.clip.end,
            c.clip.name.ifEmpty { "${c.video.name.substringBeforeLast('.')} · ${Format.dur(c.clip.start)}" })
    }
}

/**
 * The wire between the phone and VB TV (docs/ROADMAP-5.md §12.3). Exactly:
 *
 * Phone to TV, events of the mailbox (`GET /v1/events`), each living 30 s:
 * - `remote.play` `{"session","mode":"player"|"wall","tiles":1..4,"sound":0,"items":[{"mid","start","end","loop"}],"startAt":0}`.
 *   `start` and `end` are ms in the video; `end` 0 means to the video's end. `startAt` is the index
 *   in `items` to begin with (this phone always sends 0). `loop`: the item repeats until next or
 *   previous. In `wall`, tile `i` plays items `i`, `i+tiles`, `i+2·tiles`…
 *   (with fewer items than tiles, item `i` modulo their number) At most [MAX_ITEMS] items.
 *   A new `remote.play` replaces whatever session the TV has.
 * - `remote.ctl` `{"session","do":"pause"|"play"|"next"|"prev"}`, `{"session","do":"seek","toMs","tile"}`,
 *   `{"session","do":"tiles","n"}`. `toMs` is counted like the state's `posMs`: from the item's own start.
 * - `remote.stop` `{"session"}`.
 *
 * TV to phone, `POST /v1/remote/state`:
 * `{"v":1,"session","state":"playing"|"paused"|"idle"|"error","mode","tiles":[{"i","mid","item","posMs","durMs"}],"error"}`.
 * `posMs` and `durMs` count from the item's start; `item` is the place in `items`. `idle` ends the
 * session. In a wall the number of `tiles` is how many it has now (its own remote changes it too).
 */
object RemoteWire {
    const val PLAY = "remote.play"
    const val CTL = "remote.ctl"
    const val STOP = "remote.stop"
    const val MAX_ITEMS = 200
    const val MAX_TILES = 4

    fun play(session: String, mode: RemoteHub.Mode, tiles: Int, items: List<RemoteItem>, mids: List<String>): JSONObject {
        val arr = JSONArray()
        items.forEachIndexed { i, it ->
            // One at a time: a clip on its own repeats, a list goes on to the next.
            val loop = mode == RemoteHub.Mode.WALL || (items.size == 1 && it.isClip)
            arr.put(JSONObject().put("mid", mids[i]).put("start", it.start).put("end", it.end).put("loop", loop))
        }
        return JSONObject().put("session", session).put("mode", mode.wire).put("tiles", tiles).put("sound", 0).put("items", arr).put("startAt", 0)
    }

    fun ctl(session: String, what: String): JSONObject = JSONObject().put("session", session).put("do", what)
    fun stop(session: String): JSONObject = JSONObject().put("session", session)

    class Tile(val i: Int, val mid: String, val item: Int, val posMs: Long, val durMs: Long)
    class State(val session: String, val state: String, val tiles: List<Tile>, val error: String)

    /** The TV's state, or null when it isn't one (the route's 400, the same whatever the session). */
    fun state(o: JSONObject): State? {
        fun str(from: JSONObject, name: String, max: Int): String? = (from.opt(name) as? String)?.takeIf { it.length <= max }
        fun num(from: JSONObject, name: String): Long? = (from.opt(name) as? Number)?.takeIf { it is Int || it is Long }?.toLong()
        if (num(o, "v") != 1L) return null
        val session = str(o, "session", 32) ?: return null
        val state = str(o, "state", 16)?.takeIf { it in STATES } ?: return null
        val arr = if (o.has("tiles")) o.opt("tiles") as? JSONArray ?: return null else JSONArray()
        if (arr.length() > MAX_TILES) return null
        val tiles = ArrayList<Tile>()
        for (k in 0 until arr.length()) {
            val t = arr.opt(k) as? JSONObject ?: return null
            val i = num(t, "i")?.takeIf { it in 0 until MAX_TILES } ?: return null
            val mid = str(t, "mid", 64) ?: return null
            val item = num(t, "item") ?: -1L
            val pos = num(t, "posMs") ?: 0L
            val dur = num(t, "durMs") ?: 0L
            tiles += Tile(i.toInt(), mid, item.coerceIn(-1L, MAX_ITEMS.toLong()).toInt(), pos.coerceIn(0, MAX_MS), dur.coerceIn(0, MAX_MS))
        }
        return State(session, state, tiles, str(o, "error", 32) ?: "")
    }

    private val STATES = setOf("playing", "paused", "idle", "error")
    private const val MAX_MS = 1_000L * 3_600_000
}

/**
 * 📺 The phone as the TV's remote (docs/ROADMAP-5.md §12): which TVs have VB TV open now, what each
 * was told to play, and what it says it's doing. Commands go out through the mailbox ([DeskEvents]);
 * the TV's answers come in through [RemoteStateRoute]. Memory only.
 *
 * - A session is bound to one TV's fingerprint and device id: its events go only to that device's
 *   mailbox, and only that device's state is believed. What a state says is looked up only in the
 *   session's own list, never in the Store.
 * - **Private** (§12.4): a session with a private video starts only while the phone itself is in
 *   the REAL private area and the TV's scope is REAL. Every other case gives [PRIVATE_CLOSED], the
 *   same words for a TV under NONE, PENDING or DECOY. Its events are private ones, bound to that
 *   scope; the session ends with the scope, and with the phone's own lock whatever the cause.
 * - A public session whose video is made private while it plays stops.
 *
 * Plain Kotlin around its clocks and its [Library], so tests drive it.
 * [phoneReal] is only asked from the caller's own thread by [play], [control], [label] and [tick]
 * (the main thread on the phone), never from the server's.
 */
class RemoteHub(
    private val events: DeskEvents,
    private val devices: () -> List<DeskPairing.Device>,
    private val library: Library,
    private val phoneReal: () -> Boolean,
    /** A clock that never jumps. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Mode(val wire: String) { PLAYER("player"), WALL("wall") }
    enum class Phase { STARTING, PLAYING, PAUSED, ERROR, ENDED }
    /** Why a session ended. [LOCKED]: the phone's private area locked, so its remote screen closes. */
    enum class Why { STOPPED, TV_STOPPED, NO_ANSWER, LOCKED }
    enum class Kind { PUBLIC, PRIVATE, NONE }

    /** What the hub asks of the phone's library. */
    interface Library {
        /** Each video as a TV may have it: public, private, or not at all (a PC's link, deleted, in a hidden folder). */
        fun kinds(refs: List<VideoRef>): List<Kind>
        /** Another number whenever [kinds] may answer differently than before. Cheap: asked for every name shown. */
        fun changes(): Long
    }

    /** What the phone tells a TV to do. [Seek.toMs] counts from the item's start. */
    sealed interface Command {
        object Play : Command
        object Pause : Command
        object Next : Command
        object Prev : Command
        object Stop : Command
        data class Seek(val toMs: Long, val tile: Int? = null) : Command
        /** From where it is now: back or forward 10 s. */
        data class Step(val byMs: Long) : Command
        data class Tiles(val n: Int) : Command
    }

    sealed interface Result {
        /** [note]: what to tell the user was left out, or "". */
        class Started(val session: String, val note: String = "") : Result
        class Refused(val message: String) : Result
    }

    class Tile(val i: Int, val item: Int, val posMs: Long, val durMs: Long)

    /** A session as a screen shows it. It names nothing: names come from [label]. */
    class View(
        val id: String, val deviceId: String, val tvName: String, val mode: Mode, val tileCount: Int, val count: Int,
        /** Holds a private video: no names outside the private area, no screenshots. */
        val private: Boolean,
        val phase: Phase, val why: Why?, val error: String,
        /** No state for [QUIET_MS]: "The TV isn't answering". */
        val quiet: Boolean,
        val tiles: List<Tile>,
    ) {
        val live: Boolean get() = phase != Phase.ENDED
        /** The tile with sound: what the seek bar shows. */
        val main: Tile? get() = tiles.firstOrNull { it.i == 0 } ?: tiles.firstOrNull()
    }

    private class Playing(val i: Int, val item: Int, val posMs: Long, val durMs: Long, val at: Long)

    private class Session(
        val id: String, val device: DeskPairing.Device, val private: Boolean, val epoch: Long,
        var items: List<RemoteItem>, var itemPrivate: List<Boolean>, var mids: List<String>,
        val mode: Mode, var tileCount: Int, val sentAt: Long,
    ) {
        val count = items.size
        var phase = Phase.STARTING
        var why: Why? = null
        var error = ""
        var lastState = Long.MIN_VALUE
        var tiles: List<Playing> = emptyList()
        /** What the phone just asked for stays shown until this, so a state sent before it doesn't flick back. */
        var seekHold = Long.MIN_VALUE
        var playHold = Long.MIN_VALUE
        var tilesHold = Long.MIN_VALUE
        /** What the library said of [items] when its [Library.changes] was [kindsAt]. */
        var kinds: List<Kind> = emptyList()
        var kindsAt = 0L
        val live get() = phase != Phase.ENDED
    }

    /** By session id, oldest first: at most one live one per TV, and a few that ended. */
    private val sessions = LinkedHashMap<String, Session>()

    /** Told on every change, on any thread. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    private fun told() = listeners.forEach { l -> runCatching { l() } }

    init { events.scopeEnded += { fp -> scopeEnded(fp) } }

    /* ---------- 📺 the TVs ---------- */

    /** The paired TVs that have VB TV open now. */
    fun tvs(): List<DeskPairing.Device> = devices().filter { it.kind == DeskPairing.TV && events.online(it.id) }

    /* ---------- ▶ play ---------- */

    /** How many of [items] a TV can be told to play. */
    fun playable(items: List<RemoteItem>): Int = library.kinds(items.map { it.ref }).count { it != Kind.NONE }.coerceAtMost(RemoteWire.MAX_ITEMS)

    /**
     * Plays [items] on [tv], in order ([Mode.PLAYER]) or on [tiles] tiles ([Mode.WALL], never more
     * than there are videos), from [positionMs] in the first one. What a TV can't have is left out,
     * and [Result.Started.note] says so. Whatever that TV was playing for this phone is replaced.
     */
    fun play(tv: DeskPairing.Device, items: List<RemoteItem>, mode: Mode, tiles: Int = 1, positionMs: Long = 0): Result {
        val at = library.changes()
        val kinds = library.kinds(items.map { it.ref })
        val can = items.indices.filter { kinds[it] != Kind.NONE }
        val usable = can.take(RemoteWire.MAX_ITEMS)
        if (usable.isEmpty()) return Result.Refused(NOT_HERE)
        val private = usable.any { kinds[it] == Kind.PRIVATE }
        if (tvs().none { it.id == tv.id && it.fp == tv.fp }) return Result.Refused(NOT_OPEN)
        // The phone's side is always looked at, then the TV's: one answer for every "no".
        val real = private && phoneReal()
        val epoch = if (private) events.realEpoch(tv).takeIf { real } ?: return Result.Refused(PRIVATE_CLOSED) else 0L
        val list = usable.map { items[it] }
        val n = if (mode == Mode.WALL) tiles.coerceIn(1, minOf(list.size, RemoteWire.MAX_TILES)) else 1
        val id = DeskMath.b64u(ByteArray(9).also { random.nextBytes(it) })
        val s = Session(id, tv, private, epoch, list, usable.map { kinds[it] == Kind.PRIVATE }, list.map { DeskMath.mid(tv.midKey, it.ref.key) }, mode, n, clock())
        s.kinds = usable.map { kinds[it] }
        s.kindsAt = at
        synchronized(this) {
            if (events.post(tv, RemoteWire.PLAY, RemoteWire.play(id, mode, n, list, s.mids), kindOf(s)) < 0) return Result.Refused(PRIVATE_CLOSED)
            sessions.values.filter { it.live && it.device.id == tv.id }.forEach { end(it, Why.STOPPED) }
            sessions[id] = s
            trim()
            // The position is the first item's own: another one in its place starts at its start.
            if (positionMs > 0 && usable.first() == 0) send(s, RemoteWire.ctl(id, "seek").put("toMs", positionMs).put("tile", 0), "seek:0")
        }
        told()
        return Result.Started(id, leftOut(items.size, can.size, usable.size))
    }

    /** What was left out, in words: of [all] picked, [can] could go to a TV and [sent] did. */
    private fun leftOut(all: Int, can: Int, sent: Int): String = when {
        sent == all -> ""
        can == all -> "Only the first $sent play on the TV."
        can > sent -> "Playing $sent of $all on the TV, the most it takes. The phone can't send some of the others."
        else -> "Playing $sent of $all on the TV. The phone can't send ${if (all - sent == 1) "the other one" else "the others"}."
    }

    /**
     * What session [id]'s items are now: asked of the library once for all of them, and again only
     * when it changed (or [again]). Never called under the lock, as the library has its own.
     */
    private fun kindsOf(id: String, again: Boolean = false): List<Kind> {
        val at = library.changes()
        val refs = synchronized(this) {
            val s = sessions[id] ?: return emptyList()
            if (!again && s.kindsAt == at) return s.kinds
            s.items.map { it.ref }
        }
        val kinds = library.kinds(refs)
        synchronized(this) { sessions[id]?.let { if (it.items.size == kinds.size) { it.kinds = kinds; it.kindsAt = at } } }
        return kinds
    }

    private fun kindOf(s: Session) = if (s.private) DeskEvents.Kind.PRIVATE else DeskEvents.Kind.PUBLIC

    private fun send(s: Session, body: JSONObject, key: String? = null): Boolean =
        events.post(s.device, RemoteWire.CTL, body, kindOf(s), key = key?.let { "remote:${s.id}:$it" }) >= 0

    /** At most one waits for the TV, however often it's asked for. */
    private fun postStop(s: Session) { events.post(s.device, RemoteWire.STOP, RemoteWire.stop(s.id), kindOf(s), key = "remote:${s.id}:stop") }

    /** Under the lock: [s] is over. What the TV hasn't picked up of it is taken back, and a private one's list goes. */
    private fun end(s: Session, why: Why) {
        if (s.live) {
            s.phase = Phase.ENDED
            s.why = why
            events.cancel(s.device.id) { type, body -> type in TYPES && body.optString("session") == s.id }
        }
        s.tiles = emptyList()
        if (s.private) { s.items = emptyList(); s.itemPrivate = emptyList(); s.mids = emptyList() }
    }

    private fun trim() {
        val over = sessions.values.filter { !it.live }.map { it.id }
        over.take(maxOf(0, over.size - KEEP_ENDED)).forEach { sessions.remove(it) }
    }

    /* ---------- 🎮 controls ---------- */

    /** Tells the session's TV what to do. False when the session is over (or just ended, for its privacy). */
    fun control(id: String, command: Command): Boolean {
        val private = synchronized(this) { sessions[id]?.takeIf { it.live }?.private } ?: return false
        if (private && command != Command.Stop && !phoneReal()) { lockOne(id); told(); return false }
        val ok = synchronized(this) {
            val s = sessions[id]?.takeIf { it.live } ?: return false
            if (s.private && events.realEpoch(s.device) != s.epoch) { end(s, Why.TV_STOPPED); return@synchronized false }
            val now = clock()
            when (command) {
                Command.Stop -> { end(s, Why.STOPPED); postStop(s); true }
                Command.Play, Command.Pause -> {
                    val on = command == Command.Play
                    rebase(s, now)
                    if (s.phase == Phase.PLAYING || s.phase == Phase.PAUSED) { s.phase = if (on) Phase.PLAYING else Phase.PAUSED; s.playHold = now + HOLD_MS }
                    send(s, RemoteWire.ctl(id, if (on) "play" else "pause"), "play")
                }
                Command.Next -> { s.seekHold = Long.MIN_VALUE; send(s, RemoteWire.ctl(id, "next")) }
                Command.Prev -> { s.seekHold = Long.MIN_VALUE; send(s, RemoteWire.ctl(id, "prev")) }
                is Command.Seek -> seek(s, command.toMs, command.tile ?: s.tiles.minByOrNull { it.i }?.i ?: 0, now)
                is Command.Step -> {
                    val t = s.tiles.minByOrNull { it.i } ?: return@synchronized false
                    seek(s, positionOf(s, t, now) + command.byMs, t.i, now)
                }
                is Command.Tiles -> {
                    s.tileCount = command.n.coerceIn(1, RemoteWire.MAX_TILES)
                    s.tilesHold = now + HOLD_MS
                    send(s, RemoteWire.ctl(id, "tiles").put("n", s.tileCount), "tiles")
                }
            }
        }
        told()
        return ok
    }

    private fun seek(s: Session, to: Long, tile: Int, now: Long): Boolean {
        val t = s.tiles.firstOrNull { it.i == tile }
        val at = to.coerceAtLeast(0).let { if (t != null && t.durMs > 0) it.coerceAtMost(t.durMs) else it }
        if (t != null) {
            s.tiles = s.tiles.map { if (it.i == tile) Playing(it.i, it.item, at, it.durMs, now) else it }
            s.seekHold = now + HOLD_MS
        }
        return send(s, RemoteWire.ctl(s.id, "seek").put("toMs", at).put("tile", tile), "seek:$tile")
    }

    /** Where [t] is now: what the TV said, and the time since while it plays (never on while it's quiet). */
    private fun positionOf(s: Session, t: Playing, now: Long): Long {
        val run = if (s.phase == Phase.PLAYING) (now - t.at).coerceIn(0, QUIET_MS) else 0
        return (t.posMs + run).let { if (t.durMs > 0) it.coerceAtMost(t.durMs) else it }
    }

    private fun rebase(s: Session, now: Long) { s.tiles = s.tiles.map { Playing(it.i, it.item, positionOf(s, it, now), it.durMs, now) } }

    /* ---------- 📡 what the TV says ---------- */

    /**
     * A state came from [device] (on a server thread). It counts only for the live session bound to
     * that very device; anything else changes nothing, and the caller learns nothing either way.
     * A TV still at a session of its own that is over didn't get the stop (it lives 30 s, and the
     * TV's poll may have been down that long): it's told again. The session stays over.
     */
    internal fun state(device: DeskPairing.Device, st: RemoteWire.State) {
        synchronized(this) {
            val s = sessions[st.session]?.takeIf { it.device.id == device.id && it.device.fp == device.fp } ?: return
            if (!s.live) { if (st.state != "idle") postStop(s); return }
            if (s.private && events.realEpoch(device) != s.epoch) { end(s, Why.TV_STOPPED); return@synchronized }
            val now = clock()
            s.lastState = now
            if (st.state == "idle") { end(s, Why.TV_STOPPED); return@synchronized }
            val old = s.tiles
            val oldAt = old.associate { it.i to positionOf(s, it, now) }
            s.error = if (st.state == "error") st.error.ifEmpty { "unknown" } else ""
            if (st.state == "error") s.phase = Phase.ERROR
            else if (now >= s.playHold || (s.phase != Phase.PLAYING && s.phase != Phase.PAUSED)) s.phase = if (st.state == "playing") Phase.PLAYING else Phase.PAUSED
            val fresh = st.tiles.mapNotNull { t ->
                // Only this session's own list is looked in.
                val item = if (s.mids.getOrNull(t.item) == t.mid) t.item else s.mids.indexOf(t.mid)
                if (item < 0) return@mapNotNull null
                val was = old.firstOrNull { it.i == t.i && it.item == item }
                val kept = oldAt[t.i]?.takeIf { was != null && now < s.seekHold && kotlin.math.abs(it - t.posMs) > HOLD_SLACK_MS }
                Playing(t.i, item, kept ?: t.posMs, t.durMs, now)
            }.associateBy { it.i }.values.sortedBy { it.i }
            if (fresh.isNotEmpty() || st.tiles.isNotEmpty()) s.tiles = fresh
            // Up and down on the TV's own remote change the wall too.
            if (s.mode == Mode.WALL && st.tiles.isNotEmpty() && now >= s.tilesHold) s.tileCount = st.tiles.size
        }
        told()
    }

    /** [fp]'s private scope ended: VB TV stops its private players itself, and nothing more goes to it. */
    private fun scopeEnded(fp: String) {
        val any = synchronized(this) {
            val l = sessions.values.filter { it.live && it.private && it.device.fp == fp }
            l.forEach { end(it, Why.TV_STOPPED) }
            l.isNotEmpty()
        }
        if (any) told()
    }

    /** The ids of the devices with a session, for the route's cleaning up. */
    fun deviceIds(): Set<String> = synchronized(this) { sessions.values.mapTo(HashSet()) { it.device.id } }

    /** [deviceId] is no longer paired: its sessions go. */
    fun forgotten(deviceId: String) {
        synchronized(this) { sessions.values.filter { it.device.id == deviceId }.forEach { end(it, Why.TV_STOPPED); sessions.remove(it.id) } }
        told()
    }

    /* ---------- 🔒 the phone's own lock ---------- */

    /**
     * The phone's private area locked, whatever the cause: every session with a private video gets
     * `remote.stop` and is over, and its remote screen closes ([Why.LOCKED], also when the TV's
     * scope ended a moment earlier with the same lock).
     */
    fun phoneLocked() {
        val ids = synchronized(this) { sessions.values.filter { it.private && it.why != Why.LOCKED }.map { it.id } }
        if (ids.isEmpty()) return
        ids.forEach { lockOne(it) }
        told()
    }

    private fun lockOne(id: String) = synchronized(this) {
        val s = sessions[id] ?: return@synchronized
        val was = s.live
        end(s, Why.LOCKED)
        s.why = Why.LOCKED
        if (was) postStop(s)
    }

    /**
     * Every 2 s while something plays (on the main thread): a private session whose phone isn't in
     * the REAL private area any more (the lock timer ran out while nobody looked) stops, so does a
     * public one with a video made private since, and one whose TV stays silent is over.
     */
    fun tick() {
        val live = synchronized(this) { sessions.values.filter { it.live }.map { it.id to it.private } }
        if (live.isEmpty()) return
        var changed = false
        if (live.any { it.second } && !phoneReal()) { live.filter { it.second }.forEach { lockOne(it.first) }; changed = true }
        for ((id, private) in live) {
            if (private || kindsOf(id, again = true).none { it == Kind.PRIVATE }) continue
            synchronized(this) { sessions[id]?.takeIf { it.live }?.let { end(it, Why.STOPPED); it.items = emptyList(); postStop(it) } }
            changed = true
        }
        synchronized(this) {
            val now = clock()
            for (s in sessions.values.filter { it.live }) {
                val silent = if (s.lastState == Long.MIN_VALUE) now - s.sentAt >= START_MS else now - s.lastState >= GIVE_UP_MS
                if (silent) { end(s, Why.NO_ANSWER); postStop(s); changed = true }
            }
        }
        if (changed) told()
    }

    /* ---------- 👁 what screens show ---------- */

    fun view(id: String): View? = synchronized(this) { sessions[id]?.let { viewOf(it) } }

    /** What plays now, oldest first. */
    fun live(): List<View> = synchronized(this) { sessions.values.filter { it.live }.map { viewOf(it) } }

    private fun viewOf(s: Session): View {
        val now = clock()
        val since = if (s.lastState == Long.MIN_VALUE) s.sentAt else s.lastState
        return View(s.id, s.device.id, s.device.name, s.mode, s.tileCount, s.count, s.private, s.phase, s.why, s.error,
            s.live && now - since >= QUIET_MS, s.tiles.map { Tile(it.i, it.item, positionOf(s, it, now), it.durMs) })
    }

    /**
     * What to call item [item] of session [id]. A private one's name only when [privateScreen] (a
     * screen of the private area) asks while the phone is in the REAL one; "Clip 3 of 8" otherwise.
     */
    fun label(id: String, item: Int, privateScreen: Boolean): String {
        val (it, wasPrivate, count) = synchronized(this) {
            val s = sessions[id] ?: return ""
            Triple(s.items.getOrNull(item), s.itemPrivate.getOrNull(item) ?: s.private, s.count)
        }
        val masked = "Clip ${item + 1} of $count"
        if (it == null) return masked
        val private = wasPrivate || kindsOf(id).getOrNull(item) != Kind.PUBLIC
        return if (private && !(privateScreen && phoneReal())) masked else it.name
    }

    companion object {
        const val PRIVATE_CLOSED = "The TV's private area isn't open. Open it on the TV first."
        const val NOT_OPEN = "Open VB TV on the TV, then try again."
        const val NOT_HERE = "Only videos on this phone can play on the TV."

        /** Without a state for this long, the TV "isn't answering". */
        const val QUIET_MS = 6_000L
        /** A TV that never said anything by now didn't get the command (it lives 30 s). */
        const val START_MS = 35_000L
        /** Silent this long after it played: the session is over. */
        const val GIVE_UP_MS = 120_000L
        /** How long the phone shows what it just asked for over an older state. */
        const val HOLD_MS = 1_500L
        private const val HOLD_SLACK_MS = 3_000L
        private const val KEEP_ENDED = 8
        private val TYPES = setOf(RemoteWire.PLAY, RemoteWire.CTL, RemoteWire.STOP)

        /** The phone's hub once something used it, or null (the state route then has no session to match). */
        @Volatile var current: RemoteHub? = null; private set

        /** The phone's one hub, with its lock watch and its notification. */
        fun get(context: Context): RemoteHub = current ?: synchronized(this) {
            current ?: run {
                val app = context.applicationContext
                RemoteHub(DeskEvents.shared, { DeskPairing.get(app).devices() }, PhoneRemoteLibrary(app),
                    { Privacy.unlocked && !Privacy.decoy }, android.os.SystemClock::elapsedRealtime)
                    .also { current = it; RemoteLockStop.follow(app, it) }
            }
        }

        /** Tests only: [get] and the route use [hub] from now on (null: a new one is made when asked). */
        internal fun installForTest(hub: RemoteHub?) { current = hub }
    }
}

/** The phone's library, by the same rules the desk server lists and serves videos by. */
internal class PhoneRemoteLibrary(private val app: Context) : RemoteHub.Library {
    private val changes = AtomicLong()
    /** The private folders' real paths, worked out once: they are always in the app's own files. */
    private val files by lazy { DeskSnapshot.privateFiles(app) }

    // Kept for as long as the app runs, as the one hub is.
    init {
        val bump: () -> Unit = { changes.incrementAndGet() }
        Store.addListener(bump)
        Prefs.hiddenFoldersChanged += bump
    }

    override fun changes(): Long = changes.get()

    override fun kinds(refs: List<VideoRef>): List<RemoteHub.Kind> {
        val index = Store.privateIndex()
        val hidden = Prefs.hiddenFolders
        return refs.map { r ->
            val here = !r.isRemote && (r.uri.startsWith("content://") || r.uri.startsWith("file:"))
            when {
                !here || index.inBin(r.key) -> RemoteHub.Kind.NONE
                index.isPrivateNow(r) || index.isPrivateUri(r.uri) -> RemoteHub.Kind.PRIVATE
                DeskSnapshot.isPublic(r, index, hidden, files) -> RemoteHub.Kind.PUBLIC
                else -> RemoteHub.Kind.NONE
            }
        }
    }
}
