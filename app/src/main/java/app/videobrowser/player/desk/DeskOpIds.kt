package app.videobrowser.player.desk

/**
 * 🧺 What `/v1/ops` answered, by op id (docs/ROADMAP-5.md §1.2 step 3), so a device that lost an
 * answer can send the same batch again and get the same answer, with nothing made twice.
 *
 * Kept in memory only, apart for each **device, area and scope epoch** ([Key]): the last [max] op
 * ids of each for [ttlMs], with their results. A private area's entries go the moment its scope
 * ends ([dropEpoch], from a `DeskScopes` listener, and [putWhileOpen] never keeps them past it);
 * a batch sent again under a new scope is then new, and is answered as that scope answers it. Only
 * batches that were made are kept: one that failed changed nothing, so sending it again just
 * checks it again.
 *
 * Plain Kotlin with its own [clock], so tests drive it. Op ids and results are never logged.
 */
class DeskOpIds(
    /** A clock that never jumps (milliseconds). */
    private val clock: () -> Long,
    val max: Int = MAX_IDS,
    val ttlMs: Long = TTL_MS,
) {
    /** Whose entries: a device ([fp] and the [deviceId] it's paired as now), its area, and for the private area its scope epoch (0 for public). */
    data class Key(val fp: String, val deviceId: String, val area: String, val epoch: Long) {
        val private: Boolean get() = area == PRIVATE
    }

    /** One op's answer: its result object (as sent) and the rev of the batch it was in (null when none was known). */
    class Entry(val result: String, val rev: String?, val at: Long, internal val batch: Long)

    /** What's known of a batch's op ids. */
    sealed class Known {
        /** None of them: a new batch. */
        object None : Known()
        /** Some but not all: 400. */
        object Some : Known()
        /** Every one, with its entry, in the batch's order. */
        class All(val entries: List<Entry>) : Known() {
            /** The rev to answer with: the newest batch's among them. */
            val rev: String? get() = entries.maxByOrNull { it.batch }?.rev
        }
    }

    private val byKey = HashMap<Key, LinkedHashMap<String, Entry>>()
    private var batches = 0L

    @Synchronized
    fun known(key: Key, ids: List<String>): Known {
        val m = byKey[key]?.also { prune(key, it) } ?: return Known.None
        val hits = ids.mapNotNull { m[it] }
        return when (hits.size) {
            0 -> Known.None
            ids.size -> Known.All(hits)
            else -> Known.Some
        }
    }

    /** Keeps one made batch's answers ([results] by op id, in order) under [key]. */
    @Synchronized
    fun put(key: Key, results: List<Pair<String, String>>, rev: String?) {
        val now = clock()
        val b = ++batches
        val m = byKey.getOrPut(key) { LinkedHashMap() }
        for ((id, r) in results) { m.remove(id); m[id] = Entry(r, rev, now, b) }
        prune(key, m)
    }

    /**
     * Keeps one made batch's answers under a private [key] only while its scope is open ([open]
     * says): looked at before and again after the put, since the scope can end in between and its
     * end listener ([dropEpoch]) may then have run before the put. True when they were kept.
     */
    fun putWhileOpen(key: Key, results: List<Pair<String, String>>, rev: String?, open: () -> Boolean): Boolean {
        if (!open()) return false
        put(key, results, rev)
        if (open()) return true
        drop(key)
        return false
    }

    /** Everything kept under [key] goes. */
    @Synchronized
    fun drop(key: Key) { byKey.remove(key) }

    /** The private entries of the device [fp]'s scope of [epoch] go (that scope ended). */
    @Synchronized
    fun dropEpoch(fp: String, epoch: Long) {
        byKey.keys.removeAll { it.fp == fp && it.private && it.epoch == epoch }
    }

    /** Every private entry of the device [fp] goes (its scope ended), except those of [keepEpoch] when it's still open. */
    @Synchronized
    fun dropPrivate(fp: String, keepEpoch: Long? = null) {
        byKey.keys.removeAll { it.fp == fp && it.private && it.epoch != keepEpoch }
    }

    /** Everything of the device [fp] goes. */
    @Synchronized
    fun dropDevice(fp: String) { byKey.keys.removeAll { it.fp == fp } }

    /** How many op ids are kept under [key] (tests). */
    @Synchronized
    fun size(key: Key): Int = byKey[key]?.also { prune(key, it) }?.size ?: 0

    /** How many keys have something kept (tests). */
    @Synchronized
    internal fun keys(): Set<Key> = byKey.keys.toSet()

    private fun prune(key: Key, m: LinkedHashMap<String, Entry>) {
        val now = clock()
        val it = m.values.iterator()
        // Oldest first: drop what has run out, then what's over the limit.
        while (it.hasNext()) { val e = it.next(); if (now - e.at >= ttlMs || now < e.at - ttlMs) it.remove() else break }
        while (m.size > max) m.remove(m.keys.first())
        if (m.isEmpty()) byKey.remove(key)
    }

    companion object {
        const val PUBLIC = "public"
        const val PRIVATE = "private"
        /** Op ids kept per device, area and scope. */
        const val MAX_IDS = 2_000
        /** How long an answer is kept. */
        const val TTL_MS = 24L * 60 * 60 * 1000
    }
}
