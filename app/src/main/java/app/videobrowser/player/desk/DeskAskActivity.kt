package app.videobrowser.player.desk

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.ui.PinDialogs
import app.videobrowser.player.ui.ThumbLoader
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.ui.VideoActions
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.text

/**
 * 🙋 A PC asks to delete, move or rename videos ([DeskAsks]): which ones, what will happen, and yes or
 * no. Yes runs the phone's own code for it, with Android's own questions. Like the private area's
 * request ([DeskConfirmActivity]) it's never over the lock screen, in the recent apps or in a
 * screenshot, and a tap through another app's window is no answer. Private videos are named only
 * while the private area is open on the phone itself.
 */
class DeskAskActivity : VBActivity() {
    private lateinit var list: LinearLayout
    private var ask: DeskAsks.Ask? = null
    private var said: String? = null
    /** Dealt with so far, by address. */
    private val dealt = HashSet<String>()
    private val actions = VideoActions(this, onVaultChanged = { refs -> dealt(refs) }) { gone -> dealt(gone) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) runCatching { window.setHideOverlayWindows(true) }
        Prefs.init(this)
        Store.init(this)
        ask = DeskAsks.shared.live(intent.getStringExtra(EXTRA_ID))
        actions.onRenamed = { from, _ -> dealt(listOf(from)) }
        actions.onSettled = { settled() }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(24)) }
        val root = ScrollView(this).apply { setBackgroundColor(color(R.color.bg)); isFillViewport = true; addView(list) }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        paint()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // (Not while one is being done here: the PC can't ask for another then.)
        if (ask?.state == DeskAsks.State.WORKING) return
        setIntent(intent)
        ask = DeskAsks.shared.live(intent.getStringExtra(EXTRA_ID))
        dealt.clear()
        said = null
        paint()
    }

    override fun onDestroy() {
        // Left while it was being done: what is done by now. (A move into the vault goes on, and the library finishes it.)
        if (isFinishing) ask?.takeIf { it.state == DeskAsks.State.WORKING }?.let { report(it, true) }
        super.onDestroy()
    }

    private fun dealt(refs: List<VideoRef>) {
        val a = ask ?: return
        val mine = a.items.mapTo(HashSet()) { it.ref.uri }
        refs.forEach { if (it.uri in mine) dealt += it.uri }
        report(a, false)
    }

    /** What the PC is told: a rename may have been partly made before it had to ask. */
    private fun report(a: DeskAsks.Ask, finished: Boolean) {
        val before = a.total - a.items.size - failedBefore
        DeskAsks.shared.report(a, before + dealt.size, failedBefore + if (finished) a.items.size - dealt.size else 0, finished)
    }
    private var failedBefore = 0

    private fun settled() {
        val a = ask ?: return
        if (a.state != DeskAsks.State.WORKING && a.state != DeskAsks.State.DONE) return
        report(a, true)
        val n = dealt.size
        val left = a.items.size - n
        // (The move into the vault looks for other copies next, and says so on this screen.)
        if (left == 0 && a.kind != DeskAsks.Kind.HIDE) { finish(); return }
        said = when (a.kind) {
            DeskAsks.Kind.DELETE -> "$n deleted. $left still here."
            DeskAsks.Kind.RENAME -> "$n renamed. $left kept ${if (left == 1) "its" else "their"} name."
            DeskAsks.Kind.UNHIDE -> "$n back in the gallery. $left still private."
            DeskAsks.Kind.HIDE -> if (left == 0) "✓ Moved into the vault and out of the gallery." else "$n moved. $left still in the phone's gallery, where other apps can see ${if (left == 1) "it" else "them"}."
        }
        paint()
    }

    private fun paint() {
        list.removeAllViews()
        val a = ask
        // 🎭 With the decoy PIN open here, a private request is one that has ended.
        val shown = a?.takeUnless { (it.private && Privacy.decoy) || it.state == DeskAsks.State.ENDED || it.state == DeskAsks.State.DENIED }
        if (shown == null) {
            list.addView(text("This request has ended", 20f, R.color.text, bold = true).named("ask:title"))
            list.addView(text("Nothing was changed. Ask again from the PC if you still want it.", 15f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(8) })
            button("Close", "ask:close") { finish() }
            return
        }
        list.addView(text(title(shown), 20f, R.color.text, bold = true).named("ask:title"))
        list.addView(text("Asked by ${shown.device.label}", 14f, R.color.muted).named("ask:who"), lp(MATCH, WRAP).apply { topMargin = dp(4) })
        said?.let { s ->
            list.addView(text(s, 16f, R.color.text).named("ask:said"), lp(MATCH, WRAP).apply { topMargin = dp(16) })
            button("Close", "ask:close") { finish() }
            return
        }
        if (shown.state != DeskAsks.State.WAITING) {
            list.addView(text("Working on it…", 16f, R.color.text).named("ask:said"), lp(MATCH, WRAP).apply { topMargin = dp(16) })
            button("Close", "ask:close") { finish() }
            return
        }
        list.addView(text(what(shown), 15f, R.color.text).apply { setLineSpacing(0f, 1.15f) }.named("ask:what"), lp(MATCH, WRAP).apply { topMargin = dp(14); bottomMargin = dp(6) })
        if (shown.private && !Privacy.unlocked) list.addView(
            text("Their names aren't shown while the private area is locked on this phone.", 14f, R.color.muted).named("ask:locked"), lp(MATCH, WRAP).apply { topMargin = dp(8) })
        else {
            for (x in shown.items.take(SHOWN)) list.addView(row(x), lp(MATCH, WRAP).apply { topMargin = dp(8) })
            if (shown.items.size > SHOWN) list.addView(text("and ${shown.items.size - SHOWN} more", 14f, R.color.muted), lp(MATCH, WRAP).apply { topMargin = dp(8) })
        }
        button(yes(shown.kind), "ask:yes", main = true) { yes() }
        button("No, change nothing", "ask:no") { DeskAsks.shared.deny(shown.id); finish() }
    }

    private fun row(x: DeskAsks.Item) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setBackgroundColor(color(R.color.surface))
        rounded(10)
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            rounded(6)
            ThumbLoader.load(this, x.ref)
        }, lp(dp(96), dp(54)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(x.ref.name, 14f, R.color.text).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            addView(
                if (x.name.isNotEmpty()) text("→ ${x.name}", 14f, R.color.accent).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
                else text(listOfNotNull(Format.dur(x.ref.durationMs).takeIf { x.ref.durationMs > 0 }, Format.size(x.ref.size).takeIf { x.ref.size > 0 }).joinToString(" · "), 12f, R.color.muted),
            )
        }, lp(0, WRAP, 1f).apply { marginStart = dp(10) })
    }

    /** A button that takes no tap through another app's window. */
    private fun button(label: String, name: String, main: Boolean = false, f: () -> Unit) {
        val b = object : androidx.appcompat.widget.AppCompatButton(this) {
            override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean =
                !(main && DeskConfirmActivity.obscured(event)) && super.onFilterTouchEventForSecurity(event)
        }.apply {
            text = label
            isAllCaps = false
            setTextColor(if (main) android.graphics.Color.WHITE else color(R.color.text))
            backgroundTintList = android.content.res.ColorStateList.valueOf(color(if (main) R.color.accent else R.color.surface2))
            filterTouchesWhenObscured = main
            setOnClickListener { f() }
        }
        list.addView(b.named(name), lp(MATCH, WRAP).apply { topMargin = dp(if (main) 18 else 8) })
    }

    /** What happens, in the words of the phone's own question for it. */
    private fun what(a: DeskAsks.Ask): String {
        val one = a.items.size == 1
        val it = if (one) "it" else "them"
        return when (a.kind) {
            DeskAsks.Kind.DELETE -> {
                val bin = a.items.count { x -> Trash.supported() && x.ref.uri.startsWith("content://media/") && !Store.isPrivate(x.ref.key) }
                when (bin) {
                    a.items.size -> "${if (one) "It goes" else "They go"} to 🗑 Recently deleted for 30 days, with clips, marks and history. You can bring $it back from there: ⋮ → Recently deleted."
                    0 -> "The file${if (one) " is" else "s are"} deleted from this phone, with ${if (one) "its" else "their"} clips and history. It can't be undone."
                    else -> "$bin of them go to 🗑 Recently deleted for 30 days. The other ${a.items.size - bin} are deleted at once, and that can't be undone."
                }
            }
            DeskAsks.Kind.HIDE -> "VB Player moves $it out of the phone's gallery into its vault, so WhatsApp, Photos and other apps can't see $it. " +
                "In the vault ${if (one) "it lives" else "they live"} only in VB Player: uninstalling VB Player or clearing its storage deletes $it. " +
                "Copies online (Google Photos) or already sent to someone stay where they are."
            DeskAsks.Kind.UNHIDE -> "${if (one) "It goes" else "They go"} back in the phone's gallery, where WhatsApp, Photos and other apps can see $it again. Clips and history stay with $it."
            DeskAsks.Kind.RENAME -> "Another app made ${if (one) "this one" else "these"}, so it needs your OK. Clips, edits and history follow the new name${if (one) "" else "s"}."
        } + if (Build.VERSION.SDK_INT >= 29 && a.kind != DeskAsks.Kind.UNHIDE && a.items.any { x -> x.ref.uri.startsWith("content://media/") }) "\n\nAndroid may ask you once more after this." else ""
    }

    /** Only with the phone unlocked: else Android's own unlock first. */
    internal fun yes() {
        val km = getSystemService(KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { if (!km.isKeyguardLocked) yes() }
            })
            return
        }
        val a = ask ?: return
        // 🔒 Hiding needs a PIN first, or the videos would have nowhere to be seen again.
        if (a.kind == DeskAsks.Kind.HIDE && !Privacy.hasPin()) { PinDialogs.setPin(this) { yes() }; return }
        if (Vault.busy()) { android.widget.Toast.makeText(this, "VB Player is still moving other videos. Try again when that's done.", android.widget.Toast.LENGTH_LONG).show(); return }
        failedBefore = a.failed
        if (!DeskAsks.shared.allow(a)) { ask = null; paint(); return }
        // 🎭 A move is never shown in a decoy session: that one is over.
        if (a.kind == DeskAsks.Kind.HIDE && Privacy.decoy) Privacy.lock()
        paint()
        val refs = a.items.map { it.ref }
        when (a.kind) {
            DeskAsks.Kind.DELETE -> actions.deleteNow(refs)
            DeskAsks.Kind.HIDE -> { dealt(refs.filterNot { Vault.canMoveIn(it) }); actions.hideNow(refs) }
            DeskAsks.Kind.UNHIDE -> {
                // Hidden in place: it only shows again. A vault video is copied back into the gallery.
                val (files, rest) = refs.partition { VideoFiles.isPrivateFile(this, it.uri) }
                if (rest.isNotEmpty()) { Store.setPrivate(rest, false); dealt(rest) }
                actions.putBackNow(files)
            }
            DeskAsks.Kind.RENAME -> actions.renameEach(a.items.map { it.ref to it.name })
        }
    }

    companion object {
        const val EXTRA_ID = "app.videobrowser.player.desk.ASK"
        /** At most this many videos are listed one by one. */
        private const val SHOWN = 30

        fun intent(context: Context, id: String): Intent = Intent(context, DeskAskActivity::class.java).putExtra(EXTRA_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

        fun title(a: DeskAsks.Ask): String {
            val n = a.items.size
            val v = if (n == 1) "1 video" else "$n videos"
            return when (a.kind) {
                DeskAsks.Kind.DELETE -> "Delete $v?"
                DeskAsks.Kind.HIDE -> "Move $v into the vault?"
                DeskAsks.Kind.UNHIDE -> "Put $v back in the gallery?"
                DeskAsks.Kind.RENAME -> "Rename $v?"
            }
        }

        private fun yes(k: DeskAsks.Kind) = when (k) {
            DeskAsks.Kind.DELETE -> "Delete"
            DeskAsks.Kind.HIDE -> "Move into the vault"
            DeskAsks.Kind.UNHIDE -> "Put back"
            DeskAsks.Kind.RENAME -> "Rename"
        }
    }
}
