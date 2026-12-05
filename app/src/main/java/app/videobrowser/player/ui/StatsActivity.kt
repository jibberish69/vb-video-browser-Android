package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.StatsMath
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * 📊 How much you watch: today, the last seven days (a bar each), in all, the videos and folders
 * watched most, and what you've saved. Ordinary videos only: the private area's never show here.
 */
class StatsActivity : VBActivity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this) // ⚙ Block screenshots everywhere
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("📊 Watch stats", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@StatsActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        paint()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(color(R.color.surface))
    }

    private fun heading(t: String) = list.addView(text(t, 13f, R.color.muted, bold = true).apply { setPadding(0, dp(18), 0, dp(6)) })

    internal fun paint() {
        list.removeAllViews()
        val now = System.currentTimeMillis()
        val week = StatsMath.lastDays(Store.dayTotals(), now)
        val records = Store.all(private = false)
        val total = records.sumOf { it.playMs }
        if (Prefs.incognito) list.addView(text("🕶 Incognito is on: nothing watched now is counted.", 13f, R.color.muted).apply { setPadding(0, dp(10), 0, 0) })
        list.addView(card().apply {
            addView(text("Today: ${StatsMath.said(week.last().second)}", 18f, R.color.text, bold = true).named("stats:today"))
            addView(text("Last 7 days: ${StatsMath.said(week.sumOf { it.second })} · In all: ${StatsMath.said(total)}", 14f, R.color.muted).named("stats:week"))
            // A bar for each of the last seven days, today on the right.
            val most = week.maxOf { it.second }.coerceAtLeast(1)
            val dayName = java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault())
            val parse = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            addView(LinearLayout(this@StatsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(0, dp(12), 0, 0)
                for ((d, ms) in week) addView(LinearLayout(this@StatsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                    addView(View(this@StatsActivity).apply {
                        setBackgroundColor(color(R.color.accent))
                        contentDescription = "${runCatching { dayName.format(parse.parse(d)!!) }.getOrDefault(d)}: ${StatsMath.said(ms)}"
                    }, lp(dp(18), (dp(80) * ms / most).toInt().coerceAtLeast(if (ms > 0) dp(3) else 1)))
                    addView(text(runCatching { dayName.format(parse.parse(d)!!) }.getOrDefault(""), 11f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) })
                }, lp(0, dp(104), 1f))
            }, lp(MATCH, WRAP))
        }, lp(MATCH, WRAP).apply { topMargin = dp(10) })

        val watched = records.filter { it.playMs >= 60_000 }.sortedByDescending { it.playMs }.take(5)
        if (watched.isNotEmpty()) {
            heading("WATCHED MOST")
            watched.forEachIndexed { i, r ->
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    setBackgroundColor(color(R.color.surface))
                    addView(text("${i + 1}. ${r.ref.name}", 14f, R.color.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, lp(0, WRAP, 1f))
                    addView(text(StatsMath.said(r.playMs), 13f, R.color.muted))
                    setOnClickListener { startActivity(PlayerActivity.intent(this@StatsActivity, listOf(r.ref))) }
                    named("stats:top$i")
                }, lp(MATCH, WRAP).apply { bottomMargin = dp(4) })
            }
            val folders = records.filter { it.ref.folder.isNotEmpty() && it.playMs > 0 }.groupBy { it.ref.folder }
                .mapValues { (_, rs) -> rs.sumOf { it.playMs } }.entries.sortedByDescending { it.value }.take(5)
            if (folders.size > 1) {
                heading("FOLDERS")
                list.addView(card().apply {
                    for ((f, ms) in folders) addView(text("📁 $f · ${StatsMath.said(ms)}", 14f, R.color.text).apply { setPadding(0, dp(3), 0, dp(3)) })
                }, lp(MATCH, WRAP))
            }
        }

        heading("SAVED")
        val clips = Store.allClips(private = false).size
        val marks = records.sumOf { it.marks.size }
        val favs = records.count { it.fav }
        val lists = Store.playlists(private = false).size
        val edits = Store.edits(private = false).size
        list.addView(card().apply {
            addView(text("✂ $clips clip${if (clips == 1) "" else "s"} · 📍 $marks mark${if (marks == 1) "" else "s"} · ♥ $favs favorite${if (favs == 1) "" else "s"}", 14f, R.color.text))
            addView(text("📃 $lists playlist${if (lists == 1) "" else "s"} · 🎬 $edits edit${if (edits == 1) "" else "s"}", 14f, R.color.text).apply { setPadding(0, dp(4), 0, 0) })
        }.named("stats:saved"), lp(MATCH, WRAP))
    }

    // 👣 A step-by-step guide showing goes on here.
    override fun onResume() {
        super.onResume()
        Secure.apply(this) // the setting may have changed meanwhile
        Walkthroughs.attach(this)
        // A video hidden meanwhile leaves the list.
        Store.addListener(storeChanged)
        paint()
    }

    private val storeChanged = { runOnUiThread { if (!isDestroyed) paint() } }

    override fun onPause() {
        Store.removeListener(storeChanged)
        Walkthroughs.detach(this)
        super.onPause()
    }

    companion object {
        fun intent(context: Context) = Intent(context, StatsActivity::class.java)
    }
}
