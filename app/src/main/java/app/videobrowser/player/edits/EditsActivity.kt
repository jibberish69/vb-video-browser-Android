package app.videobrowser.player.edits

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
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
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.AspectFrame
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.named
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.text

/** 🎬 My edits: every saved edit. Tap one to play it; ⋯ to rename, copy, loop or delete it. */
class EditsActivity : app.videobrowser.player.ui.VBActivity() {
    /** Opened from the private area: only edits with private videos, and the same lock. */
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val sourceUri by lazy { intent.getStringExtra(EXTRA_SOURCE_URI) }

    private fun Intent.keepPrivate(): Intent = if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this

    private val export = ExportStarter(this) { if (isPrivate) guard.expectReturn() }
    /** The finished export already reported on this screen. */
    private var reported: Exports.Done? = null
    private val exportsChanged: () -> Unit = { onExportsChanged() }

    private var shown: List<Edit> = emptyList()
    private lateinit var title: TextView
    private lateinit var empty: TextView
    private lateinit var grid: RecyclerView
    private val adapter = EditAdapter()
    private val updateShown = Runnable {
        val current = visibleEdits()
        if (current != shown) refresh(current)
    }
    private val editsChanged: () -> Unit = {
        grid.removeCallbacks(updateShown)
        grid.post(updateShown)
    }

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

        title = text("🎬 My edits", 18f, R.color.text, bold = true)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(title, lp(0, WRAP, 1f))
            addView(iconButton(R.drawable.ic_help, "How edits work") { app.videobrowser.player.ui.Help.show(this@EditsActivity, "edits", tutorials = !isPrivate) })
        }
        empty = text("", 15f, R.color.muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(40), dp(24), dp(24))
            visibility = View.GONE
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@EditsActivity, columns())
            adapter = this@EditsActivity.adapter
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
            addView(body, lp(MATCH, 0, 1f))
            if (sourceUri == null) addView(app.videobrowser.player.ui.NavBar(this@EditsActivity, app.videobrowser.player.ui.NavBar.Tab.EDITS, private = isPrivate), lp(MATCH, WRAP))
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
        // A result from while this screen was away isn't news on coming back.
        reported = Exports.last
        Exports.addListener(exportsChanged)
        if (isPrivate && !guard.start()) return
        Store.addListener(editsChanged)
        refresh()
    }

    override fun onStop() {
        super.onStop()
        Exports.removeListener(exportsChanged)
        Store.removeListener(editsChanged)
        grid.removeCallbacks(updateShown)
        if (isPrivate) guard.stop()
        Store.flush()
    }

    /** An export moved on: show its progress on its edit, and say how a finished one went. */
    private fun onExportsChanged() {
        adapter.notifyDataSetChanged()
        val done = Exports.last ?: return
        if (done == reported) return
        reported = done
        if (done.private != isPrivate || done.error == Exports.CANCELLED) return
        // 🎭 A decoy session shows the private area empty: what a private export made isn't told there.
        if (done.private && Privacy.decoy) return
        val msg = when {
            done.error != null -> "“${done.name}” couldn't be saved: ${done.error}"
            done.private -> "Saved: ${done.video?.name}. It's in the private area, under Made in VB Player."
            else -> "Saved: ${done.video?.name}, in Movies/${VideoFiles.FOLDER}"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
    }

    private fun columns(): Int {
        val c = resources.configuration
        return if (c.screenWidthDp > c.screenHeightDp) 3 else 2
    }

    private fun visibleEdits(): List<Edit> =
        if (isPrivate && !Privacy.unlocked) emptyList() else Store.edits(private = isPrivate, sourceUri = sourceUri)

    private fun refresh(current: List<Edit> = visibleEdits()) {
        shown = current
        title.text = when {
            sourceUri != null -> "Edits using this video"
            isPrivate -> "🔒 Private edits"
            else -> "🎬 My edits"
        } + " (${shown.size})"
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (sourceUri != null) "No saved edits use this video." else "No edits yet.\n\nAn edit plays parts of your videos as one video, without the boring bits. " +
            "In the player: ⋯ → 🎬 Cut out boring parts. Or loop a video's clips and ⋯ → 🎬 Save this loop as an edit."
        adapter.notifyDataSetChanged()
    }

    private fun play(e: Edit) = startActivity(PlayerActivity.editIntent(this, e.id).keepPrivate())

    private fun menuFor(e: Edit, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 1, "▶ Play")
            if (Exports.job(e.id) != null) menu.add(0, 7, 1, "⏹ Stop saving it as a video")
            else menu.add(0, 6, 1, "⬇ Save as a video file…")
            menu.add(0, 8, 0, "🧩 Change it in the Timeline (order, repeats)")
            menu.add(0, 2, 2, if (e.loop) "✓ 🔁 Starts again after the last part" else "🔁 Start again after the last part")
            menu.add(0, 3, 3, "✏ Rename")
            menu.add(0, 4, 4, "⧉ Make a copy")
            menu.add(0, 5, 5, "🗑 Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> play(e)
                    6 -> export.ask(e)
                    7 -> { Exports.cancel(this@EditsActivity, e.id); refresh() }
                    8 -> startActivity(TimelineActivity.intent(this@EditsActivity, isPrivate, e.id))
                    2 -> { Store.saveEdit(e.copy(loop = !e.loop)); refresh() }
                    3 -> rename(e)
                    4 -> {
                        val names = (Store.edits(false) + Store.edits(true)).map { x -> x.name.lowercase() }.toSet()
                        var n = 2
                        while ("${e.name} ($n)".lowercase() in names) n++
                        val now = System.currentTimeMillis()
                        Store.saveEdit(e.copy(id = Store.newEditId(), name = "${e.name} ($n)", created = now, updated = now))
                        refresh()
                    }
                    5 -> AlertDialog.Builder(this@EditsActivity)
                        .setMessage("Delete the edit “${e.name}”? The videos themselves stay as they are.")
                        .setPositiveButton("Delete") { _, _ -> Store.deleteEdit(e.id); refresh() }
                        .setNegativeButton("Keep", null)
                        .show()
                }
                true
            }
            show()
        }
    }

    private fun rename(e: Edit) {
        val input = EditText(this).apply {
            setText(e.name)
            setSingleLine()
            selectAll()
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle("Name of the edit")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) { Store.saveEdit(e.copy(name = name)); refresh() }
                else Toast.makeText(this, "The name can't be empty", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private inner class EditAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(EditTile(parent.context))
        override fun onBindViewHolder(h: Holder, position: Int) {
            val e = shown[position]
            val first = e.parts.first()
            h.tile.title.text = e.name
            val videos = e.parts.map { it.video.key }.distinct().size
            h.tile.info.text = listOf(
                if (e.parts.size == 1) "1 part" else "${e.parts.size} parts",
                Format.dur(EditPlan.totalMs(e.parts)),
                if (videos > 1) "$videos videos" else "",
                if (e.loop) "🔁" else "",
                Exports.job(e.id)?.let { j ->
                    when {
                        Exports.isWaiting(e.id) -> "⬇ waiting"
                        j.progress >= 0 -> "⬇ ${j.progress} %"
                        else -> "⬇ saving…"
                    }
                } ?: "",
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            ThumbLoader.load(h.tile.image, first.video, first.start)
            h.tile.setOnClickListener { play(e) }
            h.tile.setOnLongClickListener { menuFor(e, h.tile); true }
            h.tile.more.setOnClickListener { menuFor(e, it) }
        }
    }

    private class Holder(val tile: EditTile) : RecyclerView.ViewHolder(tile)

    @SuppressLint("ViewConstructor")
    private class EditTile(context: Context) : LinearLayout(context) {
        val image = ImageView(context)
        val title: TextView
        val info: TextView
        val more: ImageView

        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId)
            pressScale()
            val frame = AspectFrame(context, 16f / 9f)
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.setBackgroundColor(context.color(R.color.surface))
            frame.addView(image, flp(MATCH, MATCH))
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

    companion object {
        private const val EXTRA_SOURCE_URI = "editSourceUri"

        fun intent(context: Context, private: Boolean = false, sourceUri: String? = null): Intent =
            Intent(context, EditsActivity::class.java).apply {
                if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true)
                if (sourceUri != null) putExtra(EXTRA_SOURCE_URI, sourceUri)
            }
    }
}
