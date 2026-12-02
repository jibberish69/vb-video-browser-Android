package app.videobrowser.player.ui

import android.content.Context
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.named

/** ✏ A box to type a new name in, for a video, a clip or an edit. */
object Rename {
    /** Characters a file name can't have. */
    private val bad = Regex("[\\u0000-\\u001f/\\\\:*?\"<>|]")

    /** What's typed, tidied: no characters a file name can't have, no spaces or dots at the ends, not too long. */
    fun clean(typed: String): String = typed.replace(bad, " ").replace(Regex("\\s+"), " ").trim().trim('.').trim().take(120)

    /**
     * Shows the box with [current] in it, all selected. [onName] gets the tidied name; with
     * [allowEmpty] (a clip, which then shows its times) it may be empty, otherwise Save waits for one.
     */
    fun ask(context: Context, title: String, current: String, hint: String, allowEmpty: Boolean = false, onName: (String) -> Unit): AlertDialog {
        val box = EditText(context).apply {
            setText(current)
            setHint(hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(context.color(R.color.text))
            setHintTextColor(context.color(R.color.muted))
            selectAll()
            named("rename:box")
        }
        val frame = FrameLayout(context).apply {
            setPadding(context.dp(22), context.dp(8), context.dp(22), 0)
            addView(box)
        }
        lateinit var dialog: AlertDialog
        fun save(): Boolean {
            val name = clean(box.text.toString())
            if (name.isEmpty() && !allowEmpty) { box.error = "Type a name"; return false }
            dialog.dismiss()
            if (name != current) onName(name)
            return true
        }
        dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(frame)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        box.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { save(); true } else false }
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() } }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        PrivacyDialogs.protect(dialog, context)
        dialog.show()
        box.requestFocus()
        return dialog
    }

    /**
     * A video file's new name: [typed] with the file's own extension kept (or the one typed, if
     * it's a video's). Null if nothing usable was typed.
     */
    fun fileName(typed: String, old: String): String? {
        val base = clean(typed)
        if (base.isEmpty()) return null
        val oldExt = old.substringAfterLast('.', "").lowercase()
        val typedExt = base.substringAfterLast('.', "").lowercase()
        val videoExts = setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "ts", "avi")
        return when {
            typedExt in videoExts -> base
            oldExt.isNotEmpty() -> "$base.${old.substringAfterLast('.')}"
            else -> base
        }
    }

    /** The part of a file name to show in the box: without its extension. */
    fun baseName(name: String): String = if (name.contains('.')) name.substringBeforeLast('.') else name
}
