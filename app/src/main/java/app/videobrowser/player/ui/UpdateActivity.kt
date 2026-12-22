package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.update.AfterUpdate
import app.videobrowser.player.update.ApkCheck
import app.videobrowser.player.update.ApkCheck.said
import app.videobrowser.player.update.UpdateInstaller
import app.videobrowser.player.update.UpdateState
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.io.File

/**
 * ⬆ Updating VB Player from an APK file the owner downloaded: pick it, see that it really is a newer
 * VB Player, turn off Samsung's Auto Blocker for the while, install. Nothing is downloaded here.
 */
class UpdateActivity : VBActivity() {
    private enum class Stage { PICK, CHECKING, READY, INSTALLING, DONE }

    private var stage = Stage.PICK
    /** The checked copy, and what it is (READY and INSTALLING). */
    private var copy: File? = null
    private var apk: ApkCheck.Identity? = null
    /** What went wrong last, over the steps. */
    private var problem: String? = null
    /** The last try may have been stopped by Auto Blocker: its step stands out. */
    private var blamed = false
    /** Android's install question was opened: seen again without an answer, it can be asked for again. */
    private var asked = false
    /** Android replaced the app under this screen and made it anew: the new version is what's running. */
    private var updated = false
    private lateinit var body: LinearLayout

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) picked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Secure.apply(this)
        screens++
        updated = savedInstanceState != null && (savedInstanceState.getBoolean(UPDATED) || wentThrough())
        if (updated) {
            // The copy is what's installed now: checked again, it would only be refused as the same version.
            ApkCheck.clean(this)
            stage = Stage.DONE
        }
        val kept = if (updated) null else ApkCheck.kept(this, savedInstanceState?.getString(COPY))
        // A new visit: whatever an earlier one left (the app was ended meanwhile) goes.
        if (savedInstanceState == null && screens == 1) {
            ApkCheck.clean(this)
            UpdateInstaller.abandonOld(this)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("⬆ Update from an APK file", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@UpdateActivity).apply { addView(body) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // Android may end the app while its "Install unknown apps" switch is changed: the copy is checked again.
        if (kept != null) check { kept } else paint()
    }

    /** Did the update started here go in? */
    private fun wentThrough(): Boolean {
        val from = UpdateState(this).record?.from ?: return false
        return runCatching { ApkCheck.installed(this).versionCode > from }.getOrDefault(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        copy?.let { outState.putString(COPY, it.name) }
        outState.putBoolean(UPDATED, updated)
    }

    override fun onResume() {
        super.onResume()
        Secure.apply(this) // the setting may have changed meanwhile
        paint() // back from Android's settings: the switch there may have been turned on
        UpdateInstaller.listener = ::happened
        // Only then: with Android's answer still on its way, it would forget the install the answer is for.
        if (updated) AfterUpdate.check(this)
    }

    override fun onPause() {
        UpdateInstaller.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        screens--
        // Left for good: the copy goes, and so does an install not yet answered.
        if (isFinishing) {
            if (!open) ApkCheck.clean(this)
            UpdateInstaller.abandonOld(this)
        }
        super.onDestroy()
    }

    internal fun picked(uri: Uri) {
        copy?.delete()
        copy = null
        val app = applicationContext
        check { ApkCheck.copy(app, uri) }
    }

    /** Off the main thread: [file] made (copied), then checked. A file that isn't an update is deleted at once. */
    private fun check(file: () -> File) {
        stage = Stage.CHECKING
        problem = null
        blamed = false
        apk = null
        paint()
        val app = applicationContext
        Thread {
            var made: File? = null
            val result = runCatching { file().also { made = it }.let { ApkCheck.verify(app, it) } }
            runOnUiThread {
                val verdict = result.getOrNull()
                if (isDestroyed) { made?.delete(); return@runOnUiThread }
                if (verdict is ApkCheck.Verdict.Update) {
                    copy = made
                    apk = verdict.apk
                    stage = Stage.READY
                } else {
                    made?.delete()
                    copy = null
                    stage = Stage.PICK
                    problem = when {
                        verdict is ApkCheck.Verdict.Refused -> verdict.text
                        result.exceptionOrNull() is ApkCheck.NotAnApk -> "That file isn't an app file (APK)."
                        else -> "That file couldn't be read. If it's still downloading, wait until it's done; also check the phone's free space."
                    }
                }
                paint()
            }
        }.start()
    }

    private fun install() {
        val file = copy?.takeIf { it.isFile }
        if (file == null) { stage = Stage.PICK; copy = null; problem = "The file is gone. Choose it again."; paint(); return }
        if (!UpdateInstaller.canAsk(this)) { openUnknownSources(); return }
        stage = Stage.INSTALLING
        problem = null
        asked = false
        paint()
        val app = applicationContext
        Thread {
            val failed = runCatching { UpdateInstaller.install(app, file) }.exceptionOrNull() ?: return@Thread
            app.mainExecutorCompat {
                if (!isDestroyed) failed("The update couldn't be handed to Android (${failed.message ?: failed.javaClass.simpleName}). Check the phone's free space, then try again.")
            }
        }.start()
    }

    private fun Context.mainExecutorCompat(run: () -> Unit) = androidx.core.content.ContextCompat.getMainExecutor(this).execute(run)

    private fun happened(event: UpdateInstaller.Event) {
        when (event) {
            is UpdateInstaller.Event.Confirm -> {
                stage = Stage.INSTALLING
                asked = true
                paint()
                if (!UpdateInstaller.openFirst(this, listOf(event.intent))) {
                    UpdateInstaller.abandonOld(this)
                    failed("Android's install screen didn't open. Try again.")
                }
            }
            UpdateInstaller.Event.Done -> { copy?.delete(); copy = null; stage = Stage.DONE; paint() }
            is UpdateInstaller.Event.Failed -> failed(event.failure.text, event.failure.autoBlocker)
        }
    }

    /** The checked copy stays, to try again. */
    private fun failed(text: String, autoBlocker: Boolean = false) {
        stage = if (copy?.isFile == true) Stage.READY else Stage.PICK
        problem = text
        blamed = autoBlocker
        paint()
    }

    private fun openUnknownSources() { if (!UpdateInstaller.openUnknownSources(this)) { problem = "Open the phone's Settings yourself and look for Install unknown apps."; paint() } }

    private fun openSecurity() { if (!UpdateInstaller.openSecuritySettings(this)) { problem = "Open the phone's Settings yourself."; paint() } }

    private fun card(name: String, build: LinearLayout.() -> Unit) = body.addView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(color(R.color.surface))
        build()
    }.named(name), lp(MATCH, WRAP).apply { topMargin = dp(10) })

    private fun LinearLayout.gap(v: android.view.View) = addView(v, lp(WRAP, WRAP).apply { topMargin = dp(8) })

    internal fun paint() {
        if (!::body.isInitialized) return
        body.removeAllViews()
        val now = runCatching { ApkCheck.installed(this).said() }.getOrDefault("")
        body.addView(text("You have VB Player $now.", 14f, R.color.muted).apply { setPadding(0, dp(8), 0, 0) })
        problem?.let { p -> card("update:problem") { addView(text(p, 15f, R.color.text)) } }
        when (stage) {
            Stage.PICK -> {
                card("update:choose") {
                    addView(text("Choose the APK file you downloaded (usually in Downloads). VB Player checks that it's a newer version of itself, signed with the same key. Your videos, clips and settings stay as they are.", 14f, R.color.text))
                    gap(pill("Choose the APK file", primary = true) { choose() }.named("update:pick"))
                }
            }
            Stage.CHECKING -> card("update:checking") { addView(text("Checking the file…", 15f, R.color.text)) }
            Stage.READY -> ready()
            Stage.INSTALLING -> card("update:installing") {
                addView(text("Handing the update to Android… When Android asks, tap Update. VB Player closes while it's replaced; open it again afterwards.", 15f, R.color.text))
                if (asked) gap(pill("Ask again") { install() }.named("update:again"))
            }
            Stage.DONE -> card("update:done") { addView(text(if (updated) "Update installed. The new version is already running." else "Update installed. Close VB Player and open it again.", 15f, R.color.text)) }
        }
    }

    private fun choose() {
        runCatching { pick.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream")) }
            .onFailure { problem = "No file picker on this phone."; paint() }
    }

    private fun ready() {
        val a = apk ?: return
        card("update:found") {
            addView(text("Ready to install: VB Player ${a.versionName}", 16f, R.color.text, bold = true))
            addView(text("Build ${a.versionCode}, signed with the same key as the one you have.", 14f, R.color.muted))
        }
        if (UpdateInstaller.isSamsung() || blamed) card("update:autoblocker") {
            addView(text("Turn off Auto Blocker for the install: ${UpdateInstaller.AUTO_BLOCKER_PATH}", 15f, R.color.text, bold = blamed))
            addView(text("VB Player can't see whether Auto Blocker is on, and can't turn it off for you. If it's already off, go on. Turn it back on afterwards: VB Player reminds you once it's updated.", 14f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) })
            gap(pill("Open security settings") { openSecurity() }.named("update:security"))
        }
        val allowed = UpdateInstaller.canAsk(this)
        if (!allowed) card("update:unknown") {
            addView(text("Android needs your OK before VB Player may ask to install an app. Turn on \"Allow from this source\" for VB Player, then come back.", 15f, R.color.text))
            gap(pill("Open that setting") { openUnknownSources() }.named("update:allow"))
        }
        body.addView(pill("Install the update", primary = allowed) { install() }.named("update:install"), lp(WRAP, WRAP).apply { topMargin = dp(14) })
        body.addView(pill("Choose another file") { choose() }.named("update:another"), lp(WRAP, WRAP).apply { topMargin = dp(8) })
    }

    companion object {
        private const val COPY = "copy"
        private const val UPDATED = "updated"
        private var screens = 0

        /** Is an update screen up (its copy of the APK is then in use)? */
        val open: Boolean get() = screens > 0

        fun intent(context: Context) = Intent(context, UpdateActivity::class.java)
    }
}
