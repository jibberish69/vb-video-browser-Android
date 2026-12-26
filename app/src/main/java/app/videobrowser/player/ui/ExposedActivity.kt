package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Exposed
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopyPairs
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.text

/**
 * 🔍 What WhatsApp, Messages and other apps can still see of the private area ([Exposed]): every
 * copy left in the phone's gallery, with a way to take it out. From the private area only; under the
 * 🎭 decoy PIN it says what an empty private area would.
 */
class ExposedActivity : VBActivity() {
    private val guard = Privacy.Guard(this)
    private lateinit var list: LinearLayout
    private val actions = VideoActions(this, beforeSystemPrompt = { guard.expectReturn() }, onVaultChanged = { look() }, looksAfter = false) { look() }
    private var report: Exposed.Report? = null
    @Volatile private var turn = 0
    @Volatile private var looking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(8), dp(2))
                addView(iconButton(R.drawable.ic_back, "Back") { finish() })
                addView(text(TITLE, 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP))
            addView(ScrollView(context).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        if (!guard.start()) return
        look()
    }

    override fun onStop() {
        // A look under way ends; it starts again when this screen is back.
        turn++
        looking = false
        guard.stop()
        super.onStop()
    }

    private fun look() {
        // (While a move is going, its screen says how far it is; this one looks once it's done.)
        if (isDestroyed || !Privacy.unlocked || Vault.busy()) return
        val n = ++turn
        looking = true
        paint()
        val app = applicationContext
        val decoy = Privacy.decoy
        fun show(r: Exposed.Report?, done: Boolean) = runOnUiThread {
            if (isDestroyed || n != turn || !Privacy.unlocked) return@runOnUiThread
            report = r ?: Exposed.Report(0, emptyList(), MediaRepo.access(app), failed = true)
            if (done) looking = false
            paint()
        }
        Exposed.later {
            val r = runCatching {
                if (decoy) Exposed.Report(0, emptyList(), MediaRepo.access(app)) else Exposed.look(app, stop = { n != turn }) { show(it, false) }
            }.getOrNull()
            if (n == turn) show(r, true)
        }
    }

    private fun card(title: String?, name: String? = null, fill: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setBackgroundColor(color(R.color.surface))
        rounded(12)
        name?.let { named(it) }
        title?.let { addView(text(it, 15f, R.color.text, bold = true), lp(MATCH, WRAP).apply { bottomMargin = dp(6) }) }
        fill()
    }.also { list.addView(it, lp(MATCH, WRAP).apply { topMargin = dp(10) }) }

    private fun LinearLayout.note(s: String) = addView(text(s, 14f, R.color.muted).apply { setLineSpacing(0f, 1.15f) }, lp(MATCH, WRAP))
    private fun LinearLayout.button(label: String, name: String, main: Boolean = false, f: () -> Unit) =
        addView(pill(label, primary = main) { f() }.named(name), lp(WRAP, WRAP).apply { topMargin = dp(8) })

    private fun side(label: String, v: VideoRef) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(color(R.color.bg))
            rounded(8)
            contentDescription = "$label: ${v.name}"
            ThumbLoader.load(this, v)
        }, lp(MATCH, dp(90)))
        addView(text(label, 12f, R.color.muted, bold = true).apply { setPadding(0, dp(6), 0, 0) })
        addView(text(v.name, 14f, R.color.text).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        addView(text(listOfNotNull(Format.dur(v.durationMs).takeIf { v.durationMs > 0 }, Format.size(v.size).takeIf { v.size > 0 }).joinToString(" · "), 12f, R.color.muted))
    }

    private fun takeOut(l: List<Exposed.Find>) = actions.moveIntoVault(l.map { it.copy }.distinctBy { it.uri }, join = true)

    private fun paint() {
        list.removeAllViews()
        val r = report
        if (r == null) {
            list.addView(text("Looking through the phone's gallery…", 15f, R.color.muted).apply { setPadding(0, dp(30), 0, 0) }.named("exposed:looking"))
            return
        }
        val sure = r.finds.filter { it.kind == Exposed.Kind.ORIGINAL || it.kind == Exposed.Kind.SAME }
        val n = r.finds.size
        card(
            when {
                r.failed -> "Android didn't say what is in the gallery"
                r.seen == MediaRepo.Access.NONE -> "VB Player can't look in the gallery"
                n > 0 -> if (n == 1) "⚠ 1 copy other apps can see" else "⚠ $n copies other apps can see"
                looking -> "Nothing found so far"
                r.checked == 0 -> "Nothing in the private area to look for"
                else -> "✓ No copy found in the phone's gallery"
            },
            "exposed:sum",
        ) {
            note(
                when {
                    r.failed -> "Try again in a moment."
                    r.seen == MediaRepo.Access.NONE -> "Allow VB Player to see the phone's videos (Android's settings → Apps → VB Player → Permissions), then come back."
                    n > 0 -> "The vault's own files can't be opened by any other app. These are other files in the phone's gallery, where WhatsApp, Messages and Photos find them."
                    else -> "The vault's own files can't be opened by any other app. A shorter or edited piece of a private video isn't always recognised."
                } + (if (r.seen == MediaRepo.Access.SOME) "\n\nVB Player may only see the videos you picked for it, so there can be more: allow all videos in Android's settings to look at every one." else "") +
                    (if (looking && r.left > 0) "\n\n⏳ Comparing pictures: ${r.left} to go. Keep this screen open."
                    else if (looking) "\n\n⏳ Looking…"
                    else if (r.left > 0) "\n\n${r.left} pairs of videos weren't compared yet: tap Look again to go on." else ""),
            )
            if (sure.size > 1) button("🔒 Take these ${sure.size} out of the gallery", "exposed:all", main = true) { takeOut(sure) }
            if (!looking) button("🔍 Look again", "exposed:again") { report = null; look() }
        }
        r.finds.forEachIndexed { i, f ->
            card(
                when (f.kind) {
                    Exposed.Kind.ORIGINAL -> "The hidden video itself is still in the gallery"
                    Exposed.Kind.SAME -> "The same file again"
                    Exposed.Kind.LOOKS -> "Looks like the same video"
                    Exposed.Kind.NAMED -> "Its name says it was made from a private video"
                } + (if (f.copy.folder.isEmpty()) "" else ", in “${f.copy.folder}”"),
                "exposed:find$i",
            ) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(side("Private", f.private), lp(0, WRAP, 1f).apply { marginEnd = dp(10) })
                    addView(side("In the gallery", f.copy), lp(0, WRAP, 1f))
                }, lp(MATCH, WRAP))
                if (f.kind == Exposed.Kind.ORIGINAL || f.kind == Exposed.Kind.SAME) button("🔒 Take it out of the gallery", "exposed:out$i", main = true) { takeOut(listOf(f)) }
                else {
                    button("🔒 Move it into the vault too", "exposed:out$i", main = true) { takeOut(listOf(f)) }
                    button("✕ Leave it: not the same", "exposed:apart$i") {
                        CopyPairs.put(applicationContext, CopyPairs.Entry(f.copy.key, f.private.key, CopyPairs.State.APART))
                        report = report?.let { was -> Exposed.Report(was.checked, was.finds - f, was.seen, was.loose, was.binned, was.failed, was.left, was.done) }
                        // (The look under way knows of it only from its next turn on.)
                        look()
                    }
                }
            }
        }
        if (r.binned > 0) card(if (r.binned == 1) "🗑 1 copy is in the phone's Recently deleted" else "🗑 ${r.binned} copies are in the phone's Recently deleted", "exposed:bin") {
            note("The gallery app can still show and restore ${if (r.binned == 1) "it" else "them"} until Android clears it. To delete ${if (r.binned == 1) "it" else "them"} now: the main library's ⋮ → 🗑 Recently deleted, or the bin in the phone's own gallery app.")
        }
        if (r.loose.isNotEmpty()) card(r.loose.values.sum().let { if (it == 1) "📂 1 private video is a hidden file, not in the vault" else "📂 $it private videos are hidden files, not in the vault" }, "exposed:loose") {
            note("Found by “Find hidden videos” in: ${r.loose.keys.sorted().take(6).joinToString(", ")}. The gallery doesn't show them, but a Files app, or WhatsApp's Document button, can still open them.")
        }
        card("☁ What VB Player can't check", "exposed:online") {
            note(
                "• Online backups. If Google Photos (or another cloud) backed a video up before you hid it, that copy is still online, and Android's own photo picker can show Google Photos' videos inside other apps. " +
                    "Find it in Google Photos, delete it there and empty its bin. Check first that the video plays here: the vault's copy is then the only one.\n" +
                    "• Copies in chats. A video you sent or received stays in that chat until you delete it there.",
            )
            packageManager.getLaunchIntentForPackage(PHOTOS)?.let { open -> button("Open Google Photos", "exposed:photos") { runCatching { startActivity(open) } } }
        }
    }

    internal fun lookingForTest() = looking

    companion object {
        const val TITLE = "🔍 What can other apps see?"
        private const val PHOTOS = "com.google.android.apps.photos"
        fun intent(context: Context): Intent = Intent(context, ExposedActivity::class.java)
    }
}
