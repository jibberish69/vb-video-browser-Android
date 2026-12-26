package app.videobrowser.player.drone

import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.abs

/**
 * 🛩 Which videos are a drone's, by name or by the app that saved them (docs/ROADMAP-5.md §6.2),
 * and which of them are one flight. Plain, so it can be tested; the third sign, a `djmd` track
 * in the file, is [Mp4Boxes]'.
 */
object DjiDetect {
    /** DJI's own apps, as Android names who saved a video. */
    val PACKAGES = listOf("dji.go.v5", "dji.go.v4", "dji.pilot")

    enum class Kind { NUMBERED, TIMED, ALBUM }

    /** What a DJI name says: the number, and when filming began by the drone's own clock ([startMs], as if that were UTC; null: not said). */
    data class Name(val kind: Kind, val index: Int, val startMs: Long?)

    private val NUMBERED = Regex("dji_(\\d{4})\\.(?:mp4|mov)")
    private val TIMED = Regex("dji_(\\d{14})_(\\d{4})_[a-z](?:_[a-z0-9]{1,16})?\\.(?:mp4|mov)")
    private val ALBUM = Regex("dji_fly_(\\d{8})_(\\d{6})_(\\d{1,6})_\\d{10,16}_video[a-z0-9_]{0,64}\\.mp4")

    fun name(file: String): Name? {
        if (file.length > 160) return null
        val n = file.lowercase()
        NUMBERED.matchEntire(n)?.let { return Name(Kind.NUMBERED, it.groupValues[1].toInt(), null) }
        TIMED.matchEntire(n)?.let { m -> return Name(Kind.TIMED, m.groupValues[2].toInt(), time(m.groupValues[1]) ?: return null) }
        ALBUM.matchEntire(n)?.let { m -> return Name(Kind.ALBUM, m.groupValues[3].toInt(), time(m.groupValues[1] + m.groupValues[2]) ?: return null) }
        return null
    }

    fun isDrone(file: String, savedBy: String?): Boolean = name(file) != null || savedBy in PACKAGES

    private fun time(s: String): Long? = runCatching {
        fun at(a: Int, b: Int) = s.substring(a, b).toInt()
        LocalDateTime.of(at(0, 4), at(4, 6), at(6, 8), at(8, 10), at(10, 12), at(12, 14)).toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()

    /** A file's name without its ending, as an `.SRT` or `.LRF` next to it shares it. */
    fun base(file: String): String = file.substringBeforeLast('.').lowercase()

    /**
     * Whether DJI Fly's album save [album] and the drone's own file [original] are the same take:
     * the same number, begun at the same second. A `DJI_0042.MP4` doesn't say when: then the file's own
     * [recordedMs] is compared, by minutes and seconds only, as it may be in any time zone.
     */
    fun sameTake(album: Name, original: Name, recordedMs: Long? = null): Boolean {
        if (album.kind != Kind.ALBUM || original.kind == Kind.ALBUM || album.index != original.index) return false
        val a = album.startMs ?: return false
        original.startMs?.let { return it == a }
        val off = abs((recordedMs ?: return false) - a)
        val rest = off % ZONE_MS
        return off <= DAY_MS && minOf(rest, ZONE_MS - rest) <= 2_000
    }

    private const val ZONE_MS = 15 * 60_000L
    private const val DAY_MS = 15 * 60 * 60_000L

    /** One video, as much of it as tells which others it goes with. */
    data class Shot(val key: String, val file: String, val folder: String, val durationMs: Long, val modifiedMs: Long)

    /** Where a file is in its flight. */
    data class Place(val first: Boolean, val last: Boolean)

    /** How far apart the end of one file and the start of the next may be. */
    const val JOIN_MS = 5_000L

    /**
     * A long flight is saved as several files: for each of [shots] that is part of one, whether it is the first
     * and the last. Consecutive numbers in one folder whose times join up; a video not in the
     * answer is a flight by itself.
     */
    fun places(shots: List<Shot>): Map<String, Place> {
        val out = HashMap<String, Place>()
        shots.mapNotNull { s -> name(s.file)?.takeIf { it.kind != Kind.ALBUM && s.durationMs > 0 }?.let { it to s } }
            .groupBy { (n, s) -> s.folder to n.kind }.values.forEach { files ->
                // (The same number twice in a folder can't be told apart.)
                val by = files.groupBy { it.first.index }.filterValues { it.size == 1 }.mapValues { it.value[0] }
                fun joined(i: Int): Boolean { val a = by[i]; val b = by[i + 1]; return a != null && b != null && joins(a, b) }
                for ((i, f) in by) {
                    val before = joined(i - 1); val after = joined(i)
                    if (before || after) out[f.second.key] = Place(first = !before, last = !after)
                }
            }
        return out
    }

    private fun joins(a: Pair<Name, Shot>, b: Pair<Name, Shot>): Boolean {
        val sa = a.first.startMs; val sb = b.first.startMs
        val gap = if (sa != null && sb != null) sb - (sa + a.second.durationMs)
        // No time in the name: a file is last written as its filming ends.
        else if (a.second.modifiedMs > 0 && b.second.modifiedMs > 0) (b.second.modifiedMs - b.second.durationMs) - a.second.modifiedMs
        else return false
        return abs(gap) <= JOIN_MS
    }
}
