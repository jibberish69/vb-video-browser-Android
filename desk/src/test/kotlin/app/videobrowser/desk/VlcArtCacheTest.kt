package app.videobrowser.desk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** 🖼 libVLC's cover-art cache while the private area is open (docs/DESK.md §8.13). */
class VlcArtCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun Path.write(rel: String, vararg b: Byte): Path = resolve(rel).also { Files.createDirectories(it.parent); Files.write(it, b) }

    /** What libVLC's `ArtCacheCreateDir` and `fopen` do with an attachment's cover. */
    private fun libVlcCaches(root: Path, rel: String): Boolean = runCatching {
        val f = root.resolve(rel)
        Files.createDirectories(f.parent)
        Files.write(f, byteArrayOf(7, 7, 7))
    }.isSuccess

    @Test fun `while blocked libVLC can't write a cover, and the folder comes back as it was`() {
        val root = tmp.newFolder("vlc").toPath()
        val old = root.write("art/artistalbum/Band/Album/art.jpg", 1, 2, 3)
        Thread.sleep(50)
        val c = VlcArtCache(root)
        c.block()
        assertTrue(c.blocked)
        assertEquals(0L, Files.size(root.resolve("art")))
        assertFalse("artist and album folders", libVlcCaches(root, "art/artistalbum/Me/Trips/art.jpg"))
        assertFalse("by the attachment's hash", libVlcCaches(root, "art/arturl/0123abcd/art.jpg"))
        c.release()
        assertFalse(c.blocked)
        assertTrue(Files.isDirectory(root.resolve("art")))
        assertFalse(Files.exists(root.resolve(VlcArtCache.HELD)))
        assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(old))
        assertTrue("public covers cache again", libVlcCaches(root, "art/arturl/public/art.jpg"))
    }

    @Test fun `with no art folder yet nothing is left behind`() {
        val root = tmp.newFolder("vlc2").toPath()
        val c = VlcArtCache(root)
        c.block()
        assertFalse(libVlcCaches(root, "art/arturl/x/art.jpg"))
        c.release()
        assertEquals(emptyList<Path>(), Files.list(root).use { it.toList() })
    }

    @Test fun `a run that crashed while blocked is undone at the next start`() {
        val root = tmp.newFolder("vlc3").toPath()
        root.write("art/arturl/a/art.jpg", 5)
        VlcArtCache(root).block()
        VlcArtCache(root).recover()
        assertTrue(Files.isRegularFile(root.resolve("art/arturl/a/art.jpg")))
        assertFalse(Files.exists(root.resolve(VlcArtCache.HELD)))
    }

    @Test fun `when the folder can't be put aside, what was made meanwhile is zeroed and deleted`() {
        val root = tmp.newFolder("vlc4").toPath()
        val old = root.write("art/arturl/old/art.jpg", 1)
        // Something already sits where the folder would go: it isn't put aside, nothing is blocked.
        Files.createDirectories(root.resolve(VlcArtCache.HELD))
        Thread.sleep(50)
        val c = VlcArtCache(root)
        c.block()
        assertFalse(c.blocked)
        Thread.sleep(50)
        assertTrue(libVlcCaches(root, "art/artistalbum/Me/Trips/art.jpg"))
        c.release()
        assertFalse(Files.exists(root.resolve("art/artistalbum/Me/Trips/art.jpg")))
        assertFalse("its folders go too", Files.exists(root.resolve("art/artistalbum")))
        assertTrue("older ones stay", Files.isRegularFile(old))
    }

    @Test fun `sweep overwrites before deleting`() {
        val root = tmp.newFolder("vlc5").toPath()
        val f = root.write("art/arturl/new/art.jpg", 9, 9, 9, 9)
        val seen = mutableListOf<ByteArray>()
        // A hard link sees the same bytes after the name is gone.
        val link = root.resolve("link")
        try { Files.createLink(link, f) } catch (_: Exception) { return }
        VlcArtCache(root).sweep(0)
        assertFalse(Files.exists(f))
        seen += Files.readAllBytes(link)
        assertArrayEquals(ByteArray(4), seen.single())
        try { Files.readAllBytes(f); fail() } catch (_: IOException) {}
    }
}
