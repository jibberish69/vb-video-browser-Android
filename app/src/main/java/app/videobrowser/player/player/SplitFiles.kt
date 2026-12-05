package app.videobrowser.player.player

import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.VideoRef

internal object SplitFiles {
    fun parts(video: VideoRef, duration: Long, cuts: List<Long>): List<EditPart> {
        if (duration <= 0) return emptyList()
        val points = listOf(0L) + cuts.filter { it in 1 until duration }.distinct().sorted() + duration
        if (points.size < 3 || points.zipWithNext().any { (a, b) -> b - a < EditPlan.MIN_PART_MS }) return emptyList()
        return points.zipWithNext { a, b -> EditPart(video, a, b) }
    }
}
