package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import app.videobrowser.player.R
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/** What ⋯ offers for a video, in groups (Playback, Picture, …) instead of one long list. */
class MoreMenu {
    /** One thing to do: [glyph] (or a drawn [icon]), its name, and how it's set now ([state]: "1.5×", "On"). */
    class Item(val id: Int, val glyph: String, val label: String, val state: String?, val icon: Int)
    class Section(val title: String, val items: MutableList<Item> = mutableListOf())

    val sections = mutableListOf<Section>()

    fun section(title: String) { sections += Section(title) }

    fun add(id: Int, glyph: String, label: String, state: String? = null, icon: Int = 0) {
        sections.last().items += Item(id, glyph, label, state, icon)
    }

    /** Groups that ended up with nothing in them are left out. */
    fun filled(): List<Section> = sections.filter { it.items.isNotEmpty() }

    fun find(id: Int): Item? = sections.firstNotNullOfOrNull { s -> s.items.firstOrNull { it.id == id } }

    companion object {
        fun onOff(on: Boolean) = if (on) "On" else "Off"
    }
}

/**
 * ⋯ The panel that slides up over the player with a video's [MoreMenu]: a row of group names to
 * jump to, then each group with its rows. Part of the player's own screen (not a separate
 * window), so the private area's screenshot block covers it and tips can point at its rows.
 */
@SuppressLint("ViewConstructor")
class MorePanel(context: Context, private val onHidden: () -> Unit) : FrameLayout(context) {
    private val sheet = LinearLayout(context)
    private val jumps = LinearLayout(context)
    private val list = LinearLayout(context)
    private val scroll = ScrollView(context)
    private val title = context.text("", 16f, R.color.text, bold = true)
    var menu: MoreMenu? = null
        private set

    val showing get() = visibility == VISIBLE

    init {
        visibility = GONE
        setBackgroundColor(0x99000000.toInt())
        // A tap outside the panel closes it.
        setOnClickListener { hide() }
        sheet.orientation = LinearLayout.VERTICAL
        sheet.setBackgroundResource(R.drawable.panel_bg)
        sheet.isClickable = true
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(4), 0)
            addView(title.apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(0, WRAP, 1f))
            addView(context.iconButton(R.drawable.ic_close, "Close") { hide() }.named("more:close"))
        }
        jumps.orientation = LinearLayout.HORIZONTAL
        jumps.setPadding(dp(12), 0, dp(12), dp(4))
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(dp(8), 0, dp(8), dp(16))
        scroll.addView(list)
        sheet.addView(top, lp(MATCH, WRAP))
        sheet.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(jumps) }, lp(MATCH, WRAP))
        sheet.addView(scroll, lp(MATCH, 0, 1f))
        addView(sheet, flp(MATCH, WRAP, Gravity.BOTTOM))
    }

    /** Shows [menu] for the video called [name]; [onPick] gets the chosen item's id (the panel closes first). */
    fun show(name: String, menu: MoreMenu, onPick: (Int) -> Unit) {
        this.menu = menu
        title.text = name
        jumps.removeAllViews()
        list.removeAllViews()
        val wide = ((parent as? View)?.width ?: width) > dp(560)
        for (s in menu.filled()) {
            val header = context.text(s.title, 14f, R.color.accent, bold = true).apply { setPadding(dp(8), dp(14), dp(8), dp(4)) }
            list.addView(header, lp(MATCH, WRAP))
            jumps.addView(context.pill(s.title) { scroll.smoothScrollTo(0, header.top) }, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            // Two rows side by side when there's the width for it (a phone held sideways).
            for (pair in s.items.chunked(if (wide) 2 else 1)) {
                val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (item in pair) line.addView(row(item) { hide(); onPick(item.id) }, lp(0, WRAP, 1f))
                if (wide && pair.size == 1) line.addView(View(context), lp(0, 1, 1f))
                list.addView(line, lp(MATCH, WRAP))
            }
        }
        // No taller than most of the screen: the video stays in sight above it.
        val room = (parent as? View)?.height ?: height
        (sheet.layoutParams as LayoutParams).height = if (room > 0) (room * 0.72f).toInt() else WRAP
        sheet.requestLayout()
        scroll.scrollTo(0, 0)
        visibility = VISIBLE
        sheet.translationY = dp(80).toFloat()
        sheet.animate().translationY(0f).setDuration(140).start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // The phone was turned with the panel open: it keeps to most of the new height.
        if (showing && h > 0) post { (sheet.layoutParams as LayoutParams).height = (h * 0.72f).toInt(); sheet.requestLayout() }
    }

    fun hide() {
        if (!showing) return
        visibility = GONE
        menu = null
        onHidden()
    }

    private fun row(item: MoreMenu.Item, onClick: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(46)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        val out = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
        setBackgroundResource(out.resourceId)
        if (item.icon != 0) {
            addView(ImageView(context).apply {
                setImageResource(item.icon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }, lp(dp(34), dp(22)))
        } else {
            addView(context.text(item.glyph, 18f).apply { gravity = Gravity.CENTER }, lp(dp(34), WRAP))
        }
        addView(context.text(item.label, 15f).apply { setPadding(dp(6), 0, dp(8), 0) }, lp(0, WRAP, 1f))
        item.state?.let { addView(context.text(it, 13f, if (it == "Off") R.color.muted else R.color.gold)) }
        contentDescription = item.label + (item.state?.let { ", $it" } ?: "")
        named("more:${item.id}")
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    /** For tests: every row's words, group by group. */
    fun labels(): List<String> = menu?.filled().orEmpty().flatMap { s -> listOf("# ${s.title}") + s.items.map { it.label + (it.state?.let { st -> " [$st]" } ?: "") } }
}
