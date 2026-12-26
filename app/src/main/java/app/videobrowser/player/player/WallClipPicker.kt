package app.videobrowser.player.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * ▤ The clip wall's clips, to pick what one tile plays: each with its picture, a search over names
 * and #tags on top. [clips] is asked again whenever something changes, so what's hidden or deleted
 * meanwhile (from the library beside it, say) leaves the list at once. [playing]: on the wall now
 * (marked ▶). ✕ on a clip takes it off the wall ([onTakeOff]), and the list stays open for more.
 * [stays]: picking one doesn't close the list either.
 */
class WallClipPicker(
    private val context: Context, private val clips: () -> List<ClipRef>, playing: List<ClipRef>,
    private val title: String = "▤ Pick a clip for this tile", private val stays: Boolean = false,
    onTakeOff: ((ClipRef) -> Unit)? = null, onPick: (ClipRef) -> Unit,
) {
    private lateinit var dialog: AlertDialog
    private val list = Clips(playing.map { keyOf(it) }.toSet(), onTakeOff) { if (!stays) dialog.dismiss(); onPick(it) }
    private var words = emptyList<String>()
    private val none = context.text("No clips with that", 14f, R.color.muted).apply {
        setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        visibility = View.GONE
    }

    fun show(): AlertDialog {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(4), context.dp(12), 0)
            if (clips().size > SEARCH_FROM) addView(EditText(context).apply {
                hint = "Search names and #tags"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setSingleLine()
                named("wallpick:search")
                doAfterTextChanged { t -> words = wordsOf(t?.toString().orEmpty()); refresh() }
            }, lp(MATCH, WRAP))
            addView(none, lp(MATCH, WRAP))
            addView(RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context)
                adapter = list
                named("wallpick:list")
            }, lp(MATCH, WRAP))
        }
        dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(if (stays) "Done" else "Cancel", null)
            .create()
        PrivacyDialogs.protect(dialog, context)
        list.submit(clips())
        dialog.show()
        // (The store may tell of a change on another thread.)
        val main = Handler(Looper.getMainLooper())
        val follow: () -> Unit = { main.post { refresh() } }
        Store.addListener(follow)
        dialog.setOnDismissListener { Store.removeListener(follow) }
        return dialog
    }

    fun close() { if (dialog.isShowing) dialog.dismiss() }

    /** The list as it is now; with no clip left to pick, it closes. */
    fun refresh() {
        if (!dialog.isShowing) return
        val all = clips()
        if (all.isEmpty()) { dialog.dismiss(); return }
        val found = all.filter { it.matches(words) }
        list.submit(found)
        none.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
    }

    private class Row(val box: LinearLayout, val image: ImageView, val title: TextView, val info: TextView, val off: ImageView) : RecyclerView.ViewHolder(box)

    private class Clips(private val playing: Set<String>, private val onTakeOff: ((ClipRef) -> Unit)?, private val onPick: (ClipRef) -> Unit) : RecyclerView.Adapter<Row>() {
        private var shown: List<ClipRef> = emptyList()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(clips: List<ClipRef>) { if (clips != shown) { shown = clips; notifyDataSetChanged() } }

        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            val c = parent.context
            val image = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(android.graphics.Color.BLACK) }
            val title = c.text("", 15f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            val info = c.text("", 12f, R.color.muted).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            val off = c.iconButton(R.drawable.ic_close, "Take this clip off the wall") {}
            off.visibility = if (onTakeOff != null) View.VISIBLE else View.GONE
            val box = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, c.dp(6), 0, c.dp(6))
                val tv = android.util.TypedValue()
                c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                addView(image, lp(c.dp(96), c.dp(54)))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title, lp(MATCH, WRAP))
                    addView(info, lp(MATCH, WRAP))
                }, lp(0, WRAP, 1f).apply { marginStart = c.dp(12) })
                addView(off)
            }
            box.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            return Row(box, image, title, info, off)
        }

        override fun onBindViewHolder(h: Row, position: Int) {
            val c = shown[position]
            h.title.text = (if (keyOf(c) in playing) "▶ " else "") + ClipNames.shown(c.video, c.clip)
            h.info.text = listOf(
                c.video.name,
                "${Format.dur(c.clip.start)}–${Format.dur(c.clip.end)}",
                if (Prefs.clipStars && c.clip.rating > 0) Format.stars(c.clip.rating) else "",
                c.clip.tags.joinToString(" ") { "#$it" },
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            ThumbLoader.load(h.image, c.video, c.clip.start)
            h.box.setOnClickListener { onPick(c) }
            h.off.setOnClickListener { onTakeOff?.invoke(c) }
            h.off.named("wallpick:off$position")
            h.box.named("wallpick:$position")
        }
    }

    companion object {
        /** More clips than this: a search shows. */
        private const val SEARCH_FROM = 6

        private fun keyOf(c: ClipRef) = c.video.key + "|" + c.clip.id

        /** What was typed, word by word. */
        fun wordsOf(typed: String): List<String> = typed.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }
}

/** ↩ The clips taken off the wall, to put back: a tap on one brings it back, and the list goes on without it. */
object WallOff {
    fun clips(private: Boolean): List<ClipRef> = Store.allClips(private = private).filter { it.clip.offWall }

    fun show(context: Context, private: Boolean, clips: () -> List<ClipRef> = { clips(private) }, putBack: (ClipRef) -> Unit): AlertDialog? {
        if (clips().isEmpty()) return null
        return WallClipPicker(context, clips, emptyList(), title = "↩ Tap a clip to put it back on the wall", stays = true, onPick = putBack).show()
    }
}

/** Every one of [words] is in the clip's name, its video's, or its tags ("#goals": only the tag). */
internal fun ClipRef.matches(words: List<String>): Boolean = words.all { w ->
    (!w.startsWith("#") && (w in video.name.lowercase() || w in clip.name.lowercase())) || TagMath.matches(clip.tags, w)
}
