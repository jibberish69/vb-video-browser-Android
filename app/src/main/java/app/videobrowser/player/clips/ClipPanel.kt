package app.videobrowser.player.clips

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.SeekParameters
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Store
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
 * ✂ Clip tools for one video: mark A and B, nudge them, preview the loop, save it as a clip
 * (with stars, a repeat count and the current zoom), and play or manage saved clips.
 */
@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
class ClipPanel(context: Context, private val activity: PlayerActivity) : LinearLayout(context), TrimBar.Listener {
    var tile: VideoTile? = null
        private set
    private var videoKey: String? = null
    private var a = -1L
    private var b = -1L

    /** Which of A and B are set. */
    fun marksSet() = (a >= 0) to (b >= 0)
    private var target = 'A'
    private var repeat = 1
    private var rating = 0

    private val header: TextView
    private val aLabel: TextView
    private val bLabel: TextView
    private val targetLabel: TextView
    private val repeatButton: TextView
    private val starsRow = LinearLayout(context)
    private val list = LinearLayout(context)
    private val listTitle: TextView
    private val loopAll: TextView
    /** ⬇ All this video's clips as one new video file. */
    private val saveAll: TextView
    /** 🎞 The strip of pictures with A and B to drag. */
    private val trim = TrimBar(context, this).apply { named("clip:trim") }
    private val zoomButton: TextView
    private var lastSeekAt = 0L
    private val tick = object : Runnable {
        override fun run() {
            val t = tile ?: return
            trim.setVideo(t.ref?.uri, t.duration())
            trim.playhead = t.position()
            postDelayed(this, 200)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.panel_bg)
        setPadding(dp(12), dp(8), dp(12), dp(10))
        isClickable = true // keep touches from reaching the videos underneath

        header = context.text("✂ Clips", 15f, R.color.text, bold = true)
        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(header, lp(0, WRAP, 1f))
            addView(context.iconButton(R.drawable.ic_help, "What the buttons do") { activity.clipTips(force = true) }.named("clip:help"))
            addView(context.iconButton(R.drawable.ic_close, "Close the clip tools") { activity.hideClips() })
        }
        addView(top, lp(MATCH, WRAP))

        aLabel = mark('A')
        bLabel = mark('B')
        val marks = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(aLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set A") { setMark('A') }.named("clip:a"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(bLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set B") { setMark('B') }.named("clip:b"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(context.pill("⚡ Quick") { quick() })
        }
        addView(marks, lp(MATCH, WRAP))
        addView(trim, lp(MATCH, WRAP).apply { topMargin = dp(4) })

        targetLabel = context.text("", 13f, R.color.muted)
        val nudges = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(targetLabel, lp(0, WRAP, 1f))
            for ((label, ms) in listOf("−1 s" to -1000L, "−0.1" to -100L, "+0.1" to 100L, "+1 s" to 1000L)) {
                addView(context.barButton(label, "Move the mark $label") { nudge(ms) }.apply { textSize = 14f })
            }
        }
        zoomButton = context.barButton("🔍", "Close up on the clip in the strip (again: the whole video)") { toggleZoom() }.apply { textSize = 14f; named("clip:zoom") }
        nudges.addView(zoomButton)
        addView(nudges, lp(MATCH, WRAP).apply { topMargin = dp(2) })

        repeatButton = context.barButton("1×", "How many times the clip plays") { cycleRepeat() }.apply { textSize = 14f }
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(context.pill("🔁 Loop A–B") { preview() }, lp(0, WRAP, 1f).apply { marginEnd = dp(8) })
            addView(context.pill("★ Save clip", primary = true) { save() }.named("clip:save"), lp(0, WRAP, 1f))
        }
        addView(actions, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        val extras = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(context.text("Plays", 13f, R.color.muted))
            addView(repeatButton)
            addView(View(context), lp(0, 1, 1f))
            addView(context.text("Stars", 13f, R.color.muted).apply { setPadding(0, 0, dp(4), 0) })
            addView(starsRow)
        }
        addView(extras, lp(MATCH, WRAP))
        paintStars()

        listTitle = context.text("", 13f, R.color.muted).apply { setPadding(0, dp(8), 0, dp(2)) }
        // All the saved clips of this video, one after another, round and round (remembered for this video).
        loopAll = context.pill("🔁 Loop all saved clips") { tile?.let { activity.loopClipsOf(it) } }
        saveAll = context.pill("⬇ Save as a video") { tile?.ref?.let { activity.saveClipsAsVideo(listOf(it)) } }.named("clip:saveall")
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(listTitle, lp(0, WRAP, 1f))
            addView(saveAll, lp(WRAP, WRAP).apply { topMargin = dp(6); marginEnd = dp(6) })
            addView(loopAll, lp(WRAP, WRAP).apply { topMargin = dp(6) })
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
        // ✏ A tap types the times; the one tapped is also the one −1 s … +1 s moves.
        setOnClickListener { target = which; paint(); typeMarks() }
        contentDescription = "Type the clip's start and end times"
        named("clip:time$which")
    }

    /** ✏ Typing A and B (as 2:48.8); the picture goes to A to show it. */
    private fun typeMarks() {
        val t = tile ?: return
        val p = t.position()
        val d = t.duration()
        ClipTimes.ask(context, "✏ Clip times", if (a >= 0) a else p, if (b >= 0) b else -1, d) { s, e ->
            a = s; b = e
            tile?.player?.seekTo(s)
            paint()
        }
    }

    /** For tests and the walkthrough: A and B (−1: not set). */
    fun marks() = a to b

    fun bind(t: VideoTile) {
        if (tile !== t || videoKey != t.ref?.key) {
            a = -1; b = -1; target = 'A'
            trim.zoomTo(null)
        }
        tile = t
        videoKey = t.ref?.key
        trim.setVideo(t.ref?.uri, t.duration())
        paint()
        removeCallbacks(tick)
        post(tick)
    }

    fun unbind() {
        tile = null
        removeCallbacks(tick)
        trim.release()
    }

    /** For tests: the strip. */
    internal fun trimBar() = trim

    /* 🎞 The strip: a handle dragged moves A or B; the picture follows, paused, to show the frame. */

    override fun onMark(which: Char, ms: Long, done: Boolean) {
        val t = tile ?: return
        if (which == 'A') a = ms else b = ms
        target = which
        show(t, ms, done)
        paintMarks()
    }

    override fun onScrub(ms: Long, done: Boolean) {
        tile?.let { show(it, ms, done) }
    }

    private fun show(t: VideoTile, ms: Long, done: Boolean) {
        t.player.pause()
        val now = android.os.SystemClock.uptimeMillis()
        if (done) {
            t.player.setSeekParameters(SeekParameters.EXACT)
            t.player.seekTo(ms)
        } else if (now - lastSeekAt > 90) {
            // Quick while dragging; the exact frame when let go.
            lastSeekAt = now
            t.player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            t.player.seekTo(ms)
        }
    }

    private fun toggleZoom() {
        val t = tile ?: return
        if (trim.zoomed) trim.zoomTo(null) else trim.zoomTo(app.videobrowser.player.player.TrimMath.zoomWindow(a, b, t.position(), t.duration()))
        zoomButton.setTextColor(if (trim.zoomed) context.color(R.color.gold) else Color.WHITE)
    }

    /** The tile may have switched video (＋ replaces the last one). */
    fun onTileChanged() {
        val t = tile ?: return
        // Marks work on a whole video; a tile that became a clips loop (Play next) has clipped media.
        if (t.mode != VideoTile.Mode.NORMAL) { activity.hideClips(); return }
        if (videoKey != t.ref?.key) bind(t)
    }

    private fun setMark(which: Char) {
        val t = tile ?: return
        val p = t.position()
        if (which == 'A') {
            a = p
            if (b in 0..a) b = -1
            target = 'A'
        } else {
            b = p
            if (a >= b) a = -1
            target = 'B'
        }
        paint()
    }

    private fun quick() {
        val t = tile ?: return
        a = t.position()
        val d = t.duration()
        val len = app.videobrowser.player.data.Prefs.quickClipSecs * 1000L
        b = if (d > 0) minOf(a + len, d) else a + len
        target = 'B'
        paint()
    }

    private fun nudge(ms: Long) {
        val t = tile ?: return
        val d = t.duration().takeIf { it > 0 } ?: Long.MAX_VALUE
        val v: Long
        if (target == 'A') {
            if (a < 0) a = t.position()
            a = (a + ms).coerceIn(0L, d)
            v = a
        } else {
            if (b < 0) b = t.position()
            b = (b + ms).coerceIn(0L, d)
            v = b
        }
        // Show the exact frame at the mark.
        t.player.pause()
        t.player.setSeekParameters(SeekParameters.EXACT)
        t.player.seekTo(v)
        paint()
    }

    private fun ready(): Boolean {
        if (a < 0 || b < 0 || b - a < 200) {
            Toast.makeText(context, "Set A where the clip starts and B where it ends", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun preview() {
        val t = tile ?: return
        if (!ready()) return
        t.startLoop(a, b, -1, "A–B")
    }

    private fun save() {
        val t = tile ?: return
        val ref = t.ref ?: return
        if (!ready()) return
        Store.addClip(ref, a, b, repeat, rating, t.currentZoom())
        Toast.makeText(context, "Clip saved (${Format.precise(a)}–${Format.precise(b)})", Toast.LENGTH_SHORT).show()
        a = -1; b = -1; target = 'A'
        paint()
    }

    private fun cycleRepeat() {
        val opts = intArrayOf(1, 2, 3, 5, 10)
        repeat = opts[(opts.indexOf(repeat) + 1) % opts.size]
        paint()
    }

    private fun paintStars() {
        starsRow.removeAllViews()
        for (i in 1..5) {
            starsRow.addView(context.barButton(if (i <= rating) "★" else "☆", "$i stars") {
                rating = if (rating == i) 0 else i
                paintStars()
            }.apply {
                minWidth = dp(30)
                setPadding(dp(2), 0, dp(2), 0)
                setTextColor(if (i <= rating) context.color(R.color.gold) else Color.WHITE)
            })
        }
    }

    private fun paint() {
        paintMarks()
        paintStars()
        paintList()
    }

    /** A, B, which one moves, and the strip. */
    private fun paintMarks() {
        val t = tile
        header.text = "✂ Clips · " + (t?.ref?.name ?: "")
        aLabel.text = "A " + (if (a >= 0) Format.precise(a) else "–")
        bLabel.text = "B " + (if (b >= 0) Format.precise(b) else "–")
        val accent = context.color(R.color.accent)
        aLabel.setTextColor(if (target == 'A') accent else context.color(R.color.text))
        bLabel.setTextColor(if (target == 'B') accent else context.color(R.color.text))
        targetLabel.text = "Move $target" + if (a >= 0 && b > a) String.format(java.util.Locale.US, " · %.1f s long", (b - a) / 1000.0) else ""
        repeatButton.text = "${repeat}×"
        trim.setMarks(a, b, videoKey?.let { k -> Store.clips(k).filter { it.on }.map { it.start to it.end } } ?: emptyList())
    }

    private fun paintList() {
        list.removeAllViews()
        val key = videoKey ?: return
        val clips = Store.clips(key).sortedBy { it.start }
        listTitle.text = if (clips.isEmpty()) "No clips saved for this video yet." else "Saved clips (${clips.size})"
        loopAll.visibility = if (clips.any { it.on }) VISIBLE else GONE
        saveAll.visibility = loopAll.visibility
        clips.forEachIndexed { i, c -> list.addView(clipRow(i + 1, key, c)) }
        // The saved clips' marks under the strip follow (one deleted, turned off, retimed).
        trim.setMarks(a, b, clips.filter { it.on }.map { it.start to it.end })
    }

    private fun clipRow(n: Int, key: String, c: Clip): View {
        val c0 = context
        val label = c0.text(
            "$n. ${Format.precise(c.start)}–${Format.precise(c.end)}  " +
                Format.stars(c.rating) + (if (c.repeat > 1) "  ${c.repeat}×" else "") +
                (c.zoom?.let { "  🔍" + String.format(java.util.Locale.US, "%.1f×", it.s) } ?: "") +
                (if (!c.on) "  (off)" else ""),
            14f, if (c.on) R.color.text else R.color.muted,
        )
        val label2 = Format.dur(c.start) + "–" + Format.dur(c.end)
        return LinearLayout(c0).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label, lp(0, WRAP, 1f))
            addView(c0.iconButton(R.drawable.ic_play, "Play this clip") { playClip(c, c.repeat, label2) })
            addView(c0.iconButton(R.drawable.ic_repeat, "Repeat this clip") { playClip(c, -1, label2) })
            addView(c0.barButton("★", "Change the stars") {
                Store.updateClip(key, c.copy(rating = (c.rating + 1) % 6)); paintList()
            }.apply { setTextColor(context.color(R.color.gold)) })
            addView(c0.iconButton(R.drawable.ic_more, "More") { v -> rowMenu(v, key, c) })
        }
    }

    /** Plays a saved clip with its saved framing (or the whole picture if it has none). */
    private fun playClip(c: Clip, times: Int, label: String) {
        val t = tile ?: return
        t.presetZoom(c.zoom ?: app.videobrowser.player.data.Zoom(1f, 0.5f, 0.5f))
        t.startLoop(c.start, c.end, times, label)
    }

    /** ✏ A saved clip's start and end, typed; saved in place (its stars, zoom and plays stay). */
    fun editTimes(key: String, c: Clip) {
        ClipTimes.ask(context, "✏ Clip times", c.start, c.end, tile?.duration() ?: 0) { s, e ->
            Store.updateClip(key, c.copy(start = s, end = e))
            paintList()
            Toast.makeText(context, "Clip now ${Format.precise(s)}–${Format.precise(e)}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun rowMenu(anchor: View, key: String, c: Clip) {
        android.widget.PopupMenu(context, anchor).apply {
            menu.add(0, 1, 1, "Set A and B from this clip (to trim it)")
            menu.add(0, 2, 2, if (c.on) "Turn off (leave out of loops, the wall and My clips)" else "Turn on")
            menu.add(0, 5, 1, "✏ Edit start and end times…")
            menu.add(0, 6, 2, "⬇ Save this clip as a video file…")
            menu.add(0, 3, 3, "Use the current zoom")
            menu.add(0, 4, 4, "🗑 Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> {
                        a = c.start; b = c.end; repeat = c.repeat; rating = c.rating; target = 'A'
                        // Trimmed clips are saved as new; delete the old one when you're happy.
                        Toast.makeText(context, "Adjust A and B, then ★ Save clip", Toast.LENGTH_SHORT).show()
                        paint()
                    }
                    2 -> { Store.updateClip(key, c.copy(on = !c.on)); paintList() }
                    5 -> editTimes(key, c)
                    6 -> tile?.ref?.let { activity.saveClipAsVideo(it, c) }
                    3 -> tile?.let { t -> Store.updateClip(key, c.copy(zoom = t.currentZoom().takeIf { z -> z.isZoomed })); paintList() }
                    4 -> AlertDialog.Builder(context)
                        .setMessage("Delete the clip ${Format.precise(c.start)}–${Format.precise(c.end)}?")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteClip(key, c.id); paintList() }
                        .setNegativeButton("Keep", null)
                        .show()
                }
                true
            }
            show()
        }
    }
}
