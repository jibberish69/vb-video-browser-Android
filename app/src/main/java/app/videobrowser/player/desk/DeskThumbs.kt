package app.videobrowser.player.desk

/**
 * 🖼 Private pictures made for a device's open scope (docs/DESK.md §8.10.2): memory only, at most
 * [maxBytes] in all, keyed by the device and the scope's epoch, and dropped (their bytes zeroed)
 * the moment that scope ends. Never written to disk, never in the phone's own picture cache.
 */
class DeskThumbs(private val maxBytes: Int = DeskMath.MAX_PRIVATE_THUMB_CACHE) {
    private data class Key(val fp: String, val epoch: Long, val mid: String, val atMs: Long, val w: Int)

    private val map = LinkedHashMap<Key, ByteArray>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    fun get(fp: String, epoch: Long, mid: String, atMs: Long, w: Int): ByteArray? = map[Key(fp, epoch, mid, atMs, w)]

    @Synchronized
    fun put(fp: String, epoch: Long, mid: String, atMs: Long, w: Int, jpeg: ByteArray) {
        if (jpeg.size > maxBytes) return
        map.put(Key(fp, epoch, mid, atMs, w), jpeg)?.let { bytes -= it.size }
        bytes += jpeg.size
        val it = map.entries.iterator()
        while (bytes > maxBytes && it.hasNext()) {
            val e = it.next()
            bytes -= e.value.size
            it.remove()
        }
    }

    /** Everything kept for [fp]'s scopes goes, its bytes zeroed. */
    @Synchronized
    fun drop(fp: String) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key.fp != fp) continue
            bytes -= e.value.size
            e.value.fill(0)
            it.remove()
        }
    }

    @Synchronized
    fun clear() { map.values.forEach { it.fill(0) }; map.clear(); bytes = 0 }

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun bytes(): Long = bytes
}
