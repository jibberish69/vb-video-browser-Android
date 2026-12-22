package app.videobrowser.player

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DecoyKey
import app.videobrowser.player.desk.DeskFileKey
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskImport
import app.videobrowser.player.desk.DeskJobs
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.desk.RenderIds
import app.videobrowser.player.desk.PastNames
import app.videobrowser.player.desk.RendersCheck
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.net.HttpCore
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * 🎬 The desk server over real TLS with the routes of docs/ROADMAP-5.md §9 (jobs, file keys,
 * imports, the renders check) against the real Store and [Exports], and PCs that pair with it. Runs
 * on Robolectric's main thread, which it keeps going while a request is under way.
 */
class JobsRig(dir: File, val videos: MutableList<VideoRef> = ArrayList()) {
    val ctx: Application = ApplicationProvider.getApplicationContext()
    private val back = object : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }
    private val backDecoy = object : DecoyKey.Wrap {
        override fun wrap(plain: ByteArray) = plain.reversedArray()
        override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
    }

    /** `file:` videos whose bytes the server can read. */
    val files = HashMap<String, File>()

    private inner class Library : DeskServer.Library {
        override fun snapshot() = DeskSnapshot.collect(videos, emptySet()) { false }
        override fun isPublic(ref: VideoRef) = DeskSnapshot.isPublic(ref, Store.privateIndex(), emptySet()) { false }
        override fun privateSnapshot(viewer: Store.Viewer) = DeskSnapshot.collectPrivate(viewer, videos) { true }
        override fun isPrivateNow(ref: VideoRef) = Store.isPrivateNow(ref) && !Store.inBin(ref.key)
        override fun open(ref: VideoRef): HttpCore.Source? = null
        override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? = null
        override fun addListener(l: () -> Unit) = Store.addListener(l)
        override fun removeListener(l: () -> Unit) = Store.removeListener(l)
    }

    @Volatile var clock = 0L
    val env = object : DeskJobs.Env {
        override val context get() = ctx
        override fun loaded() = Store.loaded
        override fun isPublic(ref: VideoRef) = !Store.isPrivateNow(ref)
        override fun open(ref: VideoRef): HttpCore.Source? = files[ref.uri]?.let { f ->
            val r = RandomAccessFile(f, "r")
            object : HttpCore.Source {
                override val size = r.length()
                override fun read(pos: Long, buf: ByteArray, len: Int): Int { r.seek(pos); return r.read(buf, 0, len) }
                override fun close() = r.close()
            }
        }
        override fun now() = clock
    }

    val desktop = DeskIdentity.software("VB Desk TEST")
    val second = DeskIdentity.software("VB Desk OTHER")
    private val phone = DeskIdentity.software("VB-TEST")
    val pairing: DeskPairing
    private val mono = { System.nanoTime() / 1_000_000 }
    val scopes = DeskScopes(mono)
    val events = DeskEvents()
    val upload = DeskUpload(events)
    val ids = RenderIds()
    val jobs = DeskJobs(env, events)
    val fileKey = DeskFileKey({ ctx }, ids, { clock })
    val import = DeskImport({ ctx }, events, upload, ids, takeMs = 3_000)
    val pastFile = File(dir, "past-${System.nanoTime()}.bin")
    /** Read anew from its file by [reopenPast], as after VB Player was closed. */
    var past: PastNames
    private fun newPast() = PastNames(pastFile, back, sureMs = 50) { pairing.devices() }.also { it.start() }
    fun reopenPast() { past.idle(); past.stop(); past = newPast() }
    val server: DeskServer
    private val pool = Executors.newCachedThreadPool()

    init {
        Prefs.init(ctx); Privacy.resetForTest(); Exports.resetForTest()
        Store.resetForTest(); Store.init(ctx)
        VaultKey.wrap = back; DecoyKey.wrap = backDecoy
        pairing = DeskPairing(File(dir, "devices-${System.nanoTime()}.bin"), back)
        past = newPast()
        server = DeskServer(phone, pairing, Library(), mono = mono, scopes = scopes,
            routes = listOf(events, upload, import, fileKey, RendersCheck { past }) + jobs.all)
        server.peerCheck = { _, _ -> true }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun stop() {
        past.stop(); server.stop(); pool.shutdownNow()
        VaultKey.wrap = VaultKey.Keystore; DecoyKey.wrap = DecoyKey.Keystore; DecoyKey.resetForTest()
        ctx.getSharedPreferences("pcvault", 0).edit().clear().commit()
        ctx.getSharedPreferences("desk_imports", 0).edit().clear().commit()
        Exports.resetForTest(); Store.resetForTest(); Privacy.resetForTest()
    }

    fun <T> pumped(block: () -> T): T {
        val f = pool.submit(Callable { block() })
        until { f.isDone }
        return f.get()
    }

    fun until(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!done()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(1); check(System.currentTimeMillis() < end) { "never happened" } }
        shadowOf(Looper.getMainLooper()).idle()
    }

    fun device(id: DeskIdentity = desktop) = pairing.byFingerprint(id.fingerprintHex)!!
    fun mid(ref: VideoRef, id: DeskIdentity = desktop) = DeskMath.mid(device(id).midKey, ref.key)

    fun open(kind: PinKind, id: DeskIdentity = desktop) {
        paired(id)
        val d = device(id)
        check(scopes.confirm(scopes.begin(d.fp, d.id, kind)!!.token))
    }
    fun pending(id: DeskIdentity = desktop) { paired(id); val d = device(id); scopes.begin(d.fp, d.id, PinKind.REAL)!! }
    fun lock(id: DeskIdentity = desktop) { scopes.end(device(id).fp, EndReason.CLIENT); shadowOf(Looper.getMainLooper()).idle() }

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text get() = String(body)
        val json get() = JSONObject(text)
        /** All of it that a device can see. */
        val seen get() = "$code $headers $text"
    }

    private fun paired(id: DeskIdentity) {
        if (pairing.byFingerprint(id.fingerprintHex) != null) return
        var fp: ByteArray? = null
        val s = connect(id) { fp = it }
        val body = JSONObject().put("v", 1).put("name", "VB Desk on DESKTOP-1").put("proof", DeskMath.b64u(DeskMath.desktopProof(pairing.newCode(), fp!!, id.fingerprint)))
        check(ask(s, "POST", "/v1/pair", body.toString().toByteArray(), mapOf("Content-Type" to "application/json")).code == 200)
        s.close()
    }

    /** One request on a connection of its own. */
    fun send(method: String, path: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap(), id: DeskIdentity = desktop): Response {
        paired(id)
        return pumped { connect(id) {}.use { ask(it, method, path, body, headers) } }
    }
    /** The one answer to whatever this device may not know of (docs/ROADMAP-5.md's "identical to an unknown route"). */
    fun unknown(): String = send("GET", "/v1/nothing-here").also { check(it.code == 404) }.seen
    fun post(path: String, body: JSONObject, id: DeskIdentity = desktop, headers: Map<String, String> = emptyMap()) = send("POST", path, body.toString().toByteArray(), headers, id)

    /** The events waiting for a device, all of them. */
    fun events(id: DeskIdentity = desktop, type: String? = null): List<JSONObject> {
        if (events.queued(device(id).id) == 0) return emptyList()
        val r = send("GET", "/v1/events?after=0&run=${events.run}&wait=0", id = id)
        check(r.code == 200) { r.text }
        val a: JSONArray = r.json.getJSONArray("events")
        return (0 until a.length()).map(a::getJSONObject).filter { type == null || it.getString("type") == type }
    }

    private fun connect(id: DeskIdentity, seen: (ByteArray) -> Unit): SSLSocket {
        val trust = object : X509ExtendedTrustManager() {
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) = seen(DeskMath.fingerprint(chain[0].encoded))
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, socket: Socket?) = checkServerTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, engine: javax.net.ssl.SSLEngine?) = checkServerTrusted(chain, authType)
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val keys = object : javax.net.ssl.X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf("me")
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = "me"
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: javax.net.ssl.SSLEngine?) = "me"
            override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = null
            override fun getCertificateChain(alias: String?) = arrayOf(id.cert)
            override fun getPrivateKey(alias: String?) = id.key
        }
        val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(trust), SecureRandom()) }
        return (tls.socketFactory.createSocket("127.0.0.1", server.port) as SSLSocket).apply { soTimeout = 15_000; startHandshake() }
    }

    private fun ask(s: SSLSocket, method: String, path: String, body: ByteArray?, headers: Map<String, String>): Response {
        val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: phone\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        if (body != null || method == "POST") sb.append("Content-Length: ${body?.size ?: 0}\r\n")
        s.outputStream.run { write(sb.append("\r\n").toString().toByteArray()); body?.let(::write); flush() }
        val input = BufferedInputStream(s.inputStream)
        val status = HttpCore.readLine(input) ?: error("closed")
        val h = LinkedHashMap<String, String>()
        while (true) { val l = HttpCore.readLine(input)!!; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
        val n = if (method == "HEAD") 0 else h["content-length"]?.toInt() ?: 0
        val b = ByteArray(n); var got = 0
        while (got < n) { val r = input.read(b, got, n - got); if (r < 0) break; got += r }
        return Response(status.split(' ')[1].toInt(), h, b.copyOf(got))
    }
}
