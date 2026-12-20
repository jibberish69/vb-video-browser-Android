package app.videobrowser.player.data

import android.app.Activity
import android.util.Base64
import android.view.WindowManager
import java.security.SecureRandom
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Which PIN was typed: the real one, the 🎭 decoy one, or neither. */
enum class PinKind { REAL, DECOY, WRONG }

/**
 * Why the private area locks. Only the phone's own lock button, its quick lock, a PIN change and
 * (when set) the screen turning off end what PCs and TVs have open (docs/DESK.md §8.12.3).
 */
enum class LockCause { AUTO, SCREEN_OFF, MANUAL, PIN_CHANGED }

/**
 * The private area's lock: a PIN (kept only as a salted hash) and an "unlocked" session that
 * ends as soon as no private screen is showing (leaving the app, or the screen turning off), or,
 * with ⚙ Lock timer, that long after (coming back sooner, it's still open).
 */
object Privacy {
    private const val ITERATIONS = 20_000

    fun hasPin(): Boolean = Prefs.pinHash.isNotEmpty()

    /** 4 to 8 digits. */
    fun isValidPin(pin: String) = pin.length in 4..8 && pin.all { it in '0'..'9' }

    fun setPin(pin: String) {
        require(isValidPin(pin))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        Prefs.pinSalt = Base64.encodeToString(salt, Base64.NO_WRAP)
        Prefs.pinHash = Base64.encodeToString(hash(pin, salt), Base64.NO_WRAP)
        hooks(LockCause.PIN_CHANGED)
    }

    fun check(pin: String): Boolean {
        if (!hasPin() || !isValidPin(pin)) return false
        val salt = runCatching { Base64.decode(Prefs.pinSalt, Base64.NO_WRAP) }.getOrNull() ?: return false
        val want = runCatching { Base64.decode(Prefs.pinHash, Base64.NO_WRAP) }.getOrNull() ?: return false
        return MessageDigest.isEqual(hash(pin, salt), want)
    }

    /* ---------- 🎭 the decoy PIN ---------- */

    fun hasDecoy() = Prefs.decoyHash.isNotEmpty()

    /** A second PIN that opens an empty-looking private area. Never the same as the real one. */
    fun setDecoyPin(pin: String) {
        require(isValidPin(pin) && !check(pin))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        Prefs.decoySalt = Base64.encodeToString(salt, Base64.NO_WRAP)
        Prefs.decoyHash = Base64.encodeToString(hash(pin, salt), Base64.NO_WRAP)
        hooks(LockCause.PIN_CHANGED)
    }

    fun clearDecoy() { Prefs.decoySalt = ""; Prefs.decoyHash = ""; hooks(LockCause.PIN_CHANGED) }

    fun checkDecoy(pin: String): Boolean {
        if (!hasDecoy() || !isValidPin(pin)) return false
        val salt = runCatching { Base64.decode(Prefs.decoySalt, Base64.NO_WRAP) }.getOrNull() ?: return false
        val want = runCatching { Base64.decode(Prefs.decoyHash, Base64.NO_WRAP) }.getOrNull() ?: return false
        return MessageDigest.isEqual(hash(pin, salt), want)
    }

    /**
     * Opens with [pin]: the real PIN opens the private area; the decoy PIN opens it looking empty
     * ([decoy]). False for any other.
     */
    fun open(pin: String): Boolean = when (classify(pin)) {
        PinKind.REAL -> { unlock(); true }
        PinKind.DECOY -> { unlock(decoy = true); true }
        PinKind.WRONG -> false
    }

    /** Stands in for a PIN or a decoy PIN that isn't set, so the time taken never shows which exist. */
    private val DUMMY_SALT = ByteArray(16) { (0x5A xor (it * 37)).toByte() }
    private val DUMMY_HASH = ByteArray(32) { (0xA5 xor (it * 11)).toByte() }

    private fun decode(s: String): ByteArray? = if (s.isEmpty()) null else runCatching { Base64.decode(s, Base64.NO_WRAP) }.getOrNull()

    /**
     * Which PIN [pin] is, with no side effects: nothing opens, nothing is counted or noted, and
     * the [unlocked] getter (which may lock) isn't read. Both hashes are always worked out (against
     * a fixed stand-in when no PIN or no decoy is set), so the time is the same whichever matched.
     */
    fun classify(pin: String): PinKind {
        val valid = isValidPin(pin)
        val typed = if (valid) pin else "00000000"
        val realSalt = decode(Prefs.pinSalt); val realWant = decode(Prefs.pinHash)
        val decoySalt = decode(Prefs.decoySalt); val decoyWant = decode(Prefs.decoyHash)
        val real = MessageDigest.isEqual(hash(typed, realSalt ?: DUMMY_SALT), realWant ?: DUMMY_HASH)
        val dec = MessageDigest.isEqual(hash(typed, decoySalt ?: DUMMY_SALT), decoyWant ?: DUMMY_HASH)
        return when {
            !valid || realSalt == null || realWant == null -> PinKind.WRONG
            real -> PinKind.REAL
            dec && decoySalt != null && decoyWant != null -> PinKind.DECOY
            else -> PinKind.WRONG
        }
    }

    /** How many PIN hashes were worked out (for tests: [classify] always does two). */
    @Volatile internal var hashCount = 0L
        private set

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        hashCount++
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256)).encoded
    }

    /* ---------- the unlocked session ---------- */

    /** Open now (the lock timer, if it ran out while away, locks it first). */
    var unlocked = false
        private set
        get() {
            if (field && showing == 0 && leftAt > 0 && android.os.SystemClock.elapsedRealtime() - leftAt >= allowMs) lock()
            return field
        }
    private var showing = 0
    /** When the last private screen went away (the lock timer counts from there); 0 while one shows. */
    private var leftAt = 0L
    /** How long after [leftAt] it stays open: the lock timer, or a system screen's short grace. */
    private var allowMs = 0L

    /** Left for a system screen (the folder picker, Android's settings): open this long at most, if the lock timer is shorter. */
    const val SYSTEM_SCREEN_MS = 3 * 60_000L

    /**
     * 🎭 Opened with the decoy PIN: everything private looks empty (lists read nothing, the phone
     * isn't searched for hidden files). Nothing private is changed; the real PIN or a fingerprint
     * opens it as it is.
     */
    var decoy = false
        private set

    fun unlock(decoy: Boolean = false) { unlocked = true; leftAt = 0L; this.decoy = decoy }

    /** Run when the private area locks (what the screens keep ready of it is dropped). */
    @Volatile var lockHook: (() -> Unit)? = null

    /** Told after [lockHook], on every lock (and on PIN changes, without locking), with why. */
    val lockHooks = java.util.concurrent.CopyOnWriteArrayList<(LockCause) -> Unit>()

    private fun hooks(cause: LockCause) = lockHooks.forEach { h -> runCatching { h(cause) } }

    fun lock(cause: LockCause = LockCause.AUTO) {
        lockHook?.let { runCatching { it() } }
        hooks(cause)
        unlocked = false
        leftAt = 0L
        decoy = false
    }

    /** What a private list shows: nothing in a decoy session. */
    fun <T> shown(list: List<T>): List<T> = if (decoy) emptyList() else list

    /** The choices for ⚙ Lock timer, in milliseconds (0: at once). */
    val lockTimes = listOf(0L, 60_000L, 5 * 60_000L, 15 * 60_000L)

    /**
     * For each private screen. [start] returns false (and closes the screen) when the area is
     * locked; [stop] locks it once no private screen is left showing.
     */
    class Guard(private val activity: Activity) {
        private var counted = false
        private var expectReturn = false

        /** Leaving for a moment on purpose (Android settings, the folder picker): don't lock. */
        fun expectReturn() { expectReturn = true }

        fun create() {
            // No screenshots, and a blank preview in the recent-apps list (unless ⚙ allows screenshots here).
            if (Prefs.privateScreenshots && !Prefs.secureEverywhere) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        fun start(): Boolean {
            expectReturn = false
            if (!unlocked) {
                activity.finish()
                return false
            }
            if (!counted) { counted = true; showing++ }
            leftAt = 0L
            QuickLock.showing(activity)
            return true
        }

        fun stop() {
            QuickLock.gone(activity)
            if (counted) { counted = false; showing = maxOf(0, showing - 1) }
            if (showing == 0 && !activity.isChangingConfigurations) {
                when {
                    // Off to a system screen on purpose: open while it's used, but only for a while (left
                    // from there for Home, it locks like any other leaving once that's up).
                    expectReturn -> if (unlocked) { leftAt = android.os.SystemClock.elapsedRealtime(); allowMs = maxOf(Prefs.lockAfterMs, SYSTEM_SCREEN_MS) }
                    // ⚙ Lock timer: still open for a while (the screen turning off locks it anyway, see VBApp).
                    Prefs.lockAfterMs > 0 && unlocked -> { leftAt = android.os.SystemClock.elapsedRealtime(); allowMs = Prefs.lockAfterMs }
                    else -> lock()
                }
            }
        }
    }

    /** For tests. */
    fun resetForTest() { unlocked = false; showing = 0; leftAt = 0L; allowMs = 0L; decoy = false; QuickLock.resetForTest() }
}
