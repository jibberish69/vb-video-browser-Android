package app.videobrowser.player.remote

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Privacy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🔒 The phone's own lock ends what it plays privately on a TV (docs/ROADMAP-5.md §12.4): on every
 * [LockCause], [LockCause.AUTO] and the screen turning off included, each session with a private
 * video gets `remote.stop` and its remote screen closes. The devices' own scopes are not touched
 * here (`docs/DESK.md` §8.7).
 *
 * While something plays it also looks every [TICK_MS]: the ⚙ Lock timer only locks when somebody
 * reads [Privacy.unlocked], and with nobody in VB Player that's this. The same beat keeps the
 * notification right ("The TV isn't answering") and lets a silent TV go.
 */
class RemoteLockStop internal constructor(private val hub: RemoteHub, private val refresh: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val queued = AtomicBoolean(false)
    private var ticking = false

    private val onLock: (LockCause) -> Unit = { hub.phoneLocked() }
    private val onChange: () -> Unit = { if (queued.compareAndSet(false, true)) main.post { queued.set(false); changed() } }
    private val beat = object : Runnable {
        override fun run() {
            hub.tick()
            refresh()
            if (hub.live().isEmpty()) ticking = false else main.postDelayed(this, TICK_MS)
        }
    }

    fun start() {
        Privacy.lockHooks.addIfAbsent(onLock)
        hub.listeners.addIfAbsent(onChange)
    }

    fun stop() {
        Privacy.lockHooks -= onLock
        hub.listeners -= onChange
        main.removeCallbacks(beat)
        ticking = false
    }

    private fun changed() {
        // Put back first, if something emptied the hooks: nothing private plays without it.
        Privacy.lockHooks.addIfAbsent(onLock)
        refresh()
        if (!ticking && hub.live().isNotEmpty()) { ticking = true; main.postDelayed(beat, TICK_MS) }
    }

    companion object {
        const val TICK_MS = 2_000L

        /** Follows the phone's [hub] for as long as the app runs, and keeps its notifications. */
        fun follow(app: Context, hub: RemoteHub): RemoteLockStop = RemoteLockStop(hub) { RemoteNotification.update(app, hub) }.also { it.start() }
    }
}
