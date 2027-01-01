package app.videobrowser.desk.secure

import androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** 🧯 An exception inside the window: no "Error" box, no message, the private area wiped first. */
class WindowCrashTest {
    @Test fun `it wipes, reports without the message, then closes`() {
        val steps = mutableListOf<String>()
        val out = ByteArrayOutputStream()
        val e = IllegalStateException("trip.mp4 in Trips", RuntimeException("pT0wq2vX8sY1nC4dE5fG6h"))
        WindowCrash.handle(e, { steps += "wipe"; error("wiping failed too") }, PrintStream(out, true)) { steps += "close" }
        assertEquals(listOf("wipe", "close"), steps)
        val text = out.toString()
        assertTrue(text.contains("java.lang.IllegalStateException"))
        assertFalse(text.contains("trip"))
        assertFalse(text.contains("pT0wq2vX8sY1nC4dE5fG6h"))
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun `the window's exception handler is VB Desk's own`() {
        assertNotSame(DefaultWindowExceptionHandlerFactory, WindowCrash.factory({}))
        val main = Files.readString(Path.of("src/main/kotlin/app/videobrowser/desk/Main.kt"))
        assertTrue(main.contains("LocalWindowExceptionHandlerFactory provides"))
        // The window is made inside that provider (Window reads it where it is called).
        assertTrue(Regex("""provides[^\n]*\{ DeskWindow\(app\) \}""").containsMatchIn(main))
    }
}
