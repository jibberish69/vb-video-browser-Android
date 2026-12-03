package app.videobrowser.player.edits

import android.content.Context
import android.text.InputFilter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.*
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.util.*

internal object TimelineCaptionEditor {
    fun time(ms: Long) = String.format(java.util.Locale.ROOT, "%d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000)

    fun duration(e: Edit) = if (e.blend && e.fadeMs > 0) EditPlan.blendTotal(e.parts.map(EditPlan::playMs), e.fadeMs) else EditPlan.totalMs(e.parts)

    fun read(lines: String, duration: Long): List<TimedCaption> = lines.lineSequence().filter { it.isNotBlank() }.mapIndexed { index, line ->
        val values = line.split('|', limit = 3).map(String::trim)
        val times = if (values.size == 3) ClipPlan.readTimes(values[0], values[1], 0) as? ClipPlan.Times.Ok else null
        require(times != null && times.end <= duration && values[2].length in 1..400 && index < 200) { "Check caption ${index + 1}. Enter start | end | text within the timeline." }
        TimedCaption(times.start, times.end, values[2])
    }.toList()

    fun show(c: Context, e: Edit, save: (TimelineLayers) -> Unit) {
        val title = EditText(c).apply { hint = "Opening title"; setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(120)); setText(e.layers.title) }
        val cues = EditText(c).apply {
            hint = "0:01.000 | 0:03.500 | Caption text"
            minLines = 3
            setText(e.layers.captions.joinToString("\n") { "${time(it.startMs)} | ${time(it.endMs)} | ${it.text}" })
        }
        val form = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(c.text("Title · first three seconds")); addView(title)
            addView(c.text("One caption per line. Enter start | end | text. Timeline length ${time(duration(e))}.")); addView(cues)
        }
        val d = AlertDialog.Builder(c).setTitle("Title and captions").setView(ScrollView(c).apply { addView(form) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        // 🔒 Its own window: the timeline's screenshot block and panic gesture follow it.
        app.videobrowser.player.ui.PrivacyDialogs.protect(d, c)
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching { read(cues.text.toString(), duration(e)) }.onSuccess {
                save(e.layers.copy(title = title.text.toString().trim(), captions = it)); d.dismiss()
            }.onFailure { cues.error = it.message }
        }
    }
}
