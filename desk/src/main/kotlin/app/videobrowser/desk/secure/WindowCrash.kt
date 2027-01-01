package app.videobrowser.desk.secure

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import java.awt.event.WindowEvent
import java.io.PrintStream

/**
 * 🧯 What VB Desk's window does with an exception thrown in its composition, layout, drawing,
 * input handlers or effects (docs/DESK.md §8.13). Compose's own handler would open a new
 * top-level window titled "Error" with the exception's message: a window not titled "VB Desk",
 * not kept out of screen captures, and showing a message that could hold a name. This one shows
 * nothing: it wipes and quits first ([onCrash]: the private area wiped and the phone told),
 * reports class names and stack frames only ([NoDumps.describe]), then closes the window.
 */
@OptIn(ExperimentalComposeUiApi::class)
object WindowCrash {
    fun factory(onCrash: () -> Unit, err: () -> PrintStream = { System.err }): WindowExceptionHandlerFactory =
        object : WindowExceptionHandlerFactory {
            override fun exceptionHandler(window: java.awt.Window): WindowExceptionHandler = object : WindowExceptionHandler {
                override fun onException(throwable: Throwable) = handle(throwable, onCrash, err()) {
                    window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
                }
            }
        }

    /** [onCrash], then the report on [err] (no message), then [close]; each step whatever the one before did. */
    fun handle(e: Throwable, onCrash: () -> Unit, err: PrintStream, close: () -> Unit) {
        runCatching(onCrash)
        runCatching { err.println("VB Desk: uncaught in the window\n" + NoDumps.describe(e)) }
        runCatching(close)
    }
}
