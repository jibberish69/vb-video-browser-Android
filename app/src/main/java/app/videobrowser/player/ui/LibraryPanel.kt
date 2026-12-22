package app.videobrowser.player.ui

import androidx.appcompat.app.AlertDialog
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.videobrowser.player.R
import app.videobrowser.player.data.HiddenRepo
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TrustedApps
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.buzz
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
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import java.util.concurrent.Executors

/**
 * The library: every video on the phone as picture tiles, with lists (favorites, recent,
 * most viewed), folders, search and sort. Used as the home screen and, in [pickMode],
 * over the player to add another video.
 */
@SuppressLint("ViewConstructor")
class LibraryPanel(
    context: Context,
    private val pickMode: Boolean,
    private val listener: Listener,
    /** The private area: hidden videos and videos hidden in VB Player, and nothing else. */
    private val privateMode: Boolean = false,
) : LinearLayout(context) {

    interface Listener {
        fun onPlay(refs: List<VideoRef>)
        /** ✂ Opens [ref] as a whole video, even if it's remembered as a loop of its clips. */
        fun onPlayWhole(ref: VideoRef) = onPlay(listOf(ref))
        /** ⏭ [ref] tapped in the list: [after] are the videos after it there, for Up next. */
        fun onPlayFrom(ref: VideoRef, after: List<VideoRef>) = onPlay(listOf(ref))
        fun onPick(ref: VideoRef) {}
        fun onBack() {}
        fun onMenu(anchor: View) {}
        fun onRequestAccess() {}
        fun onClips() {}
        /** ✂ Really trims each video to its stretch (new files that replace the originals). */
        fun onTrimFiles(trims: List<Triple<VideoRef, Long, Long>>) {}
        /** The 🔒 Private button next to Favorites: ask for the fingerprint or PIN, then open it. */
        fun onPrivateButton() {}
        /** The PIN was typed into the search box. */
        fun onOpenPrivate() {}
        /** The private area finished looking for hidden videos. */
        fun onScanned(result: HiddenRepo.Result) {}
        fun onDelete(refs: List<VideoRef>) {}
        fun onInfo(ref: VideoRef) {}
        /** Long-press on the empty search box: open the private area with a fingerprint. */
        fun onFingerprint(): Boolean = false
        /** Selection ⋯ → Loop their clips: one tile, each video's clips one after another, round and round. */
        fun onLoopClips(refs: List<VideoRef>) {}
        /** ▤ The ✂ badge of a video with clips: pick one of them to play. */
        fun onClipsOf(ref: VideoRef) {}
        /** 🔄 Turn [ref]'s file for good. */
        fun onTurnFile(ref: VideoRef) {}
        /** ? on the top bar: what this screen's buttons do. */
        fun onHelp() {}
        /** 🔐 Private area, selection ⋯ → Open in a trusted app (one video). */
        fun onOpenIn(ref: VideoRef, app: TrustedApps.App) {}
        /**
         * 🔒 Hide, with videos from the phone's gallery among them: the screen offers to move them
         * into the vault (out of the gallery). False: they're only hidden in VB Player.
         */
        fun onHide(refs: List<VideoRef>): Boolean = false
        /** 🔓 Unhide videos kept in VB Player's own storage: the screen puts them in the gallery. */
        fun onPutBack(refs: List<VideoRef>) {}
        /** The private area's notice: hidden videos still in the gallery, to move into the vault. */
        fun onMoveIntoVault(refs: List<VideoRef>) {}
        /** ✏ Selection ⋯ → Rename (one video). */
        fun onRename(ref: VideoRef) {}
        /** 🖥 Private videos to send to the PC vault, encrypted. */
        fun onSendToPc(refs: List<VideoRef>) {}
        /** ✏ One name for all of [refs], numbered. */
        fun onRenameAll(refs: List<VideoRef>) {}
        /** 📃 A playlist's ▶ Play or 🔀 Shuffle: its videos, whole, one after another in one tile. */
        fun onPlayList(refs: List<VideoRef>, name: String) {}
    }

    private var all: List<VideoRef> = emptyList()
    private var shown: List<VideoRef> = emptyList()
    /** What the grid shows: the videos, with 🗂 section headers ([LibraryMath.Header]) between them if grouped. */
    private var rows: List<Any> = emptyList()
    private var filter = "all" // all | fav | recent | most | folder:<name> | list:<playlist id>
    private var query = ""
    private val selected = LinkedHashSet<String>() // uris, in the order picked
    /** The picked videos themselves: a PC link picked in Favorites isn't in the phone list after switching lists. */
    private val selectedRefs = HashMap<String, VideoRef>()
    private var loaded = false

    private val search: EditText
    /** 🔍 Recent searches, under the search box while it's empty and in use. */
    private val recents: HorizontalScrollView
    private var recentQueries: List<String> = emptyList()
    private val recentFocusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> paintRecents() }
    private val chips: ChipGroup
    /** 🎓 How do I…?: shown with tutorial mode on. */
    private val howTo: View by lazy {
        context.iconButton(R.drawable.ic_school, "How do I…? Step-by-step guides") { (context as? android.app.Activity)?.let { Walkthroughs.chooser(it) } }
            .apply { named("lib:howto"); visibility = if (Prefs.tutorialMode) VISIBLE else GONE }
    }

    /** 📃 Over a playlist's videos: its name, ▶ Play, 🔀 Shuffle and ⋯ (rename, delete). */
    private val listBar: LinearLayout
    private val listLabel: TextView
    /** The chips last built (id and label), so they're only built again when they change. */
    private var chipsBuilt: List<Pair<String, String>> = emptyList()
    private val grid: RecyclerView
    private val message: TextView
    private val messageButton: TextView
    private val messageBox: LinearLayout
    private val spinner: ProgressBar
    private val selectBar: LinearLayout
    private val selectHint: TextView
    /** 🏠 Continue watching, recent clips, timelines, favorites: above the videos, scrolling away with them. */
    private val shelves: Shelves? = if (pickMode) null else Shelves(context, privateMode) { listener.onPlay(it) }
    private var shelfBar: com.google.android.material.appbar.AppBarLayout? = null
    /** 🔒 Private area: hidden videos still in the phone's gallery, where other apps see them. */
    private val galleryNote: LinearLayout
    private val galleryNoteText: TextView
    private var stillInGallery: List<VideoRef> = emptyList()
    /** How many may be picked: in the picker, the room left in the player. */
    var pickLimit = MAX_PICKS
        set(v) { field = v.coerceIn(1, MAX_PICKS) }

    /** ＋ Add N: the picker's button for the videos picked. */
    private val addPicked: TextView by lazy { context.pill("＋ Add", primary = true) { playSelected() }.apply { named("lib:addpicked") } }
    private val selectLabel: TextView
    private val adapter = TileAdapter()
    private val main = Handler(Looper.getMainLooper())
    private var dirty = false
    private var shuffleSeed = System.nanoTime()
    // Saved data changes every few seconds while videos play; only redraw when the library is on screen.
    private val storeListener = {
        if (loaded) {
            if (isShown && windowVisibility == VISIBLE) refresh(keepScroll = true) else dirty = true
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(context.color(R.color.bg))

        // Top bar
        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(2))
        }
        if (pickMode) {
            top.addView(context.iconButton(R.drawable.ic_back, "Back to the videos") { listener.onBack() })
        }
        search = EditText(context).apply {
            hint = when {
                pickMode -> "Pick a video to add"
                privateMode -> "Search private videos"
                else -> "Search videos"
            }
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(context.color(R.color.text))
            setHintTextColor(context.color(R.color.muted))
            textSize = 15f
            background = null
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(context.color(R.color.surface))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim() ?: ""
                    // The way into the private area: type its PIN here.
                    if (!privateMode && !pickMode && Privacy.isValidPin(query) && Privacy.open(query)) {
                        setText("")
                        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
                        listener.onOpenPrivate()
                        return
                    }
                    refresh()
                }
            })
            // A long-press on the empty search box opens the private area with a fingerprint (when turned on).
            setOnLongClickListener { !privateMode && !pickMode && text.isEmpty() && listener.onFingerprint() }
            setOnEditorActionListener { v, _, _ ->
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                rememberSearch()
                true
            }
        }
        top.addView(search, lp(0, WRAP, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        top.addView(context.iconButton(R.drawable.ic_sort, "Sort") { showSort(it) })
        top.addView(context.iconButton(R.drawable.ic_filter, "Filter: length, shape, quality, watched") { showFilters() }.named("lib:filter"))
        top.addView(context.iconButton(R.drawable.ic_grid, "Tile size") { cycleColumns() })
        // 🎓 Tutorial mode (⚙ Settings → Help and tips): the step-by-step guides, a tap away.
        if (!pickMode && !privateMode) top.addView(howTo)
        if (!pickMode) top.addView(context.iconButton(R.drawable.ic_help, "What the buttons do") { listener.onHelp() }.named("lib:help"))
        if (!pickMode) top.addView(context.iconButton(R.drawable.ic_more_vert, if (privateMode) "More: find hidden videos, add a folder, PIN, lock" else "More: open a file or link, settings, help") { listener.onMenu(it) }.named("lib:menu"))
        addView(top, lp(MATCH, WRAP))
        recents = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = GONE
            named("lib:recents")
            addView(LinearLayout(context).apply { setPadding(dp(8), 0, dp(8), dp(4)) })
        }
        addView(recents, lp(MATCH, WRAP))

        // Lists and folders
        chips = ChipGroup(context).apply {
            isSingleSelection = true
            isSingleLine = true
            isSelectionRequired = true
            setPadding(dp(8), 0, dp(8), 0)
        }
        val scroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        addView(scroller, lp(MATCH, WRAP))

        // 📃 A playlist chosen: what to do with it.
        listLabel = context.text("", 14f, R.color.text, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        listBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(2), dp(6), dp(4))
            addView(listLabel, lp(0, WRAP, 1f))
            addView(context.pill("▶ Play", primary = true) { playList(shuffle = false) }.named("lib:listplay"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(context.pill("🔀 Shuffle") { playList(shuffle = true) }.named("lib:listshuffle"), lp(WRAP, WRAP).apply { marginEnd = dp(2) })
            addView(context.iconButton(R.drawable.ic_more, "More for this playlist: rename, delete") { listMenu(it) }.named("lib:listmore"))
            visibility = GONE
            named("lib:listbar")
        }
        if (!pickMode) addView(listBar, lp(MATCH, WRAP))

        // 🔒 Hidden videos still in the gallery (hidden before the vault moved them, or Android wasn't allowed to remove them).
        galleryNoteText = context.text("", 14f, R.color.text)
        galleryNote = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundColor(context.color(R.color.surface2))
            addView(galleryNoteText, lp(MATCH, WRAP))
            addView(context.pill("🔒 Move into the vault", primary = true) { listener.onMoveIntoVault(stillInGallery) }.named("lib:movein"),
                lp(WRAP, WRAP).apply { topMargin = dp(8) })
            visibility = GONE
            named("lib:ingallery")
        }
        if (privateMode) addView(galleryNote, lp(MATCH, WRAP))

        // Message (no access yet, nothing found…)
        message = context.text("", 15f, R.color.muted).apply { gravity = Gravity.CENTER }
        messageButton = context.pill("Allow access", primary = true) { listener.onRequestAccess() }
        messageBox = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
            addView(message, lp(MATCH, WRAP))
            addView(messageButton, lp(WRAP, WRAP).apply { topMargin = dp(16) })
            visibility = GONE
        }
        spinner = ProgressBar(context).apply { visibility = GONE }

        grid = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, columns()).apply {
                // A section header takes the whole width.
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int) = if (rows.getOrNull(position) is LibraryMath.Header) spanCount else 1
                }
            }
            adapter = this@LibraryPanel.adapter
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(24))
            setHasFixedSize(true)
        }
        val body = FrameLayout(context)
        if (shelves != null) {
            // The shelves scroll away as the videos scroll up, and come back at the top.
            val bar = com.google.android.material.appbar.AppBarLayout(context).apply {
                setBackgroundColor(context.color(R.color.bg))
                elevation = 0f
                stateListAnimator = null
                addView(shelves, com.google.android.material.appbar.AppBarLayout.LayoutParams(MATCH, WRAP).apply {
                    scrollFlags = com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL
                })
            }
            shelfBar = bar
            val coordinator = androidx.coordinatorlayout.widget.CoordinatorLayout(context).apply {
                addView(bar, androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(MATCH, WRAP))
                addView(grid, androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(MATCH, MATCH).apply {
                    behavior = com.google.android.material.appbar.AppBarLayout.ScrollingViewBehavior()
                })
            }
            body.addView(coordinator, flp(MATCH, MATCH))
        } else body.addView(grid, flp(MATCH, MATCH))
        body.addView(messageBox, flp(MATCH, WRAP))
        body.addView(spinner, flp(WRAP, WRAP, Gravity.CENTER))
        addView(body, lp(MATCH, 0, 1f))

        // Selection bar: long-press tiles to pick up to twelve, then play them together, or hide them.
        selectLabel = context.text("", 15f, R.color.text, bold = true)
        selectHint = context.text("", 12f, R.color.muted)
        selectBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(6), dp(8))
            setBackgroundColor(context.color(R.color.surface))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(selectLabel)
                addView(selectHint)
            }, lp(0, WRAP, 1f))
            // 🔒 Hide (🔓 Unhide in the private area), right there, not only under ⋯.
            if (!pickMode) addView(context.pill(if (privateMode) "🔓 Unhide" else "🔒 Hide") { privateSelected(!privateMode) }.named("lib:hide"),
                lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            if (!pickMode) addView(context.pill("▦ Play", primary = true) { playSelected() }.named("lib:playpicked"))
            if (!pickMode) addView(context.iconButton(R.drawable.ic_more, "More for the picked videos: favorites, hide, info, delete") { selectionMenu(it) }.named("lib:pickmore"))
            // Adding videos to the player: all the picked ones at once.
            if (pickMode) addView(addPicked, lp(WRAP, WRAP))
            addView(context.iconButton(R.drawable.ic_close, "Clear the selection") { selected.clear(); selectedRefs.clear(); paintSelection() })
            visibility = GONE
        }
        // 🖐 One-hand mode: search, the tools and the chips sit under the videos, in thumb's reach.
        if (Prefs.oneHand) {
            removeView(scroller); removeView(top); removeView(recents)
            val at = indexOfChild(body) + 1
            addView(scroller, at, lp(MATCH, WRAP))
            addView(recents, at + 1, lp(MATCH, WRAP))
            addView(top, at + 2, lp(MATCH, WRAP))
        }
        addView(selectBar, lp(MATCH, WRAP))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Store.addListener(storeListener)
        viewTreeObserver.addOnGlobalFocusChangeListener(recentFocusListener)
        paintRecents()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && dirty && loaded) {
            dirty = false
            refresh(keepScroll = true)
        }
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalFocusChangeListener(recentFocusListener)
        Store.removeListener(storeListener)
        super.onDetachedFromWindow()
    }

    private fun columns(): Int {
        val wide = resources.configuration.screenWidthDp > resources.configuration.screenHeightDp
        if (Prefs.libraryList) return if (wide) 2 else 1
        return (Prefs.columns + if (wide) 1 else 0).coerceIn(1, 5)
    }

    /* ---------- 🤏 pinch: bigger or smaller tiles ---------- */

    /** Two fingers are on the videos: what they do is a pinch, not a tap, a scroll or a scrub. */
    private var pinching = false
    private var pinchScale = 1f
    private val pinch = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: android.view.ScaleGestureDetector): Boolean { pinchScale = 1f; return true }
        override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
            pinchScale *= d.scaleFactor
            val step = LibraryMath.pinchStep(pinchScale)
            if (step != 0) { pinchColumns(step); pinchScale = 1f }
            return true
        }
    })

    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (!pinching && e.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN) {
            pinching = true
            // What one finger had started (a scroll, a press, a scrub across a picture) stops.
            val cancel = android.view.MotionEvent.obtain(e).apply { action = android.view.MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        if (pinching) {
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP || e.actionMasked == android.view.MotionEvent.ACTION_CANCEL) pinching = false
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    /** One step of a pinch: [step] −1 is bigger tiles (fewer across), +1 smaller. The list goes back to pictures. */
    internal fun pinchColumns(step: Int) {
        if (Prefs.libraryList) {
            if (step < 0) setListView(false)
            return
        }
        val now = Prefs.columns
        val next = LibraryMath.nextColumns(now, step)
        if (next == now) return
        Prefs.columns = next
        buzz()
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
        adapter.notifyDataSetChanged()
    }

    /** ▦ Bigger or smaller pictures (the list goes back to pictures). */
    private fun cycleColumns() {
        if (Prefs.libraryList) Prefs.libraryList = false
        else Prefs.columns = if (Prefs.columns >= 3) 1 else Prefs.columns + 1
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
        adapter.notifyDataSetChanged()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
        super.onConfigurationChanged(newConfig)
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
    }

    /** Picker: what picking a video does ("Pick a video to add", "... to play next"). */
    fun setPickHint(text: String) { if (pickMode) search.hint = text }

    /** Loads (or reloads) the phone's videos. */
    fun reload() {
        if (privateMode) { reloadPrivate(); return }
        val access = MediaRepo.access(context)
        if (access == MediaRepo.Access.NONE) {
            all = emptyList()
            loaded = true
            buildChips()
            refresh()
            // A search asked for finds nothing, as an empty phone would.
            listener.onScanned(HiddenRepo.Result(emptyList(), emptyMap(), searchedPhone = Prefs.privateScanAll))
            return
        }
        spinner.visibility = VISIBLE
        val app = context.applicationContext
        io.execute {
            val readSince = System.currentTimeMillis()
            val list = MediaRepo.load(app)
            main.post {
                spinner.visibility = GONE
                all = list
                loaded = true
                // Private videos' records point where the private area keeps them (the vault's copy).
                Store.syncWithLibrary(list.filterNot { Store.isPrivate(it.key) })
                // 🗑 Deleted here, restored elsewhere: clips, marks and history come back with the video.
                Store.restoredToLibrary(list.filterNot { Store.isPrivate(it.key) }, readSince)
                buildChips()
                refresh()
            }
        }
    }

    /** The private area: hidden files found on the phone, plus phone videos hidden in VB Player. */
    private var privateReload = 0L

    private fun reloadPrivate() {
        val reload = ++privateReload
        // 🎭 A decoy session: an empty private area (the phone isn't searched, nothing is changed).
        if (!Privacy.unlocked || Privacy.decoy) {
            spinner.visibility = GONE
            stillInGallery = emptyList()
            all = emptyList()
            loaded = true
            showGalleryNote()
            buildChips()
            refresh()
            return
        }
        spinner.visibility = VISIBLE
        // The list as it was last time shows at once (while still unlocked); the phone is looked through again behind it.
        privateCache?.takeIf { Privacy.unlocked && !loaded }?.let { last ->
            all = last.filter { Store.isPrivate(it.key) }
            if (all.isNotEmpty()) { loaded = true; buildChips(); refresh() }
        }
        if (!loaded) showLoading()
        val app = context.applicationContext
        // Its own worker, so it never waits behind the main library's loading; and each step on its
        // own, so one that fails (a folder no longer allowed, say) doesn't leave the list empty.
        privateIo.execute {
            val hidden = runCatching { HiddenRepo.load(app) }.getOrElse { HiddenRepo.Result(emptyList(), emptyMap(), searchedPhone = false) }
            // Private videos VB Player made from private edits, in its own storage.
            val made = runCatching {
                VideoFiles.privateVideos(app) { f -> Store.get(VideoRef.keyOf(f.name, f.length()))?.ref?.durationMs ?: 0 }
            }.getOrDefault(emptyList())
            // Gallery videos the vault already has copies of (by the gallery entry, never by name).
            val copied = runCatching { Vault.copiedFrom(app) }.getOrDefault(emptySet())
            val phone = runCatching { if (MediaRepo.access(app) != MediaRepo.Access.NONE) MediaRepo.load(app) else emptyList() }.getOrDefault(emptyList())
            main.post {
                // The scan can finish after locking, switching PINs or requesting a newer list.
                if (reload != privateReload || !Privacy.unlocked || Privacy.decoy) return@post
                spinner.visibility = GONE
                // Hidden files belong to the private area, so they never show up anywhere else.
                Store.setPrivate(hidden.videos, true)
                Store.setPrivate(made, true)
                // 🔒 Hidden videos still in the gallery: other apps see them there. One already
                // copied into the vault (Android wasn't allowed to remove the gallery's) shows once.
                stillInGallery = phone.filter { Store.isPrivate(it.key) }
                val inGallery = stillInGallery.filter { it.uri !in copied }
                // Clips, edits and history point at the vault's copy, or at the gallery's video if it's only there.
                Store.syncWithLibrary(made + inGallery)
                showGalleryNote()
                val found = (hidden.videos + made + inGallery).distinctBy { it.uri }
                // PC links and opened files hidden in VB Player aren't in any folder or the phone library,
                // so they come from their saved records (while VB Player can still play them).
                val keys = found.mapTo(HashSet()) { it.key }
                val readable = readableUris()
                val saved = Store.all(private = true).map { it.ref }
                    .filter { it.key !in keys && (it.isRemote || it.uri in readable) }
                all = (found + saved).distinctBy { it.uri }
                privateCache = all
                loaded = true
                buildChips()
                refresh()
                listener.onScanned(hidden)
            }
        }
    }

    /**
     * ✂ The same Main part for a series: so much off the start (the intro) and off the end (the
     * credits) of each video picked. Each gets its "Main part" clip (in place of one it had).
     */
    /** 🏷 Tags for the picked videos: the ones ticked are what they all carry after. */
    internal fun askTags(refs: List<VideoRef>): AlertDialog? {
        if (refs.isEmpty()) return null
        val known = Store.videoTags(privateMode).map { it.first }
        val common = refs.map { Store.tags(it.key).toSet() }.reduce { a, b -> a intersect b }
        return TagDialog.show(context, if (refs.size == 1) "🏷 Tags for this video" else "🏷 Tags for ${refs.size} videos", known, common) { chosen ->
            refs.forEach { r ->
                // Tags only some of them had stay on those; the ticked ones go on all.
                val own = Store.tags(r.key).filter { t -> t !in common }
                Store.setTags(r, chosen + own)
            }
            selected.clear(); selectedRefs.clear(); paintSelection()
            refresh(keepScroll = true)
        }
    }

    internal fun askSeriesTrim(refs: List<VideoRef>): AlertDialog? {
        if (refs.isEmpty()) return null
        fun field(hint: String, name: String) = android.widget.EditText(context).apply {
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            named(name)
        }
        val start = field("Off the start, like 0:45", "series:start")
        val end = field("Off the end, like 1:20", "series:end")
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(context.text("Each of the ${refs.size} videos gets a “Main part” clip without that much at its start and end. Seconds, or m:ss.", 13f, R.color.muted))
            addView(start); addView(end)
        }
        // ✂ For good: the files themselves are trimmed, and take their originals' places.
        val forGood = android.widget.CheckBox(context).apply {
            val recoverable = !privateMode && app.videobrowser.player.data.Trash.supported() && refs.all { it.uri.startsWith("content://media/") }
            text = "✂ Really trim the files (each replaces its original" + (if (recoverable) "; the full videos wait 30 days in 🗑 Recently deleted)" else ", which is deleted for good: it can't be brought back)")
            named("series:forgood")
        }
        box.addView(forGood)
        return AlertDialog.Builder(context)
            .setTitle("✂ Same trim for ${refs.size} video${if (refs.size == 1) "" else "s"}")
            .setView(box)
            .setPositiveButton("Set") { _, _ ->
                val a = if (start.text.isBlank()) 0L else app.videobrowser.player.util.Format.parseTime(start.text.toString())
                val z = if (end.text.isBlank()) 0L else app.videobrowser.player.util.Format.parseTime(end.text.toString())
                if (a == null || z == null) { android.widget.Toast.makeText(context, "Type times like 45 or 1:20", android.widget.Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                var done = 0
                if (forGood.isChecked) {
                    val trims = refs.mapNotNull { r ->
                        val range = app.videobrowser.player.player.MainPartMath.series(r.durationMs, a, z) ?: return@mapNotNull null
                        if (app.videobrowser.player.player.KeptMath.whole(range.first, range.last, r.durationMs)) null else Triple(r, range.first, range.last)
                    }
                    trims.forEach { Prefs.setMainPartAsked(it.first.key) }
                    if (trims.isEmpty()) android.widget.Toast.makeText(context, "Nothing to trim (too short, or their length isn't known)", android.widget.Toast.LENGTH_LONG).show()
                    else listener.onTrimFiles(trims)
                    return@setPositiveButton
                }
                for (r in refs) {
                    val range = app.videobrowser.player.player.MainPartMath.series(r.durationMs, a, z) ?: continue
                    Store.clips(r.key).filter { it.name == app.videobrowser.player.player.ClipNames.MAIN }.forEach { Store.deleteClip(r.key, it.id) }
                    val c = Store.addClip(r, range.first, range.last, 1, 0, null)
                    Store.updateClip(r.key, c.copy(name = app.videobrowser.player.player.ClipNames.MAIN))
                    Prefs.setMainPartAsked(r.key)
                    done++
                }
                android.widget.Toast.makeText(context, "✓ Main part set for $done of ${refs.size}" + if (done < refs.size) " (the others are too short, or their length isn't known)" else "", android.widget.Toast.LENGTH_LONG).show()
                refresh(keepScroll = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** While the private area's videos are being looked for the first time: say so, not an empty screen. */
    private fun showLoading() {
        message.text = "⏳ Getting your private videos…"
        messageButton.visibility = GONE
        messageBox.visibility = VISIBLE
    }

    private fun showGalleryNote() {
        val n = stillInGallery.size
        galleryNote.visibility = if (privateMode && n > 0 && !Vault.busy()) VISIBLE else GONE
        galleryNoteText.text = (if (n == 1) "⚠ 1 hidden video is" else "⚠ $n hidden videos are") +
            " still in the phone's gallery, where WhatsApp, Photos and other apps can see ${if (n == 1) "it" else "them"}. " +
            "Move ${if (n == 1) "it" else "them"} into VB Player's vault to take ${if (n == 1) "it" else "them"} out of the gallery."
    }

    /** 🏠 The shelves show over all the videos only (not a list, a folder, a search or while picking). */
    private fun paintShelves(byKey: Map<String, VideoRef>, readable: Set<String>) {
        val s = shelves ?: return
        val bar = shelfBar ?: return
        if (filter != "all" || query.isNotEmpty() || selected.isNotEmpty()) {
            bar.visibility = GONE
            return
        }
        if (byKey.size != shelvesFor) { shelvesFor = byKey.size; s.forget() }
        s.refresh({ r -> byKey[r.ref.key] ?: r.ref.takeIf { it.isRemote || it.uri in readable } }, byKey.values)
        bar.visibility = if (s.rows > 0) VISIBLE else GONE
    }

    /** How many videos the shelves were last filled from (a change refills them). */
    private var shelvesFor = -1

    /** For tests: how many shelf rows show. */
    internal fun shelfRows(): Int = if (shelfBar?.visibility == VISIBLE) shelves?.rows ?: 0 else 0

    /** ✏ A video was renamed: it shows under its new name (and address), still picked if it was. */
    fun renamed(old: VideoRef, now: VideoRef) {
        all = all.map { if (it.uri == old.uri) now else it }
        if (selected.remove(old.uri)) { selectedRefs.remove(old.uri); selected += now.uri; selectedRefs[now.uri] = now }
        buildChips()
        refresh(keepScroll = true)
    }

    /** After 🔒 Hide or 🔓 Unhide (or a move into the vault): the picked videos are dealt with. */
    fun privacyChanged() {
        selected.clear(); selectedRefs.clear()
        buildChips()
        refresh(keepScroll = true)
        paintSelection()
    }

    /** Files VB Player was given lasting access to ("Open a file"). */
    private fun readableUris(): Set<String> =
        runCatching { context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(HashSet()) { it.uri.toString() } }
            .getOrDefault(emptySet())

    /**
     * What the library shows: private videos stay out of the main library. The private area keeps
     * only what is still private, so a video deleted from the player (or shown again) leaves it
     * without searching the phone again.
     */
    private fun visible(): List<VideoRef> =
        if (privateMode) {
            if (Privacy.unlocked && !Privacy.decoy) all.filter { Store.isPrivate(it.key) } else emptyList()
        } else {
            // 🙈 Folders left out (⚙ Settings → Library shows them again).
            val hidden = Prefs.hiddenFolders
            all.filterNot { Store.isPrivate(it.key) || (it.folder.isNotEmpty() && it.folder in hidden) }
        }

    private fun known(v: VideoRef): app.videobrowser.player.player.SmartLists.Known {
        val r = Store.get(v.key) ?: return app.videobrowser.player.player.SmartLists.Known()
        return app.videobrowser.player.player.SmartLists.Known(r.views, r.clips.size, r.log.lastOrNull()?.substringBefore('|')?.toLongOrNull() ?: 0, r.tags)
    }

    /** 🧠 The library's own lists that have something in them. */
    private fun smartChips(): List<Pair<String, String>> {
        if (pickMode) return emptyList()
        val now = System.currentTimeMillis()
        val vs = visible().map { it to known(it) }
        return app.videobrowser.player.player.SmartLists.all.mapNotNull { (id, label) ->
            val n = vs.count { (v, k) -> app.videobrowser.player.player.SmartLists.keep(id, v, k, now) }
            // "Never opened" of everything says nothing; an empty list isn't offered.
            if (n == 0 || (id == "never" && n == vs.size)) null else "smart:$id" to "$label ($n)"
        }
    }

    private fun buildChips() {
        val folders = visible().groupingBy { it.folder }.eachCount().filterKeys { it.isNotBlank() }
            .toList().sortedBy { it.first.lowercase() }
        val f = Prefs.libraryFilters
        // 🔒 In the private area: where each came from (downloaded, made here, from the gallery, hidden in place).
        val sources = if (privateMode) {
            val places = app.videobrowser.player.data.VaultStorage.Places(context)
            visible().groupingBy { places.sourceOf(it) }.eachCount()
        } else emptyMap()
        val vaultFolders = if (privateMode) Store.vaultFolders().map { "vaultfolder:$it" to "📂 $it" } else emptyList()
        val wanted = (if (f.any) listOf("filters" to "🔎 ${LibraryMath.summary(f)}   ✕") else emptyList()) + listOf(
            "all" to (if (privateMode) "All private (${visible().size})" else "All videos (${visible().size})"),
        ) + app.videobrowser.player.data.VaultStorage.Source.entries.mapNotNull { s ->
            sources[s]?.let { n -> "source:${s.name}" to "${s.glyph} ${s.label} ($n)" }
        } + listOf(
            "fav" to "♥ Favorites",
        ) + (if (!pickMode && !privateMode && Prefs.showPrivateButton) listOf("private" to "🔒 Private") else emptyList()) + listOf(
            "recent" to "🕘 Recently watched",
            "most" to "🔥 Most viewed",
        ) + smartChips() + Store.videoTags(privateMode).map { (t, n) -> "tag:$t" to "🏷 $t ($n)" } + Store.playlists(privateMode).map { "list:${it.id}" to "📃 ${it.name} (${it.videos.size})" } +
            (if (privateMode) listOf("clips" to "✂ Private clips") else emptyList()) +
            vaultFolders + folders.map { (f, n) -> "folder:$f" to "📁 $f ($n)" }
        if (wanted == chipsBuilt && chips.childCount == wanted.size) {
            // The same chips: only which one is on can have changed.
            if (chips.findViewWithTag<View>(filter) == null) filter = "all"
            chips.findViewWithTag<Chip>(filter)?.isChecked = true
            return
        }
        chipsBuilt = wanted
        chips.removeAllViews()
        for ((id, label) in wanted) {
            val chip = Chip(context).apply {
                text = label
                tag = id
                named("chip:$id")
                isCheckable = id != "clips" && id != "private" && id != "filters"
                isChecked = id == filter
                // 🙈 Hold a folder's chip to leave it out of the library.
                if (id.startsWith("folder:") && !privateMode) setOnLongClickListener { askHideFolder(id.removePrefix("folder:")); true }
                setOnClickListener {
                    if (id == "clips") { listener.onClips(); return@setOnClickListener }
                    if (id == "private") { listener.onPrivateButton(); return@setOnClickListener }
                    if (id == "filters") { Prefs.libraryFilters = LibraryMath.Filters(); refresh(); return@setOnClickListener }
                    filter = id
                    refresh()
                }
            }
            chips.addView(chip)
        }
        if (chips.findViewWithTag<View>(filter) == null) { filter = "all"; (chips.findViewWithTag<Chip>("all"))?.isChecked = true }
    }

    /** Applies the list, search and sort. */
    fun refresh(keepScroll: Boolean = false) {
        dropMisplacedPicks()
        // 📃 Playlists made, renamed, emptied or moved meanwhile: their chips follow.
        if (loaded) buildChips()
        val records = Store.all(private = privateMode)
        val all = visible()
        val byKey = all.associateBy { it.key }
        // Lists can hold links from the PC as well as phone files; a phone file that is gone is left out.
        // Files opened with "Open a file" stay in the lists while VB Player can still read them.
        val readable = readableUris()
        fun saved(r: app.videobrowser.player.data.VideoRecord): VideoRef? =
            byKey[r.ref.key] ?: r.ref.takeIf { it.isRemote || it.uri in readable }
        fun fromRecords(sel: (app.videobrowser.player.data.VideoRecord) -> Boolean) = records.filter(sel).mapNotNull { saved(it) }
        var list: List<VideoRef> = when {
            filter == "fav" -> fromRecords { it.fav }
            filter == "recent" -> records.filter { it.last > 0 }.sortedByDescending { it.last }
                .mapNotNull { saved(it) }
            filter == "most" -> records.filter { it.views > 0 }.sortedByDescending { it.views }
                .mapNotNull { saved(it) }
            filter.startsWith("folder:") -> all.filter { it.folder == filter.removePrefix("folder:") }
            filter.startsWith("vaultfolder:") && privateMode -> fromRecords { it.vaultFolder == filter.removePrefix("vaultfolder:") }
            filter.startsWith("smart:") -> { val now = System.currentTimeMillis(); all.filter { app.videobrowser.player.player.SmartLists.keep(filter.removePrefix("smart:"), it, known(it), now) } }
            filter.startsWith("tag:") -> { val want = filter.removePrefix("tag:").lowercase(); all.filter { v -> Store.tags(v.key).any { it.lowercase() == want } } }
            filter.startsWith("source:") -> {
                val places = app.videobrowser.player.data.VaultStorage.Places(context)
                val want = filter.removePrefix("source:")
                visible().filter { places.sourceOf(it).name == want }
            }
            // 📃 In the playlist's own order, as long as it's still this area's (one moved to the private area isn't).
            filter.startsWith("list:") -> currentList()?.videos?.mapNotNull { v -> byKey[v.key] ?: v.takeIf { it.isRemote || it.uri in readable } }.orEmpty()
            else -> all
        }
        val filters = Prefs.libraryFilters
        if (filters.any) list = list.filter { v ->
            val r = Store.get(v.key)
            LibraryMath.keep(v, filters, MediaRepo.rotation(v.uri), r?.pos ?: 0, r?.views ?: 0)
        }
        if (query.isNotEmpty()) {
            val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            // 🔎 Also by a video's tags, and its clips' names and categories.
            list = list.filter { v ->
                val r = Store.get(v.key)
                app.videobrowser.player.player.SmartLists.matches(words, v.name, r?.tags.orEmpty(), r?.clips?.flatMap { c -> listOf(c.name) + c.tags }.orEmpty())
            }
        }
        val ownOrder = filter == "recent" || filter == "most" || filter.startsWith("list:")
        if (!ownOrder) list = sorted(list)
        shown = list
        // 🗂 In sections (not the watch lists, which are in the order watched, nor playlists, in theirs).
        val group = if (ownOrder) "none" else Prefs.libraryGroup
        rows = LibraryMath.rows(list, group, System.currentTimeMillis(), oldestFirst = sortNow() == "oldest")
        paintShelves(byKey, readable)
        // 🔍 Recent searches too (watch history may have been cleared meanwhile, in Settings).
        paintRecents()
        paintListBar()
        if (!pickMode && !privateMode) howTo.visibility = if (Prefs.tutorialMode) VISIBLE else GONE
        adapter.notifyDataSetChanged()
        if (!keepScroll) grid.scrollToPosition(0)
        paintMessage()
        paintSelection()
    }

    /** 📁 The folder showing's own order, if one was chosen in it. */
    private fun folderSort(): String? = FolderSort.key(filter, privateMode)?.let { FolderSort.get(Prefs.folderSorts, it) }

    /** The order in use: the folder's own, else the library's. */
    private fun sortNow(): String = folderSort() ?: Prefs.sort

    /** Sorts by [id]: in a folder, that folder only (null: as the library again); anywhere else, the library. */
    private fun chooseSort(id: String?) {
        val folder = FolderSort.key(filter, privateMode)
        if (folder != null) Prefs.folderSorts = FolderSort.set(Prefs.folderSorts, folder, id)
        else if (id != null) Prefs.sort = id
        shuffleSeed = System.nanoTime()
        refresh()
    }

    private fun sorted(list: List<VideoRef>): List<VideoRef> = when (sortNow()) {
        "oldest" -> list.sortedBy { it.modified }
        "name" -> list.sortedBy { it.name.lowercase() }
        "largest" -> list.sortedByDescending { it.size }
        "smallest" -> list.sortedBy { if (it.size > 0) it.size else Long.MAX_VALUE }
        "longest" -> list.sortedByDescending { it.durationMs }
        "shortest" -> list.sortedBy { if (it.durationMs > 0) it.durationMs else Long.MAX_VALUE }
        "views" -> list.sortedByDescending { Store.get(it.key)?.views ?: 0 }
        "shuffle" -> list.sortedBy { it.uri }.shuffled(java.util.Random(shuffleSeed)) // stable until Shuffle is picked again
        else -> list.sortedByDescending { it.modified }
    }

    /** Sort, 🗂 sections and ☰ list or ▦ pictures, in one menu. */
    /** 🔎 Length, shape, quality and how far watched: one choice each, remembered. */
    fun showFilters(): androidx.appcompat.app.AlertDialog {
        var f = Prefs.libraryFilters
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(18), dp(6), dp(18), 0)
        }
        fun row(title: String, key: String, options: List<Pair<String, String>>, now: String, set: (String) -> Unit) {
            box.addView(context.text(title, 13f, R.color.muted, bold = true).apply { setPadding(0, dp(10), 0, dp(2)) })
            val group = ChipGroup(context).apply { isSingleSelection = true; isSelectionRequired = true }
            for ((id, label) in options) group.addView(Chip(context).apply {
                text = label
                isCheckable = true
                isChecked = id == now
                named("filter:$key:${id.ifEmpty { "any" }}")
                setOnClickListener { set(id) }
            })
            box.addView(group)
        }
        row("LENGTH", "length", LibraryMath.LENGTHS, f.length) { f = f.copy(length = it) }
        row("SHAPE", "shape", LibraryMath.SHAPES, f.shape) { f = f.copy(shape = it) }
        row("QUALITY", "quality", LibraryMath.QUALITIES, f.quality) { f = f.copy(quality = it) }
        row("WATCHED", "watched", LibraryMath.WATCHED, f.watched) { f = f.copy(watched = it) }
        return androidx.appcompat.app.AlertDialog.Builder(context)
            .setTitle("🔎 Show only")
            .setView(android.widget.ScrollView(context).apply { addView(box) })
            .setPositiveButton("Show") { _, _ -> Prefs.libraryFilters = f; refresh() }
            .setNeutralButton("Clear") { _, _ -> Prefs.libraryFilters = LibraryMath.Filters(); refresh() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    internal fun showSort(anchor: View): PopupMenu {
        val opts = listOf(
            "newest" to "Newest first", "oldest" to "Oldest first", "name" to "Name", "largest" to "Largest", "smallest" to "Smallest",
            "longest" to "Longest", "shortest" to "Shortest", "views" to "Most viewed", "shuffle" to "Shuffle",
        )
        val groups = listOf("none" to "No sections", "date" to "🗂 Sections by date", "folder" to "🗂 Sections by folder")
        val views = listOf(false to "▦ Pictures", true to "☰ List")
        val folder = if (FolderSort.key(filter, privateMode) != null) filter.substringAfter(':') else null
        val sort = sortNow()
        return PopupMenu(context, anchor).apply {
            // 📁 In a folder the order is that folder's own: said at the top, with a way back.
            if (folder != null) menu.add(1, 300, 0, "📁 Order for “$folder” only").isEnabled = false
            opts.forEachIndexed { i, (id, label) -> menu.add(1, i, 1 + i, (if (sort == id) "✓ " else "") + label) }
            if (folderSort() != null) menu.add(1, 301, 50, if (privateMode) "↩ Same as All private" else "↩ Same as All videos")
            groups.forEachIndexed { i, (id, label) -> menu.add(2, 100 + i, 100 + i, (if (Prefs.libraryGroup == id) "✓ " else "") + label) }
            views.forEachIndexed { i, (list, label) -> menu.add(3, 200 + i, 200 + i, (if (Prefs.libraryList == list) "✓ " else "") + label) }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    in 200..299 -> setListView(views[item.itemId - 200].first)
                    in 100..199 -> { Prefs.libraryGroup = groups[item.itemId - 100].first; refresh() }
                    301 -> chooseSort(null)
                    in opts.indices -> chooseSort(opts[item.itemId].first)
                }
                true
            }
            show()
        }
    }

    /** ☰ A compact list, or ▦ pictures. */
    internal fun setListView(list: Boolean) {
        Prefs.libraryList = list
        (grid.layoutManager as GridLayoutManager).spanCount = columns()
        grid.recycledViewPool.clear()
        adapter.notifyDataSetChanged()
    }

    /** For tests: what the grid shows, headers and videos. */
    internal fun rowsForTest() = rows
    /** For tests: the videos shown, in order. */
    internal fun shownForTest() = shown
    /** The videos on show now (after the chip, filters and search). */
    fun shownVideos(): List<VideoRef> = shown
    internal fun searchForTest(q: String) { search.setText(q) }

    private fun paintMessage() {
        val access = MediaRepo.access(context)
        if (privateMode) {
            if (shown.isEmpty() && loaded) {
                message.text = when {
                    Prefs.libraryFilters.any -> NO_MATCH
                    query.isNotEmpty() -> "No private videos match “$query”."
                    filter == "fav" -> "No private favorites yet."
                    filter == "recent" || filter == "most" -> "Nothing watched here yet."
                    filter.startsWith("list:") -> EMPTY_LIST
                    else -> "No private videos yet.\n\nFind the videos other apps have hidden on this phone, or add a folder with ⋮. " +
                        "You can also hide videos from the main library: long-press them there and tap the lock."
                }
                messageButton.text = "Find hidden videos"
                messageButton.visibility = if (filter == "all" && query.isEmpty()) VISIBLE else GONE
                messageBox.visibility = VISIBLE
            } else messageBox.visibility = GONE
            return
        }
        when {
            access == MediaRepo.Access.NONE && (filter == "all" || filter.startsWith("folder:")) -> {
                message.text = context.getString(R.string.gallery_access_explanation) +
                    if (pickMode) "" else "\n\nYou can still open a single video with ⋮ → Open a file."
                messageButton.text = "Allow access"
                messageButton.visibility = VISIBLE
                messageBox.visibility = VISIBLE
            }
            shown.isEmpty() && loaded -> {
                message.text = when {
                    Prefs.libraryFilters.any -> NO_MATCH
                    query.isNotEmpty() -> "No videos match “$query”."
                    filter == "fav" -> "No favorites yet. Long-press a tile and tap ♡ in the bar below, or tap ♡ in the player."
                    filter == "recent" || filter == "most" -> "Nothing watched yet."
                    filter.startsWith("list:") -> EMPTY_LIST
                    else -> "No videos found on this phone."
                }
                messageButton.visibility = if (access == MediaRepo.Access.SOME) VISIBLE else GONE
                messageButton.text = "Allow more videos"
                messageBox.visibility = VISIBLE
            }
            else -> messageBox.visibility = GONE
        }
    }

    private fun paintSelection() {
        if (selected.isEmpty()) {
            selectBar.visibility = GONE
        } else {
            selectBar.visibility = VISIBLE
            selectLabel.text = "${selected.size} picked"
            selectHint.text = if (selected.size >= pickLimit) (if (pickMode) "No room for more" else "The most at once") else "Tap up to ${pickLimit - selected.size} more"
            if (pickMode) addPicked.text = "＋ Add ${selected.size}"
        }
        adapter.notifyItemRangeChanged(0, rows.size, PAYLOAD_SELECTION)
    }

    /** Only picks that still belong here: one moved into (or out of) the private area meanwhile is left out. */
    private fun pickedRefs(): List<VideoRef> = selected.mapNotNull { selectedRefs[it] }.filter { belongsHere(it) }

    private fun belongsHere(r: VideoRef) = Store.isPrivate(r.key) == privateMode

    /** Drops picks that have moved into (or out of) the private area since they were picked. */
    private fun dropMisplacedPicks() {
        val stale = selectedRefs.filterValues { !belongsHere(it) }.keys.toList()
        stale.forEach { selected.remove(it); selectedRefs.remove(it) }
    }

    /** Are videos picked (after a long-press)? */
    fun picking() = selected.isNotEmpty()

    /** ⋯ on the selection bar. Ids are public so tests can press them. */
    fun selectionMenu(anchor: View) {
        val refs = pickedRefs()
        PopupMenu(context, anchor).apply {
            val allFav = refs.isNotEmpty() && refs.all { Store.isFavorite(it.key) }
            menu.add(0, MENU_FAV, 1, if (allFav) "♡ Remove from favorites" else "♥ Add to favorites")
            menu.add(0, MENU_PRIVATE, 2, if (privateMode) "🔓 Unhide (back to the gallery and library)" else "🔒 Hide (into the vault)")
            if (refs.size == 1) menu.add(0, MENU_INFO, 3, "ℹ️ Info")
            if (refs.size == 1 && !refs[0].isRemote) menu.add(0, MENU_RENAME, 3, "✏ Rename…")
            if (!pickMode && refs.count { !it.isRemote } > 1) menu.add(0, MENU_RENAME_ALL, 3, "✏ Rename all (Name 1, Name 2…)…")
            if (!pickMode && privateMode && Privacy.unlocked && !Privacy.decoy) menu.add(0, MENU_VAULT_FOLDER, 1, "📂 Move to private folder…")
            if (!pickMode) menu.add(0, MENU_TAGS, 1, "🏷 Tags…")
            if (!pickMode && privateMode && !Privacy.decoy && refs.any { !it.isRemote }) menu.add(0, MENU_SEND_PC, 3, "🖥 Send to the PC vault…")
            if (!pickMode) menu.add(0, MENU_LOOP, 0, if (refs.size == 1) "🔁 Loop its clips" else "🔁 Loop their clips, one after another")
            if (!pickMode) menu.add(0, MENU_ADD_LIST, 1, "📃 Add to a playlist…")
            if (!pickMode && refs.any { !it.isRemote }) {
                menu.add(0, MENU_MAIN_BATCH, 2, if (refs.size == 1) "✂ Set where it really starts and ends…" else "✂ Set start and end, one video after another…")
                menu.add(0, MENU_SERIES, 2, "✂ Same trim for all (a series' intro and credits)…")
            }
            if (!pickMode) menu.add(0, MENU_CATALOG, 2, if (refs.size == 1) "🔎 Find the action and close-ups" else "🔎 Find the action and close-ups in these")
            if (!pickMode) menu.add(0, MENU_PLAY_NEXT, 1, "⏭ Play next")
            if (!pickMode) menu.add(0, MENU_QUEUE, 1, "➕ Add to the queue")
            if (!pickMode && currentList() != null) {
                menu.add(0, MENU_LIST_TOP, 1, "⬆ Move to the top of the playlist")
                menu.add(0, MENU_LIST_BOTTOM, 1, "⬇ Move to the bottom")
                menu.add(0, MENU_LIST_REMOVE, 1, "➖ Take out of this playlist")
            }
            if (!pickMode && refs.size == 1 && Store.loopableClips(refs[0].key).isNotEmpty()) menu.add(0, MENU_PICK_CLIP, 0, "▤ Play one of its clips…")
            if (!pickMode && refs.size == 1 && Store.marks(refs[0].key).isNotEmpty()) menu.add(0, MENU_REEL, 0, "✨ Highlight reel from its marks…")
            if (!pickMode && refs.size == 1 && !refs[0].isRemote && !refs[0].uri.startsWith("android.resource")) menu.add(0, MENU_TURN, 3, "🔄 Turn the file for good…")
            menu.add(0, MENU_DELETE, 4, "🗑 Delete from the phone…")
            // 🔐 One private video at a time, in an app VB Player trusts.
            if (privateMode && refs.size == 1 && VaultShare.canOpen(refs[0])) {
                TrustedApps.installed(context).forEachIndexed { i, (app, _) -> menu.add(0, MENU_OPEN_IN + i, 5 + i, VaultShare.label(app)) }
            }
            setOnMenuItemClickListener { onSelectionAction(it.itemId); true }
            showActionSheet(context, "Selected videos", menu)
        }
    }

    private fun chooseVaultFolder(refs: List<VideoRef>) {
        if (!privateMode || !Privacy.unlocked || Privacy.decoy || refs.isEmpty()) return
        val folders = Store.vaultFolders()
        fun place(name: String) {
            Store.fileInVaultFolder(refs, name)
            clearSelection()
            refresh(keepScroll = true)
        }
        val labels = listOf("Create a folder…", "Remove from folder") + folders
        val dialog = androidx.appcompat.app.AlertDialog.Builder(context).setTitle("Private folder").setItems(labels.toTypedArray()) { _, index ->
            when (index) {
                0 -> Rename.ask(context, "New private folder", "", "Folder name") { place(it) }
                1 -> place("")
                else -> place(folders[index - 2])
            }
        }.create()
        PrivacyDialogs.protect(dialog, context)
        dialog.show()
    }

    fun onSelectionAction(id: Int) {
        val refs = pickedRefs()
        when (id) {
            MENU_FAV -> favSelected()
            MENU_PRIVATE -> privateSelected(!privateMode)
            MENU_INFO -> refs.firstOrNull()?.let { listener.onInfo(it) }
            MENU_RENAME -> refs.singleOrNull()?.let { listener.onRename(it) }
            MENU_RENAME_ALL -> { val local = refs.filter { !it.isRemote }; selected.clear(); selectedRefs.clear(); paintSelection(); listener.onRenameAll(local) }
            MENU_TAGS -> askTags(refs)
            MENU_CATALOG -> (context as? android.app.Activity)?.let { a ->
                selected.clear(); selectedRefs.clear(); paintSelection()
                app.videobrowser.player.catalog.CatalogUi.scanAll(a, refs)
            }
            MENU_VAULT_FOLDER -> chooseVaultFolder(refs)
            MENU_SEND_PC -> { selected.clear(); selectedRefs.clear(); paintSelection(); listener.onSendToPc(refs) }
            MENU_DELETE -> if (refs.isNotEmpty()) listener.onDelete(refs)
            MENU_PICK_CLIP -> refs.singleOrNull()?.let { r ->
                selected.clear(); selectedRefs.clear(); paintSelection()
                listener.onClipsOf(r)
            }
            in MENU_OPEN_IN until MENU_OPEN_IN + 10 -> {
                val app = TrustedApps.installed(context).getOrNull(id - MENU_OPEN_IN)?.first
                val r = refs.singleOrNull()
                if (app != null && r != null) {
                    selected.clear(); selectedRefs.clear(); paintSelection()
                    listener.onOpenIn(r, app)
                }
            }
            MENU_LOOP -> if (refs.isNotEmpty()) {
                selected.clear(); selectedRefs.clear(); paintSelection()
                listener.onLoopClips(refs)
            }
            MENU_ADD_LIST -> if (refs.isNotEmpty()) addToList(refs)
            MENU_MAIN_BATCH -> {
                val local = refs.filter { !it.isRemote }
                selected.clear(); selectedRefs.clear(); paintSelection()
                app.videobrowser.player.player.MainBatch.start(local, privateMode)?.let { listener.onPlayWhole(it) }
            }
            MENU_SERIES -> { val local = refs.filter { !it.isRemote }; selected.clear(); selectedRefs.clear(); paintSelection(); askSeriesTrim(local) }
            MENU_PLAY_NEXT, MENU_QUEUE -> if (refs.isNotEmpty()) {
                selected.clear(); selectedRefs.clear(); paintSelection()
                app.videobrowser.player.player.PlayQueue.add(refs, privateMode, next = id == MENU_PLAY_NEXT)
                val n = app.videobrowser.player.player.PlayQueue.size(privateMode)
                android.widget.Toast.makeText(context, (if (id == MENU_PLAY_NEXT) "⏭ Next up" else "➕ In the queue") + " ($n waiting): it plays when the video playing ends", android.widget.Toast.LENGTH_SHORT).show()
            }
            MENU_TURN -> refs.singleOrNull()?.let { r ->
                selected.clear(); selectedRefs.clear(); paintSelection()
                listener.onTurnFile(r)
            }
            MENU_REEL -> refs.singleOrNull()?.let { r ->
                selected.clear(); selectedRefs.clear(); paintSelection()
                (context as? android.app.Activity)?.let { app.videobrowser.player.edits.Highlights.ask(it, r, privateMode) }
            }
            MENU_LIST_TOP, MENU_LIST_BOTTOM, MENU_LIST_REMOVE -> currentList()?.let { p ->
                val keys = refs.mapTo(HashSet()) { it.key }
                selected.clear(); selectedRefs.clear()
                if (id == MENU_LIST_REMOVE) Store.removeFromPlaylist(p.id, keys) else Store.movePlaylistVideos(p.id, keys, toTop = id == MENU_LIST_TOP)
                refresh(keepScroll = true)
            }
        }
    }

    /** 🙈 Leave folder [f] out of the library (its videos stay on the phone). Public so tests can call it. */
    fun askHideFolder(f: String): androidx.appcompat.app.AlertDialog = androidx.appcompat.app.AlertDialog.Builder(context)
        .setTitle("🙈 Leave “$f” out?")
        .setMessage("Its videos stay on the phone and in other apps, but VB Player's library won't show them. ⚙ Settings → Library shows them again.")
        .setPositiveButton("Leave out") { _, _ ->
            Prefs.hiddenFolders = Prefs.hiddenFolders + f
            if (filter == "folder:$f") filter = "all"
            selectedRefs.filterValues { it.folder == f }.keys.toList().forEach { selected.remove(it); selectedRefs.remove(it) }
            refresh()
        }
        .setNegativeButton("Cancel", null)
        .show()

    /* ---------- 📃 playlists ---------- */

    /** The playlist chosen in the chips, if it's still this area's. */
    private fun currentList(): app.videobrowser.player.data.Playlist? =
        filter.takeIf { it.startsWith("list:") }?.let { Store.playlist(it.removePrefix("list:")) }?.takeIf { Store.isPrivatePlaylist(it) == privateMode }

    private fun paintListBar() {
        val p = if (pickMode) null else currentList()
        listBar.visibility = if (p != null) VISIBLE else GONE
        if (p != null) listLabel.text = "📃 ${p.name} · ${if (shown.size == 1) "1 video" else "${shown.size} videos"}"
    }

    /** ▶ or 🔀 on the playlist bar: what it shows (those VB Player can play), in its order or shuffled. */
    private fun playList(shuffle: Boolean) {
        val p = currentList() ?: return
        if (shown.isEmpty()) {
            android.widget.Toast.makeText(context, "Nothing in this playlist yet", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        listener.onPlayList(if (shuffle) shown.shuffled() else shown, p.name)
    }

    /** ⋯ on the playlist bar. Ids are public so tests can press them. */
    fun listMenu(anchor: View) {
        PopupMenu(context, anchor).apply {
            menu.add(0, MENU_LIST_RENAME, 0, "✏ Rename the playlist…")
            menu.add(0, MENU_LIST_DELETE, 1, "🗑 Delete the playlist…")
            setOnMenuItemClickListener { onListAction(it.itemId); true }
            show()
        }
    }

    fun onListAction(id: Int) {
        val p = currentList() ?: return
        when (id) {
            MENU_LIST_RENAME -> Rename.ask(context, "✏ Rename the playlist", p.name, "Playlist name") { name ->
                Store.renamePlaylist(p.id, name)
                refresh(keepScroll = true)
            }
            MENU_LIST_DELETE -> androidx.appcompat.app.AlertDialog.Builder(context)
                .setMessage("Delete the playlist “${p.name}”? Its videos stay.")
                .setPositiveButton("Delete") { _, _ ->
                    Store.deletePlaylist(p.id)
                    filter = "all"
                    refresh()
                }
                .setNegativeButton("Keep", null)
                .show()
        }
    }

    /** Selection ⋯ → 📃 Add to a playlist: one of this area's, or a new one. */
    private fun addToList(refs: List<VideoRef>) {
        val lists = Store.playlists(privateMode)
        val names = lists.map { "📃 ${it.name} (${it.videos.size})" } + "＋ New playlist…"
        fun done(text: String) {
            selected.clear(); selectedRefs.clear()
            refresh(keepScroll = true)
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
        }
        androidx.appcompat.app.AlertDialog.Builder(context)
            .setTitle("📃 Add to a playlist")
            .setItems(names.toTypedArray()) { _, which ->
                val p = lists.getOrNull(which)
                if (p == null) {
                    Rename.ask(context, "📃 New playlist", "", "Playlist name") { name ->
                        val made = Store.newPlaylist(name, refs, private = privateMode)
                        done("Made “${made.name}” with ${count(refs.size)}")
                    }
                } else {
                    val n = Store.addToPlaylist(p.id, refs)
                    done(if (n == 0) "Already in “${p.name}”" else "Added ${count(n)} to “${p.name}”")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun count(n: Int) = if (n == 1) "1 video" else "$n videos"

    /** Is a 📃 playlist's chip chosen (for the 👣 guide)? */
    fun showingList() = currentList() != null

    /** For tests: the playlist chosen. */
    internal fun listForTest() = currentList()
    internal fun chooseForTest(id: String) { filter = id; buildChips(); refresh() }

    /** For tests: [refs] picked, as a long-press would. */
    internal fun selectForTest(refs: List<VideoRef>) {
        selected.clear(); selectedRefs.clear()
        refs.forEach { selected += it.uri; selectedRefs[it.uri] = it }
        paintSelection()
    }

    /** After videos were deleted: take them off the screen. */
    fun removeDeleted(refs: List<VideoRef>) {
        val gone = refs.map { it.uri }.toSet()
        all = all.filterNot { it.uri in gone }
        selected.removeAll(gone); gone.forEach { selectedRefs.remove(it) }
        buildChips()
        refresh(keepScroll = true)
    }

    private fun favSelected() {
        val refs = pickedRefs()
        val makeFav = !refs.all { Store.isFavorite(it.key) }
        refs.forEach { Store.setFavorite(it, makeFav) }
        android.widget.Toast.makeText(context, if (makeFav) "Added to ♥ Favorites" else "Removed from Favorites", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun privateSelected(private: Boolean) {
        // Hiding needs a PIN first, or the videos would have nowhere to be seen again.
        if (private && !Privacy.hasPin()) { PinDialogs.setPin(context) { privateSelected(true) }; return }
        val refs = pickedRefs()
        if (refs.isEmpty()) return
        // 🔒 Videos in the phone's gallery: the screen offers to move them into the vault, out of the gallery.
        if (private && refs.any { Vault.canMoveIn(it) } && listener.onHide(refs)) return
        // 🔓 Videos kept in VB Player's own storage go back into the gallery.
        val kept = if (private) emptyList() else refs.filter { VideoFiles.isPrivateFile(context, it.uri) }
        if (kept.isNotEmpty()) listener.onPutBack(kept)
        // Files another app hid can only be shown here; phone-library videos and PC links can come back out.
        val movable = if (private) refs else refs.filterNot { foundHidden(it) }
        if (movable.isEmpty()) {
            if (kept.isEmpty()) android.widget.Toast.makeText(context, "These are hidden by another app, so VB Player can only show them here", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        Store.setPrivate(movable, private)
        selected.clear(); selectedRefs.clear()
        if (!private) all = all.filterNot { r -> movable.any { it.uri == r.uri } }
        buildChips()
        refresh(keepScroll = true)
        android.widget.Toast.makeText(
            context,
            if (private) "${movable.size} hidden in VB Player. Type your PIN in Search to see them." else "${movable.size} back in the main library",
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    /** Found by "Find hidden videos" (a file path) or in a folder added to the private area (a tree document). */
    private fun foundHidden(r: VideoRef): Boolean {
        val u = android.net.Uri.parse(r.uri)
        return u.scheme == "file" || (u.scheme == "content" && u.pathSegments.firstOrNull() == "tree")
    }

    private fun playSelected() {
        val refs = pickedRefs()
        selected.clear(); selectedRefs.clear()
        paintSelection()
        if (refs.isNotEmpty()) listener.onPlay(refs)
    }

    private fun toggleSelect(ref: VideoRef) {
        if (selected.remove(ref.uri)) {
            selectedRefs.remove(ref.uri)
        } else {
            if (selected.size >= pickLimit) {
                android.widget.Toast.makeText(context, if (pickMode) "Room for $pickLimit more" else "Up to $MAX_PICKS videos at once", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            selected += ref.uri
            selectedRefs[ref.uri] = ref
        }
        paintSelection()
    }

    /** 🔍 Recent searches are kept only in the ordinary library, with history on, and never a PIN. */
    private fun keepsSearches() = !privateMode && !pickMode && !(Prefs.ready && Prefs.incognito)

    /** 🔍 The search now, kept as a recent one (asked for with the keyboard's search, or a video opened from it). */
    private fun rememberSearch() {
        val q = query
        if (!keepsSearches() || q.isEmpty() || shown.isEmpty() || !SearchHistory.keepable(q)) return
        Prefs.searchHistory = SearchHistory.encode(SearchHistory.add(SearchHistory.decode(Prefs.searchHistory), q))
    }

    /** 🔍 Recent searches as chips while the search box is empty and in use; a tap searches again, ✕ forgets them. */
    private fun paintRecents() {
        val usingSearch = search.hasFocus() || recents.hasFocus()
        val history = if (usingSearch && query.isEmpty() && keepsSearches()) SearchHistory.decode(Prefs.searchHistory) else emptyList()
        if (history == recentQueries) return
        recentQueries = history
        recents.visibility = if (history.isEmpty()) GONE else VISIBLE
        val row = recents.getChildAt(0) as LinearLayout
        row.removeAllViews()
        if (history.isEmpty()) return
        history.forEachIndexed { i, q ->
            row.addView(context.pill("🕘 $q") {
                search.requestFocus()
                search.setText(q)
                search.setSelection(q.length)
            }.named("lib:recent$i"),
                lp(WRAP, WRAP).apply { marginEnd = dp(6) })
        }
        row.addView(context.pill("✕ Clear") {
            search.requestFocus()
            Prefs.searchHistory = ""
            paintRecents()
        }.named("lib:recentClear"))
    }

    /** For tests: the recent searches showing. */
    internal fun recentsForTest(): List<String> = if (recents.visibility != VISIBLE) emptyList() else
        (recents.getChildAt(0) as LinearLayout).let { r -> (0 until r.childCount).map { (r.getChildAt(it) as android.widget.TextView).text.toString() } }

    private fun onTileTap(ref: VideoRef) {
        when {
            selected.isNotEmpty() -> toggleSelect(ref)
            // Adding: a tap adds that one at once; a long-press starts picking several.
            pickMode -> listener.onPick(ref)
            else -> { rememberSearch(); listener.onPlayFrom(ref, app.videobrowser.player.player.UpNextMath.after(shown, ref)) }
        }
    }

    private fun quickAction(ref: VideoRef, action: String, anchor: View) {
        if (pickMode || picking() || !belongsHere(ref) || (privateMode && (!Privacy.unlocked || Privacy.decoy))) return
        when (action) {
            "menu" -> {
                val actions = listOf(
                    (if (Store.isFavorite(ref.key)) "Remove favorite" else "Add favorite") to "favorite",
                    "Play next" to "next", "Add to queue" to "queue", "Video information" to "info",
                )
                val popup = PopupMenu(context, anchor)
                actions.forEachIndexed { index, pair -> popup.menu.add(0, index + 1, index, pair.first) }
                popup.setOnMenuItemClickListener { quickAction(ref, actions[it.itemId - 1].second, anchor); true }
                showActionSheet(context, ref.name, popup.menu)
            }
            "info" -> listener.onInfo(ref)
            "favorite" -> {
                val favorite = !Store.isFavorite(ref.key)
                Store.setFavorite(ref, favorite)
                refresh(keepScroll = true)
                android.widget.Toast.makeText(context, if (favorite) "Added to favorites" else "Removed from favorites", android.widget.Toast.LENGTH_SHORT).show()
            }
            "queue", "next" -> {
                app.videobrowser.player.player.PlayQueue.add(listOf(ref), privateMode, next = action == "next")
                android.widget.Toast.makeText(context, if (action == "next") "Playing next" else "Added to queue", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Long-press picks videos to play together (up to twelve); tapping then adds more. */
    @Suppress("UNUSED_PARAMETER")
    private fun onTileLongPress(ref: VideoRef, anchor: View) {
        anchor.buzz(strong = true)
        toggleSelect(ref)
    }

    /** The picker opens again: nothing picked yet. */
    fun clearSelection() {
        if (selected.isEmpty()) return
        selected.clear(); selectedRefs.clear(); paintSelection()
    }

    /* ---------- tiles ---------- */

    private inner class TileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when {
            rows[position] is LibraryMath.Header -> TYPE_HEADER
            Prefs.libraryList -> TYPE_ROW
            else -> TYPE_TILE
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == TYPE_HEADER) HeaderHolder(parent.context.text("", 14f, R.color.muted, bold = true).apply {
                setPadding(dp(8), dp(14), dp(8), dp(4))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            })
            else TileHolder(TileView(parent.context, list = viewType == TYPE_ROW))
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is LibraryMath.Header -> (holder as HeaderHolder).bind(r)
                is VideoRef -> (holder as TileHolder).bind(r)
            }
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            val r = rows[position]
            if (r !is VideoRef) { onBindViewHolder(holder, position); return }
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) (holder as TileHolder).paintSelected(r)
            else (holder as TileHolder).bind(r)
        }
    }

    private class HeaderHolder(val label: TextView) : RecyclerView.ViewHolder(label) {
        fun bind(h: LibraryMath.Header) {
            label.text = "${h.title} · ${h.count}"
            label.named("lib:section")
        }
    }

    private inner class TileHolder(val tile: TileView) : RecyclerView.ViewHolder(tile) {
        fun bind(ref: VideoRef) {
            val rec = Store.get(ref.key)
            // The first video is the one tips and walkthroughs point at.
            tile.named(if (shown.firstOrNull() === ref) "lib:first" else "lib:tile")
            tile.title.text = ref.name
            tile.quick.visibility = if (pickMode) GONE else VISIBLE
            tile.quick.contentDescription = "Quick actions for ${ref.name}"
            tile.quick.setOnClickListener { quickAction(ref, "menu", tile.quick) }
            tile.onNameSwipe = if (pickMode) null else { right -> quickAction(ref, Prefs.swipeAction(right), tile.quick) }
            tile.info.text = listOf(
                Format.res(ref.width, ref.height),
                Format.size(ref.size),
                if (ref.isRemote) "from the PC" else Format.date(ref.modified),
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            tile.duration.text = if (ref.durationMs > 0) Format.dur(ref.durationMs) else ""
            tile.duration.visibility = if (ref.durationMs > 0) VISIBLE else GONE
            val nClips = rec?.clips?.count { it.on } ?: 0
            tile.clips.text = "✂ $nClips"
            tile.clips.visibility = if (nClips > 0) VISIBLE else GONE
            // ✂ N: a tap lists its clips to pick one to play (picking videos or adding them, the tile's own tap).
            if (nClips > 0 && !pickMode) {
                tile.clips.setOnClickListener { if (selected.isEmpty()) listener.onClipsOf(ref) else toggleSelect(ref) }
                tile.clips.contentDescription = "Its $nClips clips: pick one to play"
            } else {
                tile.clips.setOnClickListener(null)
                tile.clips.isClickable = false
            }
            tile.fav.visibility = if (rec?.fav == true) VISIBLE else GONE
            tile.fresh.visibility = if (Prefs.newBadge && LibraryMath.isNew(ref, rec)) VISIBLE else GONE
            val pos = rec?.pos ?: 0
            val dur = maxOf(ref.durationMs, rec?.ref?.durationMs ?: 0)
            if (pos > 0 && dur > 0) {
                tile.progress.visibility = VISIBLE
                tile.progress.progress = ((pos * 1000) / dur).toInt()
            } else tile.progress.visibility = GONE
            ThumbLoader.load(tile.image, ref)
            tile.scrubRef = ref
            tile.onScrubEnd = { ThumbLoader.load(tile.image, ref) }
            tile.setOnClickListener { onTileTap(ref) }
            tile.setOnLongClickListener { onTileLongPress(ref, tile); true }
            paintSelected(ref)
        }

        fun paintSelected(ref: VideoRef) {
            val i = selected.indexOf(ref.uri)
            tile.check.visibility = if (i >= 0) VISIBLE else GONE
            tile.check.text = String.format(java.util.Locale.getDefault(), "%d", i + 1)
            tile.frame.foreground = if (i >= 0) androidx.appcompat.content.res.AppCompatResources.getDrawable(tile.context, R.drawable.tile_selected) else null
        }
    }

    /** A video: a picture with its name under it, or ([list]) a small picture with its details beside it. */
    @SuppressLint("ViewConstructor")
    private class TileView(context: Context, list: Boolean = false) : LinearLayout(context) {
        val frame = AspectFrame(context, 16f / 9f)
        val image = ImageView(context)
        val duration: TextView
        val clips: TextView
        val fav: TextView
        /** 🆕 Added lately, not started yet. */
        val fresh: TextView
        val check: TextView
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        val quick = context.iconButton(R.drawable.ic_more_vert, "Quick actions") {}
        var onNameSwipe: ((Boolean) -> Unit)? = null
        private var nameSwipe = false
        val title: TextView
        val info: TextView
        /** 👆 While a finger drags across the picture: the time it's at. */
        val scrubTime: TextView

        /** 👆 The video this tile shows, to flip through by dragging across its picture. */
        var scrubRef: VideoRef? = null
        /** The drag ended: the tile shows its own picture again. */
        var onScrubEnd: (() -> Unit)? = null
        private var downX = 0f
        private var downY = 0f
        private var onPicture = false
        private var scrubbing = false
        private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

        init {
            orientation = if (list) HORIZONTAL else VERTICAL
            if (list) gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), if (list) dp(4) else dp(8))
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId)
            pressScale()

            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.setBackgroundColor(context.color(R.color.surface))
            frame.addView(image, flp(MATCH, MATCH))
            // Badges sit on the picture, on a dark backing: white in every theme.
            fun badge(gravity: Int) = context.text("", 12f, R.color.text, bold = true).apply {
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.badge_bg)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                layoutParams = flp(WRAP, WRAP, gravity).apply { setMargins(dp(5), dp(5), dp(5), dp(7)) }
            }
            duration = badge(Gravity.BOTTOM or Gravity.END)
            clips = badge(Gravity.TOP or Gravity.START)
            fav = badge(Gravity.TOP or Gravity.END).apply { text = "♥"; setTextColor(context.color(R.color.accent)) }
            fresh = badge(Gravity.BOTTOM or Gravity.START).apply {
                text = "NEW"; textSize = 10f
                setBackgroundColor(context.color(R.color.accent))
                contentDescription = "New: added lately, not watched yet"
                named("lib:new")
            }
            check = badge(Gravity.CENTER).apply {
                textSize = 20f
                setBackgroundColor(context.color(R.color.accent))
                setPadding(dp(12), dp(4), dp(12), dp(4))
            }
            scrubTime = badge(Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { visibility = GONE; named("lib:scrubtime") }
            frame.addView(duration); frame.addView(clips); frame.addView(fav); frame.addView(fresh); frame.addView(check); frame.addView(scrubTime)
            progress.max = 1000
            progress.progressTintList = android.content.res.ColorStateList.valueOf(context.color(R.color.accent))
            progress.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.argb(120, 0, 0, 0))
            frame.addView(progress, flp(MATCH, dp(4), Gravity.BOTTOM))
            addView(frame, if (list) lp(dp(128), WRAP) else lp(MATCH, WRAP))

            title = context.text("", if (list) 14f else 13f, R.color.text).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(2), dp(4), dp(2), 0) }
            info = context.text("", 11f, R.color.muted).apply { maxLines = if (list) 2 else 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(2), dp(1), dp(2), 0) }
            val titleRow = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(title, lp(0, WRAP, 1f))
                addView(quick, lp(dp(44), dp(44)))
            }
            if (list) {
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(10), 0, dp(4), 0)
                    addView(titleRow, lp(MATCH, WRAP))
                    addView(info, lp(MATCH, WRAP))
                }, lp(0, WRAP, 1f))
            } else {
                addView(titleRow, lp(MATCH, WRAP))
                addView(info, lp(MATCH, WRAP))
            }
        }

        /**
         * 👆 A finger dragged sideways across the picture flips through the video's pictures (where
         * along the picture is where in the video); letting go puts the tile back as it was. A tap,
         * a long press or scrolling the list up and down work as before.
         */
        override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
            val ref = scrubRef
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; scrubbing = false; nameSwipe = false
                    onPicture = e.x >= frame.left && e.x <= frame.right && e.y >= frame.top && e.y <= frame.bottom
                }
                android.view.MotionEvent.ACTION_MOVE -> if (!scrubbing && onPicture && ref != null && ref.durationMs > 0 && !ref.isRemote) {
                    val dx = e.x - downX; val dy = e.y - downY
                    if (kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                        scrubbing = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        // What the touch had started below (a press, a long press) is called off.
                        val cancel = android.view.MotionEvent.obtain(e).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        DragFrames.begin()
                        scrubTime.visibility = VISIBLE
                    }
                }
            }
            if (!onPicture && onNameSwipe != null && e.pointerCount == 1) {
                val dx = e.x - downX
                if (!nameSwipe && e.actionMasked == android.view.MotionEvent.ACTION_MOVE &&
                    kotlin.math.abs(dx) > slop * 2 && kotlin.math.abs(dx) > 2 * kotlin.math.abs(e.y - downY) &&
                    Prefs.swipeAction(dx > 0) != "off") {
                    nameSwipe = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val cancel = android.view.MotionEvent.obtain(e)
                    cancel.action = android.view.MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                if (nameSwipe) {
                    if (e.actionMasked == android.view.MotionEvent.ACTION_UP && kotlin.math.abs(dx) >= dp(46)) onNameSwipe?.invoke(dx > 0)
                    if (e.actionMasked == android.view.MotionEvent.ACTION_UP || e.actionMasked == android.view.MotionEvent.ACTION_CANCEL) nameSwipe = false
                    return true
                }
            }
            if (!scrubbing) return super.dispatchTouchEvent(e)
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> scrubTo(e.x)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    scrubbing = false
                    scrubTime.visibility = GONE
                    DragFrames.end()
                    onScrubEnd?.invoke()
                }
            }
            return true
        }

        private fun scrubTo(x: Float) {
            val ref = scrubRef ?: return
            val ms = LibraryMath.scrubMs(x - frame.left, frame.width, ref.durationMs)
            scrubTime.text = "${Format.dur(ms)} / ${Format.dur(ref.durationMs)}"
            val w = image.width.coerceAtLeast(dp(160)); val h = image.height.coerceAtLeast(dp(90))
            DragFrames.ask(context, ref.uri, ms, w, h) { b -> if (scrubRef === ref) image.setImageBitmap(b) }
        }

        /** For tests: a finger is flipping through the pictures now. */
        fun scrubbingForTest() = scrubbing
    }

    companion object {
        const val MENU_FAV = 1
        const val MENU_PRIVATE = 2
        const val MENU_INFO = 3
        const val MENU_DELETE = 4
        const val MENU_LOOP = 5
        /** As many as the player shows at once. */
        val MAX_PICKS = app.videobrowser.player.player.TileMath.MAX_TILES
        const val MENU_OPEN_IN = 20
        const val MENU_PICK_CLIP = 6
        const val MENU_RENAME = 7
        const val MENU_ADD_LIST = 8
        const val MENU_LIST_TOP = 9
        const val MENU_LIST_BOTTOM = 10
        const val MENU_LIST_REMOVE = 11
        const val MENU_LIST_RENAME = 12
        const val MENU_LIST_DELETE = 13
        const val MENU_REEL = 14
        const val MENU_TURN = 15
        const val MENU_MAIN_BATCH = 18
        const val MENU_SERIES = 19
        const val MENU_TAGS = 30
        const val MENU_VAULT_FOLDER = 33
        const val MENU_CATALOG = 34
        const val MENU_SEND_PC = 32
        const val MENU_RENAME_ALL = 31
        const val MENU_PLAY_NEXT = 16
        const val MENU_QUEUE = 17
        private const val NO_MATCH = "No videos match the 🔎 filters.\n\nTap ✕ on the 🔎 chip above to show them all."
        private const val EMPTY_LIST = "Nothing in this playlist yet.\n\nLong-press videos, then ⋯ → 📃 Add to a playlist."
        private const val PAYLOAD_SELECTION = "sel"
        private const val TYPE_TILE = 0
        private const val TYPE_HEADER = 1
        private const val TYPE_ROW = 2
        private val io = Executors.newSingleThreadExecutor()
        private val privateIo = Executors.newSingleThreadExecutor()
        /** 🔒 The private area's videos as last found: shown at once the next time it opens (only while unlocked). */
        @Volatile private var privateCache: List<VideoRef>? = null

        /** Locked: nothing of the private area is kept ready. */
        fun forgetPrivate() { privateCache = null }
    }
}

/** A frame that keeps a fixed shape (16:9 for video tiles). */
@SuppressLint("ViewConstructor")
class AspectFrame(context: Context, private val ratio: Float) : FrameLayout(context) {
    init { rounded() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w / ratio).toInt()
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}

/** 🗂 The library in sections: by when the videos were made, or by folder. */
object LibraryMath {
    /** 🆕 How long a video counts as new: added (or last changed) within this many days. */
    const val NEW_DAYS = 7

    /** 🆕 A video added lately and never started: on the phone (not the PC), not opened, no place left at, not finished. */
    fun isNew(ref: VideoRef, rec: VideoRecord?, now: Long = System.currentTimeMillis()): Boolean =
        !ref.isRemote && ref.modified > 0 && ref.modified <= now + 60_000 && now - ref.modified < NEW_DAYS * 86_400_000L &&
            (rec == null || (rec.views == 0 && rec.pos <= 0 && rec.done == 0L && rec.last == 0L))

    /** A section's heading, over [count] videos. */
    data class Header(val title: String, val count: Int)

    /** 🔎 What the library shows: by length, shape, quality and how far watched (each "" for any). */
    data class Filters(val length: String = "", val shape: String = "", val quality: String = "", val watched: String = "") {
        val any: Boolean get() = length.isNotEmpty() || shape.isNotEmpty() || quality.isNotEmpty() || watched.isNotEmpty()
    }

    val LENGTHS = listOf("" to "Any length", "short" to "Under 1 min", "medium" to "1–10 min", "long" to "10–30 min", "film" to "Over 30 min")
    val SHAPES = listOf("" to "Any shape", "wide" to "▭ Wide", "tall" to "▯ Upright", "square" to "◻ Square")
    val QUALITIES = listOf("" to "Any quality", "hd" to "HD 720p+", "fhd" to "Full HD 1080p+", "4k" to "4K")
    val WATCHED = listOf("" to "Watched or not", "new" to "Not started", "started" to "Started", "seen" to "Seen")

    /**
     * Does [v] pass [f]? [rotation]: how far it's turned to be shown (an upright phone video is
     * stored wide, turned 90°). [pos] and [views]: where it was left and how often it was opened.
     * One that doesn't say its length or size passes only when that filter is off.
     */
    fun keep(v: VideoRef, f: Filters, rotation: Int = 0, pos: Long = 0, views: Int = 0): Boolean {
        val d = v.durationMs
        when (f.length) {
            "short" -> if (d <= 0 || d >= 60_000) return false
            "medium" -> if (d < 60_000 || d >= 600_000) return false
            "long" -> if (d < 600_000 || d >= 1_800_000) return false
            "film" -> if (d < 1_800_000) return false
        }
        val turned = rotation == 90 || rotation == 270
        val w = if (turned) v.height else v.width
        val h = if (turned) v.width else v.height
        if (f.shape.isNotEmpty() || f.quality.isNotEmpty()) if (w <= 0 || h <= 0) return false
        when (f.shape) {
            "wide" -> if (w <= h * 1.1f) return false
            "tall" -> if (h <= w * 1.1f) return false
            "square" -> if (w > h * 1.1f || h > w * 1.1f) return false
        }
        val short = minOf(w, h)
        when (f.quality) {
            "hd" -> if (short < 720) return false
            "fhd" -> if (short < 1080) return false
            "4k" -> if (short < 2160) return false
        }
        when (f.watched) {
            "new" -> if (views > 0 || pos > 0) return false
            "started" -> if (pos <= 0) return false
            "seen" -> if (views <= 0 || pos > 0) return false
        }
        return true
    }

    /** 🤏 How far a pinch has to spread (or close) to change the tiles by one step: −1 bigger, +1 smaller, 0 not yet. */
    fun pinchStep(scale: Float): Int = when {
        scale >= 1.3f -> -1
        scale <= 0.77f -> 1
        else -> 0
    }

    /** 🤏 Tiles across after one step (1 to 4; the setting's own button goes 1 to 3). */
    fun nextColumns(columns: Int, step: Int): Int = (columns + step).coerceIn(1, 4)

    /** The filters on, in a few words ("Over 30 min · 4K"), or "" for none. */
    fun summary(f: Filters): String = listOf(f.length to LENGTHS, f.shape to SHAPES, f.quality to QUALITIES, f.watched to WATCHED)
        .filter { it.first.isNotEmpty() }
        .mapNotNull { (id, all) -> all.firstOrNull { it.first == id }?.second }
        .joinToString(" · ")

    /** The section a video made at [modifiedMs] goes in, seen at [now]. */
    fun dateSection(modifiedMs: Long, now: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        if (modifiedMs <= 0) return "Date unknown"
        val cal = java.util.Calendar.getInstance(zone)
        fun dayStart(t: Long): Long = cal.run {
            timeInMillis = t
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            timeInMillis
        }
        val today = dayStart(now)
        val day = dayStart(modifiedMs)
        val days = ((today - day) / 86_400_000L).toInt()
        cal.timeInMillis = now
        val (nowYear, nowMonth) = cal.get(java.util.Calendar.YEAR) to cal.get(java.util.Calendar.MONTH)
        cal.timeInMillis = modifiedMs
        val (year, month) = cal.get(java.util.Calendar.YEAR) to cal.get(java.util.Calendar.MONTH)
        return when {
            days <= 0 -> "Today"
            days == 1 -> "Yesterday"
            days < 7 -> "This week"
            year == nowYear && month == nowMonth -> "This month"
            else -> java.text.SimpleDateFormat("MMMM yyyy", java.util.Locale.US).apply { timeZone = zone }.format(java.util.Date(modifiedMs))
        }
    }

    /**
     * 👆 Where in a [durationMs] video a finger [x] along a picture [width] wide points: in steps of
     * a sixtieth (so a few pixels' wobble doesn't ask for a new picture), never past the last second.
     */
    fun scrubMs(x: Float, width: Int, durationMs: Long): Long {
        if (width <= 0 || durationMs <= 0) return 0
        val share = (x / width).coerceIn(0f, 1f)
        val step = maxOf(durationMs / 60, 100L)
        return ((share * durationMs / step).toLong() * step).coerceIn(0L, maxOf(0L, durationMs - 1_000))
    }

    fun folderSection(v: VideoRef): String = when {
        v.isRemote -> "From the PC"
        v.folder.isBlank() -> "Other"
        else -> v.folder
    }

    /**
     * The videos (already sorted) with a [Header] before each section ([group]: "date", "folder",
     * or "none" for no headers). Inside a section they keep their order. Date sections go newest
     * first ([oldestFirst]: the other way); folder sections go by name.
     */
    fun rows(list: List<VideoRef>, group: String, now: Long, oldestFirst: Boolean = false): List<Any> {
        if (group != "date" && group != "folder" || list.isEmpty()) return list
        val sections = LinkedHashMap<String, MutableList<VideoRef>>()
        val newest = HashMap<String, Long>()
        for (v in list) {
            val key = if (group == "date") dateSection(v.modified, now) else folderSection(v)
            sections.getOrPut(key) { ArrayList() } += v
            newest[key] = maxOf(newest[key] ?: Long.MIN_VALUE, v.modified)
        }
        val order = if (group == "folder") sections.keys.sortedBy { it.lowercase() }
        else sections.keys.sortedBy { if (oldestFirst) newest[it] ?: 0 else -(newest[it] ?: 0) }
        val out = ArrayList<Any>(list.size + order.size)
        for (k in order) {
            val vs = sections.getValue(k)
            out.add(Header(k, vs.size))
            out.addAll(vs)
        }
        return out
    }
}
