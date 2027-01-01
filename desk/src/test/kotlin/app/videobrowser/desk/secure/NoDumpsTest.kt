package app.videobrowser.desk.secure

import app.videobrowser.desk.WINDOW_TITLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** 🧯 Crash reports carry no message, and every window is titled "VB Desk" (docs/DESK.md §8.13). */
class NoDumpsTest {
    @Test fun `a crash report has class names and frames, never a message`() {
        val e = IllegalStateException("holiday-secret.mp4", java.io.IOException("Camera/secret"))
        val text = NoDumps.describe(e)
        assertTrue(text.contains("java.lang.IllegalStateException"))
        assertTrue(text.contains("Caused by: java.io.IOException"))
        assertTrue(text.contains("NoDumpsTest"))
        assertFalse(text.contains("secret"))
    }

    @Test fun `every window title is the fixed one`() {
        assertEquals("VB Desk", WINDOW_TITLE)
        val src = Path.of("src/main/kotlin")
        val titles = Files.walk(src).use { s ->
            s.filter { it.toString().endsWith(".kt") }.toList().flatMap { f ->
                Files.readAllLines(f).filter { Regex("""\btitle\s*=""").containsMatchIn(it) }.map { "${f.fileName}: ${it.trim()}" }
            }
        }
        assertTrue(titles.isNotEmpty())
        for (t in titles) assertTrue("a window titled otherwise: $t", t.contains("title = WINDOW_TITLE"))
        // The hidden window that hears Windows' messages is named the same.
        assertTrue(Files.readString(src.resolve("app/videobrowser/desk/secure/SessionWatch.kt")).contains("\"VB Desk\""))
    }
}
