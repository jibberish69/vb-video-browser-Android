package app.videobrowser.player

import android.content.Context
import app.videobrowser.player.data.StoredMedia
import app.videobrowser.player.data.StoredSource
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.VideoRef
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 🖥 A stand-in for the store PC: files by id, and what was asked of it. */
class StoredStub(private val files: Map<String, ByteArray>) : StoredSource {
    class Ask(val fileId: String, val private: Boolean)
    val asks = CopyOnWriteArrayList<Ask>()
    val open = AtomicInteger()
    val bytes = AtomicLong()
    /** The PC can't be reached. */
    @Volatile var away = false

    override fun open(fileId: String, private: Boolean): StoredMedia {
        asks += Ask(fileId, private)
        val data = files[fileId]?.takeIf { !away } ?: throw StoredUnavailable()
        open.incrementAndGet()
        return object : StoredMedia {
            override val size = data.size.toLong()
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= data.size) return -1
                // Short reads, as a network gives.
                val n = minOf(length, data.size - position.toInt(), 7_001)
                System.arraycopy(data, position.toInt(), buffer, offset, n)
                bytes.addAndGet(n.toLong())
                return n
            }
            override fun close() { open.decrementAndGet() }
        }
    }

    companion object {
        const val ID = "0123456789abcdef0123456789abcdef"
        const val ID2 = "fedcba9876543210fedcba9876543210"

        /** A real video's bytes (VB Player's practice one). */
        fun video(c: Context): ByteArray = c.resources.openRawResource(R.raw.practice).use { it.readBytes() }

        /** A public video on the phone, the size of [bytes]. */
        fun ref(bytes: ByteArray, name: String = "Lake trip.mp4") =
            VideoRef("content://media/external/video/media/41", name, bytes.size.toLong(), 8_000, 1280, 720, "Camera", 1_790_000_000_000, 41)
    }
}
