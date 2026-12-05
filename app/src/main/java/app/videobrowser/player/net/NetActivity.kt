package app.videobrowser.player.net

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.ui.Help
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.*
import java.util.concurrent.Executors

/**
 * 📡 Videos on the home network: 📡 media servers (DLNA: a NAS, Plex, Jellyfin, Windows) found by
 * themselves, and 🗂 shared folders (SMB: a NAS or a Windows PC's shared folder) added once with
 * their address. Browse folder by folder; tap a video to play it, or long-press several to play
 * them side by side. They play, clip and save like the phone's own.
 */
class NetActivity : VBActivity() {
    private lateinit var body: LinearLayout
    private lateinit var title: android.widget.TextView
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-net").apply { isDaemon = true } }
    private var busy: String? = null

    /** Where the screen is: the start, a media server's folder, or a shared folder's. */
    private sealed class Place {
        object Home : Place()
        data class Server(val server: Dlna.Server, val trail: List<Pair<String, String>>) : Place()
        data class Folder(val share: Shares.Share, val path: String) : Place()
    }
    private var place: Place = Place.Home
    private var servers: List<Dlna.Server>? = null
    private var looking = false
    private var dlnaEntries: List<Dlna.Entry>? = null
    private var shareEntries: List<Shares.Entry>? = null
    /** Long-pressed videos (their links or paths), to play together. */
    private val picked = LinkedHashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        title = text("📡 Network videos", 18f, R.color.text, bold = true)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { back() })
            addView(title, lp(0, WRAP, 1f))
            addView(iconButton(R.drawable.ic_help, "How network videos work") { Help.show(this@NetActivity, "network") })
        }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(16)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@NetActivity).apply { addView(body) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        paint()
    }

    /** A video hidden meanwhile (here or on another screen) leaves the rows at once. */
    private val storeChanged: () -> Unit = { runOnUiThread { if (!isDestroyed) paint() } }

    override fun onResume() {
        super.onResume()
        Secure.apply(this)
        Store.addListener(storeChanged)
        paint()
    }

    override fun onPause() {
        super.onPause()
        Store.removeListener(storeChanged)
    }

    override fun onDestroy() { super.onDestroy(); io.shutdownNow() }

    /** Up a folder, back to the start, or out. */
    private fun back() {
        picked.clear()
        when (val p = place) {
            is Place.Home -> finish()
            is Place.Server -> if (p.trail.size > 1) openServer(p.server, p.trail.dropLast(1)) else { place = Place.Home; paint() }
            is Place.Folder -> if (p.path.isNotEmpty()) openFolder(p.share, ShareMath.up(p.path)) else { place = Place.Home; paint() }
        }
    }

    /** Where [busy] was started: it only shows there, so a slow folder doesn't say "Opening" over another one. */
    private var busyAt: Place? = null
    private var busyRun = 0

    private fun <T> run(what: String?, work: () -> T, done: (T) -> Unit) {
        val mine = if (what != null) ++busyRun else -1
        if (what != null) { busy = what; busyAt = place; paint() }
        io.execute {
            val r = runCatching(work)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (mine == busyRun) { busy = null; busyAt = null }
                r.onSuccess(done).onFailure { e ->
                    Toast.makeText(this, NetMath.why(e), Toast.LENGTH_LONG).show()
                    paint()
                }
            }
        }
    }

    private fun heading(s: String) = body.addView(text(s, 15f, R.color.text, bold = true), lp(MATCH, WRAP).apply { topMargin = dp(14); bottomMargin = dp(4) })
    private fun note(s: String) = body.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(4) })

    private fun row(icon: String, name: String, info: String, tag: String, picked: Boolean = false, onLong: (() -> Unit)? = null, onTap: () -> Unit) {
        body.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(color(if (picked) R.color.surface2 else R.color.surface))
            rounded(12)
            pressScale()
            addView(text(icon, 20f, R.color.text), lp(WRAP, WRAP).apply { marginEnd = dp(10) })
            addView(LinearLayout(this@NetActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text((if (picked) "☑ " else "") + name, 14f, R.color.text, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                if (info.isNotEmpty()) addView(text(info, 12f, R.color.muted))
            }, lp(0, WRAP, 1f))
            setOnClickListener { onTap() }
            onLong?.let { l -> setOnLongClickListener { l(); true } }
            named(tag)
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
    }

    private fun paint() {
        body.removeAllViews()
        busy?.takeIf { busyAt == place }?.let { body.addView(text("⏳ $it", 14f, R.color.muted).named("net:busy"), lp(MATCH, WRAP).apply { topMargin = dp(10) }) }
        when (val p = place) {
            is Place.Home -> paintHome()
            is Place.Server -> paintServer(p)
            is Place.Folder -> paintFolder(p)
        }
    }

    private fun paintHome() {
        title.text = "📡 Network videos"
        heading("📡 Media servers (DLNA)")
        note("A NAS, Plex, Jellyfin, Emby or Windows sharing media on the same Wi-Fi.")
        body.addView(pill(if (looking) "🔎 Looking…" else "🔎 Look for media servers", primary = true) { lookForServers() }.named("net:look"), lp(WRAP, WRAP))
        val found = servers
        when {
            found == null -> Unit
            found.isEmpty() -> note("None found. The server has to be on, sharing media (DLNA / UPnP), and on the same Wi-Fi as this phone.")
            else -> found.forEachIndexed { i, s -> row("📡", s.name, "Media server", "net:server$i") { openServer(s, listOf("0" to s.name)) } }
        }
        heading("🗂 Shared folders (SMB)")
        note("A NAS or a Windows PC's shared folder, like \\\\NAS\\Videos.")
        Shares.list(this).forEachIndexed { i, s ->
            row("🗂", s.name, s.address + if (s.user.isEmpty()) " · guest" else " · ${s.user}", "net:share$i", onLong = { shareMenu(s) }) { openFolder(s, "") }
        }
        body.addView(pill("＋ Add a shared folder") { editShare(null) }.named("net:add"), lp(WRAP, WRAP).apply { topMargin = dp(4) })
    }

    private fun lookForServers() {
        if (looking) return
        looking = true
        run("Looking for media servers on the Wi-Fi…", { runCatching { Shares.discoverer(this) }.getOrDefault(emptyList()) }) { found -> looking = false; servers = found; paint() }
    }

    private fun openServer(s: Dlna.Server, trail: List<Pair<String, String>>) {
        place = Place.Server(s, trail); dlnaEntries = null; picked.clear()
        run("Opening ${trail.last().second}…", { Shares.serverBrowser(s, trail.last().first) }) { got ->
            if ((place as? Place.Server)?.trail == trail) { dlnaEntries = got; paint() }
        }
    }

    private fun openFolder(s: Shares.Share, path: String) {
        place = Place.Folder(s, path); shareEntries = null; picked.clear()
        run("Opening ${path.substringAfterLast('/').ifEmpty { s.name }}…", { Shares.browser(this, s, path) }) { got ->
            if ((place as? Place.Folder)?.let { it.share.id == s.id && it.path == path } == true) { shareEntries = got; paint() }
        }
    }

    private fun pickedBar(play: () -> Unit) {
        if (picked.isEmpty()) return
        body.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text("${picked.size} picked", 14f, R.color.text, bold = true), lp(0, WRAP, 1f))
            addView(pill("▦ Play together", primary = true) { play() }.named("net:playpicked"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(pill("✕") { picked.clear(); paint() })
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
    }

    private fun toggle(key: String) {
        if (key in picked) picked -= key
        else if (picked.size < TileMath.MAX_TILES) picked += key
        else Toast.makeText(this, "${TileMath.MAX_TILES} at once is the most", Toast.LENGTH_SHORT).show()
        paint()
    }

    private fun paintServer(p: Place.Server) {
        title.text = "📡 " + p.trail.joinToString(" › ") { it.second }
        val list = dlnaEntries ?: return
        val hidden = Store.privateNames()
        val videos = list.filter { !it.isFolder && it.title.lowercase() !in hidden }
        pickedBar { play(videos.filter { it.url in picked }.map { dlnaRef(p.server, it) }) }
        if (list.isEmpty()) note("This folder is empty.")
        list.filter { it.isFolder }.forEachIndexed { i, e ->
            row("📁", e.title, if (e.children >= 0) "${e.children} inside" else "", "net:folder$i") { openServer(p.server, p.trail + (e.id to e.title)) }
        }
        videos.forEachIndexed { i, e ->
            row("🎞", e.title, NetMath.info(e.durationMs, e.size, e.height), "net:video$i", picked = e.url in picked, onLong = { toggle(e.url) }) {
                if (picked.isNotEmpty()) toggle(e.url) else play(listOf(dlnaRef(p.server, e)))
            }
        }
    }

    private fun paintFolder(p: Place.Folder) {
        title.text = "🗂 " + (listOf(p.share.name) + p.path.split('/').filter { it.isNotEmpty() }).joinToString(" › ")
        val list = shareEntries ?: return
        val hidden = Store.privateNames()
        val videos = list.filter { !it.isFolder && it.name.lowercase() !in hidden }
        pickedBar { run("Opening…", { videos.filter { it.path in picked }.map { Shares.ref(this, p.share, it) } }) { play(it) } }
        if (list.isEmpty()) note("No folders or videos here.")
        list.filter { it.isFolder }.forEachIndexed { i, e -> row("📁", e.name, "", "net:folder$i") { openFolder(p.share, e.path) } }
        videos.forEachIndexed { i, e ->
            row("🎞", e.name, NetMath.info(0, e.size, 0), "net:video$i", picked = e.path in picked, onLong = { toggle(e.path) }) {
                if (picked.isNotEmpty()) toggle(e.path)
                else run(null, { Shares.ref(this, p.share, e) }) { play(listOf(it)) }
            }
        }
    }

    private fun dlnaRef(s: Dlna.Server, e: Dlna.Entry) =
        VideoRef(e.url, e.title, e.size, e.durationMs, e.width, e.height, folder = "📡 " + s.name)

    private fun play(refs: List<VideoRef>) {
        if (refs.isEmpty()) return
        picked.clear()
        paint()
        startActivity(PlayerActivity.intent(this, refs.take(TileMath.MAX_TILES)))
    }

    /** ＋ / ✎ A shared folder: its address, a name, and a sign-in (or as a guest). */
    internal fun editShare(old: Shares.Share?): AlertDialog {
        fun field(hint: String, value: String, tag: String, password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            named(tag)
        }
        val address = field("Address, like \\\\NAS\\Videos", old?.address.orEmpty(), "net:address")
        val name = field("Name (optional)", old?.name.orEmpty(), "net:name")
        val user = field("User name", old?.user.orEmpty(), "net:user")
        val pass = field(if (old != null) "Password (unchanged if empty)" else "Password", "", "net:password", password = true)
        val guest = CheckBox(this).apply {
            text = "Guest (no sign-in)"
            isChecked = old != null && old.user.isEmpty()
            setTextColor(color(R.color.text))
            named("net:guest")
            setOnCheckedChangeListener { _, on -> user.isEnabled = !on; pass.isEnabled = !on }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            listOf(address, name, guest, user, pass).forEach { addView(it, lp(MATCH, WRAP)) }
        }
        val d = AlertDialog.Builder(this)
            .setTitle(if (old == null) "＋ Shared folder" else "✎ ${old.name}")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = ShareMath.address(address.text.toString())
            if (a == null) { address.error = "Like \\\\NAS\\Videos: the computer's name, then the shared folder"; return@setOnClickListener }
            val asGuest = guest.isChecked || user.text.isBlank()
            val (u, dom) = NetMath.user(user.text.toString())
            val s = Shares.Share(old?.id ?: Shares.newId(), name.text.toString().trim().ifEmpty { a.second }, a.first, a.second, a.third,
                user = if (asGuest) "" else u, domain = if (asGuest) "" else dom)
            val pw = pass.text.toString()
            Shares.save(this, s, if (asGuest) "" else pw.ifEmpty { if (old == null) "" else null })
            Shares.startIfUsed(this)
            d.dismiss()
            paint()
            openFolder(s, "")
        }
        return d
    }

    private fun shareMenu(s: Shares.Share) {
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(arrayOf("✎ Change", "🗑 Remove")) { _, i ->
                if (i == 0) editShare(s)
                else { Shares.remove(this, s.id); paint() }
            }
            .show()
    }

    /** For tests. */
    internal fun placeForTest(): String = when (val p = place) { is Place.Home -> "home"; is Place.Server -> "server:" + p.trail.last().first; is Place.Folder -> "folder:" + p.path }
    internal fun showFolderForTest(s: Shares.Share, path: String, entries: List<Shares.Entry>) { place = Place.Folder(s, path); shareEntries = entries; picked.clear(); paint() }
    internal fun showServerForTest(s: Dlna.Server, entries: List<Dlna.Entry>) { place = Place.Server(s, listOf("0" to s.name)); dlnaEntries = entries; picked.clear(); paint() }

    companion object {
        fun intent(context: Context) = Intent(context, NetActivity::class.java)
    }
}

/** 📡 Small words for network videos. */
object NetMath {
    fun info(durationMs: Long, size: Long, height: Int): String = listOfNotNull(
        if (durationMs > 0) Format.dur(durationMs) else null,
        if (height > 0) "${height}p" else null,
        if (size > 0) Format.size(size) else null,
    ).joinToString(" · ")

    /** "DOMAIN\\user" or "user@domain": (user, domain). */
    fun user(typed: String): Pair<String, String> {
        val t = typed.trim()
        return when {
            '\\' in t -> t.substringAfter('\\') to t.substringBefore('\\')
            else -> t to ""
        }
    }

    /** What went wrong, in plain words. */
    fun why(e: Throwable): String {
        val m = (e.message ?: "").lowercase()
        return when {
            "logon failure" in m || "access denied" in m || "status_logon" in m -> "Wrong user name or password, or this folder isn't shared with that user"
            "bad network name" in m || "status_bad_network_name" in m -> "No shared folder by that name on that computer"
            "unknownhost" in e.javaClass.simpleName.lowercase() || "failed to connect" in m || "timed out" in m || "timeout" in m ->
                "Couldn't reach it. Is it on, and on the same Wi-Fi?"
            else -> e.message ?: "Something went wrong on the network"
        }
    }
}
