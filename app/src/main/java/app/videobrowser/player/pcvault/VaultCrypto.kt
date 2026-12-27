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
        try {
            val m = sealMeta(key, fileId, meta)
            out.write(header(fileId, m.size))
            out.write(m)
            sealChunks(key, fileId, input, out, progress, cancelled)
        } finally {
            key.fill(0)
        }
        out.flush()
        return fileId
    }

    /* ---------- the file-key forms (docs/ROADMAP-5.md §9.3) ----------
     * For whoever holds one file's key and never the vault key: a PC that renders a private video
     * gets the key of a new file the phone made up (HKDF of the vault key, as [fileKey]), seals
     * the render with it, and the phone and the Python PC vault open it with the vault key as any
     * other .vbv. The same nonce rules hold, so a fileId MUST never seal two different plaintexts:
     * in particular its meta is sealed exactly once ([sealReservedMeta]).
     */

    /** The 28 bytes before the meta: "VBV1" · fileId · chunkSize · metaLen. */
    fun header(fileId: ByteArray, metaLen: Int, chunkSize: Int = CHUNK): ByteArray {
        require(fileId.size == 16 && metaLen in TAG_BYTES..MAX_META && chunkSize in 1..(64 shl 20))
        return ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put(fileId).putInt(chunkSize).putInt(metaLen).array()
    }

    /** The meta [meta] sealed with the file key [fileKey]: what goes right after the header (meta + 16-byte tag). */
    fun sealMeta(fileKey: ByteArray, fileId: ByteArray, meta: ByteArray): ByteArray {
        require(fileKey.size == KEY_BYTES && fileId.size == 16 && meta.size <= MAX_META - TAG_BYTES)
        return gcm(Cipher.ENCRYPT_MODE, fileKey, fileId, META_COUNTER, true).doFinal(meta)
    }

    /**
     * Chunk number [counter] ([last] for the final one, which is always written, empty for an
     * empty video) sealed with the file key: [len] plain bytes of [bytes] from [off], at most a
     * chunk, and exactly [CHUNK] for every chunk but the last.
     */
    fun sealChunk(fileKey: ByteArray, fileId: ByteArray, counter: Int, last: Boolean, bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): ByteArray {
        require(fileKey.size == KEY_BYTES && fileId.size == 16 && counter >= 0 && len in 0..CHUNK && (last || len == CHUNK))
        return gcm(Cipher.ENCRYPT_MODE, fileKey, fileId, counter, last).doFinal(bytes, off, len)
    }

    /**
     * Every chunk of [input] sealed with the file key to [out], one chunk read ahead so the last is
     * known to be the last when it's written. Gives the plain size. [progress]: plain bytes done so
     * far; [cancelled]: stop (throws [Cancelled]).
     */
    fun sealChunks(fileKey: ByteArray, fileId: ByteArray, input: InputStream, out: OutputStream,
                   progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): Long {
        var cur = ByteArray(CHUNK); var curLen = readFully(input, cur)
        var next = ByteArray(CHUNK)
        var counter = 0
        var done = 0L
        while (true) {
            if (cancelled()) throw Cancelled()
            val nextLen = if (curLen == CHUNK) readFully(input, next) else 0
            val last = nextLen == 0
            out.write(sealChunk(fileKey, fileId, counter, last, cur, 0, curLen))
            done += curLen
            progress(done)
            if (last) break
            counter++
            val t = cur; cur = next; next = t; curLen = nextLen
        }
        return done
    }

    /**
     * A reserved meta, for a file whose meta is known only once its video is written (a render
     * streamed from ffmpeg): its header says `metaLen` = [RESERVED_META_LEN], the meta area is
     * left as zero bytes (not encrypted) while the chunks go after it, and at the end this seals
     * the real meta, padded with spaces to exactly [RESERVED_META] bytes, once, to be written into
     * that area. The padded JSON still reads as the same JSON on the phone and in the Python vault.
     */
    fun sealReservedMeta(fileKey: ByteArray, fileId: ByteArray, meta: ByteArray): ByteArray =
        sealMeta(fileKey, fileId, padMeta(meta)).also { check(it.size == RESERVED_META_LEN) }

    /** [meta] padded with spaces to exactly [RESERVED_META] bytes. Refused when it's longer. */
    fun padMeta(meta: ByteArray): ByteArray {
        require(meta.size <= RESERVED_META) { "meta over ${RESERVED_META} bytes" }
        return meta.copyOf(RESERVED_META).also { it.fill(' '.code.toByte(), meta.size, RESERVED_META) }
    }

    /** The header of a file whose meta is reserved ([sealReservedMeta]). */
    fun reservedHeader(fileId: ByteArray): ByteArray = header(fileId, RESERVED_META_LEN)

    /** Where the meta starts in a file: right after the header. */
    const val HEADER_BYTES = 4 + 16 + 4 + 4
    /** A reserved meta's plain size (padded with spaces) and its size in the file (with its tag). */
    const val RESERVED_META = 4096
    const val RESERVED_META_LEN = RESERVED_META + TAG_BYTES

    class Cancelled : Exception("cancelled")
    class Damaged(why: String) : Exception(why)
    class UnsupportedChunkSize : Exception()

    /** What [open] found at the start of a file: its id and description. */
    class Opened(val fileId: ByteArray, val meta: ByteArray)

    /**
     * Decrypts a .vbv from [input] to [out] (the video). Throws [Damaged] for a wrong key, or a changed, cut-short or lengthened file.
     * [described] gets the checked description before any of the video; what it throws ends the reading there.
     */
    fun open(vaultKey: ByteArray, input: InputStream, out: OutputStream, maxChunkBytes: Int = 64 shl 20, described: (Opened) -> Unit = {}): Opened =
        openFile(input, out, maxChunkBytes, described) { fileId -> fileKey(vaultKey, fileId) }

    /**
     * [open] for whoever holds only this file's key [fileKey] (a PC checking the render it sealed).
     * A file of another id is refused as [Damaged], as a wrong key would be.
     */
    fun openWithFileKey(fileKey: ByteArray, input: InputStream, out: OutputStream, maxChunkBytes: Int = 64 shl 20): Opened =
        openFile(input, out, maxChunkBytes, {}) { fileKey.copyOf() }

    private fun openFile(input: InputStream, out: OutputStream, maxChunkBytes: Int, described: (Opened) -> Unit, keyFor: (ByteArray) -> ByteArray): Opened {
        val head = ByteArray(HEADER_BYTES)
        if (readFully(input, head) != head.size || !head.copyOfRange(0, 4).contentEquals(MAGIC)) throw Damaged("not a VB vault file")
        val fileId = head.copyOfRange(4, 20)
        val bb = ByteBuffer.wrap(head, 20, 8)
        val chunk = bb.int; val metaLen = bb.int
        if (chunk <= 0 || chunk > (64 shl 20) || metaLen < TAG_BYTES || metaLen > MAX_META) throw Damaged("not a VB vault file")
        if (chunk > maxChunkBytes) throw UnsupportedChunkSize()
        val key = keyFor(fileId)
        try { return openBody(key, fileId, chunk, metaLen, input, out, described) } finally { key.fill(0) }
    }

    private fun openBody(key: ByteArray, fileId: ByteArray, chunk: Int, metaLen: Int, input: InputStream, out: OutputStream, described: (Opened) -> Unit): Opened {
        val mc = ByteArray(metaLen)
        if (readFully(input, mc) != metaLen) throw Damaged("cut short")
        val meta = try { gcm(Cipher.DECRYPT_MODE, key, fileId, META_COUNTER, true).doFinal(mc) } catch (e: Exception) { throw Damaged("wrong key, or the file was changed") }
        described(Opened(fileId, meta))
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
