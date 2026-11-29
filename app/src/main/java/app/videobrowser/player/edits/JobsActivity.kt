package app.videobrowser.player.edits

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * ⬇ Jobs: clips and edits being saved as video files. The one being made (how far, about how long
 * left), the ones waiting their turn, and how the recent ones went. Each can be cancelled; a
 * finished one plays from here. Private ones show without their names (except in the private area).
 */
class JobsActivity : app.videobrowser.player.ui.VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    /** ↩ Replace the original: deleted (to 🗑 Recently deleted) through Android's own question when needed. */
    private val actions = app.videobrowser.player.ui.VideoActions(this, beforeSystemPrompt = { if (isPrivate) guard.expectReturn() }) { gone ->
        val keys = gone.mapTo(HashSet()) { it.key }
        Exports.history().filter { it.original?.key in keys }.forEach { Exports.replaced += it.editId }
        paint()
    }
    private lateinit var list: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val changed = { paint() }
    // A video hidden while this shows: its jobs stop showing their names.
    private val storeChanged = { if (Exports.refreshPrivacy()) paint() }
    // The time left changes even between progress steps.
    private val tick = object : Runnable {
        override fun run() { if (Exports.current != null) paint(); main.postDelayed(this, 2000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else app.videobrowser.player.ui.Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text(if (isPrivate) "⬇ Private jobs" else "⬇ Jobs", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(24))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@JobsActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
            addView(app.videobrowser.player.ui.NavBar(this@JobsActivity, app.videobrowser.player.ui.NavBar.Tab.JOBS, private = isPrivate), lp(MATCH, WRAP))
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
        if (isPrivate && !guard.start()) return
        Exports.addListener(changed)
        Store.addListener(storeChanged)
        main.post(tick)
        paint()
    }

    override fun onStop() {
        super.onStop()
        Exports.removeListener(changed)
        Store.removeListener(storeChanged)
        main.removeCallbacks(tick)
        if (isPrivate) guard.stop()
    }

    /** A private job's name shows only in the private area. */
    private fun shown(name: String, private: Boolean) = if (private && !isPrivate) "🔒 A private video" else name

    private fun heading(s: String) = list.addView(text(s, 13f, R.color.muted, bold = true).apply { setPadding(0, dp(16), 0, dp(6)) }, lp(MATCH, WRAP))

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(color(R.color.surface))
    }

    private fun paint() {
        Exports.refreshPrivacy()
        list.removeAllViews()
        // 🎭 A decoy session: private jobs aren't there at all.
        val decoy = Privacy.decoy
        val now = Exports.current?.takeUnless { decoy && it.private }
        val waiting = Exports.waitingJobs().filterNot { decoy && it.private }
        val done = Exports.history().filterNot { decoy && it.private }
        if (now == null && waiting.isEmpty() && done.isEmpty()) {
            list.addView(text(
                "Nothing being saved.\n\nSave clips or an edit as a video file: ⬇ in the clip tools, the Clips tab's ⬇ Save as one video, or an edit's ⋯ → ⬇ Save as a video file. It shows here while it's made, with ⏹ Cancel.",
                15f, R.color.muted,
            ).apply { gravity = Gravity.CENTER; setPadding(dp(12), dp(40), dp(12), dp(12)) }, lp(MATCH, WRAP))
            return
        }
        if (now != null) {
            heading("SAVING NOW")
            list.addView(card().apply {
                addView(text((if (now.options.gif) "🖼 " else "⬇ ") + shown(now.name, now.private), 16f, R.color.text, bold = true))
                addView(ProgressBar(this@JobsActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    isIndeterminate = now.progress < 0
                    if (now.progress >= 0) progress = now.progress
                }, lp(MATCH, WRAP).apply { topMargin = dp(8) })
                addView(text(status(now), 13f, R.color.muted).apply { named("jobs:status") })
                addView(pill("⏹ Cancel") { confirmCancel(now.editId, shown(now.name, now.private)) }.named("jobs:cancel0"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
            }, lp(MATCH, WRAP))
        }
        if (waiting.isNotEmpty()) {
            heading("WAITING (${waiting.size})")
            waiting.forEachIndexed { i, j ->
                list.addView(card().apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(text("${i + 1}. " + shown(j.name, j.private), 15f, R.color.text), lp(0, WRAP, 1f))
                    addView(pill("✕ Cancel") { Exports.cancel(this@JobsActivity, j.editId) }.named("jobs:cancel${i + 1}"))
                }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
            }
        }
        if (now != null && waiting.isNotEmpty()) {
            list.addView(pill("⏹ Cancel all ${waiting.size + 1}") {
                AlertDialog.Builder(this)
                    .setMessage("Stop saving all ${waiting.size + 1}? The one being made is thrown away; the waiting ones won't start.")
                    .setPositiveButton("Cancel all") { _, _ -> Exports.cancelAll(this) }
                    .setNegativeButton("Keep going", null)
                    .show()
            }.named("jobs:cancelall"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        }
        if (done.isNotEmpty()) {
            heading("DONE")
            for (d in done) {
                list.addView(card().apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val (glyph, what) = when {
                        d.error == Exports.CANCELLED -> "⏹" to "Cancelled"
                        d.error != null -> "⚠" to "Didn't save: ${d.error}"
                        d.gif && d.private -> "🖼" to "GIF saved privately, in 📷 Pictures"
                        d.gif -> "🖼" to "GIF saved in Pictures/${app.videobrowser.player.player.Frames.FOLDER}"
                        d.private -> "✓" to "Saved privately, in 🔒 Private"
                        else -> "✓" to "Saved in Movies/${VideoFiles.FOLDER}"
                    }
                    addView(LinearLayout(this@JobsActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text("$glyph " + shown(d.name, d.private), 15f, R.color.text))
                        addView(text(what + " · " + ago(d.at), 13f, if (d.error != null && d.error != Exports.CANCELLED) R.color.accent else R.color.muted))
                        // 🗜 🔄 ✂ A new file of one video: the old one can go now.
                        val o = d.original
                        if (o != null && d.video != null && d.editId !in Exports.replaced && (!d.private || isPrivate)) {
                            addView(pill("↩ Replace the original") { actions.confirmDelete(listOf(o)) }.named("jobs:replace"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
                        }
                    }, lp(0, WRAP, 1f))
                    val v = d.video
                    // A private one plays only in the private area.
                    if (v != null && (!d.private || isPrivate)) {
                        addView(pill("▶ Play") {
                            startActivity(PlayerActivity.intent(this@JobsActivity, listOf(v)).apply { if (d.private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
                        })
                    }
                }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
            }
            list.addView(pill("Clear this list") { Exports.clearHistory() }.named("jobs:clear"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        }
    }

    private fun confirmCancel(editId: String, name: String) {
        AlertDialog.Builder(this)
            .setTitle("Stop saving “$name”?")
            .setMessage("What's made so far is thrown away. The clips and the edit stay; you can save it again later.")
            .setPositiveButton("⏹ Stop it") { _, _ -> Exports.cancel(this, editId) }
            .setNegativeButton("Keep going", null)
            .show()
    }

    private fun status(j: Exports.Job): String {
        if (j.progress < 0) return "Getting started…"
        val p = "${j.progress} %"
        val ran = SystemClock.elapsedRealtime() - j.startedAt
        if (j.progress < 3 || j.startedAt == 0L || ran < 5_000) return p
        val left = ran * (100 - j.progress) / j.progress
        val min = (left + 59_999) / 60_000
        return "$p · " + if (left < 60_000) "less than a minute left" else "about $min min left"
    }

    private fun ago(at: Long): String {
        val m = (System.currentTimeMillis() - at) / 60_000
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            else -> "${m / 60} h ago"
        }
    }

    companion object {
        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, JobsActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }
    }
}
