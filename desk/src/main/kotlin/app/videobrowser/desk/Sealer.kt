package app.videobrowser.desk

/**
 * 🔐 How VB Desk keeps a small secret (the identity's password, the paired phones) on disk
 * (docs/DESK.md §3.4).
 *
 * - On Windows: sealed by DPAPI (`CryptProtectData`, this Windows user only, with the entropy
 *   `vbdesk-identity-v1`), through JNA's `Crypt32Util`. JNA already comes with vlcj, so this
 *   adds no library. Another Windows user, or the disk in another PC, can't open it.
 * - On Windows when DPAPI can't be reached: [Unavailable]. Nothing is read or written, and the
 *   files already there are left alone (never quietly saved unsealed instead).
 * - Elsewhere (a development machine): as it is, in a file only this user can read (0600 in a
 *   0700 folder).
 *
 * [suffix] goes on the file name, so a sealed file is never read as a plain one.
 */
interface Sealer {
    val suffix: String
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray

    /** No sealing: the file's own permissions protect it. Not used on Windows. */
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

    /** Windows, but DPAPI didn't work: everything fails with [Broken], and nothing is written. */
    class Unavailable(val reason: String) : Sealer {
        override val suffix = Dpapi.suffix
        override fun seal(plain: ByteArray): ByteArray = throw Broken(reason)
        override fun open(sealed: ByteArray): ByteArray = throw Broken(reason)
    }

    /** The secret store can't be used on this PC right now (DPAPI failed). The files stay as they are. */
    class Broken(reason: String) : Exception("Windows couldn't protect VB Desk's key ($reason)")

    companion object {
        /** True when [s] can seal and open now. */
        fun works(s: Sealer): Boolean = runCatching {
            val probe = byteArrayOf(1, 2, 3)
            s.open(s.seal(probe)).contentEquals(probe)
        }.getOrDefault(false)

        @Volatile private var working: Sealer? = null

        /**
         * DPAPI on Windows ([Unavailable] when it fails: fail closed), [Plain] elsewhere. Only a
         * sealer that works is kept: after a failure, the next call asks DPAPI again (so "Try
         * again" can work once Windows has finished signing in).
         */
        fun forThisPc(): Sealer = working ?: pick(DeskFiles.isWindows).also { if (it !is Unavailable) working = it }

        internal fun pick(windows: Boolean, dpapi: Sealer = Dpapi): Sealer {
            if (!windows) return Plain
            val failure = runCatching {
                val probe = byteArrayOf(1, 2, 3)
                check(dpapi.open(dpapi.seal(probe)).contentEquals(probe)) { "probe" }
            }.exceptionOrNull() ?: return dpapi
            return Unavailable(failure::class.simpleName ?: "DPAPI")
        }
    }
}
