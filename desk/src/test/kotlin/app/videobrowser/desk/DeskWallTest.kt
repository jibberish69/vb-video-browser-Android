package app.videobrowser.desk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** ▦ The wall's queue on the PC, with the phone's own rules. */
class DeskWallTest {
    private fun mid(i: Int) = ("M" + i.toString().padStart(3, '0')).padEnd(22, 'x')

    /** [videos] videos with [clipsEach] clips each, plus one clip that's off and one too short. */
    private fun library(videos: Int, clipsEach: Int): DeskLibrary {
        val vs = (0 until videos).joinToString(",") { v ->
            val clips = (0 until clipsEach).joinToString(",") { c ->
                """{"id":"c$v-$c","start":${c * 10_000},"end":${c * 10_000 + 3000},"repeat":${c + 1},"on":true,"created":${v * 100 + c}}"""
            } + (if (clipsEach > 0) "," else "") +
                """{"id":"off$v","start":0,"end":5000,"on":false},{"id":"tiny$v","start":0,"end":100,"on":true}"""
            """{"mid":"${mid(v)}","name":"video$v.mp4","size":${1000 + v},"durationMs":60000,"clips":[$clips]}"""
        }
        return DeskLibrary.parse("""{"area":"public","rev":"r","videos":[$vs]}""")!!
    }

    @Test fun `the wall's key is its clips, so a new rev from a saved position keeps it`() {
        val a = library(3, 2)
        val watched = DeskLibrary.parse(
            """{"area":"public","rev":"r2","videos":[""" + a.videos.joinToString(",") { v ->
                """{"mid":"${v.mid}","name":"${v.ref.name}","size":${v.ref.size},"durationMs":60000,"pos":1234,"views":7,"last":99,"clips":[""" +
                    v.clips.joinToString(",") { c -> """{"id":"${c.id}","start":${c.start},"end":${c.end},"repeat":${c.repeat},"on":${c.on},"created":${c.created}}""" } + "]}"
            } + "]}",
        )!!
        assertNotEquals(a.rev, watched.rev)
        assertEquals(DeskWall.key(a), DeskWall.key(watched))
        assertNotEquals(DeskWall.key(a), DeskWall.key(library(3, 1)))
    }

    @Test fun `a slot moves on by itself, and avoids the videos on the others`() {
        val w = DeskWall(library(6, 2), random = Random(3))
        val slots = WallSlots(w, 3)
        repeat(20) {
            val before = (0 until 3).map { slots[it] }
            val c = slots.next(1)!!
            assertEquals(c, slots[1])
            assertEquals(before[0], slots[0])
            assertEquals(before[2], slots[2])
            assertTrue(c.video.key != slots[0]!!.video.key && c.video.key != slots[2]!!.video.key)
        }
    }

    @Test fun `only clips that are on and long enough`() {
        val w = DeskWall(library(3, 2), random = Random(1))
        assertEquals(6, w.clips.size)
        assertTrue(w.clips.none { it.clip.id.startsWith("off") || it.clip.id.startsWith("tiny") })
    }

    @Test fun `tile counts stay within 1 to 12 and the clips there are`() {
        val w = DeskWall(library(10, 2), random = Random(1))
        assertEquals(DeskWall.USUAL, w.tiles(0))
        assertEquals(1, w.tiles(1))
        assertEquals(12, w.tiles(12))
        assertEquals(12, w.tiles(40))
        assertEquals(3, DeskWall(library(1, 3)).tiles(9))
        assertEquals(0, DeskWall(library(2, 0)).tiles(4))
        assertTrue(DeskWall(DeskLibrary.EMPTY).isEmpty)
        assertTrue(DeskWall(DeskLibrary.EMPTY).firstPicks(4).isEmpty())
        assertNull(DeskWall(DeskLibrary.EMPTY).next(emptyList()))
    }

    @Test fun `first picks come from different videos`() {
        val w = DeskWall(library(9, 3), random = Random(7))
        val picks = w.firstPicks(9)
        assertEquals(9, picks.size)
        assertEquals(9, picks.map { it.video.key }.toSet().size)
    }

    @Test fun `every clip once before any repeats, avoiding videos on screen`() {
        val w = DeskWall(library(6, 2), random = Random(3))
        val onScreen = ArrayDeque(w.firstPicks(3))
        val seen = onScreen.map { it.clip.id }.toMutableList()
        repeat(9) {
            val leaving = onScreen.removeFirst()
            val next = w.next(onScreen.map { it.video.key } + leaving.video.key)
            assertNotNull(next)
            assertTrue(onScreen.none { it.video.key == next!!.video.key })
            onScreen.addLast(next!!)
            seen += next.clip.id
        }
        assertEquals("the first 12 are all different clips", 12, seen.toSet().size)
    }

    @Test fun `in order without shuffle, by video name then start`() {
        val w = DeskWall(library(3, 2), shuffle = false)
        assertEquals(listOf("c0-0", "c0-1", "c1-0", "c1-1", "c2-0", "c2-1"), w.clips.map { it.clip.id })
        val shuffled = DeskWall(library(8, 3), shuffle = true, random = Random(11)).clips.map { it.clip.id }
        assertNotEquals(DeskWall(library(8, 3), shuffle = false).clips.map { it.clip.id }, shuffled)
    }

    @Test fun `plays and clip options`() {
        val w = DeskWall(library(1, 3), shuffle = false)
        assertEquals(listOf(1, 2, 3), w.clips.map(DeskWall::plays))
        val o = Vlc.clipOptions(1500, 4250, 3)
        assertEquals(listOf(":start-time=1.500", ":stop-time=4.250", ":input-repeat=2", ":no-audio"), o.toList())
        assertEquals(640 to 360, Vlc.fit(1920, 1080, 640))
        assertEquals(320 to 570, Vlc.fit(321, 571, 640))
    }
}
