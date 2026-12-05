package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.videobrowser.player.R
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity

/**
 * 🏠 Hold VB Player's icon on the home screen: ▶ Continue (the last video left part way), ▦ Clip
 * wall and ✂ Clips. Continue is never a private video: with nothing to carry on, it's taken away,
 * and one pinned to the home screen is greyed out rather than left showing an old name.
 */
object Shortcuts {
    const val CONTINUE = "continue"
    private const val WALL = "wall"
    private const val CLIPS = "clips"
    /** How a shortcut opens a screen (so it's never taken for another app's "open with"). */
    const val ACTION = "app.videobrowser.player.SHORTCUT"
    /** ▶ Continue: the video's key (a shortcut carries plain values only; the library finds the video). */
    const val EXTRA_CONTINUE = "continueKey"

    /** ▶ Continue with no video named: what a pinned copy shows once there's nothing to carry on with. */
    private fun neutral(app: Context) = ShortcutInfoCompat.Builder(app, CONTINUE)
        .setShortLabel("Continue").setLongLabel("▶ Continue watching")
        .setIcon(IconCompat.createWithResource(app, R.drawable.ic_shortcut_play))
        .setIntent(Intent(app, MainActivity::class.java).setAction(ACTION))
        .setRank(0).build()

    fun update(context: Context) {
        val app = context.applicationContext
        runCatching {
            Prefs.init(app)
            val fixed = listOf(
                ShortcutInfoCompat.Builder(app, WALL)
                    .setShortLabel("Clip wall").setLongLabel("▦ Clip wall")
                    .setIcon(IconCompat.createWithResource(app, R.drawable.ic_shortcut_grid))
                    .setIntent(PlayerActivity.wallIntent(app, Prefs.clipMinStarsNow, "", inOrder = false).setAction(ACTION))
                    .setRank(1).build(),
                ShortcutInfoCompat.Builder(app, CLIPS)
                    .setShortLabel("Clips").setLongLabel("✂ My clips")
                    .setIcon(IconCompat.createWithResource(app, R.drawable.ic_shortcut_cut))
                    .setIntent(Intent(app, ClipsActivity::class.java).setAction(ACTION))
                    .setRank(2).build(),
            )
            val pick = ContinueWidget.picks().firstOrNull()
            if (pick == null) {
                // A copy pinned to the home screen stays there greyed out, so first its name goes:
                // a video hidden since must not be left showing on the home screen.
                ShortcutManagerCompat.updateShortcuts(app, listOf(neutral(app)))
                ShortcutManagerCompat.setDynamicShortcuts(app, fixed)
                ShortcutManagerCompat.disableShortcuts(app, listOf(CONTINUE), "Nothing to carry on with")
                return
            }
            val name = pick.ref.name.substringBeforeLast('.')
            val cont = ShortcutInfoCompat.Builder(app, CONTINUE)
                .setShortLabel(name.take(24)).setLongLabel("▶ Continue “${name.take(40)}”")
                .setIcon(IconCompat.createWithResource(app, R.drawable.ic_shortcut_play))
                .setIntent(Intent(app, MainActivity::class.java).setAction(ACTION).putExtra(EXTRA_CONTINUE, pick.ref.key))
                .setRank(0).build()
            ShortcutManagerCompat.enableShortcuts(app, listOf(cont))
            ShortcutManagerCompat.setDynamicShortcuts(app, listOf(cont) + fixed)
        }
    }

    /**
     * ▶ Continue tapped: the video it names, to play, if it's still there and not private (one
     * hidden since, its shortcut pinned before that, plays only in the private area).
     */
    fun continueFrom(intent: Intent?): VideoRef? {
        if (intent?.action != ACTION) return null
        val key = intent.getStringExtra(EXTRA_CONTINUE) ?: return null
        val r = Store.get(key)?.ref ?: return null
        return r.takeUnless { Store.isPrivateNow(it) }
    }
}
