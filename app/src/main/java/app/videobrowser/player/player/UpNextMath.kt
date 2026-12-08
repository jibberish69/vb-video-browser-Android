package app.videobrowser.player.player

import app.videobrowser.player.data.VideoRef

/**
 * ⏭ Up next: when a video opened from a list ends, the one after it in that list plays after a
 * short countdown (⚙ Playback → When a video or clip ends → Play the next video). Plain, to test.
 */
object UpNextMath {
    /** Seconds shown before the next video starts. */
    const val COUNTDOWN_S = 5

    /** At most this many videos are carried along from the list (enough for an evening). */
    const val MAX = 50

    /** The videos after [ref] in [list], in its order, each once and never [ref] itself. */
    fun after(list: List<VideoRef>, ref: VideoRef, max: Int = MAX): List<VideoRef> {
        val i = list.indexOfFirst { it.key == ref.key }
        if (i < 0) return emptyList()
        return list.drop(i + 1).filter { it.key != ref.key }.distinctBy { it.key }.take(max)
    }

    /** What is left once [played] (and anything before it) has played. */
    fun rest(list: List<VideoRef>, played: VideoRef): List<VideoRef> {
        val i = list.indexOfFirst { it.key == played.key }
        return if (i < 0) list else list.drop(i + 1)
    }

    /** The countdown's words. */
    fun label(secondsLeft: Int, name: String): String =
        "⏭ Up next in $secondsLeft\n${name.substringBeforeLast('.')}"
}
