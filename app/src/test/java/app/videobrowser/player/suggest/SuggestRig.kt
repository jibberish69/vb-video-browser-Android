package app.videobrowser.player.suggest

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.catalog.Catalog
import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.robolectric.Shadows.shadowOf

/** ✨ What the suggestion tests share: a clean phone, videos, ratings, and a run off the main thread as the night job does it. */
internal object SuggestRig {
    val app: Application get() = ApplicationProvider.getApplicationContext()

    fun video(n: Int, ms: Long = 60_000, name: String = "video$n.mp4") =
        VideoRef("content://media/external/video/media/$n", name, 1_000L * n, ms, modified = System.currentTimeMillis() - n * 60_000L, mediaId = n.toLong())

    /** One of its own, so the gate's ratings add no clip to the videos under test. */
    private val rated = video(900, name = "rated.mp4")

    fun setUp(openGate: Boolean = true) {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        SuggestStep.resetForTest()
        PrivacyShift.resetForTest()
        Store.resetForTest()
        Store.init(app)
        Taste.resetForTest()
        Inbox.resetForTest()
        VaultInbox.resetForTest()
        if (openGate) rate(rated, 5)
    }

    fun tearDown() {
        SuggestTask.resetForTest()
        VaultSuggestTask.resetForTest()
        SuggestStep.resetForTest()
        PrivacyShift.resetForTest()
        SceneFinder.resetForTest()
        Inbox.resetForTest()
        VaultInbox.resetForTest()
        Taste.resetForTest()
        Store.resetForTest()
        Privacy.resetForTest()
    }

    fun rate(v: VideoRef, clips: Int, stars: Int = 5) = repeat(clips) { Store.addClip(v, it * 5_000L, it * 5_000L + 4_000, 1, stars, null) }

    fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        PrivacyShift.awaitIdle()
        Inbox.awaitForTest()
        VaultInbox.awaitForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs the task on another thread, the main one free to answer. */
    fun run(task: SuggestLook = SuggestTask, stop: () -> Boolean = { false }): Boolean {
        var out: Result<Boolean>? = null
        val t = Thread { out = runCatching { task.run(app, stop) } }.apply { start() }
        val end = System.nanoTime() + 20_000_000_000
        while (t.isAlive) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
            check(System.nanoTime() < end) { "the task never ended" }
        }
        return out!!.getOrThrow()
    }

    /** As if 🔎 looked through [v]: the action from [from] to [to], faces elsewhere. */
    fun looked(v: VideoRef, from: Long, to: Long) = Catalog.save(app, v.key, List((v.durationMs / 1000).toInt()) {
        val at = it * 1000L
        if (at in from until to) CatalogMath.Look(at, 0.9f, 0f, 0f, false) else CatalogMath.Look(at, 0f, 0f, 0f, true)
    })
}
