package app.videobrowser.player.edits

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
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
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.player.TimelineMath.Block
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.ui.PrivacyDialogs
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
 * put them in any order, − / + for how many times each plays in a row, ✕ to take one out, and tap
 * one to ✂ trim it there. The strip at the top is the whole timeline (tap it to play from there);
 * 🌗 fades through black between clips. ▶ plays it, ⬇ saves it as a video file or a GIF. Each
 * timeline is kept as an edit (it shows in Edits too), saved as it's built. In private mode, it's
 * built from the private area's clips and stays private.
 */
class TimelineActivity : app.videobrowser.player.ui.VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private var musicFor: String? = null
    private val pickMusic = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val id = musicFor
        musicFor = null
        val e = id?.let { Store.edit(it) }
        if (uri != null && e != null && mayEdit(e)) {
            val readable = runCatching {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { } != null
            }.getOrDefault(false)
            if (readable) commit(e.copy(layers = e.layers.copy(music = uri.toString())), "Choose music")
            else Toast.makeText(this, "Choose an audio document that allows lasting read access.", Toast.LENGTH_LONG).show()
        }
    }

    private fun mayEdit(e: Edit) = e.id == editId && Store.isPrivateEdit(e) == isPrivate && (!isPrivate || Privacy.unlocked && !Privacy.decoy)

    private val export = ExportStarter(this) { if (isPrivate) guard.expectReturn() }

    /** The timeline being built: an edit's id and name (it's saved once it has a clip). */
    private var editId = ""
    private var name = ""
    private var loop = true
    private var fadeMs = 0L
    /** 🔀 Clips overlap in playback and export instead of fading through black. */
    private var blend = false
    private var layers = TimelineLayers()
    private var blocks: List<Block> = emptyList()
    private var query = ""
    private var inventory: List<ClipRef> = emptyList()

    private lateinit var title: TextView
    private lateinit var summary: TextView
    private lateinit var empty: TextView
    private lateinit var loopButton: TextView
    private lateinit var fadeButton: TextView
    private lateinit var undoButton: TextView
    private lateinit var redoButton: TextView
    private val history by lazy { ViewModelProvider(this)[TimelineHistoryModel::class.java].history }
    private lateinit var strip: LinearLayout
    private lateinit var list: RecyclerView
    private lateinit var shelf: RecyclerView
    private lateinit var listBox: android.widget.FrameLayout
    private lateinit var shelfArea: LinearLayout
    private lateinit var expandButton: TextView
    /** ▶ The clip being looked at before adding it (or a block of the timeline), above the list. */
    private lateinit var previewBox: LinearLayout
    private lateinit var preview: ClipPreview
    private lateinit var previewLabel: TextView
    private lateinit var previewPlay: TextView
    private lateinit var previewAction: TextView
    private var previewing: Any? = null
    private var trimLook: ClipPreview? = null // Trim dialog preview, paused when the activity stops
    private val blockAdapter = BlockAdapter()
    private val shelfAdapter = ShelfAdapter()
    private lateinit var dragger: ItemTouchHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        musicFor = savedInstanceState?.getString("musicFor")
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
        fadeButton = pill("🌗 Fade") { chooseFade() }.apply { contentDescription = "Fade between clips" }.named("timeline:fade")
        // 🧩 The whole timeline at a glance: each play of a clip as wide as it is long.
        strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(4))
            named("timeline:strip")
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(10), dp(4))
            // Two rows: Play, Save, Undo, Redo and Tools; then Fade and Loop (one row on a wide screen).
            undoButton = barButton("↶", "Undo the last timeline change") { undoChange() }.named("timeline:undo")
            redoButton = barButton("↷", "Redo the last timeline change") { redoChange() }.named("timeline:redo")
            val main = listOf(
                pill("▶ Play", primary = true) { play() }.named("timeline:play"),
                pill("⬇ Save") { saveAsVideo() }.apply { contentDescription = "Save the timeline as a video file" }.named("timeline:save"))
            val wide = resources.configuration.screenWidthDp >= 600 && resources.configuration.fontScale <= 1.25f
            val rows = if (wide) listOf(main + listOf(fadeButton, loopButton)) else listOf(main, listOf(fadeButton, loopButton))
            rows.forEachIndexed { rowIndex, rowButtons ->
                addView(LinearLayout(this@TimelineActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    rowButtons.forEachIndexed { i, button ->
                        button.maxLines = 1
                        button.ellipsize = android.text.TextUtils.TruncateAt.END
                        addView(button, lp(0, WRAP, 1f).apply { if (i < rowButtons.lastIndex) marginEnd = dp(6) })
                    }
                    if (rowIndex == 0) {
                        addView(undoButton, lp(WRAP, WRAP))
                        addView(redoButton, lp(WRAP, WRAP))
                        addView(barButton("⚙", "Timeline tools") { timelineTools(it) }.named("timeline:tools"), lp(WRAP, WRAP))
                    }
                }, lp(MATCH, WRAP).apply { if (rowIndex > 0) topMargin = dp(4) })
            }
        }
        empty = text(
            "Tap clips below to add them here.\nDrag ≡ to change the order, − / + to play one more times in a row, tap one to ✂ trim it.",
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
            override fun isLongPressDragEnabled() = false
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
                changed("Move clip")
            }
        })
        dragger.attachToRecyclerView(list)
        listBox = android.widget.FrameLayout(this).apply {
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
            expandButton = barButton("⤢", "Show more clips") { toggleShelf() }.named("timeline:expand")
            addView(expandButton)
        }
        shelf = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@TimelineActivity, if (resources.configuration.screenWidthDp >= 600) 5 else 3)
            adapter = shelfAdapter
            clipToPadding = false
            setPadding(dp(6), dp(2), dp(6), dp(8))
            setBackgroundColor(color(R.color.surface))
            named("timeline:clips")
        }
        // ═ The divider: drag it to give the clips below more room (or the timeline above).
        val divider = text("═══", 14f, R.color.muted, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(22)
            setBackgroundColor(color(R.color.surface2))
            contentDescription = "Drag to resize the timeline and the clips"
            named("timeline:divider")
        }
        shelfArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(listBox, lp(MATCH, 0, 1f - Prefs.timelineShelf))
            addView(divider, lp(MATCH, WRAP))
            addView(shelfHead, lp(MATCH, WRAP))
            addView(shelf, lp(MATCH, 0, Prefs.timelineShelf))
        }
        divider.setOnTouchListener(object : View.OnTouchListener {
            @SuppressLint("ClickableViewAccessibility")
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val h = shelfArea.height - divider.height - shelfHead.height
                if (h <= 0) return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                        val top = IntArray(2).also { shelfArea.getLocationOnScreen(it) }[1]
                        val listPart = (e.rawY - top - divider.height / 2f) / h
                        setShelfShare(1f - listPart, keep = e.actionMasked == MotionEvent.ACTION_UP)
                    }
                }
                return true
            }
        })
        buildPreviewBox()
        paintExpand(Prefs.timelineShelf)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(summary.apply { setPadding(dp(16), 0, dp(16), dp(2)) }, lp(MATCH, WRAP))
            addView(strip, lp(MATCH, dp(40)))
            addView(actions, lp(MATCH, WRAP))
            addView(previewBox, lp(MATCH, WRAP))
            addView(shelfArea, lp(MATCH, 0, 1f))
            addView(app.videobrowser.player.ui.NavBar(this@TimelineActivity, app.videobrowser.player.ui.NavBar.Tab.TIMELINE, private = isPrivate), lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // Recreated (turned): the timeline it was showing, not the one it was first opened with.
        val wanted = savedInstanceState?.getString(EXTRA_EDIT) ?: intent.getStringExtra(EXTRA_EDIT) ?: remembered
        val retainedEmpty = history.current?.takeIf { it.id == wanted && it.parts.isEmpty() && mayRestore(it) && Store.edit(wanted) == null }
        if (retainedEmpty != null) load(retainedEmpty) else open(wanted)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_EDIT, editId)
        outState.putString("musicFor", musicFor)
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) { history.clear(); blocks = emptyList(); paint(); return }
        // Changed elsewhere meanwhile (the edit tools, the Edits tab): show it as it is now. One that has
        // become private (or no longer is) belongs to the other mode; one deleted meanwhile (its video
        // deleted) isn't kept or saved back: either way another timeline opens.
        val e = Store.edit(editId)?.takeUnless { isPrivate && Privacy.decoy }
        when {
            e != null && Store.isPrivateEdit(e) == isPrivate -> load(e)
            e != null || blocks.isNotEmpty() -> open("")
            else -> paint()
        }
        paintShelf()
    }

    override fun onStop() {
        super.onStop()
        trimLook?.pause()
        closePreview()
        if (isPrivate) guard.stop()
        if (isPrivate && (!Privacy.unlocked || Privacy.decoy)) history.clear()
        Store.flush()
    }

    private var remembered: String
        get() = if (isPrivate) Prefs.privateTimelineEdit else Prefs.timelineEdit
        set(v) { if (isPrivate) Prefs.privateTimelineEdit = v else Prefs.timelineEdit = v }

    /** The timelines here: the private area's in private mode, the others otherwise. */
    private fun timelines(): List<Edit> = Store.edits(private = isPrivate)

    /** Opens [id] (or, if it's gone, the last one changed; or a new, empty one). */
    private fun open(id: String) {
        // 🎭 A decoy session: no private timeline, however it was remembered.
        val e = (if (isPrivate && Privacy.decoy) null else Store.edit(id)?.takeIf { Store.isPrivateEdit(it) == isPrivate }) ?: timelines().firstOrNull()
        if (e != null) load(e) else startNew()
    }

    private fun load(e: Edit) {
        history.open(e)
        show(e)
    }

    private fun show(e: Edit) {
        editId = e.id
        name = e.name
        loop = e.loop
        fadeMs = e.fadeMs
        blend = e.blend
        layers = e.layers
        blocks = TimelineMath.blocks(e.parts)
        remembered = e.id
        paint()
    }

    private fun startNew() {
        load(Edit(Store.newEditId(), TimelineMath.newName(timelines().map { it.name }), emptyList()))
    }

    private fun snapshot(): Edit = (history.current?.takeIf { it.id == editId } ?: Edit(editId, name, emptyList()))
        .copy(name = name, parts = TimelineMath.parts(blocks), loop = loop, fadeMs = fadeMs, blend = blend && fadeMs > 0, layers = layers)

    /** Older references cannot restore public access after a video is moved into the private area. */
    private fun mayRestore(e: Edit): Boolean = (!isPrivate || Privacy.unlocked && !Privacy.decoy) &&
        (e.parts.isEmpty() || e.parts.any { Store.isPrivateNow(it.video) } == isPrivate && Store.isPrivateEdit(e) == isPrivate) &&
        e.parts.none { Store.inBin(it.video.key) }

    /** Dialogs and history must not overwrite an edit changed or removed from another screen. */
    private fun canChange(): Boolean {
        if (isFinishing || isDestroyed) return false
        if (isPrivate && (!Privacy.unlocked || Privacy.decoy)) {
            history.clear(); blocks = emptyList(); paint(); return false
        }
        if (Store.writeBlocked) {
            rollback()
            Toast.makeText(this, Store.lastError?.message ?: "Saved edits could not be read safely. Changes are blocked until the data is recovered.", Toast.LENGTH_LONG).show()
            return false
        }
        val saved = Store.edit(editId)
        // No history (a new timeline never saved, or one whose history was let go): the last accepted
        // state is what is saved, or an empty timeline. Never nothing, so a refused change can't stay.
        val current = history.current ?: run {
            val base = saved?.takeIf(::mayEdit) ?: if (saved == null) Edit(editId, name, emptyList()) else null
            if (base == null) { rollback(); return false }
            history.open(base)
            base
        }
        if (!mayRestore(current) || (current.parts.isNotEmpty() && !TimelineHistory.sameContent(current, saved)) ||
            (current.parts.isEmpty() && saved != null && !TimelineHistory.sameContent(current, saved))) {
            history.clear()
            open(editId)
            Toast.makeText(this, "This timeline changed elsewhere. Its current version is shown.", Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    /** Saved at once, with one history entry for the whole operation. Null, or why it was refused (and undone). */
    private fun changed(action: String = "Edit timeline"): String? {
        blocks = TimelineMath.tidy(blocks)
        return commit(snapshot(), action)
    }

    /**
     * ↩ A change refused: the timeline goes back to its last accepted state (as saved), or to empty
     * for a new one never saved, so nothing refused stays behind in it (to fail every later change).
     */
    private fun rollback() {
        val accepted = history.current?.takeIf { it.id == editId } ?: Store.edit(editId)?.takeIf(::mayEdit)
        if (accepted != null) show(accepted) else { blocks = emptyList(); paint() }
    }

    private fun commit(proposed: Edit, action: String): String? {
        if (!canChange()) { rollback(); return "The timeline changed or is not available for editing." }
        if (proposed.id != editId) { rollback(); return "The timeline changed or is not available for editing." }
        if (!mayRestore(proposed)) { rollback(); return "A source is no longer available in this area." }
        // ⏱ Each part's copy of its video's length as Store knows it now (the player's measure, a
        // gallery length a fraction short), before the check: as Store itself saves it.
        val e = Store.mendLengths(proposed)
        if (TimelineHistory.sameContent(e, history.current)) { history.current?.let(::show); return null }
        // Store runs the whole-edit check itself; its refusal names the part in plain words.
        return when (val result = Store.trySaveEdit(e)) {
            is Store.SaveEditResult.Saved -> { history.record(result.edit, action); show(result.edit); null }
            is Store.SaveEditResult.Rejected -> {
                rollback()
                Toast.makeText(this, result.problem.message, Toast.LENGTH_LONG).show()
                result.problem.message
            }
        }
    }

    internal fun undoChange() = restoreHistory(redo = false)
    internal fun redoChange() = restoreHistory(redo = true)

    private fun restoreHistory(redo: Boolean) {
        if (!canChange()) return
        val target = (if (redo) history.redoTarget else history.undoTarget) ?: return
        if (!mayRestore(target)) {
            history.clear()
            Store.edit(editId)?.takeIf(::mayEdit)?.let(::load) ?: startNew()
            Toast.makeText(this, "History cleared because its source is no longer available here.", Toast.LENGTH_LONG).show()
            return
        }
        // Do not consume an undo entry until persistence has accepted its whole snapshot.
        when (val result = Store.trySaveEdit(target)) {
            is Store.SaveEditResult.Saved -> {
                if (redo) history.redo() else history.undo()
                history.saved(result.edit)
                show(result.edit)
            }
            is Store.SaveEditResult.Rejected -> Toast.makeText(this, result.problem.message, Toast.LENGTH_LONG).show()
        }
        paintShelf()
    }

    private fun paint() {
        title.text = "🧩 $name"
        val plays = blocks.sumOf { it.repeat }
        val duration = EditRenderPlan.compile(snapshot()).durationMs
        summary.text = if (blocks.isEmpty()) "Nothing in it yet"
        else "${blocks.size} clip${if (blocks.size == 1) "" else "s"} · $plays play${if (plays == 1) "" else "s"} · ${Format.dur(duration)}"
        loopButton.text = if (loop) "🔁 Loop: on" else "🔁 Loop: off"
        fadeButton.text = when {
            fadeMs <= 0 -> "🌗 Fade: off"
            blend -> if (fadeMs < 700) "🔀 Blend: quick" else "🔀 Blend: gentle"
            fadeMs < 700 -> "🌗 Fade: quick"
            else -> "🌗 Fade: gentle"
        }
        undoButton.isEnabled = history.undoTarget != null
        redoButton.isEnabled = history.redoTarget != null
        undoButton.alpha = if (undoButton.isEnabled) 1f else 0.35f
        redoButton.alpha = if (redoButton.isEnabled) 1f else 0.35f
        undoButton.contentDescription = history.undoAction?.let { "Undo: $it" } ?: "Nothing to undo"
        redoButton.contentDescription = history.redoAction?.let { "Redo: $it" } ?: "Nothing to redo"
        empty.visibility = if (blocks.isEmpty()) View.VISIBLE else View.GONE
        blockAdapter.notifyDataSetChanged()
        paintStrip()
    }

    /** 🧩 The strip: a picture for each play of each clip, as wide as it plays; a tap plays from there. */
    private fun paintStrip() {
        strip.removeAllViews()
        val parts = TimelineMath.parts(blocks)
        strip.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        if (parts.isEmpty()) return
        val plan = EditRenderPlan.compile(snapshot())
        // A very long timeline: its plays shown a few at a time (each still where it plays).
        val every = (parts.size + MAX_STRIP - 1) / MAX_STRIP
        parts.forEachIndexed { i, p ->
            if (i % every != 0) return@forEachIndexed
            val startUs = plan.spans[i].startUs
            val start = startUs / 1000
            val shownLen = (plan.spans.getOrNull(i + every)?.startUs ?: plan.totalUs) - startUs
            strip.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(color(R.color.surface2))
                contentDescription = "Play the timeline from ${Format.dur(start)}"
                setOnClickListener { play(start) }
                named("timeline:strip$i")
                ThumbLoader.load(this, p.video, p.start)
            }, lp(0, MATCH, (shownLen.coerceAtLeast(1) / 1000.0).toFloat()).apply { marginEnd = if (fadeMs > 0) dp(3) else dp(1) })
        }
    }

    /**
     * 🌗 None, quick or gentle fades through black between clips (also in the saved video or GIF),
     * or 🔀 blends one into the next, in both the preview and saved video.
     */
    private fun chooseFade() {
        val options = EditPlan.betweenParts
        val labels = options.map { (ms, blends, label) ->
            if (blends) "🔀 ${if (ms < 700) "Quick" else "Gentle"} blend, one into the next" else label
        }.toTypedArray()
        val now = options.indexOfFirst { it.first == fadeMs && it.second == (blend && fadeMs > 0) }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("🌗 Between clips")
            .setSingleChoiceItems(labels, now) { d, i ->
                setFade(options[i].first, options[i].second)
                d.dismiss()
            }
            .safeShow()
    }

    internal fun setFade(ms: Long, blend: Boolean = false) {
        fadeMs = ms.coerceIn(0, EditPlan.MAX_FADE_MS)
        this.blend = blend && fadeMs > 0
        changed("Change transition")
    }

    /**
     * ✂ Trims a clip here, on a strip of its pictures: drag A and B. It changes every play of it in
     * this timeline; ticked, the saved clip too.
     */
    private fun trim(i: Int) {
        val b = blocks.getOrNull(i) ?: return
        val p = b.part
        val clip = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }
        // ⏱ As long as the player measured it, if longer than this copy says (raised at the next save).
        val whole = maxOf(p.video.durationMs, p.end, Store.knownLength(p.video))
        closePreview()
        val label = text("", 14f, R.color.text, bold = true).apply { named("trim:times") }
        fun paintLabel(a: Long, z: Long) {
            label.text = "${Format.precise(a)}–${Format.precise(z)} · " + String.format(java.util.Locale.US, "%.1f s", (z - a) / 1000.0)
        }
        // ▶ What A and B look like: the picture at the mark being dragged, or A–B playing.
        val look = ClipPreview(this).apply { loop = true; named("trim:preview") }
        trimLook = look
        val playAB = barButton("▶ Play A–B", "Play from A to B") { }.named("trim:play")
        look.onPlaying = { playing -> playAB.text = if (playing) "⏸ Pause" else "▶ Play A–B" }
        lateinit var bar: app.videobrowser.player.clips.TrimBar
        bar = app.videobrowser.player.clips.TrimBar(this, object : app.videobrowser.player.clips.TrimBar.Listener {
            override fun onMark(which: Char, ms: Long, done: Boolean) {
                paintLabel(bar.a, bar.b)
                look.showAt(p.video, ms, exact = done)
            }
            override fun onScrub(ms: Long, done: Boolean) = look.showAt(p.video, ms, exact = done)
        }, stripDp = 56).apply { named("trim:bar") }
        playAB.setOnClickListener { if (look.isPlaying()) look.pause() else look.play(p.video, bar.a, bar.b) }
        /** A or B moved by [step] ms (never past the other, nor out of the video), its picture shown. */
        fun nudge(which: Char, step: Long) {
            var a = bar.a; var z = bar.b
            if (which == 'A') a = (a + step).coerceIn(0, z - EditPlan.MIN_PART_MS)
            else z = (z + step).coerceIn(a + EditPlan.MIN_PART_MS, whole)
            bar.setMarks(a, z, emptyList())
            paintLabel(a, z)
            look.showAt(p.video, if (which == 'A') a else z)
        }
        fun nudges(which: Char) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(which.toString(), 14f, R.color.gold, bold = true).apply { minWidth = dp(22) })
            addView(barButton("−1s", "$which one second earlier") { nudge(which, -1000) }.named("trim:${which.lowercaseChar()}-1s"))
            addView(barButton("−0.1", "$which a tenth of a second earlier") { nudge(which, -100) }.named("trim:${which.lowercaseChar()}-"))
            addView(barButton("👁", "Show the picture at $which") { look.showAt(p.video, if (which == 'A') bar.a else bar.b) }.named("trim:${which.lowercaseChar()}-see"))
            addView(barButton("+0.1", "$which a tenth of a second later") { nudge(which, 100) }.named("trim:${which.lowercaseChar()}+"))
            addView(barButton("+1s", "$which one second later") { nudge(which, 1000) }.named("trim:${which.lowercaseChar()}+1s"))
        }
        bar.setVideo(p.video.uri, whole)
        val pad = maxOf((p.end - p.start) / 2, 2_000L)
        bar.zoomTo((p.start - pad).coerceAtLeast(0)..(p.end + pad).coerceAtMost(whole))
        bar.setMarks(p.start, p.end, emptyList())
        paintLabel(p.start, p.end)
        look.showAt(p.video, p.start)
        val alsoClip = android.widget.CheckBox(this).apply {
            text = "Change the saved clip too (timeline Undo won't change that clip)"
            setTextColor(color(R.color.text))
            named("trim:clip")
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(look, lp(MATCH, minOf(resources.displayMetrics.widthPixels * 9 / 16, dp(200))))
            addView(LinearLayout(this@TimelineActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label, lp(0, WRAP, 1f))
                addView(playAB)
            }, lp(MATCH, WRAP).apply { topMargin = dp(4) })
            addView(bar, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(nudges('A'), lp(MATCH, WRAP))
            addView(nudges('B'), lp(MATCH, WRAP))
            addView(text(
                (if (b.repeat > 1) "Every one of its ${b.repeat} plays here changes. " else "") + "Drag A and B and watch the picture above, or nudge them; ▶ plays A to B.",
                12f, R.color.muted,
            ), lp(MATCH, WRAP).apply { topMargin = dp(6) })
            if (clip != null) addView(alsoClip, lp(MATCH, WRAP))
        }
        AlertDialog.Builder(this)
            .setTitle("✂ Trim this clip")
            .setView(body)
            .setPositiveButton("Keep") { _, _ -> trimTo(i, bar.a, bar.b, alsoClip.isChecked && clip != null) }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { bar.release(); look.release(); trimLook = null }
            .safeShow()
    }

    /** ✂ Block [i] now [a]–[z] (and, [clipToo], the saved clip it was). */
    internal fun trimTo(i: Int, a: Long, z: Long, clipToo: Boolean = false) {
        if (!canChange()) return
        val p = blocks.getOrNull(i)?.part ?: return
        val clip = if (clipToo) Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end } else null
        // The clip as trimmed, before it may join the block next to it (which moves the blocks after it up).
        val length = maxOf(p.video.durationMs, Store.knownLength(p.video))
        val now = TimelineMath.trimmed(p, a, z, length)
        blocks = TimelineMath.trim(blocks, i, a, z, length)
        if (clip != null) Store.updateClip(p.video.key, clip.copy(start = now.start, end = now.end))
        changed("Trim clip")
        paintShelf()
    }

    private fun paintShelf() {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        inventory = Store.allClips(private = isPrivate)
            .filter { c -> words.all { it in c.video.name.lowercase() || it in c.clip.name.lowercase() } }
            .sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start }))
        shelfAdapter.notifyDataSetChanged()
    }

    /* ---------- room for the clips, and looking before adding ---------- */

    /** The clips below take [share] of the lower part (the timeline the rest); [keep] remembers it. */
    internal fun setShelfShare(share: Float, keep: Boolean = true) {
        val s = share.coerceIn(Prefs.TIMELINE_SHELF_MIN, Prefs.TIMELINE_SHELF_MAX)
        (listBox.layoutParams as LinearLayout.LayoutParams).weight = 1f - s
        (shelf.layoutParams as LinearLayout.LayoutParams).weight = s
        shelfArea.requestLayout()
        if (keep) Prefs.timelineShelf = s
        paintExpand(s)
    }

    private fun shelfShare() = (shelf.layoutParams as LinearLayout.LayoutParams).weight

    private fun paintExpand(s: Float = shelfShare()) {
        val big = s >= Prefs.TIMELINE_SHELF_MAX - 0.01f
        expandButton.text = if (big) "⤡" else "⤢"
        expandButton.contentDescription = if (big) "Show the timeline again" else "Show more clips"
    }

    /** ⤢ The clips take nearly all the room; again, back to how it was before. */
    private var shareBefore = 0.6f
    private fun toggleShelf() {
        val now = shelfShare()
        if (now >= Prefs.TIMELINE_SHELF_MAX - 0.01f) setShelfShare(shareBefore.coerceAtMost(0.75f))
        else { shareBefore = now; setShelfShare(Prefs.TIMELINE_SHELF_MAX) }
    }

    private fun buildPreviewBox() {
        preview = ClipPreview(this).apply { named("timeline:preview") }
        previewLabel = text("", 13f, R.color.text, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            named("timeline:preview-label")
        }
        previewPlay = barButton("⏸", "Pause") { togglePreviewPlay() }.named("timeline:preview-play")
        previewAction = barButton("", "") { previewAct() }.named("timeline:preview-action")
        preview.onPlaying = { playing ->
            previewPlay.text = if (playing) "⏸" else "▶"
            previewPlay.contentDescription = if (playing) "Pause" else "Play it again"
        }
        val width = resources.displayMetrics.widthPixels
        val height = minOf(width * 9 / 16, dp(if (resources.configuration.screenHeightDp >= 700) 220 else 170))
        previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(2), dp(8), dp(4))
            addView(preview, lp(MATCH, height))
            addView(LinearLayout(this@TimelineActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(previewPlay)
                addView(previewLabel, lp(0, WRAP, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
                addView(previewAction)
                addView(barButton("✕", "Close the preview") { closePreview() }.named("timeline:preview-close"))
            }, lp(MATCH, WRAP))
        }
    }

    /** ▶ Plays a saved clip, looping, above the timeline; ➕ there adds it. */
    internal fun previewClip(c: ClipRef) {
        if (Store.isPrivateNow(c.video) != isPrivate) return
        val p = partOf(c)
        previewing = c
        previewLabel.text = "Source preview · " + ClipNames.shown(c.video, c.clip) + " · " + Format.precise(p.start) + "–" + Format.precise(p.end)
        previewAction.text = "➕ Add"
        previewAction.contentDescription = "Add this clip to the timeline"
        showPreview(p)
    }

    /** ▶ Plays block [i] of the timeline, looping; ✂ there trims it. */
    internal fun previewBlock(i: Int) {
        val p = blocks.getOrNull(i)?.part ?: return
        previewing = i
        previewLabel.text = "Source preview · ${i + 1}. " + p.video.name.substringBeforeLast('.') + " · " + Format.precise(p.start) + "–" + Format.precise(p.end)
        previewAction.text = "✂ Trim"
        previewAction.contentDescription = "Trim this clip"
        showPreview(p)
    }

    /** PC videos given a new link here (the timeline's own parts keep the one they were saved with). */
    private val renewedLinks = HashMap<String, app.videobrowser.player.data.VideoRef>()

    /** Which preview was asked for last: a renewed link arriving late only plays if it's still that one. */
    private var previewGen = 0

    private fun showPreview(asked: EditPart) {
        previewBox.visibility = View.VISIBLE
        previewLabel.contentDescription = "${previewLabel.text}. This part at its own speed, volume and framing. Use Play timeline for captions and transitions."
        preview.loop = true
        val gen = ++previewGen
        // A PC video whose link ran out gets a new one first (off the main thread), as the player does;
        // once renewed, later previews of that video use the new link.
        val v = renewedLinks[asked.video.key]?.takeIf { it.uri != asked.video.uri && asked.video.isRemote } ?: asked.video
        val p = if (v === asked.video) asked else asked.copy(video = v)
        if (!v.isRemote || !app.videobrowser.player.pc.PcBrowser.isSignedIn(this) || !app.videobrowser.player.pc.PcBrowser.stale(this, v)) {
            // As the job will make it: the part's own speed, volume and zoom.
            preview.playParts(listOf(p), ClipPreview.currentLooks(listOf(p)))
            return
        }
        val ctx = applicationContext
        Thread {
            val fresh = runCatching { app.videobrowser.player.pc.PcLinks.renewParts(ctx, listOf(p)).first() }.getOrDefault(p)
            runOnUiThread {
                if (fresh.video.uri != p.video.uri) renewedLinks[fresh.video.key] = fresh.video
                if (gen != previewGen || isDestroyed || isFinishing || previewing == null || !::preview.isInitialized) return@runOnUiThread
                preview.playParts(listOf(fresh), ClipPreview.currentLooks(listOf(fresh)))
            }
        }.apply { isDaemon = true; name = "vb-preview-link" }.start()
    }

    private fun togglePreviewPlay() {
        if (preview.isPlaying()) { preview.pause(); return }
        when (val w = previewing) {
            is ClipRef -> previewClip(w)
            is Int -> previewBlock(w)
        }
    }

    private fun previewAct() {
        when (val w = previewing) {
            is ClipRef -> add(w)
            is Int -> { closePreview(); trim(w) }
        }
    }

    internal fun closePreview() {
        previewing = null
        previewGen++
        if (!::preview.isInitialized) return
        preview.release()
        previewBox.visibility = View.GONE
    }

    internal fun previewingForTest() = previewing

    /* ---------- building ---------- */

    private fun partOf(c: ClipRef) = EditPart(c.video, c.clip.start, maxOf(c.clip.end, c.clip.start + EditPlan.MIN_PART_MS), zoom = c.clip.zoom)

    internal fun add(c: ClipRef, times: Int = 1) {
        if (!canChange() || Store.isPrivateNow(c.video) != isPrivate || Store.inBin(c.video.key)) return
        blocks = TimelineMath.add(blocks, partOf(c), times)
        // Refused (and undone): its reason is on screen, not "Added".
        if (changed("Add clip") != null) return
        list.scrollToPosition(maxOf(0, blocks.size - 1))
        Toast.makeText(this, "Added “${Format.clipTitle(c.clip).let { if (c.clip.name.isBlank()) c.video.name.substringBeforeLast('.') + " " + it else it }}”" +
            if (times > 1) " ×$times" else "", Toast.LENGTH_SHORT).show()
    }

    private fun addTimes(c: ClipRef) {
        val choices = intArrayOf(1, 2, 3, 4, 5, 10)
        AlertDialog.Builder(this)
            .setTitle("Add it how many times in a row?")
            .setItems(choices.map { if (it == 1) "Once" else "$it×" }.toTypedArray()) { _, i -> add(c, choices[i]) }
            .safeShow()
    }

    internal fun setRepeat(i: Int, times: Int) { blocks = TimelineMath.setRepeat(blocks, i, times); changed("Change repeats") }

    internal fun removeAt(i: Int) { blocks = TimelineMath.remove(blocks, i); changed("Remove clip") }

    /** A block dragged from [from] to [to] and let go (for tests; the list's drag does the same). */
    internal fun moveAndKeep(from: Int, to: Int) { blocks = TimelineMath.move(blocks, from, to); changed("Move clip") }

    private fun toggleLoop() { loop = !loop; changed("Change looping") }

    private fun play(atMs: Long = 0) {
        if (blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        startActivity(PlayerActivity.editIntent(this, editId, atMs).apply { if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
    }

    private fun saveAsVideo() {
        val e = Store.edit(editId)
        if (e == null || blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        export.ask(e)
    }

    /** The complete edit and, for a clip dialog, its block must still be the ones it opened on. */
    private fun captionDialogCurrent(before: Edit, index: Int? = null, selected: Block? = null): Boolean {
        if (!canChange()) return false
        if (before.id != editId || !TimelineHistory.sameContent(before, history.current) ||
            index != null && blocks.getOrNull(index) != selected) {
            history.current?.let(::show)
            Toast.makeText(this, "The timeline changed while the caption editor was open. Reopen captions on the current version.", Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    internal fun openFixedCaptions() {
        if (!canChange()) return
        val before = history.current?.let { EditRenderPlan.compile(it).edit } ?: return
        TimelineCaptionEditor.show(this, before, { captionDialogCurrent(before) }) { proposed ->
            if (!captionDialogCurrent(before)) "The timeline changed."
            else commit(before.copy(layers = proposed), "Change fixed timeline captions")
        }
    }

    internal fun openClipCaptions(index: Int) {
        if (!canChange()) return
        val before = history.current?.let { EditRenderPlan.compile(it).edit } ?: return
        val selected = blocks.getOrNull(index) ?: return
        ClipCaptionEditor.show(this, before, index, { captionDialogCurrent(before, index, selected) }) { drafts ->
            if (!captionDialogCurrent(before, index, selected)) "The timeline changed."
            else try {
                commit(CaptionEditorActions.editClip(before, index, drafts), "Change Follow clip captions")
            } catch (error: IllegalArgumentException) { error.message ?: "The captions are invalid." }
        }
    }

    internal fun openCaptionOverview() {
        if (!canChange()) return
        val before = history.current?.let { EditRenderPlan.compile(it).edit } ?: return
        CaptionOverview.show(this, before, { captionDialogCurrent(before) }, ::openFixedCaptions, ::openClipCaptions) { proposed, action ->
            if (!captionDialogCurrent(before)) "The timeline changed." else commit(proposed, action)
        }
    }

    private fun musicOptions() {
        val e = Store.edit(editId)?.takeIf(::mayEdit) ?: return
        val options = if (e.layers.music.isEmpty()) listOf("Choose audio file…")
            else listOf("Replace audio file…", "Music volume…", "Remove music")
        AlertDialog.Builder(this).setTitle("Background music").setItems(options.toTypedArray()) { _, i ->
            fun update(volume: Float = e.layers.musicVolume, uri: String = e.layers.music) {
                val current = Store.edit(e.id)?.takeIf(::mayEdit) ?: return
                commit(current.copy(layers = current.layers.copy(music = uri, musicVolume = volume)), "Change music")
            }
            when (i) {
                0 -> { musicFor = e.id; if (isPrivate) guard.expectReturn(); pickMusic.launch(arrayOf("audio/*")) }
                1 -> {
                    val levels = listOf(10, 20, 30, 50, 75, 100)
                    AlertDialog.Builder(this).setTitle("Music volume").setSingleChoiceItems(levels.map { "$it%" }.toTypedArray(),
                        levels.indexOf((100 * e.layers.musicVolume).toInt())) { d, n -> update(volume = levels[n] / 100f); d.dismiss() }.safeShow()
                }
                2 -> update(uri = "")
            }
        }.safeShow()
    }

    private fun rename() {
        val owner = editId
        Rename.ask(this, "✏ Name this timeline", name, "Timeline") { n ->
            if (owner != editId || !canChange()) return@ask
            name = n
            changed("Rename timeline")
        }
    }

    /** The name (or ⋮): another timeline, a new one, or delete this one. */
    private fun chooseTimeline(anchor: View) {
        val others = timelines().filter { it.id != editId }
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "➕ New timeline")
            if (Store.edit(editId)?.let(::mayEdit) == true) {
                menu.add(0, 3, 0, "Title and fixed timeline captions…")
                menu.add(0, 4, 0, "Background music…")
                menu.add(0, 5, 0, "Caption overview and conversions…")
            }
            others.take(30).forEachIndexed { i, e -> menu.add(0, 100 + i, 1, "🧩 ${e.name}") }
            if (Store.edit(editId) != null) menu.add(0, 2, 2, "🗑 Delete this timeline")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startNew()
                    3 -> openFixedCaptions()
                    4 -> musicOptions()
                    5 -> openCaptionOverview()
                    2 -> AlertDialog.Builder(this@TimelineActivity)
                        .setMessage("Delete “$name”? The clips themselves stay.")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteEdit(editId); open("") }
                        .setNegativeButton("Keep", null)
                        .safeShow()
                    else -> others.getOrNull(it.itemId - 100)?.let { e -> load(e) }
                }
                true
            }
            app.videobrowser.player.ui.showActionSheet(this@TimelineActivity, "Timeline", menu)
        }
    }

    /** Tools are kept together so the phone's playback controls stay easy to reach. */
    private fun timelineTools(anchor: View) {
        if (!canChange()) return
        val owner = editId
        PopupMenu(this, anchor).apply {
            menu.add(0, 201, 0, "Save a version copy…").isEnabled = blocks.isNotEmpty()
            menu.add(0, 202, 1, "Play from a timeline time…").isEnabled = blocks.isNotEmpty()
            menu.add(0, 203, 2, "Reverse the clip order").isEnabled = blocks.size > 1
            menu.add(0, 204, 3, "Play each clip once").isEnabled = blocks.any { it.repeat > 1 }
            menu.add(0, 205, 4, "Reset every clip to normal speed").isEnabled = blocks.any { it.part.speed != 1f }
            menu.add(0, 206, 5, "Mute all source audio").isEnabled = blocks.any { it.part.volume != 0f }
            menu.add(0, 207, 6, "Set all source audio to 100%").isEnabled = blocks.any { it.part.volume != 1f }
            menu.add(0, 208, 7, "Clear timeline…").isEnabled = blocks.isNotEmpty()
            menu.add(0, 209, 8, "Caption overview and conversions…").isEnabled = blocks.isNotEmpty()
            setOnMenuItemClickListener {
                if (owner != editId || !canChange()) return@setOnMenuItemClickListener true
                when (it.itemId) {
                    201 -> saveVersion()
                    202 -> jumpToTime()
                    203 -> reverseOrder()
                    204 -> onceEach()
                    205 -> normalSpeeds()
                    206 -> allSourceVolume(0f)
                    207 -> allSourceVolume(1f)
                    209 -> openCaptionOverview()
                    208 -> AlertDialog.Builder(this@TimelineActivity)
                        .setTitle("Clear this timeline?")
                        .setMessage("Its clips and original videos stay. Undo brings this timeline back while this editing session remains open.")
                        .setPositiveButton("Clear") { _, _ -> if (editId == owner) clearTimeline() }
                        .setNegativeButton("Keep", null).safeShow()
                }
                true
            }
            app.videobrowser.player.ui.showActionSheet(this@TimelineActivity, "Timeline tools", menu)
        }
    }

    private fun blockTools(i: Int, anchor: View) {
        if (!canChange()) return
        val block = blocks.getOrNull(i) ?: return
        val owner = editId
        PopupMenu(this, anchor).apply {
            menu.add(0, 301, 0, "Play from this clip")
            menu.add(0, 302, 1, "Set exact repeat count…")
            menu.add(0, 303, 2, "Append a copy at the end")
            menu.add(0, 304, 3, "Move to position…").isEnabled = blocks.size > 1
            menu.add(0, 305, 4, "Split at source time…").isEnabled = block.part.length >= 2 * EditPlan.MIN_PART_MS
            menu.add(0, 306, 5, "Clip speed…")
            menu.add(0, 307, 6, "Source audio volume…")
            menu.add(0, 308, 7, "Trim this clip…")
            menu.add(0, 309, 8, "Remove from timeline")
            menu.add(0, 310, 9, "Captions for this clip…")
            setOnMenuItemClickListener {
                if (owner != editId || blocks.getOrNull(i) != block || !canChange()) return@setOnMenuItemClickListener true
                when (it.itemId) {
                    301 -> {
                        val partIndex = blocks.take(i).sumOf { b -> b.repeat }
                        val plan = EditRenderPlan.compile(snapshot())
                        play((plan.spans.getOrNull(partIndex)?.startUs ?: 0L) / 1000)
                    }
                    302 -> askValue("Number of plays", block.repeat.toString(), "1 to ${TimelineMath.MAX_REPEAT}", "timeline:repeat-value") { value ->
                        val times = value.toIntOrNull()
                        if (times == null || times !in 1..TimelineMath.MAX_REPEAT) "Choose 1 to ${TimelineMath.MAX_REPEAT} plays."
                        else { setRepeat(i, times); null }
                    }
                    303 -> appendCopy(i)
                    304 -> askValue("Move clip ${i + 1}", (i + 1).toString(), "New position: 1 to ${blocks.size}", "timeline:move-value") { value ->
                        val position = value.toIntOrNull()
                        if (position == null || position !in 1..blocks.size) "Choose a position from 1 to ${blocks.size}."
                        else { moveAndKeep(i, position - 1); null }
                    }
                    305 -> askSplit(i)
                    306 -> {
                        val speeds = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)
                        AlertDialog.Builder(this@TimelineActivity).setTitle("Clip speed")
                            .setSingleChoiceItems(speeds.map(Format::speed).toTypedArray(), speeds.indexOf(block.part.speed)) { dialog, which ->
                                if (owner == editId && blocks.getOrNull(i) == block) partSpeed(i, speeds[which])
                                dialog.dismiss()
                            }.safeShow()
                    }
                    307 -> {
                        val levels = listOf(0, 25, 50, 75, 100, 150, 200)
                        AlertDialog.Builder(this@TimelineActivity).setTitle("Source audio · music stays as set")
                            .setSingleChoiceItems(levels.map { level -> if (level == 0) "Mute" else "$level%" }.toTypedArray(), levels.indexOf((block.part.volume * 100).toInt())) { dialog, which ->
                                if (owner == editId && blocks.getOrNull(i) == block) partVolume(i, levels[which] / 100f)
                                dialog.dismiss()
                            }.safeShow()
                    }
                    308 -> trim(i)
                    309 -> removeAt(i)
                    310 -> openClipCaptions(i)
                }
                true
            }
            app.videobrowser.player.ui.showActionSheet(this@TimelineActivity, "Clip ${i + 1} actions", menu)
        }
    }

    private fun askSplit(i: Int) {
        val part = blocks.getOrNull(i)?.part ?: return
        val first = part.start + EditPlan.MIN_PART_MS
        val last = part.end - EditPlan.MIN_PART_MS
        askValue("Split this clip", exactTime(part.start + part.length / 2),
            "Source time from ${exactTime(first)} to ${exactTime(last)}. Each repeat keeps its left/right order." +
                if (fadeMs > 0) " The new join uses this timeline's transition." else "",
            "timeline:split-value", time = true) { value ->
            val point = Format.parseTime(value)
            if (point == null || !splitAt(i, point)) "Choose a source time from ${exactTime(first)} to ${exactTime(last)}."
            else null
        }
    }

    private fun jumpToTime() {
        val plan = EditRenderPlan.compile(snapshot())
        if (plan.totalUs <= 0) return
        askValue("Play from timeline time", "0:00.000", "Output time from 0:00 to ${exactTime(plan.seekMaxMs)}.", "timeline:jump-value", time = true) { value ->
            val at = Format.parseTime(value)
            if (at == null || at < 0 || at > plan.seekMaxMs) "Choose a time at or before ${exactTime(plan.seekMaxMs)}."
            else { play(at); null }
        }
    }

    /** Invalid values stay visible; a dialog from an old edit cannot mutate the newly opened one. */
    private fun askValue(title: String, initial: String, hint: String, tag: String, time: Boolean = false, accept: (String) -> String?) {
        val owner = editId
        val before = history.current
        val input = EditText(this).apply {
            setSingleLine(); setText(initial); selectAll(); named(tag)
            inputType = if (time) InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME else InputType.TYPE_CLASS_NUMBER
        }
        val error = text("", 13f, R.color.accent).named("timeline:value-error")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), 0)
            addView(text(hint, 13f, R.color.muted), lp(MATCH, WRAP))
            addView(input, lp(MATCH, WRAP))
            addView(error, lp(MATCH, WRAP))
        }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(content)
            .setPositiveButton("Apply", null).setNegativeButton("Cancel", null).create()
        PrivacyDialogs.protect(dialog, this)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!canChange() || owner != editId || !TimelineHistory.sameContent(before, history.current)) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val problem = accept(input.text.toString().trim())
                if (problem == null) dialog.dismiss() else error.text = problem
            }
        }
        dialog.show()
    }

    private fun saveVersion() {
        val before = history.current?.takeIf { it.parts.isNotEmpty() } ?: return
        val suggested = TimelineCommands.copyName(before.name, timelines().map { it.name })
        Rename.ask(this, "Save a version copy", suggested, "Timeline name") { newName ->
            if (!canChange() || !TimelineHistory.sameContent(before, history.current)) return@ask
            makeVersion(newName)
        }
    }

    internal fun makeVersion(newName: String): Edit? {
        if (!canChange() || blocks.isEmpty() || newName.isBlank()) return null
        val now = System.currentTimeMillis()
        return when (val result = Store.trySaveEdit(snapshot().copy(id = Store.newEditId(), name = newName.trim(), created = now, updated = now))) {
            is Store.SaveEditResult.Saved -> result.edit.also(::load)
            is Store.SaveEditResult.Rejected -> { Toast.makeText(this, result.problem.message, Toast.LENGTH_LONG).show(); null }
        }
    }

    internal fun appendCopy(i: Int) {
        if (!canChange()) return
        try { commit(CaptionEditorActions.copyBlock(snapshot(), i), "Append clip copy") }
        catch (error: IllegalArgumentException) { Toast.makeText(this, error.message, Toast.LENGTH_LONG).show() }
    }
    internal fun reverseOrder() { blocks = TimelineCommands.reverse(blocks); changed("Reverse clip order") }
    internal fun onceEach() { blocks = TimelineCommands.onceEach(blocks); changed("Play each clip once") }
    internal fun normalSpeeds() { blocks = TimelineCommands.normalSpeed(blocks); changed("Reset clip speeds") }
    internal fun allSourceVolume(volume: Float) {
        if (!volume.isFinite()) return
        blocks = TimelineCommands.sourceVolume(blocks, volume); changed("Change all source audio")
    }
    internal fun clearTimeline() { blocks = emptyList(); changed("Clear timeline") }
    internal fun splitAt(i: Int, sourceMs: Long): Boolean {
        if (!canChange()) return false
        blocks = TimelineCommands.split(blocks, i, sourceMs) ?: return false
        changed("Split clip")
        return true
    }
    internal fun partSpeed(i: Int, speed: Float) {
        if (!speed.isFinite()) return
        blocks = TimelineCommands.changePart(blocks, i) { it.copy(speed = speed.coerceIn(0.1f, 16f)) }; changed("Change clip speed")
    }
    internal fun partVolume(i: Int, volume: Float) {
        if (!volume.isFinite()) return
        blocks = TimelineCommands.changePart(blocks, i) { it.copy(volume = volume.coerceIn(0f, 2f)) }; changed("Change clip audio")
    }

    private fun exactTime(ms: Long) = Format.dur(ms) + "." + String.format(java.util.Locale.US, "%03d", ms.coerceAtLeast(0) % 1000)
    private fun AlertDialog.Builder.safeShow(): AlertDialog = create().also { PrivacyDialogs.protect(it, this@TimelineActivity); it.show() }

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
        val middle: View = view.findViewWithTag("middle")
        val actions: View = view.findViewWithTag("actions")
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
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(4), c.dp(6), c.dp(4), c.dp(6))
                setBackgroundColor(c.color(R.color.surface))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = c.dp(4) }
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(ImageView(c).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(c.color(R.color.surface2))
                        tag = "image"
                    }, lp(c.dp(64), c.dp(44)).apply { marginEnd = c.dp(8) })
                    addView(LinearLayout(c).apply {
                        orientation = LinearLayout.VERTICAL
                        tag = "middle"
                        val tv = android.util.TypedValue()
                        c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                        setBackgroundResource(tv.resourceId)
                        contentDescription = "Trim this clip"
                        addView(c.text("", 14f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "label" })
                        addView(c.text("", 12f, R.color.muted).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "info" })
                    }, lp(0, WRAP, 1f))
                    addView(small("⋯", "Clip actions", "actions"))
                }, lp(MATCH, WRAP))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(small("≡", "Drag to move it", "handle").apply { setTextColor(c.color(R.color.muted)) })
                    addView(small("−", "Play it one time fewer", "less"))
                    addView(c.text("", 15f, R.color.gold, bold = true).apply { gravity = Gravity.CENTER; minWidth = c.dp(42); minHeight = c.dp(40); contentDescription = "Set exact repeat count"; tag = "times" })
                    addView(small("+", "Play it one more time", "more"))
                    addView(View(c), lp(0, 1, 1f))
                    addView(small("✕", "Take it out of the timeline", "drop").apply { setTextColor(c.color(R.color.muted)) })
                }, lp(MATCH, WRAP))
            }
            val h = BlockHolder(row)
            h.handle.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) dragger.startDrag(h); false }
            h.less.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> if (blocks[i].repeat > 1) setRepeat(i, blocks[i].repeat - 1) } }
            h.more.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> setRepeat(i, blocks[i].repeat + 1) } }
            h.drop.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> removeAt(i) } }
            h.middle.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> trim(i) } }
            h.image.contentDescription = "Play this clip"
            h.image.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> previewBlock(i) } }
            h.actions.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> blockTools(i, it) } }
            h.itemView.setOnLongClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> blockTools(i, it) }; true }
            h.times.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i ->
                askValue("Number of plays", blocks[i].repeat.toString(), "1 to ${TimelineMath.MAX_REPEAT}", "timeline:repeat-value") { value ->
                    val times = value.toIntOrNull()
                    if (times == null || times !in 1..TimelineMath.MAX_REPEAT) "Choose 1 to ${TimelineMath.MAX_REPEAT} plays."
                    else { setRepeat(i, times); null }
                }
            } }
            return h
        }

        override fun onBindViewHolder(h: BlockHolder, i: Int) {
            val b = blocks[i]
            val p = b.part
            val clip = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }
            h.label.text = "${i + 1}. " + (clip?.name?.takeIf { it.isNotBlank() } ?: p.video.name.substringBeforeLast('.'))
            h.info.text = "✂ ${Format.dur(p.start)}–${Format.dur(p.end)} · " + String.format(java.util.Locale.US, "%.1f s", p.length / 1000.0) +
                " · ${Format.speed(p.speed)} · ${if (p.volume == 0f) "muted" else "${(p.volume * 100).toInt()}% audio"}" +
                (if (p.clipCaptions.isNotEmpty()) " · ${p.clipCaptions.size} Follow clip captions" else "") +
                (if (clip?.name?.isNotBlank() == true) " · ${p.video.name}" else "")
            h.times.text = "×${b.repeat}"
            h.less.alpha = if (b.repeat > 1) 1f else 0.35f
            h.itemView.named("timeline:block$i")
            h.more.named("timeline:more$i")
            h.less.named("timeline:less$i")
            h.drop.named("timeline:drop$i")
            h.middle.named("timeline:trim$i")
            h.image.named("timeline:look$i")
            h.actions.named("timeline:actions$i")
            h.times.named("timeline:repeats$i")
            ThumbLoader.load(h.image, p.video, p.start)
        }
    }

    /* ---------- the clips to add ---------- */

    private inner class ShelfHolder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewWithTag("image")
        val label: TextView = view.findViewWithTag("label")
        val info: TextView = view.findViewWithTag("info")
        val look: TextView = view.findViewWithTag("look")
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
                addView(android.widget.FrameLayout(c).apply {
                    addView(ImageView(c).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(c.color(R.color.surface2))
                        tag = "image"
                    }, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
                    // ▶ Look at it first (a tap elsewhere on the tile adds it).
                    addView(c.text("▶", 15f, R.color.text, bold = true).apply {
                        gravity = Gravity.CENTER
                        setBackgroundColor(0x99000000.toInt())
                        setTextColor(0xFFFFFFFF.toInt())
                        tag = "look"
                    }, android.widget.FrameLayout.LayoutParams(c.dp(40), c.dp(32), Gravity.BOTTOM or Gravity.START))
                }, lp(MATCH, if (w > 0) (w - c.dp(6)) * 9 / 16 else c.dp(60)))
                addView(c.text("", 12f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "label" })
                addView(c.text("", 11f, R.color.muted).apply { maxLines = 1; tag = "info" })
            }
            return ShelfHolder(tile)
        }

        override fun onBindViewHolder(h: ShelfHolder, i: Int) {
            val c = inventory[i]
            h.label.text = app.videobrowser.player.player.ClipNames.shown(c.video, c.clip)
            h.info.text = "${Format.dur(c.clip.start)} · " + String.format(java.util.Locale.US, "%.0f s", c.clip.length / 1000.0) +
                (if (app.videobrowser.player.data.Prefs.clipStars && c.clip.rating > 0) " " + Format.stars(c.clip.rating) else "")
            h.itemView.setOnClickListener { add(c) }
            h.itemView.setOnLongClickListener { addTimes(c); true }
            h.look.setOnClickListener { previewClip(c) }
            h.look.contentDescription = "Play ${h.label.text} before adding it"
            h.look.named("timeline:look-clip$i")
            h.itemView.contentDescription = "Add ${h.label.text} to the timeline"
            h.itemView.named("timeline:clip$i")
            ThumbLoader.load(h.image, c.video, c.clip.start)
        }
    }

    companion object {
        const val EXTRA_EDIT = "timelineEdit"
        /** At most this many pictures in the strip. */
        private const val MAX_STRIP = 60

        fun intent(context: Context, private: Boolean = false, editId: String? = null): Intent =
            Intent(context, TimelineActivity::class.java).apply {
                if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true)
                if (editId != null) putExtra(EXTRA_EDIT, editId)
            }
    }
}

/** Retained only in this activity's memory across configuration changes. */
class TimelineHistoryModel : ViewModel() {
    internal val history = TimelineHistory()
    override fun onCleared() { history.clear() }
}
