package app.videobrowser.player.edits

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private val actions = app.videobrowser.player.ui.VideoActions(this, beforeSystemPrompt = { if (isPrivate) guard.expectReturn() }, onVaultChanged = { paint() }) { gone ->
        val keys = gone.mapTo(HashSet()) { it.key }
        Exports.history().filter { it.original?.key in keys }.forEach { Exports.replaced += it.editId }
        paint()
    }
    @Suppress("unused") private val autoReplace = AutoReplace(this, actions, { isPrivate })
    private lateinit var list: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val changed = { paint() }
    // A video hidden while this shows: its jobs stop showing their names.
    private val storeChanged = { if (Exports.refreshPrivacy()) paint() }
    // The time left changes even between progress steps.
    private val tick = object : Runnable {
        override fun run() {
            val now = Exports.current
            // ▶ While a preview plays, only the progress moves (a whole repaint would restart its picture).
            if (now != null) { if (previewJob == null) paint() else { nowBar?.let { b -> if (now.progress >= 0) { b.isIndeterminate = false; b.progress = now.progress } }; nowStatus?.text = status(now) } }
            main.postDelayed(this, 2000)
        }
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
        stopPreview()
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

    /** Whether this job's name and parts may show here (a private one only in the private area). */
    private fun canSee(j: Exports.Job) = !j.private || isPrivate

    /** Jobs whose list of parts is open (tap the timeline to open or close it). */
    private val opened = HashSet<String>()

    /** ▶ The job being previewed (its parts played in turn, in its card), and which of its parts (-1: all). */
    private var previewJob: String? = null
    private var previewPart = -1
    private var jobPreview: ClipPreview? = null
    private var nowBar: ProgressBar? = null
    private var nowStatus: android.widget.TextView? = null

    /** PC videos given a new link here, used for later previews too (a job keeps the links it was given). */
    private val renewedLinks = HashMap<String, app.videobrowser.player.data.VideoRef>()
    /** Which preview was asked for last: a renewed link arriving late only plays if it's still that one. */
    private var previewGen = 0

    private fun preview(j: Exports.Job, part: Int = -1) {
        val all = Exports.partsOf(j)
        if (!canSee(j) || all.isEmpty()) return
        previewJob = j.editId
        previewPart = part
        val gen = ++previewGen
        val v = jobPreview ?: ClipPreview(this).apply { named("jobs:preview") }.also { jobPreview = it }
        // As the job will make it: the framing accepted when it was queued, or for a job made from a file
        // (no snapshot: shrink, trim, cut, split) the videos' saved framing, which it applies too. A GIF is made as the source is.
        val looks = if (j.options.gif) null else j.render?.looks ?: ClipPreview.currentLooks(all)
        val asked = (if (part in all.indices) listOf(all[part]) else all)
            .map { p -> renewedLinks[p.video.key]?.takeIf { p.video.isRemote && it.uri != p.video.uri }?.let { p.copy(video = it) } ?: p }
        val pc = app.videobrowser.player.pc.PcBrowser
        val stale = pc.isSignedIn(this) && asked.any { it.video.isRemote && pc.stale(this, it.video) }
        if (!stale) { v.playParts(asked, looks); paint(); return }
        // A PC video whose link ran out gets a new one first, off the main thread.
        val ctx = applicationContext
        Thread {
            val fresh = runCatching { app.videobrowser.player.pc.PcLinks.renewParts(ctx, asked) }.getOrDefault(asked)
            runOnUiThread {
                fresh.zip(asked).forEach { (f, a) -> if (f.video.uri != a.video.uri) renewedLinks[f.video.key] = f.video }
                if (gen != previewGen || isDestroyed || isFinishing || previewJob != j.editId) return@runOnUiThread
                v.playParts(fresh, looks)
            }
        }.apply { isDaemon = true; name = "vb-job-preview-link" }.start()
        paint()
    }

    private fun stopPreview() {
        previewGen++
        previewJob = null
        previewPart = -1
        jobPreview?.release()
        (jobPreview?.parent as? ViewGroup)?.removeView(jobPreview)
    }

    internal fun previewJobForTest() = previewJob

    /**
     * 🧩 What [j] is made of, as a strip: one block per part, as long as it plays, with how many
     * parts and how long in all. Tap it for the list of parts. A private job outside the private
     * area shows 🔓 instead, which opens the private area's ⬇ Jobs.
     */
    private fun timeline(box: LinearLayout, j: Exports.Job, row: Int) {
        if (!canSee(j)) {
            if (!Privacy.decoy) box.addView(pill("🔓 Show its name and timeline") {
                app.videobrowser.player.ui.Unlock.open(this) { startActivity(intent(this, private = true)); finish() }
            }.named("jobs:unlock$row"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
            return
        }
        val parts = Exports.partsOf(j)
        if (parts.isEmpty()) return
        val grid = j.grid != null
        val lengths = parts.map { app.videobrowser.player.player.EditPlan.playMs(it).coerceAtLeast(1) }
        val total = if (grid) lengths.min() else lengths.sum()
        val strip = LinearLayout(this).apply {
            orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            named("jobs:timeline$row")
            setOnClickListener { if (!opened.remove(j.editId)) opened += j.editId; paint() }
            parts.forEachIndexed { k, p ->
                // 🖼 Each part as a picture of where it starts, as wide as it plays.
                addView(android.widget.ImageView(this@JobsActivity).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(color(if (k % 2 == 0) R.color.accent else R.color.muted))
                    if (k < MAX_PICTURES) app.videobrowser.player.ui.ThumbLoader.load(this, p.video, p.start)
                }, if (grid) lp(MATCH, dp(5)).apply { bottomMargin = dp(2) } else lp(0, dp(36), lengths[k].toFloat()).apply { if (k > 0) marginStart = dp(2) })
            }
        }
        box.addView(strip, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        val what = when {
            grid -> "${parts.size} videos side by side · ${app.videobrowser.player.util.Format.dur(total)}"
            parts.size == 1 -> "1 part · ${app.videobrowser.player.util.Format.dur(total)}"
            else -> "${parts.size} parts · ${app.videobrowser.player.util.Format.dur(total)} in all"
        }
        val open = j.editId in opened
        box.addView(text(what + if (open) "  ▲" else "  ▼ tap for the parts", 12f, R.color.muted).apply {
            setOnClickListener { strip.performClick() }
        }.named("jobs:summary$row"), lp(MATCH, WRAP).apply { topMargin = dp(2) })
        // ▶ Play the job's parts in order here in its card.
        val showing = previewJob == j.editId
        box.addView(pill(if (showing) "⏹ Stop the preview" else if (grid) "▶ Preview (each video in turn)" else "▶ Preview parts") {
            if (showing) { stopPreview(); paint() } else preview(j)
        }.named("jobs:preview$row"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
        if (showing) jobPreview?.let { v ->
            (v.parent as? ViewGroup)?.removeView(v)
            box.addView(v, lp(MATCH, minOf(resources.displayMetrics.widthPixels * 9 / 16, dp(200))).apply { topMargin = dp(4) })
            if (previewPart >= 0) box.addView(text("Part ${previewPart + 1} of ${parts.size}", 12f, R.color.muted), lp(MATCH, WRAP))
        }
        if (open) parts.forEachIndexed { k, p ->
            val speed = if (p.speed != 1f) " · ${p.speed}×" else ""
            box.addView(text("▶ ${k + 1}. ${p.video.name}  ${app.videobrowser.player.util.Format.dur(p.start)}–${app.videobrowser.player.util.Format.dur(p.end)} (${app.videobrowser.player.util.Format.dur(lengths[k])})$speed", 13f, R.color.text).apply {
                contentDescription = "Preview part ${k + 1}"
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener { preview(j, k) }
            }.named("jobs:part$row:$k"), lp(MATCH, WRAP))
        }
    }

    /** ✏ 🔒 🔓 🗑 What can be done with a saved file, rename first. */
    internal fun fileMenu(d: Exports.Done, file: app.videobrowser.player.data.VideoRef, anchor: View) =
        android.widget.PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "✏ Rename…")
            if (VideoFiles.isPrivateFile(this@JobsActivity, file.uri)) menu.add(0, 2, 1, "🔓 Move to the phone's gallery (Movies)…")
            else if (!d.private) menu.add(0, 3, 1, "🔒 Move into the private area…")
            // ↗ Only a video in the phone's gallery, never a private one.
            val shareable = !d.private && !isPrivate && file.uri.startsWith("content://media/") && !app.videobrowser.player.data.Store.isPrivateNow(file)
            if (shareable) menu.add(0, 5, 1, "↗ Share…")
            menu.add(0, 4, 2, "🗑 Delete…")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    5 -> runCatching {
                        startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("video/*")
                            .putExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri.parse(file.uri)).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share “${file.name}”"))
                    }
                    1 -> actions.rename(file)
                    2 -> actions.confirmPutBack(listOf(file))
                    3 -> actions.confirmHide(listOf(file)) { paint() }
                    4 -> actions.confirmDelete(listOf(file))
                }
                true
            }
            show()
        }

    /** ✏ A new name for the file [j] saves (while it waits, or while it's being made). */
    internal fun rename(j: Exports.Job): AlertDialog {
        val field = android.widget.EditText(this).apply {
            setText(j.name)
            setSelection(0, j.name.length)
            isSingleLine = true
            named("jobs:renameField")
        }
        val box = android.widget.FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) }
        return AlertDialog.Builder(this)
            .setTitle("✏ Name the saved file")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                if (!Exports.rename(j.editId, field.text.toString())) {
                    android.widget.Toast.makeText(this, "Not renamed: it's saved already, or the name was empty", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("✕ Cancel this save") { _, _ ->
                if (Exports.current?.editId == j.editId) confirmCancel(j.editId, j.name) else Exports.cancel(this, j.editId)
            }
            .setNegativeButton("Keep", null)
            .create()
            // Its name can be a private one: kept out of screenshots, and the panic touch works over it.
            .also { app.videobrowser.player.ui.PrivacyDialogs.protect(it, this); it.show() }
    }

    private fun paint() {
        Exports.refreshPrivacy()
        list.removeAllViews()
        // 🎭 A decoy session: private jobs aren't there at all.
        val decoy = Privacy.decoy
        val now = Exports.current?.takeUnless { decoy && it.private }
        val waiting = Exports.waitingJobs().filterNot { decoy && it.private }
        val done = Exports.history().filterNot { decoy && it.private }
        // ▶ A preview stops once its job is made, cancelled or can't be seen here.
        previewJob?.let { id -> if (listOfNotNull(now).plus(waiting).none { it.editId == id && canSee(it) }) stopPreview() }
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
                    nowBar = this
                }, lp(MATCH, WRAP).apply { topMargin = dp(8) })
                addView(text(status(now), 13f, R.color.muted).apply { named("jobs:status"); nowStatus = this })
                timeline(this, now, 0)
                addView(LinearLayout(this@JobsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(pill("⏹ Cancel") { confirmCancel(now.editId, shown(now.name, now.private)) }.named("jobs:cancel0"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                    if (canSee(now) && !now.named) addView(pill("✏ Rename") { rename(now) }.named("jobs:rename0"))
                }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            }, lp(MATCH, WRAP))
        }
        if (waiting.isNotEmpty()) {
            heading(if (Exports.paused) "WAITING (${waiting.size}) · PAUSED" else "WAITING (${waiting.size})")
            list.addView(pill(if (Exports.paused) "▶ Resume the queue" else "⏸ Pause the queue", primary = Exports.paused) {
                if (Exports.paused) Exports.resume(this) else Exports.pause()
            }.named("jobs:pause"), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
            waiting.forEachIndexed { i, j ->
                list.addView(card().apply {
                    addView(LinearLayout(this@JobsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(text("${i + 1}. " + shown(j.name, j.private), 15f, R.color.text).named("jobs:name${i + 1}"), lp(0, WRAP, 1f))
                        if (i > 0 && canSee(j)) addView(pill("⬆") { Exports.moveUp(j.editId, isPrivate) }
                            .apply { contentDescription = "Make this one sooner" }.named("jobs:up${i + 1}"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                        if (canSee(j)) addView(pill("✏") { rename(j) }.named("jobs:rename${i + 1}"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                        addView(pill("✕ Cancel") { Exports.cancel(this@JobsActivity, j.editId) }.named("jobs:cancel${i + 1}"))
                    }, lp(MATCH, WRAP))
                    if (i > 0 && canSee(j)) addView(pill("Save next") { Exports.saveNext(j.editId, isPrivate) }.named("jobs:next${i + 1}"))
                    timeline(this, j, i + 1)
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
            list.addView(text("Hold a saved video to rename it or move it.", 12f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(4) })
            for ((k, d) in done.withIndex()) {
                list.addView(card().apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    // ✏ 🔒 Hold a saved file: rename it (first), move it, or delete it.
                    val file = d.video
                    if (file != null && !d.gif && (!d.private || isPrivate)) {
                        setOnLongClickListener { v -> fileMenu(d, file, v); true }
                        named("jobs:done$k")
                    }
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
                            addView(pill("↩ Replace the original") { replace(d, o) }.named("jobs:replace"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
                        }
                        // ✂ Watch it and mark what to take out (kept with it until applied).
                        val f = d.video
                        if (f != null && !d.gif && (!d.private || isPrivate)) {
                            val marked = Store.removals(f.key).size
                            addView(pill(if (marked > 0) "✂ $marked part${if (marked == 1) "" else "s"} marked to remove" else "✂ Mark parts to remove") {
                                startActivity(PlayerActivity.intent(this@JobsActivity, listOf(f)).putExtra(PlayerActivity.EXTRA_MARK_REMOVE, true)
                                    .apply { if (d.private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
                            }.named("jobs:remove$k"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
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
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(pill("Clear this list") { Exports.clearHistory() }.named("jobs:clear"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                if (done.any { it.error != null }) addView(pill("🧹 Only the cancelled and failed") { Exports.clearUnsaved() }.named("jobs:clearUnsaved"))
            }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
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
        /** At most this many part pictures per job (the rest stay plain blocks). */
        private const val MAX_PICTURES = 24

        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, JobsActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }
    }

    /** ↩ Deletes the video [d] was made from, but only while the new file is still there. */
    private fun replace(d: Exports.Done, original: app.videobrowser.player.data.VideoRef) {
        val made = d.video ?: return
        if (!VideoFiles.stillThere(this, made.uri)) {
            Exports.replaced += d.editId
            android.widget.Toast.makeText(this, "“${made.name}” isn't there any more, so the original stays.", android.widget.Toast.LENGTH_LONG).show()
            paint()
            return
        }
        actions.confirmDelete(listOf(original))
    }
}
