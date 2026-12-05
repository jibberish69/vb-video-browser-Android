package app.videobrowser.player.player

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import androidx.annotation.RequiresApi

/** 🌙 Night sound: Android's dynamics effect on a tile's sound session, set as [NightMath] says. */
object NightSound {
    @RequiresApi(28)
    fun make(session: Int): AudioEffect {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
            false, 0, // no EQ before
            true, 1, // one compressor band, over everything
            false, 0, // no EQ after
            true, // a limiter
        ).build()
        val band = DynamicsProcessing.MbcBand(true, 20_000f, NightMath.ATTACK_MS, NightMath.RELEASE_MS, NightMath.RATIO, NightMath.THRESHOLD_DB, 0f, -90f, 1f, 0f, NightMath.MAKEUP_DB)
        cfg.setMbcBandAllChannelsTo(0, band)
        cfg.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, NightMath.LIMIT_DB, 0f))
        return DynamicsProcessing(0, session, cfg)
    }
}
