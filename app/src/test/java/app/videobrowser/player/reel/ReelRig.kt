package app.videobrowser.player.reel

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Serves songs and videos by address, as Android's documents and gallery do. */
internal class Files : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(ReelRig.opening?.let { it(uri.toString()); null } ?: ReelRig.files[uri.toString()] ?: throw FileNotFoundException(), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(uri.lastPathSegment)) }
    override fun getType(uri: Uri) = "audio/x-wav"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** 🎵 What the reel tests share: a clean phone, a real song file, videos with clips, and work done off the main thread. */
internal object ReelRig {
    const val SONG = "content://reel.test/Summer%20hit.wav"
    val app: Application get() = ApplicationProvider.getApplicationContext()
    val files = HashMap<String, File>()
    /** What a provider does before it hands a file over: a cloud one downloads it, or never answers. */
    @Volatile var opening: ((String) -> Unit)? = null
    private var n = 0

    fun setUp() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        app.getSharedPreferences("night", 0).edit().clear().commit()
        reset()
        Store.init(app)
        File(app.filesDir, "beats").deleteRecursively()
        Robolectric.buildContentProvider(Files::class.java).create("reel.test")
        files.clear()
        opening = null
        files[SONG] = file("song", Sounds.wav(Sounds().drums(120.0, 40.0).samples))
        wifi(true)
        ReelTask.zone = { ZoneOffset.UTC }
    }

    /** On Wi-Fi, or on mobile data. */
    fun wifi(on: Boolean) {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val net = shadowOf(cm.getNetworkCapabilities(cm.activeNetwork)!!)
        if (on) net.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) else net.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun tearDown() = reset()

    private fun reset() {
        ReelTask.resetForTest(); PrivacyShift.resetForTest(); Taste.resetForTest(); Store.resetForTest(); Privacy.resetForTest()
    }

    fun file(name: String, bytes: ByteArray): File = File.createTempFile(name, ".bin", app.cacheDir).apply { writeBytes(bytes) }

    /** A video whose file is there, with one clip of [ms] and [stars]. */
    fun video(name: String, at: Long, stars: Int = 5, ms: Long = 6_000, private: Boolean = false, uri: String = "content://reel.test/$name"): VideoRef {
        val v = VideoRef(uri, name, 1_000L + n++, 60_000, folder = "Camera")
        files[uri] = file("video", ByteArray(4))
        if (private) Store.setPrivate(listOf(v), true)
        Store.addClip(v, Clip("", 10_000, 10_000 + ms, rating = stars, created = at))
        return v
    }

    fun ms(t: LocalDateTime) = t.toInstant(ZoneOffset.UTC).toEpochMilli()
    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** [f] on another thread, the main one free to answer. */
    fun <T> off(f: () -> T): T {
        var out: Result<T>? = null
        val t = Thread { out = runCatching(f) }.apply { start() }
        val end = System.nanoTime() + 30_000_000_000
        while (t.isAlive) { idle(); Thread.sleep(2); check(System.nanoTime() < end) { "never ended" } }
        idle()
        return out!!.getOrThrow()
    }
}
