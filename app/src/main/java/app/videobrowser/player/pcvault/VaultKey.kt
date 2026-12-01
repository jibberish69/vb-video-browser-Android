package app.videobrowser.player.pcvault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 🔑 The PC vault's key on this phone: kept wrapped by a key in Android's Keystore (hardware-held
 * where the phone has it), so it can't be read out of VB Player's saved data, or out of a backup
 * of it. Only the private area's screens ask for it.
 */
object VaultKey {
    /** How the key is locked before it is saved (the Keystore; swapped out in the computer's tests, which have none). */
    interface Wrap {
        fun wrap(plain: ByteArray): ByteArray
        fun unwrap(wrapped: ByteArray): ByteArray
    }

    object Keystore : Wrap {
        private const val ALIAS = "vb_pcvault_wrap"
        private fun key(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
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

    private fun sp(context: Context) = context.getSharedPreferences("pcvault", 0)

    fun has(context: Context) = sp(context).contains("key")

    /** The key, or null: none made yet, or this phone's Keystore can't unlock it any more (restore it from a backup). */
    fun get(context: Context): ByteArray? = runCatching {
        val w = Base64.decode(sp(context).getString("key", null) ?: return null, Base64.NO_WRAP)
        wrap.unwrap(w).takeIf { it.size == VaultCrypto.KEY_BYTES }
    }.getOrNull()

    /** Saves [key] as this phone's PC vault key. False: the phone's Keystore refused. */
    fun set(context: Context, key: ByteArray): Boolean = runCatching {
        require(key.size == VaultCrypto.KEY_BYTES)
        sp(context).edit().putString("key", Base64.encodeToString(wrap.wrap(key), Base64.NO_WRAP)).putBoolean("backedUp", false).apply()
        true
    }.getOrDefault(false)

    /** Whether the key was saved to a file or its words shown since it was made: until then, losing the phone loses it. */
    fun backedUp(context: Context) = sp(context).getBoolean("backedUp", false)
    fun setBackedUp(context: Context) = sp(context).edit().putBoolean("backedUp", true).apply()

    /** The PC vault's address on the home network, as last typed ("192.168.1.20:8788"). */
    fun address(context: Context): String = sp(context).getString("address", "") ?: ""
    fun setAddress(context: Context, a: String) = sp(context).edit().putString("address", a.trim()).apply()

    fun forget(context: Context) = sp(context).edit().remove("key").remove("backedUp").apply()
}
