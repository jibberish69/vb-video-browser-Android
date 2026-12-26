package app.videobrowser.player.clips

import app.videobrowser.player.player.SceneMath

/**
 * 🎞 A made-up video for [SceneScan]: plain pictures whose brightness is [level] (0–255) at each
 * moment, a key frame every [gopMs]. Counts what was asked of it.
 */
class FakeFrames(private val gopMs: Long = 500, private val level: (Long) -> Int?) : FrameSource {
    val asked = ArrayList<Long>()
    var exact = 0
    var closed = false

    override fun at(ms: Long, exact: Boolean): IntArray? {
        check(!closed) { "read after it was closed" }
        if (exact) this.exact++ else asked += ms
        val v = level(if (exact) ms else ms / gopMs * gopMs) ?: return null
        return IntArray(SceneMath.W * SceneMath.H * 3) { v }
    }

    override fun close() { closed = true }

    companion object {
        /** Scenes starting at [cuts], each a very different brightness, with a little [life] inside (up to 15). */
        fun scenes(vararg cuts: Long, life: Int = 0): (Long) -> Int? = { ms ->
            val n = cuts.count { ms >= it }
            (if (n % 2 == 0) 32 else 192) + (if (life > 0 && ms / 500 % 2 == 1L) life else 0)
        }
    }
}
