package app.videobrowser.player.clips

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Toast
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
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.Format
import app.videobrowser.player.ui.TagDialog
import app.videobrowser.player.player.TagMath
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.undoBar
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
class ClipsActivity : app.videobrowser.player.ui.VBActivity() {
    /** Opened from the private area: only private clips, and the same lock. */
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    /** ⬇ Saving the clips shown as one video (a permission prompt in between doesn't lock the private clips away). */
    private val export = app.videobrowser.player.edits.ExportStarter(this) { if (isPrivate || withPrivate) guard.expectReturn() }
    private val beatReel = app.videobrowser.player.ui.ReelDialog(this) { if (isPrivate || withPrivate) guard.expectReturn() }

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
    /** 🏷 The tag shown (empty: all). */
    private var tagFilter = ""
    private lateinit var tagChips: ChipGroup
    private lateinit var tagRow: View
    /** Picked clips (long-press), as "videoKey|clipId", in the order picked. */
    private val picked = LinkedHashSet<String>()
    private lateinit var pickBar: LinearLayout
    private lateinit var pickLabel: TextView
    private fun keyOf(c: ClipRef) = "${c.video.key}|${c.clip.id}"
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
            hint = "Search clips by name, video or #tag"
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
                startActivity(PlayerActivity.wallIntent(this@ClipsActivity, Prefs.clipMinStarsNow, query.trim(), inOrder = false, tag = tagFilter).forWall())
            }.named("clips:wall"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill("▶ Play these in order") {
                startActivity(PlayerActivity.wallIntent(this@ClipsActivity, Prefs.clipMinStarsNow, query.trim(), inOrder = true, tag = tagFilter).forWall())
            }, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // 🏷 The clips without a category, one at a time, a big button for each category.
            addView(pill("🏷 Sort clips") {
                if (SortActivity.untagged(isPrivate) == 0) Toast.makeText(this@ClipsActivity, "Every clip has a category already", Toast.LENGTH_SHORT).show()
                else startActivity(SortActivity.intent(this@ClipsActivity, isPrivate))
            }.named("clips:sort"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // 🔎 What the scans found in every video looked through: close-ups and the action, to play, keep or clip.
            addView(pill("🔎 Found") {
                startActivity(app.videobrowser.player.catalog.FoundActivity.intent(this@ClipsActivity, private = isPrivate))
            }.named("clips:found"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // ✨ What was suggested overnight from new videos (🔒 here: from private ones, if turned on there).
            addView(pill("✨ Suggested") {
                startActivity(app.videobrowser.player.ui.SuggestedActivity.intent(this@ClipsActivity, isPrivate))
            }.named("clips:suggested"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // ⬇ The clips shown, in the order ▶ plays them, as one new video file.
            addView(pill("⬇ Save as one video") { saveShownAsVideo() }.named("clips:save"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // 🗂 The clips of a category (a tag), from every video, as one timeline; or one for each category.
            addView(pill("🗂 Combine by category") { combineByCategory() }.named("clips:categories"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            // The private area has no tabs: its edits are reached from here.
            if (isPrivate) addView(pill("🎬 Edits") { startActivity(EditsActivity.intent(this@ClipsActivity, isPrivate)) })
            privateToggle = pill("🔒 Show private clips") {
                if (withPrivate) showPrivate(false)
                else app.videobrowser.player.ui.Unlock.open(this@ClipsActivity) { showPrivate(true) }
            }.named("clips:private")
            addView(privateToggle, lp(WRAP, WRAP))
        }
        tagChips = ChipGroup(this).apply {
            isSingleSelection = true
            isSingleLine = true
            setPadding(dp(8), 0, dp(8), 0)
        }
        tagRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tagChips); visibility = View.GONE; named("clips:tagrow") }
        // Picked clips (long-press): stars, tags, the Timeline or delete, all at once.
        pickLabel = text("", 15f, R.color.text, bold = true)
        pickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(6), dp(6))
            setBackgroundColor(color(R.color.surface))
            addView(pickLabel, lp(0, WRAP, 1f))
            if (Prefs.clipStars) addView(barButton("★", "Stars for the picked clips") { starsForPicked() }.apply { setTextColor(color(R.color.gold)) }.named("clips:pickstars"))
            addView(barButton("🏷", "Tags for the picked clips") { tagsForPicked() }.named("clips:picktags"))
            addView(barButton("🧩", "Add the picked clips to a timeline") { timelineForPicked() }.named("clips:picktimeline"))
            addView(barButton("🎵", "Beat reel from these") { beatReel.start(pickedClips(), private = isPrivate || withPrivate) }.named("clips:pickreel"))
            addView(barButton("📺", "Play the picked clips on a TV") {
                app.videobrowser.player.ui.TvRemoteActivity.playOnTv(this@ClipsActivity, pickedClips().map { app.videobrowser.player.remote.RemoteItem.of(it) }, private = isPrivate || withPrivate)
            }.named("clips:picktv"))
            addView(barButton("🗑", "Delete the picked clips") { deletePicked() }.named("clips:pickdelete"))
            addView(iconButton(R.drawable.ic_close, "Clear the selection") { picked.clear(); paintPicked() })
            visibility = View.GONE
            named("clips:pickbar")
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
            // ★ The stars filter only while ratings are on (⚙ Settings → Clips).
            if (Prefs.clipStars) addView(HorizontalScrollView(this@ClipsActivity).apply { isHorizontalScrollBarEnabled = false; addView(stars) }, lp(MATCH, WRAP))
            addView(tagRow, lp(MATCH, WRAP))
            addView(HorizontalScrollView(this@ClipsActivity).apply { isHorizontalScrollBarEnabled = false; addView(actions) }, lp(MATCH, WRAP))
            addView(body, lp(MATCH, 0, 1f))
            addView(pickBar, lp(MATCH, WRAP))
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

    /**
     * 🗂 One timeline per category: every clip that's on with that tag, from all videos, by video
     * name then time. One category opens in the 🧩 Timeline tab, ready to reorder or ⬇ save.
     */
    internal fun combineByCategory(): AlertDialog? {
        val cats = app.videobrowser.player.player.CategoryMath.byCategory(all)
        if (cats.isEmpty()) {
            android.widget.Toast.makeText(this, "No categories yet: give clips a 🏷 tag (a clip's ⋯ → Tags, or 🗂 in the clip tools)", android.widget.Toast.LENGTH_LONG).show()
            return null
        }
        val labels = (cats.map { (t, l) -> "🗂 $t · ${l.size} clip${if (l.size == 1) "" else "s"} · ${Format.dur(l.sumOf { it.clip.length })}" } +
            if (cats.size > 1) listOf("✨ All ${cats.size}: a timeline for each") else emptyList()).toTypedArray()
        return AlertDialog.Builder(this)
            .setTitle("🗂 Combine by category")
            .setItems(labels) { _, i ->
                val chosen = if (i < cats.size) listOf(cats[i]) else cats
                var last: Edit? = null
                var lastPrivate = false
                for ((tag, list) in chosen) {
                    val names = (Store.edits(false) + Store.edits(true)).map { it.name }
                    val private = isPrivate || list.any { Store.isPrivate(it.video.key) }
                    last = app.videobrowser.player.edits.EditSaves.save(this, Edit(Store.newEditId(), EditPlan.freeName(tag, names, "timeline"), app.videobrowser.player.player.CategoryMath.parts(list), loop = false)) ?: return@setItems
                    lastPrivate = private
                }
                val e = last ?: return@setItems
                if (chosen.size == 1) {
                    if (lastPrivate) Prefs.privateTimelineEdit = e.id else Prefs.timelineEdit = e.id
                    startActivity(app.videobrowser.player.edits.TimelineActivity.intent(this, lastPrivate, e.id))
                } else {
                    android.widget.Toast.makeText(this, "Made ${chosen.size} timelines, one per category: 🧩 Timeline → its name at the top to pick one", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    /** ⬇ The clips shown (stars and search applied), in play-in-order order, as one video file. */
    private fun saveShownAsVideo() {
        // ☑ Only the clips turned on go into the video.
        val inOrder = shown.filter { it.clip.on }.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start }))
        val parts = app.videobrowser.player.player.EditPlan.fromClips(inOrder.map { it.video to it.clip })
        if (parts.isEmpty()) {
            android.widget.Toast.makeText(this, "No clips to save here", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val taken = (Store.edits(false) + Store.edits(true)).map { it.name }
        val base = query.ifBlank { if (Prefs.clipMinStarsNow > 0) "${"★".repeat(Prefs.clipMinStarsNow)} clips" else "My clips" }
        val name = app.videobrowser.player.player.EditPlan.uniqueName(base, taken, "video")
        export.ask(app.videobrowser.player.data.Edit(Store.newEditId(), name, parts), unsaved = true)
    }

    private fun refresh() {
        // ☑ Clips turned off show too (dimmed), so they can be turned back on.
        all = if (withPrivate && Privacy.unlocked) (Store.allClips(private = false, withOff = true) + Store.allClips(private = true, withOff = true)).sortedByDescending { it.clip.created }
            else Store.allClips(private = isPrivate, withOff = true)
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        paintTags()
        shown = all.filter { c ->
            c.clip.rating >= Prefs.clipMinStarsNow &&
                (tagFilter.isEmpty() || tagFilter in c.clip.tags) &&
                words.all { w -> (!w.startsWith("#") && (w in c.video.name.lowercase() || w in c.clip.name.lowercase())) || TagMath.matches(c.clip.tags, w) }
        }
        // Picked clips that are gone (deleted, or a list that doesn't show them) aren't picked any more.
        picked.retainAll(all.map { keyOf(it) }.toSet())
        paintPicked()
        title.text = (if (isPrivate) "🔒 Private clips" else "✂ My clips") + " (${shown.size})"
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (all.isEmpty()) "No clips yet.\n\nIn the player, tap ✂, set A and B, then ★ Save clip." else "No clips match."
        adapter.notifyDataSetChanged()
    }

    /* ---------- 🏷 tags and picked clips ---------- */

    private fun knownTags(): List<String> =
        (Store.allTags(private = isPrivate) + if (withPrivate && Privacy.unlocked) Store.allTags(private = true) else emptyList())
            .map { it.first }.distinct()

    /** The tag chips: All, then each tag (most used first); none when no clip has a tag. */
    private fun paintTags() {
        val tags = (Store.allTags(private = isPrivate) + if (withPrivate && Privacy.unlocked) Store.allTags(private = true) else emptyList())
            .groupBy { it.first }.map { (t, l) -> t to l.sumOf { it.second } }.sortedByDescending { it.second }
        if (tagFilter.isNotEmpty() && tags.none { it.first == tagFilter }) tagFilter = ""
        tagRow.visibility = if (tags.isEmpty()) View.GONE else View.VISIBLE
        tagChips.removeAllViews()
        if (tags.isEmpty()) return
        fun chip(label: String, value: String) = Chip(this).apply {
            text = label
            isCheckable = true
            isChecked = tagFilter == value
            setOnClickListener { tagFilter = if (tagFilter == value) "" else value; refresh() }
            named("clips:tag:${value.ifEmpty { "all" }}")
        }
        tagChips.addView(chip("🏷 All tags", ""))
        tags.forEach { (t, n) -> tagChips.addView(chip("#$t ($n)", t)) }
    }

    /** 🏷 One clip's categories: each tap saved at once (bj, doggy, …, or a custom one). */
    private fun quickTags(c: ClipRef) {
        var latest = c.clip
        TagDialog.show(this, "🏷 Category for this clip", knownTags(), c.clip.tags.toSet(), instant = true) { chosen ->
            latest = latest.copy(tags = chosen.toList())
            Store.updateClip(c.video.key, latest)
        }.setOnDismissListener { refresh() }
    }

    private fun togglePick(c: ClipRef) {
        val k = keyOf(c)
        if (!picked.remove(k)) picked += k
        paintPicked()
        adapter.notifyDataSetChanged()
    }

    private fun pickedClips(): List<ClipRef> {
        val byKey = all.associateBy { keyOf(it) }
        return picked.mapNotNull { byKey[it] }
    }

    private fun paintPicked() {
        val n = picked.size
        pickBar.visibility = if (n > 0) View.VISIBLE else View.GONE
        pickLabel.text = "$n picked"
    }

    private fun afterPick(message: String) {
        picked.clear()
        refresh()
        adapter.notifyDataSetChanged()
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun starsForPicked() {
        val cs = pickedClips()
        if (cs.isEmpty()) return
        val labels = arrayOf("No stars", "★", "★★", "★★★", "★★★★", "★★★★★")
        AlertDialog.Builder(this)
            .setTitle("Stars for ${cs.size} clips")
            .setItems(labels) { _, n ->
                cs.forEach { Store.updateClip(it.video.key, it.clip.copy(rating = n)) }
                afterPick("${cs.size} clips: ${labels[n]}")
            }
            .show()
    }

    private fun tagsForPicked() {
        val cs = pickedClips()
        if (cs.isEmpty()) return
        // Ticked: the tags all of them have. Unticking one takes it off all of them.
        val common = cs.map { it.clip.tags.toSet() }.reduce { a, b -> a intersect b }
        TagDialog.show(this, "🏷 Tags for ${cs.size} clips", knownTags(), common) { chosen ->
            cs.forEach { Store.updateClip(it.video.key, it.clip.copy(tags = TagMath.apply(it.clip.tags, common, chosen))) }
            afterPick("Tags saved on ${cs.size} clips")
        }
    }

    /** 🧩 The picked clips at the end of a timeline (in the order picked), or a new one. */
    private fun timelineForPicked() {
        val cs = pickedClips()
        if (cs.isEmpty()) return
        val private = isPrivate || cs.any { Store.isPrivate(it.video.key) }
        val timelines = Store.edits(private = private)
        val labels = arrayOf("➕ New timeline") + timelines.map { "🧩 ${it.name}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Add ${cs.size} clips to")
            .setItems(labels) { _, i ->
                val parts = cs.map { EditPart(it.video, it.clip.start, maxOf(it.clip.end, it.clip.start + app.videobrowser.player.player.EditPlan.MIN_PART_MS), zoom = it.clip.zoom) }
                val target = if (i == 0) {
                    val names = (Store.edits(false) + Store.edits(true)).map { it.name }
                    app.videobrowser.player.data.Edit(Store.newEditId(), app.videobrowser.player.player.TimelineMath.newName(names), emptyList())
                } else timelines[i - 1]
                var blocks = app.videobrowser.player.player.TimelineMath.blocks(target.parts)
                parts.forEach { blocks = app.videobrowser.player.player.TimelineMath.add(blocks, it) }
                val saved = app.videobrowser.player.edits.EditSaves.save(this, target.copy(parts = app.videobrowser.player.player.TimelineMath.parts(blocks))) ?: return@setItems
                if (private) Prefs.privateTimelineEdit = saved.id else Prefs.timelineEdit = saved.id
                afterPick("Added to “${saved.name}”")
                startActivity(app.videobrowser.player.edits.TimelineActivity.intent(this, private, saved.id))
            }
            .show()
    }

    private fun deletePicked() {
        val cs = pickedClips()
        if (cs.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage("Delete ${cs.size} clips? The videos stay.")
            .setPositiveButton("Delete") { _, _ ->
                cs.forEach { Store.deleteClip(it.video.key, it.clip.id) }
                afterPick("Deleted ${cs.size} clips")
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** For tests: the clips showing. */
    internal fun shownForTest() = shown

    private fun play(c: ClipRef, times: Int) = startActivity(PlayerActivity.clipIntent(this, c, times).privateFor(c))

    private fun menuFor(c: ClipRef, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 1, "▶ Play once")
            menu.add(0, 2, 2, "🔁 Repeat")
            menu.add(0, 3, 3, "▶ Play the whole video")
            menu.add(0, 6, 3, "🔁 Loop all clips of this video")
            menu.add(0, 7, 3, "🎬 Add to an edit…")
            menu.add(0, 9, 0, "✏ Rename…")
            menu.add(0, 10, 0, "🏷 Tags…")
            menu.add(0, 8, 4, "✏ Edit start and end times…")
            if (Prefs.clipStars) menu.add(0, 4, 4, "★ Stars…")
            menu.add(0, 11, 3, "⬇ Save this clip as a video file…")
            menu.add(0, 5, 5, "🗑 Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> play(c, maxOf(1, c.clip.repeat))
                    2 -> play(c, -1)
                    3 -> startActivity(PlayerActivity.intent(this@ClipsActivity, listOf(c.video)).putExtra(PlayerActivity.EXTRA_WHOLE, true).privateFor(c))
                    6 -> startActivity(PlayerActivity.loopIntent(this@ClipsActivity, listOf(c.video)).privateFor(c))
                    7 -> addToEdit(c)
                    11 -> saveOne(c)
                    10 -> quickTags(c)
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
                        .setPositiveButton("Delete") { _, _ ->
                            Store.deleteClip(c.video.key, c.clip.id); refresh()
                            grid.undoBar("Clip deleted") { Store.putClip(c.video, c.clip); refresh() }
                        }
                        .setNegativeButton("Keep", null)
                        .show()
                }
                true
            }
            show()
        }
    }

    /** ⬇ One clip as a video file, named by the clip ("720p 01:23 Beach" if it has none of its own). */
    private fun saveOne(c: ClipRef) {
        val taken = (Store.edits(false) + Store.edits(true)).map { it.name }
        val name = EditPlan.freeName(app.videobrowser.player.player.ClipNames.shown(c.video, c.clip), taken, "clip")
        export.ask(Edit(Store.newEditId(), name, listOf(EditPart(c.video, c.clip.start, c.clip.end, zoom = c.clip.zoom))), unsaved = true)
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
                val saved = app.videobrowser.player.edits.EditSaves.save(this, e) ?: return@setItems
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
            h.tile.title.text = (if (!isPrivate && Store.isPrivate(c.video.key)) "🔒 " else "") + app.videobrowser.player.player.ClipNames.shown(c.video, c.clip)
            h.tile.info.text = listOf(
                c.clip.tags.joinToString(" ") { "#$it" },
                // Which video it's from (the title is the clip's name, or "720p 00:04 Beach").
                c.video.name,
                "${Format.dur(c.clip.start)}–${Format.dur(c.clip.end)}",
                String.format(java.util.Locale.US, "%.1f s", c.clip.length / 1000.0),
                if (Prefs.clipStars) Format.stars(c.clip.rating) else "",
                if (c.clip.repeat > 1) "${c.clip.repeat}×" else "",
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            h.tile.zoom.visibility = if (c.clip.zoom != null) View.VISIBLE else View.GONE
            c.clip.zoom?.let { h.tile.zoom.text = String.format(java.util.Locale.US, "🔍 %.1f×", it.s) }
            ThumbLoader.load(h.tile.image, c.video, c.clip.start)
            // Long-press picks it (then a tap picks more); ⋯ has everything for this one clip.
            val k = keyOf(c)
            h.tile.check.visibility = if (k in picked) View.VISIBLE else View.GONE
            h.tile.alpha = if (picked.isNotEmpty() && k !in picked) 0.75f else 1f
            h.tile.setOnClickListener { if (picked.isNotEmpty()) togglePick(c) else play(c, -1) }
            h.tile.setOnLongClickListener { togglePick(c); true }
            h.tile.more.setOnClickListener { menuFor(c, it) }
            // ⚙ Stars off: ⬇ save it as a file and 🎬 put it in an edit, one tap each.
            h.tile.save.visibility = if (Prefs.clipStars || picked.isNotEmpty()) View.GONE else View.VISIBLE
            h.tile.edit.visibility = h.tile.save.visibility
            // ☑ In or out of videos made from the clips (and loops, the wall, play in order).
            h.tile.use.text = if (c.clip.on) "☑" else "☐"
            h.tile.use.contentDescription = if (c.clip.on) "In: tap to leave this clip out" else "Out: tap to use this clip"
            h.tile.use.setOnClickListener { Store.updateClip(c.video.key, c.clip.copy(on = !c.clip.on)); refresh() }
            h.tile.use.named("clips:use$position")
            if (!c.clip.on && picked.isEmpty()) h.tile.alpha = 0.5f
            h.tile.save.setOnClickListener { saveOne(c) }
            h.tile.edit.setOnClickListener { addToEdit(c) }
            h.tile.tagButton.visibility = if (picked.isNotEmpty()) View.GONE else View.VISIBLE
            h.tile.tagButton.setOnClickListener { quickTags(c) }
            h.tile.tagButton.named("clips:tags$position")
            h.tile.save.named("clips:save$position")
            h.tile.edit.named("clips:edit$position")
            h.tile.more.named("clips:more$position")
            h.tile.named("clips:tile$position")
        }
    }

    private class Holder(val tile: ClipTile) : RecyclerView.ViewHolder(tile)

    @SuppressLint("ViewConstructor")
    private class ClipTile(context: Context) : LinearLayout(context) {
        val image = ImageView(context)
        val check: TextView
        val title: TextView
        val info: TextView
        val zoom: TextView
        val more: ImageView
        val save: TextView
        val edit: TextView
        val tagButton: TextView
        val tools: LinearLayout
        val use: TextView

        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId)
            pressScale()
            save = context.barButton("⬇", "Save this clip as a video file") {}
            edit = context.barButton("🎬", "Add this clip to an edit") {}
            tagButton = context.barButton("🏷", "Category: tap to tag this clip") {}
            use = context.barButton("☑", "In or out of videos made from the clips") {}.apply { textSize = 18f }
            tools = LinearLayout(context).apply { orientation = HORIZONTAL; addView(use); addView(tagButton); addView(save); addView(edit) }
            val frame = AspectFrame(context, 16f / 9f)
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.setBackgroundColor(context.color(R.color.surface))
            frame.addView(image, flp(MATCH, MATCH))
            zoom = context.text("", 12f, R.color.text, bold = true).apply {
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(5), dp(1), dp(5), dp(1))
            }
            frame.addView(zoom, flp(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
            check = context.text("✓", 16f, R.color.text, bold = true).apply {
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(7), dp(1), dp(7), dp(1))
                visibility = GONE
            }
            frame.addView(check, flp(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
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
            // The name and source keep the card's width; the buttons sit in a row of their own below.
            addView(textCol, lp(MATCH, WRAP))
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                addView(tools)
                addView(more)
            }, lp(MATCH, WRAP))
        }
    }

    private companion object {
        const val STATE_WITH_PRIVATE = "withPrivate"
    }
}
