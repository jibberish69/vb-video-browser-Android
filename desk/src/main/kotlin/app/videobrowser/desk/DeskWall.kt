package app.videobrowser.desk

import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.player.WallMath
import app.videobrowser.player.player.WallQueue

/**
 * ▦ The wall's order on the PC, with the phone's own rules ([WallQueue], [WallMath]): the
 * library's public clips that are on, shuffled (or in order: by video name, then start), every
 * clip once before any repeats, and not a video already on another tile when that can be
 * avoided. 1 to 12 tiles, never more than there are clips.
 */
class DeskWall(library: DeskLibrary, val shuffle: Boolean = true, random: java.util.Random = java.util.Random()) {
    val clips: List<ClipRef> = library.clips().filter { it.clip.end - it.clip.start >= ClipPlan.MIN_CLIP_MS }
        .let { l -> if (shuffle) l else l.sortedWith(compareBy({ it.video.name.lowercase() }, { it.clip.start })) }
    private val queue = WallQueue(clips, { it.video.key }, shuffle, random)

    val isEmpty: Boolean get() = clips.isEmpty()

    /** How many tiles for [asked] (0: the usual [USUAL]). */
    fun tiles(asked: Int): Int = if (isEmpty) 0 else WallMath.startTiles(asked, USUAL, clips.size, TileMath.MAX_TILES)

    /** The first clip for each of [n] tiles, from different videos where possible. */
    fun firstPicks(n: Int): List<ClipRef> = if (isEmpty) emptyList() else queue.firstPicks(n)

    /** The next clip for a tile, given the videos ([ClipRef.video]'s key) on the other tiles. */
    fun next(onScreen: Collection<String>): ClipRef? = queue.next(onScreen)

    companion object {
        const val USUAL = 4

        /**
         * What the wall is built from: the clips alone. The library's rev also changes with every
         * position or view saved on the phone, and that must not start the wall again.
         */
        fun key(library: DeskLibrary): List<ClipRef> = library.clips()

        /** How many times a clip plays before its tile moves on (its "Plays N×"). */
        fun plays(c: ClipRef): Int = c.clip.repeat.coerceIn(1, 20)
    }
}

/**
 * ▦ What each of [n] tiles shows. A tile keeps its slot (and its one libVLC player) for as long as
 * the wall and the tile count stay the same; [next] only changes what that slot plays.
 */
class WallSlots(private val wall: DeskWall, n: Int) {
    private val showing: MutableList<ClipRef?> = wall.firstPicks(n).toMutableList<ClipRef?>().also { l -> while (l.size < n) l += null }

    val size: Int get() = showing.size
    operator fun get(i: Int): ClipRef? = showing.getOrNull(i)

    /** The next clip for slot [i], avoiding the videos on the other slots; null leaves the slot as it is. */
    fun next(i: Int): ClipRef? {
        val others = showing.filterIndexed { j, c -> j != i && c != null }.map { it!!.video.key }
        return wall.next(others)?.also { showing[i] = it }
    }
}
