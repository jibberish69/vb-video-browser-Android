package app.videobrowser.player.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🧂 `Dk` (ROADMAP-5 §0.5): the key that names what the phone works out from private videos.
 *
 * Public derived files (scene cuts, picture prints, flight samples...) are named by an unsalted
 * hash of the video's name and size, so a known file name can be confirmed from them. A private
 * video's derived files go under a `priv/` folder and are named by [name], `HMAC(Dk, key)`, which
 * says nothing without `Dk`.
 *
 * `Dk` is 32 random bytes in `noBackupFilesDir/derived.key`, wrapped by a Keystore AES-GCM key
 * (alias `vb_derived_wrap`). It needs no screen lock or PIN, so background work can use it. When
 * the phone can no longer unwrap it (the screen lock was reset, the data moved to another phone),
 * a new one is made: derived data can always be worked out again, and [id] changes, so a `priv/`
 * folder named under the old key knows to empty itself ([PrivacyShift.FileStep] does).
 */
object DerivedKey {
    const val BYTES = 32
    private const val FILE = "derived.key"
    private const val VERSION: Byte = 1

    /** How `Dk` is locked before it is saved: the Keystore, or a stand-in in the computer's tests. */
    interface Wrap {
        fun wrap(plain: ByteArray): ByteArray
        fun unwrap(wrapped: ByteArray): ByteArray
    }

    object Keystore : Wrap {
        private const val ALIAS = "vb_derived_wrap"
        private fun key(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
            }.generateKey()
        }
        override fun wrap(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            return c.iv + c.doFinal(plain)
        }
        override fun unwrap(wrapped: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, wrapped, 0, 12)) }
            return c.doFinal(wrapped, 12, wrapped.size - 12)
        }
    }

    @Volatile var wrap: Wrap = Keystore

    /** `Dk` once read this run (unwrapping through the Keystore for every name would be slow). */
    private var cached: ByteArray? = null
    private var cachedId: String? = null

    fun file(context: Context) = File(context.noBackupFilesDir, FILE)

    /**
     * `Dk`: read, or made and saved the first time (and when the saved one can't be unwrapped any
     * more). Null only when this phone can't keep a key at all; callers then delete instead of moving.
     */
    @Synchronized
    fun key(context: Context): ByteArray? {
        cached?.let { return it.copyOf() }
        val f = file(context)
        val read = runCatching {
            val bytes = f.readBytes()
            require(bytes.isNotEmpty() && bytes[0] == VERSION)
            wrap.unwrap(bytes.copyOfRange(1, bytes.size)).takeIf { it.size == BYTES }
        }.getOrNull()
        val key = read ?: make(f) ?: return null
        cached = key
        cachedId = null
        return key.copyOf()
    }

    private fun make(f: File): ByteArray? = runCatching {
        val key = ByteArray(BYTES).also { SecureRandom().nextBytes(it) }
        val wrapped = byteArrayOf(VERSION) + wrap.wrap(key)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "$FILE.part")
        tmp.outputStream().use { it.write(wrapped); it.fd.sync() }
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) }
        key
    }.getOrNull()

    /** `HMAC-SHA256(Dk, data)`, or null when there is no `Dk`. */
    fun hmac(context: Context, data: ByteArray): ByteArray? {
        val k = key(context) ?: return null
        return try {
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(data) }
        } finally { k.fill(0) }
    }

    /** The private file name for a video's [key] (`VideoRef.key`): `HMAC(Dk, key)` in lower-case hex. */
    fun name(context: Context, key: String): String? = hmac(context, key.toByteArray(Charsets.UTF_8))?.hex()

    /**
     * Names this `Dk` (a hash of it, safe to store next to what it named): what is kept under
     * another id was named with a key that is gone, so can't be found again and should be emptied.
     */
    @Synchronized
    fun id(context: Context): String? {
        cachedId?.let { if (cached != null) return it }
        val id = hmac(context, "vb derived id".toByteArray(Charsets.UTF_8))?.copyOf(8)?.hex() ?: return null
        cachedId = id
        return id
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    /** For tests: forget the key read this run (as a new process would). */
    @Synchronized
    fun resetForTest() { cached?.fill(0); cached = null; cachedId = null }
}
