package app.videobrowser.desk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** What the test starts as a process of its own: `home`, then VB Desk's arguments. Says what it is, and each time it is asked to show itself. */
object OneDeskProcess {
    @JvmStatic fun main(args: Array<String>) {
        val one = OneDesk.start(args.drop(1).toTypedArray(), Path.of(args[0]), waitMs = 3_000, say = { println("said: $it") })
        if (one == null) { println("second"); return }
        println("first")
        one.listen { println("show") }
        Thread.sleep(120_000)
    }
}

/** 1️⃣ One VB Desk at a time, with real processes. */
class OneDeskTest {
    private val home = Files.createTempDirectory("vbdesk-one")
    private val running = ArrayList<Process>()

    @After fun tearDown() { running.forEach { it.destroyForcibly().waitFor() }; home.toFile().deleteRecursively() }

    private fun java(main: String, vararg args: String): Process {
        val exe = Path.of(System.getProperty("java.home"), "bin", if (DeskFiles.isWindows) "java.exe" else "java").toString()
        return ProcessBuilder(listOf(exe, "-Djava.awt.headless=true", "-Dvbdesk.home=$home", "-cp", System.getProperty("java.class.path"), main) + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().also { running += it }
    }

    private fun desk(vararg args: String) = java(OneDeskProcess::class.java.name, home.toString(), *args)
    private fun Process.line(): String? = inputStream.bufferedReader().let { r -> readers.getOrPut(this) { r } }.readLine()
    private val readers = HashMap<Process, java.io.BufferedReader>()
    private fun Process.ends() = assertTrue("it ends", waitFor(20, TimeUnit.SECONDS))

    @Test fun `a second start shows the first one's window and quits, and a killed one keeps nobody out`() {
        val first = desk(); assertEquals("first", first.line())
        val second = desk(); assertEquals("second", second.line()); second.ends()
        assertEquals("show", first.line())
        // By Windows at sign-in: nothing shows itself.
        val quiet = desk("--background"); assertEquals("second", quiet.line()); quiet.ends()
        assertFalse(Files.exists(home.resolve(OneDesk.SHOW)))
        Thread.sleep(700); assertFalse("it wasn't asked again", readers.getValue(first).ready())
        // Nothing cleans up after it: as in a crash.
        first.destroyForcibly().waitFor()
        assertTrue(Files.exists(home.resolve(OneDesk.LOCK)))
        val third = desk("--background"); assertEquals("first", third.line())
        assertTrue(third.isAlive)
    }

    @Test fun `VB Desk itself ends at once while another one runs, before it makes anything`() {
        val one = OneDesk.start(emptyArray(), home)!!; one.listen {}
        val before = home.toFile().walk().map { it.name }.toSet()
        for (args in listOf(emptyArray(), arrayOf("--background"))) {
            val p = java("app.videobrowser.desk.MainKt", *args); p.ends(); assertEquals(0, p.exitValue())
        }
        assertEquals(before, home.toFile().walk().map { it.name }.toSet())
        one.release()
    }

    @Test fun `when the first doesn't answer, the second says so`() {
        val one = OneDesk.start(emptyArray(), home)!!
        val second = desk()
        assertEquals("said: ${OneDesk.OPEN}", second.line()); assertEquals("second", second.line()); second.ends()
        assertFalse(Files.exists(home.resolve(OneDesk.SHOW)))
        one.release()
    }

    @Test fun `one that is quitting is waited for, and the next takes over`() {
        val one = OneDesk.start(emptyArray(), home)!!
        one.listen {}; one.quitting()
        val t = kotlin.concurrent.thread { Thread.sleep(700); one.release() }
        val next = OneDesk.start(emptyArray(), home) { throw AssertionError(it) }
        t.join()
        assertNotNull(next); next!!.release()
    }

    @Test fun `without a folder it runs, and with a lock it can't use it doesn't`() {
        val file = home.resolve("file"); Files.write(file, byteArrayOf(1))
        assertNotNull(OneDesk.start(emptyArray(), file.resolve("x")))
        Files.createDirectory(home.resolve(OneDesk.LOCK))
        val said = ArrayList<String>()
        assertNull(OneDesk.start(emptyArray(), home) { said += it })
        assertEquals(listOf(OneDesk.cannot(home)), said)
        assertNull(OneDesk.start(arrayOf("--background"), home) { said += it })
        assertEquals(1, said.size)
        assertTrue((said + OneDesk.OPEN).none { '\u2014' in it })
    }
}
