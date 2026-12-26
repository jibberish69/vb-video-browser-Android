package app.videobrowser.desk.background

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import java.nio.file.Files
import java.nio.file.Path

/**
 * ⚙ VB Desk's background settings (ROADMAP-5 §1.7): **Keep running in the tray** and **Start with
 * Windows**, both off by default, in `background.json` (this user only). No names, no addresses.
 */
class BackgroundSettings(private val dir: Path?) {
    data class Values(val keepInTray: Boolean = false, val startWithWindows: Boolean = false)

    @Volatile var values: Values = load(); private set

    fun update(f: (Values) -> Values): Values {
        synchronized(this) {
            values = f(values)
            save()
        }
        return values
    }

    private fun file(): Path? = dir?.resolve(FILE)

    private fun load(): Values {
        val f = file() ?: return Values()
        val o = runCatching { J.parse(Files.readString(f)) }.getOrNull() ?: return Values()
        if (o.int("v") != 1) return Values()
        return Values(o.bool("keepInTray"), o.bool("startWithWindows"))
    }

    private fun save() {
        val f = file() ?: return
        val v = values
        runCatching { DeskFiles.writePrivate(f, J.obj("v" to 1, "keepInTray" to v.keepInTray, "startWithWindows" to v.startWithWindows).toString().toByteArray(Charsets.UTF_8)) }
    }

    companion object { const val FILE = "background.json" }
}

/**
 * 🗔 What the window and the tray do (pure, so it is tested without a screen):
 * - Closing the window hides it to the tray when **Keep running in the tray** is on and this PC
 *   has a tray; otherwise VB Desk quits, as before.
 * - Started by Windows at sign-in ([Autostart.BACKGROUND_ARG]), VB Desk opens hidden in the tray
 *   when it may keep running there; otherwise it opens on screen.
 * - Hiding locks the private area first (whoever comes back must type the PIN again).
 */
object TrayRules {
    enum class Close { HIDE, QUIT }

    fun onClose(s: BackgroundSettings.Values, traySupported: Boolean): Close =
        if (s.keepInTray && traySupported) Close.HIDE else Close.QUIT

    fun startHidden(args: Array<String>, s: BackgroundSettings.Values, traySupported: Boolean): Boolean =
        Autostart.BACKGROUND_ARG in args && s.keepInTray && traySupported

    fun showTray(s: BackgroundSettings.Values, traySupported: Boolean): Boolean = s.keepInTray && traySupported

    /** The tray's tooltip: never a video's or a phone's name. */
    fun tooltip(status: String?): String = if (status.isNullOrBlank()) "VB Desk" else "VB Desk: $status"
}

/** The tray icon: a plain mark drawn in code (no image file to ship). */
object TrayIcon : Painter() {
    override val intrinsicSize = Size(32f, 32f)
    override fun DrawScope.onDraw() {
        drawRoundRect(Color(0xFF3949AB), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension / 5))
        val w = size.width
        val h = size.height
        // A play triangle.
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.38f, h * 0.28f); lineTo(w * 0.74f, h * 0.5f); lineTo(w * 0.38f, h * 0.72f); close()
        }
        drawPath(p, Color.White)
        drawCircle(Color(0xFFFFC107), radius = w * 0.08f, center = Offset(w * 0.78f, h * 0.22f))
    }
}

/** The tray icon and its menu, while VB Desk may keep running there. */
@Composable
fun ApplicationScope.DeskTray(status: String?, onOpen: () -> Unit, onQuit: () -> Unit) {
    Tray(icon = TrayIcon, tooltip = TrayRules.tooltip(status), onAction = onOpen) {
        Item("Open VB Desk", onClick = onOpen)
        Separator()
        Item("Quit VB Desk", onClick = onQuit)
    }
}
