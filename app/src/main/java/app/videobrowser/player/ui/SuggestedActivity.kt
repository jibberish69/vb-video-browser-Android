package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.suggest.Inbox
import app.videobrowser.player.suggest.SuggestGate
import app.videobrowser.player.suggest.SuggestItem
import app.videobrowser.player.suggest.VaultInbox
import app.videobrowser.player.suggest.VaultSuggestTask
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
import app.videobrowser.player.util.undoBar
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

/**
 * ✨ Suggested: every clip suggested from new videos, the best first. ✓ Keep (or a swipe right)
 * makes it a clip, ✕ Reject (or a swipe left) removes it and teaches what isn't wanted, and all of
 * one video's can be kept at once.
 *
 * 🔒 For the private area it shows the private videos' own, with the switch that turns their overnight
 * look on. It locks with the area. 🎭 Under the decoy PIN it is the same screen for an area with no
 * videos, and the switch there is that session's own.
 */
class SuggestedActivity : VBActivity() {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-suggested").apply { isDaemon = true } }
    private var library: List<VideoRef>? = null
    private var shown: List<SuggestItem> = emptyList()
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private val adapter = Adapter()
    private val private by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val box get() = if (private) VaultInbox else Inbox
    private var nightLine: TextView? = null
    private var looked: Pair<Int, Int>? = null
    private val changed: () -> Unit = { runOnUiThread { if (!isDestroyed) refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (private) guard.create() else Secure.apply(this)
        empty = text("", 15f, R.color.muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(40), dp(24), dp(24))
            visibility = View.GONE
            named("suggested:empty")
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@SuggestedActivity, columns())
            adapter = this@SuggestedActivity.adapter
            clipToPadding = false
            setPadding(dp(8), dp(4), dp(8), dp(24))
        }
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(r: RecyclerView, a: RecyclerView.ViewHolder, b: RecyclerView.ViewHolder) = false
            override fun onSwiped(h: RecyclerView.ViewHolder, direction: Int) = swiped(h.bindingAdapterPosition, direction)
        }).attachToRecyclerView(grid)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(8), dp(2))
                addView(iconButton(R.drawable.ic_back, "Back") { finish() })
                addView(text(if (private) "🔒 ✨ Suggested" else "✨ Suggested", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP))
            if (private) {
                addView(MaterialSwitch(context).apply {
                    text = "🌙 Look through private videos at night"
                    textSize = 15f
                    setTextColor(color(R.color.text))
                    setPadding(dp(16), dp(4), dp(12), 0)
                    isChecked = night()
                    setOnCheckedChangeListener { _, on -> setNight(on); refresh() }
                    named("suggested:night")
                }, lp(MATCH, WRAP))
                nightLine = text("", 12f, R.color.muted).apply { setPadding(dp(16), 0, dp(16), dp(8)); named("suggested:nightline") }
                addView(nightLine, lp(MATCH, WRAP))
            }
            addView(text("Swipe right to keep one as a clip, left to turn it down.", 12f, R.color.muted).apply { setPadding(dp(16), 0, dp(16), dp(6)) }, lp(MATCH, WRAP))
            addView(FrameLayout(context).apply {
                addView(grid, flp(MATCH, MATCH))
                addView(empty, flp(MATCH, WRAP))
            }, lp(MATCH, 0, 1f))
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
        if (!::grid.isInitialized) return
        if (private && !guard.start()) return
        // A video hidden or clipped elsewhere meanwhile: its suggestions go from here too.
        Store.addListener(changed)
        val app = applicationContext
        // 🎭 The decoy session has no videos: none are read for it.
        val decoy = private && Privacy.decoy
        io.execute {
            val l = runCatching {
                if (decoy) emptyList()
                else if (private) VaultSuggestTask.videos(app).orEmpty()
                else if (MediaRepo.access(app) != MediaRepo.Access.NONE) MediaRepo.load(app) else emptyList()
            }.getOrDefault(emptyList())
            val n = if (!private) null else if (decoy) 0 to 0 else runCatching { VaultSuggestTask.progress(app) }.getOrNull()
            runOnUiThread { if (!isDestroyed) { library = l; looked = n; refresh() } }
        }
    }

    override fun onStop() {
        Store.removeListener(changed)
        super.onStop()
        if (private) guard.stop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::grid.isInitialized) (grid.layoutManager as GridLayoutManager).spanCount = columns()
    }

    private fun columns(): Int = resources.configuration.let { if (it.screenWidthDp > it.screenHeightDp) 2 else 1 }

    private fun night(): Boolean = if (Privacy.decoy) DecoyMemory.get(DECOY_NIGHT) else VaultSuggestTask.on(this)
    private fun setNight(on: Boolean) { if (Privacy.decoy) DecoyMemory.set(DECOY_NIGHT, on) else if (Privacy.unlocked) VaultSuggestTask.set(this, on) }

    internal fun refresh() {
        val open = !private || (Privacy.unlocked && !Privacy.decoy)
        val now = library?.takeIf { open }?.let { box.shown(this, it) }.orEmpty()
        nightLine?.text = "While the phone charges and isn't in use, VB Player looks for scene changes and suggests parts to keep as clips. " +
            "Everything stays on this phone and shows only here." +
            (looked?.takeIf { it.second > 0 }?.let { " Looked through ${it.first} of ${it.second} so far." } ?: "")
        empty.visibility = if (now.isEmpty()) View.VISIBLE else View.GONE
        empty.text = when {
            library == null -> "Looking…"
            private && !night() -> "Off. Turn it on above, then leave the phone charging overnight."
            private -> "Nothing suggested now.\n\nLeave the phone charging and locked overnight. What's found waits here, and the scene changes are marked when you open a video's clip tools."
            !SuggestGate.on(this) -> SuggestGate.offText()
            else -> "Nothing suggested now.\n\nVB Player looks at new videos while the phone charges and isn't in use, and suggests parts to keep as clips."
        }
        if (now == shown) return
        shown = now
        adapter.notifyDataSetChanged()
    }

    /** For tests: what the list shows now. */
    internal fun shownForTest(): List<SuggestItem> = shown

    internal fun swiped(position: Int, direction: Int) {
        val i = shown.getOrNull(position) ?: return
        if (direction == ItemTouchHelper.RIGHT) keep(listOf(i)) else reject(i)
    }

    private fun keep(items: List<SuggestItem>) {
        val kept: List<Pair<SuggestItem, Clip?>> = items.map { it to box.keep(this, it) }
        refresh()
        val n = kept.count { it.second != null }
        if (n > 0) grid.undoBar(if (n == 1) "✓ Kept as a clip" else "✓ $n kept as clips") {
            kept.forEach { (i, clip) -> if (clip != null) box.undo(this, i, clip) }
            refresh()
        }
    }

    private fun reject(i: SuggestItem) {
        box.reject(this, i)
        refresh()
        grid.undoBar(if (private) "✕ Rejected" else "✕ Rejected: fewer like this") { box.undo(this, i, null); refresh() }
    }

    private inner class Holder(val box: LinearLayout, val card: SuggestCard, val all: TextView) : RecyclerView.ViewHolder(box)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = SuggestCard(parent.context)
            val all = pill("") {}
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(12))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                addView(card, lp(MATCH, WRAP))
                addView(all, lp(MATCH, WRAP).apply { topMargin = dp(4) })
            }
            return Holder(box, card, all)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val i = shown[position]
            h.card.show(i, private)
            h.card.keep.setOnClickListener { keep(listOf(i)) }
            h.card.reject.setOnClickListener { reject(i) }
            val same = shown.filter { it.s.key == i.s.key }
            // Once per video, on its best one.
            h.all.visibility = if (same.size > 1 && same.first() == i) View.VISIBLE else View.GONE
            h.all.text = "✓ Keep all ${same.size} from this video"
            h.all.setOnClickListener { keep(shown.filter { it.s.key == i.s.key }) }
            h.card.named("suggested:card$position")
            h.card.keep.named("suggested:keep$position")
            h.card.reject.named("suggested:reject$position")
            h.all.named("suggested:all$position")
        }
    }

    companion object {
        private val DECOY_NIGHT = DecoyMemory.Slot("suggestVault", { false })

        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, SuggestedActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }
    }
}
