package app.videobrowser.tv

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** 🔲 One focusable card: a picture of [mid] at [atMs], a title and a line under it. */
data class Tile(val mid: String, val atMs: Long, val title: String, val meta: String, val open: () -> Unit)

/**
 * The cards of the Videos grid (as wide as a column) and the Clips row ([widthDp] wide each). The
 * focused card grows a little, so you can see where the remote is.
 */
class TileAdapter(private val widthDp: Int? = null, private val thumbs: () -> Thumbs?) : RecyclerView.Adapter<TileAdapter.Holder>() {
    var tiles: List<Tile> = emptyList()
        set(v) { field = v; notifyDataSetChanged() }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val name: TextView = v.findViewById(R.id.name)
        val meta: TextView = v.findViewById(R.id.meta)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false)
        widthDp?.let { v.layoutParams.width = (it * parent.resources.displayMetrics.density).toInt() }
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
        }
        return Holder(v)
    }

    override fun onBindViewHolder(h: Holder, position: Int) {
        val t = tiles[position]
        h.name.text = t.title
        h.meta.text = t.meta
        h.itemView.setOnClickListener { t.open() }
        val th = thumbs()
        if (th != null) th.into(h.thumb, t.mid, t.atMs) else h.thumb.setImageDrawable(null)
    }

    override fun getItemCount() = tiles.size
}
