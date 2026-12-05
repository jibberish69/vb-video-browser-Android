package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.ExportStarter
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.ExportPlan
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
 * 🗜 Shrink big videos: the library's biggest videos, each with the smaller sizes worth making
 * (1080p or 720p at Standard, about how big). A smaller copy is made alongside; ↩ Replace the
 * original (here or in ⬇ Jobs) sends the big one to 🗑 Recently deleted.
 */
class ShrinkActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private var videos: List<VideoRef>? = null
    private val export = ExportStarter(this)
    private val actions = VideoActions(this) { gone ->
        val keys = gone.mapTo(HashSet()) { it.key }
        Exports.history().filter { it.original?.key in keys }.forEach { Exports.replaced += it.editId }
        videos = videos?.filter { it.key !in keys }
        paint()
    }
    private val changed = { runOnUiThread { if (!isDestroyed) paint() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🗜 Shrink big videos", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@ShrinkActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        paint()
        val hidden = Prefs.hiddenFolders
        io.execute {
            // The library's own videos (not private ones, not left-out folders), biggest first.
            val found = MediaRepo.load(this).filter { !Store.isPrivate(it.key) && it.folder !in hidden }
                .sortedByDescending { it.size }.filter { ExportPlan.shrinkChoices(it.width, it.height, it.size, it.durationMs).isNotEmpty() }.take(MAX)
            runOnUiThread { if (!isDestroyed) { videos = found; paint() } }
        }
    }

    override fun onResume() {
        super.onResume()
        Secure.apply(this)
        Exports.addListener(changed)
        Store.addListener(changed)
        paint()
    }

    override fun onPause() {
        Store.removeListener(changed)
        Exports.removeListener(changed)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun paint() {
        list.removeAllViews()
        list.addView(text("A smaller copy is made next to each video you pick (at Standard quality), with its clips, marks and history. Check it, then ↩ Replace the original: the big one waits 30 days in 🗑 Recently deleted.", 13f, R.color.muted),
            lp(MATCH, WRAP).apply { bottomMargin = dp(10) })
        // Hidden since the list was made: never shown here (checked each time it's drawn).
        val vs = videos?.filter { !Store.isPrivateNow(it) } ?: run { list.addView(text("⏳ Looking for big videos…", 15f, R.color.text)); return }
        if (vs.isEmpty()) { list.addView(text("No videos big enough to be worth shrinking.", 15f, R.color.text).named("shrink:none")); return }
        list.addView(text("Together ${Format.size(vs.sumOf { it.size })}", 14f, R.color.text, bold = true), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        vs.forEachIndexed { i, v ->
            val (w, h) = v.width to v.height
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundColor(color(R.color.surface))
                addView(text(v.name, 15f, R.color.text, bold = true).named("shrink:name$i"))
                addView(text("${Format.size(v.size)} · ${w}×$h · ${Format.dur(v.durationMs)}", 13f, R.color.muted))
                val job = (Exports.waitingJobs() + listOfNotNull(Exports.current)).firstOrNull { it.original?.key == v.key && it.made == Exports.Made.SHRINK }
                val done = Exports.history().firstOrNull { it.original?.key == v.key && it.made == Exports.Made.SHRINK && it.video != null && it.editId !in Exports.replaced }
                when {
                    job != null -> addView(text("⏳ Making the smaller copy…", 13f, R.color.text))
                    done != null -> {
                        addView(text("✓ Smaller copy saved: ${Format.size(done.video!!.size)}", 13f, R.color.text))
                        addView(pill("↩ Replace the original") {
                            if (app.videobrowser.player.edits.VideoFiles.stillThere(this@ShrinkActivity, done.video!!.uri)) actions.confirmDelete(listOf(v))
                            else {
                                Exports.replaced += done.editId
                                android.widget.Toast.makeText(this@ShrinkActivity, "The smaller copy isn't there any more, so the original stays.", android.widget.Toast.LENGTH_LONG).show()
                                paint()
                            }
                        }.named("shrink:replace$i"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
                    }
                    else -> addView(LinearLayout(this@ShrinkActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        ExportPlan.shrinkChoices(w, h, v.size, v.durationMs).forEach { (size, bytes) ->
                            addView(pill("${size}p · about ${Format.size(bytes)}") { shrink(v, size) }.named("shrink:$size:$i"),
                                lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                        }
                    }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
                }
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
    }

    internal fun shrink(v: VideoRef, size: Int) =
        export.saveFile(Exports.Made.SHRINK, "${Rename.baseName(v.name)} (${size}p)", v, EditPart(v, 0, v.durationMs.coerceAtLeast(1)), ExportPlan.Options(size, ExportPlan.STANDARD))

    /** For tests: the videos listed. */
    internal fun videosForTest() = videos

    companion object {
        /** At most this many of the biggest. */
        const val MAX = 40

        fun intent(context: Context) = Intent(context, ShrinkActivity::class.java)
    }
}
