package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * 🏠 The rows above the library's videos: ▶ Continue watching (from where it was left), ✂ Recent
 * clips, 🧩 Timelines and edits, ♥ Favorites. Each row scrolls sideways; a row with nothing in it
 * isn't shown, and with nothing in any of them, neither are they. In the private area, the private
 * area's own.
 */
@SuppressLint("ViewConstructor")
class Shelves(context: Context, private val private: Boolean, private val onFolder: (String) -> Unit = {}, private val onPlay: (List<VideoRef>) -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        setPadding(0, dp(4), 0, dp(6))
        named("lib:shelves")
    }

    /** 📂 One of the private area's own folders: its name, how many videos, and one to show. */
    data class Folder(val name: String, val count: Int, val picture: VideoRef?)

    /** How many rows show now. */
    var rows = 0
        private set

    /**
     * Fills the rows. [available]: how to find a saved video that can still be played (in the
     * library, a PC link, or a file VB Player may read), null if it can't.
     */
    fun refresh(available: (VideoRecord) -> VideoRef?, library: Collection<VideoRef> = emptyList(), folders: List<Folder> = emptyList()) {
        val records = Store.all(private = private)
        // 🆕 Added this week and not opened yet, the newest first (with the NEW badge's setting).
        val now = System.currentTimeMillis()
        val fresh = if (!app.videobrowser.player.data.Prefs.newBadge) emptyList()
            else library.filter { LibraryMath.isNew(it, Store.get(it.key), now) }.sortedByDescending { it.modified }.take(MAX)
        // Only rebuilt when what they show changes (saved data changes every few seconds while a video plays).
        val sig = signature(records) + fresh.joinToString(",", prefix = "🆕") { it.key } + folders.joinToString(",", prefix = "📂") { "${it.name}:${it.count}:${it.picture?.key}" }
        if (sig == lastSignature) return
        lastSignature = sig
        removeAllViews()
        rows = 0
        // 📂 The private area's folders, to open one.
        if (folders.isNotEmpty()) row("📂 Folders", "shelf:folders", folders.map { f ->
            card(f.picture, -1, title = "📂 ${f.name}", info = if (f.count == 1) "1 video" else "${f.count} videos") { onFolder(f.name) }
        })
        // ▶ Started and not finished: the most recently watched first.
        val going = records.filter { r ->
            val d = maxOf(r.ref.durationMs, 0)
            r.last > 0 && r.pos >= ShelfMath.MIN_POS_MS && (d <= 0 || ShelfMath.unfinished(r.pos, d))
        }.sortedByDescending { it.last }.mapNotNull { r -> available(r)?.let { it to r } }.take(MAX)
        if (going.isNotEmpty()) row("▶ Continue watching", "shelf:continue", going.map { (v, r) ->
            card(v, r.pos, title = v.name.substringBeforeLast('.'), info = ShelfMath.left(r.pos, maxOf(v.durationMs, r.ref.durationMs)),
                progress = ShelfMath.share(r.pos, maxOf(v.durationMs, r.ref.durationMs))) { onPlay(listOf(v)) }
        })
        if (fresh.isNotEmpty()) row("🆕 New", "shelf:new", fresh.map { v ->
            card(v, -1, title = v.name.substringBeforeLast('.'),
                info = listOf(if (v.durationMs > 0) Format.dur(v.durationMs) else "", Format.date(v.modified)).filter { it.isNotEmpty() }.joinToString(" · ")) { onPlay(listOf(v)) }
        })
        val byKey = records.associateBy { it.ref.key }
        val clips = Store.allClips(private = private)
            .mapNotNull { c -> byKey[c.video.key]?.let { available(it) }?.let { ClipRef(it, c.clip) } }.take(MAX)
        if (clips.isNotEmpty()) row("✂ Recent clips", "shelf:clips", clips.map { c ->
            card(c.video, c.clip.start, title = app.videobrowser.player.player.ClipNames.shown(c.video, c.clip),
                info = "${Format.dur(c.clip.start)} · " + String.format(java.util.Locale.US, "%.0f s", c.clip.length / 1000.0)) { playClip(c) }
        })
        val edits = Store.edits(private = private).take(MAX)
        if (edits.isNotEmpty()) row("🧩 Timelines and edits", "shelf:edits", edits.map { e ->
            val first = e.parts.first()
            card(first.video, first.start, title = e.name,
                info = "${e.parts.size} part${if (e.parts.size == 1) "" else "s"} · ${Format.dur(EditPlan.totalMs(e.parts))}",
                onLong = { context.startActivity(TimelineActivity.intent(context, private, e.id)) }) { playEdit(e) }
        })
        val favs = records.filter { it.fav }.sortedByDescending { it.last }.mapNotNull { available(it) }.take(MAX)
        if (favs.isNotEmpty()) row("♥ Favorites", "shelf:favs", favs.map { v ->
            card(v, -1, title = v.name.substringBeforeLast('.'), info = if (v.durationMs > 0) Format.dur(v.durationMs) else "") { onPlay(listOf(v)) }
        })
        visibility = if (rows > 0) VISIBLE else GONE
    }

    private var lastSignature: String? = null

    /** What the rows depend on: what's started (to the minute), the clips, the edits, the favorites. */
    private fun signature(records: List<VideoRecord>): String = buildString {
        for (r in records) {
            if (r.last > 0 && r.pos >= ShelfMath.MIN_POS_MS) append(r.ref.key).append('@').append(r.pos / 60_000).append(',')
            if (r.fav) append('♥').append(r.ref.key).append(',')
            r.clips.forEach { append(it.id).append(it.start).append(it.end).append(it.name).append(it.on).append(',') }
        }
        Store.edits(private = private).forEach { append(it.id).append(it.updated).append(',') }
    }

    /** The next refresh rebuilds the rows (the library list itself changed). */
    fun forget() { lastSignature = null }

    private fun playClip(c: ClipRef) {
        context.startActivity(PlayerActivity.loopIntent(context, listOf(c.video)).putExtra(PlayerActivity.EXTRA_START_CLIP, c.clip.id).apply {
            if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true)
        })
    }

    private fun playEdit(e: Edit) {
        context.startActivity(PlayerActivity.editIntent(context, e.id).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
    }

    private fun row(title: String, name: String, cards: List<View>) {
        rows++
        addView(context.text(title, 13f, R.color.muted, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(4)) }, lp(MATCH, WRAP))
        val strip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(10), 0, dp(10), 0)
            cards.forEach { addView(it, lp(dp(CARD_DP), WRAP).apply { marginEnd = dp(8) }) }
        }
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
            named(name)
        }, lp(MATCH, WRAP))
    }

    private fun card(v: VideoRef?, atMs: Long, title: String, info: String, progress: Int = -1, onLong: (() -> Unit)? = null, onTap: () -> Unit): View {
        val c = context
        val image = ImageView(c).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(c.color(R.color.surface))
        }
        val frame = FrameLayout(c).apply {
            addView(image, flp(MATCH, MATCH))
            if (progress >= 0) addView(ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                this.progress = progress
            }, flp(MATCH, dp(4), Gravity.BOTTOM))
        }
        if (v != null) ThumbLoader.load(image, v, atMs)
        return LinearLayout(c).apply {
            orientation = VERTICAL
            val tv = android.util.TypedValue()
            c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            addView(frame, lp(MATCH, dp(CARD_DP) * 9 / 16))
            addView(c.text(title, 13f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(MATCH, WRAP))
            addView(c.text(info, 11f, R.color.muted).apply { maxLines = 1 }, lp(MATCH, WRAP))
            contentDescription = "$title, $info"
            setOnClickListener { onTap() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
    }

    private companion object {
        const val MAX = 12
        const val CARD_DP = 148
    }
}

/** 🏠 What the shelves show: started, not finished; how far along; what's left. */
object ShelfMath {
    /** Started: at least this far in. */
    const val MIN_POS_MS = 5_000L

    /** Not finished: more than 10 s and 3 % of it left. */
    fun unfinished(pos: Long, duration: Long): Boolean = duration - pos > maxOf(10_000L, duration * 3 / 100)

    /** How far along, 0–1000. */
    fun share(pos: Long, duration: Long): Int = if (duration > 0) ((pos * 1000) / duration).toInt().coerceIn(0, 1000) else 0

    fun left(pos: Long, duration: Long): String {
        if (duration <= 0) return "from ${Format.dur(pos)}"
        val min = (duration - pos + 59_999) / 60_000
        return if (min <= 1) "a minute left" else "$min min left"
    }
}
