package app.videobrowser.player.data

/** 🔒 Many videos into the vault at once: which of them there is room to copy now. */
object VaultBatch {
    /**
     * The places in [sizes] of the videos that fit in [room] bytes together, in their order. One
     * that doesn't fit is passed over, so a long video doesn't hold up the short ones after it.
     */
    fun fitting(sizes: List<Long>, room: Long): List<Int> {
        var left = room
        return sizes.indices.filter { i ->
            val need = maxOf(0L, sizes[i])
            // (Already copied: nothing to copy, whatever room there is.)
            if (need == 0L) true else if (need <= left) { left -= need; true } else false
        }
    }
}
