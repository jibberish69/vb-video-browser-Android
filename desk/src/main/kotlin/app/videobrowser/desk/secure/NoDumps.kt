package app.videobrowser.desk.secure

import app.videobrowser.desk.DeskFiles
import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions

/**
 * 🧯 No crash dump holds a name or a key (docs/DESK.md §8.13). The launcher already passes
 * `-XX:-CreateCoredumpOnCrash -XX:-HeapDumpOnOutOfMemoryError -XX:ErrorFile=NUL
 * -XX:+DisableAttachMechanism`; at start [apply] also asks Windows Error Reporting to leave
 * this program out (`WerAddExcludedApplication`) and not to show its crash box
 * (`SetErrorMode(SEM_NOGPFAULTERRORBOX)`), and an uncaught exception is reported by
 * [describe]: class names and stack frames only, never a message (a message could hold a name).
 */
object NoDumps {
    @Suppress("FunctionName")
    private interface Kernel32Mode : StdCallLibrary {
        fun SetErrorMode(uMode: Int): Int
    }

    @Suppress("FunctionName")
    private interface Wer : StdCallLibrary {
        fun WerAddExcludedApplication(pwzExeName: WString, bAllUsers: Boolean): Int
    }

    private const val SEM_FAILCRITICALERRORS = 0x0001
    private const val SEM_NOGPFAULTERRORBOX = 0x0002

    /** Best effort, Windows only; nothing happens elsewhere. */
    fun apply() {
        installCrashReport()
        if (!DeskFiles.isWindows) return
        runCatching {
            val k = Native.load("kernel32", Kernel32Mode::class.java, W32APIOptions.DEFAULT_OPTIONS)
            k.SetErrorMode(SEM_NOGPFAULTERRORBOX or SEM_FAILCRITICALERRORS)
        }
        runCatching {
            val exe = ProcessHandle.current().info().command().orElse(null) ?: return@runCatching
            Native.load("wer", Wer::class.java, W32APIOptions.DEFAULT_OPTIONS).WerAddExcludedApplication(WString(exe), false)
        }
    }

    /** Uncaught exceptions go to the console as [describe] says, and nowhere else. */
    fun installCrashReport() {
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { System.err.println("VB Desk: uncaught in ${t.name.take(40)}\n" + describe(e)) }
        }
    }

    /** [e] as class names and stack frames, causes included; never a message. */
    fun describe(e: Throwable): String = buildString {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 8) {
            append(if (depth == 0) "" else "Caused by: ").append(cur::class.java.name).append('\n')
            for (f in cur.stackTrace.take(40)) append("\tat ").append(f.className).append('.').append(f.methodName).append('\n')
            cur = cur.cause.takeIf { it !== cur }
            depth++
        }
    }
}
