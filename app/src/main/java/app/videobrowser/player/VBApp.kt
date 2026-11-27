package app.videobrowser.player

import android.app.Application
import app.videobrowser.player.util.CrashLog

/** Starts before any screen: keeps a report if VB Player stops with an error. */
class VBApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
