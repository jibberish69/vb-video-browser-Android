package app.videobrowser.desk.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** 🔎 The private grid's Find box (docs/DESK.md §8.13): typed keys, never a text field. */
class FindKeysTest {
    @Test fun `printable keys type, control keys don't, and it stops at the limit`() {
        val f = FindKeys(max = 6)
        "trip".forEach { assertTrue(f.type(it)) }
        assertFalse(f.type('\n'))
        assertFalse(f.type('\u0016')) // Ctrl+V's character: nothing is pasted
        assertFalse(f.type('\uFFFF'))
        assertEquals("trip", f.text)
        f.type(' '); f.type('é')
        assertFalse(f.type('x'))
        assertEquals("trip é", f.text)
        f.back()
        assertEquals("trip ", f.text)
        f.clear()
        assertEquals("", f.text)
        f.back()
        assertEquals("", f.text)
    }

    @Test fun `the private grid finds through keys, never through a text field`() {
        val src = Path.of("src/main/kotlin/app/videobrowser/desk")
        val priv = Files.readString(src.resolve("PrivateScreen.kt"))
        assertTrue(priv.contains("secureFind = true"))
        assertFalse("no text field on a private screen", Regex("""TextField\(""").containsMatchIn(priv))
        val grid = Files.readString(src.resolve("Screens.kt"))
        assertTrue(grid.contains("if (secureFind) KeyFind(keys)"))
    }
}
