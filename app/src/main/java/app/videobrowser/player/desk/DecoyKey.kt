package app.videobrowser.player.desk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 🎭 `D` (docs/ROADMAP-5.md §9.3): a random key that stands in for the vault key when a PC that has
 * the private area open under the decoy PIN asks for a file key. The PC gets a key that looks and
 * works like any other, and what it seals with it says nothing: `D` opens nothing on this phone.
 *
 * 32 random bytes in `noBackupFilesDir/desk/decoy.key`, wrapped by a Keystore key. [ensure] makes it
 * **when the desk server is first set up**, for everyone, so neither the file nor its date says
 * that a decoy PIN exists or was ever used.
 */
object DecoyKey {
    const val BYTES = 32
    private const val FILE = "desk/decoy.key"
    private const val VERSION: Byte = 1

    /** How `D` is locked before it is saved: the Keystore, or a stand-in in the computer's tests. */
    interface Wrap {
        fun wrap(plain: ByteArray): ByteArray
        fun unwrap(wrapped: ByteArray): ByteArray
    }

    object Keystore : Wrap {
        private const val ALIAS = "vb_desk_decoy_wrap"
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

    fun file(context: Context) = File(context.noBackupFilesDir, FILE)

    /** Stands in for this run when the phone can't keep a key: the decoy must answer as REAL does all the same. */
    private var unsaved: ByteArray? = null

    /** Makes `D` if there is none yet: called whenever the desk server is set up. */
    fun ensure(context: Context) { get(context).fill(0) }

    /**
     * `D`, unwrapped anew each time, as the vault key is: the two take about as long. One that can't
     * be unwrapped any more is made again (nothing of value was ever sealed with it).
     */
    @Synchronized
    fun get(context: Context): ByteArray {
        val f = file(context)
        runCatching {
            val b = f.readBytes()
            require(b.isNotEmpty() && b[0] == VERSION)
            wrap.unwrap(b.copyOfRange(1, b.size)).takeIf { it.size == BYTES }
        }.getOrNull()?.let { return it }
        unsaved?.let { return it.copyOf() }
        val key = ByteArray(BYTES).also { SecureRandom().nextBytes(it) }
        val kept = runCatching {
            val wrapped = byteArrayOf(VERSION) + wrap.wrap(key)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".part")
            tmp.outputStream().use { it.write(wrapped); it.fd.sync() }
            if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) }
        }.isSuccess
        if (!kept) unsaved = key.copyOf()
        return key
    }

    /** For tests: as a new process would find it. */
    @Synchronized
    internal fun resetForTest() { unsaved?.fill(0); unsaved = null }
}
