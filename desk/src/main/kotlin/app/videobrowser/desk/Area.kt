package app.videobrowser.desk

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.str
import app.videobrowser.desk.screens.Jobs
import app.videobrowser.player.player.TileMath
import java.nio.file.Files
import java.nio.file.Path

/** ⚙ What the owner chose for the screens. Nothing about any video, so it is kept in a plain file. */
class DeskPrefs(private val dir: Path?) {
    /** 🔁 What happens when a video ends. */
    enum class After(val label: String) { REPEAT("🔁 Play it again"), CLIPS("✂ Play its clips, over and over"), NEXT("⏭ Play the next one"), STOP("⏹ Stop") }

    data class Values(
        val sort: Sort = Sort.NEWEST, val group: Group = Group.NONE, val clipSort: ClipSort = ClipSort.NEWEST,
        /** How wide a picture in the lists is, in dp. */
        val card: Int = 220,
        /** Videos start without sound, as on the phone; the speaker button turns it on. */
        val muted: Boolean = true, val volume: Int = 100,
        val after: After = After.REPEAT,
        val wallTiles: Int = DeskWall.USUAL, val wallShuffle: Boolean = true,
    )

    var values by mutableStateOf(load()); private set

    fun update(f: (Values) -> Values) {
        val v = f(values)
        if (v == values) return
        values = v
        val d = dir ?: return
        runCatching {
            DeskFiles.writePrivate(d.resolve(FILE), J.obj(
                "v" to 1, "sort" to v.sort.name, "group" to v.group.name, "clipSort" to v.clipSort.name, "card" to v.card, "muted" to v.muted,
                "volume" to v.volume, "after" to v.after.name, "wallTiles" to v.wallTiles, "wallShuffle" to v.wallShuffle,
            ).toString().toByteArray())
        }
    }

    private fun load(): Values {
        val o = runCatching { dir?.resolve(FILE)?.takeIf { Files.isRegularFile(it) }?.let { J.parse(Files.readString(it)) } }.getOrNull() ?: return Values()
        val d = Values()
        fun <E : Enum<E>> one(all: List<E>, key: String, usual: E) = all.firstOrNull { it.name == o.str(key) } ?: usual
        return Values(
            one(Sort.entries, "sort", d.sort), one(Group.entries, "group", d.group), one(ClipSort.entries, "clipSort", d.clipSort),
            o.int("card", d.card).coerceIn(CARDS), o.bool("muted", d.muted), o.int("volume", d.volume).coerceIn(0, 200),
            one(After.entries, "after", d.after), o.int("wallTiles", d.wallTiles).coerceIn(1, TileMath.MAX_TILES), o.bool("wallShuffle", d.wallShuffle),
        )
    }

    companion object {
        const val FILE = "screens.json"
        val CARDS = 140..420
    }
}

/**
 * 🎭 What an area has on besides its lists: the videos ⏮ ⏭ go through, several side by side, what
 * the wall plays, and where a video was left on this PC. In memory only; the private area's is
 * cleared with everything else on a lock.
 */
class Stage {
    /** The list the video playing was opened from, for ⏮ ⏭. */
    var queue by mutableStateOf<List<String>>(emptyList())
    /** ▶ The queue plays by itself, one video after another, whatever the setting for a video's end is. */
    var inTurn by mutableStateOf(false)
    /** The clip to select and loop once the player is open ("" none). */
    var clip = ""
    /** The videos playing side by side (none: that screen is closed). */
    var side = mutableStateListOf<String>()
    var wall by mutableStateOf(WallPick())
    /** Clips taken off the wall here, until VB Desk closes (or the area locks). */
    val offWall = mutableStateMapOf<String, Boolean>()
    private var left = HashMap<String, Long>()
    /** Where the owner is in each list: still so when they come back from a video. */
    internal var videos by mutableStateOf(ListPlace())
    internal var clips by mutableStateOf(ListPlace())

    /** Where to carry on in [v]: where it was left here, or on the phone; from the start when that was at the end. */
    fun startOf(v: DeskVideo): Long {
        val at = left[v.mid] ?: v.pos
        return if (v.ref.durationMs > 0 && at >= v.ref.durationMs * 95 / 100) 0 else at
    }

    /**
     * Notes where a player opened now leaves a video. A lock closes the private players after
     * [clear]: what they note then goes with the old list, never into the new one.
     */
    fun leaving(): (mid: String, atMs: Long) -> Unit { val l = left; return { mid, at -> l[mid] = at } }

    /** The video [way] places on from [mid] in [queue] that [lib] still has; null when there is none. */
    fun beside(lib: DeskLibrary, mid: String, way: Int): DeskVideo? {
        val q = queue.filter { it in lib.byMid }
        val i = q.indexOf(mid)
        if (i < 0 || q.size < 2) return null
        return lib.byMid[q[Math.floorMod(i + way, q.size)]]
    }

    fun clear() {
        queue = emptyList()
        inTurn = false
        clip = ""
        side.clear()
        wall = WallPick()
        offWall.clear()
        left.clear()
        left = HashMap()
        videos.keys.clear()
        clips.keys.clear()
        videos = ListPlace()
        clips = ListPlace()
    }
}

/** What the lists, the players and the wall need of an area: the public one, or the open private one. */
internal class Area(
    val players: Players,
    val editor: LibraryEditor,
    val stage: Stage,
    val prefs: DeskPrefs,
    val upstream: LoopbackProxy.Upstream?,
    val links: () -> LoopbackProxy?,
    /** Given to libVLC with every video. */
    val options: Array<String>,
    val loading: Boolean,
    /** Changes when the pictures have to be fetched again. */
    val pictures: Any?,
    /** A video's picture at a time (-1: its own), or null. */
    val picture: suspend (mid: String, atMs: Long) -> ImageBitmap?,
    /** The private area: nothing is typed into a text field there, and no picture is saved from it. */
    val secret: Boolean,
    val empty: String,
    val jobs: Jobs? = null,
    val pc: () -> PrivateClient? = { null },
    /** Opens (or with null closes) the big player. */
    val open: (DeskVideo?) -> Unit,
    /** Shows the wall. */
    val toWall: () -> Unit,
) {
    val library: DeskLibrary get() = editor.library

    /** ▶ Opens [v]; ⏮ ⏭ go through [list]. */
    fun play(v: DeskVideo, list: List<DeskVideo> = emptyList(), clip: String = "", inTurn: Boolean = false) {
        stage.queue = list.map { it.mid }
        stage.inTurn = inTurn
        stage.clip = clip
        open(v)
    }

    /** ▦ The wall with only these clips. */
    fun wall(pick: WallPick) { stage.wall = pick; stage.offWall.clear(); toWall() }
}

/** ⛶ Whether the window fills the screen; the screens then hide their bars. */
internal val LocalFullScreen = compositionLocalOf { mutableStateOf(false) }

/** What a list is narrowed to, how far it's scrolled, and what's picked in it. */
internal class ListPlace {
    /** What's typed in its find box ([keys] in the private area). */
    var typed by mutableStateOf("")
    val keys = app.videobrowser.desk.secure.FindKeys()
    var filters by mutableStateOf(Filters())
    /** "p<id>" for a playlist, "f<name>" for a folder, null for every video. */
    var list by mutableStateOf<String?>(null)
    var stars by mutableStateOf(0)
    var tag by mutableStateOf("")
    val picks = Picks()
    val grid = androidx.compose.foundation.lazy.grid.LazyGridState()
}

/** ☑ What is picked in a list. */
internal class Picks {
    private val on = mutableStateMapOf<String, Boolean>()
    /** In the order they were picked. */
    private val order = mutableStateListOf<String>()
    val ids: List<String> get() = order
    val any: Boolean get() = order.isNotEmpty()
    operator fun contains(id: String) = id in on
    fun flip(id: String) { if (on.remove(id) != null) order.remove(id) else { on[id] = true; order += id } }
    fun all(list: List<String>) { for (id in list) if (id !in on) flip(id) }
    fun clear() { on.clear(); order.clear() }
    /** Lets go of what the list doesn't have any more. */
    fun keep(there: (String) -> Boolean) { for (id in order.toList()) if (!there(id)) flip(id) }
}
