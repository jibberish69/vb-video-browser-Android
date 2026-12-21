package app.videobrowser.desk

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The window feeds the private area what only it knows (docs/ROADMAP-5.md §1.9 and §4.5): whether
 * the owner can see it (a minimized window's private playback is not use), and Ctrl+L, the owner's
 * lock. The area's own rules are tested in BackgroundScopeTest; this checks the window passes them on.
 */
class WindowWiringTest {
    private val main = Files.readString(Path.of("src/main/kotlin/app/videobrowser/desk/Main.kt"))

    @Test fun `the window tells the private area whether it is minimized`() {
        assertTrue(main.contains("val ws = rememberWindowState("))
        assertTrue(main.contains("state = ws,"))
        assertEquals("one window state, the one watched", 1, Regex("""rememberWindowState\(""").findAll(main).count())
        assertTrue(main.contains("snapshotFlow { ws.isMinimized }.collect { app.priv.watching = !it }"))
    }

    @Test fun `Ctrl+L on the window is the owner's lock and other keys still count as use`() {
        assertTrue(Regex("""e\.isCtrlPressed && e\.key == Key\.L && app\.priv\.lockKey\(\)""").containsMatchIn(main))
        assertTrue(main.contains("else { app.priv.touch(); false }"))
    }
}
