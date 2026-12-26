package app.videobrowser.desk.secure

import app.videobrowser.desk.DeskFiles
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions

/**
 * 🛡 Keeps the private area out of screenshots, screen recording and screen sharing
 * (docs/DESK.md §8.13): `SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE)` on every
 * top-level window, called by [protect] **before** the first private name, picture or frame is
 * drawn. Windows before 10 2004 refuses that value, so [WDA_MONITOR] (the window shows black in
 * captures) is the fallback. When both fail, [protect] says [Level.NONE] and the private views
 * show a banner. [release] puts [WDA_NONE] back after the wipe.
 *
 * Elsewhere than Windows it does nothing ([Level.UNSUPPORTED]): a development machine only.
 * The affinity call is passed in, so the tests drive it with a fake.
 */
class CaptureGuard(
    /** True on Windows: only then is [setAffinity] called at all. */
    private val supported: Boolean,
    /** `SetWindowDisplayAffinity` for a window handle; true when Windows took it. */
    private val setAffinity: (Long, Int) -> Boolean,
) {
    enum class Level { EXCLUDED, MONITOR, NONE, UNSUPPORTED }

    /** The top-level windows' handles (Main sets it from the Compose window). */
    @Volatile var windows: () -> List<Long> = { emptyList() }

    /** What the last [protect] achieved, null when nothing is protected now. */
    @Volatile var level: Level? = null; private set

    private var protectedWindows: List<Long> = emptyList()

    /** Excludes every window from capture (the weakest result over all of them is returned). */
    @Synchronized
    fun protect(): Level {
        if (!supported) return Level.UNSUPPORTED.also { level = it }
        val hwnds = runCatching { windows() }.getOrDefault(emptyList()).filter { it != 0L }
        var worst = if (hwnds.isEmpty()) Level.NONE else Level.EXCLUDED
        for (h in hwnds) {
            val got = when {
                call(h, WDA_EXCLUDEFROMCAPTURE) -> Level.EXCLUDED
                call(h, WDA_MONITOR) -> Level.MONITOR
                else -> Level.NONE
            }
            if (got.ordinal > worst.ordinal) worst = got
        }
        protectedWindows = hwnds
        level = worst
        return worst
    }

    /** Back to normal (after the wipe). */
    @Synchronized
    fun release() {
        if (supported) for (h in protectedWindows) call(h, WDA_NONE)
        protectedWindows = emptyList()
        level = null
    }

    private fun call(hwnd: Long, value: Int): Boolean = runCatching { setAffinity(hwnd, value) }.getOrDefault(false)

    @Suppress("FunctionName")
    private interface User32Affinity : StdCallLibrary {
        fun SetWindowDisplayAffinity(hWnd: WinDef.HWND, dwAffinity: Int): Boolean
    }

    companion object {
        const val WDA_NONE = 0
        const val WDA_MONITOR = 1
        const val WDA_EXCLUDEFROMCAPTURE = 0x11

        /** The real one on Windows (through JNA, on user32), a no-op elsewhere. */
        fun forThisPc(): CaptureGuard {
            if (!DeskFiles.isWindows) return CaptureGuard(false) { _, _ -> false }
            val lib by lazy { Native.load("user32", User32Affinity::class.java, W32APIOptions.DEFAULT_OPTIONS) }
            return CaptureGuard(true) { h, v -> lib.SetWindowDisplayAffinity(WinDef.HWND(Pointer(h)), v) }
        }
    }
}
