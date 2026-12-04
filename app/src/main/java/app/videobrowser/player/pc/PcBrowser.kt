package app.videobrowser.player.pc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.MainThread
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/**
 * 🖥 Video Browser on the PC, from inside VB Player: sign in with the name and password made on
 * the PC (Add User.bat), list its libraries, and get play links the phone streams over the home
 * Wi-Fi. The same API the Video Browser and Clip Cutter apps use. Only the sign-in cookie is kept,
 * never the password. All calls block: run them off the main thread.
 *
 * A play link carries a token that runs out (after about ten hours), so each PC video's path is
 * remembered by the video's key (name and size): [fresh] gets a new link for one played before,
 * and what was saved for it (clips, marks, edits, history) follows the new link.
 */
object PcBrowser {
    const val DEFAULT_SERVER = "http://192.168.1.10:8787"
    const val WIFI_HINT = "Is Video Browser running on the PC, and the phone on the home Wi-Fi?"
    /** Play links are renewed after this long. */
    const val LINK_MAX_AGE_MS = 10 * 60 * 60 * 1000L

    /** The sign-in is missing or has run out. */
    class SignInNeeded(message: String) : IOException(message)

    /** 🔒 The PC's own private mode is on for this account: its PIN must be entered here first. */
    class PinNeeded(message: String) : IOException(message)

    /**
     * 🔒 The PC's unlock for this sign-in, after its PIN was entered. Kept only while VB Player runs
     * (never saved), so it is asked for again after the app restarts. The PC also locks by itself.
     */
    @Volatile private var openCookie: String? = null
    fun pcUnlocked() = openCookie != null

    data class Library(val query: String, val name: String)
    data class Item(val name: String, val path: String, val folder: String, val durationMs: Long, val height: Int)

    private fun prefs(c: Context) = c.getSharedPreferences("video_browser", Context.MODE_PRIVATE)

    fun server(c: Context): String = prefs(c).getString("server", DEFAULT_SERVER)!!
    fun user(c: Context): String? = prefs(c).getString("user", null)
    fun isSignedIn(c: Context) = prefs(c).getString("cookie", null) != null
    fun signOut(c: Context) { openCookie = null; prefs(c).edit().remove("cookie").apply() }

    /** "192.168.1.10" → "http://192.168.1.10:8787". */
    fun normalizeServer(input: String): String {
        var s = input.trim().trimEnd('/')
        if (!s.matches(Regex("(?i)^https?://.*"))) s = "http://$s"
        val hasPort = s.matches(Regex("(?i)^https?://[^/]+:\\d+.*"))
        return if (hasPort || s.startsWith("https://", ignoreCase = true)) s else "$s:8787"
    }

    fun signIn(c: Context, serverInput: String, user: String, password: String) {
        val server = normalizeServer(serverInput)
        val conn = try {
            (URL("$server/api/login").openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000; readTimeout = 20000; requestMethod = "POST"
                setRequestProperty("content-type", "application/json")
            }
        } catch (e: IOException) { throw explain(e, server) }
        try {
            send(conn, JSONObject().put("user", user).put("password", password).toString())
            val code = conn.responseCode
            // The PC's own words where it gives them; a refused sign-in is a wrong name or password either way.
            if (code != 200) throw IOException(errorText(conn, code).let { if (code == 401 && it.startsWith("The PC answered")) "Wrong name or password" else it })
            var cookie: String? = null
            conn.headerFields.forEach { (key, values) ->
                if (key != null && key.equals("set-cookie", ignoreCase = true)) {
                    values.firstOrNull { it.startsWith("vb_session=") }?.let { cookie = it.substringBefore(';') }
                }
            }
            if (cookie == null) throw IOException("The PC did not hand out a sign-in. Is this Video Browser?")
            prefs(c).edit().putString("server", server).putString("user", user).putString("cookie", cookie).apply()
        } catch (e: java.net.HttpRetryException) {
            // Some phones report a refused sign-in this way instead of as an answer.
            throw IOException(if (e.responseCode() == 401) "Wrong name or password" else "The PC answered ${e.responseCode()}")
        } catch (e: IOException) {
            throw explain(e, server)
        } finally { conn.disconnect() }
    }

    /** 🔒 Enters the PC's PIN for its private mode. Throws with the PC's own words when it's wrong (or tried too often). */
    fun unlock(c: Context, pin: String) {
        val conn = open(c, "/api/appunlock", "POST")
        try {
            try { send(conn, JSONObject().put("pin", pin).toString()) } catch (e: IOException) { throw explain(e, server(c)) }
            val code = conn.responseCode
            if (code == 401) { signOut(c); throw SignInNeeded("The sign-in to Video Browser has run out. Please sign in again.") }
            if (code != 200) throw IOException(errorText(conn, code))
            var open: String? = null
            conn.headerFields.forEach { (key, values) ->
                if (key != null && key.equals("set-cookie", ignoreCase = true)) values.firstOrNull { it.startsWith("vb_open=") }?.let { open = it.substringBefore(';') }
            }
            openCookie = open ?: throw IOException("The PC accepted the PIN but didn't unlock. Try again.")
        } finally { conn.disconnect() }
    }

    /** 🔒 Locks the PC's private mode again (its play links for this unlock stop working). */
    fun lockPc(c: Context) {
        if (openCookie == null) return
        runCatching { open(c, "/api/applock", "POST").also { send(it, "{}"); it.responseCode; it.disconnect() } }
        openCookie = null
        // Locking revokes the play links handed out while unlocked: count every remembered link as run
        // out (keeping their order), so saved videos, clips and edits ask for new ones next time.
        val all = paths(c)
        all.keys().asSequence().toList().forEach { k -> all.optJSONObject(k)?.let { it.put("at", it.optLong("at") - LINK_MAX_AGE_MS - 1) } }
        prefs(c).edit().putString("paths", all.toString()).apply()
    }

    /** Favorites, Recently watched, then the PC's libraries. */
    fun libraries(c: Context): List<Library> {
        val json = getJson(c, "/api/config")
        // 🔒 The PC's private mode is on and not unlocked here: nothing but the PIN question.
        if (json.optBoolean("locked")) { openCookie = null; throw PinNeeded("The PC is locked: enter its PIN.") }
        val out = mutableListOf(Library("special=favorites", "♥ Favorites"), Library("special=recent", "🕘 Recently watched"))
        json.optJSONArray("libraries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += Library("lib=" + URLEncoder.encode(o.optString("id"), "UTF-8"), o.optString("name"))
            }
        }
        return out
    }

    fun list(c: Context, query: String): List<Item> {
        val json = getJson(c, "/api/list?$query")
        val out = mutableListOf<Item>()
        json.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += Item(o.optString("name"), o.optString("path"), o.optString("folder", ""), (o.optDouble("duration", 0.0) * 1000).toLong(), o.optInt("height", 0))
            }
        }
        return out
    }

    /** A new play link for the PC video at [path]: its whole address. */
    fun playLink(c: Context, path: String): String {
        val conn = open(c, "/api/playlink", "POST")
        try { send(conn, JSONObject().put("path", path).toString()) } catch (e: IOException) { throw explain(e, server(c)) }
        val p = try { readJson(c, conn).getString("path") } catch (e: JSONException) { throw IOException("Odd answer from the PC: ${e.message}") }
        // (A space left as it is in the path would make an address players can't open.)
        return server(c) + p.replace(" ", "%20")
    }

    /**
     * [item] as a video VB Player can play, clip and edit: a fresh link, its size asked of the PC
     * (so its saved data has a key that stays the same), its path remembered for later links, and
     * anything saved for it under an older link moved to this one ([andFollow] false: the caller
     * calls [follow] itself on the main thread, since moving it tells the library screens).
     */
    fun toRef(c: Context, item: Item, andFollow: Boolean = true): VideoRef {
        val h = if (item.height > 0) item.height else 0
        val w = if (h > 0) ((h * 16f / 9f) / 2f).toInt() * 2 else 0
        val link = playLink(c, item.path)
        val ref = MediaRepo.withRemoteSize(VideoRef(link, item.name, -1, item.durationMs, w, h, folder = "🖥 " + item.folder.ifEmpty { "PC" }))
        remember(c, ref, item.path)
        if (andFollow) follow(ref)
        return ref
    }

    /** What was saved under an older link to the same video (same name and size) goes with the new link. */
    @MainThread
    fun follow(ref: VideoRef) {
        val old = Store.get(ref.key)?.ref ?: return
        if (old.uri != ref.uri && old.isRemote) Store.relocate(old, ref, private = Store.isPrivate(ref.key))
    }

    private fun remember(c: Context, ref: VideoRef, path: String) {
        val all = paths(c)
        // The link itself too: a job or screen still holding an older one for this video swaps to it (see [latest]).
        all.put(ref.key, JSONObject().put("path", path).put("at", System.currentTimeMillis()).put("uri", ref.uri))
        // The last few hundred are plenty.
        if (all.length() > MAX_PATHS) {
            val oldest = all.keys().asSequence().sortedBy { all.optJSONObject(it)?.optLong("at") ?: 0 }.take(all.length() - MAX_PATHS).toList()
            oldest.forEach { all.remove(it) }
        }
        prefs(c).edit().putString("paths", all.toString()).apply()
    }
    private const val MAX_PATHS = 400

    private fun paths(c: Context): JSONObject = runCatching { JSONObject(prefs(c).getString("paths", "{}")!!) }.getOrDefault(JSONObject())

    /** Whether [ref] is a PC video opened through here before (its path is known), on the PC signed in to. */
    fun knows(c: Context, ref: VideoRef) = ref.isRemote && ref.uri.startsWith(server(c)) && paths(c).has(ref.key)

    /**
     * Whether [ref]'s link has run out: it's old enough, or a newer one was fetched for the same video
     * since (another job or screen renewed it, which restarted the clock for the newer link only).
     */
    fun stale(c: Context, ref: VideoRef, now: Long = System.currentTimeMillis()): Boolean {
        if (!knows(c, ref)) return false
        val o = paths(c).optJSONObject(ref.key) ?: return false
        val newer = o.optString("uri").let { it.isNotEmpty() && it != ref.uri }
        return newer || now - o.optLong("at") > LINK_MAX_AGE_MS
    }

    /** [ref] with the newest link fetched for it here, if that's another one (no network). */
    fun latest(c: Context, ref: VideoRef): VideoRef {
        if (!knows(c, ref)) return ref
        val u = paths(c).optJSONObject(ref.key)?.optString("uri").orEmpty()
        return if (u.isNotEmpty() && u != ref.uri) ref.copy(uri = u) else ref
    }

    /** [ref] with a new link, if it's a PC video known here; else [ref] as it is. Throws when the PC can't be reached or the sign-in ran out. [andFollow] as for [toRef]. */
    fun fresh(c: Context, ref: VideoRef, andFollow: Boolean = true): VideoRef {
        if (!knows(c, ref)) return ref
        val path = paths(c).optJSONObject(ref.key)?.optString("path").orEmpty()
        if (path.isEmpty()) return ref
        val now = ref.copy(uri = playLink(c, path))
        remember(c, now, path)
        if (andFollow) follow(now)
        return now
    }

    /** A still picture of the video made by the PC, no bigger than a thumbnail needs. */
    fun frame(c: Context, path: String, seconds: Double, maxSide: Int = 320): Bitmap? {
        val q = "/frame?path=" + URLEncoder.encode(path, "UTF-8") + "&t=" + String.format(Locale.US, "%.1f", seconds)
        val conn = open(c, q, "GET")
        try {
            val code = conn.responseCode
            if (code == 401) { signOut(c); throw SignInNeeded("The sign-in to Video Browser has run out. Please sign in again.") }
            if (code != 200) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally { conn.disconnect() }
    }

    /* ---------- HTTP ---------- */

    private fun open(c: Context, path: String, method: String): HttpURLConnection {
        val cookie = prefs(c).getString("cookie", null) ?: throw SignInNeeded("Sign in to Video Browser first.")
        val server = server(c)
        try {
            return (URL(server + path).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000; readTimeout = 60000; requestMethod = method
                setRequestProperty("cookie", openCookie?.let { "$cookie; $it" } ?: cookie)
                if (method == "POST") setRequestProperty("content-type", "application/json")
            }
        } catch (e: IOException) { throw explain(e, server) }
    }

    private fun getJson(c: Context, path: String): JSONObject = readJson(c, open(c, path, "GET"))

    private fun readJson(c: Context, conn: HttpURLConnection): JSONObject {
        try {
            val code = conn.responseCode
            if (code == 401) { signOut(c); throw SignInNeeded("The sign-in to Video Browser has run out. Please sign in again.") }
            // 🔒 Locked on the PC (by itself after a while, or from another device): its PIN again.
            if (code == 423) { openCookie = null; throw PinNeeded("The PC is locked: enter its PIN.") }
            if (code != 200) throw IOException(errorText(conn, code))
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return try { JSONObject(text) } catch (e: JSONException) { throw IOException("Odd answer from the PC: ${e.message}") }
        } catch (e: SignInNeeded) {
            throw e
        } catch (e: PinNeeded) {
            throw e
        } catch (e: IOException) {
            throw explain(e, server(c))
        } finally { conn.disconnect() }
    }

    private fun send(conn: HttpURLConnection, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
    }

    private fun errorText(conn: HttpURLConnection, code: Int): String {
        val fallback = "The PC answered $code"
        return try {
            conn.errorStream?.use { JSONObject(it.readBytes().toString(Charsets.UTF_8)).optString("error", fallback) } ?: fallback
        } catch (e: Exception) { fallback }
    }

    private fun explain(e: IOException, server: String): IOException =
        if (e is ConnectException || e is SocketTimeoutException || e is UnknownHostException || e is NoRouteToHostException)
            IOException("Could not reach the PC at $server. $WIFI_HINT", e)
        else e

    /** For tests. */
    internal fun resetForTest(c: Context) { openCookie = null; prefs(c).edit().clear().apply() }
    /** For tests: makes [ref]'s link look as if it was got [ms] ago. */
    internal fun ageForTest(c: Context, ref: VideoRef, ms: Long) {
        val all = paths(c)
        all.optJSONObject(ref.key)?.put("at", System.currentTimeMillis() - ms)
        prefs(c).edit().putString("paths", all.toString()).apply()
    }
}
