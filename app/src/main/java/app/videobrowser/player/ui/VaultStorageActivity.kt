package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VaultStorage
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
 * 💾 Private storage: how much room the private area takes on the phone (and how much is free),
 * by kind; the same video kept more than once, to delete the extra copies; and the videos, biggest
 * first, each with 🗑. In the private area only.
 */
class VaultStorageActivity : VBActivity() {
    private val guard = Privacy.Guard(this)
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var summary: VaultStorage.Summary? = null
    private var dupes: List<List<VaultStorage.Item>> = emptyList()
    private val actions by lazy { VideoActions(this, beforeSystemPrompt = { guard.expectReturn() }) { scan() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        actions // made now: it registers for Android's answers
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("💾 Private storage", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(24))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@VaultStorageActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        if (!guard.start()) return
        scan()
    }

    override fun onStop() {
        super.onStop()
        guard.stop()
    }

    /** Looked at afresh (in the background: it reads the files). */
    internal fun scan() {
        list.removeAllViews()
        list.addView(text("Looking…", 15f, R.color.muted).apply { setPadding(0, dp(30), 0, 0) })
        val app = applicationContext
        io.execute {
            val s = VaultStorage.scan(app)
            val d = VaultStorage.duplicates(s.items)
            main.post { if (!isDestroyed) { summary = s; dupes = d; paint() } }
        }
    }

    private fun heading(t: String) = list.addView(text(t, 13f, R.color.muted, bold = true).apply { setPadding(0, dp(18), 0, dp(6)) }, lp(MATCH, WRAP))

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(color(R.color.surface))
    }

    private fun paint() {
        val s = summary ?: return
        list.removeAllViews()
        val used = s.total
        list.addView(card().apply {
            addView(text("Uses ${Format.size(used).ifEmpty { "nothing" }} · ${Format.size(s.free)} free on the phone", 16f, R.color.text, bold = true).named("storage:total"))
            addView(ProgressBar(this@VaultStorageActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = if (used + s.free > 0) ((used * 1000) / (used + s.free)).toInt().coerceIn(if (used > 0) 5 else 0, 1000) else 0
            }, lp(MATCH, WRAP).apply { topMargin = dp(8); bottomMargin = dp(6) })
            for (k in VaultStorage.Kind.entries) {
                val n = s.count(k)
                if (n == 0) continue
                val what = if (k == VaultStorage.Kind.PICTURE) "$n" else "$n video${if (n == 1) "" else "s"}"
                addView(text("${k.label}: $what, ${Format.size(s.bytes(k))}", 14f, R.color.muted))
            }
            if (s.items.isEmpty()) addView(text("Nothing is kept privately yet.", 14f, R.color.muted))
        }, lp(MATCH, WRAP))

        if (dupes.isNotEmpty()) {
            heading("SAME VIDEO KEPT MORE THAN ONCE (${dupes.size})")
            dupes.forEachIndexed { i, g ->
                val extra = g.drop(1)
                list.addView(card().apply {
                    addView(text("${g.size} copies of “${g.first().ref!!.name}” · ${Format.size(g.first().bytes)} each", 15f, R.color.text))
                    addView(text("Keeping the first saved; the others free ${Format.size(extra.sumOf { it.bytes })}.", 13f, R.color.muted))
                    addView(pill("🗑 Delete ${extra.size} extra cop${if (extra.size == 1) "y" else "ies"}") {
                        // Their clips, history and timeline parts stay, with the copy kept.
                        actions.confirmDelete(extra.map { it.ref!! }, copiesOf = g.first().ref!!)
                    }.named("storage:dupe$i"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
                }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
            }
        }

        val videos = s.videos
        if (videos.isNotEmpty()) {
            heading("VIDEOS, BIGGEST FIRST")
            videos.forEachIndexed { i, it ->
                val r = it.ref!!
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(8), dp(6), dp(8))
                    setBackgroundColor(color(R.color.surface))
                    addView(LinearLayout(this@VaultStorageActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text(r.name, 14f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
                        addView(text("${Format.size(it.bytes)} · ${it.kind.label}", 12f, R.color.muted))
                    }, lp(0, WRAP, 1f))
                    addView(iconButton(R.drawable.ic_close, "Delete ${r.name}") { actions.confirmDelete(listOf(r)) }.named("storage:delete$i"))
                }, lp(MATCH, WRAP).apply { bottomMargin = dp(4) })
            }
        }
    }

    /** For tests: what was found. */
    internal fun summaryForTest() = summary
    internal fun duplicatesForTest() = dupes

    companion object {
        fun intent(context: Context) = Intent(context, VaultStorageActivity::class.java)
    }
}
