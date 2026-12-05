package app.videobrowser.player.edits

import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.*
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.util.*

internal object TimelineCaptionEditor {
    fun time(ms: Long) = String.format(java.util.Locale.ROOT, "%d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000)

    fun duration(e: Edit) = EditRenderPlan.compile(e).durationMs

    fun read(lines: String, duration: Long): List<TimedCaption> = lines.lineSequence().filter { it.isNotBlank() }.mapIndexed { index, line ->
        val values = line.split('|', limit = 3).map(String::trim)
        val times = if (values.size == 3) ClipPlan.readTimes(values[0], values[1], 0) as? ClipPlan.Times.Ok else null
        require(times != null && times.end <= duration && values[2].length in 1..400 && index < 200) { "Check caption ${index + 1}. Enter start | end | text within the timeline." }
        TimedCaption(times.start, times.end, values[2])
    }.toList()

    fun show(c: Context, e: Edit, isCurrent: () -> Boolean, save: (TimelineLayers) -> String?) {
        val plan = EditRenderPlan.compile(e)
        val title = EditText(c).apply { hint = "Opening title"; setSingleLine(); setText(e.layers.title); named("fixed-caption:title") }
        val rows = ArrayList<Pair<CaptionInputRow, TimedCaption?>>()
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val error = c.text("", 13f, app.videobrowser.player.R.color.accent).named("fixed-caption:error")
        var nextRow = 0
        fun add(cue: TimedCaption?) {
            val position = nextRow++
            val dormant = cue?.let { CaptionClock.msToUs(it.startMs, "caption start") >= plan.totalUs } == true
            val partlyOutside = cue != null && !dormant && CaptionClock.msToUs(cue.endMs, "caption end") > plan.totalUs
            val label = "Caption ${position + 1}" + when { dormant -> " · dormant after timeline"; partlyOutside -> " · partly after timeline"; else -> "" }
            val row = CaptionInputRow(c, label, time(cue?.startMs ?: 0), time(cue?.endMs ?: minOf(1000, plan.totalUs / 1000)), cue?.text.orEmpty(),
                "fixed-caption:$position") { removed -> rows.removeAll { it.first === removed }; list.removeView(removed.view) }
            rows += row to cue
            list.addView(row.view)
        }
        e.layers.captions.forEach(::add)
        val form = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(c.text("Title · first three seconds")); addView(title)
            addView(c.text("Fixed on timeline", 16f, app.videobrowser.player.R.color.text, bold = true))
            addView(c.text("Times stay at the same output position when clips move, repeat or change speed. Timeline length ${time(plan.durationMs)}. Existing captions beyond its end stay stored; retain their times to keep them dormant.", 13f, app.videobrowser.player.R.color.muted))
            addView(list)
            addView(c.pill("Add fixed caption") {
                if (rows.size >= CaptionAuthoring.MAX_FIXED_CAPTIONS) error.text = "At most 200 fixed captions are supported."
                else add(null)
            }.named("fixed-caption:add"))
            addView(error)
        }
        val d = AlertDialog.Builder(c).setTitle("Title and captions").setView(ScrollView(c).apply { addView(form) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        // 🔒 Its own window: the timeline's screenshot block and panic gesture follow it.
        app.videobrowser.player.ui.PrivacyDialogs.protect(d, c)
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!isCurrent()) { d.dismiss(); return@setOnClickListener }
            if (title.text.toString() != e.layers.title && title.text.length > 120) {
                title.error = "Use at most 120 characters for a new title."
                return@setOnClickListener
            }
            val proposed = ArrayList<TimedCaption>()
            var invalid = false
            rows.forEach { (row, original) ->
                row.error.text = ""
                runCatching { CaptionEditorActions.fixed(row.start.text.toString(), row.end.text.toString(), row.text.text.toString(), original, plan) }
                    .onSuccess(proposed::add).onFailure { row.error.text = it.message; invalid = true }
            }
            if (!invalid) {
                val message = save(e.layers.copy(title = title.text.toString(), captions = immutableList(proposed)))
                if (message == null) d.dismiss() else error.text = message
            }
        }
    }
}
