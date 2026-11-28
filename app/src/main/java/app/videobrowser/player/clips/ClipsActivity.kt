package app.videobrowser.player.clips

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.AspectFrame
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.util.Format
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/** ✂ My clips: every saved clip from every video, the clip wall, and play-all. */
class ClipsActivity : AppCompatActivity() {
    /** Opened from the private area: only private clips, and the same lock. */
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    /** ⬇ Saving the clips shown as one video (a permission prompt in between doesn't lock the private clips away). */
    private val export = app.videobrowser.player.edits.ExportStarter(this) { if (isPrivate || withPrivate) guard.expectReturn() }

    private fun Intent.keepPrivate(): Intent = if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this

    /**
     * 🔒 The private clips shown here too (after the PIN or a fingerprint): marked, played in the
     * private player, no screenshots while they show, and hidden again when VB Player is left
     * (which locks the private area, as leaving it does).
     */
    private var withPrivate = false
    private lateinit var privateToggle: android.widget.Button

    /** A clip of a private video plays in the private player, wherever it's listed. */
    private fun Intent.privateFor(c: ClipRef): Intent =
        if (isPrivate || Store.isPrivate(c.video.key)) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this

    /** The wall and play-in-order: with the private clips too, in the private player. */
    private fun Intent.forWall(): Intent = when {
        isPrivate -> putExtra(PlayerActivity.EXTRA_PRIVATE, true)
        withPrivate -> putExtra(PlayerActivity.EXTRA_PRIVATE, true).putExtra(PlayerActivity.EXTRA_ALL_CLIPS, true)
        else -> this
    }

    private fun showPrivate(on: Boolean) {
        if (on == withPrivate) return
        withPrivate = on
        if (on) {
            guard.create()
            guard.start()
        } else {
            guard.stop()
            Secure.apply(this)
        }
        paintToggle()
        refresh()
    }

    private fun paintToggle() {
        if (!::privateToggle.isInitialized) return
        privateToggle.text = if (withPrivate) "🔒 Hide private clips" else "🔒 Show private clips"
        privateToggle.visibility = if (!isPrivate && Privacy.hasPin() && Prefs.showPrivateButton) View.VISIBLE else View.GONE
    }

    /** For tests: are the private clips showing here? */
    internal fun showingPrivate() = withPrivate

    private var all: List<ClipRef> = emptyList()
    private var shown: List<ClipRef> = emptyList()
    private var query = ""
    private lateinit var title: TextView
    private lateinit var empty: TextView
    private lateinit var grid: RecyclerView
    private val adapter = ClipAdapter()

    override fun onResume() {
        super.onResume()
        if (!isPrivate) app.videobrowser.player.ui.Walkthroughs.attach(this)
    }

    override fun onPause() {
        app.videobrowser.player.ui.Walkthroughs.detach(this)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else app.videobrowser.player.ui.Secure.apply(this)

        title = text("✂ My clips", 18f, R.color.text, bold = true)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(title, lp(0, WRAP, 1f))
        }
        val search = EditText(this).apply {
            hint = "Search clips by name or video"
            setSingleLine()
            textSize = 15f
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.muted))
            setBackgroundColor(color(R.color.surface))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim() ?: ""; refresh() }
            })
        }
        val stars = ChipGroup(this).apply {
            isSingleSelection = true
            isSingleLine = true
            isSelectionRequired = true
            setPadding(dp(8), 0, dp(8), 0)
            for (n in 0..5) {
                addView(Chip(this@ClipsActivity).apply {
                    text = if (n == 0) "All" else "★".repeat(n) + if (n < 5) "+" else ""
                    isCheckable = true
                    isChecked = Prefs.clipMinStars == n
                    setOnClickListener { Prefs.clipMinStars = n; refresh() }
                })
            }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
            // (In a row that scrolls sideways, with the private button there may be more than fit.)
            addView(pill("▦ Clip wall", primary = true) {
                startActivity(PlayerActivity.wallIntent(this@ClipsActivity, Prefs.clipMinStars, query, inOrder = false).forWall())
            }.named("clips:wall"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill("▶ Play these in order") {
                startActivity(PlayerActivity.wallIntent(this@ClipsActivity, Prefs.clipMinStars, query, inOrder = true).forWall())
            }, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // ⬇ The clips shown, in the order ▶ plays them, as one new video file.
            addView(pill("⬇ Save as one video") { saveShownAsVideo() }.named("clips:save"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // The private area has no tabs: its edits are reached from here.
            if (isPrivate) addView(pill("🎬 Edits") { startActivity(EditsActivity.intent(this@ClipsActivity, isPrivate)) })
            privateToggle = pill("🔒 Show private clips") {
                if (withPrivate) showPrivate(false)
                else app.videobrowser.player.ui.Unlock.open(this@ClipsActivity) { showPrivate(true) }
            }.named("clips:private")
            addView(privateToggle, lp(WRAP, WRAP))
        }
        empty = text("", 15f, R.color.muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(40), dp(24), dp(24))
            visibility = View.GONE
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@ClipsActivity, columns())
            adapter = this@ClipsActivity.adapter
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(24))
        }
        val body = android.widget.FrameLayout(this).apply {
            addView(grid, flp(MATCH, MATCH))
            addView(empty, flp(MATCH, WRAP))
        }
        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(search, lp(MATCH, WRAP).apply { setMargins(dp(10), dp(4), dp(10), dp(6)) })
            addView(HorizontalScrollView(this@ClipsActivity).apply { isHorizontalScrollBarEnabled = false; addView(stars) }, lp(MATCH, WRAP))
            addView(HorizontalScrollView(this@ClipsActivity).apply { isHorizontalScrollBarEnabled = false; addView(actions) }, lp(MATCH, WRAP))
            addView(body, lp(MATCH, 0, 1f))
            addView(app.videobrowser.player.ui.NavBar(this@ClipsActivity, app.videobrowser.player.ui.NavBar.Tab.CLIPS, private = isPrivate), lp(MATCH, WRAP))
        }
        setContentView(rootView)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
        // Back after leaving VB Player (which locked the private area): the private clips are hidden again.
        if (withPrivate) {
            if (Privacy.unlocked) guard.start() else { withPrivate = false; Secure.apply(this) }
        }
        paintToggle()
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_WITH_PRIVATE, withPrivate)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // Turned sideways (the area stays unlocked through that): still showing them.
        if (savedInstanceState.getBoolean(STATE_WITH_PRIVATE) && Privacy.unlocked && !isPrivate) {
            withPrivate = true
            guard.create()
            guard.start()
            paintToggle()
            refresh()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
    }

    private fun columns(): Int {
        val c = resources.configuration
        return if (c.screenWidthDp > c.screenHeightDp) 3 else 2
    }

    /** ⬇ The clips shown (stars and search applied), in play-in-order order, as one video file. */
    private fun saveShownAsVideo() {
        val inOrder = shown.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start }))
        val parts = app.videobrowser.player.player.EditPlan.fromClips(inOrder.map { it.video to it.clip })
        if (parts.isEmpty()) {
            android.widget.Toast.makeText(this, "No clips to save here", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val taken = (Store.edits(false) + Store.edits(true)).map { it.name }
        val base = query.ifBlank { if (Prefs.clipMinStars > 0) "${"★".repeat(Prefs.clipMinStars)} clips" else "My clips" }
        val name = app.videobrowser.player.player.EditPlan.uniqueName(base, taken, "video")
        export.ask(app.videobrowser.player.data.Edit(Store.newEditId(), name, parts), unsaved = true)
    }

    private fun refresh() {
        all = if (withPrivate && Privacy.unlocked) (Store.allClips(private = false) + Store.allClips(private = true)).sortedByDescending { it.clip.created }
            else Store.allClips(private = isPrivate)
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        shown = all.filter { c -> c.clip.rating >= Prefs.clipMinStars && words.all { it in c.video.name.lowercase() || it in c.clip.name.lowercase() } }
        title.text = (if (isPrivate) "🔒 Private clips" else "✂ My clips") + " (${shown.size})"
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (all.isEmpty()) "No clips yet.\n\nIn the player, tap ✂, set A and B, then ★ Save clip." else "No clips match."
        adapter.notifyDataSetChanged()
    }

    private fun play(c: ClipRef, times: Int) = startActivity(PlayerActivity.clipIntent(this, c, times).privateFor(c))

    private fun menuFor(c: ClipRef, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 1, "▶ Play once")
            menu.add(0, 2, 2, "🔁 Repeat")
            menu.add(0, 3, 3, "▶ Play the whole video")
            menu.add(0, 6, 3, "🔁 Loop all clips of this video")
            menu.add(0, 7, 3, "🎬 Add to an edit…")
            menu.add(0, 9, 0, "✏ Rename…")
            menu.add(0, 8, 4, "✏ Edit start and end times…")
            menu.add(0, 4, 4, "★ Stars…")
            menu.add(0, 5, 5, "🗑 Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> play(c, maxOf(1, c.clip.repeat))
                    2 -> play(c, -1)
                    3 -> startActivity(PlayerActivity.intent(this@ClipsActivity, listOf(c.video)).putExtra(PlayerActivity.EXTRA_WHOLE, true).privateFor(c))
                    6 -> startActivity(PlayerActivity.loopIntent(this@ClipsActivity, listOf(c.video)).privateFor(c))
                    7 -> addToEdit(c)
                    9 -> Rename.ask(this@ClipsActivity, "✏ Name this clip", c.clip.name, "${Format.precise(c.clip.start)}–${Format.precise(c.clip.end)}", allowEmpty = true) { name ->
                        Store.updateClip(c.video.key, c.clip.copy(name = name))
                        refresh()
                    }
                    8 -> ClipTimes.ask(this@ClipsActivity, "✏ Clip times", c.clip.start, c.clip.end, c.video.durationMs) { s, e ->
                        Store.updateClip(c.video.key, c.clip.copy(start = s, end = e))
                        refresh()
                    }
                    4 -> {
                        val labels = arrayOf("No stars", "★", "★★", "★★★", "★★★★", "★★★★★")
                        AlertDialog.Builder(this@ClipsActivity)
                            .setTitle("Stars for this clip")
                            .setSingleChoiceItems(labels, c.clip.rating) { d, which ->
                                Store.updateClip(c.video.key, c.clip.copy(rating = which)); d.dismiss(); refresh()
                            }
                            .show()
                    }
                    5 -> AlertDialog.Builder(this@ClipsActivity)
                        .setMessage("Delete this clip from ${c.video.name}?")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteClip(c.video.key, c.clip.id); refresh() }
                        .setNegativeButton("Keep", null)
                        .show()
                }
                true
            }
            show()
        }
    }

    /** 🎬 Adds the clip at the end of an edit (with its framing), or starts a new edit with it. */
    private fun addToEdit(c: ClipRef) {
        // A private clip goes into the private edits (an ordinary edit given it would become private).
        val edits = Store.edits(private = isPrivate || Store.isPrivate(c.video.key))
        val labels = arrayOf("➕ New edit") + edits.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Add this clip to an edit")
            .setItems(labels) { _, which ->
                val part = EditPart(c.video, c.clip.start, c.clip.end, zoom = c.clip.zoom)
                val e = if (which == 0) {
                    val taken = (Store.edits(false) + Store.edits(true)).map { it.name }
                    Edit(Store.newEditId(), EditPlan.defaultName(c.video, taken), listOf(part))
                } else {
                    edits[which - 1].let { it.copy(parts = it.parts + part) }
                }
                val saved = Store.saveEdit(e)
                android.widget.Toast.makeText(
                    this,
                    if (saved.parts.size == 1) "New edit “${saved.name}” in 🎬 Edits" else "Added to “${saved.name}” as part ${saved.parts.size}",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            .show()
    }

    override fun onStop() {
        super.onStop()
        if (isPrivate || withPrivate) guard.stop()
        Store.flush()
    }

    private inner class ClipAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ClipTile(parent.context))
        override fun onBindViewHolder(h: Holder, position: Int) {
            val c = shown[position]
            // ✏ A named clip shows its name, and which video it's from.
            h.tile.title.text = (if (!isPrivate && Store.isPrivate(c.video.key)) "🔒 " else "") + c.clip.name.ifBlank { c.video.name }
            h.tile.info.text = listOf(
                if (c.clip.name.isNotBlank()) c.video.name else "",
                "${Format.dur(c.clip.start)}–${Format.dur(c.clip.end)}",
                String.format(java.util.Locale.US, "%.1f s", c.clip.length / 1000.0),
                Format.stars(c.clip.rating),
                if (c.clip.repeat > 1) "${c.clip.repeat}×" else "",
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            h.tile.zoom.visibility = if (c.clip.zoom != null) View.VISIBLE else View.GONE
            c.clip.zoom?.let { h.tile.zoom.text = String.format(java.util.Locale.US, "🔍 %.1f×", it.s) }
            ThumbLoader.load(h.tile.image, c.video, c.clip.start)
            h.tile.setOnClickListener { play(c, -1) }
            h.tile.setOnLongClickListener { menuFor(c, h.tile); true }
            h.tile.more.setOnClickListener { menuFor(c, it) }
        }
    }

    private class Holder(val tile: ClipTile) : RecyclerView.ViewHolder(tile)

    @SuppressLint("ViewConstructor")
    private class ClipTile(context: Context) : LinearLayout(context) {
        val image = ImageView(context)
        val title: TextView
        val info: TextView
        val zoom: TextView
        val more: ImageView

        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId)
            val frame = AspectFrame(context, 16f / 9f)
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.setBackgroundColor(context.color(R.color.surface))
            frame.addView(image, flp(MATCH, MATCH))
            zoom = context.text("", 12f, R.color.text, bold = true).apply {
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(5), dp(1), dp(5), dp(1))
            }
            frame.addView(zoom, flp(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
            frame.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_repeat)
                setBackgroundResource(R.drawable.bubble_bg)
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }, flp(WRAP, WRAP, Gravity.CENTER))
            addView(frame, lp(MATCH, WRAP))
            title = context.text("", 13f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            info = context.text("", 11f, R.color.muted).apply { maxLines = 1 }
            more = context.iconButton(R.drawable.ic_more, "More") {}
            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(2), dp(4), 0, 0)
                addView(title, lp(MATCH, WRAP))
                addView(info, lp(MATCH, WRAP))
            }
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(textCol, lp(0, WRAP, 1f))
                addView(more)
            }, lp(MATCH, WRAP))
        }
    }

    private companion object {
        const val STATE_WITH_PRIVATE = "withPrivate"
    }
}
