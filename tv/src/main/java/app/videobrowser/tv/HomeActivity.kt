package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 🏠 The phone's public library on the TV: a row of Clips and a grid of Videos, both moved
 * through with the remote. Wall plays clips side by side.
 *
 * 🔒 With [PRIVATE] it is the private area, once the PIN and the tap on the phone opened it: the
 * same grid, row, player and Wall, from [TvSession.privateArea] (memory only). Back out of it,
 * the Lock button, or VB TV leaving the screen locks it. An empty private area (and the decoy
 * PIN's, which is always empty) shows exactly what the phone's empty private area says.
 *
 * 📱 A corner says when the phone can play on this TV ([RemoteLink.ready]).
 */
class HomeActivity : SecureActivity(), PrivateScreen {
    internal val isPrivate by lazy { intent.getBooleanExtra(PRIVATE, false) }
    private val videos = TileAdapter { TvSession.thumbsOf(isPrivate) }
    private val clips = TileAdapter(widthDp = 172) { TvSession.thumbsOf(isPrivate) }
    private lateinit var status: TextView
    private lateinit var readyLabel: TextView
    /** The library now in the views. */
    private var shown: TvLibrary? = null
    private val onRemote: () -> Unit = {
        readyLabel.visibility = if (RemoteLink.ready) View.VISIBLE else View.GONE
        if (alive) TvSession.libraryOf(isPrivate)?.let { if (it !== shown) show(it) }
    }
    @Volatile private var alive = false
    private val main = Handler(Looper.getMainLooper())
    private val disarm = Runnable { disarmForget() }
    /** True after the first OK on Forget phone, for [FORGET_WINDOW_MS]: the second OK unpairs. */
    internal var forgetArmed = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isPrivate && TvSession.privateArea == null) { finish(); return }
        if (TvSession.link == null && TvSession.library == null) {
            startActivity(inApp(Intent(this, StartActivity::class.java)))
            finish()
            return
        }
        setContentView(R.layout.activity_home)
        status = findViewById(R.id.status)
        readyLabel = layoutInflater.inflate(R.layout.remote_ready, findViewById(android.R.id.content), false) as TextView
        addContentView(readyLabel, readyLabel.layoutParams)
        RemoteLink.addListener(onRemote)
        onRemote()
        RemoteLink.attach(this)
        findViewById<RecyclerView>(R.id.videos).apply {
            layoutManager = GridLayoutManager(this@HomeActivity, COLUMNS)
            adapter = videos
            itemAnimator = null
        }
        findViewById<RecyclerView>(R.id.clips).apply {
            layoutManager = LinearLayoutManager(this@HomeActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = clips
            itemAnimator = null
        }
        findViewById<Button>(R.id.wall).setOnClickListener {
            startActivity(inApp(Intent(this, WallActivity::class.java).putExtra(PRIVATE, isPrivate)))
        }
        val priv = findViewById<Button>(R.id.private_area)
        val forget = findViewById<Button>(R.id.forget)
        if (isPrivate) {
            TvSession.register(this)
            findViewById<TextView>(R.id.title).setText(R.string.title_private)
            priv.setText(R.string.tab_lock)
            enable(priv)
            priv.setOnClickListener { TvSession.lockPrivate(PrivateArea.USER) }
            forget.visibility = View.GONE
            findViewById<Button>(R.id.wall).nextFocusRightId = R.id.private_area
        } else {
            priv.setOnClickListener { startActivity(inApp(Intent(this, PinActivity::class.java))) }
            showPrivateEntry(TvSession.features)
            // A stray OK (Up from a right-hand clip lands here) must not unpair: it takes a second OK.
            forget.setOnClickListener { if (forgetArmed) forget() else armForget(forget) }
            forget.setOnFocusChangeListener { _, has -> if (!has) disarmForget() }
            TvSession.link?.phone?.let { findViewById<TextView>(R.id.title).text = "VB TV · ${it.name}" }
        }
        show(TvSession.libraryOf(isPrivate))
    }

    override fun onStart() {
        super.onStart()
        alive = true
        if (TvSession.link == null) return
        if (isPrivate && TvSession.privateArea == null) { finish(); return }
        if (TvSession.libraryOf(isPrivate) == null) status.text = "Loading the phone's videos…"
        Thread {
            val features = if (isPrivate) null else runCatching { TvSession.features() }.getOrNull()
            val result = runCatching { if (isPrivate) TvSession.refreshPrivate() else TvSession.refresh() }
            runOnUiThread {
                if (!alive) return@runOnUiThread
                if (!isPrivate) showPrivateEntry(features)
                result.onSuccess { show(it) }.onFailure {
                    // A private 404 means the phone closed it: the wipe is already under way.
                    if (isPrivate && (it as? PhoneLink.PhoneError)?.status == 404) return@onFailure
                    status.text = when ((it as? PhoneLink.PhoneError)?.code) {
                        "not_paired" -> "The phone doesn't know this TV any more. Choose Forget phone and pair again."
                        else -> "Can't reach the phone. Is it on the same Wi-Fi, with Use on a PC turned on?"
                    }
                }
            }
        }.start()
    }

    /** The 🔒 Private entry opens the pad once the phone says it offers the private area (`features` has `private`). */
    private fun showPrivateEntry(features: List<String>?) {
        val priv = findViewById<Button>(R.id.private_area) ?: return
        when {
            features == null -> Unit
            "private" in features -> { priv.setText(R.string.tab_private); enable(priv) }
            else -> priv.setText(R.string.tab_private_update)
        }
    }

    private fun enable(b: Button) {
        b.isEnabled = true
        b.isFocusable = true
        b.setTextColor(getColor(R.color.text))
    }

    override fun releasePrivatePlayers() = Unit

    override fun closePrivate() {
        // Nothing of the private library stays in the views.
        shown = null
        videos.tiles = emptyList()
        clips.tiles = emptyList()
        finish()
    }

    override fun privateChanged() {
        if (isPrivate && alive) show(TvSession.libraryOf(true))
    }

    override fun onStop() {
        alive = false
        disarmForget()
        super.onStop()
    }

    override fun onDestroy() {
        RemoteLink.removeListener(onRemote)
        if (isPrivate) {
            TvSession.unregister(this)
            // Back out of the private area locks it.
            if (isFinishing) TvSession.lockPrivate(PrivateArea.STOPPED)
        } else if (isFinishing) {
            // Back out of Home leaves VB TV: let go of the names and pictures now, not when Android ends the process.
            TvSession.dropContent()
        }
        main.removeCallbacks(disarm)
        super.onDestroy()
    }

    private fun armForget(button: Button) {
        forgetArmed = true
        button.setText(R.string.tab_forget_confirm)
        main.removeCallbacks(disarm)
        main.postDelayed(disarm, FORGET_WINDOW_MS)
    }

    private fun disarmForget() {
        main.removeCallbacks(disarm)
        if (!forgetArmed) return
        forgetArmed = false
        findViewById<Button>(R.id.forget)?.setText(R.string.tab_forget)
    }

    private fun forget() {
        disarmForget()
        PairedPhone.forget(applicationContext)
        TvSession.clear()
        startActivity(inApp(Intent(this, PairActivity::class.java)))
        finish()
    }

    private fun show(lib: TvLibrary?) {
        if (lib == null) return
        shown = lib
        val firstTime = videos.itemCount == 0
        videos.tiles = lib.videos.map { v ->
            Tile(v.mid, -1, v.name, TvFormat.time(v.durationMs)) { play(v.mid, -1, -1) }
        }
        clips.tiles = lib.clips.map { c ->
            val name = c.name.ifEmpty { lib.video(c.mid)?.name.orEmpty() }
            Tile(c.mid, c.start, name, "${TvFormat.time(c.start)} · ${TvFormat.time(c.lengthMs)}") { play(c.mid, c.start, c.end) }
        }
        findViewById<View>(R.id.clips).visibility = if (lib.clips.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.clips_label).visibility = if (lib.clips.isEmpty()) View.GONE else View.VISIBLE
        status.text = if (lib.videos.isNotEmpty()) "" else if (isPrivate) getString(R.string.empty_private) else "No public videos on the phone."
        if (firstTime && lib.videos.isNotEmpty()) {
            val grid = findViewById<RecyclerView>(R.id.videos)
            grid.post { grid.getChildAt(0)?.requestFocus() }
        }
    }

    private fun play(mid: String, start: Long, end: Long) {
        startActivity(
            inApp(Intent(this, PlayerActivity::class.java))
                .putExtra(PlayerActivity.MID, mid).putExtra(PlayerActivity.START, start).putExtra(PlayerActivity.END, end)
                .putExtra(PRIVATE, isPrivate),
        )
    }

    companion object {
        /** An extra: this screen shows the private area. */
        const val PRIVATE = "private"
        const val COLUMNS = 5
        /** How long Forget phone waits for its second OK. */
        const val FORGET_WINDOW_MS = 5000L
    }
}
