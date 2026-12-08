package app.videobrowser.player

import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.UpNextMath
import org.junit.Assert.assertEquals
import org.junit.Test

/** ⏭ Up next: which videos follow the one opened from a list. */
class UpNextTest {
    private fun v(n: String) = VideoRef("content://media/$n", "$n.mp4", size = n.length.toLong() * 1000)
    private val list = listOf(v("a"), v("b"), v("c"), v("d"))

    @Test fun theVideosAfterTheOneOpenedInTheListsOrder() {
        assertEquals(listOf("b", "c", "d"), UpNextMath.after(list, v("a")).map { it.name.removeSuffix(".mp4") })
        assertEquals(listOf("d"), UpNextMath.after(list, v("c")).map { it.name.removeSuffix(".mp4") })
        assertEquals("the last one has nothing after it", emptyList<VideoRef>(), UpNextMath.after(list, v("d")))
        assertEquals("not in the list", emptyList<VideoRef>(), UpNextMath.after(list, v("zz")))
        assertEquals("at most so many", 2, UpNextMath.after(list, v("a"), max = 2).size)
        assertEquals("each once", listOf("b"), UpNextMath.after(listOf(v("a"), v("b"), v("b"), v("a")), v("a")).map { it.name.removeSuffix(".mp4") })
    }

    @Test fun whatIsLeftAfterOneHasPlayed() {
        val after = UpNextMath.after(list, v("a"))
        assertEquals(listOf("c", "d"), UpNextMath.rest(after, v("b")).map { it.name.removeSuffix(".mp4") })
        assertEquals("one further on: those before it are passed", listOf("d"), UpNextMath.rest(after, v("c")).map { it.name.removeSuffix(".mp4") })
    }

    @Test fun theCountdownSaysWhatAndWhen() {
        assertEquals("⏭ Up next in 5\nBeach Day", UpNextMath.label(5, "Beach Day.mp4"))
    }

    @Test fun newIsAddedThisWeekAndNotStarted() {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        fun r(daysAgo: Int, remote: Boolean = false) = VideoRef(if (remote) "http://pc/x.mp4" else "content://media/x", "x.mp4", 1, modified = now - daysAgo * day)
        val lib = app.videobrowser.player.ui.LibraryMath
        assertEquals(true, lib.isNew(r(2), null, now))
        assertEquals("a week old is not new", false, lib.isNew(r(7), null, now))
        assertEquals("from the PC", false, lib.isNew(r(1, remote = true), null, now))
        assertEquals("opened", false, lib.isNew(r(1), app.videobrowser.player.data.VideoRecord(r(1), views = 1), now))
        assertEquals("watched part way", false, lib.isNew(r(1), app.videobrowser.player.data.VideoRecord(r(1), pos = 5_000), now))
        assertEquals("only clipped or tagged: still new", true, lib.isNew(r(1), app.videobrowser.player.data.VideoRecord(r(1)), now))
        assertEquals("a date in the future (a wrong clock) is not new", false, lib.isNew(VideoRef("content://m/y", "y.mp4", 1, modified = now + 3 * day), null, now))
    }
}
