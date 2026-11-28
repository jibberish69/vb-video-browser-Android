package app.videobrowser.player.edits

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.player.TimelineMath.Block
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.ui.ThumbLoader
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
 * 🧩 Timeline: build a sequence from the saved clips. Tap clips below to add them; above, drag ≡ to
 * put them in any order, − / + for how many times each plays in a row, ✕ to take one out. ▶ plays
 * it, ⬇ saves it as a video file. Each timeline is kept as an edit (it shows in Edits too), saved
 * as it's built. In private mode, it's built from the private area's clips and stays private.
 */
class TimelineActivity : AppCompatActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val export = ExportStarter(this) { if (isPrivate) guard.expectReturn() }

    /** The timeline being built: an edit's id and name (it's saved once it has a clip). */
    private var editId = ""
    private var name = ""
    private var loop = true
    private var blocks: List<Block> = emptyList()
    private var query = ""
    private var inventory: List<ClipRef> = emptyList()

    private lateinit var title: TextView
    private lateinit var summary: TextView
    private lateinit var empty: TextView
    private lateinit var loopButton: TextView
    private lateinit var list: RecyclerView
    private lateinit var shelf: RecyclerView
    private val blockAdapter = BlockAdapter()
    private val shelfAdapter = ShelfAdapter()
    private lateinit var dragger: ItemTouchHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else app.videobrowser.player.ui.Secure.apply(this)

        title = text("", 18f, R.color.text, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            isClickable = true
            setOnClickListener { chooseTimeline(it) }
            named("timeline:name")
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(title, lp(0, WRAP, 1f))
            addView(barButton("✏", "Rename this timeline") { rename() }.named("timeline:rename"))
            addView(iconButton(R.drawable.ic_more_vert, "More: new timeline, open another, delete") { chooseTimeline(it) }.named("timeline:menu"))
            addView(iconButton(R.drawable.ic_help, "How the timeline works") { app.videobrowser.player.ui.Help.show(this@TimelineActivity, "timeline", tutorials = false) })
        }
        summary = text("", 13f, R.color.muted).apply { named("timeline:summary") }
        loopButton = pill("🔁 Loop") { toggleLoop() }.named("timeline:loop")
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(14), 0, dp(10), dp(4))
            addView(loopButton, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(pill("▶ Play", primary = true) { play() }.named("timeline:play"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(pill("⬇ Save") { saveAsVideo() }.apply { contentDescription = "Save the timeline as a video file" }.named("timeline:save"))
        }
        empty = text(
            "Tap clips below to add them here.\nDrag ≡ to change the order, − / + to play one more times in a row.",
            14f, R.color.muted,
        ).apply { gravity = Gravity.CENTER; setPadding(dp(20), dp(24), dp(20), dp(24)) }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@TimelineActivity)
            adapter = blockAdapter
            clipToPadding = false
            setPadding(dp(8), 0, dp(8), dp(8))
            named("timeline:list")
        }
        dragger = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = true
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val f = from.bindingAdapterPosition; val t = to.bindingAdapterPosition
                if (f < 0 || t < 0) return false
                blocks = TimelineMath.move(blocks, f, t)
                blockAdapter.notifyItemMoved(f, t)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                // Let go: kept in that order (the same clip side by side becomes one, its plays added up).
                changed()
            }
        })
        dragger.attachToRecyclerView(list)
        val listBox = android.widget.FrameLayout(this).apply {
            addView(list, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            addView(empty, android.widget.FrameLayout.LayoutParams(MATCH, WRAP))
        }

        val search = EditText(this).apply {
            hint = if (isPrivate) "Search private clips" else "Search clips"
            setSingleLine()
            textSize = 14f
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.muted))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim() ?: ""; paintShelf() }
            })
            named("timeline:search")
        }
        val shelfHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(10), 0)
            setBackgroundColor(color(R.color.surface))
            addView(text(if (isPrivate) "🔒 PRIVATE CLIPS · tap to add" else "CLIPS · tap to add, hold for more", 12f, R.color.muted, bold = true), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(search, lp(0, WRAP, 1f))
        }
        shelf = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@TimelineActivity, 3)
            adapter = shelfAdapter
            clipToPadding = false
            setPadding(dp(6), dp(2), dp(6), dp(8))
            setBackgroundColor(color(R.color.surface))
            named("timeline:clips")
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(summary.apply { setPadding(dp(16), 0, dp(16), dp(2)) }, lp(MATCH, WRAP))
            addView(actions, lp(MATCH, WRAP))
            addView(listBox, lp(MATCH, 0, 1.1f))
            addView(shelfHead, lp(MATCH, WRAP))
            addView(shelf, lp(MATCH, 0, 1f))
            addView(app.videobrowser.player.ui.NavBar(this@TimelineActivity, app.videobrowser.player.ui.NavBar.Tab.TIMELINE, private = isPrivate), lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // Recreated (turned): the timeline it was showing, not the one it was first opened with.
        open(savedInstanceState?.getString(EXTRA_EDIT) ?: intent.getStringExtra(EXTRA_EDIT) ?: remembered)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_EDIT, editId)
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
        // Changed elsewhere meanwhile (the edit tools, the Edits tab): show it as it is now. One that has
        // become private (or no longer is) belongs to the other mode; one deleted meanwhile (its video
        // deleted) isn't kept or saved back: either way another timeline opens.
        val e = Store.edit(editId)
        when {
            e != null && Store.isPrivateEdit(e) == isPrivate -> load(e)
            e != null || blocks.isNotEmpty() -> open("")
            else -> paint()
        }
        paintShelf()
    }

    override fun onStop() {
        super.onStop()
        if (isPrivate) guard.stop()
        Store.flush()
    }

    private var remembered: String
        get() = if (isPrivate) Prefs.privateTimelineEdit else Prefs.timelineEdit
        set(v) { if (isPrivate) Prefs.privateTimelineEdit = v else Prefs.timelineEdit = v }

    /** The timelines here: the private area's in private mode, the others otherwise. */
    private fun timelines(): List<Edit> = Store.edits(private = isPrivate)

    /** Opens [id] (or, if it's gone, the last one changed; or a new, empty one). */
    private fun open(id: String) {
        val e = Store.edit(id)?.takeIf { Store.isPrivateEdit(it) == isPrivate } ?: timelines().firstOrNull()
        if (e != null) load(e) else startNew()
    }

    private fun load(e: Edit) {
        editId = e.id
        name = e.name
        loop = e.loop
        blocks = TimelineMath.blocks(e.parts)
        remembered = e.id
        paint()
    }

    private fun startNew() {
        editId = Store.newEditId()
        name = TimelineMath.newName(Store.edits(private = false).map { it.name } + Store.edits(private = true).map { it.name })
        loop = true
        blocks = emptyList()
        remembered = editId
        paint()
    }

    /** Saved at once, as an edit (one with nothing in it isn't kept). */
    private fun changed() {
        blocks = TimelineMath.tidy(blocks)
        val now = Store.edit(editId)
        val e = (now ?: Edit(editId, name, emptyList())).copy(name = name, parts = TimelineMath.parts(blocks), loop = loop)
        Store.saveEdit(e)
        paint()
    }

    private fun paint() {
        title.text = "🧩 $name"
        val plays = blocks.sumOf { it.repeat }
        summary.text = if (blocks.isEmpty()) "Nothing in it yet"
        else "${blocks.size} clip${if (blocks.size == 1) "" else "s"} · $plays play${if (plays == 1) "" else "s"} · ${Format.dur(TimelineMath.length(blocks))}"
        loopButton.text = if (loop) "🔁 Loop: on" else "🔁 Loop: off"
        empty.visibility = if (blocks.isEmpty()) View.VISIBLE else View.GONE
        blockAdapter.notifyDataSetChanged()
    }

    private fun paintShelf() {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        inventory = Store.allClips(private = isPrivate)
            .filter { c -> words.all { it in c.video.name.lowercase() || it in c.clip.name.lowercase() } }
            .sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start }))
        shelfAdapter.notifyDataSetChanged()
    }

    /* ---------- building ---------- */

    private fun partOf(c: ClipRef) = EditPart(c.video, c.clip.start, maxOf(c.clip.end, c.clip.start + EditPlan.MIN_PART_MS), zoom = c.clip.zoom)

    internal fun add(c: ClipRef, times: Int = 1) {
        blocks = TimelineMath.add(blocks, partOf(c), times)
        changed()
        list.scrollToPosition(maxOf(0, blocks.size - 1))
        Toast.makeText(this, "Added “${Format.clipTitle(c.clip).let { if (c.clip.name.isBlank()) c.video.name.substringBeforeLast('.') + " " + it else it }}”" +
            if (times > 1) " ×$times" else "", Toast.LENGTH_SHORT).show()
    }

    private fun addTimes(c: ClipRef) {
        val choices = intArrayOf(1, 2, 3, 4, 5, 10)
        AlertDialog.Builder(this)
            .setTitle("Add it how many times in a row?")
            .setItems(choices.map { if (it == 1) "Once" else "$it×" }.toTypedArray()) { _, i -> add(c, choices[i]) }
            .show()
    }

    internal fun setRepeat(i: Int, times: Int) { blocks = TimelineMath.setRepeat(blocks, i, times); changed() }

    internal fun removeAt(i: Int) { blocks = TimelineMath.remove(blocks, i); changed() }

    /** A block dragged from [from] to [to] and let go (for tests; the list's drag does the same). */
    internal fun moveAndKeep(from: Int, to: Int) { blocks = TimelineMath.move(blocks, from, to); changed() }

    private fun toggleLoop() { loop = !loop; if (blocks.isNotEmpty()) changed() else paint() }

    private fun play() {
        if (blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        startActivity(PlayerActivity.editIntent(this, editId).apply { if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
    }

    private fun saveAsVideo() {
        val e = Store.edit(editId)
        if (e == null || blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        export.ask(e)
    }

    private fun rename() {
        Rename.ask(this, "✏ Name this timeline", name, "Timeline") { n ->
            name = n
            if (Store.edit(editId) != null) changed() else paint()
        }
    }

    /** The name (or ⋮): another timeline, a new one, or delete this one. */
    private fun chooseTimeline(anchor: View) {
        val others = timelines().filter { it.id != editId }
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "➕ New timeline")
            others.take(30).forEachIndexed { i, e -> menu.add(0, 100 + i, 1, "🧩 ${e.name}") }
            if (Store.edit(editId) != null) menu.add(0, 2, 2, "🗑 Delete this timeline")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startNew()
                    2 -> AlertDialog.Builder(this@TimelineActivity)
                        .setMessage("Delete “$name”? The clips themselves stay.")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteEdit(editId); open("") }
                        .setNegativeButton("Keep", null)
                        .show()
                    else -> others.getOrNull(it.itemId - 100)?.let { e -> load(e) }
                }
                true
            }
            show()
        }
    }

    /** For tests: the timeline as blocks, and its edit's id. */
    internal fun blocksForTest() = blocks
    internal fun editIdForTest() = editId
    internal fun shelfForTest() = inventory

    /* ---------- the list of blocks ---------- */

    private inner class BlockHolder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewWithTag("image")
        val label: TextView = view.findViewWithTag("label")
        val info: TextView = view.findViewWithTag("info")
        val times: TextView = view.findViewWithTag("times")
        val less: TextView = view.findViewWithTag("less")
        val more: TextView = view.findViewWithTag("more")
        val handle: TextView = view.findViewWithTag("handle")
        val drop: View = view.findViewWithTag("drop")
    }

    private inner class BlockAdapter : RecyclerView.Adapter<BlockHolder>() {
        override fun getItemCount() = blocks.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BlockHolder {
            val c = parent.context
            fun small(label: String, desc: String, tag: String) = c.text(label, 18f, R.color.text, bold = true).apply {
                gravity = Gravity.CENTER
                minWidth = c.dp(40); minHeight = c.dp(40)
                contentDescription = desc
                this.tag = tag
                val tv = android.util.TypedValue()
                c.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
                setBackgroundResource(tv.resourceId)
            }
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(4), c.dp(6), c.dp(4), c.dp(6))
                setBackgroundColor(c.color(R.color.surface))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = c.dp(4) }
                addView(small("≡", "Drag to move it", "handle").apply { setTextColor(c.color(R.color.muted)) })
                addView(ImageView(c).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(c.color(R.color.surface2))
                    tag = "image"
                }, lp(c.dp(80), c.dp(45)).apply { marginEnd = c.dp(8) })
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(c.text("", 14f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "label" })
                    addView(c.text("", 12f, R.color.muted).apply { maxLines = 1; tag = "info" })
                }, lp(0, WRAP, 1f))
                addView(small("−", "Play it one time fewer", "less"))
                addView(c.text("", 15f, R.color.gold, bold = true).apply { gravity = Gravity.CENTER; minWidth = c.dp(34); tag = "times" })
                addView(small("+", "Play it one more time", "more"))
                addView(small("✕", "Take it out of the timeline", "drop").apply { setTextColor(c.color(R.color.muted)) })
            }
            val h = BlockHolder(row)
            h.handle.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) dragger.startDrag(h); false }
            h.less.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> if (blocks[i].repeat > 1) setRepeat(i, blocks[i].repeat - 1) } }
            h.more.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> setRepeat(i, blocks[i].repeat + 1) } }
            h.drop.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> removeAt(i) } }
            return h
        }

        override fun onBindViewHolder(h: BlockHolder, i: Int) {
            val b = blocks[i]
            val p = b.part
            val clip = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }
            h.label.text = "${i + 1}. " + (clip?.name?.takeIf { it.isNotBlank() } ?: p.video.name.substringBeforeLast('.'))
            h.info.text = "${Format.dur(p.start)}–${Format.dur(p.end)} · " + String.format(java.util.Locale.US, "%.0f s", p.length / 1000.0) +
                (if (clip?.name?.isNotBlank() == true) " · ${p.video.name}" else "")
            h.times.text = "×${b.repeat}"
            h.less.alpha = if (b.repeat > 1) 1f else 0.35f
            h.itemView.named("timeline:block$i")
            h.more.named("timeline:more$i")
            h.less.named("timeline:less$i")
            h.drop.named("timeline:drop$i")
            ThumbLoader.load(h.image, p.video, p.start)
        }
    }

    /* ---------- the clips to add ---------- */

    private inner class ShelfHolder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewWithTag("image")
        val label: TextView = view.findViewWithTag("label")
        val info: TextView = view.findViewWithTag("info")
    }

    private inner class ShelfAdapter : RecyclerView.Adapter<ShelfHolder>() {
        override fun getItemCount() = inventory.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ShelfHolder {
            val c = parent.context
            val w = (parent.width - parent.paddingLeft - parent.paddingRight) / 3
            val tile = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(3), c.dp(4), c.dp(3), c.dp(4))
                val tv = android.util.TypedValue()
                c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                addView(ImageView(c).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(c.color(R.color.surface2))
                    tag = "image"
                }, lp(MATCH, if (w > 0) (w - c.dp(6)) * 9 / 16 else c.dp(60)))
                addView(c.text("", 12f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "label" })
                addView(c.text("", 11f, R.color.muted).apply { maxLines = 1; tag = "info" })
            }
            return ShelfHolder(tile)
        }

        override fun onBindViewHolder(h: ShelfHolder, i: Int) {
            val c = inventory[i]
            h.label.text = c.clip.name.ifBlank { c.video.name.substringBeforeLast('.') }
            h.info.text = "${Format.dur(c.clip.start)} · " + String.format(java.util.Locale.US, "%.0f s", c.clip.length / 1000.0) +
                (if (c.clip.rating > 0) " " + Format.stars(c.clip.rating) else "")
            h.itemView.setOnClickListener { add(c) }
            h.itemView.setOnLongClickListener { addTimes(c); true }
            h.itemView.contentDescription = "Add ${h.label.text} to the timeline"
            h.itemView.named("timeline:clip$i")
            ThumbLoader.load(h.image, c.video, c.clip.start)
        }
    }

    companion object {
        const val EXTRA_EDIT = "timelineEdit"

        fun intent(context: Context, private: Boolean = false, editId: String? = null): Intent =
            Intent(context, TimelineActivity::class.java).apply {
                if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true)
                if (editId != null) putExtra(EXTRA_EDIT, editId)
            }
    }
}
