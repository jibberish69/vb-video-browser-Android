package app.videobrowser.player.desk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 🤝 Pairing PCs: the one-time code shown on the phone, checking a PC's proof that it saw it, and
 * the list of paired PCs, kept wrapped by a Keystore key in storage no backup ever takes.
 * Pairing gives a PC the public library only; the private area always needs the PIN and a tap.
 */
class DeskPairing(
    private val file: File,
    private val wrap: VaultKey.Wrap,
    private val clock: () -> Long = System::currentTimeMillis,
    private val rnd: SecureRandom = SecureRandom(),
) {
    /**
     * A paired PC or TV. [midKey] makes its own media ids, so two of them can't match theirs up.
     * [kind] ("pc" or "tv") is only a label for the phone's screens: it grants nothing.
     */
    class Device(
        val id: String, val name: String, val fp: String, val midKey: ByteArray, val pairedAt: Long, val lastSeen: Long,
        val kind: String = kindOf(null, name),
    ) {
        /** How the phone names it: "PC VB Desk on DESKTOP-1", "TV VB TV 1A2B". */
        val label: String get() = (if (kind == TV) "TV " else "PC ") + name
    }

    sealed interface Result {
        /** No live code (none shown, run out, used, or stopped after wrong tries). */
        object Closed : Result
        /** Wrong proof; [stopped] when that was the last try. */
        class Failed(val stopped: Boolean) : Result
        class Paired(val device: Device, val phoneProof: ByteArray) : Result
    }

    enum class CodeState { NONE, LIVE, USED, EXPIRED, STOPPED }

    private var code: String? = null
    private var shownAt = 0L
    private var tries = 0
    private var state = CodeState.NONE
    private val devices = LinkedHashMap<String, Device>()
    private var loaded = false

    /** The PC paired last from the dialog (it shows "Paired with …" and Undo). */
    @Volatile var lastPaired: Device? = null; private set

    /** Told (on the server's thread) when the list or the code changes: screens redraw. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    /** Told when a PC is forgotten (by fingerprint), so its connections close at once. */
    val forgetListeners = CopyOnWriteArrayList<(String) -> Unit>()

    private fun told() = listeners.forEach { runCatching { it() } }

    /* ---------- 🔑 the code ---------- */

    /** A new code for the pairing dialog (the old one dies). */
    @Synchronized
    fun newCode(): String {
        val c = DeskMath.newCode(rnd)
        code = c; shownAt = clock(); tries = 0; state = CodeState.LIVE; lastPaired = null
        told()
        return c
    }

    /** The dialog closed: no code works any more. */
    @Synchronized
    fun closeCode() {
        if (state == CodeState.LIVE) state = CodeState.NONE
        code = null
    }

    @Synchronized
    fun codeState(): CodeState {
        if (state == CodeState.LIVE && clock() - shownAt >= DeskMath.CODE_LIFE_MS) { state = CodeState.EXPIRED; code = null }
        return state
    }

    /** How long the live code has left (0 when there's none). */
    @Synchronized
    fun codeLeftMs(): Long = if (codeState() == CodeState.LIVE) DeskMath.CODE_LIFE_MS - (clock() - shownAt) else 0

    /** A PC sent [proof] over a connection where the phone was [phoneFp] and it was [desktopFp]. */
    fun tryPair(proof: String?, name: String?, phoneFp: ByteArray, desktopFp: ByteArray, kind: String? = null): Result {
        var replaced: Device? = null
        val result = synchronized(this) {
            if (codeState() != CodeState.LIVE) return Result.Closed
            val c = code ?: return Result.Closed
            if (!DeskMath.checkDesktopProof(proof, c, phoneFp, desktopFp)) {
                tries++
                val stopped = tries >= DeskMath.CODE_TRIES
                if (stopped) { state = CodeState.STOPPED; code = null }
                Result.Failed(stopped)
            } else {
                state = CodeState.USED; code = null
                load()
                val fp = DeskMath.hex(desktopFp)
                val old = devices.values.firstOrNull { it.fp == fp }
                old?.let { devices.remove(it.id) }
                replaced = old
                val now = clock()
                val clean = DeskMath.cleanName(name)
                val d = Device(DeskMath.b64u(bytes(9)), clean, fp, bytes(32), now, now, kindOf(kind, clean))
                devices[d.id] = d
                save()
                lastPaired = d
                Result.Paired(d, DeskMath.phoneProof(c, phoneFp, desktopFp))
            }
        }
        // Paired again: whatever the old pairing had open (a private scope, its connections) ends.
        replaced?.let { gone -> forgetListeners.forEach { runCatching { it(gone.fp) } } }
        told()
        return result
    }

    private fun bytes(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    /* ---------- 🖥 paired PCs ---------- */

    @Synchronized
    fun devices(): List<Device> { load(); return devices.values.toList() }

    @Synchronized
    fun byFingerprint(fpHex: String): Device? { load(); return devices.values.firstOrNull { it.fp == fpHex } }

    /** Notes that this PC was here (saved at most once a minute). */
    @Synchronized
    fun seen(id: String) {
        val d = devices[id] ?: return
        val now = clock()
        if (now - d.lastSeen < 60_000) return
        devices[id] = Device(d.id, d.name, d.fp, d.midKey, d.pairedAt, now, d.kind)
        save()
    }

    fun forget(id: String) {
        val gone = synchronized(this) { load(); devices.remove(id)?.also { save() } } ?: return
        forgetListeners.forEach { runCatching { it(gone.fp) } }
        told()
    }

    fun forgetAll() {
        val gone = synchronized(this) { load(); devices.values.toList().also { devices.clear(); file.delete() } }
        gone.forEach { d -> forgetListeners.forEach { runCatching { it(d.fp) } } }
        told()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        val text = runCatching { String(wrap.unwrap(file.readBytes()), Charsets.UTF_8) }.getOrNull() ?: return
        runCatching {
            val a = JSONArray(text)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val key = DeskMath.unb64u(o.getString("midKey"))?.takeIf { it.size == 32 } ?: continue
                val name = o.optString("name")
                val d = Device(o.getString("id"), name, o.getString("fp"), key, o.optLong("pairedAt"), o.optLong("lastSeen"),
                    kindOf(o.optString("kind").takeIf { it.isNotEmpty() }, name))
                devices[d.id] = d
            }
        }
    }

    private fun save() {
        val a = JSONArray()
        devices.values.forEach { d ->
            a.put(JSONObject().put("id", d.id).put("name", d.name).put("fp", d.fp).put("midKey", DeskMath.b64u(d.midKey))
                .put("pairedAt", d.pairedAt).put("lastSeen", d.lastSeen).put("kind", d.kind))
        }
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(wrap.wrap(a.toString().toByteArray(Charsets.UTF_8)))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }

    /** 🔑 The list's lock: an AES key in Android's Keystore, apart from the PC vault's. */
    object Keystore : VaultKey.Wrap {
        private const val ALIAS = "vb_desk_wrap"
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

    companion object {
        const val PC = "pc"
        const val TV = "tv"

        /** "pc" or "tv" as sent at pairing; before M3 none was sent, and VB TV's names start "VB TV ". */
        fun kindOf(sent: String?, name: String): String = when (sent) {
            PC, TV -> sent
            else -> if (name.startsWith("VB TV ")) TV else PC
        }

        /** How the list is locked (the Keystore; swapped out in tests, which have none). */
        @Volatile var wrap: VaultKey.Wrap = Keystore
        @Volatile private var shared: DeskPairing? = null

        /** The app's one pairing state. */
        fun get(context: Context): DeskPairing = shared ?: synchronized(this) {
            shared ?: DeskPairing(File(File(context.applicationContext.noBackupFilesDir, "desk"), "devices.bin"), wrap).also { shared = it }
        }

        internal fun resetForTest() { shared = null; wrap = Keystore }
    }
}
