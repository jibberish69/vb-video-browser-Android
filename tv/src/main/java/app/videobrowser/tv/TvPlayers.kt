package app.videobrowser.tv

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * ▶ ExoPlayers that read only from the paired phone ([PhoneDataSource]), with no cache of any kind.
 * 🔒 An [isPrivate] one's sound can't be recorded by other apps (a screen recorder's playback
 * capture): `FLAG_SECURE` blacks out only the picture.
 */
object TvPlayers {
    @OptIn(UnstableApi::class)
    fun make(context: Context, link: PhoneLink, isPrivate: Boolean = false): ExoPlayer {
        val p = ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(PhoneDataSource.Factory(link)))
            .build()
        if (isPrivate) p.setAudioAttributes(NO_CAPTURE, false)
        return p
    }

    /** Media sound, as the default, but no other app may capture it. */
    val NO_CAPTURE: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_NONE)
        .build()

    /** [mid] from [start] to [end] ms (either -1: the whole video). */
    fun item(mid: String, start: Long = -1, end: Long = -1): MediaItem {
        val b = MediaItem.Builder().setUri(PhoneDataSource.uriOf(mid))
        if (start >= 0 || end > 0) {
            val clip = MediaItem.ClippingConfiguration.Builder()
            if (start > 0) clip.setStartPositionMs(start)
            if (end > 0) clip.setEndPositionMs(end)
            b.setClippingConfiguration(clip.build())
        }
        return b.build()
    }
}
