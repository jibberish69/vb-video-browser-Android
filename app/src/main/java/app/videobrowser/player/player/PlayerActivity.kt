package app.videobrowser.player.player

import app.videobrowser.player.catalog.CatalogMath.Kind as CatalogKind
import androidx.media3.exoplayer.SeekParameters
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.videobrowser.player.clips.ClipPanel
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.PrivatePictures
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.edits.EditPanel
import app.videobrowser.player.ui.Help
import app.videobrowser.player.ui.LibraryPanel
import app.videobrowser.player.R
import app.videobrowser.player.util.slideUp
import app.videobrowser.player.util.buzz
import app.videobrowser.player.util.color
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text
import app.videobrowser.player.util.undoBar

/** The player: one to twelve videos at once, a clip wall, or a looping clip. */
class PlayerActivity : app.videobrowser.player.ui.VBActivity(), VideoTile.Host, app.videobrowser.player.util.Looks.AlwaysDark {

    private lateinit var root: FrameLayout
    private lateinit var grid: TileGrid
    private lateinit var clipPanel: ClipPanel
    private lateinit var editPanel: EditPanel
    /** 🧒 Over everything while the screen is locked for kids. */
    private lateinit var kidsLock: KidsLock
    private lateinit var playerColumn: LinearLayout
    private var miniControls: LinearLayout? = null
    private var miniPlay: android.widget.ImageView? = null
    private lateinit var pickerBox: FrameLayout
    /** ⋯ Everything for a video, in groups. */
    private lateinit var morePanel: MorePanel
    private var picker: LibraryPanel? = null

    private var audible: VideoTile? = null
    private var controlsShown = true
    private var wakeTap = false
    private val hide = Runnable { setControls(false) }
    private var wall: WallQueue<ClipRef>? = null
    /** "▶ Play these in order" (My clips): one tile that moves on from each clip, whatever the wall's repeat setting. */
    private var wallInOrder = false
    /** What the wall shows: ★ at least, the search words, 🏷 one category, ▦ one playlist (its id). */
    private var wallMinStars = 0
    private var wallQuery = ""
    private var wallTag = ""
    private var wallPlaylist: String? = null
    private var rotationLocked = false
    /** ＋ Play next: the tile the picked video is queued on (else the picker adds or replaces a tile). */
    private var pickFor: VideoTile? = null
    /** 📊 Playback stats on every tile. */
    private var statsOn = false
    /** Opening our own screens (share sheet, Cast settings) is no reason for picture-in-picture. */
    private var leavingForOwnScreen = false
    /** 🌙 Sleep timer: when it pauses everything (uptime ms), or 0. */
    private var sleepAt = 0L
    private val sleep = Runnable {
        sleepAt = 0
        grid.order.forEach { it.pause() }
        Toast.makeText(this, "🌙 Sleep timer: paused", Toast.LENGTH_LONG).show()
    }

    /** The add-a-video picker's "Allow access" button. */
    /** 📄 Picking a subtitle file, for this tile. */
    private var subsFor: VideoTile? = null
    private val pickSubs = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val t = subsFor?.takeIf { it in grid.order }
        subsFor = null
        if (uri == null || t == null) return@registerForActivityResult
        // Kept readable, so the video shows these subtitles next time too.
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        t.loadSubtitleFile(uri, name) { problem ->
            Toast.makeText(this, problem ?: "Subtitles: ${name ?: "on"}. ⋯ → 💬 Subtitles → ⏱ Timing if they're out of step.", Toast.LENGTH_LONG).show()
        }
    }

    /** 📷 Saving a frame on Android 8 and 9 waits for the storage permission. */
    private var pendingFrame: (() -> Unit)? = null
    private val askWrite = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        val go = pendingFrame
        pendingFrame = null
        if (ok) go?.invoke() else Toast.makeText(this, "VB Player needs the storage permission to save pictures", Toast.LENGTH_LONG).show()
    }

    private val askAccess = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
        picker?.reload()
    }

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var focus: AudioFocusRequest? = null

    val tiles: List<VideoTile> get() = grid.order

    /** Opened from the private area: private videos only, no screenshots, locks when you leave. */
    private val isPrivate by lazy { intent.getBooleanExtra(EXTRA_PRIVATE, false) }

    /** For the clip tools: the private area's player (its timelines are the private ones). */
    internal fun privatePlayer() = isPrivate
    private val guard = Privacy.Guard(this)
    private val export = app.videobrowser.player.edits.ExportStarter(this) { if (isPrivate) guard.expectReturn() }

    /** Delete and info. A deleted video's tile closes, and it leaves any clips loop it was queued in. */
    private val actions = app.videobrowser.player.ui.VideoActions(this, beforeSystemPrompt = { if (isPrivate) guard.expectReturn() }) { gone ->
        onVideosDeleted(gone)
    }

    /** ✂ A trimmed or cut file takes its original's place: tiles playing the original go on in the new file, at the same moment. */
    @Suppress("unused") private val autoReplace = app.videobrowser.player.edits.AutoReplace(this, actions, { isPrivate })
    private val swapped: (VideoRef, VideoRef, app.videobrowser.player.edits.Exports.Done) -> Unit = { old, new, done ->
        val kept = done.source?.map { it.start..it.end }
        var here = false
        if (::grid.isInitialized && !isDestroyed && (isPrivate || !done.private)) grid.order.toList().forEach { t ->
            if (t.mode == VideoTile.Mode.NORMAL && t.ref?.key == old.key) {
                val at = kept?.let { app.videobrowser.player.player.KeptMath.map(it, t.position()) } ?: 0L
                if (clipPanel.tile === t) hideClips()
                t.open(new, startMs = at)
                here = true
            }
        }
        if (here) {
            val inBin = app.videobrowser.player.data.Trash.supported() && old.uri.startsWith("content://media/") && !done.private
            Toast.makeText(this, "✂ The new video took its place." + if (inBin) " The full one waits 30 days in 🗑 Recently deleted (⋮ in the library)." else "", Toast.LENGTH_LONG).show()
        }
    }

    /** ✏ A video's file was renamed or moved by any screen (a replacement taking its final name): tiles showing it follow. */
    private val relocated: (VideoRef, VideoRef) -> Unit = { old, now ->
        // (Not when nothing about the file changed: a video only hidden or shown again.)
        // Only a tile playing that very video on its own: a clips loop or an edit under way is left as it is
        // (those follow through this screen's own rename, which knows where they are in their list).
        if (::grid.isInitialized && !isDestroyed && (old.name != now.name || old.uri != now.uri)) {
            grid.order.forEach { t -> if (t.mode == VideoTile.Mode.NORMAL && t.ref?.key == old.key) t.renamed(old, now) }
            // ⏭ Up next follows it too, and a countdown aimed at it.
            for (i in upNext.indices) if (upNext[i].key == old.key || upNext[i].uri == old.uri) upNext[i] = now
            grid.order.forEach { it.upNextMoved(old, now) }
        }
    }

    /** ✂ ⬇ What's being made of the videos showing: each tile says so (waiting, or how far along). */
    private val jobsChanged = { runOnUiThread { paintJobNotes() } }
    private fun paintJobNotes() {
        if (!::grid.isInitialized || isDestroyed) return
        val ex = app.videobrowser.player.edits.Exports
        grid.order.forEach { t ->
            val key = t.ref?.key
            val cur = ex.current?.takeIf { key != null && it.original?.key == key && it.editId in ex.autoReplace }
            val waits = ex.waitingJobs().any { key != null && it.original?.key == key && it.editId in ex.autoReplace }
            t.setJobNote(when {
                cur != null -> "✂ " + (if (cur.made == app.videobrowser.player.edits.Exports.Made.CUT) "Cutting" else "Trimming") + (if (cur.progress in 0..100) " ${cur.progress}%" else "…")
                waits -> "✂ Waiting its turn"
                else -> null
            })
        }
    }

    /** ✂ Really trims [video] to [start]..[end]: a new file, copied as it is, that takes the original's place when it's done. */
    fun trimAndReplace(video: VideoRef, start: Long, end: Long) =
        export.saveFileParts(app.videobrowser.player.edits.Exports.Made.TRIM, app.videobrowser.player.ui.Rename.baseName(video.name) + " (trimmed)", video, listOf(EditPart(video, start, end)), replace = true)

    /** ✂ Really takes [a]..[b] out of [video]: a new file of what's before and after, in the original's place when it's done. False: nothing would be left. */
    fun cutAndReplace(video: VideoRef, a: Long, b: Long, durationMs: Long): Boolean = cutAndReplace(video, listOf(a..b), durationMs)

    /** As above, for several stretches at once: one new file, made once. */
    fun cutAndReplace(video: VideoRef, gone: List<LongRange>, durationMs: Long): Boolean {
        val kept = app.videobrowser.player.player.KeptMath.withoutAll(gone, durationMs)
        if (kept.isEmpty()) return false
        export.saveFileParts(app.videobrowser.player.edits.Exports.Made.CUT, app.videobrowser.player.ui.Rename.baseName(video.name) + " (cut)", video, kept.map { EditPart(video, it.first, it.last) }, replace = true)
        return true
    }

    /** For tests: A and B in the clip tools, as if dragged there. */
    internal fun setClipMarksForTest(a: Long, b: Long) = clipPanel.setMarksForTest(a, b)
    internal fun clipPanelForTest() = clipPanel

    /** 🎬 [a]..[b] left out when playing, nothing changed in the file: the video becomes an edit of itself without it. */
    fun cutAsEdit(tile: VideoTile, a: Long, b: Long): Boolean = cutAsEdit(tile, listOf(a..b))

    fun cutAsEdit(tile: VideoTile, gone: List<LongRange>): Boolean {
        val r = tile.ref ?: return false
        val kept = app.videobrowser.player.player.KeptMath.withoutAll(gone, tile.duration().takeIf { it > 1_000 } ?: r.durationMs)
        if (kept.isEmpty()) return false
        if (clipPanel.tile === tile) hideClips()
        val e = Edit(Store.newEditId(), EditPlan.defaultName(r, takenEditNames()), kept.map { EditPart(r, it.first, it.last) })
        tile.openEdit(e, atMs = (kept.first().last - kept.first().first - 2_000).coerceAtLeast(0).takeIf { kept.size > 1 } ?: 0, draft = true)
        onEdit(tile)
        return true
    }

    /** ✏ A video was renamed: the tiles showing it carry its new name. */
    private fun renamed(old: VideoRef, now: VideoRef) {
        grid.order.forEach { it.renamed(old, now) }
        // The clips still to come on the wall too, or later rounds would go back to the old name.
        wall?.replace { c -> if (c.video.key == old.key || c.video.uri == old.uri) c.copy(video = now) else c }
    }

    internal fun onVideosDeleted(gone: List<VideoRef>) {
        val keys = gone.map { it.key }.toSet()
        upNext.removeAll { it.key in keys }
        wallGone += keys
        wall?.drop(keys)
        wallPicker?.refresh()
        grid.order.toList().forEach { t ->
            when (t.mode) {
                VideoTile.Mode.CLIPS, VideoTile.Mode.EDIT -> if (!t.dropFromPlaylist(keys)) onClose(t)
                VideoTile.Mode.NORMAL -> if (t.ref?.key in keys) onClose(t)
                VideoTile.Mode.WALL -> if (!t.dropWallVideos(keys)) onClose(t)
            }
        }
    }

    /** 🗑 Videos deleted while the clip wall plays: their clips are left out from then on. */
    private val wallGone = HashSet<String>()

    override fun onResume() {
        super.onResume()
        // ⚙ Screenshots allowed or blocked may have changed while this player was away (Settings).
        if (isPrivate) guard.create() else app.videobrowser.player.ui.Secure.apply(this)
        if (!isPrivate) app.videobrowser.player.ui.Walkthroughs.attach(this)
        // 🌙 Night sound may have been turned on or off in ⚙ Settings meanwhile.
        if (::grid.isInitialized) grid.order.forEach { it.applyNight() }
    }

    override fun onPause() {
        app.videobrowser.player.ui.Walkthroughs.detach(this)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ✏ A rename (also one Android asked about while this screen was being recreated) shows here.
        actions.onRenamed = { old, now -> renamed(old, now) }
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else app.videobrowser.player.ui.Secure.apply(this)
        applyOrientation()

        root = FrameLayout(this)
        grid = TileGrid(this) { onUserActivity() }
        clipPanel = ClipPanel(this, this).apply { visibility = View.GONE }
        editPanel = EditPanel(this, this).apply { visibility = View.GONE }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // ▦ The All tiles strip lies over the bottom of the tiles: the grid keeps its size, so no
            // tile moves (under a finger, even) when the controls come and go.
            addView(FrameLayout(this@PlayerActivity).apply {
                addView(grid, flp(MATCH, MATCH))
                addView(buildWallBar().also { wallBar = it }, flp(MATCH, dp(WALL_BAR_DP), android.view.Gravity.BOTTOM))
            }, lp(MATCH, 0, 1f))
            addView(clipPanel, lp(MATCH, WRAP))
            addView(editPanel, lp(MATCH, WRAP))
        }
        playerColumn = column
        root.addView(column, flp(MATCH, MATCH))
        struggleBar = buildStruggleBar()
        root.addView(struggleBar, flp(MATCH, WRAP, android.view.Gravity.TOP))
        morePanel = MorePanel(this) { scheduleHide() }
        root.addView(morePanel, flp(MATCH, MATCH))
        pickerBox = FrameLayout(this).apply { visibility = View.GONE }
        root.addView(pickerBox, flp(MATCH, MATCH))
        kidsLock = KidsLock(this) { setControls(true) }
        root.addView(kidsLock, flp(MATCH, MATCH))
        setContentView(root)
        // 🔒 A video hidden while this plays (as background sound, say): closed at once, with its
        // notification and lock-screen controls, not only once the screen comes back.
        if (!isPrivate) Store.addListener(privacyWatch)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            column.setPadding(cut.left, cut.top, cut.right, cut.bottom)
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            pickerBox.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            morePanel.setPadding(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // Locked for kids: Back does nothing (but show how to unlock).
                    kidsLock.locked -> kidsLock.showHint()
                    miniControls != null -> closeMini()
                    morePanel.showing -> morePanel.hide()
                    pickerBox.visibility == View.VISIBLE -> hidePicker()
                    clipPanel.visibility == View.VISIBLE -> hideClips()
                    editPanel.visibility == View.VISIBLE -> hideEdit()
                    else -> finish()
                }
            }
        })

        PlayQueue.addListener(queueChanged)
        app.videobrowser.player.edits.Exports.addSwapListener(swapped)
        Store.addRelocateListener(relocated)
        app.videobrowser.player.edits.Exports.addListener(jobsChanged)
        if (privateRefused()) {
            // The private area is locked, or open with the 🎭 decoy PIN: open nothing (not even for the
            // moment before the lock closes this), whatever asked for it or was on screen before.
            finish()
            return
        }
        // Recreated by Android (e.g. after being reclaimed in the background): the videos that were on
        // screen, not the ones first opened. Otherwise what the intent asks for.
        val restored = savedInstanceState?.let { restoreTiles(it) } == true
        if (restored) savedInstanceState?.let { b -> androidx.core.os.BundleCompat.getParcelableArrayList(b, STATE_UP_NEXT, VideoRef::class.java)?.let { upNext.addAll(it) } }
        if (savedInstanceState?.getBoolean(STATE_KIDS_LOCK) == true) lockForKids()
        if (!restored && !handleIntent(intent)) {
            Toast.makeText(this, "Nothing to play", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (savedInstanceState?.getBoolean("miniLibrary") == true) openMini()
        if (intent.getBooleanExtra(EXTRA_PRACTICE, false) && !isPrivate) startPractice()
        else root.postDelayed({ firstTips() }, 900)
    }

    /* ---------- 💡 tips and 👆 gesture practice ---------- */

    /** The first time the player is used: what its main buttons are. */
    /** 💡 What the player's buttons do: from ⋯ → What the buttons do ([force]), or once if tips are on. */
    internal fun firstTips(force: Boolean = false) {
        if (isFinishing || isDestroyed || practice != null || wall != null || kidsLock.locked) return
        if (force) setControls(true)
        if (app.videobrowser.player.ui.Tips.show(this, "player", listOf(
                app.videobrowser.player.ui.Tips.Step("tile:more", "⋯ has everything else for this video, in groups: clips and edits, playback, picture, sharing."),
                app.videobrowser.player.ui.Tips.Step("tile:clips", "✂ marks a part of the video as a clip, to loop or save."),
                app.videobrowser.player.ui.Tips.Step("tile:add", "＋ adds another video beside this one (up to ${TileMath.MAX_TILES})."),
                app.videobrowser.player.ui.Tips.Step(null, "Touch the video itself: tap to pause, double-tap a side to jump, pinch to zoom. ❓ Help → Practice the gestures goes through them one by one."),
            ), force = force, helpTopic = "gestures")
        ) setControls(true)
    }

    private var practice: Practice? = null

    /** 👆 The gesture practice card over the (practice) video. */
    private fun startPractice() {
        val tile = grid.order.firstOrNull() ?: return
        endPractice(close = false)
        val p = Practice(this, tile) { endPractice(close = true) }
        practice = p
        root.addView(p, root.indexOfChild(morePanel), flp(MATCH, WRAP, android.view.Gravity.TOP).apply { setMargins(dp(10), dp(64), dp(10), 0) })
        setControls(true)
    }

    private fun endPractice(close: Boolean) {
        practice?.let { it.release(); root.removeView(it) }
        practice = null
        if (close) finish()
    }

    /** For tests: the gesture practice showing. */
    internal fun practiceCard() = practice

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("miniLibrary", miniControls != null)
        outState.putBoolean(STATE_KIDS_LOCK, ::kidsLock.isInitialized && kidsLock.locked)
        if (upNext.isNotEmpty()) outState.putParcelableArrayList(STATE_UP_NEXT, ArrayList(upNext))
        if (wall != null) return // a clip wall starts afresh
        val tiles = grid.order.mapNotNull { it.saveState() }
        if (tiles.isEmpty()) return
        outState.putParcelableArrayList(STATE_TILES, ArrayList(tiles))
        outState.putInt(STATE_AUDIBLE, grid.order.indexOf(audible))
    }

    private fun restoreTiles(b: Bundle): Boolean {
        val tiles = androidx.core.os.BundleCompat.getParcelableArrayList(b, STATE_TILES, Bundle::class.java)
        if (tiles.isNullOrEmpty()) return false
        val saved = tiles.take(TileMath.MAX_TILES)
        // A video hidden in the private area since (from the library, say) doesn't come back outside it.
        val kept = saved.filter { restorable(it) }
        if (kept.isEmpty()) { refusePrivate(); return true }
        if (kept.size < saved.size) {
            Toast.makeText(this, "A video now in VB Player's private area was closed. Open it there.", Toast.LENGTH_LONG).show()
        }
        for (t in kept) addTile().restoreState(t)
        val was = saved.getOrNull(b.getInt(STATE_AUDIBLE, -1))
        audible = when {
            was == null -> null
            was in kept -> grid.order.getOrNull(kept.indexOf(was))
            // Its video didn't come back: the sound goes to the first, as when a video is closed.
            else -> grid.order.firstOrNull()
        }
        paintAllSound()
        return true
    }

    /** May a saved tile come back on this screen? Outside the private area, not with a video (or an edit) that's private now. */
    private fun restorable(t: Bundle): Boolean {
        if (isPrivate) return true
        val e = VideoTile.savedEdit(t)
        if (e != null && Store.isPrivateEdit(e)) return false
        return VideoTile.savedVideos(t).all { allowed(it) }
    }

    /**
     * A link from another app into VB Player's own storage: its file provider (how it shares the
     * private videos it made) or a file in its data folder. No other app has a reason to send one,
     * and this screen would open it with VB Player's own access, so such links are refused.
     */
    private fun isOwnFile(uri: Uri): Boolean {
        // ("0@name" is the same storage, for the phone's first user.)
        if (uri.scheme == "content") return uri.authority?.substringAfterLast('@').let { it == "$packageName.files" || it == "$packageName.vault" }
        if (uri.scheme != "file") return false
        val path = uri.path ?: return false
        val f = runCatching { java.io.File(path).canonicalPath }.getOrNull() ?: return true
        val own = listOfNotNull(applicationInfo.dataDir, filesDir.parent, cacheDir.parent)
            .mapNotNull { runCatching { java.io.File(it).canonicalPath }.getOrNull() }
        return own.any { f == it || f.startsWith(it + java.io.File.separator) }
    }

    /**
     * Outside the private area, private videos don't play: those hidden in VB Player, and the
     * private videos it made (whose files only it can read). Asked for by name too, since this
     * screen can be started by other apps.
     */
    /**
     * A private player has nothing to show: the area is locked, or it was opened with the 🎭 decoy
     * PIN, which shows the private area empty. This screen can be started by other apps, so the
     * request saying "private" is never enough.
     */
    private fun privateRefused() = isPrivate && (!Privacy.unlocked || Privacy.decoy)

    private fun allowed(ref: VideoRef): Boolean {
        if (isPrivate) return Privacy.unlocked && !Privacy.decoy
        val u = Uri.parse(ref.uri)
        val shared = u.scheme == "content" && u.authority?.substringAfterLast('@') == "$packageName.files"
        // isPrivateNow follows a video moved or renamed since this reference was made (a queued one, say).
        return !shared && !Store.isPrivate(ref.key) && !Store.isPrivateUri(ref.uri) && !Store.isPrivateNow(ref) &&
            !app.videobrowser.player.edits.VideoFiles.isPrivateFile(this, ref.uri)
    }

    private fun refusePrivate() {
        // 🔒 What was looked up and turned down isn't said to be hidden. (Closing the last tile closes the player.)
        waiting?.let { t ->
            waiting = null
            Toast.makeText(this, "That can't be opened right now", Toast.LENGTH_LONG).show()
            onClose(t)
            return
        }
        Toast.makeText(this, "That video is in VB Player's private area. Open it there.", Toast.LENGTH_LONG).show()
        finish()
    }

    /** Opens what the intent asks for; false if there was nothing. */
    private fun handleIntent(i: Intent): Boolean {
        app.videobrowser.player.util.CrashLog.note("player: opened by ${i.action ?: "VB Player"} ${i.data?.scheme ?: ""} ${i.type ?: ""}".trim())
        when {
            // 🖥 A stored video's address is VB Player's own: no other app has one to open.
            i.action == Intent.ACTION_VIEW && i.data?.scheme.equals("vbstore", ignoreCase = true) -> return false
            i.action == Intent.ACTION_VIEW && i.data != null -> {
                return openFrom(LinkCheck.plain(i.data!!), i.type)
            }
            i.action == Intent.ACTION_SEND -> {
                val uri = IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java) ?: return false
                if (uri.scheme.equals("vbstore", ignoreCase = true)) return false
                return openFrom(LinkCheck.plain(uri), i.type)
            }
            i.getStringExtra(EXTRA_MODE) == MODE_WALL -> {
                return startWall(i.getIntExtra(EXTRA_MIN_STARS, 0), i.getStringExtra(EXTRA_QUERY) ?: "", i.getBooleanExtra(EXTRA_IN_ORDER, false), i.getStringExtra(EXTRA_TAG) ?: "")
            }
        }
        i.getStringExtra(EXTRA_EDIT)?.let { id ->
            val e = Store.edit(id) ?: return false
            // A private edit only plays from the private area.
            if (!isPrivate && (Store.isPrivateEdit(e) || e.parts.any { !allowed(it.video) })) return false
            if (e.hasLayers || (e.blend && e.fadeMs > 0 && e.parts.size > 1)) {
                startActivity(Intent(this, app.videobrowser.player.edits.LayerPreviewActivity::class.java)
                    .putExtra(EXTRA_EDIT, e.id).putExtra(EXTRA_PRIVATE, isPrivate).putExtra(EXTRA_EDIT_AT, i.getLongExtra(EXTRA_EDIT_AT, 0L)))
                finish()
                return true
            }
            addTile().openEdit(e, i.getLongExtra(EXTRA_EDIT_AT, 0L).coerceIn(0L, maxOf(0L, EditPlan.totalMs(e.parts) - 1)))
            paintAllSound()
            return true
        }
        val asked = IntentCompat.getParcelableArrayListExtra(i, EXTRA_REFS, VideoRef::class.java) ?: return false
        if (asked.isEmpty()) return false
        // ⏭ Opened from a list: the videos after it there, for Up next.
        val after = if (asked.size == 1) IntentCompat.getParcelableArrayListExtra(i, EXTRA_UP_NEXT, VideoRef::class.java)?.take(UpNextMath.MAX).orEmpty() else emptyList()
        return checked(asked + after, LinkCheck.own(this, i)) { found -> openAsked(i, found.take(asked.size), found.drop(asked.size).filterNotNull()) }
    }

    /** "Open with" or Share, from another app. */
    private fun openFrom(uri: Uri, type: String?): Boolean {
        if (isOwnFile(uri)) { refusePrivate(); return true }
        val ref = MediaRepo.fromUri(this, uri, type)
        if (!allowed(ref)) { refusePrivate(); return true }
        // (A file or another app's video: its name and size were asked for just now.)
        return checked(listOf(ref), own = !ref.isRemote) { found -> found[0]?.let { openRefs(listOf(it)) } ?: refusePrivate(); true }
    }

    /**
     * 🔒 The one way videos named by an intent get into this player: [open] is given each at its place, or null for one
     * that mustn't open here. At once when all are known for sure; else they're looked up first, off the main
     * thread ([LinkCheck]), and nothing opens before all of them have an answer.
     */
    private fun checked(refs: List<VideoRef>, own: Boolean, open: (List<VideoRef?>) -> Boolean): Boolean {
        if (!LinkCheck.needed(refs, own)) return open(refs.map { r -> r.takeIf(::allowed) })
        // An empty tile meanwhile: it can be closed, or given another video.
        val tile = addTile(); val opens = tile.opens
        val app = applicationContext
        Thread({
            val found = LinkCheck.look(app, refs, own, isPrivate, ::allowed, ::isOwnFile)
            runOnUiThread {
                // Closed, or something else was chosen for it: that stays.
                if (isFinishing || isDestroyed || tile.parent == null || tile.opens != opens) return@runOnUiThread
                if (privateRefused()) { finish(); return@runOnUiThread }
                waiting = tile
                // (Asked again: one may have been hidden since.)
                if (!open(found.map { r -> r?.takeIf(::allowed) })) refusePrivate()
                waiting = null
                // Left the app meanwhile: opened, but not playing in the background.
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) grid.order.forEach { it.pause() }
            }
        }, "vb-open").start()
        return true
    }
    /** The empty tile of [checked], while what was looked up goes into it. */
    private var waiting: VideoTile? = null

    /** [asked]: the intent's videos in order, null where one mustn't open here. */
    private fun openAsked(i: Intent, asked: List<VideoRef?>, after: List<VideoRef>): Boolean {
        // ✂ An edit made elsewhere (🔎 Found's ▶), not saved yet: opened to check, like ✂ Keep the action.
        val starts = i.getLongArrayExtra(EXTRA_DRAFT_STARTS)
        val ends = i.getLongArrayExtra(EXTRA_DRAFT_ENDS)
        if (starts != null && ends != null) {
            if (starts.size != asked.size || ends.size != asked.size) return false
            val parts = asked.indices.mapNotNull { n -> asked[n]?.takeIf { ends[n] > starts[n] }?.let { EditPart(it, starts[n], ends[n]) } }
            if (parts.isEmpty()) { refusePrivate(); return true }
            val name = EditPlan.freeName(i.getStringExtra(EXTRA_DRAFT_NAME)?.takeIf { it.isNotBlank() } ?: "Found", takenEditNames(), "found")
            val tile = addTile()
            tile.openEdit(Edit(Store.newEditId(), name, parts), atMs = 0, draft = true)
            paintAllSound()
            root.post { if (!isDestroyed && tile.mode == VideoTile.Mode.EDIT) onEdit(tile) }
            val videos = parts.distinctBy { it.video.key }.size
            Toast.makeText(this, "✂ ${parts.size} part${if (parts.size == 1) "" else "s"} from $videos video${if (videos == 1) "" else "s"}. Check it, then ⋯ → Save the edit as a video file", Toast.LENGTH_LONG).show()
            return true
        }
        val refs = asked.filterNotNull()
        if (refs.isEmpty()) { refusePrivate(); return true }
        // 📃 A playlist: one tile, each video whole, one after another, round and round.
        i.getStringExtra(EXTRA_LIST)?.let { name ->
            addTile().openClips(refs, list = name)
            paintAllSound()
            return true
        }
        if (i.getBooleanExtra(EXTRA_LOOP_CLIPS, false)) {
            // One tile: each video's clips (or the whole video), one after another, round and round.
            val t = addTile()
            t.openClips(refs)
            // ▤ Started from a clip picked in a list.
            i.getStringExtra(EXTRA_START_CLIP)?.let { t.jumpToClip(it) }
            paintAllSound()
            return true
        }
        val loopEnd = i.getLongExtra(EXTRA_LOOP_END, -1)
        if (loopEnd > 0) {
            val start = i.getLongExtra(EXTRA_LOOP_START, 0)
            val times = i.getIntExtra(EXTRA_LOOP_TIMES, -1)
            val zs = i.getFloatExtra(EXTRA_ZOOM_S, 1f)
            // (A time is one video's: it never goes over to the next.)
            openRefs(listOf(asked[0] ?: run { refusePrivate(); return true })) { tile, r ->
                tile.open(r, loopSpec = VideoTile.Loop(start, loopEnd, times, i.getStringExtra(EXTRA_LOOP_LABEL) ?: "Clip"))
                if (zs > 1.001f) tile.presetZoom(Zoom(zs, i.getFloatExtra(EXTRA_ZOOM_X, 0.5f), i.getFloatExtra(EXTRA_ZOOM_Y, 0.5f)))
            }
            return true
        }
        // 🗺 Tapped on the map: the video from that moment of its flight.
        val at = i.getLongExtra(app.videobrowser.player.ui.FlightMapActivity.EXTRA_AT, -1)
        if (at >= 0) {
            openRefs(listOf(asked[0] ?: run { refusePrivate(); return true })) { tile, r -> tile.open(r, startMs = at) }
            return true
        }
        openRefs(refs, whole = i.getBooleanExtra(EXTRA_WHOLE, false))
        upNext.clear(); upNext.addAll(after)
        // ✂ Opened to mark what to take out (a finished job's ✂): the clip tools, marking parts to remove.
        if (i.getBooleanExtra(EXTRA_MARK_REMOVE, false)) root.post {
            val t = tiles.firstOrNull() ?: return@post
            if (isDestroyed || t.mode != VideoTile.Mode.NORMAL) return@post
            onClips(t)
            clipPanel.setRemoveMode(true)
        }
        return true
    }

    /**
     * [whole]: play the whole videos even if they're set to loop their clips (My clips → Play the whole video).
     * [open] starts one in its tile. 🔒 Only for videos that came through [checked].
     */
    private fun openRefs(refs: List<VideoRef>, whole: Boolean = false, open: (VideoTile, VideoRef) -> Unit = { t, r -> if (whole) t.open(r) else openRemembered(t, r) }) {
        for (r in refs.take(TileMath.MAX_TILES)) open(addTile(), r)
        paintAllSound()
    }

    /** A video set to loop its clips opens that way (until played normally again). */
    private fun openRemembered(tile: VideoTile, r: VideoRef) {
        if (Store.loopsClips(r.key) && Store.loopableClips(r.key).isNotEmpty()) tile.openClips(listOf(r)) else tile.open(r)
    }

    /** 🔁 Loop the clips: this video's clips, A–B, C–D, ..., round and round; remembered for next time. */
    fun loopClipsOf(tile: VideoTile) {
        val r = tile.ref ?: return
        val n = Store.loopableClips(r.key).size
        if (n == 0) {
            Toast.makeText(this, "Save a clip first: ✂, set A and B, then ★ Save clip", Toast.LENGTH_LONG).show()
            return
        }
        if (clipPanel.tile === tile) hideClips()
        if (editPanel.tile === tile) hideEdit()
        Store.setLoopClips(r, true)
        tile.openClips(listOf(r))
        Toast.makeText(this, "Looping ${if (n == 1) "its clip" else "its $n clips"}. It opens this way next time too; tap ✕ on the loop to play it normally.", Toast.LENGTH_LONG).show()
    }

    private fun addTile(): VideoTile {
        waiting?.let { waiting = null; return it }
        app.videobrowser.player.util.CrashLog.note("player: video ${grid.order.size + 1} added${if (isPrivate) " (private area)" else ""}")
        val t = VideoTile(this, this)
        grid.add(t)
        if (audible == null && grid.order.size == 1 && !Prefs.startMuted) audible = t
        tilesChanged()
        // 📉 More than the phone's video decoders take at once: said once.
        if (!warnedTooMany && StruggleMath.tooMany(grid.order.size, decoderMax)) {
            warnedTooMany = true
            Toast.makeText(this, "This phone's video decoders take about $decoderMax videos at once: more may stutter or not start.", Toast.LENGTH_LONG).show()
        }
        t.setControlsVisible(controlsShown, animate = false)
        t.setIdle(!controlsShown)
        return t
    }

    /* ---------- clip wall ---------- */

    /** [tag]: 🏷 only clips with this tag, kept apart from [query]'s words (a tag may have spaces: "best of"). */
    private fun startWall(minStars: Int, query: String, inOrder: Boolean, tag: String = ""): Boolean {
        wallMinStars = minStars; wallQuery = query; wallTag = tag; wallInOrder = inOrder
        // ▦ From the Wall tab, one playlist: only its videos' clips.
        wallPlaylist = intent.getStringExtra(EXTRA_PLAYLIST)
        val clips = wallClips()
        if (clips.isEmpty()) {
            Toast.makeText(this, "No clips to show yet. Save some with ✂ in the player.", Toast.LENGTH_LONG).show()
            return false
        }
        val q = WallQueue(clips, { it.video.key }, shuffle = !inOrder)
        wall = q
        // ▦ A playlist's wall starts with as many tiles as it had when last left.
        val n = if (inOrder) 1 else WallMath.startTiles(wallPlaylist?.let { Prefs.wallTilesFor(it) } ?: 0, Prefs.wallTiles, clips.size, TileMath.MAX_TILES)
        for (c in q.firstPicks(n)) addTile().openWall(c)
        paintAllSound()
        return true
    }

    /** Every clip this wall could show, those ✕ taken off it too. */
    private fun wallPool(): List<ClipRef> =
        // From the Clips tab with the private clips showing: those and the ordinary ones (this player is private).
        if (isPrivate && intent.getBooleanExtra(EXTRA_ALL_CLIPS, false))
            (Store.allClips(private = false) + Store.allClips(private = true)).sortedByDescending { it.clip.created }
        else Store.allClips(private = isPrivate)

    /** The clips the wall plays now: as asked when it began, or 🏷 / ▦ as chosen since. */
    private fun wallClips(): List<ClipRef> {
        val words = WallClipPicker.wordsOf(wallQuery)
        val inList = wallPlaylist?.let { id -> Store.playlist(id)?.videos?.map { it.key }?.toSet() ?: emptySet() }
        val tag = wallTag
        return wallPool().filter { c -> !c.clip.offWall &&
            (inList == null || c.video.key in inList) && c.video.key !in wallGone &&
            // ★ A shortcut made while ratings were on asks for stars: only counted while they still are.
            c.clip.rating >= (if (Prefs.clipStars) wallMinStars else 0) && (tag.isEmpty() || TagMath.matches(c.clip.tags, "#$tag")) && c.matches(words)
        }.let { list -> if (wallInOrder) list.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start })) else list }
    }

    /**
     * 🏷 / ▦ While the wall plays: another category ([tag], "" for every one) or playlist ([playlist],
     * null for every clip). Each tile not 📌 pinned moves on to one of those clips.
     */
    internal fun showOnWall(tag: String, playlist: String?) {
        if (wall == null) return
        val was = Triple(wallTag, wallPlaylist, wall)
        rememberWallTiles()
        wallTag = tag; wallPlaylist = playlist
        val clips = wallClips()
        if (clips.isEmpty()) {
            wallTag = was.first; wallPlaylist = was.second
            Toast.makeText(this, "No clips there", Toast.LENGTH_SHORT).show()
            return
        }
        wall = WallQueue(clips, { it.video.key }, shuffle = !wallInOrder)
        grid.order.filter { it.pinned }.forEach { it.forgetWallTrail() }
        grid.order.filter { !it.pinned }.forEach { t -> nextClip(t)?.let { t.openWall(it) } ?: onClose(t) }
        Toast.makeText(this, wallLabel(), Toast.LENGTH_SHORT).show()
    }

    /** ✕ Every clip the owner took off the wall (this area's), the newest first. */
    private fun clipsOffWall(): List<ClipRef> = wallPool().filter { it.clip.offWall && allowed(it.video) }

    /**
     * ✕ These clips leave the wall, now and every time after. They stay saved, and still loop with
     * their videos; a tile showing one moves on, or closes if the wall has nothing else for it.
     */
    internal fun takeOffWall(clips: List<ClipRef>, said: String) {
        if (wall == null || clips.isEmpty()) return
        val ids = clips.mapTo(HashSet()) { it.video.key to it.clip.id }
        val showing = grid.order.mapNotNull { t -> t.wallClip?.takeIf { (it.video.key to it.clip.id) in ids }?.let { t to it } }
        Store.setOffWall(clips, true)
        val gone: (ClipRef) -> Boolean = { (it.video.key to it.clip.id) in ids }
        wall?.dropWhere(gone)
        wallPicker?.refresh()
        // No more tiles than clips left: the one emptied closes rather than repeat what another shows.
        val left = wallClips().count { allowed(it.video) }
        var walls = grid.order.count { it.mode == VideoTile.Mode.WALL }
        val emptied = showing.mapTo(HashSet()) { it.first }
        val shut = grid.order.toList().filter { t -> ((t in emptied && walls > left) || !t.dropWallClips(gone)).also { if (it) walls-- } }
        if (shut.size == grid.order.size) Toast.makeText(this, "That was the last clip on the wall. ▦ Wall has “Taken off the wall” to bring clips back.", Toast.LENGTH_LONG).show()
        shut.forEach { onClose(it) }
        if (isFinishing) return
        grid.undoBar("✕ $said") {
            putOnWall(clips)
            // Back where they were, on the tiles still there.
            for ((t, c) in showing) if (t in grid.order && t.mode == VideoTile.Mode.WALL && allowed(c.video)) t.playWallClip(c.copy(clip = c.clip.copy(offWall = false)))
        }
        onUserActivity()
    }

    /** ↩ Clips taken off the wall earlier come back to it. */
    internal fun putOnWall(clips: List<ClipRef>) {
        Store.setOffWall(clips, false)
        val ids = clips.mapTo(HashSet()) { it.video.key to it.clip.id }
        wall?.add(wallClips().filter { (it.video.key to it.clip.id) in ids })
        wallPicker?.refresh()
    }

    /** ✕ from the picker or ⋯: one clip off the wall. */
    private fun takeClipOff(c: ClipRef) = takeOffWall(listOf(c), "Off the wall: ${ClipNames.shown(c.video, c.clip)}")

    /** ✕ from ⋯: every clip of this video off the wall. */
    private fun takeVideoOff(v: VideoRef) = takeOffWall(Store.wallClips(v.key).map { ClipRef(v, it) }, "Off the wall: ${v.name}")

    /** ➖ On a playlist's wall: the video leaves the playlist, and this wall with it. Its clips stay on the wall of every clip. */
    private fun takeOutOfList(v: VideoRef) {
        val p = wallPlaylist?.let { Store.playlist(it) } ?: return
        Store.removeFromPlaylist(p.id, setOf(v.key))
        wall?.drop(setOf(v.key))
        wallPicker?.refresh()
        grid.order.toList().filter { !it.dropWallVideos(setOf(v.key)) }.forEach { onClose(it) }
        Toast.makeText(this, "Out of 📃 ${p.name}: ${v.name}", Toast.LENGTH_SHORT).show()
    }

    private fun wallLabel(): String = listOfNotNull(
        wallPlaylist?.let { Store.playlist(it)?.name }?.let { "📃 $it" },
        wallTag.takeIf { it.isNotEmpty() }?.let { "#$it" },
    ).joinToString(" · ").ifEmpty { "✂ Every clip" }

    /** ▦ A playlist's wall: how many tiles it has, for next time. */
    private fun rememberWallTiles() {
        val id = wallPlaylist ?: return
        if (wall != null && !wallInOrder && grid.order.isNotEmpty()) Prefs.setWallTilesFor(id, grid.order.size)
    }

    /** 🎯 Auto-framing on or off for [tiles] (experimental: it looks at the picture about once a second). */
    private fun setAutoFrame(tiles: List<VideoTile>, on: Boolean) {
        tiles.forEach { it.autoFrame = on }
        val remote = on && tiles.any { it.ref?.onPhone == false }
        Toast.makeText(this, when {
            !on -> "Auto-frame off: pinch to zoom as usual"
            remote -> "🎯 Auto-frame on. PC videos fill the tile, centred: following the action needs a video on the phone"
            else -> "🎯 Auto-frame on: the picture fills the tile and follows faces and movement. Pinch to take over"
        }, Toast.LENGTH_LONG).show()
    }

    /* ---------- 🔎 the scene catalog ---------- */

    private fun <D : android.app.Dialog> shown(d: D): D { app.videobrowser.player.ui.PrivacyDialogs.protect(d, this); d.show(); return d }

    /** 🔎 What's in [tile]'s video: shown at once if it was scanned, else the detector is fetched (once) and the video scanned. */
    internal fun findAction(tile: VideoTile) {
        val ref = tile.ref ?: return
        if (app.videobrowser.player.catalog.Catalog.looks(this, ref.key) != null) { showFound(tile, ref); return }
        if (ref.isStored) { Toast.makeText(this, "This video is only on your PC. Bring it back to the phone to look through it.", Toast.LENGTH_LONG).show(); return }
        if (ref.durationMs <= 0) { Toast.makeText(this, "Play the video for a moment first, so VB Player knows how long it is", Toast.LENGTH_LONG).show(); return }
        app.videobrowser.player.catalog.CatalogUi.withModel(this) { scanVideo(tile, ref) }
    }

    /** For tests: the detector is a stand-in, nothing to fetch. */
    internal var catalogNeedsModel: Boolean
        get() = app.videobrowser.player.catalog.CatalogUi.needsModel
        set(v) { app.videobrowser.player.catalog.CatalogUi.needsModel = v }

    private fun scanVideo(tile: VideoTile, ref: VideoRef) {
        val d = shown(androidx.appcompat.app.AlertDialog.Builder(this).setTitle("🔎 Looking through the video")
            .setMessage("Starting…").setPositiveButton("Hide", null).setNegativeButton("Stop") { _, _ -> app.videobrowser.player.catalog.Catalog.cancel() }.create())
        app.videobrowser.player.catalog.Catalog.scan(this, ref) { scan ->
            if (isDestroyed) return@scan
            if (!scan.done) { if (d.isShowing) d.setMessage("${(scan.progress * 100).toInt()} % looked at. It goes on if you hide this."); return@scan }
            if (d.isShowing) d.dismiss()
            // 🔎 The band under the bar shows what was found at once.
            grid.order.filter { it.ref?.key == ref.key }.forEach { it.paintMarks() }
            when {
                scan.cancelled -> Unit
                scan.failed != null -> Toast.makeText(this, "Couldn't look through it: ${scan.failed}", Toast.LENGTH_LONG).show()
                tile.ref?.key == ref.key -> showFound(tile, ref)
                else -> Toast.makeText(this, "🔎 Done: ⋯ → What's in this video shows it", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 🔎 What was found: the action, the breaks and the close-ups, with what can be made of them. */
    internal fun showFound(tile: VideoTile, ref: VideoRef): androidx.appcompat.app.AlertDialog? {
        val s = app.videobrowser.player.catalog.Catalog.stretches(this, ref) ?: return null
        fun total(k: CatalogKind) = s.filter { it.kind == k }.sumOf { it.lengthMs }
        val action = s.filter { it.kind == CatalogKind.ACTION }
        val groin = s.count { it.kind == CatalogKind.CLOSE_GENITALS }; val hips = s.count { it.kind == CatalogKind.CLOSE_HIPS }
        val summary = if (action.isEmpty()) "No action found in this video." else
            "Action: ${app.videobrowser.player.util.Format.dur(total(CatalogKind.ACTION))} in ${action.size} part${if (action.size == 1) "" else "s"}\n" +
            "Breaks between: ${app.videobrowser.player.util.Format.dur(total(CatalogKind.BREAK))}\n" +
            "Close-ups: $groin of the groin, $hips of the hips"
        // 🧠 What would be skipped here, from what was learned (or chosen).
        val learned = app.videobrowser.player.catalog.Taste.skipStretches(this, ref)
        val learnedLine = if (learned.isEmpty()) "" else
            "\n\n🧠 You usually skip ${app.videobrowser.player.util.Format.dur(learned.sumOf { it.lengthMs })} of it" +
            (if (Prefs.skipLearned) " (skipped as it plays)" else " (turn on skipping below)")
        val down = app.videobrowser.player.catalog.Taste.turnedDown(this, ref).size
        val downLine = if (down == 0) "" else "\n\n👎 $down part${if (down == 1) "" else "s"} turned down in 🔎 Found: left out of ✂ Keep the action"
        // What can be done with it, as a list (one tap each), under what was found.
        val choices = ArrayList<Pair<String, () -> Unit>>()
        if (action.isNotEmpty()) choices += "✂ Keep the action (the breaks taken out)" to { keepAction(tile, ref, s) }
        if (groin + hips > 0) {
            choices += "🎯 Keep only the close-ups" to { keepAction(tile, ref, s, closeUps = true) }
            choices += "🏷 Save the close-ups as clips" to { saveCloseUps(ref, s); Unit }
        }
        if (s.any { it.kind == CatalogKind.BREAK }) choices += "⏭ Skip the breaks while watching: ${if (Prefs.skipBreaks) "on" else "off"}" to {
            Prefs.skipBreaks = !Prefs.skipBreaks
            Toast.makeText(this, if (Prefs.skipBreaks) "⏭ Breaks are skipped as videos play (where they were looked through)" else "⏭ Breaks play as they are", Toast.LENGTH_SHORT).show()
        }
        choices += "🧠 What you usually skip (learned from your skips and ★)" to { app.videobrowser.player.catalog.CatalogUi.showTaste(this); Unit }
        choices += "🔎 Found in all your videos: close-ups, action" to {
            startActivity(app.videobrowser.player.catalog.FoundActivity.intent(this, private = isPrivate))
        }
        val head = android.widget.TextView(this).apply {
            text = "🔎 What's in this video\n\n$summary$learnedLine$downLine"
            textSize = 16f
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p / 2)
        }
        val b = androidx.appcompat.app.AlertDialog.Builder(this).setCustomTitle(head)
        if (choices.isNotEmpty()) b.setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
        b.setNegativeButton("Close", null)
        return shown(b.create())
    }

    /**
     * ✂ An edit of just the action (the breaks taken out), or 🎯 [closeUps] only the close-ups,
     * opened to check before saving it.
     */
    internal fun keepAction(tile: VideoTile, ref: VideoRef, s: List<app.videobrowser.player.catalog.CatalogMath.Stretch>, closeUps: Boolean = false) {
        val kinds = if (closeUps) app.videobrowser.player.catalog.CatalogMath.CLOSE_UPS else setOf(CatalogKind.ACTION)
        // 👎 Turned down in 🔎 Found: left out.
        val verdicts = if (Store.isPrivate(ref.key)) emptyList() else app.videobrowser.player.catalog.Taste.verdicts()
        val keep = app.videobrowser.player.catalog.FoundMath.keep(s, ref.durationMs, kinds, verdicts, ref.key)
        if (keep.isEmpty()) {
            if (app.videobrowser.player.catalog.FoundMath.turnedDown(verdicts, ref.key, s.filter { it.kind in kinds }).isNotEmpty())
                Toast.makeText(this, "👎 Every part was turned down in 🔎 Found: nothing left to keep", Toast.LENGTH_LONG).show()
            return
        }
        if (clipPanel.tile === tile) hideClips()
        val name = EditPlan.uniqueName(ref.name.substringBeforeLast('.'), takenEditNames(), if (closeUps) "close-ups" else "action")
        val e = Edit(Store.newEditId(), name, keep.map { EditPart(ref, it.first, it.last) })
        tile.openEdit(e, atMs = 0, draft = true)
        onEdit(tile)
        Toast.makeText(this, "✂ ${keep.size} part${if (keep.size == 1) "" else "s"} kept. Check it, then ⋯ → Save the edit as a video file", Toast.LENGTH_LONG).show()
    }

    /** 🏷 Each close-up as a clip in the categories close-up and groin or hips. */
    internal fun saveCloseUps(ref: VideoRef, s: List<app.videobrowser.player.catalog.CatalogMath.Stretch>): Int =
        app.videobrowser.player.catalog.CatalogUi.saveCloseUps(ref, s).also { app.videobrowser.player.catalog.CatalogUi.closeUpsSaved(this, it) }

    /** 🏷 / ▦ Choose what the wall shows: every clip, a category, or a playlist. */
    private fun chooseWallShow() {
        val tags = Store.allClips(private = isPrivate).filter { !it.clip.offWall }.flatMap { it.clip.tags }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        val lists = Store.playlists(private = isPrivate).filter { p -> p.videos.any { Store.wallClips(it.key).isNotEmpty() } }
        val labels = ArrayList<String>(); val picks = ArrayList<Pair<String, String?>>()
        labels += "✂ Every clip"; picks += "" to null
        tags.forEach { (t, n) -> labels += "🏷 #$t ($n)"; picks += t to null }
        lists.forEach { p -> labels += "📃 ${p.name}"; picks += "" to p.id }
        val d = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Show on the wall (now: ${wallLabel()})")
            .setItems(labels.toTypedArray()) { _, i -> picks[i].let { (t, p) -> showOnWall(t, p) } }
            .create()
        app.videobrowser.player.ui.PrivacyDialogs.protect(d, this)
        d.show()
    }

    override fun wallAdvance() = if (wallInOrder) WallAdvance.ONCE else Prefs.wallAdvance

    override fun onClipWall() = wall != null

    override fun wallClipsOf(video: VideoRef) = wallClips().filter { it.video.key == video.key && allowed(it.video) }.sortedBy { it.clip.start }

    /** ⏱ When the wall's tiles move on by themselves. */
    internal fun chooseWallAdvance() {
        val all = WallAdvance.choices
        val d = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⏱ When does a tile move on?")
            .setSingleChoiceItems(all.map { it.label() }.toTypedArray(), all.indexOf(Prefs.wallAdvance)) { d, i -> d.dismiss(); setWallAdvance(all[i]) }
            .setNegativeButton("Cancel", null)
            .create()
        shown(d)
    }

    internal fun setWallAdvance(a: WallAdvance) {
        Prefs.wallAdvance = a
        grid.order.forEach { it.wallAdvanceChanged() }
        paintWallBar()
    }

    private var wallPicker: WallClipPicker? = null

    /** ▤ A clip of the wall's, picked for [tile] (whatever it played before). Clips played in order go on from it. */
    internal fun pickWallClip(tile: VideoTile): androidx.appcompat.app.AlertDialog? {
        fun clips() = wallClips().filter { allowed(it.video) }
        if (wall == null || clips().isEmpty()) return null
        val picker = WallClipPicker(this, ::clips, grid.order.mapNotNull { it.wallClip }, onTakeOff = ::takeClipOff) { c ->
            if (tile !in grid.order || !allowed(c.video) || c.video.key in wallGone) return@WallClipPicker
            if (wallInOrder) wall?.goOnAfter { it.video.key == c.video.key && it.clip.id == c.clip.id }
            tile.playWallClip(c, goesOnFrom = wallInOrder)
            onUserActivity()
        }
        wallPicker = picker
        return picker.show()
    }

    /* ---------- ▦ all tiles at once ---------- */

    /** ⏮ ⏯ ⏭ for the whole wall, and ⏱ when tiles move on: a strip under the tiles, over their bottom edge while the controls show. */
    private lateinit var wallBar: LinearLayout
    private lateinit var wallBarPlay: android.widget.ImageView
    private lateinit var wallBarPace: android.widget.TextView

    private fun buildWallBar() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(dp(12), 0, dp(4), 0)
        // As dark as the bottom of the tiles' own bars, which end above it.
        setBackgroundColor(0xCC000000.toInt())
        // A touch between its buttons isn't one on the tile under it.
        isClickable = true
        visibility = View.GONE
        named("wall:bar")
        addView(text("All tiles", 13f, R.color.muted))
        addView(iconButton(R.drawable.ic_prev, "All tiles: the clip before") { stepAll(-1) }.named("wall:allprev"), lp(0, WRAP, 1f))
        wallBarPlay = iconButton(R.drawable.ic_pause, "Pause all tiles") { playPauseAll() }.apply { named("wall:allplay") }
        addView(wallBarPlay, lp(0, WRAP, 1f))
        addView(iconButton(R.drawable.ic_next, "All tiles: the next clip") { stepAll(1) }.named("wall:allnext"), lp(0, WRAP, 1f))
        wallBarPace = barButton("", "When tiles move on by themselves") { chooseWallAdvance() }.apply { named("wall:pace") }
        addView(wallBarPace, lp(WRAP, WRAP))
    }

    private fun paintWallBar() {
        if (!::wallBar.isInitialized) return
        val has = wall != null && grid.order.size > 1 && !isInPictureInPictureMode &&
            clipPanel.visibility != View.VISIBLE && editPanel.visibility != View.VISIBLE
        // (The tiles' buttons make room for it whether the controls show or not, so they're in place when they come.)
        grid.barRoom = if (has) dp(WALL_BAR_DP) else 0
        val show = has && controlsShown
        wallBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val playing = grid.order.any { it.isPlaying() }
        wallBarPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        wallBarPlay.contentDescription = if (playing) "Pause all tiles" else "Play all tiles"
        wallBarPace.visibility = if (wallInOrder) View.GONE else View.VISIBLE
        wallBarPace.text = Prefs.wallAdvance.short()
    }

    /** ⏭ (1) or ⏮ (-1) on every tile showing clips; 📌 pinned ones keep theirs. */
    internal fun stepAll(by: Int) {
        val withClips = grid.order.filter { it.mode == VideoTile.Mode.WALL || it.mode == VideoTile.Mode.CLIPS }
        val tiles = withClips.filter { !it.pinned }
        if (tiles.isEmpty()) Toast.makeText(this, if (withClips.isEmpty()) "No tile is playing clips now" else "📌 Every tile with clips is pinned", Toast.LENGTH_SHORT).show()
        tiles.forEach { if (by > 0) it.next() else it.previous() }
        onUserActivity()
    }

    /** ⏯ Any tile playing: all pause. None: all play. */
    internal fun playPauseAll() {
        if (grid.order.any { it.isPlaying() }) grid.order.forEach { it.pause() } else grid.order.forEach { it.play() }
        paintWallBar()
        onUserActivity()
    }

    override fun nextClip(tile: VideoTile): ClipRef? {
        val q = wall ?: return null
        // Avoid what the other tiles show now and what they will show next.
        val onScreen = grid.order.filter { it !== tile }.flatMap { listOfNotNull(it.wallClip?.video?.key, it.upcomingClip()?.video?.key) }
        // Not a clip of a video hidden in the private area since the wall began.
        repeat(MAX_WALL_SKIPS) { val c = q.next(onScreen) ?: return null; if (allowed(c.video) && c.video.key !in wallGone) return c }
        return null
    }

    /* ---------- Host ---------- */

    override fun tileCount() = grid.order.size

    /** ⏭ This screen's queue: the private area's own in a private player. */
    override fun hasQueue() = PlayQueue.list(isPrivate).any { allowed(it) }

    /** ⏭ Up next: the videos after the one opened, in the list it was opened from. */
    private val upNext = ArrayList<VideoRef>()

    /** Tiles waiting for a queued PC video's new link (it opens when the link comes). */
    private val renewing = HashSet<VideoTile>()

    override fun nextUp(tile: VideoTile): VideoRef? {
        if (tile in renewing) return null
        if (Prefs.atEnd != "next" || grid.order.size != 1 || tile.mode != VideoTile.Mode.NORMAL) return null
        // What just played came from the list another way (the queue, picked by hand): carry on after it there.
        tile.ref?.let { r -> if (upNext.any { it.key == r.key }) { val rest = UpNextMath.rest(upNext, r); upNext.clear(); upNext.addAll(rest) } }
        // Hidden, gone private or deleted since the list was shown: passed over.
        while (upNext.isNotEmpty() && (!allowed(upNext[0]) || PlayQueue.isGone(upNext[0].key))) upNext.removeAt(0)
        return upNext.firstOrNull()
    }

    override fun playUpNext(tile: VideoTile, ref: VideoRef) {
        val rest = UpNextMath.rest(upNext, ref)
        upNext.clear(); upNext.addAll(rest)
        if (ref.isRemote && app.videobrowser.player.pc.PcBrowser.isSignedIn(this) && app.videobrowser.player.pc.PcBrowser.stale(this, ref)) renewThenOpen(tile, ref)
        else tile.open(ref)
    }

    /** For tests: what Up next holds. */
    internal fun upNextForTest(): List<VideoRef> = upNext.toList()

    override fun nextInQueue(tile: VideoTile): VideoRef? {
        while (true) {
            val next = PlayQueue.take(isPrivate) ?: return null
            // Hidden since it was queued: not here.
            if (!allowed(next)) continue
            // 🖥 A PC video that waited past its play link: a new link first (off the main thread), then it opens.
            if (next.isRemote && app.videobrowser.player.pc.PcBrowser.isSignedIn(this) && app.videobrowser.player.pc.PcBrowser.stale(this, next)) {
                // ⏭ The queue's video is on its way: Up next waits for it, never runs alongside.
                renewing += tile
                renewThenOpen(tile, next)
                return null
            }
            return next
        }
    }

    private fun renewThenOpen(tile: VideoTile, ref: VideoRef) {
        // Something else opened in the tile meanwhile: that stays, and the queued video waits for nothing.
        val asked = tile.opens
        Thread {
            val fresh = runCatching { app.videobrowser.player.pc.PcBrowser.fresh(this, ref, andFollow = false) }
            runOnUiThread {
                renewing -= tile
                fresh.getOrNull()?.let { app.videobrowser.player.pc.PcBrowser.follow(it) }
                if (isDestroyed || tile !in grid.order || tile.opens != asked) return@runOnUiThread
                fresh.exceptionOrNull()?.message?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                tile.open(fresh.getOrNull() ?: ref)
                // Left meanwhile: it waits paused, unless it's the one kept playing for its sound.
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && !(session != null && audible === tile)) tile.pause()
            }
        }.start()
    }

    private val queueChanged = { if (::grid.isInitialized) grid.order.forEach { it.refreshRepeat() } }

    /** ⏭ ⋯ → Queue: what plays after the videos now, in order; ⬆ moves one up, ✕ takes one off. */
    internal fun showQueue(): androidx.appcompat.app.AlertDialog {
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(8), 0) }
        fun paint() {
            list.removeAllViews()
            val q = PlayQueue.list(isPrivate)
            if (q.isEmpty()) list.addView(text("Nothing waiting. In the library, long-press videos → ⋯ → ⏭ Play next or ➕ Add to the queue.", 14f, R.color.muted).named("queue:empty"))
            q.forEachIndexed { i, v ->
                if (!allowed(v)) return@forEachIndexed
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(text("${i + 1}. ${v.name}", 15f, R.color.text).apply { setPadding(dp(4), dp(10), dp(4), dp(10)) }.named("queue:item$i"), lp(0, WRAP, 1f))
                    // By the video shown, not its place when this was drawn (playback may have taken one meanwhile).
                    fun now() = PlayQueue.list(isPrivate).indexOfFirst { it.key == v.key }
                    addView(iconButton(R.drawable.ic_play, "Play ${v.name} now") {
                        val pos = now()
                        val tile = audible ?: grid.order.firstOrNull()
                        if (pos >= 0 && tile != null && allowed(v)) {
                            PlayQueue.remove(isPrivate, pos)
                            dialog.dismiss()
                            playChosen(tile, v)
                        }
                    })
                    if (i < q.lastIndex) addView(pill("⬇") {
                        val index = now()
                        if (index >= 0) PlayQueue.moveUp(isPrivate, index + 1)
                    }.apply { contentDescription = "Move ${v.name} down" })
                    if (i > 0) addView(pill("⬆") { now().takeIf { it > 0 }?.let { PlayQueue.moveUp(isPrivate, it) }; paint() }.named("queue:up$i"))
                    addView(iconButton(R.drawable.ic_close, "Take ${v.name} out of the queue") { now().takeIf { it >= 0 }?.let { PlayQueue.remove(isPrivate, it) }; paint() }.named("queue:del$i"))
                }, lp(MATCH, WRAP))
            }
            if (q.isNotEmpty()) list.addView(pill("Clear the queue") { PlayQueue.clear(isPrivate); paint() }.named("queue:clear"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        }
        paint()
        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⏭ Up next")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setNegativeButton("Close", null)
            .create()
        app.videobrowser.player.ui.PrivacyDialogs.protect(dialog, this)
        dialog.show()
        // The list follows the queue while it's open (a video ending takes the next one).
        val follow = { runOnUiThread { if (dialog.isShowing) paint() } }
        PlayQueue.addListener(follow)
        // And what's hidden meanwhile (from the library beside it) leaves the list at once.
        val hidden: () -> Unit = { follow() }
        Store.addListener(hidden)
        dialog.setOnDismissListener { PlayQueue.removeListener(follow); Store.removeListener(hidden) }
        return dialog
    }
    override fun isFirst(tile: VideoTile) = grid.order.firstOrNull() === tile
    override fun isAudible(tile: VideoTile) = audible === tile

    override fun brightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        // Not set for this screen yet: start from the phone's own brightness.
        return runCatching { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }
            .getOrDefault(0.5f).coerceIn(0.01f, 1f)
    }

    override fun setBrightness(level: Float) {
        window.attributes = window.attributes.apply { screenBrightness = level.coerceIn(0.01f, 1f) }
    }

    override fun volume(): Pair<Int, Int> =
        audio.getStreamVolume(AudioManager.STREAM_MUSIC) to audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    override fun setVolume(level: Int) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }
    }

    override fun showStats() = statsOn

    override fun mayShow(video: VideoRef) = allowed(video)

    override fun onHelp() = firstTips(force = true)

    /** ⚙ Screen: "video" turns the screen to match a single video's shape. */
    override fun onVideoAspect(tile: VideoTile, aspect: Float) {
        if (Prefs.orientation != "video" || rotationLocked || grid.order.size != 1) return
        // 📱 Beside the library: turning the screen would undo the side-by-side view.
        if (app.videobrowser.player.ui.SideBySide.isBeside(this)) return
        val want = if (aspect >= 1f) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        if (requestedOrientation != want) requestedOrientation = want
    }

    private fun applyOrientation() {
        requestedOrientation = if (app.videobrowser.player.ui.SideBySide.isBeside(this)) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else when (Prefs.orientation) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    override fun toggleSound(tile: VideoTile) {
        audible = if (audible === tile) null else tile
        paintAllSound()
    }

    /** Shows who has the sound, and asks Android for it whenever a playing video has it (it may have just moved). */
    private fun paintAllSound() {
        grid.order.forEach { it.paintSound() }
        syncFocus()
        syncSession()
    }

    /* ---------- 🎧 sound in the background ---------- */

    private var session: androidx.media3.session.MediaSession? = null

    /**
     * ⚙ Keep playing the sound: a media session for the video with sound (the notification, lock
     * screen and headset controls reach it), and the service that keeps it playing in the
     * background. Never for the private area.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun syncSession() {
        val tile = audible ?: grid.order.firstOrNull()
        if (!Prefs.backgroundSound || isPrivate || tile == null || isFinishing) {
            releaseSession()
            return
        }
        val s = session
        if (s == null) {
            // Back to VB Player as it was left (like tapping its icon), from the notification or lock screen.
            val back = packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val made = androidx.media3.session.MediaSession.Builder(this, tile.player)
                .setId("vbplayer-${System.identityHashCode(this)}")
                .apply { back?.let { setSessionActivity(android.app.PendingIntent.getActivity(this@PlayerActivity, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE)) } }
                .build()
            session = made
            BackgroundSound.session = made
            // Started while VB Player is in front (Android allows playback services to start then).
            runCatching { startService(Intent(this, PlaybackService::class.java)) }
        } else {
            if (s.player !== tile.player) s.player = tile.player
            // Back in front after another player screen had the sound: this screen's session is the one again.
            if (BackgroundSound.session !== s) {
                BackgroundSound.session = s
                runCatching { startService(Intent(this, PlaybackService::class.java)) }
            }
        }
    }

    private fun releaseSession() {
        val s = session ?: return
        session = null
        // Only the screen whose session the service plays stops it: another player screen may have the sound now.
        if (BackgroundSound.session === s) {
            BackgroundSound.session = null
            runCatching { stopService(Intent(this, PlaybackService::class.java)) }
        }
        s.release()
    }

    /** For tests: the tile the media controls reach, if any. */
    internal fun sessionPlayer() = session?.player

    override fun onBack() = finish()

    /** ＋ Add: pick one video or several (on a clip wall too: each gets a tile, playing its clips). */
    override fun onAdd(tile: VideoTile) {
        if (miniControls != null) closeMini()
        showPicker()
    }

    /** ▦ On a clip wall: one more tile, with another clip from the wall. */
    private fun addClipTile() {
        if (wall == null) return
        if (grid.order.size < TileMath.MAX_TILES) {
            val t = addTile()
            nextClip(t)?.let { t.openWall(it) } ?: grid.remove(t)
            paintAllSound()
        } else Toast.makeText(this, "${TileMath.MAX_TILES} is the most", Toast.LENGTH_SHORT).show()
    }

    /** A video added to the screen: its clips loop on a clip wall (if it has any), else it plays as itself. */
    private fun openAdded(t: VideoTile, ref: VideoRef) {
        // ⏭ Picked by hand: Up next carries on after it in the list it was in, or ends if it wasn't one of them.
        val rest = if (upNext.any { it.key == ref.key }) UpNextMath.rest(upNext, ref) else emptyList()
        upNext.clear(); upNext.addAll(rest)
        if (wall != null && Store.loopableClips(ref.key).isNotEmpty()) t.openClips(listOf(ref)) else openRemembered(t, ref)
    }

    /** ＋ Add with several picked: each in a tile of its own, as many as there's room for. */
    private fun pickedSeveral(refs: List<VideoRef>) {
        if (refs.isEmpty()) return
        if (refs.size == 1 || pickFor != null) { picked(refs.first()); return }
        hidePicker()
        val room = TileMath.MAX_TILES - grid.order.size
        val adding = refs.filter { allowed(it) }.take(room.coerceAtLeast(0))
        for (r in adding) openAdded(addTile(), r)
        if (adding.size < refs.size) {
            Toast.makeText(this, "Added ${adding.size}: ${TileMath.MAX_TILES} videos is the most at once", Toast.LENGTH_LONG).show()
        }
        app.videobrowser.player.util.CrashLog.note("player: added ${adding.size} picked, ${grid.order.size} showing")
        paintAllSound()
        setControls(true)
    }

    override fun onClose(tile: VideoTile) {
        app.videobrowser.player.util.CrashLog.note("player: video closed, ${grid.order.size} showing")
        if (clipPanel.tile === tile) hideClips()
        if (editPanel.tile === tile) hideEdit()
        tile.release()
        grid.remove(tile)
        tilesChanged()
        if (lastTouched === tile) lastTouched = null
        if (audible === tile) audible = grid.order.firstOrNull()
        paintAllSound()
        if (grid.order.isEmpty()) finish()
    }

    /**
     * Back on screen: a video hidden in the private area meanwhile (from the library, say), or one
     * a loop, an edit or the clip wall has lined up, doesn't play on here.
     */
    private fun closeNowPrivate() {
        if (isPrivate) return
        val gone = grid.order.filter { t -> t.videosInPlay().any { !allowed(it) } }
        if (gone.isEmpty()) return
        Toast.makeText(this, "A video now in VB Player's private area was closed. Open it there.", Toast.LENGTH_LONG).show()
        gone.forEach { onClose(it) }
    }

    override fun onMove(tile: VideoTile) = grid.moveOn(tile)

    override fun onSolo(tile: VideoTile) {
        // 🔇 Everything muted (as videos start): so is the one kept.
        val sound = audible != null
        grid.order.filter { it !== tile }.forEach { onClose(it) }
        audible = tile.takeIf { sound || !Prefs.startMuted }
        paintAllSound()
    }

    /** ＋ Play next: pick a video to play after this tile's (as its clips, if it has any). */
    fun pickNext(tile: VideoTile) {
        if (miniControls != null) closeMini()
        pickFor = tile
        showPicker()
    }

    override fun onClips(tile: VideoTile) {
        if (tile.mode != VideoTile.Mode.NORMAL) return
        if (miniControls != null) closeMini()
        if (editPanel.visibility == View.VISIBLE) hideEdit()
        clipPanel.bind(tile)
        if (clipPanel.visibility != View.VISIBLE) clipPanel.slideUp()
        setControls(true)
        root.post { clipTips() }
    }

    /**
     * A video is ready: ⏭ Skip intro if its Main part is known; and for videos picked in the library
     * to set their Main part one after another, the clip tools ask where it really starts and ends.
     */
    override fun onVideoReady(tile: VideoTile) {
        if (tile.mode == VideoTile.Mode.NORMAL) tile.ref?.let { r ->
            // ⏱ At the speed it was last played at.
            if (Prefs.rememberSpeed) Store.speed(r.key)?.takeIf { it != tile.player.playbackParameters.speed }?.let { tile.setSpeed(it) }
            // ⏭ Its Main part is known (kept as a clip, the file untouched): the intro can be skipped in one tap.
            val main = Store.clips(r.key).firstOrNull { it.name == app.videobrowser.player.player.ClipNames.MAIN }
            if (main != null && main.start >= 3_000 && tile.loop == null && tile.position() < main.start - 1_000) {
                // Only while the tile still shows this video (it may be given another meanwhile).
                tile.offer("⏭ Skip intro") { if (tile.ref?.key == r.key && tile.mode == VideoTile.Mode.NORMAL) tile.player.seekTo(main.start) }
            } else if (!tile.offerStartOver()) tile.dropOfferNow()
        }
        // Browsing in the mini player must not put the full clip tools into its 104 dp video row.
        if (miniControls != null || grid.order.size != 1 || tile.mode != VideoTile.Mode.NORMAL || tile.loop != null) return
        val r = tile.ref ?: return
        // ✂ Picked in the library to be gone through one after another: asked whatever the setting.
        if (MainBatch.active && MainBatch.private == isPrivate && r.onPhone && !kidsLock.locked) {
            MainBatch.owner = this
            if (editPanel.visibility == View.VISIBLE) hideEdit()
            onClips(tile)
            clipPanel.askMainPart()
            return
        }
        // Otherwise never by itself: the clip tools open straight on marking A and B, and "where it
        // really starts and ends" is in their ⋮ when wanted.
    }

    /** ✂ The next video picked to set its Main part (or done: back to the library). */
    internal fun nextInMainBatch(tile: VideoTile) {
        // Hidden since it was picked: never opened in this player (as with the queue).
        var next = MainBatch.next()
        while (next != null && !allowed(next)) next = MainBatch.next()
        if (next == null) {
            Toast.makeText(this, "✓ That was the last one", Toast.LENGTH_SHORT).show()
            hideClips()
            return
        }
        hideClips()
        tile.open(next)
    }

    /** 💡 The clip tools' buttons: from their ? ([force]), or once if tips are on. */
    fun clipTips(force: Boolean = false) {
        app.videobrowser.player.ui.Tips.show(this, "clips", listOf(
            app.videobrowser.player.ui.Tips.Step("clip:trim", "Drag the A and B handles on the strip of pictures to where the clip starts and ends. A tap on the strip goes there."),
            app.videobrowser.player.ui.Tips.Step("clip:a", "Or play to where the clip should start and tap Set A; then Set B where it ends. Tap a time to type it."),
            app.videobrowser.player.ui.Tips.Step("clip:save", "★ Save clip keeps it (find it in the Clips tab). 🔁 Loop A–B repeats that part without saving."),
        ), force = force, helpTopic = "clips")
    }

    fun hideClips() {
        clipPanel.unbind()
        clipPanel.visibility = View.GONE
        paintWallBar()
        scheduleHide()
    }

    /* ---------- 🎬 edits ---------- */

    override fun onModeChanged(tile: VideoTile) {
        // The tool panels follow their tile: they close when it stops being a whole video (clips) or an edit.
        if (::clipPanel.isInitialized) clipPanel.onTileChanged()
        if (::editPanel.isInitialized) editPanel.onTileChanged()
    }

    override fun onEdit(tile: VideoTile) {
        if (tile.mode != VideoTile.Mode.EDIT) return
        if (miniControls != null) closeMini()
        if (clipPanel.visibility == View.VISIBLE) hideClips()
        editPanel.bind(tile)
        if (editPanel.visibility != View.VISIBLE) editPanel.slideUp()
        setControls(true)
        root.post { editTips() }
    }

    /** 💡 The edit tools' buttons: from their ? ([force]), or once if tips are on. */
    fun editTips(force: Boolean = false) {
        app.videobrowser.player.ui.Tips.show(this, "edits", listOf(
            app.videobrowser.player.ui.Tips.Step("edit:trim", "First, trim: drag the left handle to where the new video should start and the right one to where it should end. [ Start here and End here ] do the same at the place playing."),
            app.videobrowser.player.ui.Tips.Step("edit:save", "⬇ Save as a video makes a new video file from it. Your video itself isn't changed."),
            app.videobrowser.player.ui.Tips.Step("edit:a", "Then, to cut out a part inside: go to where it starts and tap Set A; then Set B where it ends."),
            app.videobrowser.player.ui.Tips.Step("edit:cut", "✂ Cut A–B takes that stretch out. ↩ Undo brings it back. Your video itself isn't changed."),
        ), force = force, helpTopic = "edits")
    }

    fun hideEdit() {
        editPanel.unbind()
        editPanel.visibility = View.GONE
        paintWallBar()
        scheduleHide()
    }

    /** A video's length: as the library knows it, or as learned while playing it. */
    private fun lengthOf(v: VideoRef): Long = v.durationMs.takeIf { it > 0 } ?: Store.get(v.key)?.ref?.durationMs ?: 0

    /** How long a video is, if known (0 if not). */
    internal fun videoLength(v: VideoRef) = lengthOf(v)

    /** ⬇ The edit a tile plays, saved as a video file (kept in 🎬 Edits if it wasn't yet). */
    fun saveEditAsVideo(tile: VideoTile) {
        val e = tile.edit ?: return
        export.ask(e, unsaved = tile.editDraft)
    }

    /** ⬇ A saved edit or timeline (🧩 Build in the clip tools) as a video file. */
    internal fun saveEditAsVideo(e: Edit, unsaved: Boolean = false) { export.ask(e, unsaved) }

    /** ▶ A timeline played as it will be saved (in a player of its own; Back returns here). */
    internal fun playTimeline(editId: String) =
        startActivity(editIntent(this, editId).apply { if (isPrivate) putExtra(EXTRA_PRIVATE, true) })

    /** 🧩 The Timeline tab, on [editId]. */
    internal fun openTimeline(editId: String) =
        startActivity(app.videobrowser.player.edits.TimelineActivity.intent(this, private = isPrivate, editId = editId))

    private fun takenEditNames() = (Store.edits(false) + Store.edits(true)).map { it.name }

    /**
     * 🎬 Cut out boring parts: the video playing becomes an edit of itself (saved at the first cut),
     * with the edit tools open.
     */
    fun makeEdit(tile: VideoTile) {
        val r = tile.ref ?: return
        val d = tile.duration()
        if (d < EditPlan.MIN_PART_MS) {
            Toast.makeText(this, "Wait until the video has loaded", Toast.LENGTH_SHORT).show()
            return
        }
        if (clipPanel.tile === tile) hideClips()
        val e = Edit(Store.newEditId(), EditPlan.defaultName(r, takenEditNames()), listOf(EditPart(r, 0, d)))
        tile.openEdit(e, atMs = tile.position(), draft = true)
        onEdit(tile)
        Toast.makeText(this, "Drag the strip's handles to trim the start and end; A and B cut out parts inside", Toast.LENGTH_LONG).show()
    }

    /** 🎬 Keeps what a clips loop plays (each video's clips, in order) as an edit, and plays on as that. */
    fun saveLoopAsEdit(tile: VideoTile) {
        val segs = tile.loopSegments
        val parts = EditPlan.fromSegments(segs) { lengthOf(it) }
        if (parts.isEmpty()) {
            Toast.makeText(this, "Nothing to keep yet", Toast.LENGTH_SHORT).show()
            return
        }
        // Carry on from the same place: the parts kept before the one playing, and how far into it.
        val kept = EditPlan.fromSegments(segs.take(tile.player.currentMediaItemIndex)) { lengthOf(it) }.size
        val at = EditPlan.startOf(parts, kept) + tile.position()
        val e = app.videobrowser.player.edits.EditSaves.save(this, Edit(Store.newEditId(), EditPlan.defaultName(parts.first().video, takenEditNames()), parts)) ?: return
        tile.openEdit(e, atMs = at)
        val missing = segs.size - parts.size
        Toast.makeText(
            this,
            "Saved as “${e.name}” in 🎬 My edits" + if (missing > 0) ". Left out: videos whose length isn't known yet (play them once)." else "",
            Toast.LENGTH_LONG,
        ).show()
    }

    /**
     * ⬇ The saved clips of [videos] (each once, with its zoom, in time order) made into a new video
     * file; also kept in 🎬 Edits once Save is pressed.
     */
    fun saveClipsAsVideo(videos: List<VideoRef>) {
        val clips = videos.distinctBy { it.key }.flatMap { v -> Store.clips(v.key).sortedBy { it.start }.map { v to it } }
        saveClipList(clips, videos)
    }

    /** ⬇ One saved clip as a video file of its own. */
    /** ✂ A copy of the file with just [start]..[end] (from a clip's ⋯). */
    fun trimFile(video: VideoRef, start: Long, end: Long) = app.videobrowser.player.edits.FileTools.askTrim(this, export, video, start, end)

    fun saveClipAsVideo(video: VideoRef, clip: app.videobrowser.player.data.Clip) = saveClipList(listOf(video to clip.copy(on = true)), listOf(video))

    private fun saveClipList(clips: List<Pair<VideoRef, app.videobrowser.player.data.Clip>>, videos: List<VideoRef>) {
        val parts = EditPlan.fromClips(clips)
        if (parts.isEmpty()) {
            Toast.makeText(this, "No clips to save yet: ✂, set A and B, then ★ Save clip", Toast.LENGTH_LONG).show()
            return
        }
        val first = parts.first().video
        val name = when {
            videos.distinctBy { it.key }.size > 1 -> EditPlan.uniqueName(first.name.substringBeforeLast('.') + " and more", takenEditNames(), "clips")
            // ✂ One clip: its name ("720p 01:23 Beach" if it has none of its own).
            clips.size == 1 -> EditPlan.freeName(ClipNames.shown(clips[0].first, clips[0].second), takenEditNames(), "clip")
            else -> EditPlan.defaultName(first, takenEditNames(), "clips")
        }
        export.ask(Edit(Store.newEditId(), name, parts), unsaved = true)
    }

    /** ▤ One of the video's saved clips to play: the clips loop goes on from there. */
    fun pickClip(tile: VideoTile) {
        val r = tile.ref ?: return
        app.videobrowser.player.ui.ClipChooser.show(this, r, onWhole = if (tile.mode == VideoTile.Mode.NORMAL) null else ({ tile.open(r) })) { c ->
            if (clipPanel.tile === tile) hideClips()
            if (!tile.jumpToClip(c.id)) {
                tile.openClips(listOf(r))
                tile.jumpToClip(c.id)
            }
        }
    }

    /**
     * 🎬 A saved clip on its own, in the edit tools: trim it, cut parts out, keep only a part, split
     * off smaller clips, or save it as a video file. (Saved as an edit at the first change.)
     */
    fun editClip(tile: VideoTile, clip: app.videobrowser.player.data.Clip) {
        val r = tile.ref ?: return
        if (clipPanel.tile === tile) hideClips()
        val name = EditPlan.uniqueName(r.name.substringBeforeLast('.') + " " + app.videobrowser.player.util.Format.dur(clip.start), takenEditNames(), "clip")
        val e = Edit(Store.newEditId(), name, listOf(EditPart(r, clip.start, clip.end, zoom = clip.zoom)))
        tile.openEdit(e, atMs = 0, draft = true)
        onEdit(tile)
    }

    /** ⏬ Adds a video at the end of the edit a tile plays: its clips if it has any, else all of it. */
    fun addToEdit(tile: VideoTile, ref: VideoRef) {
        val e = tile.edit ?: return
        val added = EditPlan.fromSegments(ClipPlan.segments(listOf(ref)) { Store.clips(it.key) }) { lengthOf(it) }
        if (added.isEmpty()) {
            Toast.makeText(this, "VB Player doesn't know how long that video is yet. Play it once, then add it.", Toast.LENGTH_LONG).show()
            return
        }
        if (!tile.changeEdit(e.copy(parts = e.parts + added), tile.editPosition())) return
        val clips = added.size > 1 || added[0].start > 0 || added[0].end < lengthOf(ref)
        Toast.makeText(this, "Added to the edit: ${ref.name}" + if (clips) " (its clips)" else "", Toast.LENGTH_SHORT).show()
        if (editPanel.tile === tile) editPanel.paint(force = true)
    }

    override fun onFill() {
        Prefs.fill = !Prefs.fill
        grid.order.forEach { it.refit(); it.buildButtons() }
        Toast.makeText(this, if (Prefs.fill) "Fill: edges cropped, no black bars" else "Fit: the whole picture", Toast.LENGTH_SHORT).show()
    }

    /** ⋯ Everything for a video, in groups. */
    internal fun moreMenu(tile: VideoTile): MoreMenu {
        val many = grid.order.size > 1
        val speed = tile.player.playbackParameters.speed
        val inEdit = tile.mode == VideoTile.Mode.EDIT
        val m = MoreMenu()

        // ▦ With several videos (or a clip wall), adding, moving and closing come first.
        fun videosOnScreen() {
            m.section("▦ Videos on screen")
            m.add(6, "➕", if (wall != null) "Add videos to the wall…" else "Add a video…")
            if (wall != null) m.add(43, "▦", "Add a tile with another clip")
            if (many) {
                m.add(7, "", "Move one place", icon = R.drawable.ic_swap)
                m.add(8, "", "Only this video", icon = R.drawable.ic_solo)
                m.add(11, "✕", if (tile.mode == VideoTile.Mode.WALL) "Close this tile (its clip stays on the wall)" else if (wall != null) "Remove this video from the wall" else "Close this video")
            }
            if (tile.mode == VideoTile.Mode.WALL) tile.wallClip?.let { c ->
                m.add(MORE_WALL_OFF, "✕", "Take this clip off the wall")
                val n = Store.wallClips(c.video.key).size
                if (n > 1) m.add(MORE_WALL_VIDEO_OFF, "✕", "Take this whole video off the wall ($n clips)")
                wallPlaylist?.let { Store.playlist(it) }?.let { p -> m.add(MORE_WALL_UNLIST, "➖", "Take this video out of 📃 ${p.name}") }
            }
            if (wall != null) clipsOffWall().size.let { n -> if (n > 0) m.add(MORE_WALL_BACK, "↩", "Put clips back on the wall…", "$n") }
            if (gridTiles().size in 2..4) m.add(MORE_GRID, "🧩", "Save the grid as one video…")
        }
        val videosFirst = many || wall != null
        if (videosFirst) videosOnScreen()

        m.section("✂ Clips and edits")
        if (tile.mode == VideoTile.Mode.NORMAL) m.add(1, "✂", "Clips: mark A and B")
        if (tile.mode == VideoTile.Mode.NORMAL) m.add(29, "🎬", "Cut out boring parts (make an edit)")
        if (tile.mode == VideoTile.Mode.NORMAL && !privateRefused()) {
            tile.ref?.let { video ->
                val count = Store.edits(isPrivate, video.uri).size
                if (count > 0) m.add(MORE_SAVED_EDITS, "🎬", "Saved edits using this video", count.toString())
            }
        }
        val hasClips = tile.ref?.let { r -> Store.loopableClips(r.key).isNotEmpty() } == true
        if (tile.mode == VideoTile.Mode.NORMAL && hasClips) m.add(18, "🔁", "Loop this video's clips")
        if (tile.mode == VideoTile.Mode.CLIPS) {
            m.add(2, "⏭", "Next clip")
            m.add(MORE_PREV, "⏮", "Clip before")
            m.add(20, "▶", "Play normally (stop the clips loop)")
            m.add(30, "🎬", "Save this loop as an edit")
            m.add(42, "⬇", "Save these clips as a video file…")
            if ((tile.ref?.let { app.videobrowser.player.ui.ClipChooser.clipsOf(it).size } ?: 0) > 1) m.add(44, "▤", "Pick a clip to play…")
        }
        if (tile.mode == VideoTile.Mode.NORMAL && hasClips) m.add(44, "▤", "Play one of its clips…")
        if (tile.canMark()) {
            m.add(47, "📍", "Mark this moment")
            val n = tile.marks().size
            if (n > 0) m.add(48, "📍", "Marks: jump to one…", "$n")
        }
        if (inEdit) {
            m.add(26, "✂", "Edit tools: cut out parts")
            if (tile.editParts.size > 1) m.add(2, "⏭", "Next part")
            m.add(27, "🔁", "Loop the edit", MoreMenu.onOff(tile.edit?.loop == true))
            m.add(28, "▶", "Play this video normally (leave the edit)")
            // A draft is still just the video; once changed (and saved), it can be made into a file.
            if (!tile.editDraft) m.add(31, "⬇", "Save the edit as a video file…")
        }
        if (tile.mode != VideoTile.Mode.WALL) m.add(19, "⏬", if (inEdit) "Add a video to this edit…" else "Play next (after this one)…")
        PlayQueue.size(isPrivate).let { n -> if (n > 0 || tile.mode == VideoTile.Mode.NORMAL) m.add(MORE_QUEUE, "⏭", "Up next (the queue)…", if (n > 0) "$n" else null) }
        if (tile.mode == VideoTile.Mode.WALL) {
            m.add(2, "⏭", "Next clip")
            m.add(MORE_PREV, "⏮", "Clip before")
            tile.wallClip?.let { c ->
                val n = wallClipsOf(c.video).size
                if (n > 1 || tile.sameVideo) m.add(MORE_SAME_VIDEO, "🎞", "Same video only (its $n clips)", MoreMenu.onOff(tile.sameVideo))
            }
            if (!wallInOrder) m.add(21, "⏱", "When tiles move on…", Prefs.wallAdvance.short())
            m.add(MORE_PIN, "📌", if (tile.pinned) "Unpin this tile" else "Pin this tile (keeps its clip)")
            m.add(MORE_WALL_SHOW, "🏷", "Show a category or playlist…", wallLabel())
        }
        if (wall != null) m.add(MORE_WALL_PICK, "▤", "Pick a clip from the wall…")

        m.add(MORE_AUTOFRAME, "🎯", "Auto-frame: follow the action (test)", MoreMenu.onOff(tile.autoFrame))
        if (tile.mode == VideoTile.Mode.NORMAL && tile.ref != null) {
            val found = app.videobrowser.player.catalog.Catalog.looks(this, tile.ref!!.key) != null
            m.add(MORE_CATALOG, "🔎", if (found) "What's in this video: action, close-ups" else "Find the action and close-ups", if (found) "found" else null)
        }
        if (grid.order.size > 1) m.add(MORE_AUTOFRAME_ALL, "🎯", if (grid.order.all { it.autoFrame }) "Auto-frame: off for every tile" else "Auto-frame every tile (test)")

        m.section("▶ Playback")
        m.add(3, "⏱", if (inEdit) "This part's speed" else "Speed", app.videobrowser.player.util.Format.speed(speed))
        // 🔗 Two or more whole videos: in sync.
        if (wall == null && grid.order.count { it.mode == VideoTile.Mode.NORMAL } >= 2) {
            m.add(45, "🔗", "Play in sync (as they are now)", MoreMenu.onOff(sync != null))
            m.add(46, "⇤", "Play in sync from the start")
        }
        m.add(13, "⏪", "Jump back ${tile.backSecs()} s")
        m.add(14, "⏩", "Jump ahead ${tile.fwdSecs()} s")
        if (tile.mode == VideoTile.Mode.NORMAL) m.add(9, "⏮", "Start over")
        if (tile.mode == VideoTile.Mode.CLIPS) m.add(9, "⏮", "Back to the first clip")
        if (inEdit) m.add(9, "⏮", "Back to the start of the edit")
        if (tile.mode != VideoTile.Mode.WALL) {
            m.add(32, "💬", "Subtitles…", MoreMenu.onOff(tile.subtitleFile() != null || tile.subtitleTracks().any { it.selected }))
        }
        if (tile.soundTracks().size > 1) m.add(33, "🔈", "Sound track…")
        m.add(36, "🔊", "Volume boost…", if (tile.boost > 100) "${tile.boost} %" else "Off")
        if (android.os.Build.VERSION.SDK_INT >= 28) m.add(MORE_NIGHT, "🌙", "Night sound (quiet talk louder, bangs softer)", MoreMenu.onOff(Prefs.nightSound))
        m.add(23, "🌙", "Sleep timer…", if (sleepAt > 0) "${((sleepAt - android.os.SystemClock.uptimeMillis()) / 60_000 + 1)} min left" else "Off")

        m.section("🖼 Picture")
        m.add(4, "", "Fill the tiles (crop the edges)", MoreMenu.onOff(Prefs.fill), icon = R.drawable.ic_fill)
        m.add(38, "🖼", "Shape, turn, mirror…", if (tile.look.isPlain) null else "Changed")
        if (tile.zoom.k > 1.01f) m.add(5, "🔍", "Reset the zoom")
        m.add(10, "🔄", "Lock the rotation", MoreMenu.onOff(rotationLocked))
        if (grid.order.size == 4 && !isWide()) m.add(15, "▦", "Four videos as a 2×2 grid", MoreMenu.onOff(Prefs.gridUpright))
        // 📷 Pictures go to the phone's gallery; from the private area they're kept privately instead.
        m.add(34, "📷", if (isPrivate) "Save this frame (kept private)" else "Save this frame")
        if (tile.zoom.k > 1.01f) m.add(35, "📷", if (isPrivate) "Save what's showing (kept private)" else "Save what's showing (zoomed in)")

        if (!videosFirst) videosOnScreen()

        m.section("↗ Share and more")
        val shareable = tile.ref?.let { it.isRemote || it.uri.startsWith("content://") || it.uri.startsWith("file://") } == true
        if (shareable) m.add(25, "↗", "Share or save (Drive, …)")
        // 🔐 The private player: this video in an app VB Player trusts, and nowhere else.
        if (isPrivate && (tile.mode == VideoTile.Mode.NORMAL || tile.mode == VideoTile.Mode.CLIPS) && app.videobrowser.player.ui.VaultShare.canOpen(tile.ref)) {
            app.videobrowser.player.data.TrustedApps.installed(this).forEachIndexed { i, (a, _) -> m.add(MORE_OPEN_IN + i, a.glyph, "Open in ${a.label}") }
        }
        if ((tile.wallClip?.video ?: tile.ref)?.onPhone == true) m.add(82, "📺", "Play on TV (VB TV)…")
        m.add(24, "📺", "Show on a TV (cast the screen)…")
        m.add(37, "🧒", "Lock the screen (for kids)")
        m.add(22, "📊", "Playback stats", MoreMenu.onOff(statsOn))
        m.add(16, "ℹ️", "Info")
        if (tile.mode == VideoTile.Mode.NORMAL && tile.ref?.onPhone == true) m.add(39, "✏", "Rename…")
        if (tile.mode != VideoTile.Mode.WALL && tile.ref?.onPhone == true) m.add(17, "🗑", "Delete from the phone…")

        if (!isPrivate && !many && tile.mode == VideoTile.Mode.NORMAL) m.add(80, "▣", "Mini player and library")
        if (tile.mode == VideoTile.Mode.NORMAL && tile.ref?.onPhone == true) m.add(81, "✂", "Split into separate files…")
        m.section("❓ Help")
        m.add(41, "💡", "What the buttons do")
        m.add(12, "❓", "Help and tutorials")
        if (!isPrivate) m.add(49, "🎓", "How do I…? (step by step)")
        if (!isPrivate && tile.mode == VideoTile.Mode.NORMAL) m.add(40, "👆", "Practice the gestures")
        return m
    }

    override fun onMore(tile: VideoTile, anchor: View) {
        morePanel.show((tile.wallClip?.video ?: tile.ref)?.name ?: "This video", moreMenu(tile)) { id -> onMoreItem(tile, id, anchor) }
        scheduleHide()
    }

    /** For tests and walkthroughs: is ⋯ open? */
    internal fun moreShowing() = morePanel.showing
    internal fun morePanelLabels() = morePanel.labels()
    internal fun isPrivateScreen() = isPrivate
    internal fun isWall() = wall != null
    internal fun clipToolsShowing() = clipPanel.visibility == View.VISIBLE
    internal fun editToolsShowing() = editPanel.visibility == View.VISIBLE
    /** Which of A and B are set in the clip tools (or the edit tools, when those are showing). */
    internal fun marksSet(): Pair<Boolean, Boolean> = if (editToolsShowing()) editPanel.marksSet() else clipPanel.marksSet()

    internal fun onMoreItem(tile: VideoTile, id: Int, anchor: View) {
        app.videobrowser.player.util.CrashLog.note("player: ⋯ item $id")
        if (tile !in grid.order) return
        val back = tile.backSecs()
        val ahead = tile.fwdSecs()
        when (id) {
            80 -> openMini()
            81 -> splitVideo(tile)
            1 -> onClips(tile)
            2 -> tile.next()
            3 -> chooseSpeed(tile, anchor)
            4 -> onFill()
            5 -> tile.resetZoom()
            6 -> onAdd(tile)
            7 -> onMove(tile)
            8 -> onSolo(tile)
            9 -> if (tile.mode == VideoTile.Mode.CLIPS || tile.mode == VideoTile.Mode.EDIT) { tile.player.seekTo(0, 0); tile.player.play() }
                else { tile.stopLoop(); tile.player.seekTo(0); tile.player.play() }
            10 -> toggleRotationLock()
            11 -> onClose(tile)
            12 -> Help.show(this, tutorials = !isPrivate)
            40 -> app.videobrowser.player.ui.Tutorials.practice(this)
            49 -> app.videobrowser.player.ui.Walkthroughs.chooser(this)
            41 -> root.post { firstTips(force = true) }
            43 -> addClipTile()
            45 -> if (sync != null) stopSync() else startSync(fromStart = false)
            46 -> startSync(fromStart = true)
            44 -> pickClip(tile)
            47 -> Toast.makeText(this, tile.markHere()?.let { tile.buzz(); "📍 Marked ${app.videobrowser.player.util.Format.dur(it)}" } ?: "There's a mark there already", Toast.LENGTH_SHORT).show()
            48 -> showMarks(tile)
            MORE_GRID -> showSaveGrid()
            MORE_NIGHT -> setNightSound(!Prefs.nightSound)
            MORE_QUEUE -> showQueue()
            MORE_CATALOG -> findAction(tile)
            MORE_AUTOFRAME -> setAutoFrame(listOf(tile), !tile.autoFrame)
            MORE_AUTOFRAME_ALL -> setAutoFrame(grid.order, !grid.order.all { it.autoFrame })
            MORE_PIN -> { tile.pinned = !tile.pinned; Toast.makeText(this, if (tile.pinned) "📌 This tile keeps its clip" else "This tile moves on again", Toast.LENGTH_SHORT).show() }
            MORE_WALL_SHOW -> chooseWallShow()
            MORE_WALL_OFF -> tile.wallClip?.let { takeClipOff(it) }
            MORE_WALL_VIDEO_OFF -> tile.wallClip?.let { takeVideoOff(it.video) }
            MORE_WALL_UNLIST -> tile.wallClip?.let { takeOutOfList(it.video) }
            MORE_WALL_BACK -> WallOff.show(this, isPrivate, ::clipsOffWall) { putOnWall(listOf(it)) }
            MORE_PREV -> tile.previous()
            MORE_WALL_PICK -> pickWallClip(tile)
            MORE_SAME_VIDEO -> {
                tile.sameVideo = !tile.sameVideo
                Toast.makeText(this, if (tile.sameVideo) "🎞 ⏮ and ⏭ on this tile stay with this video's clips" else "This tile shows clips of every video again", Toast.LENGTH_SHORT).show()
            }
            MORE_SAVED_EDITS -> tile.ref?.let { video ->
                if (tile.mode == VideoTile.Mode.NORMAL && !privateRefused() && allowed(video)) {
                    leavingForOwnScreen = true
                    startActivity(EditsActivity.intent(this, isPrivate, video.uri))
                }
            }
            42 -> saveClipsAsVideo(tile.videosInPlay())
            in MORE_OPEN_IN until MORE_OPEN_IN + 10 -> {
                val a = app.videobrowser.player.data.TrustedApps.installed(this).getOrNull(id - MORE_OPEN_IN)?.first
                val r = tile.ref
                if (a != null && r != null) app.videobrowser.player.ui.VaultShare.open(this, r, a) { tile.pause() }
            }
            13 -> tile.seekBy(-back * 1000L)
            14 -> tile.seekBy(ahead * 1000L)
            15 -> toggleGridLayout()
            16 -> (tile.wallClip?.video ?: tile.ref)?.let { r -> actions.showInfo(r, canRename = true) }
            39 -> tile.ref?.let { r -> actions.rename(r) }
            17 -> tile.ref?.let { r ->
                tile.pause()
                actions.confirmDelete(listOf(r))
            }
            18 -> loopClipsOf(tile)
            19 -> pickNext(tile)
            20 -> tile.stopClips()
            22 -> toggleStats()
            26 -> onEdit(tile)
            27 -> {
                val on = tile.edit?.loop != true
                tile.setEditLoop(on)
                Toast.makeText(this, if (on) "The edit starts again after its last part" else "The edit stops after its last part", Toast.LENGTH_SHORT).show()
            }
            28 -> tile.stopEdit()
            29 -> makeEdit(tile)
            32 -> chooseSubtitles(tile)
            34 -> saveFrame(tile, zoomed = false)
            35 -> saveFrame(tile, zoomed = true)
            36 -> chooseBoost(tile)
            37 -> lockForKids()
            38 -> choosePicture(tile)
            33 -> chooseSound(tile)
            30 -> saveLoopAsEdit(tile)
            31 -> tile.edit?.let { e -> export.ask(e) }
            23 -> chooseSleep()
            24 -> castScreen()
            82 -> (tile.wallClip?.let { app.videobrowser.player.remote.RemoteItem.of(it) } ?: tile.ref?.let { app.videobrowser.player.remote.RemoteItem.of(it) })?.let { item ->
                val whole = tile.wallClip == null && tile.mode == VideoTile.Mode.NORMAL
                val at = if (whole) tile.position() else 0L
                tile.player.pause()
                app.videobrowser.player.ui.TvRemoteActivity.playOnTv(this, listOf(item), isPrivate, at)
            }
            25 -> tile.ref?.let { share(it) }
            21 -> chooseWallAdvance()
        }
    }

    /* ---------- 🔗 in sync ---------- */

    /**
     * Videos playing in sync: each one's place when it began, the one leading now, and the speed
     * they all play at ([speed]: as chosen, apart from the small catch-up nudges sync gives the others).
     */
    private class Sync(val offsets: LinkedHashMap<VideoTile, Long>, var leader: VideoTile, var speed: Float)
    private var sync: Sync? = null
    /** The tile a finger last came down on. */
    private var lastTouched: VideoTile? = null

    private val syncTick = object : Runnable {
        override fun run() { if (syncStep()) root.postDelayed(this, SYNC_MS) }
    }

    /**
     * 🔗 The whole videos on screen play together: play, pause, a jump or a new speed on any one
     * (the one last touched leads) and the others follow, each kept as far apart as it was when sync
     * began ([fromStart]: all from the beginning instead).
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    internal fun startSync(fromStart: Boolean) {
        val tiles = grid.order.filter { it.mode == VideoTile.Mode.NORMAL }
        if (tiles.size < 2) return
        val leader = tiles.firstOrNull { it === lastTouched } ?: tiles.first()
        val offsets = LinkedHashMap<VideoTile, Long>()
        tiles.forEach { offsets[it] = if (fromStart) 0L else it.player.currentPosition }
        if (fromStart) tiles.forEach { it.stopLoop(); it.player.setSeekParameters(SeekParameters.EXACT); it.player.seekTo(0) }
        sync = Sync(offsets, leader, leader.player.playbackParameters.speed)
        root.removeCallbacks(syncTick)
        root.post(syncTick)
        Toast.makeText(this, "🔗 ${tiles.size} videos in sync: play, pause or move any one and the others follow. ⋯ → Play in sync turns it off.", Toast.LENGTH_LONG).show()
    }

    internal fun stopSync(quiet: Boolean = false) {
        val s = sync ?: return
        sync = null
        root.removeCallbacks(syncTick)
        s.offsets.keys.filter { it in grid.order }.forEach { it.setSpeed(s.speed) }
        if (!quiet) Toast.makeText(this, "🔗 Not in sync any more", Toast.LENGTH_SHORT).show()
    }

    /** For tests: in sync, and which tile leads. */
    internal fun syncLeaderForTest(): VideoTile? = sync?.leader

    /** Brings the others to the leader. False once sync has ended (fewer than two videos left in it). */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun syncStep(): Boolean {
        val s = sync ?: return false
        val tiles = s.offsets.keys.filter { it in grid.order && it.mode == VideoTile.Mode.NORMAL }
        if (tiles.size < 2) { stopSync(); return false }
        val lead = s.leader.takeIf { it in tiles } ?: tiles.first().also { s.leader = it; it.setSpeed(s.speed) }
        val playing = lead.player.playWhenReady
        // The leader is never nudged: a new speed on it is one chosen, for all of them.
        if (lead.player.playbackParameters.speed != s.speed) s.speed = lead.player.playbackParameters.speed
        val speed = s.speed
        val at = lead.player.currentPosition
        for (t in tiles) {
            if (t === lead) continue
            if (t.player.playWhenReady != playing) t.player.playWhenReady = playing
            val d = t.duration()
            val target = SyncMath.target(at, s.offsets.getValue(lead), s.offsets.getValue(t)).let { if (d > 0) it.coerceIn(0L, d - 1) else maxOf(0L, it) }
            val drift = t.player.currentPosition - target
            when (SyncMath.fix(drift, playing)) {
                SyncMath.Fix.NONE -> if (t.player.playbackParameters.speed != speed) t.setSpeed(speed)
                SyncMath.Fix.NUDGE -> t.setSpeed(SyncMath.speed(speed, drift))
                SyncMath.Fix.JUMP -> {
                    t.player.setSeekParameters(SeekParameters.EXACT)
                    t.ownSeekTo(target)
                    t.setSpeed(speed)
                }
            }
        }
        return true
    }

    override fun onTileTouched(tile: VideoTile) {
        lastTouched = tile
        sync?.let { s ->
            // A follower may be nudged faster or slower just now: it leads at the speed chosen.
            if (tile in s.offsets && tile !== s.leader) { s.leader = tile; tile.setSpeed(s.speed) }
        }
    }

    /** For tests: the speed the videos in sync play at. */
    internal fun syncSpeedForTest(): Float? = sync?.speed

    /* ---------- 📉 when the phone can't keep up ---------- */

    private lateinit var struggleBar: LinearLayout
    private lateinit var struggleText: android.widget.TextView
    private val decoderMax: Int? by lazy {
        runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", ignoreCase = true) } }
                .maxOfOrNull { it.getCapabilitiesForType("video/avc").maxSupportedInstances }
        }.getOrNull()
    }
    private var warnedTooMany = false
    private var lastDropCheck = 0L
    private var lastDropTotal = 0L
    private val dropRates = ArrayDeque<Double>()
    /** Asked (or acted) already, for the videos on screen now. */
    private var struggleHandled = false

    private val watchDecoders = object : Runnable {
        override fun run() { checkDecoders(); root.postDelayed(this, WATCH_MS) }
    }

    /** The videos on screen changed: watched afresh. */
    private fun tilesChanged() {
        struggleHandled = false
        dropRates.clear()
        if (::struggleBar.isInitialized) struggleBar.visibility = View.GONE
        paintWallBar()
    }

    /** Every couple of seconds: are the videos' decoders dropping pictures (the phone can't keep up)? */
    internal fun checkDecoders() {
        val now = android.os.SystemClock.elapsedRealtime()
        val total = grid.order.sumOf { it.droppedTotal }
        if (lastDropCheck > 0) {
            dropRates.addLast(StruggleMath.rate(total - lastDropTotal, now - lastDropCheck))
            while (dropRates.size > 5) dropRates.removeFirst()
        }
        lastDropCheck = now
        lastDropTotal = total
        // Meant to be playing (one stuttering may be waiting for its decoder just now).
        val playing = grid.order.filter { it.player.playWhenReady }
        if (struggleHandled || !StruggleMath.struggling(dropRates.toList(), playing.size)) return
        struggleHandled = true
        when (Prefs.smartMulti) {
            "off" -> Unit
            "pause" -> pauseUnwatched()
            else -> {
                struggleText.text = "📉 This phone can't keep up with ${playing.size} videos at once: they stutter."
                struggleBar.visibility = View.VISIBLE
            }
        }
    }

    /** The video being watched (the one with sound, or the one last touched). */
    private fun watched(): VideoTile? = audible?.takeIf { it in grid.order } ?: lastTouched?.takeIf { it in grid.order } ?: grid.order.firstOrNull()

    /** ⏸ All but the video being watched pause, so it plays smoothly; ▶ on any plays it again. */
    internal fun pauseUnwatched() {
        // 🔗 Sync would start them again (it plays them all with the leader): it ends first.
        val wasInSync = sync != null
        stopSync(quiet = true)
        val keep = watched()
        val paused = grid.order.filter { it !== keep && it.player.playWhenReady }
        paused.forEach { it.pause() }
        struggleBar.visibility = View.GONE
        if (paused.isNotEmpty()) Toast.makeText(
            this,
            "⏸ Paused ${paused.size} so the one you're watching plays smoothly${if (wasInSync) " (🔗 not in sync any more)" else ""}. ▶ on any plays it again.",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun buildStruggleBar(): LinearLayout {
        struggleText = text("", 14f, R.color.text, bold = true)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.panel_bg)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
            isClickable = true
            named("player:struggle")
            addView(struggleText, lp(MATCH, WRAP))
            addView(text("Pause the ones you're not watching, and the one you are plays smoothly. (⚙ Settings → Playback can do this by itself.)", 12f, R.color.muted), lp(MATCH, WRAP))
            addView(LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END
                addView(pill("Keep all playing") { struggleBar.visibility = View.GONE }.named("player:keepall"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                addView(pill("⏸ Pause the others", primary = true) { pauseUnwatched() }.named("player:pauseothers"))
            }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }
    }

    private fun isWide() = grid.width > grid.height

    /** Four videos on an upright screen: rows or 2×2. */
    fun toggleGridLayout() {
        Prefs.gridUpright = !Prefs.gridUpright
        grid.changed()
    }

    /* ---------- 💬 subtitles and 🔈 sound tracks ---------- */

    private fun chooseSubtitles(tile: VideoTile) {
        val own = tile.subtitleTracks()
        val file = tile.subtitleFile()
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        fun item(label: String, act: () -> Unit) { labels += label; acts += act }
        item((if (file == null && own.none { it.selected }) "✓ " else "") + "Off") { tile.subtitlesOff() }
        for (c in own) item((if (file == null && c.selected) "✓ " else "") + c.label) { tile.chooseSubtitles(c) }
        if (file != null) {
            item("✓ 📄 " + tile.subtitleFileName()) {}
            item("⏱ Timing: earlier or later…") { subtitleTiming(tile) }
        }
        item("📄 Load a subtitle file (.srt, .vtt, .ass)…") { pickSubtitles(tile) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("💬 Subtitles")
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .show()
    }

    private fun pickSubtitles(tile: VideoTile) {
        subsFor = tile
        if (isPrivate) guard.expectReturn()
        leavingForOwnScreen = true
        // Any file: phones label subtitle files inconsistently (text, unknown, …); VB Player checks what it is.
        runCatching { pickSubs.launch(arrayOf("*/*")) }.onFailure { leavingForOwnScreen = false }
    }

    /** ⏱ Moves a subtitle file earlier or later, until it matches what's said. */
    private fun subtitleTiming(tile: VideoTile) {
        val shown = text("", 20f, R.color.text, bold = true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
        }
        fun paint() { shown.text = app.videobrowser.player.util.Format.shift(tile.subtitleShift()) }
        paint()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            for ((label, ms) in listOf("−1 s" to -1000L, "−0.1 s" to -100L, "+0.1 s" to 100L, "+1 s" to 1000L)) {
                addView(barButton(label, "Move the subtitles $label") { tile.shiftSubtitles(ms); paint() }.apply { textSize = 16f })
            }
        }
        val hint = text("Too late (after the words are said)? Move them earlier (−). Too early? Later (+). Remembered for this video.", 14f, R.color.muted).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(shown, lp(MATCH, WRAP))
            addView(row, lp(MATCH, WRAP))
            addView(hint, lp(MATCH, WRAP))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⏱ Subtitle timing")
            .setView(box)
            .setPositiveButton("Done", null)
            .setNeutralButton("In step again") { _, _ -> tile.shiftSubtitles(0, reset = true) }
            .show()
    }

    /* ---------- 🖼 picture: shape, turn, mirror ---------- */

    private fun choosePicture(tile: VideoTile) {
        val l = tile.look
        val shape = LookMath.shapes.firstOrNull { it.first == l.shape }?.second ?: "As filmed"
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        fun item(label: String, act: () -> Unit) { labels += label; acts += act }
        item("Shape: $shape ▸") { chooseShape(tile) }
        item("🔄 Turn a quarter clockwise" + if (l.turn % 360 != 0) " (now ${l.turn}°)" else "") { tile.setLook(l.copy(turn = LookMath.nextTurn(l.turn))) }
        item(if (l.mirror) "✓ ⇋ Mirrored left to right" else "⇋ Mirror left to right") { tile.setLook(l.copy(mirror = !l.mirror)) }
        if (!l.isPlain) item("↩ As filmed again") { tile.setLook(app.videobrowser.player.data.Look()) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🖼 Picture (remembered for this video)")
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .show()
    }

    private fun chooseShape(tile: VideoTile) {
        val shapes = LookMath.shapes
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Shape of the picture")
            .setSingleChoiceItems(shapes.map { it.second }.toTypedArray(), shapes.indexOfFirst { it.first == tile.look.shape }.coerceAtLeast(0)) { d, i ->
                tile.setLook(tile.look.copy(shape = shapes[i].first))
                d.dismiss()
            }
            .show()
    }

    /* ---------- 🧒 kids' lock ---------- */

    /** The videos play on; touches and Back are ignored until the 🔒 button is held. */
    fun lockForKids() {
        if (pickerBox.visibility == View.VISIBLE) hidePicker()
        if (clipPanel.visibility == View.VISIBLE) hideClips()
        if (editPanel.visibility == View.VISIBLE) hideEdit()
        setControls(false)
        kidsLock.lock()
    }

    /** For tests. */
    internal fun kidsLocked() = kidsLock.locked

    /* ---------- 🔊 volume boost and 📷 frames ---------- */

    private fun chooseBoost(tile: VideoTile) {
        val choices = BoostMath.choices
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔊 Louder than the phone's top volume")
            .setSingleChoiceItems(choices.map { if (it == 100) "No boost (100 %)" else "$it %" }.toTypedArray(), choices.indexOf(tile.boost).coerceAtLeast(0)) { d, i ->
                tile.setBoost(choices[i])
                d.dismiss()
            }
            .show()
    }

    /**
     * 📷 Saves the frame showing (the video's own, full size), or just the zoomed-in part, in
     * Pictures/VB Player; a private video's stays private (🔒 Private → ⋮ → 📷 Pictures).
     */
    internal fun saveFrame(tile: VideoTile, zoomed: Boolean, done: ((Uri?) -> Unit)? = null) {
        val r = tile.ref ?: return
        val keepPrivate = isPrivate || Store.isPrivate(r.key) || app.videobrowser.player.edits.VideoFiles.isPrivateFile(this, r.uri)
        val at = tile.videoTime()
        val z = tile.currentZoom()
        val look = tile.look
        // What shows now, in case the video's own frame can't be read (taken here, on the screen's thread).
        val shown = runCatching { tile.textureView().bitmap }.getOrNull()
        val go = {
            val app = applicationContext
            Thread {
                val result = runCatching {
                    // 🖼 Shaped, turned and mirrored as it shows (the screen's copy already has its shape).
                    val exact = Frames.exact(app, r.uri, at)?.let { Frames.applyLook(it, look) }
                    val full = exact ?: shown?.let { Frames.applyLook(it, look, shape = false) } ?: throw IllegalStateException("no picture to save")
                    val pic = if (zoomed) Frames.crop(full, z) else full
                    val name = FrameMath.fileName(r.name, at)
                    if (keepPrivate) Uri.fromFile(PrivatePictures.save(app, pic, name)) to true
                    else try {
                        // Hidden while its frame was being read: it stays private after all.
                        Frames.save(app, pic, name, staysPrivate = { Store.isPrivateNow(r) }) to false
                    } catch (_: Frames.BecamePrivate) {
                        Uri.fromFile(PrivatePictures.save(app, pic, name)) to true
                    }
                }
                runOnUiThread {
                    if (!isDestroyed) {
                        val msg = when {
                            result.isFailure -> "Couldn't save the picture"
                            result.getOrNull()?.second == true -> "📷 Saved privately: 🔒 Private → ⋮ → 📷 Pictures"
                            else -> "📷 Saved in Pictures/${Frames.FOLDER}"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    done?.invoke(result.getOrNull()?.first)
                }
            }.start()
        }
        if (!keepPrivate && Build.VERSION.SDK_INT <= 28 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingFrame = go
            askWrite.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            go()
        }
    }

    private fun chooseSound(tile: VideoTile) {
        val tracks = tile.soundTracks()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔈 Sound track")
            .setSingleChoiceItems(tracks.map { it.label }.toTypedArray(), tracks.indexOfFirst { it.selected }) { d, i ->
                tile.chooseSound(tracks[i])
                d.dismiss()
            }
            .show()
    }

    private fun chooseSpeed(tile: VideoTile, anchor: View) {
        val speeds = Prefs.speedChoices
        val now = tile.player.playbackParameters.speed
        PopupMenu(this, anchor).apply {
            speeds.forEachIndexed { i, s -> menu.add(0, i, i, (if (s == now) "✓ " else "") + app.videobrowser.player.util.Format.speed(s)) }
            setOnMenuItemClickListener {
                // In an edit, the speed belongs to the part playing (and is kept in the edit).
                if (tile.mode == VideoTile.Mode.EDIT) tile.setPartSpeed(speeds[it.itemId]) else {
                    tile.setSpeed(speeds[it.itemId])
                    // ⏱ Remembered for this video (not for a loop of clips, which is many videos').
                    if (Prefs.rememberSpeed && tile.mode == VideoTile.Mode.NORMAL) tile.ref?.let { r -> Store.setSpeed(r, speeds[it.itemId]) }
                }
                true
            }
            show()
        }
    }

    /** 📊 Decoder, picture, frame rate, bit rate and dropped frames on every tile. */
    fun toggleStats() {
        statsOn = !statsOn
        grid.order.forEach { it.refreshStats() }
    }

    /** 🌙 Pauses everything after a while. */
    /** 📍 A video's marks: ⏮ ⏭, then each one (tap to go there, ✕ to delete it), and ＋ one here. */
    internal fun showMarks(tile: VideoTile): androidx.appcompat.app.AlertDialog {
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(8), 0) }
        fun paint() {
            list.removeAllViews()
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(pill("⏮ Previous") { if (!tile.toMark(next = false)) Toast.makeText(this@PlayerActivity, "No mark before this", Toast.LENGTH_SHORT).show() else dialog.dismiss() }.named("marks:prev"),
                    lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                addView(pill("Next ⏭") { if (!tile.toMark(next = true)) Toast.makeText(this@PlayerActivity, "No mark after this", Toast.LENGTH_SHORT).show() else dialog.dismiss() }.named("marks:next"),
                    lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                addView(pill("＋ Here", primary = true) { tile.markHere(); paint() }.named("marks:add"))
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
            // ✨ A few seconds around each mark, one after another, as a timeline.
            val ref = tile.ref
            if (ref != null && tile.marks().isNotEmpty()) list.addView(pill("✨ Highlight reel from the marks") {
                dialog.dismiss()
                tile.pause()
                app.videobrowser.player.edits.Highlights.ask(this, ref, isPrivate)
            }.named("marks:reel"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
            tile.marks().forEachIndexed { i, ms ->
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(text("📍 ${app.videobrowser.player.util.Format.dur(ms)}", 16f, R.color.text).apply {
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        setOnClickListener { tile.seekToMark(ms); dialog.dismiss() }
                        named("marks:go$i")
                    }, lp(0, WRAP, 1f))
                    addView(iconButton(R.drawable.ic_close, "Delete the mark at ${app.videobrowser.player.util.Format.dur(ms)}") { tile.deleteMark(ms); paint() }.named("marks:del$i"))
                }, lp(MATCH, WRAP))
            }
        }
        paint()
        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("📍 Marks in ${tile.ref?.name ?: "this video"}")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setNegativeButton("Close", null)
            .show()
        return dialog
    }

    /** 🌙 Night sound on or off, for every video (kept for next time). */
    internal fun setNightSound(on: Boolean) {
        Prefs.nightSound = on
        grid.order.forEach { it.applyNight() }
        Toast.makeText(this, if (on) "🌙 Night sound on: talking louder, loud bits softer" else "Night sound off", Toast.LENGTH_SHORT).show()
    }

    /** 🧩 The tiles a grid can be saved from: whole videos (not clips, edits or a wall), in their places. */
    private fun gridTiles(): List<VideoTile> =
        if (wall != null) emptyList() else grid.order.filter { it.mode == VideoTile.Mode.NORMAL && it.ref != null }

    /**
     * 🧩 Save the grid as one video: from where each video is now, for as long as chosen (never past
     * the shortest one's end), side by side, with one of their sounds.
     */
    internal fun showSaveGrid(): androidx.appcompat.app.AlertDialog? {
        val tiles = gridTiles().take(4)
        if (tiles.size < 2) return null
        tiles.forEach { it.pause() }
        val starts = tiles.map { it.player.currentPosition.coerceAtLeast(0) }
        val durations = tiles.map { t -> t.player.duration.takeIf { it > 0 } ?: t.ref!!.durationMs }
        val most = app.videobrowser.player.player.ExportPlan.gridLength(starts, durations, Long.MAX_VALUE)
        if (most < app.videobrowser.player.player.EditPlan.MIN_PART_MS) {
            Toast.makeText(this, "A video here is at its end: move them back a little first", Toast.LENGTH_LONG).show()
            return null
        }
        val lengths = listOf(10_000L, 30_000L, 60_000L, 300_000L).filter { it < most } + most
        var length = lengths.first { it >= minOf(30_000L, most) }
        var sound = tiles.indexOfFirst { isAudible(it) }.coerceAtLeast(0)
        val c = this
        val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(6), dp(22), 0) }
        val lengthRow = com.google.android.material.chip.ChipGroup(c).apply { isSingleSelection = true; isSelectionRequired = true }
        val soundRow = com.google.android.material.chip.ChipGroup(c).apply { isSingleSelection = true; isSelectionRequired = true }
        lengths.forEach { ms ->
            lengthRow.addView(com.google.android.material.chip.Chip(c).apply {
                text = if (ms == most) "To the shortest's end (${app.videobrowser.player.util.Format.dur(ms)})" else app.videobrowser.player.util.Format.dur(ms)
                isCheckable = true; isChecked = ms == length; named("grid:len$ms")
                setOnClickListener { length = ms }
            })
        }
        tiles.forEachIndexed { i, t ->
            soundRow.addView(com.google.android.material.chip.Chip(c).apply {
                text = "🔈 ${i + 1}. ${t.ref!!.name.substringBeforeLast('.').take(24)}"
                isCheckable = true; isChecked = i == sound; named("grid:sound$i")
                setOnClickListener { sound = i }
            })
        }
        body.addView(text("How long, from where each video is now", 13f, R.color.muted, bold = true))
        body.addView(lengthRow, lp(MATCH, WRAP))
        body.addView(text("Whose sound", 13f, R.color.muted, bold = true), lp(MATCH, WRAP).apply { topMargin = dp(6) })
        body.addView(soundRow, lp(MATCH, WRAP))
        val (cols, rows) = app.videobrowser.player.player.ExportPlan.gridLayout(tiles.size)
        body.addView(text("The ${tiles.size} videos side by side (${if (rows == 1) "in a row" else "two by two"}), each fitted in its place, all playing at once: made anew as an MP4, " +
            (if (isPrivate) "kept in the private area." else "in Movies/${app.videobrowser.player.edits.VideoFiles.FOLDER}."), 13f, R.color.muted),
            lp(MATCH, WRAP).apply { topMargin = dp(8) })
        return androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🧩 Save the grid as one video")
            .setView(android.widget.ScrollView(c).apply { addView(body) })
            .setPositiveButton("Save") { _, _ ->
                val parts = tiles.mapIndexed { i, t -> app.videobrowser.player.data.EditPart(t.ref!!, starts[i], starts[i] + length) }
                val name = "🧩 " + tiles.joinToString(" + ") { it.ref!!.name.substringBeforeLast('.').take(20) }
                export.saveGrid(name, parts, sound, isPrivate)
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { app.videobrowser.player.ui.PrivacyDialogs.protect(it, this) }
            .also { it.show() }
    }

    private fun chooseSleep() {
        val mins = intArrayOf(0, 5, 15, 30, 45, 60, 90, 120)
        val labels = mins.map { if (it == 0) "Off" else "$it minutes" }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🌙 Pause all videos after")
            .setItems(labels) { _, i -> setSleep(mins[i]) }
            .show()
    }

    /** For tests too: [minutes] 0 turns it off. */
    fun setSleep(minutes: Int) {
        root.removeCallbacks(sleep)
        sleepAt = 0
        if (minutes <= 0) { Toast.makeText(this, "Sleep timer off", Toast.LENGTH_SHORT).show(); return }
        sleepAt = android.os.SystemClock.uptimeMillis() + minutes * 60_000L
        root.postDelayed(sleep, minutes * 60_000L)
        Toast.makeText(this, "🌙 Videos pause in $minutes minutes", Toast.LENGTH_SHORT).show()
    }

    /**
     * 📺 Android's own Cast screen: shows the phone's screen on a Chromecast or a TV with Google
     * Cast / Android TV built in. (Videos marked private show black there, like screenshots.)
     */
    private fun castScreen() {
        val tries = listOf(
            Intent(android.provider.Settings.ACTION_CAST_SETTINGS),
            Intent("android.settings.WIFI_DISPLAY_SETTINGS"),
        )
        if (isPrivate) guard.expectReturn()
        leavingForOwnScreen = true
        if (tries.none { runCatching { startActivity(it) }.isSuccess }) {
            leavingForOwnScreen = false
            Toast.makeText(this, "This phone has no Cast screen. Use the Google Home app, or the TV's own app.", Toast.LENGTH_LONG).show()
        }
    }

    /** ↗ The phone's share sheet: save to Google Drive, send to another app, and so on. */
    private fun share(ref: VideoRef) {
        val send = if (ref.isRemote) {
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, ref.uri)
        } else {
            // A file named by its path (a private video VB Player made, one found among hidden files,
            // one saved on Android 8 or 9) is handed over through VB Player's file provider: other apps
            // may not be given file paths, and couldn't read some of them anyway.
            val u = Uri.parse(ref.uri)
            val stream = if (u.scheme == "file") {
                runCatching { androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", java.io.File(u.path!!)) }.getOrNull()
                    ?: run { Toast.makeText(this, "VB Player can't hand this file to other apps", Toast.LENGTH_SHORT).show(); return }
            } else {
                u
            }
            Intent(Intent.ACTION_SEND).setType("video/*")
                .putExtra(Intent.EXTRA_STREAM, stream)
                .putExtra(Intent.EXTRA_TITLE, ref.name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (isPrivate) guard.expectReturn()
        leavingForOwnScreen = true
        runCatching { startActivity(Intent.createChooser(send, "Share or save ${ref.name}")) }
            .onFailure { leavingForOwnScreen = false; Toast.makeText(this, "No app on this phone can take it", Toast.LENGTH_SHORT).show() }
    }

    /* ---------- picture-in-picture: keep watching in a small window ---------- */

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // ⚙ Not for the private area (its videos stay out of sight), and only while something plays.
        if (leavingForOwnScreen) { leavingForOwnScreen = false; return }
        if (!Prefs.pipOnLeave || isPrivate || Build.VERSION.SDK_INT < 26) return
        if (grid.order.none { it.isPlaying() }) return
        runCatching { enterPictureInPictureMode(pipParams()) }
    }

    @androidx.annotation.RequiresApi(26)
    private fun pipParams(): android.app.PictureInPictureParams {
        val tile = grid.order.firstOrNull()
        val w = (tile?.width ?: 16).coerceAtLeast(1)
        val h = (tile?.height ?: 9).coerceAtLeast(1)
        // Android allows shapes between 1:2.39 and 2.39:1.
        val r = (w.toFloat() / h).coerceIn(1 / 2.39f + 0.01f, 2.39f - 0.01f)
        return android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational((r * 1000).toInt(), 1000)).build()
    }

    /** The small window was just closed or opened up again (closed: what follows is the screen stopping). */
    private var leftPip = false

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        leftPip = !isInPictureInPictureMode
        // In the small window: just the pictures.
        if (isInPictureInPictureMode) {
            if (miniControls != null) closeMini()
            if (pickerBox.visibility == View.VISIBLE) hidePicker()
            if (clipPanel.visibility == View.VISIBLE) hideClips()
            if (editPanel.visibility == View.VISIBLE) hideEdit()
            setControls(false)
        }
    }

    private fun toggleRotationLock() {
        rotationLocked = !rotationLocked
        if (rotationLocked) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED else applyOrientation()
    }

    /* ---------- adding a video while others play ---------- */

    private fun openMini() {
        val tile = grid.order.singleOrNull() ?: return
        if (miniControls != null || isPrivate || tile.mode != VideoTile.Mode.NORMAL || tile.ref?.let(::allowed) != true) return
        if (clipPanel.visibility == View.VISIBLE) hideClips()
        if (editPanel.visibility == View.VISIBLE) hideEdit()
        if (morePanel.showing) morePanel.hide()
        val barHeight = dp(104)
        val controls = LinearLayout(this).apply {
            named("mini:controls")
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(color(R.color.surface))
            miniPlay = iconButton(R.drawable.ic_pause, "Pause mini player") { tile.togglePlay(); refreshMini() }.named("mini:play")
            addView(miniPlay)
            addView(iconButton(R.drawable.ic_solo, "Expand mini player") { closeMini() }.named("mini:expand"))
            addView(iconButton(R.drawable.ic_close, "Close player and return to library") { finish() }.named("mini:close"))
        }
        miniControls = controls
        showPicker()
        picker?.pickLimit = 1
        picker?.setPickHint("Browse videos · tap one to play")
        pickerBox.layoutParams = flp(MATCH, MATCH).apply { bottomMargin = barHeight }
        val side = dp(142)
        playerColumn.layoutParams = flp(MATCH, barHeight, android.view.Gravity.BOTTOM).apply { rightMargin = side }
        root.addView(controls, root.indexOfChild(kidsLock), flp(side, barHeight, android.view.Gravity.BOTTOM or android.view.Gravity.RIGHT))
        setControls(false)
        refreshMini()
    }

    private fun refreshMini() {
        val playing = grid.order.firstOrNull()?.player?.playWhenReady == true
        miniPlay?.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        miniPlay?.contentDescription = if (playing) "Pause mini player" else "Play mini player"
    }

    private fun closeMini() {
        miniControls?.let { root.removeView(it) }
        miniControls = null
        miniPlay = null
        pickerBox.layoutParams = flp(MATCH, MATCH)
        playerColumn.layoutParams = flp(MATCH, MATCH)
        hidePicker()
        setControls(true)
    }

    private fun playChosen(tile: VideoTile, ref: VideoRef) {
        if (!allowed(ref)) return
        val play = intent(this, listOf(ref)).putExtra(EXTRA_PRIVATE, isPrivate)
        val open: (Intent) -> Unit = { refreshed ->
            val video = androidx.core.content.IntentCompat.getParcelableArrayListExtra(refreshed, EXTRA_REFS, VideoRef::class.java)?.firstOrNull()
            if (!isFinishing && !isDestroyed && tile in grid.order && video != null && allowed(video)) openAdded(tile, video)
        }
        if (app.videobrowser.player.pc.PcLinks.needed(this, play)) app.videobrowser.player.pc.PcLinks.renewThen(this, play, open) else open(play)
    }

    private fun splitVideo(tile: VideoTile) {
        val ref = tile.ref?.takeIf { it.onPhone && allowed(it) } ?: return
        val duration = tile.duration().takeIf { it > 0 } ?: ref.durationMs
        val marks = Store.marks(ref.key).filter { it in 1 until duration }
        val at = if (marks.isEmpty()) listOf(tile.position()) else marks
        val parts = SplitFiles.parts(ref, duration, at)
        if (parts.isEmpty()) {
            Toast.makeText(this, "Move the playhead away from the ends, or add marks at the cuts.", Toast.LENGTH_LONG).show()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Split into ${parts.size} MP4 files?")
            .setMessage("Cut at ${if (marks.isEmpty()) "the playhead" else "the saved marks"}. Each section is saved separately. The original stays in place.")
            .setPositiveButton("Save files") { _, _ -> if (allowed(ref)) export.split(ref, parts) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showPicker() {
        app.videobrowser.player.util.CrashLog.note("player: picker opened")
        val p = picker ?: LibraryPanel(this, pickMode = true, privateMode = isPrivate, listener = object : LibraryPanel.Listener {
            override fun onPlay(refs: List<VideoRef>) {
                if (miniControls != null) refs.firstOrNull()?.let { picked(it) } else pickedSeveral(refs)
            }
            override fun onPick(ref: VideoRef) = picked(ref)
            override fun onBack() { if (miniControls != null) closeMini() else hidePicker() }
            override fun onRequestAccess() = askAccess.launch(MediaRepo.permissions())
        }).also {
            picker = it
            pickerBox.addView(it, flp(MATCH, MATCH))
            it.reload()
        }
        p.clearSelection()
        // As many as there's room for (with none left, one replaces the last).
        p.pickLimit = if (pickFor != null) 1 else (TileMath.MAX_TILES - grid.order.size).coerceAtLeast(1)
        p.setPickHint(
            when {
                pickFor?.mode == VideoTile.Mode.EDIT -> "Pick a video to add to the edit"
                pickFor != null -> "Pick a video to play next"
                else -> "Tap to add · long-press for several"
            },
        )
        p.refresh(keepScroll = true)
        pickerBox.visibility = View.VISIBLE
        removeCallbacksHide()
    }

    private fun hidePicker() {
        pickFor = null
        pickerBox.visibility = View.GONE
        WindowInsetsControllerCompat(window, root).hide(WindowInsetsCompat.Type.systemBars())
        scheduleHide()
    }

    private fun picked(ref: VideoRef) {
        if (miniControls != null) {
            grid.order.singleOrNull()?.let { playChosen(it, ref) }
            return
        }
        app.videobrowser.player.util.CrashLog.note("player: picked a video (${Uri.parse(ref.uri).scheme}) with ${grid.order.size} showing")
        val queueOn = pickFor?.takeIf { it in grid.order }
        hidePicker()
        // The clip tools mark times in a whole video; the tile is about to become a clips loop.
        if (queueOn != null && clipPanel.tile === queueOn) hideClips()
        if (queueOn != null && queueOn.mode == VideoTile.Mode.EDIT) {
            addToEdit(queueOn, ref)
        } else if (queueOn != null) {
            queueOn.playNext(ref)
            Toast.makeText(this, "Plays next: ${ref.name}", Toast.LENGTH_SHORT).show()
        } else if (grid.order.size >= TileMath.MAX_TILES) {
            // With the most playing, a new one replaces the last.
            openAdded(grid.order.last(), ref)
        } else {
            openAdded(addTile(), ref)
        }
        paintAllSound()
        setControls(true)
    }

    /* ---------- controls that drop away ---------- */

    override fun onUserActivity() {
        if (!controlsShown) setControls(true) else scheduleHide()
    }

    override fun controlsAway() = !controlsShown

    /** The video under a touch (window coordinates). */
    private fun tileAt(ev: MotionEvent): VideoTile? {
        val at = IntArray(2)
        return grid.order.firstOrNull { t ->
            t.getLocationInWindow(at)
            ev.x >= at[0] && ev.x < at[0] + t.width && ev.y >= at[1] && ev.y < at[1] + t.height
        }
    }

    override fun consumeWakeTap(): Boolean {
        val w = wakeTap
        wakeTap = false
        return w
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Locked for kids: touches go only to the lock (which ignores them, apart from its button).
        if (::kidsLock.isInitialized && kidsLock.locked) return super.dispatchTouchEvent(ev)
        var waiting: VideoTile? = null
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && pickerBox.visibility != View.VISIBLE) {
            if (!controlsShown) {
                wakeTap = true
                // On a picture cut off at its edges, a drag moves it to show the rest: the controls
                // come back only if it isn't one (the video sees to that), as they shrink the picture.
                val t = tileAt(ev)
                if (t?.zoom?.cutOff == true) waiting = t else setControls(true)
            } else {
                wakeTap = false
                scheduleHide()
            }
        }
        val handled = super.dispatchTouchEvent(ev)
        // The touch didn't reach the picture (a button still fading out took it): the controls come back as usual.
        if (waiting != null && !waiting.wakesLater(ev)) setControls(true)
        return handled
    }

    private fun setControls(show: Boolean) {
        controlsShown = show
        grid.order.forEach { it.setControlsVisible(show) }
        // With the controls away the videos take the room: no gaps, pictures grow to fill.
        grid.gap = if (show) dp(4) else 1
        grid.order.forEach { it.setIdle(!show) }
        grid.dividerShown = show
        paintWallBar()
        if (show) scheduleHide() else removeCallbacksHide()
    }

    private fun removeCallbacksHide() = root.removeCallbacks(hide)

    private fun scheduleHide() {
        root.removeCallbacks(hide)
        val busy = miniControls != null || pickerBox.visibility == View.VISIBLE || clipPanel.visibility == View.VISIBLE || editPanel.visibility == View.VISIBLE ||
            morePanel.showing || practice != null || app.videobrowser.player.ui.Tips.showing(this) ||
            // A walkthrough points at the buttons: they stay up.
            (app.videobrowser.player.ui.Walkthroughs.active != null && !isPrivate)
        if (!busy && grid.order.any { it.isPlaying() }) root.postDelayed(hide, Prefs.hideMs.toLong())
    }

    override fun onPlayingChanged() {
        if (miniControls != null) refreshMini()
        val any = grid.order.any { it.isPlaying() }
        if (any) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            syncFocus()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (controlsShown) scheduleHide()
        paintWallBar()
        clipPanel.onTileChanged()
        editPanel.onTileChanged()
    }

    /* ---------- audio focus: other apps' sound pauses us, and ours pauses theirs ---------- */

    /** False while another app has the sound for a while (a call, a voice note): Play has to ask again. */
    private var focusHeld = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            focusHeld = false
            grid.order.forEach { it.pause() }
        }
        if (change == AudioManager.AUDIOFOCUS_GAIN) focusHeld = true
        // Lost for good: the next Play has to ask for it again, so the other app stops.
        if (change == AudioManager.AUDIOFOCUS_LOSS) abandonFocus()
    }

    /**
     * Sound is about to play: ask other apps to stop theirs. If Android says no (a call, say), the
     * videos go on playing muted rather than talk over it; giving one sound asks again. Muted videos
     * don't ask, so they leave other apps' sound alone.
     */
    private fun syncFocus() {
        if (audible?.isPlaying() != true || requestFocus()) return
        android.util.Log.w("VBPlayer", "audio focus refused: playing muted")
        audible = null
        grid.order.forEach { it.paintSound() }
        Toast.makeText(this, "Another app is using the sound (a call?), so the videos are muted. Turn a video's sound on to try again.", Toast.LENGTH_LONG).show()
    }

    private fun requestFocus(): Boolean {
        if (focus != null && focusHeld) return true
        // Taken for a while by another app: ask again (Android says no while a call goes on).
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(focusListener)
            .setWillPauseWhenDucked(false)
            .build()
        val granted = audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) { focus = req; focusHeld = true }
        return granted
    }

    private fun abandonFocus() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        focusHeld = false
    }

    /* ---------- lifecycle ---------- */

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pickerBox.visibility != View.VISIBLE) {
            WindowInsetsControllerCompat(window, root).hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onStart() {
        super.onStart()
        app.videobrowser.player.util.CrashLog.note("player: start, ${grid.order.size} showing")
        leavingForOwnScreen = false
        leftPip = false
        // 🎭 Left open from a real session and picked from Recents once the decoy PIN opened the area:
        // its private videos don't come back.
        if (isPrivate && Privacy.decoy) { if (::grid.isInitialized) grid.order.forEach { it.pause() }; finish(); return }
        if (isPrivate) guard.start()
        if (::grid.isInitialized) {
            closeNowPrivate()
            if (isFinishing) return
            // Back from sound only: the pictures again.
            grid.order.forEach { it.setPictureOff(false) }
            syncSession()
            if (sync != null) { root.removeCallbacks(syncTick); root.post(syncTick) }
            root.removeCallbacks(watchDecoders)
            lastDropCheck = 0L
            root.postDelayed(watchDecoders, WATCH_MS)
        }
    }

    override fun onStop() {
        super.onStop()
        app.videobrowser.player.util.CrashLog.note("player: stop, ${grid.order.size} showing")
        // 🧩 Where the videos were left: the home-screen widget carries on from there.
        if (!isPrivate) { app.videobrowser.player.ui.ContinueWidget.update(this); app.videobrowser.player.ui.Shortcuts.update(this) }
        if (isPrivate) guard.stop()
        rememberWallTiles()
        if (::root.isInitialized) { root.removeCallbacks(syncTick); root.removeCallbacks(watchDecoders) }
        // 🎧 ⚙ Keep playing the sound: the video with sound plays on (sound only); the others pause.
        // Not when the small window was closed: that's stopping the video.
        val keep = if (!isChangingConfigurations && session != null && !isInPictureInPictureMode && !leftPip) audible?.takeIf { it.player.playWhenReady } else null
        leftPip = false
        if (!isChangingConfigurations) grid.order.forEach { if (it !== keep) it.pause() }
        keep?.setPictureOff(true)
        Store.flush()
        if (keep == null) abandonFocus()
    }

    /** Store changes can come from any thread: looked at on the main one. */
    private val privacyWatch: () -> Unit = { root.post { if (!isFinishing && !isDestroyed) closeNowPrivate() } }

    override fun onDestroy() {
        // ✂ Left in the middle of a batch: the rest aren't asked about later, out of the blue.
        // (Only its own: a player replaced beside the library closes after the next batch has started.)
        if (isFinishing && MainBatch.owner === this) MainBatch.stop()
        PlayQueue.removeListener(queueChanged)
        app.videobrowser.player.edits.Exports.removeSwapListener(swapped)
        Store.removeRelocateListener(relocated)
        app.videobrowser.player.edits.Exports.removeListener(jobsChanged)
        Store.removeListener(privacyWatch)
        wallPicker?.close()
        root.removeCallbacks(syncTick)
        root.removeCallbacks(watchDecoders)
        root.removeCallbacks(hide)
        root.removeCallbacks(sleep)
        releaseSession()
        grid.order.toList().forEach { it.release() }
        Store.flush()
        super.onDestroy()
    }

    companion object {
        /** Clips the clip wall may pass over (from videos hidden since it began) before it stops looking. */
        private const val MAX_WALL_SKIPS = 200
        /** ⋯ ids for 🔐 Open in a trusted app (one per app). */
        private const val MORE_OPEN_IN = 50
        // Clear of MORE_OPEN_IN's range (one id per installed companion app, up to 10).
        internal const val MORE_GRID = 70
        internal const val MORE_NIGHT = 71
        internal const val MORE_QUEUE = 72
        internal const val MORE_SAVED_EDITS = 73
        internal const val MORE_PIN = 74
        internal const val MORE_WALL_SHOW = 75
        internal const val MORE_AUTOFRAME = 76
        internal const val MORE_AUTOFRAME_ALL = 77
        internal const val MORE_CATALOG = 78
        /** ▦ How high the wall's All tiles strip is. */
        private const val WALL_BAR_DP = 44
        internal const val MORE_PREV = 83
        internal const val MORE_WALL_PICK = 84
        internal const val MORE_SAME_VIDEO = 85
        internal const val MORE_WALL_OFF = 86
        internal const val MORE_WALL_VIDEO_OFF = 87
        internal const val MORE_WALL_UNLIST = 88
        internal const val MORE_WALL_BACK = 89
        /** 📉 How often the decoders are looked at. */
        private const val WATCH_MS = 2_000L
        /** 🔗 How often the videos in sync are brought together. */
        private const val SYNC_MS = 200L
        const val EXTRA_REFS = "refs"
        /** ⏭ The videos after the one opened, in the list it was tapped in (Up next). */
        const val EXTRA_UP_NEXT = "upNext"
        private const val STATE_UP_NEXT = "upNext"
        const val EXTRA_PRIVATE = "private"
        const val EXTRA_MODE = "mode"
        const val MODE_WALL = "wall"
        const val EXTRA_MIN_STARS = "minStars"
        const val EXTRA_QUERY = "query"
        const val EXTRA_IN_ORDER = "inOrder"
        /** 🏷 The wall plays only clips with this tag. */
        const val EXTRA_TAG = "tag"
        /** ▦ A wall of one playlist's clips only (its id). */
        const val EXTRA_PLAYLIST = "wallPlaylist"
        const val EXTRA_ALL_CLIPS = "allClips"
        const val EXTRA_LOOP_START = "loopStart"
        const val EXTRA_LOOP_END = "loopEnd"
        const val EXTRA_LOOP_TIMES = "loopTimes"
        const val EXTRA_LOOP_LABEL = "loopLabel"
        const val EXTRA_ZOOM_S = "zoomS"
        const val EXTRA_ZOOM_X = "zoomX"
        const val EXTRA_ZOOM_Y = "zoomY"
        const val EXTRA_LOOP_CLIPS = "loopClips"
        /** 📃 The videos are a playlist, by this name: played whole, one after another, in one tile. */
        const val EXTRA_LIST = "list"
        /** ▤ The saved clip (its id) a clips loop starts at. */
        const val EXTRA_START_CLIP = "startClip"
        const val EXTRA_WHOLE = "whole"
        /** ✂ Opens the clip tools marking parts to remove. */
        const val EXTRA_MARK_REMOVE = "markRemove"
        const val EXTRA_EDIT = "edit"
        const val EXTRA_EDIT_AT = "editAt"
        /** ✂ An edit not saved yet: its name, and each part's start and end (its video is the same place in [EXTRA_REFS]). */
        const val EXTRA_DRAFT_NAME = "draftName"
        const val EXTRA_DRAFT_STARTS = "draftStarts"
        const val EXTRA_DRAFT_ENDS = "draftEnds"
        const val EXTRA_PRACTICE = "practice"

        /** 👆 VB Player's own practice video, with the gesture practice over it. */
        fun practiceIntent(context: Context): Intent =
            intent(context, listOf(VideoRef("android.resource://${context.packageName}/${R.raw.practice}", "Gesture practice", 1, durationMs = 45_000, width = 480, height = 270)))
                .putExtra(EXTRA_PRACTICE, true)
        private const val STATE_TILES = "vbplayer.tiles"
        private const val STATE_AUDIBLE = "vbplayer.audible"
        private const val STATE_KIDS_LOCK = "vbplayer.kidsLock"

        fun intent(context: Context, refs: List<VideoRef>): Intent =
            LinkCheck.sign(context, Intent(context, PlayerActivity::class.java).putParcelableArrayListExtra(EXTRA_REFS, ArrayList(refs)))

        /** Loops one saved clip ([times] < 0 = until stopped). */
        fun clipIntent(context: Context, c: ClipRef, times: Int): Intent =
            intent(context, listOf(c.video))
                .putExtra(EXTRA_LOOP_START, c.clip.start)
                .putExtra(EXTRA_LOOP_END, c.clip.end)
                .putExtra(EXTRA_LOOP_TIMES, times)
                .putExtra(EXTRA_LOOP_LABEL, app.videobrowser.player.util.Format.dur(c.clip.start) + "–" + app.videobrowser.player.util.Format.dur(c.clip.end))
                .apply {
                    c.clip.zoom?.let { z -> putExtra(EXTRA_ZOOM_S, z.s).putExtra(EXTRA_ZOOM_X, z.x).putExtra(EXTRA_ZOOM_Y, z.y) }
                }

        /** 🔎 Loops [startMs] to [endMs] of [ref] (a found stretch, not saved as a clip), round and round. */
        fun partIntent(context: Context, ref: VideoRef, startMs: Long, endMs: Long, label: String): Intent =
            intent(context, listOf(ref))
                .putExtra(EXTRA_LOOP_START, startMs)
                .putExtra(EXTRA_LOOP_END, endMs)
                .putExtra(EXTRA_LOOP_TIMES, -1)
                .putExtra(EXTRA_LOOP_LABEL, label)

        /** ✂ An edit of [parts] (not saved yet), called [name], opened to check before saving it. */
        fun draftIntent(context: Context, name: String, parts: List<EditPart>): Intent =
            intent(context, parts.map { it.video })
                .putExtra(EXTRA_DRAFT_NAME, name)
                .putExtra(EXTRA_DRAFT_STARTS, parts.map { it.start }.toLongArray())
                .putExtra(EXTRA_DRAFT_ENDS, parts.map { it.end }.toLongArray())

        /** 🎬 Plays a saved edit. */
        /** Plays an edit, from [atMs] into it. */
        fun editIntent(context: Context, editId: String, atMs: Long = 0): Intent =
            Intent(context, PlayerActivity::class.java).putExtra(EXTRA_EDIT, editId).apply { if (atMs > 0) putExtra(EXTRA_EDIT_AT, atMs) }

        /** One tile looping each video's clips (or the whole video, if it has none), one after another. */
        fun loopIntent(context: Context, refs: List<VideoRef>): Intent = intent(context, refs).putExtra(EXTRA_LOOP_CLIPS, true)
        /** 📃 Plays [refs] whole, one after another in one tile, as the playlist [name]. */
        fun listIntent(context: Context, refs: List<VideoRef>, name: String): Intent = intent(context, refs).putExtra(EXTRA_LIST, name)

        fun wallIntent(context: Context, minStars: Int, query: String, inOrder: Boolean, tag: String = ""): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_WALL)
                .putExtra(EXTRA_MIN_STARS, minStars)
                .putExtra(EXTRA_QUERY, query)
                .putExtra(EXTRA_IN_ORDER, inOrder)
                .putExtra(EXTRA_TAG, tag)
    }
}
