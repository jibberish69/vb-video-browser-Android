package app.videobrowser.desk

import app.videobrowser.desk.background.Autostart
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 1️⃣ One VB Desk at a time for each user of the PC. Decided first thing in `main` ([start]), before any
 * key, store folder or phone is touched, so the packaged app, `Start VB Desk.bat` and the start with Windows all go through it.
 *
 * The one that runs holds a lock on [LOCK] in VB Desk's own folder until its process ends. **The system lets go
 * of it then, however it ended**: after a crash nothing is left that keeps the owner out (the file itself means
 * nothing). A second start leaves a request ([SHOW]) there; the first brings its window up ([listen]), takes
 * the request away, and the second quits. When nobody answers, the second says so in a small window.
 * Started by Windows, it just quits: nobody asked for a window.
 */
class OneDesk internal constructor(private val home: Path?, private val lock: Closeable?) {
    @Volatile private var over = false

    /** From now on [show] is called (on a thread of its own) when the owner starts VB Desk again. */
    fun listen(show: () -> Unit) {
        val ask = home?.resolve(SHOW) ?: return
        Thread({
            while (!over) {
                // Taken away first: that is the answer.
                if (runCatching { Files.deleteIfExists(ask) }.getOrDefault(false)) runCatching { show() }
                Thread.sleep(LOOK_MS)
            }
        }, "vbdesk-one").apply { isDaemon = true; start() }
    }

    /** VB Desk is quitting: it answers no more. The lock stays until the process is gone, for its folders are still being closed. */
    fun quitting() { over = true }

    /** For tests: what the end of the process does. */
    internal fun release() { over = true; lock?.close() }

    companion object {
        const val LOCK = "running.lock"
        const val SHOW = "show.request"
        const val OPEN = "VB Desk is already open. Look for its window, or for its icon next to the clock."
        private const val LOOK_MS = 300L
        /** The first may still be starting, or quitting: then the second takes over. */
        private const val WAIT_MS = 10_000L

        fun cannot(home: Path) = "VB Desk can't tell whether it is open already, so it doesn't start. It can't use the file ${home.resolve(LOCK)}."

        /** This process is the one VB Desk; or null: another is, it (or the owner) was told, and this one must end now. */
        fun start(args: Array<String>, home: Path = DeskFiles.home(), waitMs: Long = WAIT_MS, say: (String) -> Unit = ::dialog): OneDesk? {
            // No folder of its own at all: VB Desk runs without one, and keeps nothing that two could spoil.
            val dir = runCatching { DeskFiles.privateDir(home) }.getOrNull() ?: return OneDesk(null, null)
            val quiet = Autostart.BACKGROUND_ARG in args
            val ask = dir.resolve(SHOW)
            val until = System.nanoTime() + waitMs * 1_000_000
            var asked = false
            while (true) {
                val held = try { hold(dir) } catch (_: IOException) { if (!quiet) say(cannot(dir)); return null }
                if (held != null) {
                    runCatching { Files.deleteIfExists(ask) }
                    return OneDesk(dir, held)
                }
                if (!quiet && !asked) {
                    mayComeForward()
                    asked = runCatching { Files.write(ask, ByteArray(0)) }.isSuccess
                } else if (asked && !Files.exists(ask)) return null
                if (System.nanoTime() >= until) break
                Thread.sleep(100)
            }
            runCatching { Files.deleteIfExists(ask) }
            if (!quiet) say(OPEN)
            return null
        }

        /** The lock, or null while another VB Desk has it. */
        private fun hold(dir: Path): Closeable? {
            val ch = FileChannel.open(dir.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try { ch.tryLock() } catch (_: OverlappingFileLockException) { null } catch (e: IOException) { ch.close(); throw e }
            if (lock == null) { ch.close(); return null }
            // Held by the object, and by this list, so nothing ever collects it while the process lives.
            held += ch
            return Closeable { ch.close(); held -= ch }
        }

        private val held: MutableSet<FileChannel> = java.util.Collections.synchronizedSet(HashSet())

        /** The window of this VB Desk comes to the front, out of the taskbar too. */
        fun toFront() = java.awt.EventQueue.invokeLater {
            for (f in java.awt.Frame.getFrames()) if (f is androidx.compose.ui.awt.ComposeWindow && f.isVisible) {
                f.extendedState = f.extendedState and java.awt.Frame.ICONIFIED.inv()
                f.toFront(); f.requestFocus()
            }
        }

        @Suppress("FunctionName")
        private interface User32Front : com.sun.jna.win32.StdCallLibrary { fun AllowSetForegroundWindow(dwProcessId: Int): Boolean }

        /** Windows lets only the program the owner just used put a window in front: this one passes that on (best effort). */
        private fun mayComeForward() {
            if (DeskFiles.isWindows) runCatching { com.sun.jna.Native.load("user32", User32Front::class.java).AllowSetForegroundWindow(-1) }
        }

        private fun dialog(text: String) { runCatching { javax.swing.JOptionPane.showMessageDialog(null, text, WINDOW_TITLE, javax.swing.JOptionPane.INFORMATION_MESSAGE) } }
    }
}
