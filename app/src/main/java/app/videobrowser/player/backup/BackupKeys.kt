package app.videobrowser.player.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.ChunkHashes
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🔑 The keys and files of the PC backups on the phone (docs/ROADMAP-5.md §3.4), all under
 * `noBackupFilesDir/backup/`, which no cloud backup takes:
 *
 * - every file here is wrapped with one Keystore AES-GCM key (alias `vb_backup_wrap`), as the list
 *   of paired PCs is;
 * - `Bk` (`bk.bin`): 32 random bytes that seal the records file of each backup while the phone has
 *   no PC-vault key, so there is always a sealed records file. Only this phone can open those;
 * - the meta each private video was sealed with (`meta/`): it may never change under one `fileId`
 *   (§1.5.1), while the video's clips and tags do, so it is kept as it was. Named and sealed with
 *   `Dk`, so neither the file's name nor its text says anything.
 */
object BackupKeys {
    object Keystore : VaultKey.Wrap {
        private const val ALIAS = "vb_backup_wrap"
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

    /** How the files are locked (the Keystore; swapped out in tests, which have none). */
    @Volatile var wrap: VaultKey.Wrap = Keystore

    fun dir(c: Context) = File(c.noBackupFilesDir, "backup")

    /** What [f] holds, or null: no such file, or it can't be unlocked any more. */
    fun read(f: File): ByteArray? = if (!f.isFile) null else runCatching { open(f) }.getOrNull()

    /** What [f] holds. Throws whatever kept it from being read or unlocked. */
    fun open(f: File): ByteArray = wrap.unwrap(f.readBytes())

    /** Writes [plain] to [f], locked, in one step and synced. Throws when it can't. */
    fun write(f: File, plain: ByteArray) = replace(f, wrap.wrap(plain))

    private val replacing = Any()

    /** One at a time, whoever writes; [f] is the old file or the new one, never neither. */
    internal fun replace(f: File, bytes: ByteArray) = synchronized(replacing) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Unit
    }

    private fun bkFile(c: Context) = File(dir(c), "bk.bin")

    /** `Bk`, or null when there is none yet, or it can't be unlocked any more. */
    fun bk(c: Context): ByteArray? = read(bkFile(c))?.takeIf { it.size == VaultCrypto.KEY_BYTES }

    /** `Bk`, made the first time (and when the old one can't be unlocked any more). */
    @Synchronized
    fun bkOrMake(c: Context): ByteArray = bk(c) ?: VaultCrypto.newKey().also { write(bkFile(c), it) }

    /* ---------- the hashes of what was sealed (§1.5.1) ---------- */

    private var hashesOf: Pair<String, ChunkHashes>? = null

    /** The records of every sealed chunk, or null when the phone can keep no `Dk`. */
    @Synchronized
    fun hashes(c: Context): ChunkHashes? {
        val id = DerivedKey.id(c) ?: return null
        val dir = ChunkHashes.dirIn(c.noBackupFilesDir)
        val name = "$id|$dir"
        hashesOf?.let { (n, h) -> if (n == name) return h }
        val dk = DerivedKey.key(c) ?: return null
        return try { ChunkHashes(dir, dk).also { hashesOf = name to it } } finally { dk.fill(0) }
    }

    /* ---------- the meta a video was sealed with ---------- */

    private fun metaFile(c: Context, fileId: ByteArray): File? =
        DerivedKey.hmac(c, "vb backup meta name".toByteArray() + fileId)?.let { File(File(dir(c), "meta"), VaultCrypto.hex(it) + ".bin") }

    private fun metaCipher(c: Context, mode: Int, fileId: ByteArray, nonce: ByteArray): Cipher? {
        val k = DerivedKey.hmac(c, "vb backup meta key".toByteArray() + fileId) ?: return null
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce)); updateAAD(fileId) }
    }

    fun saveMeta(c: Context, fileId: ByteArray, meta: ByteArray) {
        val nonce = VaultCrypto.randomBytes(12)
        val f = checkNotNull(metaFile(c, fileId)); val x = checkNotNull(metaCipher(c, Cipher.ENCRYPT_MODE, fileId, nonce))
        replace(f, nonce + x.doFinal(meta))
    }

    fun meta(c: Context, fileId: ByteArray): ByteArray? = runCatching {
        val b = metaFile(c, fileId)!!.readBytes()
        metaCipher(c, Cipher.DECRYPT_MODE, fileId, b.copyOf(12))!!.doFinal(b, 12, b.size - 12)
    }.getOrNull()

    fun dropMeta(c: Context, fileId: ByteArray) { metaFile(c, fileId)?.delete() }

    @Synchronized internal fun resetForTest() { hashesOf = null; wrap = Keystore }
}
