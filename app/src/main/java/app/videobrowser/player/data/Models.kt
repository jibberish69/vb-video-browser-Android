package app.videobrowser.player.data

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.Locale

/** One video: a file on the phone (content://) or a link from Video Browser on the PC (http://). */
@Parcelize
data class VideoRef(
    val uri: String,
    val name: String,
    val size: Long = -1,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val folder: String = "",
    val modified: Long = 0,
    val mediaId: Long = -1,
) : Parcelable {
    /** Saved data follows the file by name and size, so it survives the file being moved. */
    val key: String get() = keyOf(name, size)
    val isRemote: Boolean get() = uri.startsWith("http://") || uri.startsWith("https://")

    companion object {
        fun keyOf(name: String, size: Long) = name.lowercase(Locale.ROOT) + "|" + size
    }
}

/** A saved zoom: scale, and the picture point at the centre of the view as shares (0..1). */
data class Zoom(val s: Float, val x: Float, val y: Float) {
    val isZoomed: Boolean get() = s > 1.001f
}

/** A saved clip (an A–B loop), times in milliseconds. */
data class Clip(
    val id: String,
    val start: Long,
    val end: Long,
    val repeat: Int = 1,
    val rating: Int = 0,
    val zoom: Zoom? = null,
    val on: Boolean = true,
    val created: Long = System.currentTimeMillis(),
) {
    val length: Long get() = end - start
}

data class ClipRef(val video: VideoRef, val clip: Clip)

/** Everything remembered about one video. */
class VideoRecord(
    var ref: VideoRef,
    var pos: Long = 0,
    var last: Long = 0,
    var views: Int = 0,
    var fav: Boolean = false,
    var playMs: Long = 0,
    val clips: MutableList<Clip> = mutableListOf(),
    /** Opening this video plays its clips in a loop (set by "Loop the clips", cleared by playing it normally). */
    var loopClips: Boolean = false,
)
