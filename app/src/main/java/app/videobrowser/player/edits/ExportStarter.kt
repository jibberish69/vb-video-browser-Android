package app.videobrowser.player.edits

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.Frames
import app.videobrowser.player.player.LookMath
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/**
 * ⬇ Save as a video file: says what will happen, asks Android for what it needs (storage on
 * Android 8 and 9, notifications on 13 and newer, once), and starts the export.
 * Make one while the screen is being created (it registers for permission answers).
 */
class ExportStarter(private val activity: AppCompatActivity, private val beforeSystemPrompt: () -> Unit = {}) {
    private var pending: Edit? = null
    private var pendingOptions = ExportPlan.Options()
    private var pendingBatch: List<String> = emptyList()
    private var pendingBatchPrivate = false

    init {
        // Android can recreate the screen while its permission prompt is up (turning the phone, say):
        // the edit waiting for the answer, and how it's to be saved, are kept with the screen's state.
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            // A second recreation can happen before the permission result consumes restored state.
            waiting()
            waitingJob()
            android.os.Bundle().apply {
                pending?.let {
                    putString("edit", it.id)
                    putInt("size", pendingOptions.size)
                    putInt("quality", pendingOptions.quality)
                    putBoolean("gif", pendingOptions.gif)
                    if (pendingBatch.isNotEmpty()) {
                        putStringArrayList("batch", ArrayList(pendingBatch))
                        putBoolean("batchPrivate", pendingBatchPrivate)
                    }
                }
                pendingJob?.let { putBundle("job", it.toBundle()) }
                // ✂ The rest of a series being trimmed: they follow the first, also after the screen is made again.
                if (after.isNotEmpty()) putParcelableArrayList("after", ArrayList(after.map { it.toBundle() }))
            }
        }
    }

    /**
     * 🧩 🗜 🔄 ✂ A grid or one-video file waiting for a permission answer: kept as data (not a
     * lambda) so it survives the screen being recreated, or VB Player being stopped meanwhile.
     */
    internal class PendingJob(
        val grid: Boolean, val name: String, val parts: List<EditPart>, val sound: Int, val private: Boolean,
        val made: Exports.Made? = null, val original: VideoRef? = null,
        val options: ExportPlan.Options = ExportPlan.Options(), val turn: Int = 0,
        /** ✂ The original is replaced as soon as the new file is saved. */
        val replace: Boolean = false,
    ) {
        fun toBundle() = android.os.Bundle().apply {
            putBoolean("grid", grid); putString("name", name); putInt("sound", sound); putBoolean("private", private)
            putString("made", made?.name); putInt("turn", turn); putBoolean("replace", replace)
            putInt("size", options.size); putInt("quality", options.quality); putBoolean("gif", options.gif)
            putParcelableArrayList("sourceParts", ArrayList(parts))
            putParcelable("original", original)
        }

        companion object {
            fun from(b: android.os.Bundle): PendingJob? = runCatching {
                val legacy = b.getString("parts")
                val (parts, original) = if (legacy != null) {
                    val all = Store.Codec.decodeLegacyStateParts(legacy, "pending")
                    if (b.getBoolean("hasOriginal")) all.dropLast(1) to all.last().video else all to null
                } else {
                    val parts = BundleCompat.getParcelableArrayList(b, "sourceParts", EditPart::class.java) ?: return null
                    parts to BundleCompat.getParcelable(b, "original", VideoRef::class.java)
                }
                PendingJob(
                    b.getBoolean("grid"), b.getString("name") ?: return null,
                    parts, b.getInt("sound"), b.getBoolean("private"),
                    b.getString("made")?.let { Exports.Made.valueOf(it) }, original,
                    ExportPlan.Options(b.getInt("size", 1080), b.getInt("quality", ExportPlan.SOURCE), b.getBoolean("gif")), b.getInt("turn"), b.getBoolean("replace"),
                )
            }.getOrNull()
        }
    }

    private var pendingJob: PendingJob? = null
    private var restoredJob = false

    /** The grid or file waiting for a permission answer, also after the screen was recreated. */
    private fun waitingJob(): PendingJob? {
        if (pendingJob == null && !restoredJob) {
            restoredJob = true
            pendingJob = runCatching {
                restoredState()?.getBundle("job")?.let { PendingJob.from(it) }
            }.getOrNull()
            @Suppress("DEPRECATION")
            if (pendingJob != null && after.isEmpty()) after = runCatching {
                restoredState()?.getParcelableArrayList<android.os.Bundle>("after")?.mapNotNull { PendingJob.from(it) }
            }.getOrNull().orEmpty()
        }
        return pendingJob
    }

    /** ✂ Jobs that start right after the one waiting for a permission answer. */
    private var after: List<PendingJob> = emptyList()

    private fun start(j: PendingJob) {
        pendingJob = null
        val more = after
        after = emptyList()
        if (more.isNotEmpty()) {
            (listOf(j) + more).forEach { Exports.startFile(activity, it.made ?: return, it.name, it.original ?: return, it.parts, it.options, it.turn, it.replace) }
            if (j.made == Exports.Made.SPLIT) Toast.makeText(activity, "Saving ${more.size + 1} separate files. See Jobs for progress.", Toast.LENGTH_LONG).show()
            else Toast.makeText(activity, "✂ Trimming ${more.size + 1} videos, one after another. Each takes its original's place when it's done (⬇ Jobs shows how it's going).", Toast.LENGTH_LONG).show()
            return
        }
        if (j.grid) {
            Exports.startGrid(activity, j.name, j.parts, j.sound, j.private)
            Toast.makeText(activity, "Saving “${j.name}”: ${j.parts.size} videos side by side. ⬇ Jobs (and the notification) shows how it's going.", Toast.LENGTH_LONG).show()
        } else {
            Exports.startFile(activity, j.made ?: return, j.name, j.original ?: return, j.parts, j.options, j.turn, j.replace)
            Toast.makeText(activity, if (j.replace) "✂ Making “${j.name}”. It takes the original's place when it's done (⬇ Jobs shows how it's going)."
                else "Making “${j.name}”. ⬇ Jobs shows how it's going, then ↩ Replace the original if you like.", Toast.LENGTH_LONG).show()
        }
    }

    /** The edit waiting for a permission answer, also after the screen was recreated. */
    private var restored: android.os.Bundle? = null
    private var consumed = false

    /** What the screen kept before it was recreated (read once; both the edit and the job are in it). */
    private fun restoredState(): android.os.Bundle? {
        if (!consumed) {
            consumed = true
            restored = runCatching { activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY) }.getOrNull()
        }
        return restored
    }

    private fun waiting(): Edit? = pending ?: runCatching {
        restoredState()?.let { b ->
            pendingBatch = b.getStringArrayList("batch").orEmpty()
            pendingBatchPrivate = b.getBoolean("batchPrivate")
            val first = if (pendingBatch.isNotEmpty()) EditLibrary.accessible(pendingBatch, pendingBatchPrivate).firstOrNull()
                else b.getString("edit")?.let { Store.edit(it) }
            first?.also {
                pendingOptions = ExportPlan.Options(b.getInt("size", 1080), b.getInt("quality", ExportPlan.SOURCE), b.getBoolean("gif"))
            }
        }
    }.getOrNull()?.also { pending = it }

    private val askStorage = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val job = waitingJob()
        val e = if (job == null) waiting() ?: return@registerForActivityResult else null
        if (!ok) {
            pendingJob = null
            pending = null
            pendingBatch = emptyList()
            Toast.makeText(activity, "VB Player needs the storage permission to save videos in Movies", Toast.LENGTH_LONG).show()
        } else if (job != null) askNotifications { start(job) } else askNotifications { go(e!!) }
    }

    private val askNotify = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Either way: without notifications it still runs, and 🎬 My edits shows how it's going.
        waitingJob()?.let { start(it); return@registerForActivityResult }
        waiting()?.let { go(it) }
    }

    /** 🧩 Saves [parts] side by side as one video, with [sound]'s sound, after any permission it needs. */
    fun saveGrid(name: String, parts: List<EditPart>, sound: Int, private: Boolean) =
        queue(PendingJob(true, name, parts, sound, private))

    /** 🗜 🔄 ✂ Makes a new file of one video ([Exports.startFile]), after any permission it needs. */
    fun saveFile(made: Exports.Made, name: String, original: VideoRef, part: EditPart,
                 options: ExportPlan.Options = ExportPlan.Options(), turn: Int = 0) =
        queue(PendingJob(false, name, listOf(part), 0, Store.isPrivateNow(original), made, original, options, turn))

    /** ✂ A new file of [parts] of one video, one after another. [replace]: it takes the original's place once saved. */
    fun saveFileParts(made: Exports.Made, name: String, original: VideoRef, parts: List<EditPart>, replace: Boolean) =
        queue(PendingJob(false, name, parts, 0, Store.isPrivateNow(original), made, original, replace = replace))

    internal fun split(original: VideoRef, parts: List<EditPart>) {
        val jobs = parts.mapIndexed { i, part ->
            val label = original.name.substringBeforeLast('.') + " - " + (i + 1).toString().padStart(2, '0')
            PendingJob(false, label, listOf(part), 0, Store.isPrivateNow(original), Exports.Made.SPLIT, original)
        }
        if (jobs.size >= 2) queue(jobs.first(), jobs.drop(1))
    }

    /** ✂ Several videos at once, each a new file of its parts that replaces its original: one after another in ⬇ Jobs. */
    fun saveFilesParts(jobs: List<Triple<VideoRef, String, List<EditPart>>>, made: Exports.Made) {
        val all = jobs.map { (v, name, parts) -> PendingJob(false, name, parts, 0, Store.isPrivateNow(v), made, v, replace = true) }
        if (all.isEmpty()) return
        // The first goes through any permission question; the rest follow it.
        queue(all.first(), all.drop(1))
    }

    /** Starts [job] and [more] after any storage or notification permission prompt. */
    private fun queue(job: PendingJob, more: List<PendingJob> = emptyList()) {
        // 🖥 A file is made from files on the phone.
        Exports.onlyOnPc((listOf(job) + more).flatMap { it.parts })?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show(); return }
        pendingJob = job
        restoredJob = true
        after = more
        val private = job.private
        val begin = { start(job) }
        val needsStorage = !private && Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needsStorage) {
            beforeSystemPrompt()
            askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            askNotifications(begin)
        }
    }

    /**
     * Asks how to save it (a video at a size and quality, or a 🖼 GIF of a short one), with about
     * how big the file will be. [unsaved]: made just for this (clips saved as a video); kept in
     * 🎬 Edits only once Save is pressed. ⬇ Same as source is chosen every time unless changed.
     */
    fun ask(e: Edit, unsaved: Boolean = false): AlertDialog = ask(e, unsaved, emptyList(), false)

    /** One quality/preset choice, then one independent MP4 job per currently accessible edit. */
    internal fun askMany(edits: List<Edit>, privateScreen: Boolean): AlertDialog? {
        val current = EditLibrary.accessible(edits.map { it.id }, privateScreen)
        if (current.isEmpty()) return null
        return ask(current.first(), false, current.map { it.id }, privateScreen)
    }

    private fun ask(e: Edit, unsaved: Boolean, batchIds: List<String>, batchPrivate: Boolean): AlertDialog {
        val private = Store.isPrivateEdit(e)
        val batch = batchIds.isNotEmpty()
        // 🖥 A part's video is only on the PC: it plays, but nothing can be saved from it.
        val sources = if (batch) EditLibrary.accessible(batchIds, batchPrivate).flatMap { it.parts } else e.parts
        Exports.onlyOnPc(sources)?.let { why ->
            return app.videobrowser.player.ui.PrivacyDialogs.protect(AlertDialog.Builder(activity)
                .setTitle("🖥 Only on your PC").setMessage(why).setPositiveButton("Close", null).create(), activity).also { it.show() }
        }
        val videoMs = if (batch) EditLibrary.accessible(batchIds, batchPrivate).sumOf(EditLibrary::duration) else EditLibrary.duration(e)
        // GifMaker currently plays parts consecutively; it does not render overlapping blends.
        val gifMs = EditPlan.totalMs(e.parts)
        val canGif = !batch && !e.hasLayers && gifMs <= ExportPlan.MAX_GIF_MS
        var o = ExportPlan.Options(Prefs.exportSize.takeIf { s -> ExportPlan.sizes.any { it.first == s } } ?: 1080, ExportPlan.SOURCE)
        // 🎵 Cut to its song, so always made anew: "Same as source" isn't offered. Among other edits it is, as those
        // keep their quality (a reel among them is made anew all the same: ExportService never copies one with music).
        val reel = if (batch) EditLibrary.accessible(batchIds, batchPrivate).let { l -> l.isNotEmpty() && l.all(app.videobrowser.player.reel.ReelMath::isReel) } else app.videobrowser.player.reel.ReelMath.isReel(e)
        if (reel) o = o.copy(quality = ExportPlan.STANDARD)
        // Whether it can be copied as it is: worked out from the files in the background.
        var copy: Copier.Plan? = null
        val c = activity
        val first = e.parts.first().video
        val shown = LookMath.shownSize(first.width, first.height, Store.look(first.key))
        val estimate = c.text("", 14f, R.color.text, bold = true).named("export:estimate")
        val about = c.text("", 13f, R.color.muted).named("export:about")
        val sizeLabel = c.text("Picture size", 13f, R.color.muted, bold = true)
        val sizeRow = ChipGroup(c).apply { isSingleSelection = true; isSelectionRequired = true }
        val qualityRow = ChipGroup(c).apply { isSingleSelection = true; isSelectionRequired = true }
        val kindRow = ChipGroup(c).apply { isSingleSelection = true; isSelectionRequired = true }
        val presets = listOf(
            "Original" to ExportPlan.Options(0, ExportPlan.SOURCE),
            "Share 480p" to ExportPlan.Options(480, ExportPlan.SMALL),
            "Phone 720p" to ExportPlan.Options(720, ExportPlan.STANDARD),
            "High 1080p" to ExportPlan.Options(1080, ExportPlan.HIGH),
        ).filterNot { reel && it.second.quality == ExportPlan.SOURCE }
        val presetRow = ChipGroup(c)
        fun source() = !o.gif && o.quality == ExportPlan.SOURCE
        fun paint() {
            val total = if (o.gif) gifMs else videoMs
            // Same as source keeps the videos' own size: nothing to choose.
            val sizes = if (o.gif || source()) View.GONE else View.VISIBLE
            sizeLabel.visibility = sizes
            sizeRow.visibility = sizes
            (0 until qualityRow.childCount).map { qualityRow.getChildAt(it) as Chip }.forEach { chip ->
                if (chip.tag == ExportPlan.SOURCE) chip.isEnabled = !o.gif
                chip.isChecked = chip.tag == o.quality
            }
            for (i in 0 until sizeRow.childCount) (sizeRow.getChildAt(i) as Chip).isChecked = ExportPlan.sizes[i].first == o.size
            for (i in 0 until kindRow.childCount) (kindRow.getChildAt(i) as Chip).isChecked = (i == 1) == o.gif
            val (w, h) = ExportPlan.outputSize(shown.first, shown.second, o)
            val bytes = if (source()) ExportPlan.copyBytes(e.parts).takeIf { it > 0 } ?: ExportPlan.estimateBytes(total, w, h, o)
            else ExportPlan.estimateBytes(total, w, h, o)
            estimate.text = if (batch) "${batchIds.size} separate videos · ${Format.dur(total)} total playback"
                else "About ${Format.size(bytes)} · " + (if (source()) "as filmed" else "$w×$h") + " · ${Format.dur(total)}"
            val where = when {
                o.gif && private -> "It stays private: kept in the private area's 📷 Pictures."
                o.gif -> "It's saved in Pictures/${Frames.FOLDER}, where the gallery and apps like WhatsApp see it."
                private -> "It stays private: kept inside VB Player and shown only in the private area (uninstalling VB Player deletes it; ↗ Share or save there copies it elsewhere)."
                else -> "It's saved in Movies/${VideoFiles.FOLDER} on the phone, where the library, the gallery and apps like Google Drive see it."
            }
            val parts = if (e.parts.size == 1) "its part" else "its ${e.parts.size} parts"
            val what = if (batch) "A separate MP4 file for each selected edit, in the order shown. The same preset is used for every file; each keeps its own aspect ratio. "
            else if (o.gif) "A GIF from $parts: a silent picture that loops (${ExportPlan.gifFrames(total, o.quality)} pictures). "
            else "A new MP4 video from $parts, with its sound. "
            val how = when {
                batch -> "\n\nEach edit is checked again before it is queued. Already queued edits are skipped. Source-quality copying is checked per file and may require re-encoding. See Jobs for progress."
                e.hasLayers -> "\n\nThe MP4 includes the timeline title, captions and music you selected."
                !source() -> "\n\nIt can take a few minutes and some battery. You can use other apps meanwhile; ⬇ Jobs and a notification show how it's going."
                copy == null -> "\n\n⏳ Checking whether it can be copied as it is…"
                copy?.ok != true -> "\n\nIt can't be copied as it is (${copy?.why}), so it's made anew at the videos' own size and quality. That takes longer: ⬇ Jobs and a notification show how it's going."
                e.parts.size == 1 -> "\n\n⚡ Copied as it is, without making the picture anew: quick, and exactly as good as the video. It starts where you chose."
                else -> "\n\n⚡ Copied as it is, without making the picture anew: quick, and exactly as good as the videos. A video can only be cut at a keyframe, so each part starts at the one at or before your start" +
                    ExportPlan.shiftSaid(copy!!.shiftMs).let { if (it.isEmpty()) ": here, that's where you chose." else ": up to $it earlier here. Pick another quality for exact starts." }
            }
            about.text = what + where + (if (unsaved) " It's also kept in 🎬 Edits as “${e.name}”, to play or change." else "") +
                (if (batch || e.hasLayers) "" else if (!canGif) "\n\n🖼 A GIF is for short moments, up to ${Format.dur(ExportPlan.MAX_GIF_MS)}: this GIF would play for ${Format.dur(gifMs)}." else "") + how
        }
        fun chip(row: ChipGroup, label: String, name: String, on: Boolean, enabled: Boolean = true, key: Int? = null, pick: () -> Unit) =
            row.addView(Chip(c).apply {
                text = label
                isCheckable = true
                isChecked = on
                isEnabled = enabled
                tag = key
                named(name)
                setOnClickListener { pick(); paint() }
            })
        chip(kindRow, "🎞 Video (MP4)", "export:video", true) { o = o.copy(gif = false) }
        // A GIF is always made anew (small): it can't be the same as the videos.
        chip(kindRow, "🖼 GIF", "export:gif", false, enabled = canGif) {
            o = o.copy(gif = true, quality = if (o.quality == ExportPlan.SOURCE) ExportPlan.STANDARD else o.quality)
        }
        ExportPlan.sizes.forEach { (s, label) -> chip(sizeRow, label, "export:size$s", s == o.size) { o = o.copy(size = s) } }
        ExportPlan.qualities.filterNot { reel && it.first == ExportPlan.SOURCE }.forEach { (q, label) ->
            chip(qualityRow, if (q == ExportPlan.SOURCE) "⚡ $label" else label, "export:q$q", q == o.quality, key = q) { o = o.copy(quality = q) }
        }
        presets.forEach { (label, options) ->
            presetRow.addView(Chip(c).apply {
                text = label
                setOnClickListener { o = options; paint() }
            })
        }
        paint()
        val body = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(22), c.dp(6), c.dp(22), 0)
            addView(c.text("Export presets", 13f, R.color.muted, bold = true))
            addView(presetRow, lp(MATCH, WRAP))
            addView(kindRow, lp(MATCH, WRAP))
            addView(c.text("Quality", 13f, R.color.muted, bold = true), lp(MATCH, WRAP).apply { topMargin = c.dp(6) })
            addView(qualityRow, lp(MATCH, WRAP))
            addView(sizeLabel, lp(MATCH, WRAP).apply { topMargin = c.dp(6) })
            addView(sizeRow, lp(MATCH, WRAP))
            addView(estimate, lp(MATCH, WRAP).apply { topMargin = c.dp(10) })
            addView(about, lp(MATCH, WRAP).apply { topMargin = c.dp(6) })
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (batch) "⬇ Save ${batchIds.size} edits" else "⬇ Save “${e.name}”")
            .setView(ScrollView(c).apply { addView(body) })
            .setPositiveButton("Save") { _, _ ->
                // A size picked is remembered for next time another quality is chosen; Same as source stays the default.
                if (!o.gif && o.quality != ExportPlan.SOURCE) Prefs.exportSize = o.size
                if (batch) {
                    val current = EditLibrary.accessible(batchIds, batchPrivate)
                    if (current.isNotEmpty()) {
                        pendingBatch = current.map { it.id }
                        pendingBatchPrivate = batchPrivate
                        askStorage(current.first(), batchPrivate, o.copy(gif = false))
                    }
                } else {
                    pendingBatch = emptyList()
                    askStorage(if (unsaved) (EditSaves.save(activity, e) ?: return@setPositiveButton) else e, private, o)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        app.videobrowser.player.ui.PrivacyDialogs.protect(dialog, activity)
        val app = activity.applicationContext
        Thread {
            if (batch || e.hasLayers) return@Thread
            val plan = runCatching { Copier.plan(app, e.parts, e.fadeMs) }.getOrElse { Copier.Plan(emptyList(), false, 0, "a video in it can't be read") }
            activity.runOnUiThread {
                copy = plan
                if (dialog.isShowing) paint()
            }
        }.start()
        return dialog
    }

    private fun askStorage(e: Edit, private: Boolean, options: ExportPlan.Options) {
        pending = e
        pendingOptions = options
        val needsStorage = !private && Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needsStorage) {
            beforeSystemPrompt()
            askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            askNotifications { go(e) }
        }
    }

    private fun askNotifications(then: () -> Unit) {
        val prefs = activity.getSharedPreferences("prefs", 0)
        val needs = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean(ASKED_NOTIFY, false)
        if (needs) {
            prefs.edit().putBoolean(ASKED_NOTIFY, true).apply()
            beforeSystemPrompt()
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            then()
        }
    }

    private fun go(e: Edit) {
        pending = null
        val ids = pendingBatch
        val private = pendingBatchPrivate
        pendingBatch = emptyList()
        restored?.remove("edit")
        restored?.remove("batch")
        if (ids.isNotEmpty()) {
            val current = EditLibrary.accessible(ids, private).filter { Exports.job(it.id) == null }
            val queued = current.count { Exports.start(activity, it, pendingOptions.copy(gif = false)) }
            if (queued > 0) Toast.makeText(activity, "Queued $queued separate videos. See Jobs for progress.", Toast.LENGTH_LONG).show()
            return
        }
        // The saved edit as it is now (the screen may have shown an older copy).
        val now = Store.edit(e.id) ?: e
        val o = pendingOptions
        if (!Exports.start(activity, now, o)) return
        Toast.makeText(activity, "Saving “${now.name}” as a ${if (o.gif) "GIF" else "video"}. ⬇ Jobs (and the notification) shows how it's going, with Cancel.", Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val ASKED_NOTIFY = "askedNotifyForExports"
        const val STATE_KEY = "vbplayer.exportStarter"
    }
}
