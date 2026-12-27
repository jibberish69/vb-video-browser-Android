package app.videobrowser.desk.clip

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.J.str
import app.videobrowser.desk.Ops
import app.videobrowser.desk.OpsQueue
import app.videobrowser.player.data.Clip
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.MarkMath
import app.videobrowser.player.util.Format
import kotlin.math.abs

/** 🎚 What the keyboard drives: the player ([app.videobrowser.desk.VlcTile]), or a stand-in in the tests. */
interface Transport {
    /** The time of the frame on screen, in ms of the video. */
    val shownMs: Long
    /** One frame's length. */
    val frameMs: Double
    /** Meant to be playing (what was asked last). */
    val going: Boolean
    /** The video played to its end. */
    val ended: Boolean
    fun resume()
    fun hold()
    fun seek(ms: Long)
    /** Pauses, one frame on. */
    fun step()
    /** Pauses, one frame back. */
    fun back()
    fun rate(r: Float)
}

/**
 * ✂ Marking one video with the keyboard (ROADMAP-5 §4): A and B, the clip that's selected, the
 * clips and marks as they are with the changes made here, and undo. Every change goes to the
 * phone as ops through [queue] (the phone stays the hub), and shows here at once.
 *
 * **What's shown** is the phone's video as last read ([sync]) with the changes made here on top
 * ([log]), until the phone's own library shows them: they are taken off once the queue has
 * nothing waiting and the library caught up ([settle]).
 *
 * **Undo** sends the opposite ops, each expecting its clip as it is now, so a change made on the
 * phone meanwhile is never lost by it. A clip deleted and brought back is a new clip on the
 * phone; [alias] lets the older history still find it.
 *
 * A time past the video's recorded length is never refused (4.21.1): the recorded length can be
 * short of what the player plays.
 *
 * Everything runs on the window's thread. [wipe] forgets everything (the private area locked).
 */
class ClipSession(
    val mid: String,
    private val player: Transport,
    video: DeskVideo?,
    private val queue: () -> OpsQueue?,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    var a by mutableStateOf<Long?>(null); private set
    var b by mutableStateOf<Long?>(null); private set
    /** The clips and marks as shown: by start, and in time order. */
    var clips by mutableStateOf<List<Clip>>(emptyList()); private set
    var marks by mutableStateOf<List<Long>>(emptyList()); private set
    var looping by mutableStateOf(false); private set
    /** The last thing to say ("Clip saved"); [noticeNo] moves with each, so the same one shows again. */
    var notice by mutableStateOf<String?>(null)
    var noticeNo by mutableStateOf(0); private set
    /** How fast it plays: 1, 2 or 4. */
    var speed by mutableStateOf(1); private set
    /** The speed it plays at when L asks for nothing faster (the speed menu). */
    var usual by mutableStateOf(1f); private set
    var helpShown by mutableStateOf(false)
    private var selectedKey by mutableStateOf<String?>(null)
    /** The selected clip as shown now, or null. */
    val selected: Clip? get() = selectedKey?.let { k -> real(k).let { id -> clips.firstOrNull { it.id == id } } }

    private var base: DeskVideo? = video
    private var baseRev = ""
    private var jumps = 0
    private var dead = false

    /** A change made here, not yet seen in the phone's library. */
    private sealed class Change {
        class Put(val id: String, val clip: Clip) : Change()
        class Set(val id: String, val fields: List<String>, val after: Clip) : Change()
        class Drop(val id: String) : Change()
        class Mark(val at: Long) : Change()
        class Unmark(val at: Long) : Change()
    }
    private val log = ArrayList<Change>()
    /** When the queue was first seen with nothing waiting since the last change (-1: not yet). */
    private var settledAt = -1L

    /** One step of the history, as it was done. */
    private sealed class Step {
        class Added(val id: String, val clip: Clip) : Step()
        class Changed(val id: String, val before: Clip, val after: Clip) : Step()
        class Deleted(val id: String, val clip: Clip) : Step()
        class Marked(val at: Long) : Step()
        class Unmarked(val at: Long) : Step()
    }
    private val done = ArrayDeque<Step>()
    private val undone = ArrayDeque<Step>()
    /** A deleted clip's id → the one it came back as. */
    private val alias = HashMap<String, String>()

    init { refresh() }

    /** The heavy files (§4.7): past about 60 Mbps the phone's Wi-Fi can't feed 4×. */
    private val top: Int get() {
        val v = base ?: return MAX_SPEED
        return if (v.ref.durationMs > 0 && v.ref.size > 0 && v.ref.size * 8 / v.ref.durationMs > HEAVY_KBPS) 2 else MAX_SPEED
    }

    /** Does what a key asks. */
    fun act(action: ClipAction) {
        if (dead) return
        if (action != ClipAction.JUMP_BACK) jumps = 0
        when (action) {
            ClipAction.SET_A -> { a = player.shownMs; if (b?.let { it <= player.shownMs } == true) b = null; if (b == null) looping = false }
            ClipAction.SET_B -> { b = player.shownMs; if (a?.let { it >= player.shownMs } == true) a = null; if (a == null) looping = false }
            ClipAction.GO_A -> a?.let(::go) ?: say("Set A first (I)")
            ClipAction.GO_B -> b?.let { looping = false; go(it) } ?: say("Set B first (O)")
            ClipAction.SAVE -> save()
            ClipAction.FASTER -> faster()
            ClipAction.PAUSE -> pause()
            ClipAction.JUMP_BACK -> {
                val s = JUMPS_MS[jumps.coerceAtMost(JUMPS_MS.size - 1)]
                jumps++
                go(player.shownMs - s)
            }
            ClipAction.FRAME_NEXT -> { calm(); player.step() }
            ClipAction.FRAME_BACK -> { calm(); player.back() }
            ClipAction.SECOND_NEXT -> go(player.shownMs + 1_000)
            ClipAction.SECOND_BACK -> go(player.shownMs - 1_000)
            ClipAction.POINT_BACK -> point(-1)
            ClipAction.POINT_NEXT -> point(1)
            ClipAction.MARK -> mark()
            ClipAction.UNMARK -> unmark()
            ClipAction.LOOP -> loop()
            ClipAction.CLIP_NEXT -> select(1)
            ClipAction.CLIP_BACK -> select(-1)
            ClipAction.RATE_0, ClipAction.RATE_1, ClipAction.RATE_2, ClipAction.RATE_3, ClipAction.RATE_4, ClipAction.RATE_5 ->
                rate(action.ordinal - ClipAction.RATE_0.ordinal)
            ClipAction.DELETE -> delete()
            ClipAction.CLEAR -> if (helpShown) helpShown = false else { a = null; b = null; looping = false; selectedKey = null }
            ClipAction.UNDO -> undo()
            ClipAction.REDO -> redo()
            ClipAction.HELP -> helpShown = !helpShown
        }
    }

    /* ---------- playing ---------- */

    private fun go(ms: Long) = player.seek(ms.coerceAtLeast(0))

    /** Back to the usual speed (K, a step, the ⏸ button). */
    private fun calm() { if (speed != 1) { speed = 1; player.rate(usual) } }

    /** ⏩ Plays at [r] from now on (the speed menu). */
    fun playAt(r: Float) { if (dead) return; speed = 1; usual = r; player.rate(r) }

    fun pause() { calm(); player.hold() }

    /** ▶ / ⏸ (the button). */
    fun playPause() { if (dead) return; jumps = 0; if (player.going) pause() else { calm(); player.resume() } }

    private fun faster() {
        if (!player.going) { calm(); player.resume(); return }
        val next = speed * 2
        if (next > top) { if (top < MAX_SPEED) say("${top}× is the fastest for this file over Wi-Fi"); return }
        speed = next
        player.rate(next.toFloat())
    }

    /** The mark or clip edge before or after the frame on screen. */
    private fun point(way: Int) {
        val at = player.shownMs
        val slack = player.frameMs * 0.75
        val points = (marks + clips.flatMap { listOf(it.start, it.end) }).distinct().sorted()
        val to = if (way > 0) points.firstOrNull { it > at + slack } else points.lastOrNull { it < at - slack }
        if (to != null) go(to) else say(if (way > 0) "No mark or clip after this" else "No mark or clip before this")
    }

    private fun loop() {
        if (looping) { looping = false; return }
        val from = a
        if (from == null || b == null) { say("Set A and B first (I and O)"); return }
        looping = true
        go(from)
        player.resume()
    }

    /** The frame on screen moved on (or the video ended): B goes back to A while looping. */
    fun tick() {
        val from = a ?: return
        val to = b ?: return
        if (dead || !looping || !(player.going || player.ended)) return
        if (player.ended || player.shownMs >= to) {
            val again = player.ended
            go(from)
            if (again) player.resume()
        }
    }

    /* ---------- the clips ---------- */

    private fun save() {
        val from = a
        val to = b
        if (from == null || to == null) { say("Set A and B first (I and O)"); return }
        if (to - from < ClipPlan.MIN_CLIP_MS) { say("A clip is at least 0.2 s long"); return }
        val q = ready() ?: return
        val sel = selected
        if (sel != null) {
            if (change(q, sel, sel.copy(start = from, end = to))) say("Clip changed")
            return
        }
        add(q, Clip(id = "", start = from, end = to))
        a = null
        b = null
        looping = false
        say("Clip saved")
    }

    private fun rate(stars: Int) {
        val sel = selected ?: return say("Select a clip first (Tab)")
        val q = ready() ?: return
        change(q, sel, sel.copy(rating = stars))
    }

    private fun delete() {
        val sel = selected ?: return say("Select a clip first (Tab)")
        val q = ready() ?: return
        drop(q, sel)
        did(Step.Deleted(sel.id, sel))
        selectedKey = null
        say("Clip deleted. Ctrl+Z brings it back")
    }

    /** Selects the next or previous clip (from the one selected, or from the frame on screen), and takes its A and B. */
    private fun select(way: Int) {
        if (clips.isEmpty()) return say("No clips in this video yet")
        val i = selected?.let { s -> clips.indexOfFirst { it.id == s.id } } ?: -1
        val to = when {
            i >= 0 -> Math.floorMod(i + way, clips.size)
            way > 0 -> clips.indexOfFirst { it.start >= player.shownMs }.let { if (it < 0) 0 else it }
            else -> clips.indexOfLast { it.start < player.shownMs }.let { if (it < 0) clips.size - 1 else it }
        }
        pick(clips[to])
    }

    /** Selects [c] (Tab, or a click on it) and goes to its start. */
    fun pick(c: Clip) {
        if (dead) return
        selectedKey = c.id
        a = c.start
        b = c.end
        looping = false
        go(c.start)
    }

    private fun mark() {
        val at = player.shownMs
        val q = ready() ?: return
        if (MarkMath.add(marks, at) == null) return say("There's a mark here already")
        q.add(Ops.markAdd(mid, at))
        did(Step.Marked(at))
        record(Change.Mark(at))
    }

    private fun unmark() {
        val at = marks.minByOrNull { abs(it - player.shownMs) } ?: return say("No marks in this video")
        val q = ready() ?: return
        q.add(Ops.markDelete(mid, at))
        did(Step.Unmarked(at))
        record(Change.Unmark(at))
        say("Mark at ${Format.hundredths(at)} deleted")
    }

    /* ---------- ops ---------- */

    private fun ready(): OpsQueue? {
        if (base == null) { say("This video is no longer on the phone"); return null }
        return queue() ?: run { say("Can't save to the phone right now"); null }
    }

    /** `clip.add`; gives the new clip's (pending) id. */
    private fun add(q: OpsQueue, c: Clip, history: Boolean = true): String {
        val op = Ops.clipAdd(mid, c)
        val id = Ops.pending(op.str("id"))
        q.add(op)
        if (history) did(Step.Added(id, c.copy(id = id)))
        record(Change.Put(id, c.copy(id = id)))
        return id
    }

    /** `clip.set` from [before] (as shown) to [after]. False when nothing differs. */
    private fun change(q: OpsQueue, before: Clip, after: Clip, history: Boolean = true): Boolean {
        val op = Ops.clipSet(mid, before.id, before, after) ?: return false
        q.add(op)
        if (history) did(Step.Changed(before.id, before, after))
        record(Change.Set(before.id, Ops.changedFields(before, after), after))
        return true
    }

    private fun drop(q: OpsQueue, c: Clip) {
        q.add(Ops.clipDelete(mid, c.id, c))
        record(Change.Drop(c.id))
    }

    private fun did(s: Step) {
        done.addLast(s)
        while (done.size > MAX_HISTORY) done.removeFirst()
        undone.clear()
    }

    private fun record(c: Change) { log += c; settledAt = -1; refresh() }

    private fun undo() {
        val s = done.lastOrNull() ?: return say("Nothing to undo")
        val q = ready() ?: return
        done.removeLast()
        when (s) {
            is Step.Added -> clip(s.id)?.let { drop(q, it) } ?: return gone()
            is Step.Changed -> clip(s.id)?.let { change(q, it, only(it, s.after, s.before), history = false) } ?: return gone()
            is Step.Deleted -> again(q, s.id, s.clip)
            is Step.Marked -> { q.add(Ops.markDelete(mid, s.at)); record(Change.Unmark(s.at)) }
            is Step.Unmarked -> { q.add(Ops.markAdd(mid, s.at)); record(Change.Mark(s.at)) }
        }
        undone.addLast(s)
        say("Undone")
    }

    private fun redo() {
        val s = undone.lastOrNull() ?: return say("Nothing to redo")
        val q = ready() ?: return
        undone.removeLast()
        when (s) {
            is Step.Added -> again(q, s.id, s.clip)
            is Step.Changed -> clip(s.id)?.let { change(q, it, only(it, s.before, s.after), history = false) } ?: return gone()
            is Step.Deleted -> clip(s.id)?.let { drop(q, it) } ?: return gone()
            is Step.Marked -> { q.add(Ops.markAdd(mid, s.at)); record(Change.Mark(s.at)) }
            is Step.Unmarked -> { q.add(Ops.markDelete(mid, s.at)); record(Change.Unmark(s.at)) }
        }
        done.addLast(s)
        say("Done again")
    }

    /** A deleted clip comes back as a new one; the history's older steps still find it by [id]. */
    private fun again(q: OpsQueue, id: String, c: Clip) {
        val from = real(id)
        val new = add(q, c.copy(id = ""), history = false)
        alias[from] = new
        if (from != id) alias[id] = new
        refresh()
    }

    private fun gone() = say("That clip was deleted on the phone")

    /** [now] with only the fields that differ between [from] and [to] taken from [to]. */
    private fun only(now: Clip, from: Clip, to: Clip): Clip = put(now, Ops.changedFields(from, to), to)

    private fun clip(id: String): Clip? = real(id).let { r -> clips.firstOrNull { it.id == r } }

    /** What [id] goes by now: the clip it came back as, and the phone's id once its add is back. */
    private fun real(id: String): String {
        var at = id
        while (true) at = alias[at] ?: break
        val known = queue()?.clipIdFor(at) ?: at
        return if (known != at && alias[known] != null) real(known) else known
    }

    /* ---------- the phone's side ---------- */

    /** The phone's library was read: [video] as it is there now (null: it isn't there any more), at [rev]. */
    fun sync(video: DeskVideo?, rev: String) {
        if (dead) return
        base = video
        baseRev = rev
        settle()
        refresh()
    }

    /**
     * Takes the changes made here off the phone's library once it has them. Asked again every
     * moment while the player is open: a change the phone refused never shows in its library, so
     * after [SETTLE_MS] with nothing waiting, the phone's library is what counts. Not while that
     * library is still being read ([reading]): a big one on a busy Wi-Fi takes longer.
     */
    fun settle(reading: Boolean = false) {
        if (dead || log.isEmpty()) return
        val q = queue() ?: return
        if (q.waiting > 0) { settledAt = -1; return }
        if (settledAt < 0 || reading) settledAt = now()
        val v = base ?: run { log.clear(); refresh(); return }
        val (c, m) = overlay(v)
        val shows = c.map(::bare) == v.clips.sortedWith(ORDER).map(::bare) && m == v.marks.sorted()
        if (shows || (q.rev.isNotEmpty() && q.rev == baseRev) || now() - settledAt >= SETTLE_MS) {
            log.clear()
            refresh()
        }
    }

    private fun bare(c: Clip) = c.copy(created = 0)

    /** What's shown, worked out again. */
    private fun refresh() {
        val v = base
        val (c, m) = if (v == null) emptyList<Clip>() to emptyList() else overlay(v)
        clips = c
        marks = m
        if (selectedKey != null && selected == null) selectedKey = null
    }

    private fun overlay(v: DeskVideo): Pair<List<Clip>, List<Long>> {
        val byId = LinkedHashMap<String, Clip>()
        for (c in v.clips) byId[c.id] = c
        var m: List<Long> = v.marks.sorted()
        fun id(raw: String) = queue()?.clipIdFor(raw) ?: raw
        for (ch in log) when (ch) {
            is Change.Put -> id(ch.id).let { r -> if (r !in byId) byId[r] = ch.clip.copy(id = r) }
            is Change.Set -> id(ch.id).let { r -> byId[r]?.let { byId[r] = put(it, ch.fields, ch.after) } }
            is Change.Drop -> byId.remove(id(ch.id))
            is Change.Mark -> m = MarkMath.add(m, ch.at) ?: m
            is Change.Unmark -> m = m - ch.at
        }
        return byId.values.sortedWith(ORDER) to m
    }

    private fun put(c: Clip, fields: List<String>, from: Clip): Clip = fields.fold(c) { x, f ->
        when (f) {
            "start" -> x.copy(start = from.start)
            "end" -> x.copy(end = from.end)
            "repeat" -> x.copy(repeat = from.repeat)
            "rating" -> x.copy(rating = from.rating)
            "name" -> x.copy(name = from.name)
            "tags" -> x.copy(tags = from.tags)
            "zoom" -> x.copy(zoom = from.zoom)
            "on" -> x.copy(on = from.on)
            else -> x
        }
    }

    /** Whether [c] is the selected clip. */
    fun isSelected(c: Clip): Boolean = selected?.id == c.id

    fun say(text: String) { if (dead) return; notice = text; noticeNo++ }

    /** Forgets everything: A, B, the clips and marks, and the history. Nothing happens here any more. */
    fun wipe() {
        dead = true
        a = null
        b = null
        looping = false
        selectedKey = null
        notice = null
        helpShown = false
        log.clear()
        done.clear()
        undone.clear()
        alias.clear()
        base = null
        clips = emptyList()
        marks = emptyList()
    }

    companion object {
        const val MAX_SPEED = 4
        const val HEAVY_KBPS = 60_000L
        const val MAX_HISTORY = 200
        /** How long the phone's library may take to show a batch it took. */
        const val SETTLE_MS = 5_000L
        val JUMPS_MS = longArrayOf(2_000, 4_000, 8_000)
        private val ORDER = compareBy<Clip>({ it.start }, { it.end }, { it.id })

        /** The line under the video. */
        fun waitingText(waiting: Int): String = when (waiting) {
            0 -> "✓ Saved to phone"
            1 -> "⏳ 1 change waiting for the phone"
            else -> "⏳ $waiting changes waiting for the phone"
        }
    }
}
