package app.videobrowser.desk.render

import app.videobrowser.desk.Sealer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** 📒 What VB Desk saved on this PC, and that it only ever deletes a file it can show it wrote. */
class RenderLogTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home: Path by lazy { tmp.newFolder("home").toPath() }
    private val dir: Path by lazy { tmp.newFolder("videos").toPath() }
    private fun log() = RenderLog(home) { Sealer.Plain }

    @Test fun `a file that took the name of a saved one is never deleted`() {
        val f = dir.resolve("Edit.mp4").also { Files.write(it, byteArrayOf(1, 2, 3)) }
        val l = log()
        l.add(RenderLog.Entry(f, listOf("x1"), "fp", 1))
        // The owner moves it away, and something of theirs gets its name.
        Files.move(f, dir.resolve("Trip.mp4"))
        Files.write(f, byteArrayOf(4, 5, 6))
        for (e in l.all().filter { "x1" in it.mids }) l.delete(e)
        assertArrayEquals(byteArrayOf(4, 5, 6), Files.readAllBytes(f))
    }

    @Test fun `a video on a drive that isn't there now is not forgotten`() {
        val usb = tmp.newFolder("usb").toPath()
        val f = usb.resolve("a.mp4").also { Files.write(it, byteArrayOf(1)) }
        log().add(RenderLog.Entry(f, listOf("x1"), "fp", 1))
        val off = tmp.root.toPath().resolve("unplugged")
        Files.move(usb, off)
        log().tidy()
        Files.move(off, usb)
        assertEquals(listOf(f), log().all().map { it.file })
        Files.delete(f)
        log().tidy()
        assertTrue("deleted by the owner: forgotten", "a.mp4" !in Files.readString(home.resolve("renders.json")))
    }

    @Test fun `one entry this PC can't read doesn't hide the others, and stays written down`() {
        val f = dir.resolve("a.mp4").also { Files.write(it, byteArrayOf(1)) }
        log().add(RenderLog.Entry(f, listOf("x1"), "fp", 1))
        val file = home.resolve("renders.json")
        val name = file.toFile()
        val text = name.readText()
        name.writeText(text.replace("\"saved\":[", "\"saved\":[{\"file\":\"bad\\u0000name\",\"mids\":[\"odd\"],\"phone\":\"p\",\"at\":1},"))
        val l = log()
        assertEquals(listOf(f), l.all().map { it.file })
        l.folder = dir
        assertTrue("odd" in name.readText())
    }

    @Test fun `a name is cut on whole characters`() {
        val n = RenderQueue.fileName("x".repeat(99) + "\uD83D\uDE00 end")
        assertFalse(n, n.withIndex().any { (i, c) -> (c.isHighSurrogate() && n.getOrNull(i + 1)?.isLowSurrogate() != true) || (c.isLowSurrogate() && n.getOrNull(i - 1)?.isHighSurrogate() != true) })
        assertEquals("\uD83D\uDE00.mp4", RenderQueue.fileName("\uD83D\uDE00"))
    }
}
