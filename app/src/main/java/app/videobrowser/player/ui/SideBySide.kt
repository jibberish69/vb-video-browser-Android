package app.videobrowser.player.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import androidx.window.embedding.ActivityEmbeddingController
import androidx.window.embedding.EmbeddingAspectRatio
import androidx.window.embedding.RuleController
import androidx.window.embedding.SplitAttributes
import androidx.window.embedding.SplitController
import androidx.window.embedding.SplitPairFilter
import androidx.window.embedding.SplitPairRule
import androidx.window.embedding.SplitRule
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.player.PlayerActivity

/**
 * 📱 Side by side: on a tablet, or a phone held sideways, a video picked in the library (or the
 * private area) plays on the right while the list stays on the left, so the next one is a tap away.
 * Android's own activity embedding does the layout; ⚙ turns it off. Back closes the player and the
 * list fills the screen again; closing the list closes the player beside it.
 */
object SideBySide {
    /** Narrower than this (in dp), or turned off: the player covers the whole screen as before. */
    const val MIN_WIDTH_DP = 600

    /** The list's share of the width; the player gets the rest. */
    const val LIST_SHARE = 0.4f

    /** Sets Android's rules from ⚙ (at start, and when the setting changes). */
    fun apply(context: Context) {
        val rules = RuleController.getInstance(context)
        if (!Prefs.sideBySide) {
            rules.clearRules()
            return
        }
        val player = ComponentName(context, PlayerActivity::class.java)
        val filters = setOf(
            SplitPairFilter(ComponentName(context, MainActivity::class.java), player, null),
            SplitPairFilter(ComponentName(context, PrivateActivity::class.java), player, null),
        )
        val rule = SplitPairRule.Builder(filters)
            .setMinWidthDp(MIN_WIDTH_DP)
            // A phone held sideways counts (its shortest side is narrow), and so does a tablet upright.
            .setMinSmallestWidthDp(0)
            .setMaxAspectRatioInPortrait(EmbeddingAspectRatio.ALWAYS_ALLOW)
            .setMaxAspectRatioInLandscape(EmbeddingAspectRatio.ALWAYS_ALLOW)
            .setDefaultSplitAttributes(SplitAttributes.Builder().setSplitType(SplitAttributes.SplitType.ratio(LIST_SHARE)).build())
            // Another video picked: it takes the old one's place on the right.
            .setClearTop(true)
            .setFinishPrimaryWithSecondary(SplitRule.FinishBehavior.NEVER)
            .setFinishSecondaryWithPrimary(SplitRule.FinishBehavior.ALWAYS)
            .setTag("vb:list+player")
            .build()
        rules.setRules(setOf(rule))
    }

    /** Whether this phone can show two screens side by side at all. */
    fun supported(context: Context): Boolean =
        runCatching { SplitController.getInstance(context).splitSupportStatus == SplitController.SplitSupportStatus.SPLIT_AVAILABLE }.getOrDefault(false)

    /** Whether [activity] is sharing the screen right now (the player then leaves the screen's turn alone). */
    fun isBeside(activity: Activity): Boolean =
        runCatching { ActivityEmbeddingController.getInstance(activity).isActivityEmbedded(activity) }.getOrDefault(false)
}
