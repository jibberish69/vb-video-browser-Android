package app.videobrowser.player.player

/**
 * ▦ Whether videos sent to the player really played, for the list they were picked in: a play that
 * failed leaves them picked there. Only counts, and only in memory: no names, no addresses.
 * Main thread.
 */
object PlayOutcome {
    private var started = 0
    private var failed = 0

    /** A video is ready to play. */
    fun started() { started++ }

    /** A video couldn't be played, and its tile says why. */
    fun failed() { failed++ }

    fun mark() = Mark(started, failed)

    /** How things stood when some videos were sent to the player. */
    class Mark internal constructor(private val startedThen: Int, private val failedThen: Int) {
        /** Something has played since, and nothing failed to. */
        fun played() = started > startedThen && failed == failedThen
    }
}
