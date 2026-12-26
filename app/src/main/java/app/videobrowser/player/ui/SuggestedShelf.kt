package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.videobrowser.player.R
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.suggest.Inbox
import app.videobrowser.player.suggest.SuggestGate
import app.videobrowser.player.suggest.SuggestItem
import app.videobrowser.player.suggest.SuggestMath
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import app.videobrowser.player.util.undoBar

/**
 * ✨ Suggested, on the library's home: the clips VB Player suggests from new videos, each to play,
 * ✓ keep or ✕ turn down; See all opens [SuggestedActivity]. Gone while there are none. [private]:
 * the library's private mode, where it never shows (docs/ROADMAP-5.md §5.5), whichever PIN opened it.
 */
@SuppressLint("ViewConstructor")
class SuggestedShelf(context: Context, private val private: Boolean = false) : LinearLayout(context) {
    /** How many suggestions show now. */
    var count = 0
        private set
    private var library: Collection<VideoRef> = emptyList()
    private var lastSignature: String? = null

    init {
        orientation = VERTICAL
        visibility = GONE
        named("lib:suggested")
    }

    /** Fills the row from the phone's [library]. Rebuilt only when what it shows changes. */
    fun refresh(library: Collection<VideoRef>) {
        if (private) return
        this.library = library
        val items = if (SuggestGate.on(context)) Inbox.shown(context, library) else emptyList()
        val sig = items.joinToString("\n") { it.s.id + it.video.uri }
        if (sig == lastSignature) return
        lastSignature = sig
        count = items.size
        removeAllViews()
        visibility = if (items.isEmpty()) GONE else VISIBLE
        if (items.isEmpty()) return
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(8), dp(4))
            addView(context.text("✨ Suggested", 13f, R.color.muted, bold = true), lp(0, WRAP, 1f))
            addView(context.text("See all (${items.size})", 13f, R.color.text, bold = true).apply {
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setOnClickListener { context.startActivity(SuggestedActivity.intent(context)) }
                named("suggest:all")
            })
        }, lp(MATCH, WRAP))
        val strip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(10), 0, dp(10), 0)
            items.take(MAX).forEachIndexed { n, i ->
                addView(SuggestCard(context).apply {
                    show(i)
                    keep.setOnClickListener {
                        val clip = Inbox.keep(context, i)
                        answered("✓ Kept as a clip") { Inbox.undo(context, i, clip) }
                    }
                    reject.setOnClickListener {
                        Inbox.reject(context, i)
                        answered("✕ Rejected: fewer like this") { Inbox.undo(context, i, null) }
                    }
                    named("suggest:card$n")
                    keep.named("suggest:keep$n")
                    reject.named("suggest:reject$n")
                }, lp(dp(CARD_DP), WRAP).apply { marginEnd = dp(8) })
            }
        }
        addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(strip); named("shelf:suggested") }, lp(MATCH, WRAP))
    }

    private fun answered(said: String, undo: () -> Unit) {
        refresh(library)
        rootView.undoBar(said) { undo(); refresh(library) }
    }

    private companion object {
        const val MAX = 12
        const val CARD_DP = 220
    }
}

/** ✨ One suggested clip: a short filmstrip, its length, its video and why; a tap plays it round and round. */
@SuppressLint("ViewConstructor")
class SuggestCard(context: Context) : LinearLayout(context) {
    private val pictures = List(PICTURES) {
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(context.color(R.color.surface))
        }
    }
    private val length: TextView = context.text("", 12f, R.color.text, bold = true).apply {
        setTextColor(android.graphics.Color.WHITE)
        setBackgroundResource(R.drawable.badge_bg)
        setPadding(dp(5), dp(1), dp(5), dp(1))
    }
    val title: TextView = context.text("", 13f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
    val why: TextView = context.text("", 11f, R.color.muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    val keep: TextView = context.pill("✓ Keep", primary = true) {}
    val reject: TextView = context.pill("✕ Reject") {}

    init {
        orientation = VERTICAL
        val tv = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        setBackgroundResource(tv.resourceId)
        val film = LinearLayout(context).apply {
            orientation = HORIZONTAL
            pictures.forEachIndexed { i, p -> addView(p, lp(0, MATCH, 1f).apply { if (i > 0) marginStart = dp(2) }) }
        }
        addView(FrameLayout(context).apply {
            addView(film, flp(MATCH, MATCH))
            addView(length, flp(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
        }, lp(MATCH, dp(FILM_DP)))
        addView(title, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        addView(why, lp(MATCH, WRAP))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(keep, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
            addView(reject, lp(0, WRAP, 1f))
        }, lp(MATCH, WRAP).apply { topMargin = dp(4) })
    }

    fun show(i: SuggestItem, private: Boolean = false) {
        val s = i.s
        val len = s.end - s.start
        // Not the very ends: a picture there is often still the scene next to it.
        pictures.forEachIndexed { n, p -> ThumbLoader.load(p, i.video, s.start + len * (2 * n + 1) / (2 * PICTURES)) }
        length.text = Format.dur(len)
        title.text = i.video.name.substringBeforeLast('.')
        why.text = SuggestMath.label(s.why)
        contentDescription = "${title.text}, ${Format.dur(s.start)}, ${length.text}, ${why.text}"
        setOnClickListener {
            context.startActivity(PlayerActivity.partIntent(context, i.video, s.start, s.end, "✨ Suggested ${Format.dur(s.start)}–${Format.dur(s.end)}")
                .apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
        }
    }

    private companion object {
        const val PICTURES = 3
        const val FILM_DP = 76
    }
}
