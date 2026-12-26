package app.videobrowser.player.edits

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.util.UnstableApi
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.EditPlan.Mark
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * 🎬 Edit tools for a tile playing an edit: mark where a boring stretch starts (A) and ends (B)
 * and cut it out, start or end the part playing here, and change the parts: order, speed,
 * framing. Every change is saved at once; ↩ Undo takes it back.
 */
@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
class EditPanel(context: Context, private val activity: PlayerActivity) : LinearLayout(context) {
    var tile: VideoTile? = null
        private set
    private var editId: String? = null
    private var a: Mark? = null
    private var b: Mark? = null

    /** Which of A and B are set. */
    fun marksSet() = (a != null) to (b != null)
    private var target = 'A'
    /** What the part list shows, so it is only rebuilt when that changes. */
    private var painted: Pair<Edit?, Int>? = null

    private val header: TextView
    private val aLabel: TextView
    private val bLabel: TextView
    private val targetLabel: TextView
    private val listTitle: TextView
    private val undoButton: TextView
    /** 1 · Trim: the video's pictures with the edit's start and end as handles (an edit of one part). */
    private val trim: app.videobrowser.player.clips.TrimBar
    private val trimLabel: TextView
    private val tick = object : Runnable {
        override fun run() {
            val t = tile ?: return
            onePart()?.let { p -> trim.setVideo(p.video.uri, maxOf(activity.videoLength(p.video), p.end)); trim.playhead = t.editMark().at }
            postDelayed(this, 200)
        }
    }
    private val list = LinearLayout(context)

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.panel_bg)
        setPadding(dp(12), dp(8), dp(12), dp(10))
        isClickable = true // keep touches from reaching the videos underneath

        header = context.text("🎬 Edit", 15f, R.color.text, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(header, lp(0, WRAP, 1f))
            addView(context.barButton("✏", "Rename the edit") { rename() })
            addView(context.iconButton(R.drawable.ic_help, "What the buttons do") { activity.editTips(force = true) }.named("edit:help"))
            addView(context.iconButton(R.drawable.ic_close, "Close the edit tools") { activity.hideEdit() })
        }, lp(MATCH, WRAP))

        // 1 · Trim: where the new video starts and ends (the usual first cut), and save it.
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(context.text("1 · Trim the start and end", 13f, R.color.muted, bold = true), lp(0, WRAP, 1f))
            addView(context.pill("⬇ Save as a video") { tile?.let { activity.saveEditAsVideo(it) } }.named("edit:save"), lp(WRAP, WRAP))
        }, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        trim = app.videobrowser.player.clips.TrimBar(context, object : app.videobrowser.player.clips.TrimBar.Listener {
            override fun onMark(which: Char, ms: Long, done: Boolean) = trimTo(which, ms, done)
            override fun onScrub(ms: Long, done: Boolean) {
                val p = onePart() ?: return
                tile?.seekEdit(Mark(0, ms.coerceIn(p.start, p.end)), exact = done)
            }
        }).apply { named("edit:trim") }
        addView(trim, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        trimLabel = context.text("", 13f, R.color.text)
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(trimLabel, lp(0, WRAP, 1f))
            // The part playing: start it or end it here (cutting what comes before or after, in that part).
            addView(context.pill("[ Start here") { startHere() }.apply { contentDescription = "Start here: cut what comes before" }.named("edit:starthere"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(context.pill("End here ]") { endHere() }.apply { contentDescription = "End here: cut what comes after" }.named("edit:endhere"), lp(WRAP, WRAP))
        }, lp(MATCH, WRAP))

        // 2 · Cut out parts inside (A to B).
        addView(context.text("2 · Cut out parts inside", 13f, R.color.muted, bold = true).apply { setPadding(0, dp(8), 0, 0) }, lp(MATCH, WRAP))
        aLabel = mark('A')
        bLabel = mark('B')
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(aLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set A") { setMark('A') }.named("edit:a"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(bLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set B") { setMark('B') }.named("edit:b"), lp(WRAP, WRAP))
        }, lp(MATCH, WRAP))

        targetLabel = context.text("", 13f, R.color.muted)
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(targetLabel, lp(0, WRAP, 1f))
            for ((label, ms) in listOf("−1 s" to -1000L, "−0.1" to -100L, "+0.1" to 100L, "+1 s" to 1000L)) {
                addView(context.barButton(label, "Move the mark $label") { nudge(ms) }.apply { textSize = 14f })
            }
        }, lp(MATCH, WRAP).apply { topMargin = dp(2) })

        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // A to B: cut it out, keep only it, or make it a clip of its own.
            addView(context.pill("✂ Cut A–B", primary = true) { cut() }.named("edit:cut"), lp(0, WRAP, 1.1f).apply { marginEnd = dp(6) })
            addView(context.pill("▣ Keep A–B") { keepOnly() }.named("edit:keep"), lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
            addView(context.pill("★ As a clip") { asClip() }.named("edit:asclip"), lp(0, WRAP, 1f))
        }, lp(MATCH, WRAP).apply { topMargin = dp(4) })

        listTitle = context.text("", 13f, R.color.muted).apply { setPadding(0, dp(8), 0, dp(2)) }
        undoButton = context.barButton("↩ Undo", "Undo the last change") { tile?.undoEdit(); paint(force = true) }.apply { textSize = 14f }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(listTitle, lp(0, WRAP, 1f))
            addView(undoButton)
            addView(context.pill("⏬ Add a video") { tile?.let { activity.pickNext(it) } }, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP))
        list.orientation = VERTICAL
        addView(ScrollView(context).apply { addView(list) }, lp(MATCH, 0, 1f))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // At most a little over half the screen, so the video stays in view above.
        val cap = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }

    private fun mark(which: Char) = context.text("", 15f, R.color.text, bold = true).apply {
        setPadding(dp(4), dp(8), dp(4), dp(8))
        setOnClickListener { target = which; paint() }
    }

    fun bind(t: VideoTile) {
        if (tile !== t || editId != t.edit?.id) {
            a = null; b = null; target = 'A'
        }
        tile = t
        editId = t.edit?.id
        paint(force = true)
        removeCallbacks(tick)
        post(tick)
    }

    fun unbind() {
        tile = null
        removeCallbacks(tick)
        trim.release()
        app.videobrowser.player.clips.TrimBar.forgetAll()
    }

    /** For tests: the trim strip. */
    internal fun trimBar() = trim

    /** The edit's one part (the strip trims it); null when it has several. */
    private fun onePart(): EditPart? = parts().singleOrNull()

    /** A handle dragged: the times show as it moves; let go, the edit starts (or ends) there. */
    private fun trimTo(which: Char, ms: Long, done: Boolean) {
        val t = tile ?: return
        val e = t.edit ?: return
        val p = onePart() ?: return
        val start = if (which == 'A') ms else p.start
        val end = if (which == 'B') ms else p.end
        paintTrim(start, end)
        if (!done || (start == p.start && end == p.end)) return
        if (end - start < EditPlan.MIN_PART_MS) { paint(force = true); return }
        val np = p.copy(start = start, end = end)
        // After the start moves: plays from the new start. After the end: the last two seconds, to see it.
        val at = if (which == 'A') 0L else (EditPlan.totalMs(listOf(np)) - 2_000).coerceAtLeast(0)
        change(e.copy(parts = listOf(np)), at, if (which == 'A') "Starts at ${Format.precise(start)}" else "Ends at ${Format.precise(end)}")
    }

    private fun paintTrim(start: Long, end: Long) {
        trimLabel.text = "${Format.precise(start)} to ${Format.precise(end)} · ${Format.dur(end - start)}"
    }

    /** The tile moved on to another part, left the edit, or the edit changed. */
    fun onTileChanged() {
        val t = tile ?: return
        if (t.mode != VideoTile.Mode.EDIT) { activity.hideEdit(); return }
        if (editId != t.edit?.id) bind(t) else paint()
    }

    private fun parts(): List<EditPart> = tile?.editParts ?: emptyList()

    /* ---------- marks ---------- */

    private fun setMark(which: Char) {
        val t = tile ?: return
        val m = t.editMark()
        if (which == 'A') {
            a = m
            if (b?.let { it <= m } == true) b = null
        } else {
            b = m
            if (a?.let { it >= m } == true) a = null
        }
        target = which
        paint()
    }

    private fun nudge(ms: Long) {
        val t = tile ?: return
        val parts = parts()
        if (parts.isEmpty()) return
        val now = (if (target == 'A') a else b) ?: t.editMark()
        val moved = EditPlan.clamp(parts, Mark(now.index, now.at + ms))
        if (target == 'A') a = moved else b = moved
        // Show the exact frame at the mark.
        t.seekEdit(moved, exact = true)
        paint()
    }

    /** The edit's time at [m] (parts at their speeds). */
    private fun timeOf(m: Mark): Long {
        val parts = parts()
        val c = EditPlan.clamp(parts, m)
        return EditPlan.timeAt(parts, c.index, c.at - parts[c.index].start)
    }

    /* ---------- changes ---------- */

    private fun change(e: Edit, atMs: Long, note: String?) {
        val t = tile ?: return
        val wasDraft = t.editDraft
        val accepted = t.changeEdit(e, atMs)
        a = null; b = null; target = 'A'
        // ⏱ Refused: the reason is already on screen, and nothing changed or was saved to say so.
        if (!accepted) { paint(force = true); return }
        val saved = t.edit
        val msg = when {
            wasDraft && saved != null -> (note?.let { "$it. " } ?: "") + "Saved as “${saved.name}” in 🎬 My edits"
            else -> note
        }
        msg?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        paint(force = true)
    }

    private fun cut() {
        val t = tile ?: return
        val e = t.edit ?: return
        val x = a
        val y = b
        if (x == null || y == null || timeOf(y) - timeOf(x) < EditPlan.MIN_PART_MS) {
            Toast.makeText(context, "Set A where a boring part starts and B where it ends, then ✂ Cut", Toast.LENGTH_SHORT).show()
            return
        }
        val (left, next) = EditPlan.cut(e.parts, x, y)
        if (left.isEmpty()) {
            Toast.makeText(context, "That would cut out everything", Toast.LENGTH_SHORT).show()
            return
        }
        val removed = EditPlan.totalMs(e.parts) - EditPlan.totalMs(left)
        // Plays on just after the cut (or from the start, if the cut went to the end).
        val at = if (next < left.size) EditPlan.startOf(left, next) else 0L
        change(e.copy(parts = left), at, "Cut ${Format.precise(removed)}")
    }

    /** ▣ Only A to B stays; the rest of the edit goes (↩ Undo brings it back). */
    private fun keepOnly() {
        val t = tile ?: return
        val e = t.edit ?: return
        val x = a
        val y = b
        if (x == null || y == null || timeOf(y) - timeOf(x) < EditPlan.MIN_PART_MS) {
            Toast.makeText(context, "Set A where the part to keep starts and B where it ends, then ▣ Keep", Toast.LENGTH_SHORT).show()
            return
        }
        val kept = EditPlan.keep(e.parts, x, y)
        if (kept.isEmpty()) return
        change(e.copy(parts = kept), 0, "Kept ${Format.precise(EditPlan.totalMs(kept))}")
    }

    /** ★ A to B saved as a clip of its video (a smaller clip out of a bigger one); the edit stays as it is. */
    private fun asClip() {
        val x = a
        val y = b
        val parts = parts()
        if (x == null || y == null || timeOf(y) - timeOf(x) < EditPlan.MIN_PART_MS) {
            Toast.makeText(context, "Set A and B around the part to save as a clip", Toast.LENGTH_SHORT).show()
            return
        }
        val s = EditPlan.clamp(parts, minOf(x, y))
        val e = EditPlan.clamp(parts, maxOf(x, y))
        if (s.index != e.index) {
            Toast.makeText(context, "A and B must be in the same part (one video)", Toast.LENGTH_SHORT).show()
            return
        }
        val p = parts[s.index]
        app.videobrowser.player.data.Store.addClip(p.video, s.at, e.at, 1, 0, p.zoom)
        Toast.makeText(context, "Saved as a clip of ${p.video.name.substringBeforeLast('.')} (${Format.precise(s.at)}–${Format.precise(e.at)}), in ✂ Clips", Toast.LENGTH_LONG).show()
        this.a = null; this.b = null; target = 'A'
        paint(force = true)
    }

    private fun startHere() {
        val t = tile ?: return
        val e = t.edit ?: return
        val m = t.editMark()
        val parts = EditPlan.startAt(e.parts, m.index, m.at)
        if (parts == null) { Toast.makeText(context, "Too close to the end of this part", Toast.LENGTH_SHORT).show(); return }
        change(e.copy(parts = parts), EditPlan.startOf(parts, m.index), "This part starts here now")
    }

    private fun endHere() {
        val t = tile ?: return
        val e = t.edit ?: return
        val m = t.editMark()
        val parts = EditPlan.endAt(e.parts, m.index, m.at)
        if (parts == null) { Toast.makeText(context, "Too close to the start of this part", Toast.LENGTH_SHORT).show(); return }
        val next = m.index + 1
        change(e.copy(parts = parts), if (next < parts.size) EditPlan.startOf(parts, next) else 0L, "This part ends here now")
    }

    private fun movePart(i: Int, by: Int) {
        val e = tile?.edit ?: return
        val parts = EditPlan.move(e.parts, i, by)
        if (parts == e.parts) return
        change(e.copy(parts = parts), EditPlan.startOf(parts, i + by), null)
    }

    private fun removePart(i: Int) {
        val e = tile?.edit ?: return
        if (e.parts.size <= 1) {
            Toast.makeText(context, "An edit needs at least one part. To get rid of it, delete it in 🎬 My edits.", Toast.LENGTH_LONG).show()
            return
        }
        val parts = e.parts.toMutableList().also { it.removeAt(i) }
        change(e.copy(parts = parts), EditPlan.startOf(parts, i.coerceAtMost(parts.lastIndex)), "Part removed (↩ Undo brings it back)")
    }

    private fun setZoom(i: Int, z: Zoom?) {
        val t = tile ?: return
        val e = t.edit ?: return
        val parts = e.parts.toMutableList()
        parts[i] = parts[i].copy(zoom = z?.takeIf { it.isZoomed })
        val m = t.editMark()
        val at = if (m.index == i) EditPlan.timeAt(parts, i, m.at - parts[i].start) else EditPlan.startOf(parts, i)
        change(e.copy(parts = parts), at, if (z?.isZoomed == true) "This part keeps this zoom" else "This part shows the whole picture")
    }

    private fun chooseSpeed(i: Int, anchor: View) {
        val t = tile ?: return
        val e = t.edit ?: return
        val now = e.parts[i].speed
        PopupMenu(context, anchor).apply {
            EditPlan.speeds.forEachIndexed { k, s -> menu.add(0, k, k, (if (s == now) "✓ " else "") + Format.speed(s)) }
            setOnMenuItemClickListener { item ->
                val parts = e.parts.toMutableList()
                parts[i] = parts[i].copy(speed = EditPlan.speeds[item.itemId])
                val m = t.editMark()
                val at = if (m.index == i) EditPlan.timeAt(parts, i, m.at - parts[i].start) else EditPlan.startOf(parts, i)
                change(e.copy(parts = parts), at, null)
                true
            }
            show()
        }
    }

    private fun rename() {
        val t = tile ?: return
        val e = t.edit ?: return
        val input = EditText(context).apply {
            setText(e.name)
            setSingleLine()
            selectAll()
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(context)
            .setTitle("Name of the edit")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) { t.renameEdit(name); paint(force = true) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun partMenu(i: Int, anchor: View) {
        val t = tile ?: return
        val p = t.editParts.getOrNull(i) ?: return
        PopupMenu(context, anchor).apply {
            if (i > 0) menu.add(0, 7, 0, "▶ Preview the join into this part")
            menu.add(0, 1, 1, "▶ Play from here")
            menu.add(0, 2, 2, "⬆ Earlier")
            menu.add(0, 3, 3, "⬇ Later")
            menu.add(0, 4, 4, "🔍 Keep the current zoom for this part")
            if (p.zoom != null) menu.add(0, 5, 5, "↩ Whole picture for this part")
            menu.add(0, 6, 6, "🗑 Remove this part")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    7 -> EditPlan.leadIntoPart(t.editParts, i)?.let { from ->
                        t.seekEdit(from, exact = true)
                        t.player.play()
                    }
                    1 -> { t.seekEdit(Mark(i, p.start)); t.player.play() }
                    2 -> movePart(i, -1)
                    3 -> movePart(i, 1)
                    4 -> setZoom(i, t.currentZoom())
                    5 -> setZoom(i, null)
                    6 -> removePart(i)
                }
                true
            }
            show()
        }
    }

    /* ---------- painting ---------- */

    fun paint(force: Boolean = false) {
        val t = tile
        val e = t?.edit
        header.text = "🎬 " + (e?.name ?: "Edit")
        aLabel.text = "A " + (a?.let { Format.precise(timeOf(it)) } ?: "–")
        bLabel.text = "B " + (b?.let { Format.precise(timeOf(it)) } ?: "–")
        val accent = context.color(R.color.accent)
        aLabel.setTextColor(if (target == 'A') accent else context.color(R.color.text))
        bLabel.setTextColor(if (target == 'B') accent else context.color(R.color.text))
        val x = a
        val y = b
        targetLabel.text = "Move $target" + if (x != null && y != null && y > x) {
            String.format(java.util.Locale.US, " · cuts %.1f s", (timeOf(y) - timeOf(x)) / 1000.0)
        } else ""
        // The strip for an edit of one video part; with several parts, Start here and End here work on the part playing.
        val one = onePart()
        trim.visibility = if (one != null) VISIBLE else GONE
        if (one != null) {
            val whole = maxOf(activity.videoLength(one.video), one.end)
            trim.setVideo(one.video.uri, whole)
            // A short part of a long video (a clip being edited): the strip shows it close up, a little room
            // either side, and follows it as it's trimmed (not while a handle is held).
            if (!trim.isDragging) {
                if (one.end - one.start < whole / 2) {
                    val pad = maxOf((one.end - one.start) / 10, 1_000L)
                    trim.zoomTo((one.start - pad).coerceAtLeast(0)..(one.end + pad).coerceAtMost(whole))
                } else if (trim.zoomed) trim.zoomTo(null)
            }
            trim.setMarks(one.start, one.end, emptyList())
            paintTrim(one.start, one.end)
        } else {
            trimLabel.text = "Several parts: [ and ] trim the part playing"
        }
        undoButton.isEnabled = t?.canUndoEdit() == true
        undoButton.alpha = if (undoButton.isEnabled) 1f else 0.4f
        val now = e to (t?.editIndex() ?: -1)
        if (!force && now == painted) return
        painted = now
        paintList(t, e)
    }

    private fun paintList(t: VideoTile?, e: Edit?) {
        list.removeAllViews()
        if (t == null || e == null) return
        val total = EditPlan.totalMs(e.parts)
        listTitle.text = "${if (e.parts.size == 1) "1 part" else "${e.parts.size} parts"} · plays ${Format.dur(total)}"
        val playing = t.editIndex()
        e.parts.forEachIndexed { i, p -> list.addView(partRow(i, p, i == playing, e.parts.size)) }
    }

    private fun partRow(i: Int, p: EditPart, playing: Boolean, count: Int): View {
        val c = context
        val label = c.text(
            (if (playing) "▶ " else "${i + 1}. ") + p.video.name.substringBeforeLast('.') + "\n" +
                "${Format.precise(p.start)}–${Format.precise(p.end)}" +
                (p.zoom?.let { "  🔍" + String.format(java.util.Locale.US, "%.1f×", it.s) } ?: ""),
            13f, if (playing) R.color.accent else R.color.text,
        ).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { tile?.seekEdit(Mark(i, p.start)) }
        }
        return LinearLayout(c).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label, lp(0, WRAP, 1f))
            addView(c.barButton(Format.speed(p.speed), "Speed of this part") { v -> chooseSpeed(i, v) }.apply { textSize = 14f })
            if (i > 0) addView(c.barButton("↑", "Play this part earlier") { movePart(i, -1) }.apply { textSize = 15f })
            if (i < count - 1) addView(c.barButton("↓", "Play this part later") { movePart(i, 1) }.apply { textSize = 15f })
            addView(c.iconButton(R.drawable.ic_more, "More for this part") { v -> partMenu(i, v) })
        }
    }
}
