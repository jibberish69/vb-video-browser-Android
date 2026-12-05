package app.videobrowser.player.ui

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.player.TagMath
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/**
 * 🏷 Categories for a clip (or several): ⚡ the quick list first, one tap each, then the other tags
 * used so far, and a box for a new one (➕ adds it, and to the quick list too when ticked).
 */
object TagDialog {
    /**
     * [known]: the tags used so far; [ticked]: the ones that start ticked. [onDone] gets the tags
     * ticked and typed. [instant]: each tap is saved at once (one clip), and the button reads Done.
     */
    fun show(
        context: Context, title: String, known: List<String>, ticked: Set<String>,
        instant: Boolean = false, onDone: (Set<String>) -> Unit,
    ): AlertDialog {
        val chosen = LinkedHashSet(ticked)
        val chips = LinkedHashMap<String, Chip>()
        val quick = Prefs.quickTags.map { it.lowercase(java.util.Locale.ROOT) }.distinct()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(4), context.dp(20), 0)
        }
        fun group() = ChipGroup(context).apply { chipSpacingVertical = context.dp(2) }
        val quickGroup = group().named("tag:quick")
        val otherGroup = group().named("tag:others")
        fun chip(t: String, into: ChipGroup): Chip = chips.getOrPut(t) {
            Chip(context).apply {
                text = t
                isCheckable = true
                isChecked = t in chosen
                named("tag:$t")
                setOnCheckedChangeListener { _, on ->
                    if (on) chosen += t else chosen -= t
                    if (instant) onDone(LinkedHashSet(chosen))
                }
                into.addView(this)
            }
        }
        list.addView(context.text("⚡ Quick", 13f, R.color.muted), lp(MATCH, WRAP))
        quick.forEach { chip(it, quickGroup) }
        list.addView(quickGroup, lp(MATCH, WRAP))
        val others = (known + ticked).distinct().filter { it !in quick }
        val othersLabel = context.text("🏷 Your other tags", 13f, R.color.muted)
        list.addView(othersLabel, lp(MATCH, WRAP).apply { topMargin = context.dp(8) })
        others.forEach { chip(it, otherGroup) }
        list.addView(otherGroup, lp(MATCH, WRAP))
        fun paintOthers() {
            val v = if (otherGroup.childCount == 0) android.view.View.GONE else android.view.View.VISIBLE
            othersLabel.visibility = v; otherGroup.visibility = v
        }
        paintOthers()
        val typed = EditText(context).apply {
            hint = "Custom tag (commas for several)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(context.color(R.color.text))
            setHintTextColor(context.color(R.color.muted))
            named("tag:new")
        }
        val toQuick = CheckBox(context).apply {
            text = "⚡ Also add new ones to the quick list"
            isChecked = true
            setTextColor(context.color(R.color.text))
            named("tag:toQuick")
        }
        /** Typed tags become ticked chips (and quick ones when [toQuick] is on). */
        fun takeTyped() {
            val news = TagMath.parse(typed.text.toString())
            if (news.isEmpty()) return
            typed.setText("")
            if (toQuick.isChecked) {
                val now = Prefs.quickTags
                Prefs.quickTags = now + news.filter { n -> now.none { it.equals(n, ignoreCase = true) } }
            }
            news.forEach { t ->
                val c = chips[t] ?: chip(t, if (toQuick.isChecked) quickGroup else otherGroup)
                c.isChecked = true
                chosen += t
            }
            paintOthers()
            if (instant) onDone(LinkedHashSet(chosen))
        }
        val add = context.pill("➕ Add") { takeTyped() }.named("tag:add")
        typed.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { takeTyped(); true } else false }
        list.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(typed, lp(0, WRAP, 1f))
            addView(add, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP).apply { topMargin = context.dp(8) })
        list.addView(toQuick, lp(MATCH, WRAP))
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(list) })
            .setPositiveButton(if (instant) "Done" else "Save") { _, _ ->
                takeTyped()
                if (!instant) onDone(LinkedHashSet(chosen))
            }
            .setNeutralButton("✎ Quick list", null)
            .apply { if (!instant) setNegativeButton("Cancel", null) }
            .show()
        // ✎ The quick list's own editor; this dialog stays open and shows the new list after.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            editQuick(context) { now ->
                val keep = now.map { it.lowercase(java.util.Locale.ROOT) }
                quickGroup.removeAllViews(); otherGroup.removeAllViews(); chips.clear()
                keep.forEach { chip(it, quickGroup) }
                (known + chosen).distinct().filter { it !in keep }.forEach { chip(it, otherGroup) }
                paintOthers()
            }
        }
        return dialog
    }

    /** ✎ The quick list: one per line, in the order shown; Defaults puts the starting list back. */
    fun editQuick(context: Context, onSaved: (List<String>) -> Unit = {}) {
        val box = EditText(context).apply {
            setText(Prefs.quickTags.joinToString("\n"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6
            setTextColor(context.color(R.color.text))
            named("tag:quickEdit")
        }
        AlertDialog.Builder(context)
            .setTitle("✎ Quick list (one per line)")
            .setView(LinearLayout(context).apply {
                setPadding(context.dp(20), context.dp(4), context.dp(20), 0)
                addView(box, lp(MATCH, WRAP))
            })
            .setPositiveButton("Save") { _, _ ->
                Prefs.quickTags = box.text.split('\n').flatMap { TagMath.parse(it) }.distinct()
                onSaved(Prefs.quickTags)
            }
            .setNeutralButton("Defaults") { _, _ ->
                Prefs.quickTags = Prefs.DEFAULT_QUICK_TAGS
                onSaved(Prefs.quickTags)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
