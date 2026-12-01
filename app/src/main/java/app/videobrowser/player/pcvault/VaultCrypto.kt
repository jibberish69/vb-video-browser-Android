package app.videobrowser.player.pcvault

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🖥 🔑 The PC vault's encryption, in one place so the PC side can be written to match (see
 * docs/PC-VAULT.md). One 256-bit vault key; each exported video is its own file, encrypted in
 * chunks with a key derived for that file, so a file can be checked and read as a stream and a
 * cut-short or reordered one is refused.
 *
 * File (.vbv), all numbers big-endian:
 *   "VBV1" · fileId (16 random bytes) · chunkSize (int) · metaLen (int) · meta (AES-256-GCM, metaLen bytes)
 *   then chunks: each AES-256-GCM of up to chunkSize plain bytes (so up to chunkSize + 16 on disk).
 * File key  = HKDF-SHA256(vault key, salt = fileId, info = "vbv1 file").
 * Nonce     = fileId[0..7] · counter (int): 0xFFFFFFFF for the meta, 0, 1, 2… for the chunks.
 * AAD       = "VBV1" · fileId · counter (int) · last (1 for the final chunk and the meta, else 0).
 * The final chunk is always written (empty for an empty video), so the end is authenticated.
 */
object VaultCrypto {
    const val KEY_BYTES = 32
    const val CHUNK = 1 shl 20
    const val TAG_BYTES = 16
    val MAGIC = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    private const val META_COUNTER = -1 // 0xFFFFFFFF
    /** The most a file's description may be (a name, sizes, saved clips): refuses a made-up length. */
    const val MAX_META = 4 shl 20

    private val random = SecureRandom()
    fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }
    fun newKey() = randomBytes(KEY_BYTES)

    /* ---------- HKDF, HMAC ---------- */

    fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        data.forEach { m.update(it) }
        return m.doFinal()
    }

    /** HKDF-SHA256 (RFC 5869), one block: 32 bytes. */
    fun hkdf(key: ByteArray, salt: ByteArray, info: String): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, key)
        return hmac(prk, info.toByteArray(Charsets.UTF_8), byteArrayOf(1))
    }

    fun fileKey(vaultKey: ByteArray, fileId: ByteArray) = hkdf(vaultKey, fileId, "vbv1 file")
    /** What both ends prove they hold over the network, without sending the vault key. */
    fun netKey(vaultKey: ByteArray) = hkdf(vaultKey, ByteArray(0), "vbv1 net auth")
    /** A short name for the key, to tell two vaults apart (safe to show: it doesn't give the key away). */
    fun fingerprint(vaultKey: ByteArray): String = hex(hkdf(vaultKey, ByteArray(0), "vbv1 fingerprint")).take(8).uppercase()

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0 || s.any { it !in "0123456789abcdefABCDEF" }) return null
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /* ---------- one file ---------- */

    private fun nonce(fileId: ByteArray, counter: Int) = ByteBuffer.allocate(12).put(fileId, 0, 8).putInt(counter).array()
    private fun aad(fileId: ByteArray, counter: Int, last: Boolean) =
        ByteBuffer.allocate(4 + 16 + 4 + 1).put(MAGIC).put(fileId).putInt(counter).put(if (last) 1 else 0).array()

    private fun gcm(mode: Int, key: ByteArray, fileId: ByteArray, counter: Int, last: Boolean): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce(fileId, counter)))
            updateAAD(aad(fileId, counter, last))
        }

    /** How big the .vbv of a video [plain] bytes long with [metaLen] bytes of description is. */
    fun sealedSize(plain: Long, metaLen: Int): Long {
        val chunks = if (plain == 0L) 1 else (plain + CHUNK - 1) / CHUNK
        return 4 + 16 + 4 + 4 + metaLen + TAG_BYTES + plain + chunks * TAG_BYTES
    }

    /**
     * Encrypts [input] (the video) to [out] with its description [meta] (JSON text). Gives the file's
     * id. [progress]: plain bytes done so far; [cancelled]: stop (throws [Cancelled]).
     */
    fun seal(vaultKey: ByteArray, meta: ByteArray, input: InputStream, out: OutputStream, fileId: ByteArray = randomBytes(16),
             progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): ByteArray {
        require(vaultKey.size == KEY_BYTES && fileId.size == 16 && meta.size <= MAX_META - TAG_BYTES)
        val key = fileKey(vaultKey, fileId)
        val m = gcm(Cipher.ENCRYPT_MODE, key, fileId, META_COUNTER, true).doFinal(meta)
        out.write(MAGIC); out.write(fileId)
        out.write(ByteBuffer.allocate(8).putInt(CHUNK).putInt(m.size).array())
        out.write(m)
        // One chunk is read ahead, so the last one is known to be the last when it's written.
        var cur = ByteArray(CHUNK); var curLen = readFully(input, cur)
        var next = ByteArray(CHUNK)
        var counter = 0
        var done = 0L
        while (true) {
            if (cancelled()) throw Cancelled()
            val nextLen = if (curLen == CHUNK) readFully(input, next) else 0
            val last = nextLen == 0
            out.write(gcm(Cipher.ENCRYPT_MODE, key, fileId, counter, last).doFinal(cur, 0, curLen))
            done += curLen
            progress(done)
            if (last) break
            counter++
            val t = cur; cur = next; next = t; curLen = nextLen
        }
        out.flush()
        return fileId
    }

    class Cancelled : Exception("cancelled")
    class Damaged(why: String) : Exception(why)
    class UnsupportedChunkSize : Exception()

    /** What [open] found at the start of a file: its id and description. */
    class Opened(val fileId: ByteArray, val meta: ByteArray)

    /** Decrypts a .vbv from [input] to [out] (the video). Throws [Damaged] for a wrong key, or a changed, cut-short or lengthened file. */
    fun open(vaultKey: ByteArray, input: InputStream, out: OutputStream, maxChunkBytes: Int = 64 shl 20): Opened {
        val head = ByteArray(4 + 16 + 8)
        if (readFully(input, head) != head.size || !head.copyOfRange(0, 4).contentEquals(MAGIC)) throw Damaged("not a VB vault file")
        val fileId = head.copyOfRange(4, 20)
        val bb = ByteBuffer.wrap(head, 20, 8)
        val chunk = bb.int; val metaLen = bb.int
        if (chunk <= 0 || chunk > (64 shl 20) || metaLen < TAG_BYTES || metaLen > MAX_META) throw Damaged("not a VB vault file")
        if (chunk > maxChunkBytes) throw UnsupportedChunkSize()
        val key = fileKey(vaultKey, fileId)
        val mc = ByteArray(metaLen)
        if (readFully(input, mc) != metaLen) throw Damaged("cut short")
        val meta = try { gcm(Cipher.DECRYPT_MODE, key, fileId, META_COUNTER, true).doFinal(mc) } catch (e: Exception) { throw Damaged("wrong key, or the file was changed") }
        val size = chunk + TAG_BYTES
        var cur = ByteArray(size); var curLen = readFully(input, cur)
        var next = ByteArray(size)
        var counter = 0
        while (true) {
            if (curLen < TAG_BYTES) throw Damaged("cut short")
            val nextLen = if (curLen == size) readFully(input, next) else 0
            val last = nextLen == 0
            val plain = try { gcm(Cipher.DECRYPT_MODE, key, fileId, counter, last).doFinal(cur, 0, curLen) } catch (e: Exception) { throw Damaged("changed or cut short") }
            out.write(plain)
            if (last) break
            counter++
            val t = cur; cur = next; next = t; curLen = nextLen
        }
        out.flush()
        return Opened(fileId, meta)
    }

    /** Reads until [buf] is full or the stream ends; gives how many bytes were read. */
    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = try { input.read(buf, n, buf.size - n) } catch (e: EOFException) { -1 }
            if (r < 0) break
            n += r
        }
        return n
    }

    /* ---------- 🔑 the key's backups ---------- */

    const val KDF_ITERATIONS = 310_000

    /**
     * The key locked with a passphrase, as the text of a small backup file (.vbkey, JSON):
     * PBKDF2-HMAC-SHA256 → AES-256-GCM over the key, with the key's fingerprint to recognise it.
     */
    fun lockKey(vaultKey: ByteArray, passphrase: CharArray, iterations: Int = KDF_ITERATIONS): String {
        val salt = randomBytes(16); val nonce = randomBytes(12)
        val k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(passphrase, salt, iterations, 256)).encoded
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("vbkey1".toByteArray())
        }.doFinal(vaultKey)
        return """{"format":"vbkey1","kdf":"PBKDF2-HMAC-SHA256","iterations":$iterations,"salt":"${hex(salt)}","nonce":"${hex(nonce)}","key":"${hex(c)}","fingerprint":"${fingerprint(vaultKey)}"}"""
    }

    /** The key out of a backup file's [text], or null: not such a file, or the wrong passphrase. */
    fun unlockKey(text: String, passphrase: CharArray): ByteArray? = runCatching {
        fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"?([0-9A-Za-z-]+)\"?").find(text)?.groupValues?.get(1)
        if (field("format") != "vbkey1") return null
        val iterations = field("iterations")!!.toInt().also { require(it in 1_000..5_000_000) }
        val salt = unhex(field("salt")!!)!!; val nonce = unhex(field("nonce")!!)!!; val c = unhex(field("key")!!)!!
        val k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(passphrase, salt, iterations, 256)).encoded
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("vbkey1".toByteArray())
        }.doFinal(c).takeIf { it.size == KEY_BYTES }
    }.getOrNull()

    /**
     * The key as recovery words: one word for each of its 32 bytes, then two words that catch a
     * mistyped or missing word (the first two bytes of the key's SHA-256). 34 words.
     */
    fun toWords(vaultKey: ByteArray): List<String> {
        val check = MessageDigest.getInstance("SHA-256").digest(vaultKey)
        return (vaultKey + check.copyOfRange(0, 2)).map { Words.list[it.toInt() and 0xFF] }
    }

    /** The key from recovery [words] (any spacing, any case), or null: a word isn't one of them, or they don't add up. */
    fun fromWords(words: String): ByteArray? {
        val ws = words.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (ws.size != KEY_BYTES + 2) return null
        val bytes = ByteArray(ws.size) { i -> (Words.index[ws[i]] ?: return null).toByte() }
        val key = bytes.copyOfRange(0, KEY_BYTES)
        val check = MessageDigest.getInstance("SHA-256").digest(key)
        return key.takeIf { bytes[KEY_BYTES] == check[0] && bytes[KEY_BYTES + 1] == check[1] }
    }
}
