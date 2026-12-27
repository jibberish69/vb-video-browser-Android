package app.videobrowser.desk

import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.VideoRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** 🎞 What the lists show: sorting, narrowing, headings, the wall's clips, and the settings file. */
class LibraryViewTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun mid(i: Int) = ("V" + i.toString().padStart(3, '0')).padEnd(22, 'x')
    private fun v(i: Int, name: String, min: Int, mod: Long, fav: Boolean = false, pos: Long = 0, views: Int = 0, tags: List<String> = emptyList(), clips: List<Clip> = emptyList(), vault: String = "", folder: String = "Camera") =
        DeskVideo(mid(i), VideoRef(uri = "vbdesk:${mid(i)}", name = name, size = 1000L * i, durationMs = min * 60_000L, folder = folder, modified = mod), fav, pos, views, tags = tags, clips = clips, vaultFolder = vault)
    private fun c(id: String, start: Long, end: Long, stars: Int = 0, tags: List<String> = emptyList(), on: Boolean = true, off: Boolean = false, name: String = "", at: Long = start) =
        Clip(id, start, end, rating = stars, tags = tags, on = on, offWall = off, name = name, created = at)

    private val lib = DeskLibrary("r", 0, listOf(
        v(1, "beach.mp4", 3, 1_767_225_600_000, fav = true, pos = 60_000, views = 4, tags = listOf("sun")), // 1 Jan 2026
        v(2, "Alps.mp4", 90, 1_764_547_200_000, clips = listOf(c("a", 0, 5_000, 5, listOf("ski")), c("b", 9_000, 12_000, 2, name = "Fall", off = true), c("x", 20_000, 21_000, on = false)), folder = "Trips"), // 1 Dec 2025
        v(3, "zoo.mp4", 20, 1_767_312_000_000, pos = 20 * 60_000L - 1, views = 1, clips = listOf(c("a", 1_000, 2_000, 3, listOf("ski")))),
    ), listOf(DeskPlaylist("p1", "Trip", listOf(mid(3), "gone".padEnd(22, 'x'), mid(2)))), listOf("Best"))

    private fun names(l: List<DeskVideo>) = l.map { it.ref.name.substringBefore('.') }
    private fun show(list: String? = null, find: String = "", f: Filters = Filters(), sort: Sort = Sort.NEWEST) = names(LibraryView.videos(lib, list, find, f, sort))

    @Test fun `sorting, filters and the find box`() {
        assertEquals(listOf("zoo", "beach", "Alps"), show())
        assertEquals(listOf("Alps", "beach", "zoo"), show(sort = Sort.NAME))
        assertEquals(listOf("Alps", "zoo", "beach"), show(sort = Sort.LONGEST))
        assertEquals(listOf("beach", "zoo", "Alps"), show(sort = Sort.MOST_PLAYED))
        assertEquals(listOf("beach"), show(f = Filters(fav = true)))
        // Watched to the end isn't "carry on".
        assertEquals(listOf("beach"), show(f = Filters(started = true)))
        assertEquals(listOf("Alps"), show(f = Filters(never = true)))
        assertEquals(listOf("zoo", "Alps"), show(f = Filters(clips = true)))
        assertEquals(listOf("beach"), show(f = Filters(length = Length.SHORT)))
        assertEquals(listOf("Alps"), show(f = Filters(length = Length.LONG)))
        assertEquals(listOf("beach"), show(f = Filters(tag = "sun")))
        // A clip's name or tag finds its video, and every word counts.
        assertEquals(listOf("Alps"), show(find = "fall"))
        assertEquals(listOf("Alps"), show(find = "SKI alps"))
        assertEquals(emptyList<String>(), show(find = "ski beach"))
        // A playlist keeps its order, without what the phone doesn't have any more.
        assertEquals(listOf("zoo", "Alps"), show(list = "pp1", sort = Sort.NAME))
    }

    @Test fun `headings by month and folder`() {
        val l = LibraryView.videos(lib, null, "", Filters(), Sort.NEWEST)
        assertEquals(listOf("" to 3), LibraryView.sections(l, Group.NONE).map { it.first to it.second.size })
        assertEquals(listOf("January 2026" to 2, "December 2025" to 1), LibraryView.sections(l, Group.MONTH).map { it.first to it.second.size })
        assertEquals(listOf("Camera" to 2, "Trips" to 1), LibraryView.sections(l, Group.FOLDER).map { it.first to it.second.size })
    }

    @Test fun `the clip list has every clip, and the wall only those on it, or the ones picked`() {
        assertEquals(4, LibraryView.clips(lib, "", 0, "", ClipSort.NEWEST).size)
        assertEquals(listOf(5, 3), LibraryView.clips(lib, "", 3, "", ClipSort.STARS).map { it.clip.rating })
        assertEquals(2, LibraryView.clips(lib, "", 0, "ski", ClipSort.VIDEO).size)
        fun wall(p: WallPick) = LibraryView.wall(lib, p).map { it.video.name.substringBefore('.') + it.clip.id }.toSet()
        assertEquals(setOf("Alpsa", "zooa"), wall(WallPick()))
        assertEquals(setOf("Alpsa"), wall(WallPick(stars = 4)))
        assertEquals(setOf("Alpsa", "zooa"), wall(WallPick(tag = "ski", playlist = "p1")))
        assertEquals(emptySet<String>(), wall(WallPick(fav = true)))
        // The same clip id in two videos is two clips.
        assertEquals(setOf("Alpsb"), wall(WallPick(clips = setOf(ClipRow.id(mid(2), "b")))))
        assertEquals(setOf("zooa"), wall(WallPick(clips = setOf(ClipRow.id(mid(3), "a")))))
    }

    @Test fun `playing only the clips goes to the next one, and round again`() {
        val clips = lib.videos[1].clips
        assertNull(LibraryView.toClip(clips, 1_000))
        assertEquals(9_000L, LibraryView.toClip(clips, 5_000))
        assertNull(LibraryView.toClip(clips, 9_000))
        assertEquals(0L, LibraryView.toClip(clips, 12_000))
        assertNull(LibraryView.toClip(emptyList(), 5))
    }

    @Test fun `a stage goes on where a video was left, and through its queue`() {
        val s = Stage()
        val (beach, alps, zoo) = lib.videos
        assertEquals(60_000L, s.startOf(beach))
        assertEquals("nearly at the end: from the start", 0L, s.startOf(zoo))
        val note = s.leaving()
        note(alps.mid, 7_000, alps.pos)
        assertEquals(7_000L, s.startOf(alps))
        assertEquals("the phone has that place now", 7_000L, s.startOf(alps.with(pos = 7_000)))
        assertEquals("watched on, on the phone", 90_000L, s.startOf(alps.with(pos = 90_000)))
        s.queue = listOf(beach.mid, "gone", zoo.mid)
        assertEquals("zoo.mp4", s.beside(lib, beach.mid, 1)?.ref?.name)
        assertEquals("beach.mp4", s.beside(lib, zoo.mid, 1)?.ref?.name)
        assertNull(s.beside(lib, alps.mid, 1))
        s.videos.picks.flip(alps.mid)
        s.videos.typed = "alps"
        s.clips.keys.set("ski")
        s.clear()
        // A player the lock closes notes its place after everything is gone: nothing is kept.
        note(alps.mid, 9_000, 0)
        assertEquals(0L, s.startOf(alps))
        assertTrue(!s.videos.picks.any && s.videos.typed.isEmpty() && s.clips.keys.text.isEmpty())
        assertNull(s.beside(lib, beach.mid, 1))
    }

    @Test fun `a playlist's videos move by steps and to the ends, past what isn't on screen`() {
        val l = listOf("a", "b", "c", "d", "e")
        fun go(way: LibraryView.Move, vararg on: String, shown: List<String> = l) = LibraryView.moved(l, on.toSet(), way, shown).joinToString("")
        assertEquals("acbde", go(LibraryView.Move.EARLIER, "c"))
        assertEquals("abdce", go(LibraryView.Move.LATER, "c"))
        assertEquals("bcade", go(LibraryView.Move.EARLIER, "b", "c"))
        assertEquals("adbce", go(LibraryView.Move.LATER, "b", "c"))
        assertEquals("abcde", go(LibraryView.Move.EARLIER, "a", "b"))
        assertEquals("abcde", go(LibraryView.Move.LATER, "e"))
        assertEquals("bdace", go(LibraryView.Move.FIRST, "d", "b"))
        assertEquals("acebd", go(LibraryView.Move.LAST, "d", "b"))
        // b and d are hidden by the filter: they stay where they are, and c goes past a.
        assertEquals("cbade", go(LibraryView.Move.EARLIER, "c", shown = listOf("a", "c", "e")))
    }

    @Test fun `a clip taken off the wall for good leaves the wall that plays as it is`() {
        val before = LibraryView.wall(lib, WallPick())
        val beach = lib.videos.first { v -> v.clips.any { it.on && !it.offWall } }
        val clip = beach.clips.first { it.on && !it.offWall }
        val id = ClipRow.id(beach.mid, clip.id)
        val after = DeskLibrary("r2", 0, lib.videos.map { v -> if (v.mid == beach.mid) v.with(clips = v.clips.map { if (it.id == clip.id) it.copy(offWall = true) else it }) else v }, lib.playlists)
        assertEquals("the next wall is without it", before.size - 1, LibraryView.wall(after, WallPick()).size)
        assertEquals("this one isn't built again", before, LibraryView.wall(after, WallPick(), setOf(id)))
        val picked = WallPick(clips = setOf(id))
        assertEquals(LibraryView.wall(lib, picked), LibraryView.wall(after, picked, setOf(id)))
    }

    @Test fun `the settings are kept, and a broken file is the usual settings`() {
        val dir = tmp.root.toPath().resolve("vb")
        val p = DeskPrefs(dir)
        assertTrue("sound off at first", p.values.muted)
        assertTrue("nothing is written until something is chosen", !Files.exists(dir))
        p.update { it.copy(sort = Sort.NAME, group = Group.FOLDER, muted = false, volume = 140, after = DeskPrefs.After.CLIPS, card = 300, wallTiles = 9, wallShuffle = false, clipSort = ClipSort.STARS) }
        assertEquals(p.values, DeskPrefs(dir).values)
        Files.writeString(dir.resolve(DeskPrefs.FILE), """{"v":1,"sort":"NOPE","card":9999,"wallTiles":70,"volume":-4}""")
        assertEquals(DeskPrefs.Values(card = 420, wallTiles = 12, volume = 0), DeskPrefs(dir).values)
        Files.writeString(dir.resolve(DeskPrefs.FILE), "nonsense")
        assertEquals(DeskPrefs.Values(), DeskPrefs(dir).values)
    }
}
