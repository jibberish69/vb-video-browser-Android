package app.videobrowser.player.jobs

import android.content.Context

/**
 * 🌙 What a night task needs before it may run (docs/ROADMAP-5.md §1.6.1).
 *
 * - [CHARGING]: on the charger.
 * - [IDLE]: the phone isn't being used (the quiet job asks Android for it).
 * - [UNMETERED]: a network that costs nothing.
 * - [HOME_WIFI]: the desk server's own rules hold (docs/DESK.md §4.2): the active network is
 *   Wi-Fi with a private IPv4 address and the phone is no hotspot. [UNMETERED] alone isn't enough.
 * - [STORE_PC]: a store PC is picked, still paired, and was seen in the last 30 days. A task that
 *   needs it runs with the store window open ([StoreWindow]).
 */
enum class Need { CHARGING, IDLE, UNMETERED, HOME_WIFI, STORE_PC }

/**
 * 🌙 One kind of work the phone does while the owner isn't using it (backups, suggestions, flight
 * data, copies, rules, reels, offload). Listed once in [NightTasks.all]; [NightRunner] runs it in
 * slices from `JobScheduler`, never WorkManager.
 *
 * Every task works in slices, keeps its own checkpoint, and is safe to stop at any byte: Android
 * gives a job about 10 minutes, less on some phones.
 */
interface NightTask {
    /** "backup", "suggest", "flight", "copies", "rules", "reel", "offload". Never shown, never names anything. */
    val id: String
    val needs: Set<Need>
    /** Is there work to do now? Cheap: called on every run of its job. */
    fun due(c: Context, now: Long): Boolean
    /** Does a slice of work. Stops soon after [stop] turns true. Returns whether more is left. */
    fun run(c: Context, stop: () -> Boolean): Boolean
}
