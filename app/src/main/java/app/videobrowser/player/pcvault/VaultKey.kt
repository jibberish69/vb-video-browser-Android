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
 *
 * **Moving to a new key** ([Reseal]) goes through two more places here, wrapped as the key is: the
 * *next* key waits in one until its backup was checked, and is then installed while the one
 * before it takes the other, in a single write. That *earlier* key stays until the owner lets it go,
 * and can't be let go while anything still opens only with it.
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
        val needed = KeyDependents.neededBy(context, installed, nextName, earlierGeneration(context))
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

    /* ---------- moving to a new key ---------- */

    private const val NEXT = "next"
    private const val EARLIER = "earlier"

    private fun slot(context: Context, name: String): ByteArray? = runCatching {
        wrap.unwrap(Base64.decode(sp(context).getString(name, null) ?: return null, Base64.NO_WRAP)).takeIf { it.size == VaultCrypto.KEY_BYTES }
    }.getOrNull()

    /** The key waiting to take over, or null. Nothing is ever sealed with it before it does. */
    fun next(context: Context): ByteArray? = slot(context, NEXT)
    fun hasNext(context: Context) = sp(context).contains(NEXT)
    fun nextVerified(context: Context) = hasNext(context) && sp(context).getBoolean("nextVerified", false)
    fun recordNextVerified(context: Context) = synchronized(changing) { if (hasNext(context)) sp(context).edit().putBoolean("nextVerified", true).commit() }

    /** The key before the installed one, kept for what is still sealed with it; null when there is none, or it can't be read. */
    fun earlier(context: Context): ByteArray? = slot(context, EARLIER)
    fun hasEarlier(context: Context) = sp(context).contains(EARLIER)
    /** The earlier key's [generation], also when it can't be read. */
    fun earlierGeneration(context: Context): String? = sp(context).getString("earlierDigest", null)?.let(::nameOf)

    /** Every key a file on the PC may be sealed with, the installed one first. The caller zeroes them. */
    fun openers(context: Context): List<ByteArray> = listOfNotNull(get(context), earlier(context))

    /** Can a move to a new key begin: the key can be read, no earlier move is unfinished, and every file can follow? */
    fun canMove(context: Context): Boolean =
        !hasEarlier(context) && KeyDependents.canMove() && get(context)?.also { it.fill(0) } != null

    /** Keeps [key] as the next one. False: it wasn't kept, and nothing changed. */
    fun prepare(context: Context, key: ByteArray): Boolean = runCatching {
        require(key.size == VaultCrypto.KEY_BYTES)
        synchronized(changing) {
            if (hasNext(context) || !canMove(context) || generationOf(key) == generation(context)) return@runCatching false
            val wrapped = Base64.encodeToString(wrap.wrap(key), Base64.NO_WRAP)
            val kept = sp(context).edit().putString(NEXT, wrapped).putString("nextDigest", digest(key)).putBoolean("nextVerified", false).commit() &&
                next(context)?.let { k -> MessageDigest.isEqual(k, key).also { k.fill(0) } } == true
            if (!kept) dropSlot(context, NEXT)
            kept
        }
    }.getOrDefault(false)

    /** The owner stays with the key there is. The next one goes, unless something was sealed with it after all. */
    fun dropNext(context: Context): Boolean = synchronized(changing) {
        val name = sp(context).getString("nextDigest", null)?.let(::nameOf)
        if (name != null && KeyDependents.names(context, name)) false else dropSlot(context, NEXT)
    }

    private fun dropSlot(context: Context, name: String): Boolean = synchronized(writing) {
        sp(context).edit().remove(name).remove(name + "Digest").remove(name + "Verified").commit()
    }

    /**
     * Installs the next key and keeps the one it replaces as the earlier, in one write: whatever stops the
     * phone, it has both, before and after. Only once the next one's backup was checked, and only
     * while both can really be read. False: everything is as it was.
     */
    fun useNext(context: Context): Boolean = runCatching {
        synchronized(changing) {
            if (!nextVerified(context) || !canMove(context)) return@runCatching false
            val prefs = sp(context)
            val new = next(context) ?: return@runCatching false
            val old = get(context) ?: run { new.fill(0); return@runCatching false }
            try {
                val was = prefs.getString("key", null)!!; val wasDigest = prefs.getString("keyDigest", null)
                val coming = prefs.getString(NEXT, null)!!
                if (digest(new) != prefs.getString("nextDigest", null) || (wasDigest != null && digest(old) != wasDigest)) return@runCatching false
                KeyDependents.moving(context)
                val flags = listOf("backedUp", "backupVerified", "backupFileSaved", "wordsShown").associateWith { prefs.getBoolean(it, false) }
                val done = synchronized(writing) {
                    prefs.edit().putString(EARLIER, was).putString("earlierDigest", digest(old))
                        .putString("key", coming).putString("keyDigest", digest(new))
                        .remove(NEXT).remove("nextDigest").remove("nextVerified")
                        .remove("backedUp").remove("backupFileSaved").remove("wordsShown").putBoolean("backupVerified", true).commit().also { ok ->
                            // Not on the disk: as after a restart, the key is still the old one.
                            if (!ok) prefs.edit().putString("key", was).putString("keyDigest", digest(old)).remove(EARLIER).remove("earlierDigest")
                                .putString(NEXT, coming).putString("nextDigest", digest(new)).putBoolean("nextVerified", true)
                                .apply { flags.forEach { (k, v) -> if (v) putBoolean(k, true) else remove(k) } }.commit()
                        }
                }
                if (done) KeyDependents.moving(context)
                done
            } finally { new.fill(0); old.fill(0) }
        }
    }.getOrDefault(false)

    /** Why the earlier key can't simply be let go, or null when nothing known needs it. */
    fun earlierRefusal(context: Context): KeyDependents.Refusal? {
        val name = earlierGeneration(context) ?: return null
        val needed = KeyDependents.holding(context, name)
        val key = earlier(context)
        // One that can't be read can't be told from the receipts: any may be its own.
        val sent = try { sp(context).all.keys.any { k -> (k.startsWith(SENT) || k.startsWith(EXPORTED)) && (key == null || k.endsWith("_" + VaultCrypto.fingerprint(key))) } }
            finally { key?.fill(0) }
        return if (needed.isEmpty() && !sent) null else KeyDependents.Refusal(needed, sent, keyUnreadable = key == null)
    }

    /** The owner lets the earlier key go. False, and it stays, while a file needs it; [evenIfSent] as for [set]. */
    fun forgetEarlier(context: Context, evenIfSent: Boolean = false): Boolean = synchronized(changing) {
        if (earlierRefusal(context)?.let { it.canGoOn && evenIfSent } == false) false else dropSlot(context, EARLIER)
    }

    /** Puts the earlier key back from its backup, when this phone can't read it any more. Only that very key. */
    fun restoreEarlier(context: Context, key: ByteArray): Boolean = runCatching {
        synchronized(changing) {
            if (!hasEarlier(context) || generationOf(key) != earlierGeneration(context)) return@runCatching false
            val wrapped = Base64.encodeToString(wrap.wrap(key), Base64.NO_WRAP)
            synchronized(writing) { sp(context).edit().putString(EARLIER, wrapped).commit() }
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
