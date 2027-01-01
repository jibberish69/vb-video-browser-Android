package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.CleanupMath
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/**
 * 🧽 Free up space: the library's videos you've finished, haven't opened in months, or that are
 * simply the biggest. Tick the ones to go and delete them together; the other space savers
 * (kept twice, shrink, recently deleted) are one tap away.
 */
class CleanupActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private var videos: List<VideoRef>? = null
    private var kind = CleanupMath.Kind.WATCHED
    private val picked = HashSet<String>()
    private val actions = VideoActions(this) { gone ->
        val keys = gone.mapTo(HashSet()) { it.key }
        videos = videos?.filter { it.key !in keys }
        picked -= keys
        paint()
    }
    private val changed = { runOnUiThread { if (!isDestroyed) paint() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🧽 Free up space", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@CleanupActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        savedInstanceState?.getString("kind")?.let { k -> CleanupMath.Kind.values().firstOrNull { it.name == k }?.let { kind = it } }
        paint()
        val hidden = Prefs.hiddenFolders
        io.execute {
            // The library's own videos: not private ones, not left-out folders.
            val found = MediaRepo.load(this).filter { !Store.isPrivate(it.key) && it.folder !in hidden }
            runOnUiThread { if (!isDestroyed) { videos = found; paint() } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("kind", kind.name)
    }

    override fun onResume() {
        super.onResume()
        Secure.apply(this)
        Store.addListener(changed)
        paint()
    }

    override fun onPause() {
        Store.removeListener(changed)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun seen(v: VideoRef): CleanupMath.Seen? =
        Store.get(v.key)?.let { CleanupMath.Seen(it.views, it.pos, it.last, it.fav, it.clips.size, it.done) }

    private fun paint() {
        list.removeAllViews()
        // The other space savers.
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pill("👯 Kept twice") { startActivity(DuplicatesActivity.intent(this@CleanupActivity)) }.named("cleanup:twice"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill("🗜 Shrink") { startActivity(ShrinkActivity.intent(this@CleanupActivity)) }.named("cleanup:shrink"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill("🛩 Smaller copies") { startActivity(CacheCopiesActivity.intent(this@CleanupActivity)) }.named("cleanup:copies"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            if (Trash.supported()) addView(pill("🗑 Deleted") { startActivity(TrashActivity.intent(this@CleanupActivity)) }.named("cleanup:trash"))
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(10) })
        // Hidden since the list was made: never shown here (checked each time it's drawn).
        val all = videos?.filter { !Store.isPrivateNow(it) } ?: run { list.addView(text("⏳ Looking through your videos…", 15f, R.color.text)); return }
        list.addView(text("Your library: ${all.size} videos · ${Format.size(CleanupMath.total(all))}", 14f, R.color.text, bold = true).named("cleanup:total"),
            lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        if (Prefs.savedBytes > 0) list.addView(text("🧮 Freed so far by trimming and cutting: ${Format.size(Prefs.savedBytes)}", 13f, R.color.muted).named("cleanup:saved"), lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        val now = System.currentTimeMillis()
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            CleanupMath.Kind.values().forEach { k ->
                val n = CleanupMath.pick(all, ::seen, k, now).size
                addView(pill(if (k == CleanupMath.Kind.BIGGEST) k.label else "${k.label} ($n)", primary = k == kind) {
                    if (kind != k) { kind = k; picked.clear(); paint() }
                }.named("cleanup:kind:${k.name}"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }, lp(MATCH, WRAP))
        list.addView(text(kind.why, 13f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(4); bottomMargin = dp(8) })
        val vs = CleanupMath.pick(all, ::seen, kind, now)
        picked.retainAll(vs.mapTo(HashSet()) { it.key })
        if (vs.isEmpty()) { list.addView(text("Nothing here. 🎉", 15f, R.color.text).named("cleanup:none")); return }
        val chosen = vs.filter { it.key in picked }
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pill(if (chosen.size == vs.size) "☐ None" else "☑ All") {
                if (chosen.size == vs.size) picked.clear() else picked += vs.map { it.key }
                paint()
            }.named("cleanup:all"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pill(if (chosen.isEmpty()) "🗑 Tick videos to delete" else "🗑 Delete ${chosen.size} · frees ${Format.size(CleanupMath.total(chosen))}", primary = chosen.isNotEmpty()) {
                if (chosen.isNotEmpty()) actions.confirmDelete(chosen)
            }.apply { isEnabled = chosen.isNotEmpty() }.named("cleanup:delete"))
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        vs.forEachIndexed { i, v ->
            val s = seen(v)
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(10), dp(8))
                setBackgroundColor(color(R.color.surface))
                rounded(12)
                pressScale()
                val box = CheckBox(this@CleanupActivity).apply {
                    isChecked = v.key in picked
                    contentDescription = "Delete ${v.name}"
                    setOnClickListener { if (isChecked) picked += v.key else picked -= v.key; paint() }
                }.named("cleanup:tick$i")
                addView(box)
                addView(ImageView(this@CleanupActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(color(R.color.bg))
                    rounded(8)
                    ThumbLoader.load(this, v)
                }, lp(dp(72), dp(44)).apply { marginEnd = dp(10) })
                addView(LinearLayout(this@CleanupActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(v.name, 14f, R.color.text, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }.named("cleanup:name$i"))
                    val seenText = when {
                        s == null || s.views == 0 -> "never played"
                        s.pos > 0 -> "stopped at ${Format.dur(s.pos)}"
                        s.done > 0 -> "watched to the end"
                        else -> "played ${s.views}×"
                    }
                    addView(text("${Format.size(v.size)} · ${Format.dur(v.durationMs)} · $seenText" + (if ((s?.clips ?: 0) > 0) " · ✂ ${s!!.clips}" else "") + (if (s?.fav == true) " · ♥" else ""), 12f, R.color.muted))
                }, lp(0, WRAP, 1f))
                setOnClickListener { box.performClick() }
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
    }

    /** For tests: the videos looked through. */
    internal fun setVideosForTest(v: List<VideoRef>) { videos = v; paint() }

    companion object {
        fun intent(context: Context) = Intent(context, CleanupActivity::class.java)
    }
}
