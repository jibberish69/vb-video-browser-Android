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

    /**
     * Started again by a player screen with a session of its own (another player screen, say):
     * that session is the one the notification and headset reach now; the one before goes.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = BackgroundSound.session
        for (s in sessions) if (s !== current) removeSession(s)
        if (current != null && current !in sessions) addSession(current)
        return super.onStartCommand(intent, flags, startId)
    }

    /** VB Player swiped away from the recent apps: its sound stops with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        pauseAllPlayersAndStopSelf()
    }
}

/** 🎧 The player screen's media session, while there is one (only one player screen plays in the background). */
object BackgroundSound {
    var session: MediaSession? = null
}
