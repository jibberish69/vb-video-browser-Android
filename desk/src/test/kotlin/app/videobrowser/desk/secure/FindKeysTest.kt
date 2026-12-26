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
        // The private side's lists, player and boxes are the public ones, told that they are private.
        val priv = Files.readString(src.resolve("PrivateScreen.kt"))
        assertTrue(priv.contains("secret = true"))
        assertFalse(priv.contains("secret = false"))
        val field = Regex("""TextField\(""")
        val with = Files.walk(src).use { s -> s.filter { it.toString().endsWith(".kt") && field.containsMatchIn(Files.readString(it)) }.map { it.fileName.toString() }.toList() }
        // Pairing and the phone's address are nobody's secret, and never on a private screen.
        assertEquals("a text field anywhere else", setOf("PairScreen.kt", "Main.kt", "Parts.kt"), with.toSet())
        val main = Files.readString(src.resolve("Main.kt"))
        assertEquals("the phone's address only", 1, field.findAll(main).count())
        // In the shared parts each one is the other half of "if (secret) KeyField".
        val lines = Files.readAllLines(src.resolve("Parts.kt"))
        val fields = lines.indices.filter { field.containsMatchIn(lines[it]) }
        assertTrue(fields.isNotEmpty())
        for (i in fields) {
            val before = lines.subList(maxOf(0, i - 3), i + 1).joinToString("\n")
            assertTrue("a text field a private screen could show:\n$before", Regex("""if \(secret\) KeyField\([^\n]*\n\s*else\b""").containsMatchIn(before))
        }
    }
}
