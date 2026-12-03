package app.videobrowser.player.pc

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.pressScale
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/**
 * 🖥 The videos on the PC (Video Browser running there), inside VB Player: sign in once, pick a
 * library, search, and tap a video to play it over the home Wi-Fi. Long-press picks several to
 * play together. A PC video plays like any other: clips, marks, edits and saving parts of it as a
 * video on the phone all work; only the file on the PC itself can't be changed from here.
 */
class PcActivity : VBActivity() {
    private lateinit var body: LinearLayout
    /** Sign-in, lists and play links: never kept waiting behind thumbnails. */
    private val io = Executors.newSingleThreadExecutor()
    /** 🖼 Thumbnails, on their own threads; each asked for once at a time. */
    private val thumbIo = Executors.newFixedThreadPool(2)
    private val thumbsAsked = java.util.Collections.synchronizedSet(HashSet<String>())
    /** 🔒 A video hidden meanwhile leaves the list at once. */
    private val privacyChanged = { runOnUiThread { if (!isDestroyed) paintList() } }
    private var libraries: List<PcBrowser.Library>? = null
    private var library: PcBrowser.Library? = null
    private var items: List<PcBrowser.Item>? = null
    private var query = ""
    private var busy: String? = null
    private val picked = LinkedHashSet<String>()
    private val thumbs = LruCache<String, Bitmap>(80)
    private var listBox: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🖥 Videos on the PC", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(12)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(body, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        savedInstanceState?.getString("library")?.let { q -> library = PcBrowser.Library(q, savedInstanceState.getString("libraryName") ?: "") }
        paint()
        if (PcBrowser.isSignedIn(this)) loadLibraries()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        library?.let { outState.putString("library", it.query); outState.putString("libraryName", it.name) }
    }

    override fun onResume() { super.onResume(); Secure.apply(this); Store.addListener(privacyChanged); paintList() }

    override fun onPause() { Store.removeListener(privacyChanged); super.onPause() }

    override fun onDestroy() { super.onDestroy(); io.shutdownNow(); thumbIo.shutdownNow() }

    /** Runs [work] off the main thread, then [done] with what it gave (or says what went wrong). */
    private fun <T> run(what: String?, work: () -> T, done: (T) -> Unit) {
        if (what != null) { busy = what; paint() }
        io.execute {
            val r = runCatching(work)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (what != null) busy = null
                r.onSuccess(done).onFailure { e ->
                    if (e is PcBrowser.SignInNeeded) { libraries = null; items = null }
                    // 🔒 The PC's private mode: its PIN, then on as before.
                    if (e is PcBrowser.PinNeeded) { libraries = null; items = null; paint(); askPin(); return@onFailure }
                    Toast.makeText(this, e.message ?: "Something went wrong talking to the PC", Toast.LENGTH_LONG).show()
                    paint()
                }
            }
        }
    }

    private fun loadLibraries() = run("Asking the PC for its libraries…", { PcBrowser.libraries(this) }) { libs ->
        libraries = libs
        val want = library?.query
        library = libs.firstOrNull { it.query == want } ?: libs.firstOrNull { it.query.startsWith("lib=") } ?: libs.firstOrNull()
        paint()
        library?.let { loadList(it) }
    }

    private fun loadList(lib: PcBrowser.Library) {
        library = lib; items = null; picked.clear()
        run("Loading ${lib.name}…", { PcBrowser.list(this, lib.query) }) { got -> if (library == lib) { items = got; paint() } }
    }

    private fun paint() {
        body.removeAllViews()
        listBox = null
        if (!PcBrowser.isSignedIn(this)) { paintSignIn(); return }
        // The libraries, as chips.
        libraries?.let { libs ->
            body.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(LinearLayout(this@PcActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    libs.forEachIndexed { i, l ->
                        addView(pill(l.name, primary = l == library) { if (l != library) loadList(l) }.named("pc:lib$i"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                    }
                    if (PcBrowser.pcUnlocked()) addView(pill("🔒 Lock the PC") {
                        run(null, { PcBrowser.lockPc(this@PcActivity) }) { libraries = null; items = null; paint(); loadLibraries() }
                    }.named("pc:lock"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                    addView(pill("Sign out") {
                        // The lock request is network work: off the main thread, then the local sign-out (lockPc never throws).
                        run(null, { PcBrowser.lockPc(this@PcActivity) }) { PcBrowser.signOut(this@PcActivity); libraries = null; items = null; paint() }
                    }.named("pc:signout"))
                })
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        busy?.let { body.addView(text("⏳ $it", 15f, R.color.text).named("pc:busy")); return }
        // Nothing loaded (the PC was locked, or couldn't be reached): one tap to try again.
        if (libraries == null) { body.addView(pill("↻ Try again", primary = true) { loadLibraries() }.named("pc:retry"), lp(WRAP, WRAP)); return }
        val all = items ?: run { body.addView(text("Pick a library above.", 14f, R.color.muted)); return }
        body.addView(EditText(this).apply {
            hint = "🔎 Search ${visibleItems().size} videos"
            setText(query)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            named("pc:search")
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim() ?: ""; paintList() }
            })
        }, lp(MATCH, WRAP))
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listBox = box
        body.addView(ScrollView(this).apply { addView(box) }, lp(MATCH, 0, 1f))
        paintList()
    }

    /** 🔒 The PC's videos that aren't hidden in VB Player: a hidden one has no row, no thumbnail and can't be opened from here. */
    private fun visibleItems(): List<PcBrowser.Item> {
        val hidden = Store.privateNames()
        return items.orEmpty().filter { it.name.lowercase() !in hidden }
    }

    private fun shown(): List<PcBrowser.Item> {
        val all = visibleItems()
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return (if (words.isEmpty()) all else all.filter { i -> val n = (i.name + " " + i.folder).lowercase(); words.all { it in n } }).take(MAX_ROWS)
    }

    private fun paintList() {
        val box = listBox ?: return
        box.removeAllViews()
        val list = shown()
        val total = visibleItems().size
        if (picked.isNotEmpty()) box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text("${picked.size} picked", 14f, R.color.text, bold = true), lp(0, WRAP, 1f))
            addView(pill("▦ Play together", primary = true) { play(visibleItems().filter { it.path in picked }) }.named("pc:playpicked"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(pill("✕") { picked.clear(); paintList() })
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        if (list.isEmpty()) { box.addView(text(if (total == 0) "This library is empty." else "No videos match “$query”.", 14f, R.color.muted).named("pc:none")); return }
        list.forEachIndexed { i, item ->
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(10), dp(8))
                setBackgroundColor(color(if (item.path in picked) R.color.surface2 else R.color.surface))
                rounded(12)
                pressScale()
                val image = ImageView(this@PcActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(color(R.color.bg))
                    rounded(8)
                }
                addView(image, lp(dp(96), dp(54)).apply { marginEnd = dp(10) })
                loadThumb(image, item)
                addView(LinearLayout(this@PcActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text((if (item.path in picked) "☑ " else "") + item.name, 14f, R.color.text, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }.named("pc:name$i"))
                    val saved = Store.all(private = false).firstOrNull { it.ref.isRemote && it.ref.name == item.name }
                    addView(text(listOfNotNull(
                        if (item.durationMs > 0) Format.dur(item.durationMs) else null,
                        if (item.height > 0) "${item.height}p" else null,
                        item.folder.takeIf { it.isNotEmpty() },
                        saved?.clips?.size?.takeIf { it > 0 }?.let { "✂ $it" },
                    ).joinToString(" · "), 12f, R.color.muted))
                }, lp(0, WRAP, 1f))
                setOnClickListener { if (picked.isNotEmpty()) toggle(item) else play(listOf(item)) }
                setOnLongClickListener { toggle(item); true }
                named("pc:row$i")
            }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        if (total > list.size && query.isEmpty()) box.addView(text("Showing the first ${list.size} of $total. Search to find the rest.", 12f, R.color.muted))
    }

    private fun toggle(item: PcBrowser.Item) {
        if (item.path in picked) picked -= item.path
        else if (picked.size < TileMath.MAX_TILES) picked += item.path
        else Toast.makeText(this, "${TileMath.MAX_TILES} at once is the most", Toast.LENGTH_SHORT).show()
        paintList()
    }

    private fun loadThumb(image: ImageView, item: PcBrowser.Item) {
        thumbs.get(item.path)?.let { image.setImageBitmap(it); return }
        image.tag = item.path
        // Being fetched already (the list was redrawn meanwhile): the picture arrives with the next redraw.
        if (!thumbsAsked.add(item.path)) return
        thumbIo.execute {
            try {
                // A tenth of the way in: past a black first frame.
                val bmp = runCatching { PcBrowser.frame(this, item.path, (item.durationMs / 10_000.0).coerceIn(1.0, 60.0)) }.getOrNull() ?: return@execute
                thumbs.put(item.path, bmp)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    // To the row showing that video now (the list may have been drawn again since this was asked for).
                    listBox?.findViewWithTag<ImageView>(item.path)?.setImageBitmap(bmp)
                }
            } finally { thumbsAsked.remove(item.path) }
        }
    }

    /** Fresh links for [list], then the player. */
    internal fun play(all: List<PcBrowser.Item>) {
        val hidden = Store.privateNames()
        val list = all.filter { it.name.lowercase() !in hidden }
        if (list.isEmpty()) return
        run(if (list.size == 1) "Opening ${list[0].name}…" else "Opening ${list.size} videos…", { list.map { PcBrowser.toRef(this, it, andFollow = false) } }) { refs ->
            refs.forEach { PcBrowser.follow(it) }
            picked.clear()
            paint()
            startActivity(PlayerActivity.intent(this, refs))
        }
    }

    /** 🔒 The PIN of the PC's private mode (Video Browser's own, not VB Player's). */
    internal fun askPin(): androidx.appcompat.app.AlertDialog {
        val pin = EditText(this).apply {
            hint = "The PIN set in Video Browser on the PC"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setSingleLine()
            named("pc:pin")
        }
        val d = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔒 The PC is locked")
            .setMessage("Video Browser's private mode is on for this account. Enter its PIN to see the videos.")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), 0); addView(pin, lp(MATCH, WRAP)) })
            .setPositiveButton("Unlock", null)
            .setNegativeButton("Cancel", null)
            .show()
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val p = pin.text.toString()
            if (p.isEmpty()) return@setOnClickListener
            d.dismiss()
            run("Unlocking…", { PcBrowser.unlock(this, p) }) { loadLibraries() }
        }
        return d
    }

    private fun paintSignIn() {
        fun field(hint: String, value: String, name: String, password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            named(name)
        }
        busy?.let { body.addView(text("⏳ $it", 15f, R.color.text)); return }
        body.addView(text("Sign in to Video Browser on your PC to play, clip and edit its videos here. Use the name and password made on the PC (Add User.bat). Only the sign-in is kept on the phone, not the password.", 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        val server = field("PC address, like 192.168.1.10:8787", PcBrowser.server(this).removePrefix("http://"), "pc:server")
        val user = field("Name", PcBrowser.user(this) ?: "", "pc:user")
        val pass = field("Password", "", "pc:password", password = true)
        body.addView(server, lp(MATCH, WRAP)); body.addView(user, lp(MATCH, WRAP)); body.addView(pass, lp(MATCH, WRAP))
        body.addView(pill("Sign in", primary = true) {
            val s = server.text.toString(); val u = user.text.toString().trim(); val p = pass.text.toString()
            if (s.isBlank() || u.isEmpty() || p.isEmpty()) { Toast.makeText(this, "Fill in the address, name and password", Toast.LENGTH_SHORT).show(); return@pill }
            run("Signing in…", { PcBrowser.signIn(this, s, u, p) }) { loadLibraries() }
        }.named("pc:signin"), lp(WRAP, WRAP).apply { topMargin = dp(8) })
        body.addView(text("\n" + PcBrowser.WIFI_HINT, 12f, R.color.muted))
    }

    /** For tests. */
    internal fun itemsForTest() = items
    internal fun busyForTest() = busy

    companion object {
        /** Rows drawn at once (searching narrows a big library down). */
        const val MAX_ROWS = 300
        fun intent(context: Context) = Intent(context, PcActivity::class.java)
    }
}
