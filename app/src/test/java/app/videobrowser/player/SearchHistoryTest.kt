package app.videobrowser.player

import app.videobrowser.player.ui.SearchHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🔍 Recent searches: what is kept, in what order, and never a PIN. */
class SearchHistoryTest {
    @Test fun neverDigitsOnlyNorTooShort() {
        assertFalse("a PIN", SearchHistory.keepable("2468"))
        assertFalse("part of one", SearchHistory.keepable("24"))
        assertFalse(SearchHistory.keepable("12 34"))
        assertFalse(SearchHistory.keepable("a"))
        assertTrue(SearchHistory.keepable("beach 2026"))
        assertTrue(SearchHistory.keepable("go"))
    }

    @Test fun newestFirstOnceAndAtMostEight() {
        var h = emptyList<String>()
        for (q in listOf("beach", "concert", "Beach", "1234", "lake")) h = SearchHistory.add(h, q)
        assertEquals(listOf("lake", "Beach", "concert"), h)
        for (i in 1..10) h = SearchHistory.add(h, "q$i")
        assertEquals(SearchHistory.MAX, h.size)
        assertEquals("q10", h.first())
    }

    @Test fun keptAsTextWithoutAnythingNotKeepable() {
        val h = listOf("beach", "lake sunset")
        assertEquals(h, SearchHistory.decode(SearchHistory.encode(h)))
        assertEquals(listOf("beach"), SearchHistory.decode("beach\n2468\n\nx"))
        assertEquals(emptyList<String>(), SearchHistory.decode(null))
    }
}
