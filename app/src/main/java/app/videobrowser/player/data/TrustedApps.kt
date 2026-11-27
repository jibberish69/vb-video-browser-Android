package app.videobrowser.player.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 🔐 The apps a private-area video may be opened in. Each is known by its package and the
 * SHA-256 of the certificate it is signed with, so another app using the same package name
 * can't receive one. A new build signed with another key is trusted only once the person says so.
 */
object TrustedApps {
    class App(val pkg: String, val label: String, val glyph: String, val what: String, val pins: Set<String>)

    val known = listOf(
        App(
            "com.robert.astra.vbplayer", "Astra VB Player", "🔐", "to watch",
            setOf("b4f16cbc325e3769092caa4ac8029b8523b31175c1ffb0ce0935c8ca6507b4ae"),
        ),
        App(
            "com.robert.clipcutter", "Clip Cutter", "✂", "to cut clips",
            // Signed with a development key: a build made elsewhere has another, and is asked about.
            setOf("369ebc05510d274c5417aa56951c4336b578b959083eceeb7cb9ee2841a744c4"),
        ),
    )

    enum class Status { TRUSTED, NEW_KEY, NOT_INSTALLED }

    fun app(pkg: String?): App? = known.firstOrNull { it.pkg == pkg }

    /** The SHA-256 (lowercase hex) of each certificate the installed package is signed with; null if not installed. */
    fun certificates(context: Context, pkg: String): Set<String>? {
        val pm = context.packageManager
        val certs: List<ByteArray> = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return null
                // A key rotated in the past still counts only as the current one.
                (if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory?.takeLast(1)?.toTypedArray())
                    ?.map { it.toByteArray() } ?: emptyList()
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures?.map { it.toByteArray() } ?: emptyList()
            }
        }.getOrElse { return null }
        return certs.map { sha256(it) }.toSet()
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Keys the person accepted for an app ("package:sha256"), besides the ones VB Player knows. */
    private fun accepted(): Set<String> = Prefs.trustedKeys

    fun status(context: Context, app: App): Status {
        val certs = certificates(context, app.pkg) ?: return Status.NOT_INSTALLED
        if (certs.isEmpty()) return Status.NEW_KEY
        val ok = app.pins + accepted().filter { it.startsWith(app.pkg + ":") }.map { it.substringAfter(':') }
        // Every signer must be one it trusts.
        return if (certs.all { it in ok }) Status.TRUSTED else Status.NEW_KEY
    }

    /** Trusts the key the installed build of [app] is signed with now (the person was asked). */
    fun accept(context: Context, app: App) {
        val certs = certificates(context, app.pkg) ?: return
        Prefs.trustedKeys = Prefs.trustedKeys + certs.map { "${app.pkg}:$it" }
    }

    /** Is [pkg] one of these apps, installed and signed with a key VB Player trusts? */
    fun isTrusted(context: Context, pkg: String?): Boolean = app(pkg)?.let { status(context, it) == Status.TRUSTED } == true

    /** The apps installed now, with whether they're trusted. */
    fun installed(context: Context): List<Pair<App, Status>> =
        known.map { it to status(context, it) }.filter { it.second != Status.NOT_INSTALLED }

    /** For showing a key: its first and last 8 characters. */
    fun shortKey(sha: String) = if (sha.length > 16) sha.take(8) + "…" + sha.takeLast(8) else sha
}
