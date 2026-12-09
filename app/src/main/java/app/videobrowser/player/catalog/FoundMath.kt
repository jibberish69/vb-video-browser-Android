package app.videobrowser.player.catalog

import app.videobrowser.player.catalog.CatalogMath.Kind
import app.videobrowser.player.catalog.CatalogMath.Stretch
import app.videobrowser.player.data.VideoRef
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

/**
 * 🔎 Found: every stretch the scans found, across the videos looked through, kept plain so it
 * can be tested. What a list shows (by kind; the newest videos or the longest stretches first),
 * the owner's 👍 and 👎 on each one, and what an edit or clips made from those shown hold.
 */
object FoundMath {
    /** What the list shows. */
    enum class Show(val label: String, val single: String, val kinds: Set<Kind>) {
        CLOSE_UPS("🎯 Close-ups", "Close-up", setOf(Kind.CLOSE_GENITALS, Kind.CLOSE_HIPS)),
        GROIN("Groin", "Groin close-up", setOf(Kind.CLOSE_GENITALS)),
        HIPS("Hips", "Hips close-up", setOf(Kind.CLOSE_HIPS)),
        ACTION("Action", "Action", setOf(Kind.ACTION)),
    }

    enum class Order { NEWEST, LONGEST }

    /** Shorter stretches aren't listed (too short to watch or save as a clip). */
    const val MIN_MS = 2000L

    /** An edit made from the list holds at most this many parts. */
    const val MAX_PARTS = 100

    /** How far each part of an edit reaches beyond its stretch, so a cut doesn't land on the first frame of it. */
    const val PAD_MS = 300L

    /** One stretch found in [video]. */
    data class Item(val video: VideoRef, val stretch: Stretch) {
        val id: String get() = idOf(video.key, stretch)
    }

    fun idOf(key: String, s: Stretch) = "${s.kind.name}@${s.startMs}@$key"

    /** What one item is called on its own. */
    fun labelOf(k: Kind): String = when (k) {
        Kind.CLOSE_GENITALS -> "Groin close-up"
        Kind.CLOSE_HIPS -> "Hips close-up"
        Kind.ACTION -> "Action"
        Kind.BREAK -> "Break"
    }

    /** How much of the shorter of the two [a] and [b] cover together (0..1). */
    fun overlapShare(a: Stretch, b: Stretch): Double {
        val o = min(a.endMs, b.endMs) - max(a.startMs, b.startMs)
        val shorter = min(a.lengthMs, b.lengthMs)
        return if (o <= 0 || shorter <= 0) 0.0 else o.toDouble() / shorter
    }

    /**
     * The items [videos] hold for [show], each at least [MIN_MS] long. With both kinds of
     * close-up, a close-up of the hips over the same moments as one of the groin (half of it or
     * more) is listed once, as the groin's.
     */
    fun items(videos: List<Pair<VideoRef, List<Stretch>>>, show: Show): List<Item> = videos.flatMap { (v, all) ->
        val s = all.filter { it.kind in show.kinds && it.lengthMs >= MIN_MS }
        val groin = s.filter { it.kind == Kind.CLOSE_GENITALS }
        s.filter { h -> h.kind != Kind.CLOSE_HIPS || Kind.CLOSE_GENITALS !in show.kinds || groin.none { overlapShare(it, h) >= 0.5 } }
            .map { Item(v, it) }
    }

    /** In [order]: the newest videos first (each one's stretches in time order), or the longest stretches first. */
    fun sorted(items: List<Item>, order: Order): List<Item> = when (order) {
        Order.NEWEST -> items.sortedWith(compareByDescending<Item> { it.video.modified }.thenBy { it.video.key }.thenBy { it.stretch.startMs })
        Order.LONGEST -> items.sortedWith(compareByDescending<Item> { it.stretch.lengthMs }.thenByDescending { it.video.modified }.thenBy { it.stretch.startMs })
    }

    /** 👍 or 👎 on one stretch, with how much of each scene (by [TasteMath.Scene.ordinal]) it holds, for 🧠. */
    data class Verdict(val key: String, val startMs: Long, val endMs: Long, val kind: Kind, val up: Boolean, val scenes: List<Long>) {
        val stretch: Stretch get() = Stretch(startMs, endMs, kind)
    }

    /**
     * The verdict that stands for [s] of [key]: one of the same kind over the same moments (half or
     * more). A video looked through again finds its stretches a little differently; the verdict holds.
     */
    fun verdictFor(verdicts: List<Verdict>, key: String, s: Stretch): Verdict? =
        verdicts.filter { it.key == key && it.kind == s.kind && overlapShare(it.stretch, s) >= 0.5 }
            .maxByOrNull { overlapShare(it.stretch, s) }

    /** [verdicts] with [v] in place of any it stands for (or without them, when [v]'s [up] is null). */
    fun set(verdicts: List<Verdict>, key: String, s: Stretch, up: Boolean?, scenes: List<Long>, max: Int = 2000): List<Verdict> {
        val rest = verdicts.filterNot { it.key == key && it.kind == s.kind && overlapShare(it.stretch, s) >= 0.5 }
        return if (up == null) rest else (rest + Verdict(key, s.startMs, s.endMs, s.kind, up, scenes)).takeLast(max)
    }

    /** [verdicts] with those of the video [from] given to [to] (renamed or moved): they follow it, private or not. */
    fun moved(verdicts: List<Verdict>, from: String, to: String): List<Verdict> =
        if (from == to) verdicts else verdicts.map { if (it.key == from) it.copy(key = to) else it }

    /**
     * ✂ Keep the action (or 🎯 only the close-ups, [kinds]) of the video [key]: its [stretches] of
     * those kinds, less the very ones turned down with 👎 (by kind too: a groin and a hips close-up
     * can start together, and only the one turned down goes).
     */
    fun keep(stretches: List<Stretch>, durationMs: Long, kinds: Set<Kind>, verdicts: List<Verdict>, key: String): List<LongRange> =
        CatalogMath.keep(stretches.filterNot { verdictFor(verdicts, key, it)?.up == false }, durationMs, kinds = kinds)

    /** [stretches] of [key] turned down with 👎, to jump over while watching. */
    fun turnedDown(verdicts: List<Verdict>, key: String, stretches: List<Stretch>): List<Stretch> =
        stretches.filter { s -> s.kind != Kind.BREAK && verdictFor(verdicts, key, s)?.up == false }

    /** 🧠 Verdicts as star ratings: 👍 counts as 5 stars, 👎 as 1. */
    fun ratings(verdicts: List<Verdict>): List<Pair<Int, LongArray>> = verdicts.map { (if (it.up) 5 else 1) to it.scenes.toLongArray() }

    /** Kept as text, a line each: U or D, kind, start, end, the video's key (encoded) and the scenes' times. */
    fun encode(verdicts: List<Verdict>): String = verdicts.joinToString("\n") { v ->
        listOf(if (v.up) "U" else "D", v.kind.name, v.startMs, v.endMs, URLEncoder.encode(v.key, "UTF-8"), v.scenes.joinToString(",")).joinToString("\t")
    }

    fun decode(text: String?): List<Verdict> = text.orEmpty().lines().mapNotNull { line ->
        val p = line.split('\t')
        if (p.size < 6) return@mapNotNull null
        val up = when (p[0]) { "U" -> true; "D" -> false; else -> return@mapNotNull null }
        val kind = Kind.values().firstOrNull { it.name == p[1] } ?: return@mapNotNull null
        val start = p[2].toLongOrNull() ?: return@mapNotNull null
        val end = p[3].toLongOrNull()?.takeIf { it > start } ?: return@mapNotNull null
        val key = runCatching { URLDecoder.decode(p[4], "UTF-8") }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val scenes = p[5].split(',').map { it.toLongOrNull()?.coerceAtLeast(0) ?: 0L }
        Verdict(key, start, end, kind, up, List(TasteMath.SCENES.size) { scenes.getOrElse(it) { 0L } })
    }

    /** One part of an edit made from the list. */
    data class Part(val video: VideoRef, val startMs: Long, val endMs: Long)

    /**
     * ▶ The parts of an edit of [items], in the order shown, each widened by [padMs] within its
     * video. One that meets earlier parts of the same video joins them, all into the first of them
     * (nothing plays twice, even when it bridges two). At most [max] parts.
     */
    fun parts(items: List<Item>, padMs: Long = PAD_MS, max: Int = MAX_PARTS): List<Part> {
        val out = ArrayList<Part>()
        for (it in items) {
            val d = it.video.durationMs
            var a = max(0L, it.stretch.startMs - padMs)
            var b = if (d > 0) min(d, it.stretch.endMs + padMs) else it.stretch.endMs + padMs
            if (b <= a) continue
            val meets = out.indices.filter { i -> out[i].video.key == it.video.key && a <= out[i].endMs && b >= out[i].startMs }
            if (meets.isEmpty()) {
                if (out.size < max) out += Part(it.video, a, b)
                continue
            }
            for (i in meets) { a = min(a, out[i].startMs); b = max(b, out[i].endMs) }
            out[meets.first()] = out[meets.first()].copy(startMs = a, endMs = b)
            for (i in meets.drop(1).asReversed()) out.removeAt(i)
        }
        return out
    }

    /** A clip to save from the list: where it is and its categories. */
    data class NewClip(val video: VideoRef, val startMs: Long, val endMs: Long, val tags: List<String>)

    fun tagsOf(k: Kind): List<String> = when (k) {
        Kind.CLOSE_GENITALS -> listOf("close-up", "groin")
        Kind.CLOSE_HIPS -> listOf("close-up", "hips")
        else -> listOf("action")
    }

    /** 🏷 [items] as clips, none where its video has one already (within a second at each end), none twice. */
    fun clips(items: List<Item>, existing: (String) -> List<LongRange>): List<NewClip> {
        val out = ArrayList<NewClip>()
        for (it in items) {
            val s = it.stretch
            fun same(a: Long, b: Long) = kotlin.math.abs(a - s.startMs) < 1000 && kotlin.math.abs(b - s.endMs) < 1000
            if (existing(it.video.key).any { r -> same(r.first, r.last) }) continue
            if (out.any { c -> c.video.key == it.video.key && same(c.startMs, c.endMs) }) continue
            out += NewClip(it.video, s.startMs, s.endMs, tagsOf(s.kind))
        }
        return out
    }
}
