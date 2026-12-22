package app.videobrowser.player.pcvault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 🔑 The PC vault's key on this phone: kept wrapped by a key in Android's Keystore (hardware-held
 * where the phone has it), so it can't be read out of VB Player's saved data, or out of a backup
 * of it. Only the private area's screens ask for it.
 *
 * A different key never silently takes its place while something on the PC still needs it: [set]
 * and [forget] refuse then, and [refusal] says why ([KeyDependents]).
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

    /** Held while the key is being replaced, and while something new is recorded as needing it ([KeyDependents.whileInstalled]). */
    internal val changing = Any()
    /** Held only around writes of the key and its digest; nothing else is locked inside it. */
    private val writing = Any()

    private fun sp(context: Context) = context.getSharedPreferences("pcvault", 0)

    fun has(context: Context) = sp(context).contains("key")

    /** The key, or null: none made yet, or this phone's Keystore can't unlock it any more (restore it from a backup). */
    fun get(context: Context): ByteArray? = runCatching {
        val w = Base64.decode(sp(context).getString("key", null) ?: return null, Base64.NO_WRAP)
        wrap.unwrap(w).takeIf { it.size == VaultCrypto.KEY_BYTES }
    }.getOrNull()

    /**
     * Names the installed key, null when there is none: another key has another name, and the same key
     * put back from its backup (on this phone or a new one) has the same name again. Whatever is
     * sealed under the key records it, and a picker result must still belong to it. It gives nothing
     * of the key away, but it is never shown.
     */
    fun generation(context: Context): String? = named(context) ?: sp(context).getString("key", null)

    /** [generation], or null as well for a key from before digests were kept that can't be read any more. */
    private fun named(context: Context): String? {
        val prefs = sp(context)
        prefs.getString("keyDigest", null)?.let { return nameOf(it) }
        if (!prefs.contains("key")) return null
        // Older installations have no digest: kept now, while the key can still be read.
        return synchronized(writing) {
            prefs.getString("keyDigest", null) ?: get(context)?.let { k ->
                val d = try { digest(k) } finally { k.fill(0) }
                prefs.edit().putString("keyDigest", d).commit()
                d
            }
        }?.let(::nameOf)
    }

    /** The [generation] [key] has wherever it is installed. */
    fun generationOf(key: ByteArray): String = nameOf(digest(key))

    private fun nameOf(digest: String): String = VaultCrypto.hex(
        MessageDigest.getInstance("SHA-256").digest("vb pcvault generation $digest".toByteArray()).copyOf(16))

    private fun digest(key: ByteArray) =
        Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(key), Base64.NO_WRAP)

    /** A verifier also works after Keystore invalidation, when the wrapped key cannot be opened. */
    fun matchesInstalled(context: Context, candidate: ByteArray): Boolean? {
        val expected = sp(context).getString("keyDigest", null)
        if (expected != null) return digest(candidate) == expected
        // Older installations have no verifier. Compare the key directly if still readable.
        return get(context)?.let { MessageDigest.isEqual(it, candidate) }
    }

    /**
     * Why the installed key can't make way for [next] (null: for no key at all), or null when it can.
     * The same key again is always fine: that is how an unreadable one is restored.
     */
    fun refusal(context: Context, next: ByteArray?): KeyDependents.Refusal? {
        val installed = named(context)
        val nextName = next?.let(::generationOf)
        if (nextName != null && nextName == installed) return null
        val needed = KeyDependents.neededBy(context, installed, nextName)
        val sent = sentWithInstalled(context, installed != null, next)
        return if (needed.isEmpty() && !sent) null else KeyDependents.Refusal(needed, sent, keyGone = installed == null,
            keyUnreadable = has(context) && get(context)?.also { it.fill(0) } == null)
    }

    /** Whether videos sent to the PC vault (its receipts name the key's fingerprint) would be left without their key. */
    private fun sentWithInstalled(context: Context, known: Boolean, next: ByteArray?): Boolean {
        if (!has(context)) return false
        val sentWith = sp(context).all.keys.mapNotNull { k ->
            when {
                k.startsWith(SENT) -> k.removePrefix(SENT)
                k.startsWith(EXPORTED) -> k.removePrefix(EXPORTED)
                else -> null
            }
        }
        if (sentWith.isEmpty()) return false
        val key = get(context)
        if (key != null) return try { VaultCrypto.fingerprint(key) in sentWith } finally { key.fill(0) }
        // Unreadable: any receipt may be its own. One too old to have a digest is the key that comes back
        // if a receipt names that one.
        return known || next == null || VaultCrypto.fingerprint(next) !in sentWith
    }

    /** Files locked with [key] were saved outside the phone without a receipt (into a folder): a new key asks first from now on. */
    fun recordExported(context: Context, key: ByteArray) =
        sp(context).edit().putBoolean(EXPORTED + VaultCrypto.fingerprint(key), true).apply()

    /** [PcVaultExport]'s receipts. */
    private const val SENT = "lastSent_"
    private const val EXPORTED = "exported_"

    /** Still refused at the moment of the change, whatever was asked before it. */
    private fun mayGo(context: Context, next: ByteArray?, evenIfSent: Boolean): Boolean =
        refusal(context, next)?.let { it.canGoOn && evenIfSent } ?: true

    /**
     * Installs [key]. False when the phone couldn't keep it, or when it would replace a key that is
     * still needed ([refusal]). [evenIfSent]: the owner was told that videos already sent to the PC
     * vault need the old key, and goes on; it never overrides backups or videos kept only on the PC.
     */
    fun set(context: Context, key: ByteArray, evenIfSent: Boolean = false): Boolean = runCatching {
        require(key.size == VaultCrypto.KEY_BYTES)
        synchronized(changing) {
            if (!mayGo(context, key, evenIfSent)) return@runCatching false
            val wrapped = Base64.encodeToString(wrap.wrap(key), Base64.NO_WRAP)
            synchronized(writing) {
                sp(context).edit().putString("key", wrapped)
                    .putString("keyDigest", digest(key)).remove("backedUp").remove("backupVerified")
                    .remove("backupFileSaved").remove("wordsShown").commit()
            }
        }
    }.getOrDefault(false)

    // The old backedUp flag could mean the user merely viewed the words. Never treat it as verified.
    fun backedUp(context: Context) = sp(context).getBoolean("backupVerified", false)
    fun status(context: Context): String = when {
        backedUp(context) -> "recovery checked on this phone"
        sp(context).getBoolean("backupFileSaved", false) -> "backup file saved · recovery unchecked"
        sp(context).getBoolean("wordsShown", false) -> "recovery words shown · recovery unchecked"
        sp(context).getBoolean("backedUp", false) -> "earlier backup · recovery unchecked"
        else -> "not backed up yet"
    }

    fun recordFileSaved(context: Context) = sp(context).edit().putBoolean("backupFileSaved", true).apply()
    fun recordWordsShown(context: Context) = sp(context).edit().putBoolean("wordsShown", true).apply()
    fun recordVerified(context: Context) = sp(context).edit().putBoolean("backupVerified", true).apply()

    /** The PC vault's address on the home network, as last typed ("192.168.1.20:8788"). */
    fun address(context: Context): String = sp(context).getString("address", "") ?: ""
    fun setAddress(context: Context, a: String) = sp(context).edit().putString("address", a.trim()).apply()

    /** Drops the key. False, and it stays, while something still needs it ([refusal] with null; [evenIfSent] as for [set]). */
    fun forget(context: Context, evenIfSent: Boolean = false): Boolean = synchronized(changing) {
        if (!mayGo(context, null, evenIfSent)) return false
        synchronized(writing) {
            sp(context).edit().remove("key").remove("backedUp").remove("keyDigest")
                .remove("wordsShown").remove("backupFileSaved").remove("backupVerified").commit()
        }
    }
}
