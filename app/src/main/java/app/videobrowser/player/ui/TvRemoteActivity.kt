package app.videobrowser.player.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.remote.RemoteHub
import app.videobrowser.player.remote.RemoteItem
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.buzz
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * 📺 The TV's remote on the phone (docs/ROADMAP-5.md §12): what VB TV plays for this phone, with
 * play/pause, 10 s steps, previous and next, a seek bar with the TV's position, the wall's tiles
 * and Stop. "📺 Play on TV" anywhere starts with [playOnTv].
 *
 * Opened from the private area it is one of its screens (the same lock). Anywhere else it is a
 * public screen: a private video there is "Clip 3 of 8". No screenshots while a private session shows.
 */
class TvRemoteActivity : VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private lateinit var hub: RemoteHub
    private var session = ""

    private lateinit var tv: TextView
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var seek: SeekBar
    private lateinit var time: TextView
    private lateinit var play: ImageView
    private lateinit var wall: LinearLayout
    private lateinit var tileList: TextView
    private val tileButtons = ArrayList<TextView>()
    private val controls = ArrayList<View>()
    private var dragging = false

    private val main = Handler(Looper.getMainLooper())
    private val changed: () -> Unit = { main.post { if (started) paint() } }
    private var started = false
    private val beat = object : Runnable { override fun run() { if (started) { paint(); main.postDelayed(this, 500) } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        hub = RemoteHub.get(this)
        session = intent.getStringExtra(EXTRA_SESSION) ?: hub.live().lastOrNull()?.id.orEmpty()
        secure(hub.view(session)?.private == true)
        build()
    }

    /** No screenshots while a private session shows (as every private screen), the ⚙ setting's rule otherwise. */
    private fun secure(private: Boolean) {
        if (isPrivate || private) guard.create() else Secure.apply(this)
    }

    private fun build() {
        fun big(glyph: String, desc: String, name: String, size: Float = 30f, c: () -> RemoteHub.Command) = text(glyph, size, R.color.text).apply {
            contentDescription = desc
            tooltipText = desc
            gravity = Gravity.CENTER
            minHeight = dp(64)
            isClickable = true
            isFocusable = true
            val out = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)) setBackgroundResource(out.resourceId)
            setOnClickListener { it.buzz(); hub.control(session, c()); paint() }
            named(name)
            controls += this
        }
        tv = text("", 18f, R.color.text, bold = true).named("remote:tv")
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(tv, lp(0, WRAP, 1f))
        }
        title = text("", 20f, R.color.text, bold = true).apply { gravity = Gravity.CENTER; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }.named("remote:title")
        status = text("", 15f, R.color.muted).apply { gravity = Gravity.CENTER; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }.named("remote:status")
        seek = SeekBar(this).apply {
            contentDescription = "Position on the TV"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    showTime(progress.toLong(), bar.max.toLong())
                    // Moved with the keys or TalkBack: no drag to end.
                    if (!dragging) hub.control(session, RemoteHub.Command.Seek(progress.toLong()))
                }
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar) { dragging = false; hub.control(session, RemoteHub.Command.Seek(bar.progress.toLong())); paint() }
            })
            controls += this
        }.named("remote:seek")
        time = text("", 14f, R.color.muted).apply { gravity = Gravity.CENTER }.named("remote:time")
        play = iconButton(R.drawable.ic_pause, "Pause") {
            it.buzz(); hub.control(session, if (playing()) RemoteHub.Command.Pause else RemoteHub.Command.Play); paint()
        }.apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(8), dp(8), dp(8), dp(8)) }.named("remote:play").also { controls += it }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(big("⏮", "Previous", "remote:prev") { RemoteHub.Command.Prev }, lp(0, WRAP, 1f))
            addView(big("↺10", "Back 10 seconds", "remote:back", 22f) { RemoteHub.Command.Step(-STEP_MS) }, lp(0, WRAP, 1f))
            addView(play, lp(0, dp(64), 1f))
            addView(big("10↻", "Forward 10 seconds", "remote:forward", 22f) { RemoteHub.Command.Step(STEP_MS) }, lp(0, WRAP, 1f))
            addView(big("⏭", "Next", "remote:next") { RemoteHub.Command.Next }, lp(0, WRAP, 1f))
        }
        wall = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(text("Tiles", 15f, R.color.muted).apply { setPadding(0, 0, dp(10), 0) })
            for (n in 1..4) addView(pill("$n") { it.buzz(); hub.control(session, RemoteHub.Command.Tiles(n)); paint() }
                .apply { minWidth = 0; minimumWidth = 0; contentDescription = "$n tile${if (n == 1) "" else "s"} on the TV" }.named("remote:tiles$n").also { tileButtons += it; controls += it },
                lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
        }.named("remote:wall")
        tileList = text("", 14f, R.color.muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }.named("remote:tilelist")
        val stop = pill("Stop", primary = true) { hub.control(session, RemoteHub.Command.Stop); finish() }.named("remote:stop")
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(24), dp(18), dp(24))
            addView(title, lp(MATCH, WRAP))
            addView(status, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(seek, lp(MATCH, WRAP).apply { topMargin = dp(24) })
            addView(time, lp(MATCH, WRAP))
            addView(buttons, lp(MATCH, WRAP).apply { topMargin = dp(16) })
            addView(wall, lp(MATCH, WRAP).apply { topMargin = dp(18) })
            addView(tileList, lp(MATCH, WRAP))
            addView(stop, lp(WRAP, WRAP).apply { topMargin = dp(24) })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@TvRemoteActivity).apply { addView(body) }, lp(MATCH, 0, 1f))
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
        if (isPrivate && !guard.start()) return
        started = true
        hub.listeners += changed
        beat.run()
    }

    override fun onStop() {
        started = false
        hub.listeners -= changed
        main.removeCallbacks(beat)
        if (isPrivate) guard.stop()
        super.onStop()
    }

    private fun playing(): Boolean = hub.view(session)?.phase.let { it == RemoteHub.Phase.PLAYING || it == RemoteHub.Phase.STARTING }

    private fun showTime(pos: Long, dur: Long) { time.text = if (dur > 0) "${Format.dur(pos)} / ${Format.dur(dur)}" else "" }

    internal fun paint() {
        if (isFinishing) return
        val v = hub.view(session)
        // The private area locked: nothing of it stays on the screen.
        if (v?.why == RemoteHub.Why.LOCKED) { finish(); return }
        secure(v?.private == true)
        val live = v?.live == true
        tv.text = if (v == null) "📺 TV remote" else "📺 ${v.tvName}"
        val now = v?.main
        title.text = if (live && now != null) hub.label(session, now.item, isPrivate) else ""
        status.text = if (v == null) "Nothing plays on a TV now" else status(v)
        controls.forEach { it.isEnabled = live; it.alpha = if (live) 1f else 0.4f }
        play.setImageResource(if (playing()) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (playing()) "Pause" else "Play"
        if (!dragging) {
            val dur = now?.durMs ?: 0
            seek.max = dur.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            seek.progress = (now?.posMs ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            seek.isEnabled = live && dur > 0
            showTime(now?.posMs ?: 0, dur)
        }
        val isWall = live && v!!.mode == RemoteHub.Mode.WALL
        wall.visibility = if (isWall) View.VISIBLE else View.GONE
        tileButtons.forEachIndexed { i, b -> b.isSelected = i + 1 == v?.tileCount; b.setTextColor(color(if (b.isSelected) R.color.accent else R.color.text)) }
        tileList.visibility = if (isWall && v!!.tiles.size > 1) View.VISIBLE else View.GONE
        tileList.text = if (isWall) v!!.tiles.joinToString("\n") { "${it.i + 1}. ${hub.label(session, it.item, isPrivate)}" } else ""
    }

    companion object {
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_PRIVATE = "private"
        const val STEP_MS = 10_000L

        /** The remote for [session]; [private] only from a screen of the open private area. */
        fun intent(context: Context, session: String, private: Boolean): Intent =
            Intent(context, TvRemoteActivity::class.java).putExtra(EXTRA_SESSION, session).putExtra(EXTRA_PRIVATE, private)

        /** What's wrong, or going on, in words; empty while it simply plays. */
        internal fun status(v: RemoteHub.View): String = when {
            v.phase == RemoteHub.Phase.ENDED -> when (v.why) {
                RemoteHub.Why.NO_ANSWER -> "The TV isn't answering"
                RemoteHub.Why.STOPPED -> "Stopped"
                else -> "The TV stopped"
            }
            // Said once: a TV that lacks the video says nothing more while it reads the library again.
            v.phase == RemoteHub.Phase.ERROR && v.error == "missing" -> "The TV doesn't have this one yet. It is reading the phone's library again."
            v.quiet -> "The TV isn't answering"
            v.phase == RemoteHub.Phase.ERROR -> when (v.error) {
                "decode" -> "The TV can't play this one"
                else -> "Something went wrong on the TV"
            }
            v.phase == RemoteHub.Phase.STARTING -> "Starting on the TV…"
            v.phase == RemoteHub.Phase.PAUSED -> "Paused"
            else -> ""
        }

        /**
         * 📺 "Play on TV": asks which TV (and, for more than one item, one after another or on the
         * wall), then opens the remote. [private]: the screen asking is the open private area's.
         * [positionMs]: where in the first item to begin. Returns the dialog shown.
         */
        fun playOnTv(from: Activity, items: List<RemoteItem>, private: Boolean, positionMs: Long = 0): Dialog? {
            if (items.isEmpty() || from.isFinishing) return null
            val hub = RemoteHub.get(from)
            val tvs = hub.tvs()
            if (tvs.isEmpty()) {
                return show(from, AlertDialog.Builder(from).setTitle("📺 Play on TV")
                    .setMessage(if (DeskService.running) "Open VB TV on the TV. It has to be on the screen, paired with this phone and on the same Wi-Fi."
                        else "Turn on ⚙ Settings → Desktop access, then open VB TV on the TV.")
                    .setPositiveButton("Look again") { _, _ -> playOnTv(from, items, private, positionMs) }
                    .setNegativeButton("Close", null))
            }
            return show(from, AlertDialog.Builder(from).setTitle("📺 Play on TV")
                .setItems(tvs.map { it.name }.toTypedArray()) { _, i -> askHow(from, hub, tvs[i], items, private, positionMs) }
                .setNegativeButton("Cancel", null))
        }

        private fun askHow(from: Activity, hub: RemoteHub, tv: DeskPairing.Device, items: List<RemoteItem>, private: Boolean, positionMs: Long) {
            if (items.size == 1) { start(from, hub, tv, items, RemoteHub.Mode.PLAYER, private, positionMs); return }
            val can = hub.playable(items)
            val n = if (can == 0 || can == items.size) "${items.size}" else "$can of ${items.size}"
            show(from, AlertDialog.Builder(from).setTitle("$n on ${tv.name}")
                .setItems(arrayOf("▶ One after another", "▦ On the wall, side by side")) { _, i ->
                    start(from, hub, tv, items, if (i == 0) RemoteHub.Mode.PLAYER else RemoteHub.Mode.WALL, private, if (i == 0) positionMs else 0)
                }
                .setNegativeButton("Cancel", null))
        }

        private fun start(from: Activity, hub: RemoteHub, tv: DeskPairing.Device, items: List<RemoteItem>, mode: RemoteHub.Mode, private: Boolean, positionMs: Long) {
            when (val r = hub.play(tv, items, mode, minOf(items.size, 4), positionMs)) {
                is RemoteHub.Result.Refused -> show(from, AlertDialog.Builder(from).setTitle("📺 Play on TV").setMessage(r.message).setPositiveButton("OK", null))
                is RemoteHub.Result.Started -> {
                    from.startActivity(intent(from, r.session, private))
                    if (r.note.isNotEmpty()) Toast.makeText(from, r.note, Toast.LENGTH_LONG).show()
                }
            }
        }

        /** Shown with the asking screen's own rules (no screenshots in the private area, the panic touch). */
        private fun show(from: Activity, b: AlertDialog.Builder): Dialog? {
            if (from.isFinishing) return null
            return PrivacyDialogs.protect(b.create(), from).also { it.show() }
        }
    }
}
