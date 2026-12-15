package app.videobrowser.player.desk

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 🪪 A self-signed certificate for an EC P-256 key, written out byte by byte (docs/DESK.md §3.2).
 * It only carries the public key: nobody trusts it for its signer, only for its fingerprint, pinned
 * when the phone and the PC pair. No Android or BouncyCastle, so the Windows app shares this file.
 */
object DerCert {
    /** 2049-12-31 23:59:59 UTC: the last moment a UTCTime can say. */
    const val NOT_AFTER = 2_524_607_999_000L
    const val DAY = 24 * 60 * 60_000L

    private const val ECDSA_SHA256 = "1.2.840.10045.4.3.2"

    /** 16 random bytes with the top bit cleared, so the serial is positive. */
    fun serial(rnd: SecureRandom = SecureRandom()): BigInteger =
        BigInteger(1, ByteArray(16).also { rnd.nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() })

    /**
     * The certificate's DER bytes for [spki] (a key's `encoded` form), named [cn], valid from
     * [notBefore] to [notAfter] (ms), signed by [sign] (SHA256withECDSA with the matching private key).
     */
    fun build(
        spki: ByteArray, cn: String, serial: BigInteger, notBefore: Long, notAfter: Long = NOT_AFTER,
        sign: (ByteArray) -> ByteArray,
    ): ByteArray {
        val alg = seq(oid(ECDSA_SHA256))
        val name = seq(set(seq(oid("2.5.4.3"), tlv(0x0c, cn.toByteArray(Charsets.UTF_8)))))
        val extensions = seq(
            seq(oid("2.5.29.19"), TRUE, octets(seq())),
            seq(oid("2.5.29.15"), TRUE, octets(byteArrayOf(0x03, 0x02, 0x07, 0x80.toByte()))),
            seq(oid("2.5.29.37"), octets(seq(oid("1.3.6.1.5.5.7.3.1"), oid("1.3.6.1.5.5.7.3.2")))),
        )
        val tbs = seq(
            tlv(0xa0, integer(BigInteger.valueOf(2))),
            integer(serial),
            alg,
            name,
            seq(utcTime(notBefore), utcTime(notAfter)),
            name,
            spki,
            tlv(0xa3, extensions),
        )
        return seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sign(tbs)))
    }

    /* ---------- DER pieces ---------- */

    private val TRUE = byteArrayOf(0x01, 0x01, 0xff.toByte())

    fun tlv(tag: Int, content: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(tag)
        val n = content.size
        when {
            n < 128 -> write(n)
            n < 256 -> { write(0x81); write(n) }
            n < 65536 -> { write(0x82); write(n shr 8); write(n and 0xff) }
            else -> error("too long")
        }
        write(content)
    }.toByteArray()

    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun octets(b: ByteArray) = tlv(0x04, b)

    /** Minimal two's complement, as DER wants (a leading 0 when the top bit is set). */
    private fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            var v = arc
            val stack = ArrayList<Int>()
            do { stack += (v and 0x7f).toInt(); v = v shr 7 } while (v > 0)
            for (i in stack.indices.reversed()) out.write(stack[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utcTime(ms: Long): ByteArray {
        require(ms in -631_152_000_000L..NOT_AFTER) { "UTCTime holds 1950 to 2049 only" }
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(java.util.Date(ms)).toByteArray(Charsets.US_ASCII))
    }
}
