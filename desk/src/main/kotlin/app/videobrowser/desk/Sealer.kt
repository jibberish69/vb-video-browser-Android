package app.videobrowser.desk

/**
 * 🔐 How VB Desk keeps a small secret (the identity's password, the paired phones) on disk
 * (docs/DESK.md §3.4).
 *
 * - On Windows: sealed by DPAPI (`CryptProtectData`, this Windows user only, with the entropy
 *   `vbdesk-identity-v1`), through JNA's `Crypt32Util`. JNA already comes with vlcj, so this
 *   adds no library. Another Windows user, or the disk in another PC, can't open it.
 * - Elsewhere, or when DPAPI can't be reached: as it is, in a file only this user can read
 *   (0600 in a 0700 folder; an owner-only access list on Windows).
 *
 * [suffix] goes on the file name, so a sealed file is never read as a plain one.
 */
interface Sealer {
    val suffix: String
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray

    /** No sealing: the file's own permissions protect it. */
    object Plain : Sealer {
        override val suffix = ""
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }

    /** Windows DPAPI for the current user. */
    object Dpapi : Sealer {
        private val ENTROPY = "vbdesk-identity-v1".toByteArray(Charsets.US_ASCII)
        private const val UI_FORBIDDEN = 0x1
        override val suffix = ".dpapi"
        override fun seal(plain: ByteArray): ByteArray =
            com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(plain, ENTROPY, UI_FORBIDDEN, "VB Desk", null)
        override fun open(sealed: ByteArray): ByteArray =
            com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(sealed, ENTROPY, UI_FORBIDDEN, null)
    }

    companion object {
        /** DPAPI when this is Windows and it works (tried once), else [Plain]. */
        val forThisPc: Sealer by lazy {
            if (!DeskFiles.isWindows) Plain
            else runCatching {
                val probe = byteArrayOf(1, 2, 3)
                check(Dpapi.open(Dpapi.seal(probe)).contentEquals(probe))
                Dpapi
            }.getOrDefault(Plain)
        }
    }
}
