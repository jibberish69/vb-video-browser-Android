package app.videobrowser.player.desk

import java.math.BigInteger
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 🖥 VB Desk's plain rules (docs/DESK.md): which computers may connect, the media ids, the pairing
 * code and its proofs, fingerprints, and the limits. No Android in here, so the Windows app
 * compiles this same file and both sides agree byte for byte.
 */
object DeskMath {
    const val PORT = 39418
    const val API = 1

    const val MAX_CONNECTIONS = 32
    const val MAX_PER_PEER = 24
    const val MAX_UNPAIRED = 2
    /** Connections still in the TLS handshake (not yet known paired or not), apart from the caps above. */
    const val MAX_HANDSHAKES = 8
    const val MAX_HANDSHAKES_PER_PEER = 2
    /** New connections from one address in a minute. */
    const val MAX_ACCEPTS_PER_MINUTE = 300
    /** Pictures made at once (each decodes a frame); over it, 503 busy. */
    const val MAX_THUMBS = 2
    /** The whole handshake, however slowly its bytes come. */
    const val HANDSHAKE_MS = 10_000
    const val IDLE_MS = 30_000
    const val MAX_REQUESTS = 1000
    const val MAX_HEAD_BYTES = 16 * 1024
    const val MAX_PAIR_BODY = 4 * 1024
    const val MAX_THUMB_BYTES = 256 * 1024
    /** A library answer bigger than this isn't sent (503 busy). */
    const val maxLibraryBytes = 32 * 1024 * 1024

    const val CODE_LENGTH = 10
    const val CODE_LIFE_MS = 3 * 60_000L
    const val CODE_TRIES = 3
    const val MID_LENGTH = 22

    /** Crockford base32: no I, L, O or U, so a code can't be misread. */
    const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /* ---------- 🔢 bytes ---------- */

    fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64u(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    fun unhex(s: String): ByteArray? =
        if (s.length % 2 != 0 || !s.all { it in '0'..'9' || it in 'a'..'f' }) null
        else ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach { update(it) }
            doFinal()
        }

    /** Equal bytes, compared in the same time whatever they hold (so timing tells nothing). */
    fun same(a: ByteArray?, b: ByteArray?): Boolean = a != null && b != null && MessageDigest.isEqual(a, b)

    /* ---------- 🪪 fingerprints ---------- */

    /** A certificate's fingerprint: SHA-256 of its DER bytes. */
    fun fingerprint(der: ByteArray): ByteArray = sha256(der)

    /** As shown on screen: upper-case hex in 16 groups of 4, 8 groups to a line. */
    fun showFingerprint(fp: ByteArray): String =
        hex(fp).uppercase().chunked(4).chunked(8).joinToString("\n") { it.joinToString(" ") }

    /** At most this much of a fingerprint goes in a log. */
    fun logFingerprint(fpHex: String) = fpHex.take(8)

    private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

    /** An EC key on P-256 (secp256r1), the only kind either side uses. */
    fun isP256(key: PublicKey): Boolean =
        (key as? ECPublicKey)?.params?.let { it.order == P256_ORDER && it.curve.field.fieldSize == 256 } == true

    /* ---------- 🔑 the pairing code ---------- */

    fun newCode(rnd: SecureRandom = SecureRandom()): String =
        String(CharArray(CODE_LENGTH) { CODE_ALPHABET[rnd.nextInt(CODE_ALPHABET.length)] })

    /** As shown: XXXXX-XXXXX. */
    fun showCode(code: String) = code.take(5) + "-" + code.drop(5)

    /** A code as typed, made exact (upper case, no spaces or dashes, O as 0, I and L as 1); null when it isn't one. */
    fun normalizeCode(typed: String): String? {
        val c = typed.uppercase().filter { it != ' ' && it != '-' }
            .map { when (it) { 'O' -> '0'; 'I', 'L' -> '1'; else -> it } }.joinToString("")
        return c.takeIf { it.length == CODE_LENGTH && it.all { ch -> ch in CODE_ALPHABET } }
    }

    /** What the desktop sends: it proves it saw the code, bound to both certificates of this connection. */
    fun desktopProof(code: String, phoneFp: ByteArray, desktopFp: ByteArray): ByteArray =
        hmac(code.toByteArray(Charsets.US_ASCII), "vbdesk-pair-v1".toByteArray(Charsets.US_ASCII), phoneFp, desktopFp)

    /** What the phone answers (another label, so neither proof can be sent back as the other). */
    fun phoneProof(code: String, phoneFp: ByteArray, desktopFp: ByteArray): ByteArray =
        hmac(code.toByteArray(Charsets.US_ASCII), "vbdesk-pair-v1-phone".toByteArray(Charsets.US_ASCII), phoneFp, desktopFp)

    /** Is [proof] (as sent, base64url) the desktop's proof for this code and these fingerprints? */
    fun checkDesktopProof(proof: String?, code: String, phoneFp: ByteArray, desktopFp: ByteArray): Boolean {
        val got = proof?.let(::unb64u)?.takeIf { it.size == 32 }
        return same(got ?: ByteArray(32), desktopProof(code, phoneFp, desktopFp)) && got != null
    }

    /** A display name from the desktop: no control characters, at most 64 characters. */
    fun cleanName(name: String?): String =
        (name ?: "").filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().take(64).ifEmpty { "VB Desk" }

    /* ---------- 🎞 media ids ---------- */

    /** A video's id for one paired PC: from its key (name|size) and that pairing's own secret. */
    fun mid(midKey: ByteArray, videoKey: String): String =
        b64u(hmac(midKey, videoKey.toByteArray(Charsets.UTF_8))).take(MID_LENGTH)

    fun validMid(s: String): Boolean =
        s.length == MID_LENGTH && s.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    /** The public library's version: moves only when what's sent moves. */
    fun rev(midKey: ByteArray, body: String): String = rev(midKey, body, REV_PUBLIC)

    /** A library's version under its own [label], so a public and a private one never match. */
    fun rev(midKey: ByteArray, body: String, label: String): String =
        b64u(hmac(midKey, label.toByteArray(Charsets.US_ASCII), body.toByteArray(Charsets.UTF_8))).take(MID_LENGTH)

    const val REV_PUBLIC = "vbdesk-rev-v1"
    const val REV_PRIVATE = "vbdesk-rev-private-v1"

    /** A rev as a client sends it back: at most 32 characters of base64url (empty allowed). */
    fun validRev(s: String): Boolean =
        s.length <= 32 && s.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    /* ---------- 🔒 the private area (M3) ---------- */

    /** A private scope lasts at most this long, however busy the device is. */
    const val SCOPE_CAP_MS = 7_200_000L
    /** How long the phone waits for its owner's tap on Allow. */
    const val CONFIRM_MS = 60_000L
    /** A device's private scope ends after at least this long unused. */
    const val MIN_IDLE_MS = 60_000L
    /** A wrong PIN is answered no sooner than this after its request was read. */
    const val WRONG_PIN_MS = 1_000L
    /** The longest a `/v1/changes` waits before answering anyway. */
    const val CHANGES_WAIT_MS = 25_000L
    /** `/v1/unlock` tries per minute from one device, and from all of them. */
    const val UNLOCKS_PER_DEVICE = 5
    const val UNLOCKS_ALL = 10
    /** Private pictures kept in memory, in all. */
    const val MAX_PRIVATE_THUMB_CACHE = 16 * 1024 * 1024
    /** A private stream notes it's in use at most this often. */
    const val STREAM_TOUCH_MS = 10_000L
    /** A PIN as `/v1/unlock` takes it: 4 to 8 ASCII digits. */
    fun validPin(pin: String): Boolean = pin.length in 4..8 && pin.all { it in '0'..'9' }

    /* ---------- 📶 addresses ---------- */

    /** The IPv4 bytes of [a] (an IPv4-mapped IPv6 address unwrapped), or null for real IPv6. */
    fun v4(a: InetAddress): ByteArray? {
        val b = a.address
        return when {
            a is Inet4Address && b.size == 4 -> b
            a is Inet6Address && b.size == 16 && (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte() -> b.copyOfRange(12, 16)
            else -> null
        }
    }

    private fun u(b: Byte) = b.toInt() and 0xff

    /** 10/8, 172.16/12 or 192.168/16: a home network's own addresses (the phone may serve on one). */
    fun isPrivateV4(b: ByteArray): Boolean = b.size == 4 && (
        u(b[0]) == 10 || (u(b[0]) == 172 && u(b[1]) in 16..31) || (u(b[0]) == 192 && u(b[1]) == 168))

    /** May the phone listen on [a]? Only a private home-network IPv4 address. */
    fun bindable(a: InetAddress): Boolean = v4(a)?.let(::isPrivateV4) == true

    /**
     * May [peer] connect? Only from the home network (10/8, 172.16/12, 192.168/16, 169.254/16),
     * never from the phone's own address [self] (other apps on the phone), loopback, CGNAT or the internet.
     */
    fun peerAllowed(peer: InetAddress, self: InetAddress?): Boolean {
        val b = v4(peer) ?: return false
        if (self != null && v4(self)?.contentEquals(b) == true) return false
        // Multicast, broadcast, 0/8, 127/8 and 100.64/10 all fall outside these (a TCP peer is never a broadcast address).
        return isPrivateV4(b) || (u(b[0]) == 169 && u(b[1]) == 254)
    }

    /**
     * [peerAllowed], and also inside the Wi-Fi's own subnet ([self] with [prefix] bits: a hotspot's
     * or a VPN's clients are in another), and none of this phone's own addresses ([own]: another
     * app on the phone can send from its VPN, hotspot or USB address).
     */
    fun peerAllowed(peer: InetAddress, self: InetAddress, prefix: Int, own: Collection<InetAddress>): Boolean {
        if (!peerAllowed(peer, self)) return false
        val b = v4(peer) ?: return false
        if (own.any { a -> v4(a)?.contentEquals(b) == true }) return false
        return sameSubnet(b, v4(self) ?: return false, prefix)
    }

    /** Do IPv4 addresses [a] and [b] share their first [prefix] bits (8 to 32 counted; less is no home subnet)? */
    fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefix !in 8..32) return false
        val mask = if (prefix == 32) -1 else ((1 shl prefix) - 1) shl (32 - prefix)
        fun n(x: ByteArray) = (u(x[0]) shl 24) or (u(x[1]) shl 16) or (u(x[2]) shl 8) or u(x[3])
        return (n(a) and mask) == (n(b) and mask)
    }

    /** Every IPv4 address this computer or phone has, on any interface (VPN, hotspot, USB too). */
    fun ownAddresses(): List<InetAddress> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }.filter { v4(it) != null }
    }.getOrDefault(emptyList())

    /* ---------- ⏱ rate limits ---------- */

    /** At most [limit] times in [windowMs] for each key; [clock] in milliseconds. */
    class Window(private val limit: Int, private val windowMs: Long = 60_000, private val clock: () -> Long = System::currentTimeMillis) {
        private val seen = HashMap<String, ArrayDeque<Long>>()

        /** 0 when allowed now (and counted), or the seconds to wait. */
        @Synchronized
        fun take(key: String): Long {
            val now = clock()
            val q = seen.getOrPut(key) { ArrayDeque() }
            while (q.isNotEmpty() && q.first() <= now - windowMs) q.removeFirst()
            if (q.size >= limit) return maxOf(1, (q.first() + windowMs - now + 999) / 1000)
            q.addLast(now)
            if (seen.size > 1024) seen.entries.removeAll { it.value.isEmpty() }
            return 0
        }
    }
}
