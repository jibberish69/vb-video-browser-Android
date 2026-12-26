package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Playlist
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.player.WallOff
import app.videobrowser.player.util.*
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/**
 * ▦ The Wall tab: start the clip wall (shuffled or in order, how many at once, one category), and
 * every playlist as a wall of its clips, a grid of its videos side by side, or one after another.
 */
class WallActivity : VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private fun Intent.keepPrivate(): Intent = if (isPrivate) putExtra(PlayerActivity.EXTRA_PRIVATE, true) else this
    private lateinit var body: LinearLayout
    private val changed: () -> Unit = { if (::body.isInitialized) body.post { paint() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text(if (isPrivate) "🔒 Private wall" else "▦ Wall", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
            addView(iconButton(R.drawable.ic_help, "How the wall works") { Help.show(this@WallActivity, "wall", tutorials = !isPrivate) })
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@WallActivity).apply { addView(body); named("wall:scroll") }, lp(MATCH, 0, 1f))
            addView(NavBar(this@WallActivity, NavBar.Tab.WALL, private = isPrivate), lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
    }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
        Store.addListener(changed)
        paint()
    }

    override fun onStop() {
        super.onStop()
        Store.removeListener(changed)
        if (isPrivate) guard.stop()
    }

    private fun heading(s: String) = text(s, 15f, R.color.text, bold = true).also {
        body.addView(it, lp(MATCH, WRAP).apply { topMargin = dp(16); bottomMargin = dp(4) })
    }

    private fun row(vararg buttons: TextView) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEachIndexed { i, b -> addView(b, lp(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(6) }) }
    }.also { body.addView(it, lp(MATCH, WRAP).apply { topMargin = dp(4) }) }

    private fun paint() {
        body.removeAllViews()
        val (clips, off) = Store.allClips(private = isPrivate).partition { !it.clip.offWall }
        // ✂ The clip wall: every clip, or one category's.
        heading("✂ Clip wall · ${if (clips.size == 1) "1 clip" else "${clips.size} clips"}")
        row(
            pill("🔀 Shuffled", primary = true) { wall(inOrder = false) }.named("wall:shuffle"),
            pill("▶ In order") { wall(inOrder = true) }.named("wall:inorder"),
        )
        row(
            pill("▦ ${Prefs.wallTiles.coerceIn(1, TileMath.MAX_TILES)} at once") { chooseTiles() }.named("wall:tiles"),
            pill(if (Prefs.pairUpright) "📱📱 Upright pairs: on" else "📱📱 Upright pairs: off") {
                Prefs.pairUpright = !Prefs.pairUpright; paint()
            }.named("wall:pairs"),
        )
        val tags = clips.flatMap { it.clip.tags }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        if (tags.isNotEmpty()) {
            body.addView(text("🏷 One category", 13f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(10) })
            body.addView(ChipGroup(this).apply {
                tags.forEach { (t, n) ->
                    addView(Chip(this@WallActivity).apply {
                        text = "#$t ($n)"
                        setOnClickListener { wall(inOrder = false, tag = t) }
                        named("wall:tag:$t")
                    })
                }
            }, lp(MATCH, WRAP))
        } else if (clips.isEmpty()) {
            body.addView(text("No clips yet. In the player, tap ✂, set A and B, then save a clip.", 13f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }
        // ✕ Taken off with ⋯ or ▤ while the wall played.
        if (off.isNotEmpty()) row(pill("↩ Taken off the wall (${off.size}): put back…") {
            WallOff.show(this, isPrivate) { Store.setOffWall(listOf(it), false) }
        }.named("wall:takenoff"))
        // 📃 Playlists: each as a wall of its clips, a grid of its videos, or one after another.
        val lists = Store.playlists(private = isPrivate)
        heading("📃 Playlists")
        if (lists.isEmpty()) {
            body.addView(text("No playlists yet. In 🎞 Videos, long-press videos to pick them, then 📃 Add to a playlist.", 13f, R.color.muted), lp(MATCH, WRAP))
        }
        lists.forEachIndexed { i, p -> playlistCard(i, p) }
    }

    private fun playlistCard(i: Int, p: Playlist) {
        val videos = p.videos
        val clipCount = videos.sumOf { Store.wallClips(it.key).size }
        body.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.surface))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(text("📃 ${p.name}", 15f, R.color.text, bold = true), lp(MATCH, WRAP))
            addView(text(listOf(
                if (videos.size == 1) "1 video" else "${videos.size} videos",
                if (clipCount == 1) "1 clip" else "$clipCount clips",
            ).joinToString(" · "), 12f, R.color.muted), lp(MATCH, WRAP))
            addView(LinearLayout(this@WallActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                val bs = listOf(
                    pill(Prefs.wallTilesFor(p.id).let { n -> if (n > 0) "▦ Wall · $n" else "▦ Wall" }, primary = true) { playlistWall(p) }.named("wall:list$i:wall"),
                    pill("⊞ Grid") { grid(p) }.named("wall:list$i:grid"),
                    pill("▶") { play(p, shuffle = false) }.apply { contentDescription = "Play one after another" }.named("wall:list$i:play"),
                    pill("🔀") { play(p, shuffle = true) }.apply { contentDescription = "Play shuffled" }.named("wall:list$i:shuffle"),
                )
                bs.forEachIndexed { j, b -> addView(b, lp(if (j < 2) 0 else WRAP, WRAP, if (j < 2) 1f else 0f).apply { if (j > 0) marginStart = dp(6) }) }
            }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            named("wall:list$i")
        }, lp(MATCH, WRAP).apply { topMargin = dp(8) })
    }

    private fun wall(inOrder: Boolean, tag: String = "") =
        startActivity(PlayerActivity.wallIntent(this, Prefs.clipMinStarsNow, "", inOrder, tag).keepPrivate())

    /** ▦ The playlist's clips, on as many tiles as set, from its videos only. */
    private fun playlistWall(p: Playlist) {
        if (p.videos.none { Store.wallClips(it.key).isNotEmpty() }) {
            Toast.makeText(this, "No clips in “${p.name}” yet: ⊞ Grid plays its videos side by side instead", Toast.LENGTH_LONG).show()
            return
        }
        startActivity(PlayerActivity.wallIntent(this, Prefs.clipMinStarsNow, "", false).putExtra(PlayerActivity.EXTRA_PLAYLIST, p.id).keepPrivate())
    }

    /** ⊞ The playlist's videos side by side, as many as fit (each loops its clips when it has some). */
    private fun grid(p: Playlist) {
        if (p.videos.isEmpty()) { Toast.makeText(this, "Nothing in this playlist yet", Toast.LENGTH_SHORT).show(); return }
        val take = p.videos.take(TileMath.MAX_TILES)
        startActivity(PlayerActivity.intent(this, take).keepPrivate())
        if (p.videos.size > take.size) Toast.makeText(this, "The first ${take.size}: ${TileMath.MAX_TILES} videos is the most at once", Toast.LENGTH_LONG).show()
    }

    private fun play(p: Playlist, shuffle: Boolean) {
        if (p.videos.isEmpty()) { Toast.makeText(this, "Nothing in this playlist yet", Toast.LENGTH_SHORT).show(); return }
        startActivity(PlayerActivity.listIntent(this, if (shuffle) p.videos.shuffled() else p.videos, p.name).keepPrivate())
    }

    private fun chooseTiles() {
        val options = intArrayOf(1, 2, 3, 4, 6, 8, 9, 12)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Clips on the wall at once")
            .setItems(options.map { "$it" }.toTypedArray()) { _, i -> Prefs.wallTiles = options[i]; paint() }
            .show()
    }

    companion object {
        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, WallActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }
    }
}
