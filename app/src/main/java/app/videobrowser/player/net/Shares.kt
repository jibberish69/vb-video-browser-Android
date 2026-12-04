package app.videobrowser.player.net

import android.content.Context
import android.util.Base64
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.VaultKey
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import org.json.JSONArray
import org.json.JSONObject
import java.util.Properties
import java.util.UUID

/**
 * 🗂 Shared folders on the home network (a NAS, a Windows PC's shared folder): saved with their
 * address and sign-in (the password locked by the phone's Keystore), browsed folder by folder,
 * and played through the [Bridge]. All network calls block: run them off the main thread.
 */
object Shares {
    /** A shared folder: \\[host]\[share]\[path], signed in to as [user] (empty: as a guest). */
    data class Share(val id: String, val name: String, val host: String, val share: String, val path: String = "", val user: String = "", val domain: String = "") {
        val address: String get() = "\\\\$host\\$share" + (if (path.isEmpty()) "" else "\\" + path.replace('/', '\\'))
    }

    /** A folder ([isFolder]) or a video file in one; [path] is from the share's top. */
    data class Entry(val name: String, val path: String, val isFolder: Boolean, val size: Long = -1, val modified: Long = 0)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("netshares", 0)

    fun list(c: Context): List<Share> = runCatching {
        val a = JSONArray(sp(c).getString("shares", "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Share(o.getString("id"), o.optString("name"), o.getString("host"), o.getString("share"), o.optString("path"), o.optString("user"), o.optString("domain"))
        }
    }.getOrDefault(emptyList())

    fun get(c: Context, id: String) = list(c).firstOrNull { it.id == id }

    fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

    /** Saves [share] (a new one, or changes to one), and its [password] when given (null keeps the one saved). */
    fun save(c: Context, share: Share, password: String?) {
        val all = list(c).filter { it.id != share.id } + share
        val a = JSONArray()
        all.forEach { s -> a.put(JSONObject().put("id", s.id).put("name", s.name).put("host", s.host).put("share", s.share).put("path", s.path).put("user", s.user).put("domain", s.domain)) }
        val e = sp(c).edit().putString("shares", a.toString())
        if (password != null) {
            if (password.isEmpty()) e.remove("pw:${share.id}")
            else e.putString("pw:${share.id}", Base64.encodeToString(VaultKey.wrap.wrap(password.toByteArray()), Base64.NO_WRAP))
        }
        e.apply()
        contexts.remove(share.id)
    }

    fun remove(c: Context, id: String) {
        val a = JSONArray()
        list(c).filter { it.id != id }.forEach { s -> a.put(JSONObject().put("id", s.id).put("name", s.name).put("host", s.host).put("share", s.share).put("path", s.path).put("user", s.user).put("domain", s.domain)) }
        sp(c).edit().putString("shares", a.toString()).remove("pw:$id").apply()
        contexts.remove(id)
    }

    private fun password(c: Context, id: String): String = runCatching {
        String(VaultKey.wrap.unwrap(Base64.decode(sp(c).getString("pw:$id", null) ?: return "", Base64.NO_WRAP)))
    }.getOrDefault("")

    /* ---------- reading ---------- */

    private val contexts = java.util.concurrent.ConcurrentHashMap<String, CIFSContext>()

    private fun context(c: Context, s: Share): CIFSContext = contexts.getOrPut(s.id) {
        val props = Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.responseTimeout", "20000")
            setProperty("jcifs.smb.client.connTimeout", "8000")
            setProperty("jcifs.resolveOrder", "DNS,BCAST")
        }
        val base = BaseContext(PropertyConfiguration(props))
        if (s.user.isEmpty()) base.withGuestCrendentials()
        else base.withCredentials(NtlmPasswordAuthenticator(s.domain.ifEmpty { null }, s.user, password(c, s.id)))
    }

    private fun url(s: Share, path: String, folder: Boolean): String {
        val parts = (listOf(s.share) + (s.path + "/" + path).split('/').filter { it.isNotEmpty() })
        return "smb://${s.host}/" + parts.joinToString("/") + if (folder) "/" else ""
    }

    /** What's in folder [path] of [s]: its folders, then its videos, by name. Throws on a wrong address or sign-in. */
    fun browse(c: Context, s: Share, path: String): List<Entry> {
        val dir = SmbFile(url(s, path, folder = true), context(c, s))
        val prefix = path.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val out = dir.listFiles().mapNotNull { f ->
            val name = f.name.trimEnd('/')
            if (name.startsWith(".") || name.endsWith("$")) return@mapNotNull null
            when {
                f.isDirectory -> Entry(name, prefix + name, isFolder = true)
                BridgeMath.isVideo(name) -> Entry(name, prefix + name, isFolder = false, size = f.length(), modified = f.lastModified())
                else -> null
            }
        }
        return out.sortedWith(compareBy<Entry>({ !it.isFolder }, { it.name.lowercase() }))
    }

    /** [path] of share [id] to read from, for the bridge. */
    fun source(c: Context, id: String, path: String): Bridge.Source? {
        val s = get(c, id) ?: return null
        val f = SmbFile(url(s, path, folder = false), context(c, s))
        val raf = SmbRandomAccessFile(f, "r")
        val size = raf.length()
        return object : Bridge.Source {
            override val size = size
            private var at = 0L
            override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                if (pos >= size) return -1
                if (pos != at) raf.seek(pos)
                val n = raf.read(buf, 0, len)
                if (n > 0) at = pos + n
                return n
            }
            override fun close() { runCatching { raf.close() } }
        }
    }

    /** What the network screen reads with (tests put stand-ins here, so they never reach the network). */
    @Volatile internal var browser: (Context, Share, String) -> List<Entry> = { c, s, path -> browse(c, s, path) }
    @Volatile internal var discoverer: (Context) -> List<Dlna.Server> = { c -> Dlna.discover(c) }
    @Volatile internal var serverBrowser: (Dlna.Server, String) -> List<Dlna.Entry> = { s, id -> Dlna.browse(s, id) }

    /* ---------- the bridge ---------- */

    private var bridge: Bridge? = null

    /** The bridge, started (on the port it had before, so links saved earlier still work). */
    @Synchronized
    fun bridge(c: Context): Bridge {
        val app = c.applicationContext
        val b = bridge ?: Bridge(token(app)) { id, path -> source(app, id, path) }.also { bridge = it }
        if (!b.running) {
            val wanted = sp(app).getInt("port", DEFAULT_PORT)
            val port = b.start(wanted)
            sp(app).edit().putInt("port", port).apply()
            // That port was taken: saved links (videos, clips, edits) follow the bridge to the new one.
            if (port != wanted) {
                // At VB Player's start the saved records may not be read yet: read first, so none is missed.
                Store.init(app)
                moveLinks(wanted, port)
            }
        }
        return b
    }

    private fun token(c: Context): String = sp(c).getString("token", null) ?: UUID.randomUUID().toString().replace("-", "").also {
        sp(c).edit().putString("token", it).apply()
    }

    /** Saved shared-folder videos' links, from the bridge's old port to its new one. */
    internal fun moveLinks(from: Int, to: Int) {
        val old = "http://127.0.0.1:$from/net/"
        for (private in listOf(false, true)) runCatching {
            app.videobrowser.player.data.Store.all(private).map { it.ref }.filter { it.uri.startsWith(old) }.forEach { r ->
                app.videobrowser.player.data.Store.relocate(r, r.copy(uri = "http://127.0.0.1:$to/net/" + r.uri.removePrefix(old)), private)
            }
        }
    }

    /** Starts the bridge when VB Player starts, if there are shared folders (their videos may be in the library). */
    fun startIfUsed(c: Context) { if (list(c).isNotEmpty()) runCatching { bridge(c) } }

    /** [e] of [s] as a video VB Player can play, clip and save. */
    fun ref(c: Context, s: Share, e: Entry): VideoRef =
        VideoRef(bridge(c).link(s.id, e.path), e.name, e.size, folder = "🗂 " + s.name, modified = e.modified)

    const val DEFAULT_PORT = 39417
}

/** 🗂 Shared-folder addresses as people type them. */
object ShareMath {
    /** "\\nas\Videos\Films", "smb://nas/Videos/Films" or "nas/Videos": (host, share, path); null without a host and share. */
    fun address(typed: String): Triple<String, String, String>? {
        val t = typed.trim().removePrefix("smb://").removePrefix("SMB://").replace('\\', '/').trim('/')
        val parts = t.split('/').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        return Triple(parts[0], parts[1], parts.drop(2).joinToString("/"))
    }

    /** The folder above [path] ("" at the top). */
    fun up(path: String): String = path.trim('/').substringBeforeLast('/', "")
}
