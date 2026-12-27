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
        // Every other key is use, first of all, whatever it then does.
        assertTrue(Regex("""app\.priv\.lockKey\(\)\) true\s*else \{\s*app\.priv\.touch\(\)""").containsMatchIn(main))
    }

    /** ROADMAP-5 §14.5, Z2: the background drives the ops' phone and the backups, and quitting closes them. */
    @Test fun `the background and the backups follow the phone and end with VB Desk`() {
        for (line in listOf(
            "backgroundFor(app, home).also(app::useBackground)",
            "it.register(bg)",
            "if (s == Background.Status.CONNECTED) { backups?.connected(); offload?.connected() }",
            "b.onDeleteAsked(OffloadWorker.OFFLOAD, o::deleted)",
            "jobs?.renders?.start(); offload?.start() }",
            "bg.attach(app.client, app.phone); backups?.start()",
            "val one = OneDesk.start(args) ?: return\n    desk(args, one)",
            "one.listen { app.scope.launch { shown = true;",
            "val quitAll = { one.quitting(); bg.stop(); app.quit(); jobs?.renders?.close(); offload?.close(); backups?.close();",
            "DeskApp.Tab.BACKUPS -> if (backups != null) BackupScreen(backups)",
        )) assertTrue(line, main.contains(line))
        // The tabs are drawn by their order.
        val drawn = Regex("""Tab\(app\.tab == DeskApp\.Tab\.(\w+)""").findAll(main).map { it.groupValues[1] }.toList()
        assertEquals(DeskApp.Tab.entries.map { it.name }, drawn)
    }

    /** The start file in the Windows zip opens the program beside it, by its versioned name. */
    @Test fun `the Windows start file names this version`() {
        val version = Regex("""(?m)^version = "([\d.]+)"""").find(Files.readString(Path.of("build.gradle.kts")))!!.groupValues[1]
        assertTrue(Files.readString(Path.of("windows/Start VB Desk.bat")).contains("-jar \"VB-Desk-$version-windows-x64.jar\""))
    }
}
