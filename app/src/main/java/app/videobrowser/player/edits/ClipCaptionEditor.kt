package app.videobrowser.player.edits

import android.content.Context
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Edit
import app.videobrowser.player.player.TimelineMath
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.util.*

/** Row inputs keep cue identity and full authored coordinates separate from displayed visibility. */
internal class CaptionInputRow(
    c: Context,
    label: String,
    startValue: String,
    endValue: String,
    textValue: String,
    tag: String,
    remove: (CaptionInputRow) -> Unit,
) {
    val start = EditText(c).apply { setSingleLine(); setText(startValue); hint = "Start"; contentDescription = "$label start"; named("$tag:start") }
    val end = EditText(c).apply { setSingleLine(); setText(endValue); hint = "End"; contentDescription = "$label end"; named("$tag:end") }
    val text = EditText(c).apply { minLines = 2; setText(textValue); hint = "Caption text"; contentDescription = "$label text"; named("$tag:text") }
    val error = c.text("", 12f, R.color.accent).named("$tag:error")
    val view = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, c.dp(10), 0, c.dp(10))
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(c.text(label, 13f, R.color.muted), lp(0, WRAP, 1f))
            addView(c.barButton("Remove", "Remove $label") { remove(this@CaptionInputRow) }.named("$tag:remove"))
        })
        addView(LinearLayout(c).apply {
            addView(start, lp(0, WRAP, 1f)); addView(end, lp(0, WRAP, 1f))
        })
        addView(text); addView(error)
    }
}

internal object ClipCaptionEditor {
    fun show(
        c: Context,
        edit: Edit,
        blockIndex: Int,
        isCurrent: () -> Boolean,
        save: (List<CaptionEditorActions.Draft>) -> String?,
    ) {
        val blocks = TimelineMath.blocks(edit.parts)
        val block = blocks.getOrNull(blockIndex) ?: return
        val part = block.part
        val plan = EditRenderPlan.compile(edit)
        val partIndex = blocks.take(blockIndex).sumOf { it.repeat }
        val outputMs = plan.spans[partIndex].durationUs.let { it / 1000 + if (it % 1000 > 0) 1 else 0 }
        val rows = ArrayList<Pair<CaptionInputRow, String?>>()
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val error = c.text("", 13f, R.color.accent).named("clip-caption:error")
        var nextRow = 0
        fun add(previousId: String?, a: Long, b: Long, text: String) {
            val position = nextRow++
            val outside = b <= part.start || a >= part.end
            val partial = !outside && (a < part.start || b > part.end)
            val label = "Caption ${position + 1}" + when { outside -> " · dormant outside trim"; partial -> " · partly outside trim"; else -> "" }
            val row = CaptionInputRow(c, label, CaptionEditorActions.signedTime(a - part.start), CaptionEditorActions.signedTime(b - part.start), text,
                "clip-caption:$position") { removed -> rows.removeAll { it.first === removed }; list.removeView(removed.view) }
            rows += row to previousId
            list.addView(row.view)
        }
        part.clipCaptions.forEach { add(it.id, it.sourceStartMs, it.sourceEndMs, it.text) }
        val form = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(20), c.dp(8), c.dp(20), 0)
            addView(c.text("Follow clip", 16f, R.color.text, bold = true))
            addView(c.text("Clip time before speed; applies to every play.\nApplies to all ${block.repeat} ${if (block.repeat == 1) "play" else "plays"} of clip ${blockIndex + 1}.\nSource ${TimelineCaptionEditor.time(part.start)} to ${TimelineCaptionEditor.time(part.end)}. Each play lasts ${TimelineCaptionEditor.time(outputMs)} at ${Format.speed(part.speed)}.", 13f, R.color.muted))
            addView(c.text("Enter offsets from this clip's start. Negative offsets refer to earlier source moments. Captions outside the trim are retained and return if the trim is extended. Changing one split child's caption leaves the other child's caption intact.", 13f, R.color.muted))
            addView(list)
            addView(c.pill("Add Follow clip caption") {
                if (rows.size >= CaptionAuthoring.MAX_CLIP_CAPTIONS_PER_PART) error.text = "At most 200 captions can belong to one clip."
                else add(null, part.start, minOf(part.end, part.start + 1000), "")
            }.named("clip-caption:add"))
            addView(error)
        }
        val dialog = AlertDialog.Builder(c).setTitle("Captions for clip ${blockIndex + 1}")
            .setView(ScrollView(c).apply { addView(form) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        PrivacyDialogs.protect(dialog, c)
        dialog.show()
        // Install immediately after the buttons exist. A posted OnShow callback must not leave
        // the default dismiss-only Save action active for an immediate accessibility click.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!isCurrent()) { dialog.dismiss(); return@setOnClickListener }
            val proposed = ArrayList<CaptionEditorActions.Draft>()
            var invalid = false
            rows.forEach { (row, oldId) ->
                row.error.text = ""
                runCatching { CaptionEditorActions.draft(part, oldId, row.start.text.toString(), row.end.text.toString(), row.text.text.toString()) }
                    .onSuccess(proposed::add).onFailure { row.error.text = it.message; invalid = true }
            }
            if (!invalid) {
                val message = save(proposed)
                if (message == null) dialog.dismiss() else error.text = message
            }
        }
    }
}
