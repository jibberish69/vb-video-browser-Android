package app.videobrowser.player.player

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * 🎧 Keeps the sound of the video playing when the player is left (⚙ Keep playing the sound),
 * as a media playback service: Android shows its controls in the notification and on the lock
 * screen, and headphones, Bluetooth and the like reach it. The session itself belongs to the
 * player screen, which makes it, switches it to the video with sound, and releases it.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        BackgroundSound.session?.let { addSession(it) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = BackgroundSound.session

    /** VB Player swiped away from the recent apps: its sound stops with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        pauseAllPlayersAndStopSelf()
    }
}

/** 🎧 The player screen's media session, while there is one (only one player screen plays in the background). */
object BackgroundSound {
    var session: MediaSession? = null
}
