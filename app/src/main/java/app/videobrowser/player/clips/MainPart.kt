package app.videobrowser.player.clips

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.player.KeptMath
import app.videobrowser.player.player.MainBatch
import app.videobrowser.player.player.MainPartMath
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.color
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * ✂ A video's Main part: the clip named [ClipNames.MAIN] that says where the video really starts
 * and ends. One per video. Any thread.
 */
object MainPart {
    fun of(key: String): Clip? = Store.clips(key).firstOrNull { it.name == ClipNames.MAIN }

    /** Its times, or null when the video has none. */
    fun range(key: String): LongRange? = of(key)?.let { it.start..it.end }

    /** Sets it to [a]..[b], in place of one there was. */
    fun set(ref: VideoRef, a: Long, b: Long): Clip = Store.batch {
        Store.clips(ref.key).filter { it.name == ClipNames.MAIN }.forEach { Store.deleteClip(ref.key, it.id) }
        Store.addClip(ref, Clip(id = "", start = a, end = b, name = ClipNames.MAIN))
    }

    /** As [set], but never over one there is: false then (what works it out by itself uses this). */
    fun setIfNone(ref: VideoRef, r: LongRange): Boolean = Store.batch {
        if (of(ref.key) != null) false else { set(ref, r.first, r.last); true }
    }
}

/**
 * ✂ The clip tools' card that asks where a video really starts and ends: ✂ Trim the video, ✓ Clip
 * only, ▶ Preview, ✨ Suggest and Skip. The marks A and B it works with are the clip tools' own ([Host]).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MainPartCard(private val context: Context, private val activity: PlayerActivity, private val host: Host) {
    interface Host {
        val tile: VideoTile?
        var a: Long
        var b: Long
        /** A is the next mark to set. */
        fun aimAtA()
        /** A and B are set (says what to do if not). */
        fun ready(): Boolean
        fun lengthOf(t: VideoTile): Long
        fun paint()
        fun showMarks()
        fun zoomTo(r: LongRange?)
        fun previewCut()
        fun stopPreview()
        fun findScenes()
        /** The Main part changed: scenes shown are cut to it. */
        fun recutScenes(t: VideoTile, ref: VideoRef)
    }

    val box = LinearLayout(context)
    private val count: TextView = context.text("", 12f, R.color.muted)
    private lateinit var trimButton: View

    /** Asking for the video's main part (A and B start at its very start and end). */
    var asking = false
        private set
    /** ✨ Scenes are being found to place A and B by. */
    var suggesting = false
    /** A and B as they were before the card opened (Skip puts them back). */
    private var before: Pair<Long, Long> = -1L to -1L

    fun build() {
        box.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(context.color(R.color.surface))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(context.text("✂ Where does it really start and end?", 15f, R.color.text, bold = true), lp(0, WRAP, 1f))
                addView(context.iconButton(R.drawable.ic_help, "What Trim and Clip only do") { help() }.named("clip:mainHelp"))
            }, lp(MATCH, WRAP))
            // One line here; what ✂ Trim and ✓ Clip only do is behind ?.
            addView(context.text("Drag A past the intro and B to before the credits.", 13f, R.color.muted))
            trimButton = context.pill("✂ Trim the video", primary = true) { trim() }.named("clip:mainTrim")
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(trimButton, lp(0, WRAP, 1f).apply { marginEnd = dp(8) })
                addView(context.pill("✓ Clip only") { keep() }.named("clip:mainKeep"), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(context.pill("▶ Preview") { host.previewCut() }.apply { contentDescription = "Play the first and last seconds of what stays" }.named("clip:mainPreview"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                addView(context.pill("✨ Suggest") { suggest() }.named("clip:mainSuggest"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                addView(context.pill("Skip") { skip() }.named("clip:mainSkip"), lp(WRAP, WRAP))
            }, lp(MATCH, WRAP).apply { topMargin = dp(2) })
            addView(count, lp(MATCH, WRAP))
            named("clip:main")
        }
    }

    /**
     * ✂ A at the very start, B at the very end, and the question above them. Only when asked for
     * (⋮ in the clip tools, or videos picked in the library to go through): never by itself.
     * [keepMarks]: A–B already marked stays as the starting point.
     */
    fun ask(keepMarks: Boolean) {
        val t = host.tile ?: return
        // The player's length (the library's while the player doesn't know it yet).
        val d = t.duration().takeIf { it > 1_000 } ?: t.ref?.durationMs?.takeIf { it > 0 } ?: run {
            Toast.makeText(context, "Wait until the video has loaded", Toast.LENGTH_SHORT).show()
            return
        }
        host.showMarks()
        // ↩ What was marked before: Skip puts it back.
        if (!asking) before = host.a to host.b
        val marked = keepMarks && host.a >= 0 && host.b - host.a >= 200
        if (!marked) { host.a = 0; host.b = d }
        host.aimAtA()
        asking = true
        count.text = if (MainBatch.active) "Video ${MainBatch.total - MainBatch.left} of ${MainBatch.total}" else ""
        count.visibility = if (MainBatch.active) View.VISIBLE else View.GONE
        box.visibility = View.VISIBLE
        // A video on the PC can only be clipped, not changed.
        trimButton.visibility = if (t.ref?.onPhone == false) View.GONE else View.VISIBLE
        // ✨ Its scenes are known already: A and B start at the likely intro's end and credits' start.
        if (!marked) t.ref?.let { r -> SceneFinder.known(r.uri, d) }?.let { cuts ->
            val (sa, sb) = MainPartMath.suggest(cuts, d)
            host.a = sa; host.b = sb
        }
        host.zoomTo(null)
        host.paint()
    }

    fun close() {
        asking = false
        box.visibility = View.GONE
    }

    /** ? What ✂ Trim and ✓ Clip only do. */
    private fun help() {
        PrivacyDialogs.protect(AlertDialog.Builder(context)
            .setTitle("✂ Where does it really start and end?")
            .setMessage("Drag A past the intro and B to before the credits.\n\n✂ Trim the video really cuts the video file down to that and replaces the original.\n\n✓ Clip only keeps the file as it is and saves the clip “${ClipNames.MAIN}”.\n\nSkip goes back to the clip tools, with A and B as they were.")
            .setPositiveButton("OK", null).show(), context)
    }

    /** ✨ A after the intro and B before the credits, from the scene changes (found first if need be). */
    private fun suggest() {
        val t = host.tile ?: return
        val ref = t.ref ?: return
        val d = t.duration().takeIf { it > 1_000 } ?: ref.durationMs
        val cuts = SceneFinder.known(ref.uri, d)
        if (cuts != null) { apply(cuts, d); return }
        suggesting = true
        host.findScenes()
    }

    fun apply(cuts: List<Long>, d: Long) {
        suggesting = false
        val (sa, sb) = MainPartMath.suggest(cuts, d)
        host.a = sa; host.b = sb; host.aimAtA()
        Toast.makeText(context, if (sa == 0L && sb == d) "No clear intro or credits found: drag A and B yourself" else "✨ ${Format.dur(sa)}–${Format.dur(sb)}: check both ends, then ✓ Keep", Toast.LENGTH_LONG).show()
        host.tile?.player?.seekTo(sa)
        host.paint()
    }

    /**
     * ✂ The video file itself is cut down to A–B and takes the original's place (which waits in 🗑
     * Recently deleted where Android has one). Asked about once; always for a video that would be gone for good.
     */
    private fun trim() {
        val t = host.tile ?: return
        val ref = t.ref ?: return
        if (!host.ready()) return
        if (KeptMath.whole(host.a, host.b, host.lengthOf(t))) {
            Toast.makeText(context, "A and B are the whole video: nothing to trim. Drag them in first, or Skip.", Toast.LENGTH_LONG).show()
            return
        }
        val recoverable = Trash.supported() && ref.uri.startsWith("content://media/") && !Store.isPrivate(ref.key)
        if (Prefs.trimExplained && recoverable) { keep(file = true); return }
        AlertDialog.Builder(context)
            .setTitle("✂ Trim the video to ${Format.dur(host.a)}–${Format.dur(host.b)}?")
            .setMessage("A new file of just that part is made (copied as it is: quick, and exactly as good), and it takes the original's place. Clips and marks inside it go with it. " +
                if (recoverable) "The full video waits 30 days in 🗑 Recently deleted (⋮ in the library) in case you want it back. You won't be asked again."
                else "The full video is then deleted for good: it can't be brought back.")
            .setPositiveButton("✂ Trim") { _, _ -> if (recoverable) Prefs.trimExplained = true; keep(file = true) }
            .setNeutralButton("✓ Clip only") { _, _ -> keep() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** ✓ Kept as the "Main part" clip; the strip closes up on it, for the scenes and clips inside it. [file]: and the file is really cut down to it. */
    private fun keep(file: Boolean = false) {
        val t = host.tile ?: return
        val ref = t.ref ?: return
        if (!host.ready()) return
        if (file) activity.trimAndReplace(ref, host.a, host.b)
        // One Main part per video: a new one takes the old one's place.
        val c = MainPart.set(ref, host.a, host.b)
        close()
        if (MainBatch.active) { clearMarks(); activity.nextInMainBatch(t); return }
        if (!file) Toast.makeText(context, "✓ ${ClipNames.MAIN}: ${Format.dur(c.start)}–${Format.dur(c.end)}. Now mark clips inside it, or 🎬 Find scenes.", Toast.LENGTH_LONG).show()
        host.zoomTo(c.start..c.end)
        clearMarks()
        t.player.seekTo(c.start)
        // Scenes found before this: cut again to the part just kept, so none is saved from outside it.
        host.recutScenes(t, ref)
        host.paint()
    }

    private fun clearMarks() { host.a = -1; host.b = -1; host.aimAtA() }

    /** Not for this video: on to the next one picked, or back to the clip tools. */
    private fun skip() {
        close()
        host.aimAtA()
        val t = host.tile
        if (MainBatch.active && t != null) { clearMarks(); activity.nextInMainBatch(t); return }
        // Back to the clip tools with A and B as they were before the card (nothing marked: nothing).
        host.stopPreview()
        host.a = before.first; host.b = before.second
        host.paint()
    }
}
