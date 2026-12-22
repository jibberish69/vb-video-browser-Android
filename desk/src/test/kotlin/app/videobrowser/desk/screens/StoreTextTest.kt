package app.videobrowser.desk.screens

import app.videobrowser.desk.background.OffloadWorker
import app.videobrowser.desk.store.Kept
import app.videobrowser.desk.store.OffloadStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🖥 What the screen of the videos kept only here says. */
class StoreTextTest {
    private fun kept(i: Int, place: Kept.Place = Kept.Place.HERE, content: Kept.Content = Kept.Content.OK) =
        Kept(i.toString().padStart(32, '0'), i.toString().padStart(32, '0') + ".mp4", 1_500_000_000, "a", 1_765_800_000_000, 1_765_800_000_000, content, place, "E:\\VB Desk Store\\offload")

    private val all = OffloadWorker.View(videos = listOf(kept(1), kept(2, Kept.Place.MISSING), kept(3, Kept.Place.AWAY), kept(4, content = Kept.Content.DAMAGED), kept(5, content = Kept.Content.UNCHECKED)))

    private val more = OffloadWorker.View(videos = listOf(kept(1).copy(found = true)), elsewhere = 1, unknown = 2, brokenList = "C:\\x.json")

    @Test fun `how much there is, and only what is here`() {
        assertNull(StoreText.total(OffloadWorker.View()))
        assertTrue(StoreText.total(all)!!.startsWith("3 videos ("))
        assertTrue(StoreText.total(OffloadWorker.View(videos = listOf(kept(1))))!!.contains("is kept only on this PC"))
    }

    @Test fun `every trouble is said, with where the missing drive was`() {
        assertEquals(emptyList<String>(), StoreText.troubles(OffloadWorker.View(videos = listOf(kept(1)))))
        val t = StoreText.troubles(all)
        assertEquals(3, t.size)
        assertTrue(t[0].contains("E:\\VB Desk Store\\offload"))
        assertEquals(4, StoreText.troubles(more).size)
        assertTrue(StoreText.troubles(more).first().startsWith("1 video you had given up is here again"))
    }

    @Test fun `no text mentions the private area, and none has an em dash`() {
        val texts = StoreText.troubles(all) + StoreText.troubles(more) + OffloadWorker.Trouble.entries.flatMap { StoreText.troubles(OffloadWorker.View(trouble = it)) } + all.videos.map { StoreText.line(it) } +
            listOf(StoreText.ONLY, StoreText.FILES, StoreText.DELETE, StoreText.EMPTY, StoreText.GONE_1, StoreText.GONE_2, StoreText.others(1), StoreText.others(2), OffloadStore.README_TEXT, OffloadStore.README, StoreText.name(kept(1), emptyMap()))
        for (t in texts) assertFalse(t, t.contains("private", ignoreCase = true) || t.contains('\u2014'))
    }

    @Test fun `a video has the phone's name while it is known`() {
        assertEquals("Beach.mp4", StoreText.name(kept(1), mapOf(kept(1).id to "Beach.mp4")))
        assertTrue(StoreText.name(kept(1), emptyMap()).startsWith("Video moved here "))
    }
}
