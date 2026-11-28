package app.videobrowser.player.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.widget.RemoteViews
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.player.PlayerActivity
import java.util.concurrent.Executors

/**
 * 🧩 Continue watching on the home screen: up to three videos left part way, the most recent first,
 * each with its picture and the time left; a tap carries on. Never a private video, nor one in a
 * folder left out of the library; it's redrawn as soon as one is hidden.
 */
class ContinueWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context)

    companion object {
        private const val MAX = 3
        private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-widget").apply { isDaemon = true } }
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private val rows = intArrayOf(R.id.widget_item1, R.id.widget_item2, R.id.widget_item3)
        private val thumbs = intArrayOf(R.id.widget_thumb1, R.id.widget_thumb2, R.id.widget_thumb3)
        private val names = intArrayOf(R.id.widget_name1, R.id.widget_name2, R.id.widget_name3)
        private val lefts = intArrayOf(R.id.widget_left1, R.id.widget_left2, R.id.widget_left3)
        private val bars = intArrayOf(R.id.widget_bar1, R.id.widget_bar2, R.id.widget_bar3)

        /** What it shows: started and not finished, most recent first; nothing private, nothing in a folder left out. */
        fun picks(): List<VideoRecord> {
            val hidden = Prefs.hiddenFolders
            return Store.all(private = false).filter { r ->
                val d = maxOf(r.ref.durationMs, 0)
                r.last > 0 && r.pos >= ShelfMath.MIN_POS_MS && (d <= 0 || ShelfMath.unfinished(r.pos, d)) &&
                    !r.ref.uri.startsWith("android.resource:") && !(r.ref.folder.isNotEmpty() && r.ref.folder in hidden) && !Store.isPrivateNow(r.ref)
            }.sortedByDescending { it.last }.take(MAX)
        }

        private fun ids(app: Context): IntArray =
            AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, ContinueWidget::class.java))

        /** Draws every Continue watching widget again (nothing to do if there's none). Pictures come a moment later. */
        fun update(context: Context) {
            val app = context.applicationContext
            val ids = runCatching { ids(app) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            Prefs.init(app)
            Store.init(app)
            val picks = picks()
            val manager = AppWidgetManager.getInstance(app)
            manager.updateAppWidget(ids, views(app, picks, null))
            if (picks.isEmpty()) return
            val keys = picks.map { it.ref.key }
            io.execute {
                val pictures = picks.map { r -> runCatching { ThumbLoader.small(app, r.ref) }.getOrNull() }
                main.post {
                    // Only if it would still show the same videos: one hidden meanwhile mustn't come back.
                    if (picks().map { it.ref.key } == keys) manager.updateAppWidget(ids(app), views(app, picks, pictures))
                }
            }
        }

        /** How the widget opens a screen (so it's never taken for another app's "open with"). */
        const val ACTION = "app.videobrowser.player.WIDGET"

        /** The address of row [i] (-1: the title), only so each PendingIntent is the widget's own. */
        private fun row(i: Int): android.net.Uri = android.net.Uri.fromParts("vbplayer-widget", if (i < 0) "title" else "row$i", null)

        internal fun views(app: Context, picks: List<VideoRecord>, pictures: List<Bitmap?>?): RemoteViews =
            RemoteViews(app.packageName, R.layout.widget_continue).apply {
                setOnClickPendingIntent(R.id.widget_title, PendingIntent.getActivity(app, 0,
                    Intent(app, MainActivity::class.java).setAction(ACTION).setData(row(-1)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                setViewVisibility(R.id.widget_empty, if (picks.isEmpty()) View.VISIBLE else View.GONE)
                for (i in 0 until MAX) {
                    val r = picks.getOrNull(i)
                    setViewVisibility(rows[i], if (r != null) View.VISIBLE else View.GONE)
                    if (r == null) { setImageViewResource(thumbs[i], android.R.color.transparent); continue }
                    val d = r.ref.durationMs
                    setTextViewText(names[i], r.ref.name.substringBeforeLast('.'))
                    setTextViewText(lefts[i], ShelfMath.left(r.pos, d))
                    setProgressBar(bars[i], 1000, ShelfMath.share(r.pos, d), false)
                    // Android keeps the views a widget showed before: with no picture for this row yet
                    // (or none to be had), the last one is cleared, so a video hidden since can't linger.
                    val picture = pictures?.getOrNull(i)
                    if (picture != null) setImageViewBitmap(thumbs[i], picture) else setImageViewResource(thumbs[i], android.R.color.transparent)
                    // Its own action and address: a PendingIntent is told apart by those, not by what it
                    // carries, so no notification or other screen's PendingIntent can take this one over.
                    val play = PlayerActivity.intent(app, listOf(r.ref)).setAction(ACTION).setData(row(i)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    setOnClickPendingIntent(rows[i], PendingIntent.getActivity(app, i + 1, play, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                }
            }
    }
}
