package app.videobrowser.player.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.drone.DroneFiles
import app.videobrowser.player.drone.DronePrefs
import app.videobrowser.player.drone.FlightStore
import app.videobrowser.player.drone.FlightTask
import app.videobrowser.player.map.FlightLine
import app.videobrowser.player.map.FlightMapView
import app.videobrowser.player.map.MapBackground
import app.videobrowser.player.map.MapFlight
import app.videobrowser.player.map.MercatorMath
import app.videobrowser.player.map.TileLoader
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/** 🗺 The flights a map shows, for whoever looks at it. Off the main thread. */
internal object MapFlights {
    /** For tests: the phone's videos VB Player may see. */
    @Volatile var phone: (Context) -> List<VideoRef> = ::phoneVideos
    private fun phoneVideos(c: Context) = if (MediaRepo.access(c) == MediaRepo.Access.NONE) emptyList() else MediaRepo.load(c)
    fun resetForTest() { phone = ::phoneVideos }

    /** Read some at a time, so that all samples of a big library are never in memory at once. */
    private const val AT_ONCE = 20

    /** Nothing while drone features are off, and nothing for the 🎭 decoy PIN. [stop]: no longer wanted. */
    fun load(c: Context, v: Store.Viewer, stop: () -> Boolean = { false }): List<MapFlight> {
        if (!DronePrefs.on(c) || (v.private && v.decoy)) return emptyList()
        val videos = if (v.private) Store.all(v).map { it.ref }
            else (runCatching { phone(c) }.getOrDefault(emptyList()) + StoredRepo.list(v)).filter { it.folder.isEmpty() || it.folder !in Prefs.hiddenFolders }
        val out = ArrayList<MapFlight>()
        for (some in videos.distinctBy { it.key }.chunked(AT_ONCE)) {
            if (stop()) return emptyList()
            for (f in FlightStore.flights(c, some, v)) FlightLine.of(f.samples)?.let { out += MapFlight(f.video, it, Store.clips(f.video.key)) }
        }
        return out
    }

    /** Those of [l] still on [v]'s side of the private area. */
    fun still(l: List<MapFlight>, v: Store.Viewer): List<MapFlight> {
        if (l.isEmpty()) return l
        val i = Store.privateIndex()
        return l.filter { f -> (i.isPrivate(f.video.key) || i.isPrivateNow(f.video)) == v.private }
    }
}

/**
 * 🗺 Map (docs/ROADMAP-5.md §6.5): where the drone videos were flown, as lines, with a pin where each clip
 * begins. From the library, public videos only: the place it opens at and the coordinates it shows
 * come from those alone. From the private area, private videos only, and with the 🎭 decoy PIN what a
 * private area without drone videos shows. Nothing of it comes from the internet.
 */
class FlightMapActivity : VBActivity() {
    private val private by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-map").apply { isDaemon = true } }
    internal lateinit var map: FlightMapView; private set
    private lateinit var message: LinearLayout
    private lateinit var note: LinearLayout
    private lateinit var place: TextView
    private lateinit var credit: TextView
    private lateinit var panel: LinearLayout
    private lateinit var scroll: ScrollView
    /** Which reading is the last one asked for: an earlier one's answer is dropped. */
    @Volatile private var reading = 0
    @Volatile private var opening = 0
    private var loaded = false
    /** The video this was opened for, until it has been shown. */
    private var focus: String? = null
    private var aboutBackground = false
    private var unreadable = false
    /** What the panel asks about, and how much of it is listed. */
    private var asked: List<FlightMapView.Hit> = emptyList()
    private var listed = 0
    /** Which map file was opened last ([MapBackground.version]). */
    private var opened = -1

    private val askPlaces = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) FlightTask.now(applicationContext) { if (!isDestroyed) load() }
        paint()
    }
    private val pickMap = registerForActivityResult(MapFile()) { if (it != null) MapBackground.pick(this, it) }

    /** 🔒 Locked: what the private map showed goes at once, wherever this screen is. (Opened again it may be for the decoy PIN.) */
    private val locked: (LockCause) -> Unit = { cause -> if (cause != LockCause.PIN_CHANGED) { reading++; runOnUiThread { drop(); finish() } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (private) { guard.create(); hideFromRecents(); Privacy.lockHooks += locked } else Secure.apply(this)
        focus = if (savedInstanceState == null) intent.getStringExtra(EXTRA_VIDEO)?.let(Pointer::take) else null
        aboutBackground = !private && savedInstanceState == null && intent.getBooleanExtra(EXTRA_BACKGROUND, false)

        map = FlightMapView(this).apply { named("map:map"); onMoved = { place.text = MercatorMath.place(midX, midY) }; onTap = ::tapped }
        place = text("", 12f, R.color.muted).apply { gravity = Gravity.CENTER; setPadding(dp(12), dp(6), dp(12), dp(6)) }.named("map:place")
        credit = text("", 10f, R.color.text).apply { setBackgroundColor(color(R.color.bg)); setPadding(dp(5), dp(1), dp(5), dp(1)); visibility = View.GONE }.named("map:credit")
        message = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(color(R.color.surface)); setPadding(dp(20), dp(16), dp(20), dp(16)); visibility = View.GONE
        }
        note = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), dp(8)) }
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(14)) }
        // (However much is in it, the map stays in sight above.)
        scroll = object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels * 45 / 100, View.MeasureSpec.AT_MOST))
        }.apply { setBackgroundColor(color(R.color.surface)); addView(panel); visibility = View.GONE }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(8), dp(2))
                addView(iconButton(R.drawable.ic_back, "Back") { finish() })
                addView(text("🗺 Map", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
                // (The private map uses the same background, but can't change it: that would show outside.)
                if (!private) addView(pill("🖼 Background") { if (scroll.visibility == View.VISIBLE && aboutBackground) closePanel() else showBackground() }.named("map:background"))
            }, lp(MATCH, WRAP))
            addView(note, lp(MATCH, WRAP))
            addView(FrameLayout(context).apply {
                addView(map, flp(MATCH, MATCH))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(color(R.color.surface))
                    addView(barButton("+", "Zoom in") { map.zoomBy(1.0) }.named("map:in"))
                    addView(barButton("−", "Zoom out") { map.zoomBy(-1.0) }.named("map:out"))
                    addView(barButton("⤢", "Show all flights") { map.show(map.flights, anew = true) }.named("map:all"))
                }, flp(WRAP, WRAP, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(6) })
                addView(credit, flp(WRAP, WRAP, Gravity.END or Gravity.BOTTOM))
                addView(message, flp(WRAP, WRAP, Gravity.CENTER).apply { leftMargin = dp(24); rightMargin = dp(24) })
            }, lp(MATCH, 0, 1f))
            addView(place, lp(MATCH, WRAP))
            addView(scroll, lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        val back = onBackPressedDispatcher.addCallback(this, enabled = false) { closePanel() }
        scroll.viewTreeObserver.addOnGlobalLayoutListener { back.isEnabled = scroll.visibility == View.VISIBLE }
        openBackground()
        if (aboutBackground) showBackground()
        paint()
    }

    /** A private place is never in the recent-apps picture, also when the owner allows screenshots in the private area. */
    private fun hideFromRecents() {
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onStart() {
        super.onStart()
        if (private && !guard.start()) return
        if (!private) Secure.apply(this)
        Store.addListener(changed)
        MapBackground.listeners += backgroundChanged
        // 🔒 What was hidden, or copied, while this was away: nobody told it.
        prune()
        if (aboutBackground) showBackground()
        if (opened != MapBackground.version && MapBackground.copying == null) openBackground()
        load()
    }

    override fun onStop() {
        Store.removeListener(changed)
        MapBackground.listeners -= backgroundChanged
        if (private) guard.stop()
        super.onStop()
    }

    override fun onDestroy() {
        Privacy.lockHooks -= locked
        reading++; opening++
        if (::map.isInitialized) { drop(); map.background(null) }
        io.shutdownNow()
        super.onDestroy()
    }

    private fun drop() { if (::map.isInitialized) { map.forget(); closePanel() } }

    /* ---------- flights ---------- */

    private fun viewer() = Store.Viewer(private, private && Privacy.decoy)
    private fun open() = !private || Privacy.unlocked

    private val again = Runnable { load() }
    /** 🔒 A video changed sides, was deleted or got a clip: it goes from the map at once, and all is read again a little later. */
    private val changed: () -> Unit = { runOnUiThread {
        if (!isDestroyed) {
            prune()
            map.removeCallbacks(again); map.postDelayed(again, 300)
        }
    } }

    /** What isn't on this side of the private area any more goes: its line, the place worked out from it, and its name in the panel. */
    private fun prune() {
        val left = MapFlights.still(map.flights, viewer())
        if (left.size < map.flights.size) show(left)
    }

    private fun load() {
        if (isDestroyed || !open()) return
        val v = viewer(); val n = ++reading; val app = applicationContext
        if (!DronePrefs.on(this)) { loaded = true; show(emptyList()); return }
        paint()
        runCatching {
            io.execute {
                val found = runCatching { MapFlights.load(app, v) { n != reading } }.getOrDefault(emptyList())
                runOnUiThread {
                    // Locked, or open for another PIN, since this was asked.
                    if (isDestroyed || n != reading || !open() || viewer() != v) return@runOnUiThread
                    loaded = true
                    show(MapFlights.still(found, v))
                }
            }
        }
    }

    private fun show(l: List<MapFlight>) {
        val now = l.mapTo(HashSet()) { it.video.key }
        map.show(l, anew = map.flights.any { it.video.key !in now })
        // The panel names videos and clips: only while all of them are there.
        val clips = l.flatMapTo(HashSet()) { f -> f.pins.map { it.clip.id } }
        if (!aboutBackground && asked.any { it.flight.video.key !in now || it.clip != null && it.clip.id !in clips }) closePanel()
        focus?.let { k -> focus = null; l.firstOrNull { it.video.key == k }?.let(map::goTo) }
        paint()
    }

    private fun paint() {
        if (isDestroyed || !::map.isInitialized) return
        val on = DronePrefs.on(this)
        message.removeAllViews(); note.removeAllViews()
        fun say(s: String, tag: String) = message.addView(text(s, 15f, R.color.text).apply { gravity = Gravity.CENTER }.named(tag), lp(WRAP, WRAP))
        // The private side says only where to go: the same with either PIN.
        if (!on) {
            say(if (private) "Drone videos are turned off. Turn them on in Settings → Drone videos." else "Drone videos are turned off, so nothing about flights is read.", "map:off")
            if (!private) message.addView(pill("🛩 Turn them on", primary = true) { startActivity(DroneSettingsActivity.intent(this)) }.named("map:turnOn"), lp(WRAP, WRAP).apply { topMargin = dp(10) })
        } else if (map.flights.isEmpty()) {
            say(if (!loaded) "Looking…" else "No flights to show yet.\n\nA drone video is on the map once VB Player has read where it was flown.", "map:empty")
        }
        message.visibility = if (message.childCount > 0) View.VISIBLE else View.GONE
        if (on && !DroneFiles.maySeePlaces(this)) {
            note.addView(text("Android hides the place saved in each video, so videos without an .SRT file are not on the map." + if (private) " You can allow it in Settings → Drone videos." else "", 12f, R.color.muted).named("map:places"))
            if (!private) note.addView(pill("Allow reading places") { askPlaces.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) }.named("map:allow"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
        }
        if (unreadable) note.addView(text("The map background can't be read. ${if (private) "" else "Pick it again under 🖼 Background."}".trim(), 12f, R.color.muted).named("map:unreadable"))
        note.visibility = if (note.childCount > 0) View.VISIBLE else View.GONE
    }

    /* ---------- a tap ---------- */

    private fun tapped(hits: List<FlightMapView.Hit>) {
        if (hits.size == 1) { play(hits[0]); return }
        aboutBackground = false
        asked = hits; listed = 0
        panel.removeAllViews()
        val clips = hits.count { it.clip != null }; val flights = hits.size - clips
        val what = listOfNotNull(if (clips > 0) "$clips clip${if (clips == 1) "" else "s"}" else null, if (flights > 0) "$flights flight${if (flights == 1) "" else "s"}" else null)
        panel.addView(text(what.joinToString(" and ") + " here", 15f, R.color.text, bold = true).named("map:hits"))
        listMore()
        scroll.visibility = View.VISIBLE
        scroll.scrollTo(0, 0)
    }

    /** All of them can be reached, however many begin at one place: some at a time. */
    private fun listMore() {
        val to = minOf(asked.size, listed + ROWS)
        for (i in listed until to) {
            val h = asked[i]
            val what = h.clip?.let { "▶ ${Format.clipTitle(it)} · ${h.flight.video.name}" } ?: "▶ ${h.flight.video.name} at ${Format.dur(h.atMs)}"
            panel.addView(pill(what) { play(h) }.apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }.named("map:hit$i"), lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }
        listed = to
        if (to < asked.size) panel.addView(pill("Show more (${asked.size - to} left)") { panel.removeViewAt(panel.childCount - 1); listMore() }.named("map:more"), lp(MATCH, WRAP).apply { topMargin = dp(6) })
    }

    /** A clip plays round; a flight's video opens at the moment tapped. */
    private fun play(h: FlightMapView.Hit) {
        val v = viewer()
        // Hidden, or the private area locked, since the map was drawn.
        if (!open() || MapFlights.still(listOf(h.flight), v).isEmpty()) { closePanel(); prune(); return }
        val i = h.clip?.let { PlayerActivity.clipIntent(this, app.videobrowser.player.data.ClipRef(h.flight.video, it), -1) }
            ?: PlayerActivity.intent(this, listOf(h.flight.video)).putExtra(EXTRA_AT, h.atMs)
        startActivity(i.apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
    }

    private fun closePanel() { aboutBackground = false; asked = emptyList(); panel.removeAllViews(); scroll.visibility = View.GONE }

    /* ---------- the background ---------- */

    private val backgroundChanged: () -> Unit = {
        if (!isDestroyed) {
            if (aboutBackground) showBackground()
            if (MapBackground.copying == null) openBackground()
        }
    }

    /** Opens the owner's map file, if there is one, instead of the one shown. */
    private fun openBackground() {
        val n = ++opening; val app = applicationContext
        opened = MapBackground.version
        runCatching {
            io.execute {
                val pack = MapBackground.open(app)
                val bad = pack == null && MapBackground.has(app)
                runOnUiThread {
                    if (isDestroyed || n != opening) { pack?.close(); return@runOnUiThread }
                    unreadable = bad
                    map.background(pack?.let { p -> TileLoader(p, { map.invalidate() }) { unreadable = true; map.background(null); credit.visibility = View.GONE; paint() } })
                    credit.text = pack?.credit.orEmpty()
                    credit.visibility = if (credit.text.isEmpty()) View.GONE else View.VISIBLE
                    if (aboutBackground) showBackground()
                    paint()
                }
            }
        }
    }

    private fun showBackground() {
        aboutBackground = true
        asked = emptyList()
        panel.removeAllViews()
        fun line(s: String, tag: String = "") = panel.addView(text(s, 13f, R.color.muted).apply { setPadding(0, dp(4), 0, dp(4)) }.named(tag))
        panel.addView(text("🖼 Map background", 15f, R.color.text, bold = true))
        line("VB Player never loads a map from the internet: whoever sends the map would learn where you fly. Flights are drawn on a plain grid, or on a map file you bring: an .mbtiles file with PNG, JPEG or WebP pictures.")
        line("Choose one for a whole region or country, made from OpenStreetMap data for example. Don't have one made of just the area around your home: whoever makes it would learn where that is.")
        val now = MapBackground.copying
        if (now != null) {
            line(if (now.done == 0L) "Copying…" else "Copying: ${Format.size(now.done)}${if (now.of > 0) " of ${Format.size(now.of)}" else ""}. Keep VB Player open.", "map:copying")
            panel.addView(pill("Stop") { MapBackground.cancel() }.named("map:stop"), lp(WRAP, WRAP))
        } else {
            MapBackground.problem?.let { p -> panel.addView(text(p, 13f, R.color.text, bold = true).named("map:problem")) }
            val has = MapBackground.has(this)
            if (has) line("Now: " + (map.tiles?.pack?.name?.ifEmpty { null } ?: "your map file") + " (${Format.size(MapBackground.file(this).length())})", "map:now")
            panel.addView(pill(if (has) "📂 Pick another map file" else "📂 Pick a map file", primary = !has) { runCatching { pickMap.launch(arrayOf("*/*")) } }.named("map:pick"), lp(WRAP, WRAP))
            if (has) panel.addView(pill("Back to the plain grid") { MapBackground.remove(this) }.named("map:remove"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        }
        panel.addView(pill("Close") { closePanel() }.named("map:close"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        scroll.visibility = View.VISIBLE
    }

    /** Only files on the phone: one of a cloud app would be downloaded, and it is GBs. (An app may offer its own all the same: [MapBackground] can be stopped.) */
    private class MapFile : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }

    /** 🔒 Which video an [EXTRA_VIDEO] is for. Android keeps an intent, so that has only a random word in it; what it stands for is here, in memory, until used or until the private area locks. */
    private object Pointer {
        private const val MOST = 8
        private val videos = LinkedHashMap<String, String>()
        private var listening = false
        @Synchronized fun put(key: String): String {
            if (!listening) { listening = true; Privacy.lockHooks += { drop() } }
            if (videos.size >= MOST) videos.remove(videos.keys.first())
            return java.util.UUID.randomUUID().toString().also { videos[it] = key }
        }
        @Synchronized fun take(word: String): String? = videos.remove(word)
        @Synchronized private fun drop() = videos.clear()
    }

    companion object {
        /** For [PlayerActivity]: open the one video at this many milliseconds. */
        const val EXTRA_AT = "startAt"
        private const val EXTRA_VIDEO = "mapVideo"
        private const val EXTRA_BACKGROUND = "mapBackground"
        private const val ROWS = 20

        fun intent(c: Context, private: Boolean = false): Intent = Intent(c, FlightMapActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, private)

        /** ⚙ Settings → Map background: the map with that open. */
        fun backgroundIntent(c: Context): Intent = intent(c).putExtra(EXTRA_BACKGROUND, true)

        /**
         * ℹ️ The map at [video]'s flight, for its info, or null: no place known, or it is a private one and
         * the private area isn't open with the real PIN. Off the main thread.
         */
        fun forVideo(c: Context, video: VideoRef): Intent? {
            if (!DronePrefs.on(c)) return null
            val private = Store.isPrivate(video.key) || Store.isPrivateNow(video)
            if (private && !(Privacy.unlocked && !Privacy.decoy)) return null
            if (FlightStore.flight(c, video, Store.Viewer(private, false))?.any { it.hasFix } != true) return null
            return intent(c, private).putExtra(EXTRA_VIDEO, Pointer.put(video.key))
        }
    }
}
