package app.videobrowser.tv

import app.videobrowser.player.desk.DeskMath
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.Semaphore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * 📡 Talks to VB Player on the phone (docs/DESK.md §8) over mutual TLS pinned to [phone]'s
 * fingerprint, never through a proxy (the phone is on the home Wi-Fi, and nothing of it may leave
 * the LAN). Only private home-network addresses are called ([addressAllowed]; tests allow loopback).
 * Read-only and public only: the private area is not served to the TV (it comes with M3).
 */
class PhoneLink(
    identity: TvIdentity,
    val phone: PairedPhone,
    addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
) {
    private val factory: SSLSocketFactory = TvTls.socketFactory(identity, TvTls.Pinned(phone.fpBytes))
    private val verifier = TvTls.hostnameVerifier(phone.fpBytes)
    private val base: String = baseUrl(phone.host, phone.port, addressAllowed)

    /** The phone answered with an error ([status] and its [code], e.g. `not_paired`). */
    class PhoneError(val status: Int, val code: String) : IOException("The phone said $status $code")

    data class Hello(val api: Int, val phoneName: String, val phoneFp: String, val paired: Boolean, val features: List<String>)

    fun hello(): Hello = call("/v1/hello") { c ->
        if (c.responseCode != 200) throw error(c)
        parseHello(readText(c.inputStream, 64 * 1024))
    }

    /** The public library, or null when it is still [rev]. */
    fun library(rev: String?): TvLibrary? = call("/v1/library?area=public", { c ->
        if (!rev.isNullOrEmpty()) c.setRequestProperty("If-None-Match", "\"$rev\"")
    }) { c ->
        when (c.responseCode) {
            304 -> null
            200 -> TvLibrary.parse(readText(c.inputStream, DeskMath.maxLibraryBytes)) ?: throw PhoneError(200, "bad_library")
            else -> throw error(c)
        }
    }

    /** A JPEG of [mid] at [atMs] (-1: the poster frame), [w] pixels wide; null when there is none. Waits and asks again while the phone is busy. */
    fun thumb(mid: String, atMs: Long = -1, w: Int = 320): ByteArray? {
        require(DeskMath.validMid(mid))
        repeat(THUMB_TRIES) {
            val got: Pair<ByteArray?, Long> = call("/v1/thumb/$mid?atMs=$atMs&w=${w.coerceIn(64, 640)}") { c ->
                when (c.responseCode) {
                    200 -> readBytes(c.inputStream, DeskMath.MAX_THUMB_BYTES) to 0L
                    404, 422 -> null to 0L
                    503, 429 -> null to (c.getHeaderField("Retry-After")?.toLongOrNull() ?: 1L).coerceIn(1, 5)
                    else -> throw error(c)
                }
            }
            if (got.second == 0L) return got.first
            Thread.sleep(got.second * 1000)
        }
        return null
    }

    /**
     * An open connection to [mid]'s bytes from [from] (to [to], inclusive, or the end when null),
     * its answer's headers already read. The caller reads and closes it ([HttpURLConnection.disconnect]).
     */
    fun media(mid: String, from: Long, to: Long?): HttpsURLConnection {
        require(DeskMath.validMid(mid))
        val c = open("/v1/media/$mid")
        c.setRequestProperty("Range", "bytes=$from-" + (to?.toString() ?: ""))
        connect(c)
        return c
    }

    private fun open(path: String): HttpsURLConnection {
        val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        c.sslSocketFactory = factory
        c.hostnameVerifier = verifier
        c.instanceFollowRedirects = false
        c.useCaches = false
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        return c
    }

    private fun <T> call(path: String, setup: (HttpsURLConnection) -> Unit = {}, use: (HttpsURLConnection) -> T): T {
        val c = open(path)
        setup(c)
        try {
            connect(c)
            return use(c)
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    companion object {
        /** The phone asks for at most 2 new connections at a time (§4.2): one holds a place until its answer's headers arrive. */
        const val MAX_OPENING = 2
        private const val THUMB_TRIES = 4
        private val opening = Semaphore(MAX_OPENING)

        private fun connect(c: HttpURLConnection) {
            opening.acquire()
            try { c.responseCode } finally { opening.release() }
        }

        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")

        /** `host` and `port` from what was typed: `192.168.1.20` or `192.168.1.20:39418`. */
        fun splitAddress(typed: String): Pair<String, Int>? {
            val t = typed.trim()
            val host = t.substringBefore(':')
            val port = if (':' in t) t.substringAfter(':').toIntOrNull() ?: return null else DeskMath.PORT
            return if (IPV4.matches(host) && port in 1..65535) host to port else null
        }

        /**
         * `https://host:port` for a typed IPv4 address. Names aren't looked up (a name could lead
         * off the home network); the address must pass [allowed].
         */
        fun baseUrl(host: String, port: Int, allowed: (InetAddress) -> Boolean): String {
            require(IPV4.matches(host)) { "Type the phone's address as numbers, like 192.168.1.20" }
            require(port in 1..65535) { "Not a port" }
            require(allowed(InetAddress.getByName(host))) { "That isn't an address on a home network" }
            return "https://$host:$port"
        }

        fun parseHello(body: String): Hello {
            val o = JSONObject(body)
            val phone = o.optJSONObject("phone")
            val f = o.optJSONArray("features")
            return Hello(
                o.optInt("api"), phone?.optString("name").orEmpty(), phone?.optString("fp").orEmpty(),
                o.optBoolean("paired"), (0 until (f?.length() ?: 0)).map { f!!.optString(it) },
            )
        }

        internal fun error(c: HttpURLConnection): PhoneError {
            val code = runCatching {
                JSONObject(readText(c.errorStream ?: c.inputStream, 4096)).getJSONObject("error").getString("code")
            }.getOrDefault("")
            return PhoneError(c.responseCode, code)
        }

        internal fun readBytes(input: InputStream, max: Int): ByteArray = input.use { s ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > max) throw IOException("Answer too large")
            }
            out.toByteArray()
        }

        internal fun readText(input: InputStream, max: Int) = String(readBytes(input, max), Charsets.UTF_8)

        /** The fingerprint of the certificate [c]'s answer came over. */
        internal fun seenFp(c: HttpsURLConnection): ByteArray =
            DeskMath.fingerprint((c.serverCertificates.single() as X509Certificate).encoded)
    }

    /**
     * 🤝 Pairing with a phone not known yet (docs/DESK.md §5.2): [look] connects and shows whose
     * certificate the phone sent, for the user to compare with the phone's screen; [pair] then
     * proves the code over a connection pinned to that same certificate.
     */
    class Pairing(
        private val identity: TvIdentity,
        val host: String,
        val port: Int = DeskMath.PORT,
        addressAllowed: (InetAddress) -> Boolean = DeskMath::bindable,
    ) {
        private val base = baseUrl(host, port, addressAllowed)

        /** The phone as first seen: its fingerprint as sent in TLS, and its reduced hello. */
        class Seen(val phoneFp: ByteArray, val hello: Hello)

        private fun open(path: String, pinned: ByteArray?): HttpsURLConnection {
            val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
            c.sslSocketFactory = TvTls.socketFactory(identity, TvTls.Pinned(pinned))
            c.hostnameVerifier = TvTls.hostnameVerifier(pinned)
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            return c
        }

        /** Connects with any well-formed phone certificate and reads `/v1/hello`. */
        fun look(): Seen {
            val c = open("/v1/hello", null)
            try {
                connect(c)
                val fp = seenFp(c)
                if (c.responseCode != 200) throw error(c)
                val hello = parseHello(readText(c.inputStream, 64 * 1024))
                if (hello.api != DeskMath.API) throw PhoneError(c.responseCode, "api")
                if (!DeskMath.same(DeskMath.unhex(hello.phoneFp), fp)) throw TvTls.NotYourPhone("hello names another certificate")
                return Seen(fp, hello)
            } finally { c.disconnect() }
        }

        /**
         * Sends the proof for [typedCode] (as typed) and checks the phone's. The phone is
         * returned (to be saved and pinned) only when its proof and fingerprint both check out.
         */
        fun pair(seen: Seen, typedCode: String): PairedPhone {
            val code = DeskMath.normalizeCode(typedCode) ?: throw IllegalArgumentException("Not a pairing code")
            val c = open("/v1/pair", seen.phoneFp)
            try {
                val proof = DeskMath.desktopProof(code, seen.phoneFp, identity.fingerprint)
                val body = JSONObject().put("v", 1).put("name", identity.name).put("proof", DeskMath.b64u(proof)).toString().toByteArray()
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
                connect(c)
                val fp = seenFp(c)
                if (c.responseCode != 200) throw error(c)
                val o = JSONObject(readText(c.inputStream, 64 * 1024))
                val phone = o.optJSONObject("phone")
                val expected = DeskMath.phoneProof(code, fp, identity.fingerprint)
                val proofOk = DeskMath.same(DeskMath.unb64u(o.optString("proof")), expected)
                val fpOk = DeskMath.same(DeskMath.unhex(phone?.optString("fp").orEmpty()), fp) && DeskMath.same(fp, seen.phoneFp)
                if (!proofOk || !fpOk) throw TvTls.NotYourPhone("The phone's proof doesn't match")
                return PairedPhone(DeskMath.hex(fp), phone?.optString("name").orEmpty().ifEmpty { "VB Player" }, host, port)
            } finally { c.disconnect() }
        }
    }
}
