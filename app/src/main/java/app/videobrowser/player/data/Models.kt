package app.videobrowser.player.data

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.Locale

/**
 * One video: a file on the phone (content:// or file://), a link from Video Browser on the PC
 * (http://), or a video whose file is kept only on the PC ([isStored], docs/ROADMAP-5.md §13.5).
 */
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

    /** 🖥 Its file is only on the store PC: it has a name, a size and everything saved for it, but no file here. */
    val isStored: Boolean get() = uri.startsWith(STORED_SCHEME)

    /** The stored file's id (hex), or null: not a stored video, or an address that names no file. */
    val storedId: String? get() = if (isStored) uri.substring(STORED_SCHEME.length).takeIf(::isStoredId) else null

    /** A file on this phone: what can be scanned, cut, renamed, sent or deleted here. */
    val onPhone: Boolean get() = !isRemote && !isStored

    /**
     * This video as it is once its file is only on the PC, as [fileId] there: the same name and size
     * (so the same [key]), length and picture size; only its address changes.
     */
    fun asStored(fileId: String): VideoRef {
        require(isStoredId(fileId)) { "not a file id" }
        return copy(uri = STORED_SCHEME + fileId, mediaId = -1)
    }

    companion object {
        /** `vbstore:<fileId hex>`: the address of a video kept only on the PC. */
        const val STORED_SCHEME = "vbstore:"

        /** Lower-case hex only: it also names files, so nothing else may ever pass. */
        fun isStoredId(id: String) = id.length in 16..64 && id.all { it in '0'..'9' || it in 'a'..'f' }

        fun keyOf(name: String, size: Long) = name.lowercase(Locale.ROOT) + "|" + size
    }
}

/** A saved zoom: scale, and the picture point at the centre of the view as shares (0..1). */
@Parcelize
data class Zoom(val s: Float, val x: Float, val y: Float) : Parcelable {
    val isZoomed: Boolean get() = s > 1.001f
}

/**
 * 🖼 How a video's picture is shown: its [shape] forced ("16:9", "4:3", "21:9", "1:1", "stretch"
 * to fill the tile, or "" as filmed), [turn]ed clockwise by quarter turns, and [mirror]ed left to
 * right. Remembered per video (for one filmed sideways without saying so, say).
 */
data class Look(val shape: String = "", val turn: Int = 0, val mirror: Boolean = false) {
    val isPlain: Boolean get() = shape.isEmpty() && turn % 360 == 0 && !mirror
    /** Turned sideways (a quarter or three quarters of a turn). */
    val sideways: Boolean get() = (turn / 90) % 2 != 0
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
    /** ✏ A name given to it (empty: it's shown by its times). */
    val name: String = "",
    /** 🏷 Tags ("goals", "funny"): lower case, without the #. */
    val tags: List<String> = emptyList(),
    /** ▦ Taken off the clip wall by the owner (it's still a saved clip, and still loops with its video). */
    val offWall: Boolean = false,
) {
    val length: Long get() = end - start
}

data class ClipRef(val video: VideoRef, val clip: Clip)

/**
 * One part of an edit: a stretch of a video (times in the video, in milliseconds), played at
 * [speed] and framed by [zoom] (the whole picture when null).
 */
@Parcelize
data class EditPart(
    val video: VideoRef,
    val start: Long,
    val end: Long,
    val speed: Float = 1f,
    val zoom: Zoom? = null,
    /** 🔊 How loud this part is: 1 as it is, 0 silent, up to 2 (twice as loud). */
    val volume: Float = 1f,
    /** Optional captions anchored to source moments, repeated with this part. */
    val clipCaptions: List<ClipCaption> = emptyList(),
) : Parcelable {
    val length: Long get() = end - start
}

/** Source milliseconds; never rewritten when a part moves, repeats, trims or changes speed. */
@Parcelize
data class ClipCaption(
    val id: String,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val text: String,
) : Parcelable

data class TimedCaption(val startMs: Long, val endMs: Long, val text: String)

data class TimelineLayers(
    val title: String = "",
    val captions: List<TimedCaption> = emptyList(),
    val music: String = "",
    val musicVolume: Float = 0.3f,
) {
    val active: Boolean get() = title.isNotBlank() || captions.isNotEmpty() || music.isNotEmpty()
}

/**
 * 🎬 An edit: parts of one or more videos played one after another as one video, with the
 * boring stretches left out. Nothing is copied: it plays from the videos themselves, and it
 * can be exported as a new video file. It is private when any of its videos is.
 */
data class Edit(
    val id: String,
    val name: String,
    val parts: List<EditPart>,
    /** Starts again at the first part after the last (off: stops at the end). */
    val loop: Boolean = true,
    val created: Long = System.currentTimeMillis(),
    val updated: Long = created,
    /** 🌗 How long each change from one part to the next fades through black (0: a straight cut). */
    val fadeMs: Long = 0,
    /** 🔀 Parts blend one into the next over [fadeMs] instead (in the saved video; a fade while playing). */
    val blend: Boolean = false,
    val layers: TimelineLayers = TimelineLayers(),
) {
    val hasClipCaptions: Boolean get() = parts.any { it.clipCaptions.isNotEmpty() }
    /** Whole-edit capability checks must include captions owned by individual parts. */
    val hasLayers: Boolean get() = layers.active || hasClipCaptions
}

/** Everything remembered about one video. */
class VideoRecord(
    var ref: VideoRef,
    var pos: Long = 0,
    var last: Long = 0,
    var views: Int = 0,
    var fav: Boolean = false,
    var playMs: Long = 0,
    /** When the video itself (not a clip loop or an edit of it) was last played to its end; 0: never. */
    var done: Long = 0,
    /**
     * ⏱ The longest length the player played it at (ms; 0: not measured). Kept apart from the
     * listed length so a move of the same bytes (renamed, into or out of the vault) keeps it after a
     * restart, when the new place lists it a little short again.
     */
    var played: Long = 0,
    /** ⏱ The speed chosen for it (1: normal), to open at again; 0: none chosen, so the usual starting speed. */
    var speed: Float = 0f,
    /** 🏷 The video's own tags (its clips have theirs). */
    var tags: List<String> = emptyList(),
    /** 🧾 What was done to the file, newest last: "when|what" (trimmed, cut, turned, shrunk, renamed). */
    val log: MutableList<String> = mutableListOf(),
    val clips: MutableList<Clip> = mutableListOf(),
    /** Opening this video plays its clips in a loop (set by "Loop the clips", cleared by playing it normally). */
    var loopClips: Boolean = false,
    /**
     * 💬 Subtitles chosen for this video: a subtitle file's address, [SUBS_OFF] for none at all,
     * [SUBS_TRACK] and a number for one of the video's own tracks (1 = first), or empty for the
     * player's own choice from the video's tracks.
     */
    var subs: String = "",
    /** How far the subtitle file is moved (ms; more = later). */
    var subsShiftMs: Long = 0,
    /** 🖼 How its picture is shown. */
    var look: Look = Look(),
    /** 🔈 The sound track chosen for it: its place among the video's sound tracks (1 = first), or 0 for the player's own choice. */
    var sound: Int = 0,
    /** 📍 Moments marked in it (ms), in time order. */
    val marks: MutableList<Long> = mutableListOf(),
    var vaultFolder: String = "",
    /** ✂ Stretches marked to take out of it (ms), kept until they're applied or taken back. */
    val removals: MutableList<LongRange> = mutableListOf(),
) {
    companion object {
        const val SUBS_OFF = "off"
        const val SUBS_TRACK = "track:"
    }
}

/**
 * 📃 A playlist: videos to play one after another, whole, in this order. It is private when it
 * was made in the private area or when any of its videos is (then it shows only there).
 */
data class Playlist(
    val id: String,
    val name: String,
    val videos: List<VideoRef>,
    val private: Boolean = false,
    val created: Long = System.currentTimeMillis(),
    val updated: Long = created,
)
