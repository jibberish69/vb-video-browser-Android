package app.videobrowser.player.jobs

/**
 * 🌙 Every night task, in the order each run takes them (docs/ROADMAP-5.md §1.6.1). One line per
 * task file; the lines are added by each wave's lane Z (§14.2).
 */
object NightTasks {
    val all: List<NightTask> = listOf(
        app.videobrowser.player.backup.BackupTask,
        // Never due by itself: what the owner taps (Back up now, restores).
        app.videobrowser.player.backup.BackupNow,
        app.videobrowser.player.suggest.SuggestTask,
        app.videobrowser.player.suggest.VaultSuggestTask,
        app.videobrowser.player.dedupe.CopiesTask,
        app.videobrowser.player.drone.FlightTask,
        app.videobrowser.player.reel.ReelTask,
    )

    /** The task with [id], or null. */
    fun find(id: String, tasks: List<NightTask> = all): NightTask? = tasks.firstOrNull { it.id == id }
}
