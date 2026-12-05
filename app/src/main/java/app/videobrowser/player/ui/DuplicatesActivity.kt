package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Duplicates
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/**
 * 🧹 The same video kept more than once in the library (not the private area, which has its own
 * 💾 Private storage). Each group keeps one copy, the oldest unless another is tapped; the extra
 * copies are deleted with their clips, marks and history moved onto the copy kept.
 */
class DuplicatesActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var groups: List<List<VideoRef>>? = null
    /** For each group (by its first copy's address): the copy kept. */
    private val kept = HashMap<String, String>()
    private val actions by lazy { VideoActions(this) { scan() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this) // ⚙ Block screenshots everywhere
        actions // made now: it registers for Android's answers
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🧹 Videos kept twice", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(24))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@DuplicatesActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        scan()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    /** Looked for afresh (in the background: it reads the files). */
    internal fun scan() {
        groups = null
        list.removeAllViews()
        list.addView(text("Looking through your videos…", 15f, R.color.muted).apply { setPadding(0, dp(30), 0, 0) })
        val app = applicationContext
        io.execute {
            // The library's videos (never the private area's).
            val refs = MediaRepo.load(app).filterNot { Store.isPrivate(it.key) }
            val found = Duplicates.find(refs, { Duplicates.fingerprint(app, it) }, { Duplicates.wholeHash(app, it) })
            main.post { if (!isDestroyed) { groups = found; paint() } }
        }
    }

    private fun keptOf(g: List<VideoRef>): VideoRef = g.firstOrNull { it.uri == kept[g.first().uri] } ?: g.first()

    private fun paint() {
        // Hidden since they were found: never shown here; a group left with one video isn't a duplicate.
        val gs = groups?.map { g -> g.filter { !Store.isPrivateNow(it) } }?.filter { it.size > 1 } ?: return
        list.removeAllViews()
        if (gs.isEmpty()) {
            list.addView(text("No video is kept twice. 👍", 16f, R.color.text).apply { setPadding(0, dp(30), 0, 0) }.named("dupes:none"))
            return
        }
        val room = gs.sumOf { g -> g.first().size * (g.size - 1) }
        list.addView(text("${gs.size} video${if (gs.size == 1) "" else "s"} kept more than once · deleting the extra copies frees ${Format.size(room)}",
            15f, R.color.text, bold = true).apply { setPadding(0, dp(10), 0, dp(4)) }.named("dupes:total"))
        list.addView(text("Tap a copy to keep it instead. Clips, marks and history of the copies deleted move to the one kept.", 13f, R.color.muted))
        gs.forEachIndexed { i, g ->
            val keep = keptOf(g)
            val extra = g.filter { it.uri != keep.uri }
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setBackgroundColor(color(R.color.surface))
                addView(text("${g.size} copies of “${keep.name}” · ${Format.size(keep.size)} each", 15f, R.color.text))
                g.forEachIndexed { j, v ->
                    val isKept = v.uri == keep.uri
                    addView(text((if (isKept) "✓ Kept: " else "🗑 ") + "📁 ${v.folder.ifEmpty { "Phone" }} · ${Format.date(v.modified)}" +
                        if (v.name != keep.name) " · ${v.name}" else "", 13f, if (isKept) R.color.text else R.color.muted).apply {
                        setPadding(0, dp(6), 0, dp(6))
                        setOnClickListener { kept[g.first().uri] = v.uri; paint() }
                        named("dupes:copy$i.$j")
                    })
                }
                addView(pill("🗑 Delete ${extra.size} extra cop${if (extra.size == 1) "y" else "ies"}") {
                    actions.confirmDelete(extra, copiesOf = keep)
                }.named("dupes:delete$i"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
            }, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        }
    }

    /** For tests: what was found. */
    internal fun groupsForTest() = groups

    // 👣 A step-by-step guide showing goes on here.
    override fun onResume() {
        super.onResume()
        Secure.apply(this) // the setting may have changed meanwhile
        Walkthroughs.attach(this)
        Store.addListener(storeChanged)
        paint()
    }

    private val storeChanged = { runOnUiThread { if (!isDestroyed) paint() } }

    override fun onPause() {
        Store.removeListener(storeChanged)
        Walkthroughs.detach(this)
        super.onPause()
    }

    companion object {
        fun intent(context: Context) = Intent(context, DuplicatesActivity::class.java)
    }
}
