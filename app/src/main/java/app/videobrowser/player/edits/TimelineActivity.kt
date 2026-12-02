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
            if (readable) { Store.saveEdit(e.copy(layers = e.layers.copy(music = uri.toString()))); paint() }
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
    private var blocks: List<Block> = emptyList()
    private var query = ""
    private var inventory: List<ClipRef> = emptyList()

    private lateinit var title: TextView
    private lateinit var summary: TextView
    private lateinit var empty: TextView
    private lateinit var loopButton: TextView
    private lateinit var fadeButton: TextView
    private lateinit var strip: LinearLayout
    private lateinit var list: RecyclerView
    private lateinit var shelf: RecyclerView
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
            val buttons = listOf(fadeButton, loopButton,
                pill("▶ Play", primary = true) { play() }.named("timeline:play"),
                pill("⬇ Save") { saveAsVideo() }.apply { contentDescription = "Save the timeline as a video file" }.named("timeline:save"))
            val columns = if (resources.configuration.screenWidthDp >= 600 && resources.configuration.fontScale <= 1.25f) 4 else 2
            buttons.chunked(columns).forEachIndexed { rowIndex, rowButtons ->
                addView(LinearLayout(this@TimelineActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    rowButtons.forEachIndexed { i, button ->
                        button.maxLines = 1
                        button.ellipsize = android.text.TextUtils.TruncateAt.END
                        addView(button, lp(0, WRAP, 1f).apply { if (i < rowButtons.lastIndex) marginEnd = dp(6) })
                    }
                }, lp(MATCH, WRAP).apply { if (rowIndex > 0) topMargin = dp(6) })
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
            addView(strip, lp(MATCH, dp(40)))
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
        outState.putString("musicFor", musicFor)
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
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
        // 🎭 A decoy session: no private timeline, however it was remembered.
        val e = (if (isPrivate && Privacy.decoy) null else Store.edit(id)?.takeIf { Store.isPrivateEdit(it) == isPrivate }) ?: timelines().firstOrNull()
        if (e != null) load(e) else startNew()
    }

    private fun load(e: Edit) {
        editId = e.id
        name = e.name
        loop = e.loop
        fadeMs = e.fadeMs
        blend = e.blend
        blocks = TimelineMath.blocks(e.parts)
        remembered = e.id
        paint()
    }

    private fun startNew() {
        editId = Store.newEditId()
        name = TimelineMath.newName(Store.edits(private = false).map { it.name } + Store.edits(private = true).map { it.name })
        loop = true
        fadeMs = 0
        blend = false
        blocks = emptyList()
        remembered = editId
        paint()
    }

    /** Saved at once, as an edit (one with nothing in it isn't kept). */
    private fun changed() {
        blocks = TimelineMath.tidy(blocks)
        val now = Store.edit(editId)
        val e = (now ?: Edit(editId, name, emptyList())).copy(name = name, parts = TimelineMath.parts(blocks), loop = loop, fadeMs = fadeMs, blend = blend && fadeMs > 0)
        Store.saveEdit(e)
        paint()
    }

    private fun paint() {
        title.text = "🧩 $name"
        val plays = blocks.sumOf { it.repeat }
        val lengths = TimelineMath.parts(blocks).map(EditPlan::playMs)
        val duration = EditPlan.blendTotal(lengths, if (blend) fadeMs else 0)
        summary.text = if (blocks.isEmpty()) "Nothing in it yet"
        else "${blocks.size} clip${if (blocks.size == 1) "" else "s"} · $plays play${if (plays == 1) "" else "s"} · ${Format.dur(duration)}"
        loopButton.text = if (loop) "🔁 Loop: on" else "🔁 Loop: off"
        fadeButton.text = when {
            fadeMs <= 0 -> "🌗 Fade: off"
            blend -> if (fadeMs < 700) "🔀 Blend: quick" else "🔀 Blend: gentle"
            fadeMs < 700 -> "🌗 Fade: quick"
            else -> "🌗 Fade: gentle"
        }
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
        val lengths = parts.map(EditPlan::playMs)
        val starts = EditPlan.blendStarts(lengths, if (blend) fadeMs else 0)
        val duration = starts.last() + lengths.last()
        // A very long timeline: its plays shown a few at a time (each still where it plays).
        val every = (parts.size + MAX_STRIP - 1) / MAX_STRIP
        parts.forEachIndexed { i, p ->
            if (i % every != 0) return@forEachIndexed
            val start = starts[i]
            val shownLen = (starts.getOrNull(i + every) ?: duration) - start
            strip.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(color(R.color.surface2))
                contentDescription = "Play the timeline from ${Format.dur(start)}"
                setOnClickListener { play(start) }
                named("timeline:strip$i")
                ThumbLoader.load(this, p.video, p.start)
            }, lp(0, MATCH, shownLen.coerceAtLeast(1).toFloat()).apply { marginEnd = if (fadeMs > 0) dp(3) else dp(1) })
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
            .show()
    }

    internal fun setFade(ms: Long, blend: Boolean = false) {
        fadeMs = ms.coerceIn(0, EditPlan.MAX_FADE_MS)
        this.blend = blend && fadeMs > 0
        if (blocks.isNotEmpty()) changed() else paint()
    }

    /**
     * ✂ Trims a clip here, on a strip of its pictures: drag A and B. It changes every play of it in
     * this timeline; ticked, the saved clip too.
     */
    private fun trim(i: Int) {
        val b = blocks.getOrNull(i) ?: return
        val p = b.part
        val clip = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }
        val whole = maxOf(p.video.durationMs, p.end)
        val label = text("", 14f, R.color.text, bold = true).apply { named("trim:times") }
        fun paintLabel(a: Long, z: Long) {
            label.text = "${Format.precise(a)}–${Format.precise(z)} · " + String.format(java.util.Locale.US, "%.1f s", (z - a) / 1000.0)
        }
        lateinit var bar: app.videobrowser.player.clips.TrimBar
        bar = app.videobrowser.player.clips.TrimBar(this, object : app.videobrowser.player.clips.TrimBar.Listener {
            override fun onMark(which: Char, ms: Long, done: Boolean) = paintLabel(bar.a, bar.b)
            override fun onScrub(ms: Long, done: Boolean) = Unit
        }, stripDp = 56).apply { named("trim:bar") }
        bar.setVideo(p.video.uri, whole)
        val pad = maxOf((p.end - p.start) / 2, 2_000L)
        bar.zoomTo((p.start - pad).coerceAtLeast(0)..(p.end + pad).coerceAtMost(whole))
        bar.setMarks(p.start, p.end, emptyList())
        paintLabel(p.start, p.end)
        val alsoClip = android.widget.CheckBox(this).apply {
            text = "Change the saved clip too"
            setTextColor(color(R.color.text))
            named("trim:clip")
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(label, lp(MATCH, WRAP))
            addView(bar, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(text(
                (if (b.repeat > 1) "Every one of its ${b.repeat} plays here changes. " else "") + "Drag A and B; the pictures are the video's around the clip.",
                12f, R.color.muted,
            ), lp(MATCH, WRAP).apply { topMargin = dp(6) })
            if (clip != null) addView(alsoClip, lp(MATCH, WRAP))
        }
        AlertDialog.Builder(this)
            .setTitle("✂ Trim this clip")
            .setView(body)
            .setPositiveButton("Keep") { _, _ -> trimTo(i, bar.a, bar.b, alsoClip.isChecked && clip != null) }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { bar.release() }
            .show()
    }

    /** ✂ Block [i] now [a]–[z] (and, [clipToo], the saved clip it was). */
    internal fun trimTo(i: Int, a: Long, z: Long, clipToo: Boolean = false) {
        val p = blocks.getOrNull(i)?.part ?: return
        val clip = if (clipToo) Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end } else null
        // The clip as trimmed, before it may join the block next to it (which moves the blocks after it up).
        val now = TimelineMath.trimmed(p, a, z, p.video.durationMs)
        blocks = TimelineMath.trim(blocks, i, a, z, p.video.durationMs)
        if (clip != null) Store.updateClip(p.video.key, clip.copy(start = now.start, end = now.end))
        changed()
        paintShelf()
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

    private fun play(atMs: Long = 0) {
        if (blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        startActivity(PlayerActivity.editIntent(this, editId, atMs).apply { if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
    }

    private fun saveAsVideo() {
        val e = Store.edit(editId)
        if (e == null || blocks.isEmpty()) { Toast.makeText(this, "Add some clips first", Toast.LENGTH_SHORT).show(); return }
        export.ask(e)
    }

    private fun musicOptions() {
        val e = Store.edit(editId)?.takeIf(::mayEdit) ?: return
        val options = if (e.layers.music.isEmpty()) listOf("Choose audio file…")
            else listOf("Replace audio file…", "Music volume…", "Remove music")
        AlertDialog.Builder(this).setTitle("Background music").setItems(options.toTypedArray()) { _, i ->
            fun update(volume: Float = e.layers.musicVolume, uri: String = e.layers.music) {
                val current = Store.edit(e.id)?.takeIf(::mayEdit) ?: return
                Store.saveEdit(current.copy(layers = current.layers.copy(music = uri, musicVolume = volume)))
                paint()
            }
            when (i) {
                0 -> { musicFor = e.id; if (isPrivate) guard.expectReturn(); pickMusic.launch(arrayOf("audio/*")) }
                1 -> {
                    val levels = listOf(10, 20, 30, 50, 75, 100)
                    AlertDialog.Builder(this).setTitle("Music volume").setSingleChoiceItems(levels.map { "$it%" }.toTypedArray(),
                        levels.indexOf((100 * e.layers.musicVolume).toInt())) { d, n -> update(volume = levels[n] / 100f); d.dismiss() }.show()
                }
                2 -> update(uri = "")
            }
        }.show()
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
            if (Store.edit(editId)?.let(::mayEdit) == true) {
                menu.add(0, 3, 0, "Title and timed captions…")
                menu.add(0, 4, 0, "Background music…")
            }
            others.take(30).forEachIndexed { i, e -> menu.add(0, 100 + i, 1, "🧩 ${e.name}") }
            if (Store.edit(editId) != null) menu.add(0, 2, 2, "🗑 Delete this timeline")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startNew()
                    3 -> Store.edit(editId)?.takeIf(::mayEdit)?.let { e -> TimelineCaptionEditor.show(this@TimelineActivity, e) { layers ->
                        Store.edit(e.id)?.takeIf(::mayEdit)?.let { Store.saveEdit(it.copy(layers = it.layers.copy(title = layers.title, captions = layers.captions))); paint() }
                    } }
                    4 -> musicOptions()
                    2 -> AlertDialog.Builder(this@TimelineActivity)
                        .setMessage("Delete “$name”? The clips themselves stay.")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteEdit(editId); open("") }
                        .setNegativeButton("Keep", null)
                        .show()
                    else -> others.getOrNull(it.itemId - 100)?.let { e -> load(e) }
                }
                true
            }
            app.videobrowser.player.ui.showActionSheet(this@TimelineActivity, "Timeline", menu)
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
        val middle: View = view.findViewWithTag("middle")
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
                    tag = "middle"
                    val tv = android.util.TypedValue()
                    c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    setBackgroundResource(tv.resourceId)
                    contentDescription = "Trim this clip"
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
            h.middle.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> trim(i) } }
            h.image.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { i -> trim(i) } }
            return h
        }

        override fun onBindViewHolder(h: BlockHolder, i: Int) {
            val b = blocks[i]
            val p = b.part
            val clip = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }
            h.label.text = "${i + 1}. " + (clip?.name?.takeIf { it.isNotBlank() } ?: p.video.name.substringBeforeLast('.'))
            h.info.text = "✂ ${Format.dur(p.start)}–${Format.dur(p.end)} · " + String.format(java.util.Locale.US, "%.1f s", p.length / 1000.0) +
                (if (clip?.name?.isNotBlank() == true) " · ${p.video.name}" else "")
            h.times.text = "×${b.repeat}"
            h.less.alpha = if (b.repeat > 1) 1f else 0.35f
            h.itemView.named("timeline:block$i")
            h.more.named("timeline:more$i")
            h.less.named("timeline:less$i")
            h.drop.named("timeline:drop$i")
            h.middle.named("timeline:trim$i")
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
            h.label.text = app.videobrowser.player.player.ClipNames.shown(c.video, c.clip)
            h.info.text = "${Format.dur(c.clip.start)} · " + String.format(java.util.Locale.US, "%.0f s", c.clip.length / 1000.0) +
                (if (app.videobrowser.player.data.Prefs.clipStars && c.clip.rating > 0) " " + Format.stars(c.clip.rating) else "")
            h.itemView.setOnClickListener { add(c) }
            h.itemView.setOnLongClickListener { addTimes(c); true }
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
