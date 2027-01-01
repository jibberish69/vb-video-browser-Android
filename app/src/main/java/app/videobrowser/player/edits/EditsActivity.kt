package app.videobrowser.player.edits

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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.AspectFrame
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.util.*

/** Saved edits can be searched, compared, selected and managed without changing source videos. */
class EditsActivity : app.videobrowser.player.ui.VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val sourceUri by lazy { intent.getStringExtra(EXTRA_SOURCE_URI) }
    private fun Intent.keepPrivate(): Intent = if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this
    private val export = ExportStarter(this) { if (isPrivate) guard.expectReturn() }
    private var reported: Exports.Done? = null
    private val exportsChanged: () -> Unit = { onExportsChanged() }

    private var shown: List<Edit> = emptyList()
    private var query = ""
    private var sort = EditLibrary.Sort.RECENT
    private var filter = EditLibrary.Filter.ALL
    private var compact = false
    private var selecting = false
    private val selected = linkedSetOf<String>()
    private var restoredScroll: android.os.Parcelable? = null
    private lateinit var title: TextView
    private lateinit var empty: TextView
    private lateinit var summary: TextView
    private lateinit var search: EditText
    private lateinit var selectButton: TextView
    private lateinit var sortButton: TextView
    private lateinit var filterButton: TextView
    private lateinit var layoutButton: TextView
    private lateinit var selectionTools: View
    private lateinit var grid: RecyclerView
    private val adapter = EditAdapter()
    private val updateShown = Runnable { refresh() }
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
        // Private query/selection state is usable only in a real unlocked session.
        val state = savedInstanceState?.takeIf { !isPrivate || Privacy.unlocked && !Privacy.decoy }
        query = state?.getString("editsQuery").orEmpty()
        sort = EditLibrary.Sort.entries.firstOrNull { it.name == state?.getString("editsSort") } ?: EditLibrary.Sort.RECENT
        filter = EditLibrary.Filter.entries.firstOrNull { it.name == state?.getString("editsFilter") } ?: EditLibrary.Filter.ALL
        compact = state?.getBoolean("editsCompact") ?: false
        selecting = state?.getBoolean("editsSelecting") ?: false
        selected.addAll(state?.getStringArrayList("editsSelected").orEmpty())
        @Suppress("DEPRECATION")
        restoredScroll = state?.getParcelable("editsScroll")

        title = text("🎬 My edits", 18f, R.color.text, bold = true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        selectButton = barButton("Select", "Select saved edits") { toggleSelecting() }.named("edits:select")
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { if (selecting) toggleSelecting() else finish() })
            addView(title, lp(0, WRAP, 1f))
            addView(selectButton)
            addView(iconButton(R.drawable.ic_help, "How edits work") { app.videobrowser.player.ui.Help.show(this@EditsActivity, "edits", tutorials = !isPrivate) })
        }
        search = EditText(this).apply {
            hint = "Find edit, source video or caption"
            setSingleLine(); textSize = 14f
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            // The guarded bundle below owns restoration, not automatic view-state restoration.
            isSaveEnabled = false
            setText(query)
            named("edits:search")
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) { query = s?.toString().orEmpty(); if (::grid.isInitialized) refresh() }
            })
        }
        val searchRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(6), 0)
            addView(search, lp(0, WRAP, 1f))
            addView(barButton("×", "Clear search and filters") { search.setText(""); filter = EditLibrary.Filter.ALL; refresh() }.named("edits:clear"))
        }
        sortButton = pill("Sort") { chooseSort() }.named("edits:sort")
        filterButton = pill("Filter") { chooseFilter() }.named("edits:filter")
        layoutButton = pill("List") {
            compact = !compact
            (grid.layoutManager as GridLayoutManager).spanCount = columns()
            adapter.notifyDataSetChanged()
            paintControls()
        }.named("edits:layout")
        val browseTools = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), dp(4))
            listOf(sortButton, filterButton, layoutButton).forEachIndexed { i, b ->
                b.maxLines = 1; b.ellipsize = android.text.TextUtils.TruncateAt.END
                addView(b, lp(0, WRAP, if (i == 2) .7f else 1f).apply { if (i < 2) marginEnd = dp(6) })
            }
        }
        summary = text("", 12f, R.color.muted).apply {
            setPadding(dp(16), dp(2), dp(16), dp(6)); named("edits:summary")
        }
        selectionTools = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(this@EditsActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), dp(4))
                addView(pill("Select shown") { selected.addAll(shown.map { it.id }); refresh() }.named("edits:selectShown"))
                addView(pill("Clear") { selected.clear(); refresh() }.named("edits:clearSelected"))
                addView(pill("Actions…", primary = true) { batchMenu() }.named("edits:actions"))
            })
        }
        empty = text("", 15f, R.color.muted).apply {
            gravity = Gravity.CENTER; setPadding(dp(24), dp(40), dp(24), dp(24)); visibility = View.GONE
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@EditsActivity, columns())
            adapter = this@EditsActivity.adapter
            clipToPadding = false; setPadding(dp(6), dp(4), dp(6), dp(24))
            named("edits:list")
        }
        val body = android.widget.FrameLayout(this).apply {
            addView(grid, flp(MATCH, MATCH)); addView(empty, flp(MATCH, WRAP))
        }
        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP)); addView(searchRow, lp(MATCH, WRAP))
            addView(browseTools, lp(MATCH, WRAP)); addView(summary, lp(MATCH, WRAP))
            addView(selectionTools, lp(MATCH, WRAP)); addView(body, lp(MATCH, 0, 1f))
            if (sourceUri == null) addView(app.videobrowser.player.ui.NavBar(this@EditsActivity, app.videobrowser.player.ui.NavBar.Tab.EDITS, private = isPrivate), lp(MATCH, WRAP))
        }
        setContentView(rootView)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isPrivate && (!Privacy.unlocked || Privacy.decoy)) return
        outState.putString("editsQuery", query)
        outState.putString("editsSort", sort.name)
        outState.putString("editsFilter", filter.name)
        outState.putBoolean("editsCompact", compact)
        outState.putBoolean("editsSelecting", selecting)
        outState.putStringArrayList("editsSelected", ArrayList(selected))
        outState.putParcelable("editsScroll", grid.layoutManager?.onSaveInstanceState())
    }

    override fun onStart() {
        super.onStart()
        reported = Exports.last
        Exports.addListener(exportsChanged)
        if (isPrivate && !guard.start()) return
        Store.addListener(editsChanged)
        refresh()
        restoredScroll?.let { grid.layoutManager?.onRestoreInstanceState(it) }
        restoredScroll = null
    }

    override fun onStop() {
        super.onStop()
        Exports.removeListener(exportsChanged); Store.removeListener(editsChanged)
        grid.removeCallbacks(updateShown)
        if (isPrivate) guard.stop()
        Store.flush()
    }

    private fun onExportsChanged() {
        adapter.notifyDataSetChanged()
        val done = Exports.last ?: return
        if (done == reported) return
        reported = done
        if (done.private != isPrivate || done.error == Exports.CANCELLED) return
        if (done.private && (!Privacy.unlocked || Privacy.decoy)) return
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
        if (compact) return 1
        val c = resources.configuration
        return if (c.screenWidthDp > c.screenHeightDp) 3 else 2
    }

    private fun visibleEdits(): List<Edit> =
        if (isPrivate && (!Privacy.unlocked || Privacy.decoy)) emptyList() else Store.edits(private = isPrivate, sourceUri = sourceUri)

    private fun resolve(ids: Collection<String>): List<Edit> = EditLibrary.accessible(ids, isPrivate, sourceUri)
    private fun fresh(id: String) = resolve(listOf(id)).firstOrNull()

    private fun refresh(current: List<Edit> = visibleEdits()) {
        shown = EditLibrary.show(current, query, sort, filter)
        // Hidden or moved-private selections cannot linger and be changed by a later bulk action.
        selected.retainAll(shown.map { it.id }.toSet())
        title.text = when {
            sourceUri != null -> "Edits using this video"
            isPrivate -> "🔒 Private edits"
            else -> "🎬 My edits"
        } + " (${current.size})"
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = when {
            current.isNotEmpty() -> "No edits match this search or filter.\nTap × beside the search to show all edits."
            sourceUri != null -> "No saved edits use this video."
            else -> "No edits yet.\n\nAn edit plays parts of your videos as one video, without the boring bits. In the player: ⋯ → 🎬 Cut out boring parts. Or add saved clips in Timeline."
        }
        summary.text = if (selecting) "${selected.size} selected · ${shown.size} shown · ${Format.dur(resolve(selected).sumOf(EditLibrary::duration))} selected playback"
            else "${shown.size} of ${current.size} edits · ${Format.dur(shown.sumOf(EditLibrary::duration))} playback"
        paintControls()
        adapter.notifyDataSetChanged()
    }

    private fun paintControls() {
        selectButton.text = if (selecting) "Done" else "Select"
        selectionTools.visibility = if (selecting) View.VISIBLE else View.GONE
        sortButton.text = when (sort) {
            EditLibrary.Sort.RECENT -> "Recent"
            EditLibrary.Sort.NAME -> "A–Z"
            EditLibrary.Sort.SHORTEST -> "Shortest"
            EditLibrary.Sort.LONGEST -> "Longest"
        }
        sortButton.contentDescription = "Sort edits: ${sort.label}"
        filterButton.text = when (filter) {
            EditLibrary.Filter.ALL -> "All edits"
            EditLibrary.Filter.LOOPING -> "Loops"
            EditLibrary.Filter.LAYERS -> "Layers"
            EditLibrary.Filter.MULTI_SOURCE -> "Multi-video"
            EditLibrary.Filter.FRAMED -> "Zoomed"
        }
        filterButton.contentDescription = "Filter edits: ${filter.label}"
        layoutButton.text = if (compact) "Grid" else "List"
        layoutButton.contentDescription = if (compact) "Show thumbnail grid" else "Show compact edit list"
    }

    private fun toggleSelecting() {
        selecting = !selecting
        if (!selecting) selected.clear()
        refresh()
    }

    private fun chooseSort() {
        PrivacyDialogs.protect(AlertDialog.Builder(this).setTitle("Sort saved edits")
            .setSingleChoiceItems(EditLibrary.Sort.entries.map { it.label }.toTypedArray(), sort.ordinal) { d, which ->
                sort = EditLibrary.Sort.entries[which]; d.dismiss(); refresh()
            }.setNegativeButton("Cancel", null).show(), this)
    }

    private fun chooseFilter() {
        PrivacyDialogs.protect(AlertDialog.Builder(this).setTitle("Show edits")
            .setSingleChoiceItems(EditLibrary.Filter.entries.map { it.label }.toTypedArray(), filter.ordinal) { d, which ->
                filter = EditLibrary.Filter.entries[which]; d.dismiss(); refresh()
            }.setNegativeButton("Cancel", null).show(), this)
    }

    private fun play(e: Edit) { fresh(e.id)?.let { startActivity(PlayerActivity.editIntent(this, it.id).keepPrivate()) } }

    private fun batchMenu() {
        val ids = shown.filter { it.id in selected }.map { it.id }
        if (resolve(ids).isEmpty()) { toast("Select one or more edits first."); refresh(); return }
        val actions = arrayOf("Save selected as separate videos…", "Make copies", "Repeat all selected edits", "Stop after each edit", "Delete selected edits…")
        PrivacyDialogs.protect(AlertDialog.Builder(this).setTitle("${ids.size} selected edits")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> export.askMany(resolve(ids), isPrivate)
                    1 -> copies(ids)
                    2, 3 -> { resolve(ids).forEach { saveSafely(it.copy(loop = which == 2)) }; refresh() }
                    4 -> confirmDelete(ids)
                }
            }.setNegativeButton("Cancel", null).show(), this)
    }

    private fun copies(ids: Collection<String>) {
        val names = Store.edits(private = isPrivate).map { it.name }.toMutableList()
        val edits = resolve(ids)
        var made = 0
        edits.forEach { e ->
            val name = EditLibrary.copyName(e.name, names)
            names += name
            val now = System.currentTimeMillis()
            if (saveSafely(e.copy(id = Store.newEditId(), name = name, created = now, updated = now)) != null) made++
        }
        if (made > 0) toast("Made $made ${if (made == 1) "copy" else "copies"}. Source videos are unchanged.")
        refresh()
    }

    private fun confirmDelete(ids: Collection<String>) {
        val wanted = ids.toList()
        val edits = resolve(wanted)
        if (edits.isEmpty()) return
        val subject = if (edits.size == 1) "the edit “${edits.single().name}”" else "${edits.size} selected edits"
        PrivacyDialogs.protect(AlertDialog.Builder(this)
            .setTitle("Delete saved edits?")
            .setMessage("Delete $subject? The source videos and exported files stay as they are. Edits currently being exported will be kept.")
            .setPositiveButton("Delete edits") { _, _ ->
                val deletable = resolve(wanted).filter { Exports.job(it.id) == null }
                deletable.forEach { Store.deleteEdit(it.id) }
                selected.removeAll(wanted.toSet())
                toast("Deleted ${deletable.size} saved edits.")
                refresh()
            }.setNegativeButton("Keep", null).show(), this)
    }

    private fun menuFor(e: Edit, anchor: View) {
        val item = fresh(e.id) ?: return
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 1, "▶ Play")
            if (Exports.job(item.id) != null) menu.add(0, 7, 1, "⏹ Stop saving it as a video")
            else menu.add(0, 6, 1, "⬇ Save as a video file…")
            menu.add(0, 8, 0, "🧩 Change it in the Timeline (order, repeats)")
            menu.add(0, 9, 2, "Review parts and output")
            menu.add(0, 10, 2, "Select this edit")
            menu.add(0, 2, 2, if (item.loop) "✓ 🔁 Starts again after the last part" else "🔁 Start again after the last part")
            menu.add(0, 3, 3, "✏ Rename")
            menu.add(0, 4, 4, "⧉ Make a copy")
            menu.add(0, 5, 5, "🗑 Delete")
            setOnMenuItemClickListener { clicked ->
                val now = fresh(item.id) ?: return@setOnMenuItemClickListener true
                when (clicked.itemId) {
                    1 -> play(now)
                    6 -> PrivacyDialogs.protect(export.ask(now), this@EditsActivity)
                    7 -> { Exports.cancel(this@EditsActivity, now.id); refresh() }
                    8 -> startActivity(TimelineActivity.intent(this@EditsActivity, isPrivate, now.id))
                    9 -> review(now)
                    10 -> { selecting = true; selected += now.id; refresh() }
                    2 -> { saveSafely(now.copy(loop = !now.loop)); refresh() }
                    3 -> rename(now)
                    4 -> copies(listOf(now.id))
                    5 -> confirmDelete(listOf(now.id))
                }
                true
            }
            show()
        }
    }

    private fun rename(e: Edit) {
        val input = EditText(this).apply {
            setText(e.name); setSingleLine(); selectAll(); setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        PrivacyDialogs.protect(AlertDialog.Builder(this).setTitle("Name of the edit").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                val now = fresh(e.id)
                if (name.isNotEmpty() && now != null) { saveSafely(now.copy(name = name)); refresh() }
                else if (name.isEmpty()) toast("The name can't be empty")
            }.setNegativeButton("Cancel", null).show(), this)
    }

    private fun review(e: Edit) {
        val now = fresh(e.id) ?: return
        val description = buildString {
            append("Output playback: ${Format.precise(EditLibrary.duration(now))}\n")
            append("${now.parts.size} parts · ${EditLibrary.sourceCount(now)} source videos\n")
            append(if (now.loop) "Repeats after the last part\n" else "Stops after the last part\n")
            append(when { now.fadeMs <= 0 -> "Straight cuts"; now.blend -> "Blended joins (${now.fadeMs} ms requested)"; else -> "Fades through black (${now.fadeMs} ms)" })
            append("\n${now.parts.count { it.zoom?.isZoomed == true }} zoomed parts · ${now.parts.count { it.volume == 0f }} muted parts\n")
            if (now.layers.title.isNotBlank()) append("Title: ${now.layers.title}\n")
            append(CaptionOverview.summary(now)); append('\n')
            append("Music ${if (now.layers.music.isBlank()) "off" else "on"}\n")
            if (now.parts.any { it.video.isRemote }) append("Contains network video; its server must be available.\n")
            if (now.parts.any { it.video.isStored }) append("Contains a video that is only on your PC. It plays while VB Desk is open there; bring it back to the phone to save the edit.\n")
            append("\nParts in playback order\n")
            now.parts.take(100).forEachIndexed { i, part ->
                append("${i + 1}. ${part.video.name}\n   ${Format.hundredths(part.start)} to ${Format.hundredths(part.end)} · ${Format.speed(part.speed)}\n")
            }
            if (now.parts.size > 100) append("${now.parts.size - 100} more parts are available in Timeline.\n")
            append("\nSource access is checked when playback or export opens the files.")
        }
        val details = text(description, 14f, R.color.text).apply { setPadding(dp(22), dp(10), dp(22), dp(10)); setTextIsSelectable(true) }
        val dialog = AlertDialog.Builder(this).setTitle(now.name)
            .setView(ScrollView(this).apply { addView(details) })
            .setPositiveButton("Open timeline") { _, _ -> fresh(now.id)?.let { startActivity(TimelineActivity.intent(this, isPrivate, it.id)) } }
            .setNegativeButton("Close", null).create()
        PrivacyDialogs.protect(dialog, this)
        dialog.show()
    }

    private fun saveSafely(edit: Edit): Edit? = when (val result = Store.trySaveEdit(edit)) {
        is Store.SaveEditResult.Saved -> result.edit
        is Store.SaveEditResult.Rejected -> { toast(result.problem.message); null }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private inner class EditAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun getItemViewType(position: Int) = if (compact) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(EditTile(parent.context, viewType == 1))
        override fun onBindViewHolder(h: Holder, position: Int) {
            val e = shown[position]
            val first = e.parts.firstOrNull() ?: return
            h.tile.title.text = e.name
            val videos = EditLibrary.sourceCount(e)
            h.tile.info.text = listOf(
                if (e.parts.size == 1) "1 part" else "${e.parts.size} parts",
                Format.dur(EditLibrary.duration(e)),
                if (videos > 1) "$videos videos" else "",
                if (e.loop) "🔁" else "",
                if (e.hasLayers) "layers" else "",
                Exports.job(e.id)?.let { j -> when { Exports.isWaiting(e.id) -> "⬇ waiting"; j.progress >= 0 -> "⬇ ${j.progress} %"; else -> "⬇ saving…" } } ?: "",
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            h.tile.choice.text = if (e.id in selected) "✓" else "○"
            h.tile.choice.visibility = if (selecting) View.VISIBLE else View.GONE
            h.tile.choice.contentDescription = if (e.id in selected) "Selected: ${e.name}" else "Select: ${e.name}"
            h.tile.contentDescription = "${e.name}, ${h.tile.info.text}" + if (e.id in selected) ", selected" else ""
            h.tile.isActivated = e.id in selected
            h.tile.named("edits:item:${e.id}")
            ThumbLoader.load(h.tile.image, first.video, first.start)
            val choose = {
                if (fresh(e.id) != null) { if (!selected.add(e.id)) selected.remove(e.id); refresh() }
            }
            h.tile.setOnClickListener { if (selecting) choose() else play(e) }
            h.tile.choice.setOnClickListener { choose() }
            h.tile.setOnLongClickListener { if (selecting) choose() else menuFor(e, h.tile); true }
            h.tile.more.setOnClickListener { menuFor(e, it) }
        }
    }

    private class Holder(val tile: EditTile) : RecyclerView.ViewHolder(tile)

    @SuppressLint("ViewConstructor")
    private class EditTile(context: Context, compact: Boolean) : LinearLayout(context) {
        val image = ImageView(context)
        val title: TextView
        val info: TextView
        val more: ImageView
        val choice: TextView
        init {
            orientation = if (compact) HORIZONTAL else VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId); pressScale()
            val frame = AspectFrame(context, 16f / 9f)
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.setBackgroundColor(context.color(R.color.surface))
            frame.addView(image, flp(MATCH, MATCH))
            choice = context.text("○", 22f, R.color.text, bold = true).apply {
                gravity = Gravity.CENTER; setBackgroundColor(android.graphics.Color.argb(190, 0, 0, 0))
                isClickable = true; isFocusable = true
            }
            frame.addView(choice, flp(dp(44), dp(44), Gravity.TOP or Gravity.END))
            addView(frame, if (compact) lp(dp(112), dp(70)) else lp(MATCH, WRAP))
            title = context.text("", 13f, R.color.text).apply { maxLines = if (compact) 2 else 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            info = context.text("", 11f, R.color.muted).apply { maxLines = if (compact) 3 else 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            more = context.iconButton(R.drawable.ic_more, "More") {}
            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL; setPadding(dp(if (compact) 8 else 2), dp(4), 0, 0)
                addView(title, lp(MATCH, WRAP)); addView(info, lp(MATCH, WRAP))
            }
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(textCol, lp(0, WRAP, 1f)); addView(more)
            }
            addView(row, if (compact) lp(0, WRAP, 1f) else lp(MATCH, WRAP))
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
