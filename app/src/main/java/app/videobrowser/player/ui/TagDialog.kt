package app.videobrowser.player.ui

import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.player.TagMath
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/** 🏷 Tick tags for a clip (or several), or type new ones. */
object TagDialog {
    /**
     * [known]: the tags used so far; [ticked]: the ones that start ticked. [onDone] gets the tags
     * ticked and typed.
     */
    fun show(context: Context, title: String, known: List<String>, ticked: Set<String>, onDone: (Set<String>) -> Unit): AlertDialog {
        val boxes = ArrayList<CheckBox>()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(4), context.dp(20), 0)
        }
        if (known.isEmpty()) list.addView(context.text("No tags yet: type some below, like goals, funny.", 13f, R.color.muted), lp(MATCH, WRAP))
        for (t in known) {
            val b = CheckBox(context).apply {
                text = "#$t"
                isChecked = t in ticked
                setTextColor(context.color(R.color.text))
                named("tag:$t")
            }
            boxes += b
            list.addView(b, lp(MATCH, WRAP))
        }
        val typed = EditText(context).apply {
            hint = "New tags, with commas between"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(context.color(R.color.text))
            setHintTextColor(context.color(R.color.muted))
            named("tag:new")
        }
        list.addView(typed, lp(MATCH, WRAP))
        return AlertDialog.Builder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(list) })
            .setPositiveButton("Save") { _, _ ->
                val chosen = known.filterIndexed { i, _ -> boxes[i].isChecked }.toSet() + TagMath.parse(typed.text.toString())
                onDone(chosen)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
