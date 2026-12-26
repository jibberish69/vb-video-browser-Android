package app.videobrowser.player.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import app.videobrowser.player.data.TrustedApps
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * ⬆ Is a picked APK an update of this app: the same package, signed by the same certificates, and a
 * higher version. Nothing else is ever handed to Android to install. The file is copied into the
 * app's own no-backup storage first and the copy is what's checked and installed, so nothing outside
 * can swap it in between.
 */
object ApkCheck {
    /** What an APK (or the installed app) says it is. [certs]: the SHA-256 of each current signer. */
    data class Identity(val packageName: String, val certs: Set<String>, val versionCode: Long, val versionName: String)

    enum class Reason { UNREADABLE, WRONG_APP, DIFFERENT_SIGNER, SAME_VERSION, OLDER_VERSION }

    sealed class Verdict {
        data class Update(val apk: Identity) : Verdict()
        data class Refused(val reason: Reason, val text: String) : Verdict()
    }

    /** The whole decision. [apk] null: Android couldn't read the file as an app. */
    fun decide(apk: Identity?, installed: Identity): Verdict = when {
        apk == null || apk.packageName.isEmpty() ->
            refused(Reason.UNREADABLE, "Android can't read that file as an app. It may be damaged or only partly downloaded.")
        apk.packageName != installed.packageName ->
            refused(Reason.WRONG_APP, "That file is a different app (${apk.packageName}), not VB Player.")
        // No certificate at all never counts as the same signer.
        apk.certs.isEmpty() || apk.certs != installed.certs ->
            refused(Reason.DIFFERENT_SIGNER, "That file isn't signed with the same key as this VB Player, so it can't be trusted as its update.")
        apk.versionCode == installed.versionCode ->
            refused(Reason.SAME_VERSION, "That file is the version you already have (${apk.said()}).")
        apk.versionCode < installed.versionCode ->
            refused(Reason.OLDER_VERSION, "That file is an older version (${apk.said()}). You have ${installed.said()}.")
        else -> Verdict.Update(apk)
    }

    private fun refused(reason: Reason, text: String) = Verdict.Refused(reason, text)

    /** "4.22.0, build 84". */
    fun Identity.said() = if (versionName.isEmpty()) "build $versionCode" else "$versionName, build $versionCode"

    /** This app as installed now. */
    fun installed(context: Context): Identity =
        identity(context.packageManager.getPackageInfo(context.packageName, flags()))

    /** The APK in [file], or null when Android can't read it. Slow: never on the main thread. */
    fun read(context: Context, file: File): Identity? = runCatching {
        context.packageManager.getPackageArchiveInfo(file.path, flags())?.let(::identity)
    }.getOrNull()

    fun verify(context: Context, file: File): Verdict = decide(read(context, file), installed(context))

    /**
     * Android 9 reads an APK file's certificates only when the older flag is there too, so both are
     * asked for from Android 9 on.
     */
    @Suppress("DEPRECATION")
    internal fun flags(sdk: Int = Build.VERSION.SDK_INT): Int =
        if (sdk >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    internal fun identity(info: PackageInfo): Identity {
        // The signers the APK carries now, never the ones of its key's past.
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return Identity(
            info.packageName.orEmpty(),
            signers.orEmpty().filterNotNull().map { TrustedApps.sha256(it.toByteArray()) }.toSet(),
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(),
            info.versionName.orEmpty(),
        )
    }

    // ---- The copy

    /** Bigger than any VB Player: a video picked by mistake is never copied whole. */
    const val MAX_BYTES = 1L shl 30

    class NotAnApk : IOException("not an APK")

    fun dir(context: Context) = File(context.noBackupFilesDir, "update")

    /** Copies [uri] into the app's own storage; throws, leaving nothing behind, when it can't. */
    fun copy(context: Context, uri: Uri): File {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("can't open the file")
        return input.use { copy(it, dir(context)) }
    }

    internal fun copy(input: InputStream, dir: File, max: Long = MAX_BYTES): File {
        dir.mkdirs()
        val file = File.createTempFile("picked", ".apk", dir)
        try {
            file.outputStream().use { out ->
                val buf = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    // The first bytes whole (a stream may give them one by one): an APK is a zip file.
                    var n = 0
                    while (n < 4) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                    if (total == 0L && !(n >= 4 && buf[0] == 'P'.code.toByte() && buf[1] == 'K'.code.toByte())) throw NotAnApk()
                    if (n == 0) break
                    total += n
                    if (total > max) throw NotAnApk()
                    out.write(buf, 0, n)
                }
            }
            return file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    /** The copy named [name] (kept across a restart of the screen), only ever one of ours. */
    fun kept(context: Context, name: String?): File? =
        name?.takeIf { it == File(it).name }?.let { File(dir(context), it) }?.takeIf { it.isFile }

    /** Every copy goes. */
    fun clean(context: Context) { dir(context).listFiles()?.forEach { it.delete() } }
}
