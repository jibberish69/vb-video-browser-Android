package app.videobrowser.player.offload

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.player.BackgroundSound
import app.videobrowser.player.remote.RemoteHub
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 🎬 Is a video being used now? Asked just before its file goes. Screens aren't asked which video they
 * have: any that could have one open (all but [CALM]) counts, so a new screen is safe without a line here.
 */
internal object OffloadInUse {
    /** Screens that hold no video open and change none. */
    private val CALM = setOf("MainActivity", "SettingsActivity", "FreeUpActivity", "BackupActivity", "PrivateActivity", "CleanupActivity", "TrashActivity", "StatsActivity", "UpdateActivity", "DroneSettingsActivity", "CacheCopiesActivity")

    private val open = CopyOnWriteArrayList<WeakReference<Activity>>()
    @Volatile private var watching = false

    /** From the app's start on: until then nothing can be said to be unused. */
    fun start(app: Application) { if (!watching) { app.registerActivityLifecycleCallbacks(watch); watching = true } }

    private val watch = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, state: Bundle?) { if (a.javaClass.simpleName !in CALM) open += WeakReference(a) }
        override fun onActivityDestroyed(a: Activity) { open.removeAll { it.get().let { x -> x == null || x === a } } }
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
    }

    /** What uses [ref], in words for the owner, or null. */
    fun by(ref: VideoRef): String? {
        if (!watching || open.any { it.get() != null }) return "a video or an edit is still open. Close it first"
        if (BackgroundSound.session != null) return "a video is still playing. Stop it first"
        if (RemoteHub.current?.live()?.isNotEmpty() == true) return "a video is playing on your TV. Stop it first"
        val same = { v: VideoRef? -> v != null && (v.uri == ref.uri || v.key == ref.key) }
        val busy = runCatching {
            (listOfNotNull(Exports.current) + Exports.waitingJobs()).any { j -> same(j.original) || Exports.partsOf(j).let { p -> p.isEmpty() || p.any { same(it.video) } } } ||
                Exports.pendingReplace.any { same(it.original) || same(it.video) } || Exports.takeName[ref.key] != null || Exports.takeName.values.any { same(it.first) }
            // Changed while it was read: something is going on.
        }.getOrDefault(true)
        return if (busy) "it is being saved from. Wait until that is done" else null
    }

    internal fun resetForTest(app: Application) { app.unregisterActivityLifecycleCallbacks(watch); watching = false; open.clear() }
}
