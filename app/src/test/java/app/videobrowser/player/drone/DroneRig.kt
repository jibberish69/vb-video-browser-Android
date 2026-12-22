package app.videobrowser.player.drone

import android.net.Uri
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.suggest.SuggestRig
import app.videobrowser.player.suggest.SuggestStep
import org.robolectric.Shadows.shadowOf
import java.io.File

/** 🛩 A phone with drone videos and a picked folder (both plain files here), drone features on. */
internal object DroneRig {
    val app get() = SuggestRig.app
    var videos: List<VideoRef> = emptyList()
    private val root get() = File(app.cacheDir, "drone-rig")
    val card get() = File(root, "card")

    val PUBLIC = Store.Viewer(private = false, decoy = false)
    val PRIVATE = Store.Viewer(private = true, decoy = false)
    val DECOY = Store.Viewer(private = true, decoy = true)

    private val wrap = object : DerivedKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun unwrap(wrapped: ByteArray) = wrap(wrapped)
    }

    fun setUp(gate: Boolean = true) {
        SuggestRig.setUp(gate)
        root.deleteRecursively(); card.mkdirs()
        File(app.filesDir, "flight").deleteRecursively()
        File(app.filesDir, "private-videos").deleteRecursively()
        app.getSharedPreferences("drone", 0).edit().clear().commit()
        DerivedKey.wrap = wrap
        DerivedKey.resetForTest()
        FlightStore.resetForTest()
        videos = emptyList()
        FlightTask.videos = { videos }
        FlightTask.allSeen = { true }
        DroneFiles.lister = { _, _ -> card.listFiles().orEmpty().map { DroneFiles.Item(Uri.fromFile(it), it.name, it.length(), it.lastModified()) } }
        DroneSiblings.gallery = { videos.filterNot { Store.isPrivate(it.key) } }
        DroneSiblings.remover = { _, u -> File(u.path!!).delete() }
        PrivacyShift.start(app)
        SuggestStep.start(app)
        FlightStore.start(app)
        DronePrefs.setOn(app, true)
        DronePrefs.setFolder(app, Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM"))
    }

    fun tearDown() {
        FlightTask.resetForTest(); DroneFiles.resetForTest(); DroneSiblings.resetForTest(); FlightStore.resetForTest()
        DerivedKey.wrap = DerivedKey.Keystore
        DerivedKey.resetForTest()
        SuggestRig.tearDown()
        root.deleteRecursively()
    }

    private var made = 0
    /** A video on the phone: a small MP4 that says it is [ms] long. */
    fun video(name: String, ms: Long = 90_000, bytes: ByteArray = DroneKit.mp4(durationMs = ms.toInt()), modified: Long = 1_000_000L * ++made): VideoRef {
        val f = File(File(root, "v${++made}").apply { mkdirs() }, name).apply { writeBytes(bytes) }
        return VideoRef(Uri.fromFile(f).toString(), name, f.length() * 1000 + made, ms, folder = "DJI", modified = modified, mediaId = made.toLong()).also { videos = videos + it }
    }

    /** The takeoff, a flight and the landing as an .SRT in the picked folder. */
    fun srt(name: String, seconds: Int = 90, text: String = whole(seconds)) = File(card, name).apply { writeText(text) }

    fun whole(seconds: Int): String { val s = DroneKit.whole(seconds); return DroneKit.srt(seconds * 1000L) { ms -> s[(ms / 500).toInt().coerceAtMost(s.lastIndex)].let { DroneKit.At(it.latDeg, it.lonDeg, it.heightM) } } }

    fun run(stop: () -> Boolean = { false }): Boolean = FlightTask.run(app, stop).also { settle() }
    fun settle() { repeat(3) { shadowOf(android.os.Looper.getMainLooper()).idle(); PrivacyShift.awaitIdle() } }
    fun hide(v: VideoRef) { Store.setPrivate(listOf(v), true); settle() }
    fun show(v: VideoRef) { Store.setPrivate(listOf(v), false); settle() }
    fun files(private: Boolean): List<String> = File(app.filesDir, if (private) "flight/priv" else "flight").listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(".") }.map { it.name }.sorted()
    fun unlock(decoy: Boolean = false) = Privacy.unlock(decoy)
}
