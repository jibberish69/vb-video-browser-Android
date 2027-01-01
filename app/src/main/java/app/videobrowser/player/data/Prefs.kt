package app.videobrowser.player.data

import android.content.Context
import android.content.SharedPreferences

/** Settings for this phone. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        // ✂ Was: the videos already asked where they really start and end. Nothing asks by itself any more.
        if (sp.contains("mainAsked")) sp.edit().remove("mainAsked").apply()
    }

    /** Whether [init] has run (the saved-data code also runs in tests without settings). */
    val ready: Boolean get() = ::sp.isInitialized

    val skipChoices = intArrayOf(0, 5, 10, 15, 30, 60)
    val hideChoices = intArrayOf(2000, 3000, 5000, 8000)

    /** Seconds a side double-tap jumps; 0 = off. */
    var skipSecs: Int
        get() = sp.getInt("skipSecs", 10)
        set(v) = sp.edit().putInt("skipSecs", v).apply()

    var hideMs: Int
        get() = sp.getInt("hideMs", 3000)
        set(v) = sp.edit().putInt("hideMs", v).apply()

    /** Fill the tiles (crop edges, no black bars). */
    var fill: Boolean
        get() = sp.getBoolean("fill", false)
        set(v) = sp.edit().putBoolean("fill", v).apply()

    /** When the controls drop away, the videos grow to fill their tiles (cropping a little). */
    var enlargeIdle: Boolean
        get() = sp.getBoolean("enlargeIdle", true)
        set(v) = sp.edit().putBoolean("enlargeIdle", v).apply()

    /** ▦ How many tiles the clip wall starts with (＋ adds more, up to the most). */
    var wallTiles: Int
        get() = sp.getInt("wallTiles", 4)
        set(v) = sp.edit().putInt("wallTiles", v).apply()

    /** ▦ How many tiles one playlist's wall had when last left (0: none yet, the usual [wallTiles]). */
    fun wallTilesFor(playlist: String): Int = sp.getInt("wallTiles:$playlist", 0)
    fun setWallTilesFor(playlist: String, n: Int) = sp.edit().putInt("wallTiles:$playlist", n).apply()

    /** 👉 On the clip wall, a sideways swipe on a tile skips to its next clip (instead of moving in the clip). */
    var wallSwipeSkip: Boolean
        get() = sp.getBoolean("wallSwipeSkip", true)
        set(v) = sp.edit().putBoolean("wallSwipeSkip", v).apply()

    /** Four videos on an upright screen: 2×2 grid instead of four rows. */
    /** 📱📱 Two upright videos share one place in the grid, side by side, when that shows more picture. */
    var pairUpright: Boolean
        get() = sp.getBoolean("pairUpright", true)
        set(v) = sp.edit().putBoolean("pairUpright", v).apply()
    var gridUpright: Boolean
        get() = sp.getBoolean("gridUpright", false)
        set(v) = sp.edit().putBoolean("gridUpright", v).apply()

    var resume: Boolean
        get() = sp.getBoolean("resume", true)
        set(v) = sp.edit().putBoolean("resume", v).apply()

    var startMuted: Boolean
        get() = sp.getBoolean("startMuted", true)
        set(v) = sp.edit().putBoolean("startMuted", v).apply()

    /** Where the divider sits with two videos, as a share of the screen (0.15..0.85). */
    var split: Float
        get() = sp.getFloat("split", 0.5f)
        set(v) = sp.edit().putFloat("split", v).apply()

    var sort: String
        get() = sp.getString("sort", "newest") ?: "newest"
        set(v) = sp.edit().putString("sort", v).apply()

    /** 📁 Folders with a sort order of their own (FolderSort). */
    var folderSorts: String
        get() = sp.getString("folderSorts", "") ?: ""
        set(v) = sp.edit().putString("folderSorts", v).apply()

    var columns: Int
        get() = sp.getInt("columns", 2)
        set(v) = sp.edit().putInt("columns", v).apply()

    /** 📉 When the phone can't keep up with several videos: "ask", "pause" (the ones not watched) or "off". */
    var smartMulti: String
        get() = sp.getString("smartMulti", "ask") ?: "ask"
        set(v) = sp.edit().putString("smartMulti", v).apply()

    /** 🗂 The library in sections: "none", "date" or "folder". */
    var libraryGroup: String
        get() = sp.getString("libraryGroup", "none") ?: "none"
        set(v) = sp.edit().putString("libraryGroup", v).apply()

    /** ☰ The library as a compact list instead of a grid of pictures. */
    var libraryList: Boolean
        get() = sp.getBoolean("libraryList", false)
        set(v) = sp.edit().putBoolean("libraryList", v).apply()

    /** 🔎 The library's filters: length|shape|quality|watched, each empty for any. */
    var libraryFilters: app.videobrowser.player.ui.LibraryMath.Filters
        get() = (sp.getString("libraryFilters", "") ?: "").split('|').let { p ->
            app.videobrowser.player.ui.LibraryMath.Filters(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, p.getOrElse(2) { "" }, p.getOrElse(3) { "" })
        }
        set(v) = sp.edit().putString("libraryFilters", listOf(v.length, v.shape, v.quality, v.watched).joinToString("|")).apply()

    /** ✂ Trimming a video for good was explained and agreed to once (not asked again where the original can be brought back). */
    var trimExplained: Boolean
        get() = sp.getBoolean("trimExplained", false)
        set(v) = sp.edit().putBoolean("trimExplained", v).apply()

    /** ⏱ Each video opens at the speed it was last played at. */
    var rememberSpeed: Boolean
        get() = sp.getBoolean("rememberSpeed", true)
        set(v) = sp.edit().putBoolean("rememberSpeed", v).apply()

    /** 🚨 When a wrong PIN was typed at the private area's lock (the last twenty, newest last). */
    var wrongPinTimes: List<Long>
        get() = (sp.getString("wrongPinTimes", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }
        set(v) = sp.edit().putString("wrongPinTimes", v.takeLast(20).joinToString(",")).apply()

    /** 🚨 Which wrong PINs came from a PC or a TV: "<time>\t<PC or TV name>" lines, the last twenty. */
    var wrongPinFrom: List<String>
        get() = (sp.getString("wrongPinFrom", "") ?: "").split('\n').filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("wrongPinFrom", v.takeLast(20).joinToString("\n")).apply()

    /** 🖥 The phone's screen turning off also locks the private area on PCs and TVs (off: only the lock button does). */
    var deskLockOnScreenOff: Boolean
        get() = sp.getBoolean("deskLockOnScreenOff", false)
        set(v) = sp.edit().putBoolean("deskLockOnScreenOff", v).apply()

    /** 🚨 Wrong PINs up to this moment have been shown to the owner. */
    var wrongPinSeen: Long
        get() = sp.getLong("wrongPinSeen", 0)
        set(v) = sp.edit().putLong("wrongPinSeen", v).apply()

    /** 🧮 Bytes freed so far by trims and cuts that replaced their originals. */
    var savedBytes: Long
        get() = sp.getLong("savedBytes", 0)
        set(v) = sp.edit().putLong("savedBytes", v).apply()

    /** 🖐 One-hand mode: the library's search and tools, and the player's Back and ♥, sit at the bottom in thumb's reach. */
    var oneHand: Boolean
        get() = sp.getBoolean("oneHand", false)
        set(v) = sp.edit().putBoolean("oneHand", v).apply()

    /** ⚡ The categories offered first for clips, in order: one tap each (edited in the tag dialog's ✎ Quick list). */
    var quickTags: List<String>
        get() = sp.getString("quickTags", null)?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: DEFAULT_QUICK_TAGS
        set(v) = sp.edit().putString("quickTags", v.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")).apply()

    /** ★ Star ratings for clips (off: clip rows offer ⬇ save and 🎬 edit tools instead). */
    var clipStars: Boolean
        get() = sp.getBoolean("clipStars", false)
        set(v) = sp.edit().putBoolean("clipStars", v).apply()

    /** The stars a clip needs to show, while ★ ratings are on. */
    val clipMinStarsNow: Int get() = if (clipStars) clipMinStars else 0

    /** ✂ The nudge buttons' steps (ms), for whole videos ([fine] false) or inside a clip. */
    fun nudgeSteps(fine: Boolean): List<Long> = app.videobrowser.player.player.NudgeMath.decode(
        sp.getString(if (fine) "nudgeFine" else "nudgeCoarse", null),
        if (fine) app.videobrowser.player.player.NudgeMath.FINE else app.videobrowser.player.player.NudgeMath.COARSE,
    )

    fun setNudgeSteps(fine: Boolean, steps: List<Long>?) {
        val key = if (fine) "nudgeFine" else "nudgeCoarse"
        sp.edit().apply { if (steps == null) remove(key) else putString(key, app.videobrowser.player.player.NudgeMath.encode(steps)) }.apply()
    }

    var clipMinStars: Int
        get() = sp.getInt("clipMinStars", 0)
        set(v) = sp.edit().putInt("clipMinStars", v).apply()

    /** Private area PIN: salted hash only (never the PIN itself). */
    /** 📴 Quick lock: "flip" (face down), "shake", "both" or "off". */
    var quickLock: String
        get() = sp.getString("quickLock", QuickLock.FLIP) ?: QuickLock.FLIP
        set(v) = sp.edit().putString("quickLock", v).apply()

    /** 🎭 The decoy PIN: salted hash only, like the real one. */
    var decoySalt: String
        get() = sp.getString("decoySalt", "") ?: ""
        set(v) = sp.edit().putString("decoySalt", v).apply()
    var decoyHash: String
        get() = sp.getString("decoyHash", "") ?: ""
        set(v) = sp.edit().putString("decoyHash", v).apply()

    var pinSalt: String
        get() = sp.getString("pinSalt", "") ?: ""
        set(v) = sp.edit().putString("pinSalt", v).apply()

    var pinHash: String
        get() = sp.getString("pinHash", "") ?: ""
        set(v) = sp.edit().putString("pinHash", v).apply()

    /** Show the 🔒 Private button next to Favorites (off: only the PIN in search opens it). */
    var showPrivateButton: Boolean
        get() = sp.getBoolean("showPrivateButton", true)
        set(v) = sp.edit().putBoolean("showPrivateButton", v).apply()

    /**
     * Private area: open with your face (or a fingerprint) first, the PIN only if that fails. On
     * unless turned off in ⚙ Settings.
     */
    var fingerprint: Boolean
        get() = sp.getBoolean("fingerprint", true)
        set(v) = sp.edit().putBoolean("fingerprint", v).apply()

    /** Private area: look through the whole phone for hidden videos (needs All files access). */
    var privateScanAll: Boolean
        get() = sp.getBoolean("privateScanAll", false)
        set(v) = sp.edit().putBoolean("privateScanAll", v).apply()

    /** Private area: folders picked by the user (document-tree addresses). */
    /** 🎓 Tutorial mode: a 🎓 How do I…? button on the library, for the step-by-step guides. */
    var tutorialMode: Boolean
        get() = sp.getBoolean("tutorialMode", false)
        set(v) = sp.edit().putBoolean("tutorialMode", v).apply()

    /** 📱 Side by side: on a wide screen the player opens beside the library instead of over it. */
    var sideBySide: Boolean
        get() = sp.getBoolean("sideBySide", true)
        set(v) = sp.edit().putBoolean("sideBySide", v).apply()

    /** 🌙 Night sound: quiet talking louder, loud bangs softer (every video, until turned off). */
    var nightSound: Boolean
        get() = sp.getBoolean("nightSound", false)
        set(v) = sp.edit().putBoolean("nightSound", v).apply()

    /** 📳 A light buzz for jumps, A and B, marks, picking videos. */
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    /** 🙈 Folders left out of the library (their names, as the phone gives them). The videos stay on the phone. */
    var hiddenFolders: Set<String>
        get() = sp.getStringSet("hiddenFolders", emptySet())?.toSet() ?: emptySet()
        set(v) { sp.edit().putStringSet("hiddenFolders", v).apply(); hiddenFoldersChanged.forEach { runCatching { it() } } }

    /** Told when [hiddenFolders] changes (VB Desk leaves those folders out at once). */
    val hiddenFoldersChanged = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    var privateFolders: Set<String>
        get() = sp.getStringSet("privateFolders", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("privateFolders", v).apply()

    /** Clip wall: each tile repeats its clip until ⏭ (off: moves on after each clip). */
    var wallRepeat: Boolean
        get() = sp.getBoolean("wallRepeat", true)
        set(v) = sp.edit().putBoolean("wallRepeat", v).apply()

    /** ⏱ Clip wall: when a tile moves on to another clip by itself ([wallRepeat] on: never). */
    var wallAdvance: app.videobrowser.player.player.WallAdvance
        get() = if (wallRepeat) app.videobrowser.player.player.WallAdvance.NEVER
            else app.videobrowser.player.player.WallAdvance.of(sp.getString("wallAdvance", null) ?: "p1")
        set(v) = sp.edit().putBoolean("wallRepeat", v.never).apply { if (!v.never) putString("wallAdvance", v.code) }.apply()

    /** ⏭ While a video plays, jump over the breaks the scene catalog found between the action. */
    var skipBreaks: Boolean
        get() = sp.getBoolean("skipBreaks", false)
        set(v) = sp.edit().putBoolean("skipBreaks", v).apply()

    /** 🧠 While a video plays, also jump over the scenes VB Player learned you usually skip (or you chose to). */
    var skipLearned: Boolean
        get() = sp.getBoolean("skipLearned", false)
        set(v) = sp.edit().putBoolean("skipLearned", v).apply()

    /** 🧠 Time watched and skipped by kind of scene (TasteMath.encode). Data, not a setting: Reset settings keeps it. */
    var taste: String
        get() = sp.getString("taste", "") ?: ""
        set(v) = sp.edit().putString("taste", v).apply()

    /** 🧠 Scenes the owner chose to always or never skip (TasteMath.encodeChoices). */
    var tasteChoices: String
        get() = sp.getString("tasteChoices", "") ?: ""
        set(v) = sp.edit().putString("tasteChoices", v).apply()

    /** 🔎 👍 and 👎 given in Found (FoundMath.encode). Data, not a setting: Reset settings keeps it. */
    var foundVerdicts: String
        get() = sp.getString("foundVerdicts", "") ?: ""
        set(v) = sp.edit().putString("foundVerdicts", v).apply()

    /** 🔎 What Found lists (FoundMath.Show), and in which order (FoundMath.Order). */
    var foundShow: String
        get() = sp.getString("foundShow", "") ?: ""
        set(v) = sp.edit().putString("foundShow", v).apply()

    var foundOrder: String
        get() = sp.getString("foundOrder", "") ?: ""
        set(v) = sp.edit().putString("foundOrder", v).apply()

    /** 🆕 A NEW badge on videos added in the last week and not started yet. */
    var newBadge: Boolean
        get() = sp.getBoolean("newBadge", true)
        set(v) = sp.edit().putBoolean("newBadge", v).apply()

    /** 🔎 Look through new videos on their own while the phone charges (with the detector already fetched). */
    var autoScan: Boolean
        get() = sp.getBoolean("autoScan", false)
        set(v) = sp.edit().putBoolean("autoScan", v).apply()

    /** 🔍 Recent library searches (SearchHistory.encode). Data, not a setting: cleared with watch history. */
    var searchHistory: String
        get() = sp.getString("searchHistory", "") ?: ""
        set(v) = sp.edit().putString("searchHistory", v).apply()

    /* ---------- gestures ---------- */

    val libraryActions = listOf("favorite" to "Favorite", "queue" to "Add to queue", "next" to "Play next", "menu" to "Quick actions", "off" to "Off")

    fun swipeAction(right: Boolean): String = if (right) sp.getString("librarySwipeRight", "favorite") ?: "favorite"
        else sp.getString("librarySwipeLeft", "queue") ?: "queue"

    fun setSwipeAction(right: Boolean, action: String) {
        require(libraryActions.any { it.first == action })
        sp.edit().putString(if (right) "librarySwipeRight" else "librarySwipeLeft", action).apply()
    }

    var panicTouch: Boolean
        get() = sp.getBoolean("panicTouch", true)
        set(v) = sp.edit().putBoolean("panicTouch", v).apply()

    var compactClips: Boolean
        get() = sp.getBoolean("compactClips", false)
        set(v) = sp.edit().putBoolean("compactClips", v).apply()

    val jumpChoices = intArrayOf(0, 3, 5, 10, 15, 20, 30, 60, 90)

    /** Seconds a double-tap on the left jumps back (and the jump-back buttons); 0 = off. */
    var skipBackSecs: Int
        get() = sp.getInt("skipBackSecs", sp.getInt("skipSecs", 10))
        set(v) = sp.edit().putInt("skipBackSecs", v).apply()

    /** Seconds a double-tap on the right jumps ahead (and the jump-ahead buttons); 0 = off. */
    var skipFwdSecs: Int
        get() = sp.getInt("skipFwdSecs", sp.getInt("skipSecs", 10))
        set(v) = sp.edit().putInt("skipFwdSecs", v).apply()

    /** Double-tap the middle of a video: "zoom" (in, or back out), "play" (play/pause) or "none". */
    var middleDoubleTap: String
        get() = sp.getString("middleDoubleTap", "zoom") ?: "zoom"
        set(v) = sp.edit().putString("middleDoubleTap", v).apply()

    val holdChoices = floatArrayOf(0f, 1.5f, 2f, 3f, 4f)

    /** Touch and hold a video to play it this fast until you let go; 0 = off. */
    var holdSpeed: Float
        get() = sp.getFloat("holdSpeed", 2f)
        set(v) = sp.edit().putFloat("holdSpeed", v).apply()

    /** Swipe up/down on the left half of a video for brightness. */
    var swipeBrightness: Boolean
        get() = sp.getBoolean("swipeBrightness", true)
        set(v) = sp.edit().putBoolean("swipeBrightness", v).apply()

    /** Swipe up/down on the right half of a video for volume. */
    var swipeVolume: Boolean
        get() = sp.getBoolean("swipeVolume", true)
        set(v) = sp.edit().putBoolean("swipeVolume", v).apply()

    /** Swiping the volume up past the phone's top volume boosts it (up to 200 %). */
    var swipeBoost: Boolean
        get() = sp.getBoolean("swipeBoost", false)
        set(v) = sp.edit().putBoolean("swipeBoost", v).apply()

    /** Swipe left/right across a video to move back or ahead. */
    var swipeSeek: Boolean
        get() = sp.getBoolean("swipeSeek", true)
        set(v) = sp.edit().putBoolean("swipeSeek", v).apply()

    val zoomChoices = floatArrayOf(4f, 8f, 16f)

    /** How far pinching can zoom in. */
    var maxZoom: Float
        get() = sp.getFloat("maxZoom", 8f)
        set(v) = sp.edit().putFloat("maxZoom", v).apply()

    /* ---------- playback ---------- */

    val speedChoices = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)

    /** Speed every video starts at. */
    var defaultSpeed: Float
        get() = sp.getFloat("defaultSpeed", 1f)
        set(v) = sp.edit().putFloat("defaultSpeed", v).apply()

    /** When a video ends: "stop" or "repeat" (play it again). */
    var atEnd: String
        get() = sp.getString("atEnd", "repeat") ?: "repeat"
        set(v) = sp.edit().putString("atEnd", v).apply()

    /** Jumps land on the exact frame (on) or the nearest key frame, which is quicker (off). */
    var exactJumps: Boolean
        get() = sp.getBoolean("exactJumps", true)
        set(v) = sp.edit().putBoolean("exactJumps", v).apply()

    /** 🎧 Leaving the player, the video with sound plays on (sound only), with media controls (not in the private area). */
    var backgroundSound: Boolean
        get() = sp.getBoolean("backgroundSound", false)
        set(v) = sp.edit().putBoolean("backgroundSound", v).apply()

    /** Leaving the app while a video plays keeps it playing in a small window (not in the private area). */
    var pipOnLeave: Boolean
        get() = sp.getBoolean("pipOnLeave", false)
        set(v) = sp.edit().putBoolean("pipOnLeave", v).apply()

    /** Video decoding: "auto" (hardware first, software if needed), "hardware" or "software". */
    var decoder: String
        get() = sp.getString("decoder", "auto") ?: "auto"
        set(v) = sp.edit().putString("decoder", v).apply()

    /* ---------- 💬 subtitles and sound ---------- */

    val subsSizes = floatArrayOf(0.75f, 1f, 1.35f, 1.7f)

    /** Subtitle size, against Android's usual size. */
    var subsSize: Float
        get() = sp.getFloat("subsSize", 1f)
        set(v) = sp.edit().putFloat("subsSize", v).apply()

    /** Subtitle look: "outline" (white, outlined), "box" (white on a dark box), "yellow", or "system" (Android's caption settings). */
    var subsStyle: String
        get() = sp.getString("subsStyle", "outline") ?: "outline"
        set(v) = sp.edit().putString("subsStyle", v).apply()

    /** Turn on a video's subtitles in the phone's language when it has them. */
    var subsMyLanguage: Boolean
        get() = sp.getBoolean("subsMyLanguage", false)
        set(v) = sp.edit().putBoolean("subsMyLanguage", v).apply()

    /** A video with several sound tracks plays the one in the phone's language. */
    var soundMyLanguage: Boolean
        get() = sp.getBoolean("soundMyLanguage", true)
        set(v) = sp.edit().putBoolean("soundMyLanguage", v).apply()

    /* ---------- display ---------- */

    /** The time shows what's left (−3:20) instead of the length. */
    var showRemaining: Boolean
        get() = sp.getBoolean("showRemaining", false)
        set(v) = sp.edit().putBoolean("showRemaining", v).apply()

    /** The player's screen: "auto" (turns with the phone), "video" (follows one video's shape), "landscape" or "portrait". */
    var orientation: String
        get() = sp.getString("orientation", "auto") ?: "auto"
        set(v) = sp.edit().putString("orientation", v).apply()

    /** 🧒 The kids' lock also pins the screen (Android's screen pinning: no Home or Recents until unpinned). */
    var kidsPin: Boolean
        get() = sp.getBoolean("kidsPin", false)
        set(v) = sp.edit().putBoolean("kidsPin", v).apply()

    /* ---------- clips ---------- */

    val quickChoices = intArrayOf(3, 5, 10, 15, 30, 60)

    /** ⚡ Quick: A now, B this many seconds later. */
    var quickClipSecs: Int
        get() = sp.getInt("quickClipSecs", 5)
        set(v) = sp.edit().putInt("quickClipSecs", v).apply()

    /* ---------- privacy ---------- */

    /** Don't keep watch history: no resume points, views, play time or recently watched. */
    var incognito: Boolean
        get() = sp.getBoolean("incognito", false)
        set(v) = sp.edit().putBoolean("incognito", v).apply()

    /** Block screenshots and the recent-apps preview on every screen (always on in the private area). */
    /** 📷 Screenshots (and screen recording) allowed in the private area too. Off unless turned on. */
    var privateScreenshots: Boolean
        get() = sp.getBoolean("privateScreenshots", false)
        set(v) = sp.edit().putBoolean("privateScreenshots", v).apply()

    var secureEverywhere: Boolean
        get() = sp.getBoolean("secureEverywhere", false)
        set(v) = sp.edit().putBoolean("secureEverywhere", v).apply()

    /** ⚙ Everything the Settings screen sets about gestures, playback, subtitles, the screen and clips. */
    private val settingKeys = listOf(
        "librarySwipeRight", "librarySwipeLeft", "compactClips", "skipSecs", "skipBackSecs", "skipFwdSecs", "middleDoubleTap", "holdSpeed", "swipeBrightness", "swipeVolume",
        "swipeBoost", "swipeSeek", "maxZoom", "resume", "startMuted", "defaultSpeed", "atEnd", "exactJumps", "pipOnLeave",
        "backgroundSound", "decoder", "subsSize", "subsStyle", "subsMyLanguage", "soundMyLanguage", "hideMs", "orientation",
        "showRemaining", "kidsPin", "enlargeIdle", "fill", "gridUpright", "pairUpright", "wallTiles", "wallSwipeSkip", "quickClipSecs", "wallRepeat", "wallAdvance",
        "nightSound", "sideBySide", "oneHand", "rememberSpeed", "askMainPart", "clipStars", "nudgeFine", "nudgeCoarse", "skipBreaks",
        "skipLearned", "tasteChoices", "newBadge", "autoScan", "suggestClips", "reelOn", "reelSong", "reelSongName", "reelLength", "deskLockOnScreenOff",
    )

    /**
     * ⚙ Reset to defaults: those settings as VB Player came. Privacy stays as it is (the PIN, the
     * private area, watch history and screenshot blocking), and so does everything saved.
     */
    fun resetSettings() {
        sp.edit().apply {
            settingKeys.forEach { remove(it) }
            sp.all.keys.filter { it.startsWith("wallTiles:") }.forEach { remove(it) }
        }.apply()
    }

    /** 💡 A tip on each screen, the first time it's used. */
    var tips: Boolean
        get() = sp.getBoolean("tips", false)
        set(v) = sp.edit().putBoolean("tips", v).apply()

    /** The tips already shown (their names). */
    var tipsSeen: Set<String>
        get() = sp.getStringSet("tipsSeen", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("tipsSeen", HashSet(v)).apply()

    /** 🔐 Signing keys the person chose to trust for the apps private videos open in ("package:sha256"). */
    var trustedKeys: Set<String>
        get() = sp.getStringSet("trustedKeys", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("trustedKeys", HashSet(v)).apply()

    /** The version whose ✨ What's new was shown (0: none yet). */
    /** 🔒 How long the private area stays open after leaving VB Player: 0 (at once), or milliseconds. */
    var lockAfterMs: Long
        get() = sp.getLong("lockAfterMs", 0L)
        set(v) = sp.edit().putLong("lockAfterMs", v).apply()

    /** ⬇ The picture size and quality last chosen for saving a video ([app.videobrowser.player.player.ExportPlan.Options]). */
    var exportSize: Int
        get() = sp.getInt("exportSize", 1080)
        set(v) = sp.edit().putInt("exportSize", v).apply()

    /** 🧩 How much of the timeline screen's lower part the clips to add take (0.2..0.9), dragged on its divider. */
    var timelineShelf: Float
        get() = sp.getFloat("timelineShelf", 0.6f).coerceIn(TIMELINE_SHELF_MIN, TIMELINE_SHELF_MAX)
        set(v) = sp.edit().putFloat("timelineShelf", v.coerceIn(TIMELINE_SHELF_MIN, TIMELINE_SHELF_MAX)).apply()
    val DEFAULT_QUICK_TAGS = listOf(
        "bj", "anal", "missionary", "doggy", "cowgirl", "reverse cowgirl", "spooning", "standing", "69",
        "handjob", "eating out", "titjob", "facial", "creampie", "solo", "kissing", "foreplay", "threesome",
    )
    const val TIMELINE_SHELF_MIN = 0.2f
    const val TIMELINE_SHELF_MAX = 0.9f

    /** 🧩 The timeline last built (an edit's id), in the main library and in private mode. */
    var timelineEdit: String
        get() = sp.getString("timelineEdit", "") ?: ""
        set(v) = sp.edit().putString("timelineEdit", v).apply()
    var privateTimelineEdit: String
        get() = sp.getString("privateTimelineEdit", "") ?: ""
        set(v) = sp.edit().putString("privateTimelineEdit", v).apply()

    var seenVersion: Long
        get() = sp.getLong("seenVersion", 0)
        set(v) = sp.edit().putLong("seenVersion", v).apply()

    var helpSeen: Boolean
        get() = sp.getBoolean("helpSeen", false)
        set(v) = sp.edit().putBoolean("helpSeen", v).apply()
}
