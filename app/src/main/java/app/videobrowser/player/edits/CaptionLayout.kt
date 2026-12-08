package app.videobrowser.player.edits

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils

/** One layout policy for preview, MP4 rendering and the editor's overflow explanation. */
internal object CaptionLayout {
    fun layout(text: String, width: Int, height: Int, title: Boolean = false): StaticLayout? {
        if (text.isEmpty()) return null
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = minOf(width, height).coerceAtLeast(1) * if (title) .069f else .048f
            typeface = if (title) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, (width * .82f).toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
            .setMaxLines(if (title) 2 else 4).setEllipsize(TextUtils.TruncateAt.END).build()
    }

    fun diagnostic(plan: EditRenderPlan, schedule: CaptionSchedule, width: Int, height: Int): String? {
        require(schedule.plan === plan) { "Caption diagnostics must use the accepted plan" }
        // Text changes only at cue starts/ends. Evaluate each distinct active payload once.
        val seen = HashSet<String>()
        val boundaries = schedule.cues.flatMap { listOf(it.startUs, it.endUs) }.distinct().sorted()
        var overflow = false
        for (at in boundaries) {
            val text = schedule.activeAt(at).joinToString("\n") { it.text }
            if (!seen.add(text)) continue
            val block = layout(text, width, height) ?: continue
            if ((0 until block.lineCount).any { block.getEllipsisCount(it) > 0 } ||
                block.getLineEnd(block.lineCount - 1) < text.length) {
                overflow = true
                break
            }
        }
        val title = layout(plan.edit.layers.title, width, height, title = true)
        val titleOverflow = title != null && (0 until title.lineCount).any { title.getEllipsisCount(it) > 0 }
        return when {
            overflow && titleOverflow -> "Some captions exceed four lines and the title exceeds two lines at this output shape. They will be shortened visually; all saved text is retained. Preview before exporting."
            overflow -> "Some simultaneous captions exceed four lines at this output shape. They will be shortened visually; all saved text is retained. Preview before exporting."
            titleOverflow -> "The title exceeds two lines at this output shape. It will be shortened visually; all saved text is retained."
            else -> null
        }
    }
}
