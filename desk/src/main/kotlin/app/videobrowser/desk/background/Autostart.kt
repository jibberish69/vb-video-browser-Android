package app.videobrowser.desk.background

import app.videobrowser.desk.DeskFiles

/**
 * 🚀 **Start with Windows** (ROADMAP-5 §1.7): a value under
 * `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, written only while the setting is on and
 * removed when it is turned off. Off by default. Through JNA's `Advapi32Util` (JNA comes with
 * vlcj). The value starts VB Desk with [BACKGROUND_ARG], so it opens in the tray, not on screen.
 *
 * Elsewhere than Windows there's nothing to do: [supported] is false and nothing is written.
 */
class Autostart(
    private val registry: Registry?,
    /** The command that starts this VB Desk (its .exe, quoted). Null when it can't be told. */
    private val command: () -> String? = ::thisCommand,
) {
    /** The Run key, as far as VB Desk needs it. */
    interface Registry {
        fun read(name: String): String?
        fun write(name: String, value: String)
        fun delete(name: String)
    }

    val supported: Boolean get() = registry != null

    /** Whether the Run value is there now. */
    fun isOn(): Boolean = registry?.let { r -> runCatching { r.read(VALUE) }.getOrNull() } != null

    /**
     * Makes the Run value follow [on]: written (or put right when it points somewhere else, after
     * VB Desk moved) when on, removed when off. True when it now matches.
     */
    fun apply(on: Boolean): Boolean {
        val r = registry ?: return !on
        return runCatching {
            if (on) {
                val cmd = command() ?: return false
                val want = "$cmd $BACKGROUND_ARG"
                if (r.read(VALUE) != want) r.write(VALUE, want)
            } else if (r.read(VALUE) != null) r.delete(VALUE)
            true
        }.getOrDefault(false)
    }

    /** The current user's Run key through JNA. */
    object WindowsRun : Registry {
        private const val KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        private val HKCU get() = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER

        override fun read(name: String): String? {
            if (!com.sun.jna.platform.win32.Advapi32Util.registryValueExists(HKCU, KEY, name)) return null
            return com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(HKCU, KEY, name)
        }
        override fun write(name: String, value: String) = com.sun.jna.platform.win32.Advapi32Util.registrySetStringValue(HKCU, KEY, name, value)
        override fun delete(name: String) = com.sun.jna.platform.win32.Advapi32Util.registryDeleteValue(HKCU, KEY, name)
    }

    companion object {
        /** The Run value's name. */
        const val VALUE = "VB Desk"
        /** Started by Windows at sign-in: open in the tray. */
        const val BACKGROUND_ARG = "--background"

        fun forThisPc(): Autostart = Autostart(if (DeskFiles.isWindows) WindowsRun else null)

        /**
         * The packaged VB Desk's .exe, quoted (the launcher runs the JVM in its own process). Null
         * when this isn't the packaged app (a development run through java.exe or Gradle), so a
         * development run never puts a Run value in.
         */
        fun thisCommand(): String? {
            val exe = ProcessHandle.current().info().command().orElse(null) ?: return null
            val name = exe.substringAfterLast('\\').substringAfterLast('/')
            if (!name.endsWith(".exe", ignoreCase = true) || name.startsWith("java", ignoreCase = true)) return null
            return "\"$exe\""
        }
    }
}
