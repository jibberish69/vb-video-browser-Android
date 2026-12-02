package app.videobrowser.player.clips

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/** ✏ Typing a clip's start and end times (as 2:48.8), instead of setting them while it plays. */
object ClipTimes {
    /**
     * Asks for the start and end, filled in with [start] and [end] (−1: not set yet), for a video
     * [durationMs] long (0: not known). [onOk] gets them once they make sense; the box stays open
     * (saying what's wrong) until they do, or it's cancelled.
     */
    fun ask(context: Context, title: String, start: Long, end: Long, durationMs: Long, onOk: (Long, Long) -> Unit): AlertDialog {
        fun field(ms: Long, name: String) = EditText(context).apply {
            setText(if (ms >= 0) Format.exact(ms) else "")
            hint = "m:ss.sss"
            // The number keys, with : on them.
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            setSingleLine()
            textSize = 20f
            setSelectAllOnFocus(true)
            named("times:$name")
        }
        val startField = field(start, "start")
        val endField = field(end, "end")
        val problem = context.text("", 13f, R.color.accent).apply { named("times:problem") }
        val length = context.text("", 13f, R.color.muted)
        fun row(label: String, f: EditText) = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(context.text(label, 15f).apply { minWidth = dp(64) })
            addView(f, lp(0, WRAP, 1f))
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(row("Start", startField), lp(MATCH, WRAP))
            addView(row("End", endField), lp(MATCH, WRAP))
            addView(length, lp(MATCH, WRAP).apply { topMargin = dp(4) })
            addView(problem, lp(MATCH, WRAP))
            if (durationMs > 0) addView(context.text("The video is ${Format.exact(durationMs)} long. Type times like 2:48.834 or 1:02:03.5.", 12f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }
        fun check(): ClipPlan.Times = ClipPlan.readTimes(startField.text.toString(), endField.text.toString(), durationMs)
        fun showLength() {
            val t = check()
            length.text = if (t is ClipPlan.Times.Ok) "Length ${String.format(java.util.Locale.US, "%.1f s", (t.end - t.start) / 1000.0)}" else ""
        }
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { problem.text = ""; showLength() }
        }
        startField.addTextChangedListener(watcher)
        endField.addTextChangedListener(watcher)
        showLength()
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                when (val t = check()) {
                    is ClipPlan.Times.Ok -> { dialog.dismiss(); onOk(t.start, t.end) }
                    is ClipPlan.Times.Wrong -> problem.text = t.why
                }
            }
        }
        dialog.show()
        app.videobrowser.player.ui.PrivacyDialogs.protect(dialog, context)
        startField.requestFocus()
        return dialog
    }
}
