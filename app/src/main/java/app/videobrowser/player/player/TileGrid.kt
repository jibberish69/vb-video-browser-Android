package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.util.dp

/**
 * Lays out one to twelve tiles. Tiles are never moved between parents (that would interrupt
 * their pictures); their places come from [order]. With two videos a divider can be dragged.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class TileGrid(context: Context, private val onActivity: () -> Unit) : ViewGroup(context) {
    /**
     * It doesn't scroll: a touch on a tile's seek bar (and buttons) takes at once, instead of
     * waiting to see whether the finger moves (Android's default for a layout that might scroll).
     */
    override fun shouldDelayChildPressedState() = false

    /** Tiles in screen order (first = top / left). */
    val order = ArrayList<VideoTile>()
    var gap = dp(4)
        set(v) { field = v; requestLayout() }
    /** ▦ The height at the bottom where the wall's All tiles strip lies over the tiles: those there keep their buttons above it. */
    var barRoom = 0
        set(v) { if (field == v) return; field = v; requestLayout() }
    var dividerShown = true
        set(v) { field = v; divider.visibility = if (v && order.size == 2) VISIBLE else GONE }

    private val divider = View(context).apply {
        setBackgroundResource(R.drawable.divider_grip)
        contentDescription = "Drag to resize the two videos; double-tap to even them"
    }
    private val dividerTouch = dp(28)
    private var dragging = false
    private var lastDividerTap = 0L

    init {
        addView(divider)
        divider.visibility = GONE
        setBackgroundColor(android.graphics.Color.BLACK)
    }

    fun add(tile: VideoTile) {
        addView(tile, 0) // under the divider
        order += tile
        changed()
    }

    fun remove(tile: VideoTile) {
        order -= tile
        removeView(tile)
        changed()
    }

    /** Moves a tile one place along (the last goes back to the start). */
    fun moveOn(tile: VideoTile) {
        val i = order.indexOf(tile)
        if (i < 0 || order.size < 2) return
        val j = (i + 1) % order.size
        order[i] = order[j]
        order[j] = tile
        changed()
    }

    fun changed() {
        divider.visibility = if (dividerShown && order.size == 2) VISIBLE else GONE
        requestLayout()
        order.forEach { it.buildButtons() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val boxes = boxes(w, h)
        order.forEachIndexed { i, t ->
            val b = boxes.getOrNull(i) ?: Box(0, 0, 0, 0)
            t.measure(MeasureSpec.makeMeasureSpec(b.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(b.height, MeasureSpec.EXACTLY))
        }
        val (dw, dh) = dividerSize(w, h)
        divider.measure(MeasureSpec.makeMeasureSpec(dw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dh, MeasureSpec.EXACTLY))
    }

    private fun boxes(w: Int, h: Int) =
        if (Prefs.pairUpright) TileMath.layoutPaired(order.map { it.shownAspect() }, w, h, Prefs.split, gap, Prefs.gridUpright)
        else TileMath.layout(order.size, w, h, Prefs.split, gap, Prefs.gridUpright)

    /**
     * 📱📱 A video turned out upright (or stopped being): it moves next to an upright one that's on
     * its own, so the two share a place side by side, and the grid is laid out again.
     */
    fun shapeChanged(tile: VideoTile) {
        if (Prefs.pairUpright && tile.shownAspect().let { it > 0f && it < TileMath.TALL_ASPECT }) {
            val others = order.filter { it !== tile }
            val alone = TileMath.pairs(others.map { it.shownAspect() }).firstOrNull { slot ->
                slot.size == 1 && others[slot[0]].shownAspect().let { it > 0f && it < TileMath.TALL_ASPECT }
            }?.let { others[it[0]] }
            if (alone != null) {
                order.remove(tile)
                order.add(order.indexOf(alone) + 1, tile)
            }
        }
        changed()
    }

    private fun dividerSize(w: Int, h: Int): Pair<Int, Int> = if (w > h) dp(6) to dp(56) else dp(56) to dp(6)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t
        val boxes = boxes(w, h)
        order.forEachIndexed { i, tile ->
            val bx = boxes.getOrNull(i) ?: return@forEachIndexed
            tile.layout(bx.left, bx.top, bx.right, bx.bottom)
            tile.barRoom = (bx.bottom - (h - barRoom)).coerceIn(0, barRoom)
        }
        if (order.size == 2) {
            val (dw, dh) = dividerSize(w, h)
            if (w > h) {
                val x = (w * Prefs.split.coerceIn(0.15f, 0.85f)).toInt()
                divider.layout(x - dw / 2, h / 2 - dh / 2, x + dw / 2, h / 2 + dh / 2)
            } else {
                val y = (h * Prefs.split.coerceIn(0.15f, 0.85f)).toInt()
                divider.layout(w / 2 - dw / 2, y - dh / 2, w / 2 + dw / 2, y + dh / 2)
            }
        }
    }

    /* Dragging the divider: a band around the split line takes the touch before the tiles do. */

    private fun nearDivider(x: Float, y: Float): Boolean {
        if (order.size != 2 || divider.visibility != VISIBLE) return false
        return if (width > height) kotlin.math.abs(x - width * Prefs.split) < dividerTouch
        else kotlin.math.abs(y - height * Prefs.split) < dividerTouch
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && nearDivider(e.x, e.y)) {
            dragging = true
            return true
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!dragging) return false
        onActivity()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.eventTime - lastDividerTap < 300) {
                    Prefs.split = 0.5f
                    requestLayout()
                }
                lastDividerTap = e.eventTime
            }
            MotionEvent.ACTION_MOVE -> {
                val f = if (width > height) e.x / width else e.y / height
                Prefs.split = f.coerceIn(0.15f, 0.85f)
                requestLayout()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }
}
