package app.videobrowser.player.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * 🔐 Links to private-area videos given to a trusted app: each names one video, for one app, for
 * [HOURS] hours. A link is a random word only VB Player can turn back into the video; it is kept
 * in VB Player's own storage (not backed up), so it still works after Android closes VB Player.
 */
object VaultLinks {
    const val HOURS = 12L
    const val PATH = "v"

    class Link(val token: String, val uri: String, val name: String, val mime: String, val size: Long, val pkg: String, val expires: Long) {
        fun json() = JSONObject().put("t", token).put("u", uri).put("n", name).put("m", mime).put("s", size).put("p", pkg).put("e", expires)
    }

    private val random = SecureRandom()
    private var links: MutableMap<String, Link>? = null

    fun authority(context: Context) = "${context.packageName}.vault"

    private fun file(context: Context) = File(context.noBackupFilesDir, "vault-links.json")

    @Synchronized
    private fun all(context: Context): MutableMap<String, Link> {
        links?.let { return it }
        val m = LinkedHashMap<String, Link>()
        runCatching {
            val a = JSONArray(file(context).readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val l = Link(o.getString("t"), o.getString("u"), o.optString("n", "video"), o.optString("m", "video/mp4"), o.optLong("s", -1), o.getString("p"), o.getLong("e"))
                m[l.token] = l
            }
        }
        links = m
        return m
    }

    @Synchronized
    private fun save(context: Context) {
        val now = System.currentTimeMillis()
        val m = all(context)
        m.values.removeAll { it.expires <= now }
        val a = JSONArray()
        m.values.forEach { a.put(it.json()) }
        runCatching {
            val f = file(context)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(f)
        }
    }

    /** A new link to [ref] for [pkg]. */
    @Synchronized
    fun create(context: Context, ref: VideoRef, pkg: String, mime: String): Uri {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        all(context)[token] = Link(token, ref.uri, ref.name, mime, ref.size, pkg, System.currentTimeMillis() + HOURS * 3_600_000)
        save(context)
        return uri(context, token)
    }

    fun uri(context: Context, token: String): Uri = Uri.Builder().scheme("content").authority(authority(context)).appendPath(PATH).appendPath(token).build()

    /** The link [uri] names, if it is still good. */
    @Synchronized
    fun find(context: Context, uri: Uri): Link? {
        if (uri.authority != authority(context)) return null
        val seg = uri.pathSegments
        if (seg.size != 2 || seg[0] != PATH) return null
        val l = all(context)[seg[1]] ?: return null
        return l.takeIf { it.expires > System.currentTimeMillis() }
    }

    @Synchronized
    fun count(context: Context): Int {
        val now = System.currentTimeMillis()
        return all(context).values.count { it.expires > now }
    }

    /** ⏹ Stop sharing: every link stops working at once, and the apps lose their access. */
    @Synchronized
    fun revokeAll(context: Context) {
        val m = all(context)
        for (l in m.values) {
            runCatching { context.revokeUriPermission(uri(context, l.token), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        m.clear()
        save(context)
    }

    /** For tests. */
    @Synchronized
    fun resetForTest(context: Context) {
        links = null
        file(context).delete()
    }
}
