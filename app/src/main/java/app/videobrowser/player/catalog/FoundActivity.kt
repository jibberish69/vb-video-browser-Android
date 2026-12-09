package app.videobrowser.player.catalog

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.AspectFrame
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.Format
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
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.text
import app.videobrowser.player.util.undoBar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import java.io.File
import java.util.concurrent.Executors

/**
 * 🔎 Found: what the scans found in every video looked through, in one list: the close-ups (of
 * the groin, of the hips) or the action, the newest videos or the longest first. A tap plays one
 * round and round; ▶ plays those shown one after another, as an edit to check and save; 🏷 saves
 * them as clips. 👍 and 👎 teach 🧠 what you like, and one turned down is left out of ✂ Keep the
 * action and (with 🧠 skipping on) jumped over as its video plays. Opened from the private area,
 * it lists the private videos only, and keeps no 👍 or 👎 (nothing is learned from them).
 */
class FoundActivity : VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-found").apply { isDaemon = true } }

    /** Counts each load, so an older one finishing late doesn't replace a newer one. */
    private var loads = 0
    private var loaded = false

    /** The videos looked through, with what was found in each. */
    private var videos: List<Pair<VideoRef, List<CatalogMath.Stretch>>> = emptyList()
    private var shown: List<FoundMath.Item> = emptyList()
    private var show = FoundMath.Show.CLOSE_UPS
    private var order = FoundMath.Order.NEWEST
    /** 👎 Turned down ones listed too. */
    private var withDown = false
    private var downCount = 0

    private lateinit var title: TextView
    private val chips = HashMap<FoundMath.Show, Chip>()
    private lateinit var orderButton: TextView
    private lateinit var playButton: View
    private lateinit var clipsButton: View
    private lateinit var downButton: TextView
    private lateinit var empty: TextView
    private lateinit var grid: RecyclerView
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else Secure.apply(this)
        show = FoundMath.Show.values().firstOrNull { it.name == Prefs.foundShow } ?: FoundMath.Show.CLOSE_UPS
        order = FoundMath.Order.values().firstOrNull { it.name == Prefs.foundOrder } ?: FoundMath.Order.NEWEST
        withDown = savedInstanceState?.getBoolean(STATE_WITH_DOWN) ?: false

        title = text(if (isPrivate) "🔎 Found in private videos" else "🔎 Found in your videos", 18f, R.color.text, bold = true)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(title, lp(0, WRAP, 1f))
        }
        val chipGroup = ChipGroup(this).apply {
            isSingleSelection = true
            isSingleLine = true
            isSelectionRequired = true
            setPadding(dp(8), 0, dp(8), 0)
            for (s in FoundMath.Show.values()) {
                val c = Chip(this@FoundActivity).apply {
                    text = s.label
                    isCheckable = true
                    isChecked = s == show
                    setOnClickListener {
                        show = s
                        Prefs.foundShow = s.name
                        paintChips()
                        refresh()
                        grid.scrollToPosition(0)
                    }
                    named("found:show:${s.name}")
                }
                chips[s] = c
                addView(c)
            }
        }
        orderButton = pill("") {
            order = if (order == FoundMath.Order.NEWEST) FoundMath.Order.LONGEST else FoundMath.Order.NEWEST
            Prefs.foundOrder = order.name
            refresh()
            grid.scrollToPosition(0)
        }.named("found:order")
        playButton = pill("▶ Play these in a row", primary = true) { playAll() }.named("found:play")
        clipsButton = pill("🏷 Save these as clips") { saveAll() }.named("found:clips")
        downButton = pill("") { withDown = !withDown; refresh() }.named("found:down")
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
            addView(playButton, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(orderButton, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(clipsButton, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(downButton, lp(WRAP, WRAP))
        }
        empty = text("", 15f, R.color.muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(40), dp(24), dp(24))
            visibility = View.GONE
            named("found:empty")
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@FoundActivity, columns())
            adapter = this@FoundActivity.adapter
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(24))
        }
        val body = FrameLayout(this).apply {
            addView(grid, flp(MATCH, MATCH))
            addView(empty, flp(MATCH, WRAP))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(HorizontalScrollView(this@FoundActivity).apply { isHorizontalScrollBarEnabled = false; addView(chipGroup) }, lp(MATCH, WRAP))
            addView(HorizontalScrollView(this@FoundActivity).apply { isHorizontalScrollBarEnabled = false; addView(tools) }, lp(MATCH, WRAP))
            addView(body, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        refresh()
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
        load()
    }

    override fun onStop() {
        super.onStop()
        if (isPrivate) guard.stop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_WITH_DOWN, withDown)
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
     * The videos looked through, read in the background: the phone's (and PC videos VB Player
     * knows), or the private area's own. A video gone since (deleted, moved out) isn't listed.
     */
    private fun load() {
        val gen = ++loads
        // Saved records are read here (on the main thread), the phone and the catalog behind it.
        val saved = Store.all(private = isPrivate).map { it.ref }
        val private = isPrivate
        val app = applicationContext
        io.execute {
            val phone = runCatching { if (MediaRepo.access(app) != MediaRepo.Access.NONE) MediaRepo.load(app) else emptyList() }.getOrDefault(emptyList())
            val phoneUris = phone.mapTo(HashSet()) { it.uri }
            fun stillThere(r: VideoRef): Boolean = when {
                r.isRemote || r.uri in phoneUris -> true
                r.uri.startsWith("file:") -> runCatching { File(Uri.parse(r.uri).path ?: "").isFile }.getOrDefault(false)
                // A document (a folder added to the private area, a file opened from another app): still there if it can be read.
                r.uri.startsWith("content:") -> runCatching {
                    app.contentResolver.query(Uri.parse(r.uri), null, null, null, null)?.use { it.moveToFirst() } == true
                }.getOrDefault(false)
                else -> false
            }
            // Those looked through first (a file of VB Player's own each); then whether each is still there.
            val found = (if (private) saved else phone + saved).filter { it.durationMs > 0 }.distinctBy { it.key }.mapNotNull { r ->
                runCatching { Catalog.stretches(app, r) }.getOrNull()?.takeIf { stillThere(r) }?.let { r to it }
            }
            runOnUiThread {
                if (gen != loads || isDestroyed) return@runOnUiThread
                // Hidden in the private area (or taken out of it) meanwhile: only where it belongs now.
                videos = found.filter { (r, _) -> Store.isPrivate(r.key) == private }
                loaded = true
                refresh()
            }
        }
    }

    private fun verdicts(): List<FoundMath.Verdict> = if (isPrivate) emptyList() else Taste.verdicts()

    /** For tests: what the list shows now. */
    internal fun shownForTest(): List<FoundMath.Item> = shown

    /** Whether each item was turned down with 👎 (the verdicts looked up by video, so a long list stays quick). */
    private fun downCheck(): (FoundMath.Item) -> Boolean {
        val byKey = verdicts().groupBy { it.key }
        return { i -> byKey[i.video.key]?.let { FoundMath.verdictFor(it, i.video.key, i.stretch)?.up == false } == true }
    }

    private fun paintChips(isDown: (FoundMath.Item) -> Boolean = downCheck()) {
        for ((s, c) in chips) {
            val n = FoundMath.items(videos, s).count { withDown || !isDown(it) }
            c.text = if (loaded) "${s.label} ($n)" else s.label
            c.isChecked = s == show
        }
    }

    private fun refresh() {
        if (!::grid.isInitialized) return
        val isDown = downCheck()
        val all = FoundMath.items(videos, show)
        val down = all.filter(isDown).toSet()
        downCount = down.size
        shown = FoundMath.sorted(if (withDown) all else all.filterNot { it in down }, order)
        paintChips(isDown)
        orderButton.text = if (order == FoundMath.Order.NEWEST) "⇅ Newest videos first" else "⇅ Longest first"
        playButton.visibility = if (shown.isNotEmpty()) View.VISIBLE else View.GONE
        clipsButton.visibility = playButton.visibility
        orderButton.visibility = playButton.visibility
        downButton.visibility = if (downCount > 0) View.VISIBLE else View.GONE
        downButton.text = if (withDown) "👎 Hide the turned down ($downCount)" else "👎 Show the turned down ($downCount)"
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = when {
            !loaded -> "Looking at what was found…"
            videos.isEmpty() && isPrivate -> "No private video looked through yet.\n\nPick private videos (long-press), then ⋯ → 🔎 Find the action and close-ups in these."
            videos.isEmpty() -> "Nothing looked through yet.\n\nIn the library, pick videos (long-press), then ⋯ → 🔎 Find the action and close-ups in these. " +
                "Or turn on ⚙ Settings → Clips → 🔎 Look through new videos while charging."
            else -> "No ${show.label.substringAfter(' ').lowercase()} found in the ${videos.size} video${if (videos.size == 1) "" else "s"} looked through." +
                if (downCount > 0) "\n\n$downCount turned down: 👎 Show the turned down lists them." else ""
        }
        adapter.notifyDataSetChanged()
    }

    /** A private video plays in the private player, wherever it's listed. */
    private fun Intent.privateFor(ref: VideoRef): Intent =
        if (isPrivate || Store.isPrivate(ref.key)) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this

    /** ▶ One found stretch, round and round. */
    private fun play(i: FoundMath.Item) {
        val s = i.stretch
        startActivity(PlayerActivity.partIntent(this, i.video, s.startMs, s.endMs, "${FoundMath.labelOf(s.kind)} ${Format.dur(s.startMs)}–${Format.dur(s.endMs)}").privateFor(i.video))
    }

    /** ▶ Those shown, one after another: an edit not saved yet, to check (and take parts out of) before saving it. */
    private fun playAll() {
        val parts = FoundMath.parts(shown)
        if (parts.isEmpty()) return
        val name = when (show) {
            FoundMath.Show.CLOSE_UPS -> "Close-ups"
            FoundMath.Show.GROIN -> "Groin close-ups"
            FoundMath.Show.HIPS -> "Hips close-ups"
            FoundMath.Show.ACTION -> "The action"
        }
        val i = PlayerActivity.draftIntent(this, name, parts.map { EditPart(it.video, it.startMs, it.endMs) })
        startActivity(if (isPrivate) i.putExtra(PlayerActivity.EXTRA_PRIVATE, true) else i)
        if (FoundMath.parts(shown, max = Int.MAX_VALUE).size > parts.size) {
            Toast.makeText(this, "The first ${parts.size} are played: an edit holds ${FoundMath.MAX_PARTS} parts at most", Toast.LENGTH_LONG).show()
        }
    }

    /** 🏷 Those shown as clips (none twice), in the categories close-up and groin or hips, or action. */
    private fun saveAll() {
        val todo = FoundMath.clips(shown) { key -> Store.clips(key).map { it.start..it.end } }
        if (todo.isEmpty()) { Toast.makeText(this, "Those are saved as clips already", Toast.LENGTH_SHORT).show(); return }
        val d = AlertDialog.Builder(this)
            .setTitle("🏷 Save ${todo.size} as clips?")
            .setMessage("Each becomes a clip of its video, in the categories close-up and groin or hips (or action). Ones saved already are left as they are.")
            .setPositiveButton("Save") { _, _ -> saved(save(todo)) }
            .setNegativeButton("Cancel", null)
            .create()
        PrivacyDialogs.protect(d, this)
        d.show()
    }

    private fun save(todo: List<FoundMath.NewClip>): Int {
        todo.forEach { c ->
            val clip = Store.addClip(c.video, c.startMs, c.endMs, 1, 0, null)
            Store.updateClip(c.video.key, clip.copy(tags = c.tags))
        }
        return todo.size
    }

    private fun saved(n: Int) {
        val where = if (show == FoundMath.Show.ACTION) "#action" else "#close-up"
        Toast.makeText(this, if (n == 0) "Those are saved as clips already" else "🏷 $n saved as clip${if (n == 1) "" else "s"}: Clips → $where, or show them on the wall", Toast.LENGTH_LONG).show()
    }

    /** 👍 / 👎 on [i]: tapped again, taken back. */
    private fun judge(i: FoundMath.Item, up: Boolean) {
        val before = Taste.verdictFor(i.video, i.stretch)
        val now = if (before == up) null else up
        Taste.judge(this, i.video, i.stretch, now)
        refresh()
        if (now == false && !withDown) grid.undoBar("👎 Turned down: left out of ✂ Keep the action") {
            Taste.judge(this, i.video, i.stretch, before)
            refresh()
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(Tile(parent.context))
        override fun onBindViewHolder(h: Holder, position: Int) {
            val i = shown[position]
            val s = i.stretch
            val t = h.tile
            val verdict = if (isPrivate) null else Taste.verdictFor(i.video, s)
            t.title.text = FoundMath.labelOf(s.kind)
            t.info.text = "${i.video.name} · ${Format.dur(s.startMs)}"
            t.length.text = Format.dur(s.lengthMs)
            t.mark.visibility = if (verdict == null) View.GONE else View.VISIBLE
            t.mark.text = if (verdict == true) "👍" else "👎"
            t.alpha = if (verdict == false) 0.6f else 1f
            // The middle of it: the start is often still the moment before.
            ThumbLoader.load(t.image, i.video, (s.startMs + s.endMs) / 2)
            t.setOnClickListener { play(i) }
            t.up.visibility = if (isPrivate) View.GONE else View.VISIBLE
            t.down.visibility = t.up.visibility
            t.up.alpha = if (verdict == true) 1f else 0.55f
            t.down.alpha = if (verdict == false) 1f else 0.55f
            t.up.setOnClickListener { judge(i, true) }
            t.down.setOnClickListener { judge(i, false) }
            t.clip.setOnClickListener { saved(save(FoundMath.clips(listOf(i)) { key -> Store.clips(key).map { it.start..it.end } })) }
            t.named("found:tile$position")
            t.up.named("found:up$position")
            t.down.named("found:down$position")
            t.clip.named("found:clip$position")
        }
    }

    private class Holder(val tile: Tile) : RecyclerView.ViewHolder(tile)

    @SuppressLint("ViewConstructor")
    private class Tile(context: Context) : LinearLayout(context) {
        val image = ImageView(context)
        val length: TextView
        val mark: TextView
        val title: TextView
        val info: TextView
        val up: TextView
        val down: TextView
        val clip: TextView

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
            length = context.text("", 12f, R.color.text, bold = true).apply {
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(5), dp(1), dp(5), dp(1))
            }
            frame.addView(length, flp(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
            mark = context.text("", 14f, R.color.text).apply {
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                visibility = GONE
            }
            frame.addView(mark, flp(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
            frame.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_repeat)
                setBackgroundResource(R.drawable.bubble_bg)
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }, flp(WRAP, WRAP, Gravity.CENTER))
            addView(frame, lp(MATCH, WRAP))
            title = context.text("", 13f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            info = context.text("", 11f, R.color.muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(2), dp(4), 0, 0)
                addView(title, lp(MATCH, WRAP))
                addView(info, lp(MATCH, WRAP))
            }, lp(MATCH, WRAP))
            up = context.barButton("👍", "More like this: teaches what you like") {}
            down = context.barButton("👎", "Less like this: left out of Keep the action, and skipped while watching with 🧠 skipping on") {}
            clip = context.barButton("🏷", "Save this as a clip") {}
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                addView(up); addView(down); addView(clip)
            }, lp(MATCH, WRAP))
        }
    }

    companion object {
        private const val STATE_WITH_DOWN = "withDown"

        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, FoundActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }
    }
}
