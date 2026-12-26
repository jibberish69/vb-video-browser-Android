package app.videobrowser.player.pcvault

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.Lifecycle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.offload.Reseal
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🖥 PC vault: the key that locks videos sent to the PC (made here, backed up as a
 * passphrase-locked file and as recovery words), and sending the private videos picked: over the
 * home network to the PC vault program, or as encrypted files into a folder. In the private area
 * only.
 *
 * 🎭 Under the decoy PIN the same screen opens, as for a REAL private area with nothing in it and no
 * key yet (ROADMAP-5 §0.4 rule 2): "make a key" and the two ways to restore one. What is done there
 * (a key made or restored, its backups checked) is kept in [DecoyMemory] for that session only; the
 * real key is never read, shown, replaced or compared against.
 */
class PcVaultActivity : VBActivity() {
    private val guard = Privacy.Guard(this)
    private lateinit var list: LinearLayout
    private var refs: List<VideoRef> = emptyList()
    private var loadingSelection = false
    private val changed = { if (canOperate() && ::list.isInitialized) paint() }
    private var sensitiveDialog: AlertDialog? = null
    private var pendingBackup: String? = null
    private var backupGeneration: String? = null
    /** Is [pendingBackup] that of the key in use? */
    private var backupRecorded = true
    private var readGeneration: String? = null
    private var archiveGeneration: String? = null
    private var folderGeneration: String? = null
    private var pendingFolder: Uri? = null
    private var importGeneration: String? = null
    /** 🎭 A decoy session's own try at bringing videos back: seen on its screen only. */
    private var decoyImport: PcVaultImport.Job? = null
    /** Opened under the decoy PIN: the key below is the decoy session's, and nothing real is shown. */
    private var decoy = false
    private val keys: KeyBox by lazy { if (decoy) DecoyKeyBox else RealKeyBox(applicationContext) }

    /** Still the session this screen was opened in (a lock, or the other PIN, closes it). */
    private fun session() = Privacy.unlocked && Privacy.decoy == decoy && !isFinishing && !isDestroyed

    private fun canOperate() = session() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun message(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun protectedDialog(builder: AlertDialog.Builder, onClosed: () -> Unit = {}): AlertDialog {
        sensitiveDialog?.dismiss()
        return builder.create().also {
            sensitiveDialog = it
            it.setOnDismissListener { closed ->
                if (sensitiveDialog === closed) sensitiveDialog = null
                onClosed()
            }
            it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            it.show()
        }
    }

    private fun compatibleResult(generation: String?): Boolean =
        canOperate() && keys.generation() == generation

    private val saveKey = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val text = pendingBackup
        val generation = backupGeneration
        val record = backupRecorded
        pendingBackup = null
        backupGeneration = null
        if (uri == null || text == null || generation == null || !compatibleResult(generation)) return@registerForActivityResult
        val app = applicationContext
        Thread {
            val saved = runCatching {
                app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }.isSuccess
            runOnUiThread {
                if (saved && record && keys.generation() == generation) keys.recordFileSaved()
                if (!compatibleResult(generation)) return@runOnUiThread
                message(if (saved) "Backup file saved. Check recovery with the saved file and passphrase." else "Couldn’t save the backup file.")
                paint()
            }
        }.start()
    }

    private val openKey = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val generation = readGeneration
        if (uri == null || !compatibleResult(generation)) return@registerForActivityResult
        Thread {
            val text = runCatching {
                contentResolver.openInputStream(uri)!!.use(VaultBackupInput::read)
            }.getOrNull()
            runOnUiThread {
                if (!compatibleResult(generation)) return@runOnUiThread
                if (text == null) {
                    message("Choose a readable .vbkey backup of 8 KiB or less.")
                } else {
                    askPassphrase("🔑 Backup passphrase", confirm = false) { pass ->
                        Thread {
                            val key = try { VaultCrypto.unlockKey(text, pass) } finally { pass.fill('\u0000') }
                            runOnUiThread recovered@{
                                if (!compatibleResult(generation)) return@recovered
                                if (key == null) message("The file or passphrase could not unlock a backup key.")
                                else acceptRecovery(key, generation)
                            }
                        }.start()
                    }
                }
            }
        }.start()
    }

    private fun chooseBackupFile() {
        if (!canOperate()) return
        readGeneration = keys.generation()
        guard.expectReturn()
        openKey.launch(arrayOf("*/*"))
    }

    private val openArchive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val generation = archiveGeneration
        archiveGeneration = null
        if (uri == null || generation == null || !compatibleResult(generation)) return@registerForActivityResult
        val open = listOfNotNull(keys.get() ?: return@registerForActivityResult, keys.earlier())
        checkArchive(uri, open, generation)
    }

    private fun chooseArchive() {
        if (!canOperate()) return
        archiveGeneration = keys.generation() ?: return
        guard.expectReturn()
        openArchive.launch(arrayOf("*/*"))
    }

    private fun checkArchive(uri: Uri, open: List<ByteArray>, generation: String) {
        val stopped = AtomicBoolean(false)
        val signal = CancellationSignal()
        val dialog = protectedDialog(AlertDialog.Builder(this)
            .setTitle("Checking encrypted video")
            .setMessage("Reading the file…")
            .setNegativeButton("Stop", null)) {
            stopped.set(true)
            Thread { signal.cancel() }.start()
        }
        // Progress and results live only in this secure dialog. Leaving the screen cancels it.
        Thread {
            var lastUpdate = 0L
            var withEarlier = false
            val result = try {
                val descriptor = contentResolver.openAssetFileDescriptor(uri, "r", signal)
                    ?: throw IOException()
                val checked = descriptor.use {
                    it.createInputStream().use { whole ->
                        val (key, input) = Reseal.pick(open, whole)
                        withEarlier = key !== open[0]
                        VaultArchiveCheck.verify(key, input, stopped::get) { count ->
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 250L) {
                                lastUpdate = now
                                runOnUiThread {
                                    if (dialog.isShowing && compatibleResult(generation)) {
                                        dialog.setMessage("${Format.size(count)} of video checked")
                                    }
                                }
                            }
                        }
                    }
                }
                val metadata = runCatching { JSONObject(String(checked.metadata, Charsets.UTF_8)) }.getOrNull()
                val name = metadata?.optString("name").orEmpty().filterNot { it.isISOControl() }.take(200)
                val size = metadata?.optLong("size", -1L) ?: -1L
                "File verified" to buildString {
                    if (name.isNotBlank()) append(name).append("\n\n")
                    append((if (withEarlier) "Your earlier key" else "The vault key") + " authenticated the entire file. Video data: ${java.text.NumberFormat.getIntegerInstance().format(checked.mediaBytes)} bytes.")
                    if (size >= 0 && size != checked.mediaBytes) {
                        append("\n\nThe stored description lists a different size. Compare this export with your original.")
                    }
                }
            } catch (_: VaultCrypto.Cancelled) {
                return@Thread
            } catch (_: VaultCrypto.UnsupportedChunkSize) {
                "Check this file on the PC" to "The file uses larger chunks than the phone checker supports."
            } catch (_: VaultCrypto.Damaged) {
                "File could not be verified" to "Choose a complete .vbv file exported with this vault key."
            } catch (_: Exception) {
                "File could not be read" to "Check that the file is available, then choose it again."
            } finally {
                open.forEach { it.fill(0) }
            }
            runOnUiThread {
                if (stopped.get() || !dialog.isShowing || !compatibleResult(generation)) return@runOnUiThread
                protectedDialog(AlertDialog.Builder(this)
                    .setTitle(result.first)
                    .setMessage(result.second)
                    .setPositiveButton("Done", null))
            }
        }.start()
    }

    private val importFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) bringBack { open -> PcVaultImport.start(this, open, tree = tree, keep = !decoy) }
    }

    private val importFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked ->
        if (picked.isNotEmpty()) bringBack { open -> PcVaultImport.start(this, open, files = picked, keep = !decoy) }
    }

    private fun bringBack(start: (List<ByteArray>) -> PcVaultImport.Job?) {
        val generation = importGeneration
        importGeneration = null
        if (generation == null || !session() || keys.generation() != generation) return
        // Files saved before a change of key open with the earlier one.
        val open = listOfNotNull(keys.get() ?: return, keys.earlier())
        val job = try { start(open) } finally { open.forEach { it.fill(0) } }
        if (decoy) decoyImport = job
        if (::list.isInitialized) paint()
    }

    /** 📥 Opens a picker for the encrypted files; the key in use now is the one they're opened with. */
    private fun chooseImport(pick: () -> Unit) {
        if (!canOperate()) return
        importGeneration = keys.generation() ?: return
        guard.expectReturn()
        pick()
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null || !session()) return@registerForActivityResult
        pendingFolder = tree
        startFolderWhenReady()
    }

    private fun startFolderWhenReady() {
        val tree = pendingFolder ?: return
        if (loadingSelection || !canOperate()) return
        pendingFolder = null
        if (!compatibleResult(folderGeneration)) return
        val key = keys.get() ?: return
        if (refs.isNotEmpty() && !decoy) PcVaultExport.start(this, refs, key, tree = tree)
        paint()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        decoy = Privacy.decoy
        if (!session()) { finish(); return }
        DecoyKeyBox.app = applicationContext
        pendingBackup = savedInstanceState?.getString("pendingBackup")
        backupGeneration = savedInstanceState?.getString("backupGeneration")
        backupRecorded = savedInstanceState?.getBoolean("backupRecorded", true) ?: true
        readGeneration = savedInstanceState?.getString("readGeneration")
        archiveGeneration = savedInstanceState?.getString("archiveGeneration")
        folderGeneration = savedInstanceState?.getString("folderGeneration")
        importGeneration = savedInstanceState?.getString("importGeneration")
        pendingFolder = savedInstanceState?.getString("pendingFolder")?.let(Uri::parse)
        val selection = intent.getStringExtra(EXTRA_SELECTION)
        if (selection != null) {
            loadingSelection = true
            Thread {
                val selected = runCatching { PcVaultSelection.read(this, selection) }.getOrNull()
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    if (!session()) { finish(); return@runOnUiThread }
                    loadingSelection = false
                    if (selected == null) {
                        message("The saved selection could not be opened. Select the videos again.")
                        finish()
                    } else {
                        // 🎭 Nothing private is ever picked under the decoy PIN.
                        refs = if (decoy) emptyList() else selected.filter { Store.isPrivate(it.key) && it.onPhone }
                        paint()
                        startFolderWhenReady()
                    }
                }
            }.start()
        } else {
            @Suppress("DEPRECATION")
            refs = if (decoy) emptyList() else (intent.getParcelableArrayListExtra<VideoRef>(EXTRA_REFS) ?: arrayListOf()).filter { Store.isPrivate(it.key) && it.onPhone }
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("🖥 PC vault", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@PcVaultActivity).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        paint()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingBackup?.let { outState.putString("pendingBackup", it) }
        backupGeneration?.let { outState.putString("backupGeneration", it) }
        outState.putBoolean("backupRecorded", backupRecorded)
        folderGeneration?.let { outState.putString("folderGeneration", it) }
        importGeneration?.let { outState.putString("importGeneration", it) }
        pendingFolder?.let { outState.putString("pendingFolder", it.toString()) }
        readGeneration?.let { outState.putString("readGeneration", it) }
        archiveGeneration?.let { outState.putString("archiveGeneration", it) }
    }

    override fun onStart() {
        super.onStart()
        if (!session()) { finish(); return }
        if (!guard.start()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // 🎭 The real area's sending is no business of a decoy session's screen.
        if (!decoy) PcVaultExport.addListener(changed)
        PcVaultImport.addListener(changed)
        if (::list.isInitialized) paint()
    }

    override fun onResume() {
        super.onResume()
        if (session()) startFolderWhenReady()
    }

    override fun onStop() {
        super.onStop()
        sensitiveDialog?.dismiss()
        sensitiveDialog = null
        PcVaultExport.removeListener(changed)
        PcVaultImport.removeListener(changed)
        guard.stop()
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            PcVaultSelection.discard(this, intent.getStringExtra(EXTRA_SELECTION))
        }
        super.onDestroy()
    }

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(14), 0, dp(4)) })
    /** 📥 Bringing videos back from encrypted files, how it's going, or how it went. True while it's going: nothing else is offered then. */
    private fun paintImport(): Boolean {
        val job = if (decoy) decoyImport else PcVaultImport.current
        val going = job != null && !job.finished
        // A phone that goes to sleep can hold up the reading of a cloud folder.
        if (going) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        head("📥 Bring videos back")
        if (job != null && going) {
            val where = if (job.total == 0) "⏳ Looking in the folder…"
                else "⏳ Video ${job.index + 1} of ${job.total}" + (if (job.name.isEmpty()) ": opening…" else ": ${job.name} · ${Format.size(job.bytes)}" + (if (job.size > 0) " of ${Format.size(job.size)}" else ""))
            list.addView(text(where, 14f, R.color.text).named("pcv:importProgress"))
            list.addView(pill("✕ Stop") { job.cancelled = true }.named("pcv:importStop"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
            note("\nKeep VB Player open until it's done. If it's interrupted, start it again: videos already back are skipped.")
            return true
        }
        if (job != null) list.addView(text(importResult(job), 14f, R.color.text).named("pcv:importResult"), lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        note("From the encrypted .vbv files saved with this key, in Google Drive, on a USB drive or on the phone. Each video goes into the private area with its clips, marks and tags. Ones already here are skipped, and the files stay where they are.")
        list.addView(pill("📂 Bring back a whole folder…") { chooseImport { importFolder.launch(null) } }.named("pcv:importFolder"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
        list.addView(pill("📄 Pick the files…") { chooseImport { importFiles.launch(arrayOf("*/*")) } }.named("pcv:importFiles"), lp(WRAP, WRAP))
        return false
    }

    private fun importResult(job: PcVaultImport.Job): String {
        if (job.unreadable) return "⚠ The folder couldn't be read. Check the internet connection, or try 📄 Pick the files."
        if (job.total == 0) return if (job.cancelled) "Stopped" else "⚠ There are no .vbv files in that folder."
        fun n(p: PcVaultImport.Problem) = job.problems[p] ?: 0
        fun files(n: Int) = if (n == 1) "1 file" else "$n files"
        val left = job.total - job.back - job.here - job.problems.values.sum()
        return listOfNotNull(
            "${job.back} of ${job.total} brought back" + (if (job.here > 0) ", ${job.here} already here" else "") + (if (job.cancelled) ", stopped" else ""),
            if (job.short > 0) "⚠ Not enough room on the phone: free up ${Format.size(job.short)} for the next one, then start again. $left left." else null,
            n(PcVaultImport.Problem.KEY).takeIf { it > 0 }?.let { "⚠ ${files(it)} not locked with this key. Compare the key's 8 characters above with those in the app that saved them." },
            n(PcVaultImport.Problem.EMPTY).takeIf { it > 0 }?.let { "⚠ ${files(it)} empty: the video in it was never saved there. Send it again from the app that has it." },
            n(PcVaultImport.Problem.DAMAGED).takeIf { it > 0 }?.let { "⚠ ${files(it)} damaged or cut short. Send the video again from the app that has it." },
            n(PcVaultImport.Problem.READ).takeIf { it > 0 }?.let { "⚠ ${files(it)} couldn't be read. Check the internet connection and start again." },
        ).joinToString("\n")
    }

    private fun note(s: String) = list.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })

    private fun paint() {
        if (!session()) { finish(); return }
        list.removeAllViews()
        val has = keys.has()
        val key = if (has) keys.get() else null
        head("🔑 The vault key")
        when {
            !has -> {
                note("Videos sent to the PC are locked with one key, made on this phone. The PC vault needs the same key to open them, so it is backed up two ways: a small file locked with a passphrase, and a list of words to write down.")
                list.addView(pill("🔑 Make the key", primary = true) { makeKey() }.named("pcv:make"), lp(WRAP, WRAP))
                note("\nHave a key already (another phone, a reinstall, or VB Player beside VB Player 2)? Restore it here. Then this screen can also bring back the videos you saved as encrypted files.")
                list.addView(pill("📂 Restore from a backup file…") { chooseBackupFile() }.named("pcv:restoreFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
                list.addView(pill("🔤 Restore from the words…") { askWords() }.named("pcv:restoreWords"), lp(WRAP, WRAP))
                return
            }
            key == null -> {
                note("This phone can't unlock its saved key any more (that happens after the phone's screen lock is reset, or the app's data is moved to another phone). Restore it from your backup; the videos already on the PC are not affected.")
                list.addView(pill("📂 Restore from a backup file…", primary = true) { chooseBackupFile() }.named("pcv:restoreFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
                list.addView(pill("🔤 Restore from the words…") { askWords() }.named("pcv:restoreWords"), lp(WRAP, WRAP))
                return
            }
        }
        key!!
        list.addView(text("Key ${VaultCrypto.fingerprint(key)} · ${keys.status()}", 14f, R.color.text, bold = true).named("pcv:key"))
        note("Keep the passphrase or recovery words somewhere safe. Check either backup here by entering it again.")
        list.addView(pill("💾 Back up to a file…", primary = !keys.backedUp()) { backupToFile(key) }.named("pcv:backupFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
        list.addView(pill("🔤 Show the recovery words") { showWords(key) }.named("pcv:words"), lp(WRAP, WRAP))
        list.addView(pill("Check a saved backup file…") { chooseBackupFile() }.named("pcv:checkFile"), lp(WRAP, WRAP))
        list.addView(pill("Check my written words…") { askWords() }.named("pcv:checkWords"), lp(WRAP, WRAP))

        paintMove()

        list.addView(pill("✂ Edit a video on the PC…") {
            if (canOperate()) startActivity(Intent(this, PcRemoteCutActivity::class.java))
        }.named("pcv:remoteEdit"), lp(WRAP, WRAP))

        list.addView(pill("Check an encrypted video file…") { chooseArchive() }.named("pcv:checkArchive"), lp(WRAP, WRAP))
        note("Choose an exported .vbv file to verify its contents without saving a decrypted copy.")

        if (paintImport()) return

        head("📤 Send to the PC vault")
        val job = if (decoy) null else PcVaultExport.current
        if (job != null && !job.finished) {
            val r = job.refs.getOrNull(job.index)
            list.addView(text("⏳ Video ${job.index + 1} of ${job.refs.size} to ${job.where}" + (r?.let { ": ${it.name} · ${Format.size(job.bytes)}" + (if (it.size > 0) " of ${Format.size(it.size)}" else "") } ?: ""), 14f, R.color.text).named("pcv:progress"))
            list.addView(pill("✕ Stop") { PcVaultExport.cancel() }.named("pcv:stop"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
            note("\nKeep VB Player open until it's done. A video stopped half-way is not kept on the other side.")
            return
        }
        if (job != null) {
            val parts = listOfNotNull(
                "${job.sent} of ${job.refs.size} sent to ${job.where}",
                if (job.remaining > 0) "${job.remaining} pending" else null,
                if (job.skipped > 0) "${job.skipped} no longer eligible" else null,
                if (job.cancelled) "stopped" else null,
                if (job.failed.isNotEmpty()) "⚠ ${job.failed.size} failed: " + job.failed.take(3).joinToString("; ") { "${it.first.name} (${it.second})" } else null,
            )
            list.addView(text(parts.joinToString(" · "), 14f, R.color.text).named("pcv:result"), lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
        if (loadingSelection) {
            note("Loading the selected videos…")
            return
        }
        if (refs.isEmpty()) {
            note("No videos picked. In the private area, long-press the videos to send, then ⋯ → 🖥 Send to the PC vault (or ⋮ → 🖥 PC vault to send them all).")
            return
        }
        note("${refs.size} private video${if (refs.size == 1) "" else "s"} · ${Format.size(refs.sumOf { it.size.coerceAtLeast(0) })}. Each is encrypted on the phone first; they stay on the phone too (delete them here yourself once you've checked the PC has them).")
        val address = EditText(this).apply {
            hint = "The PC vault's address, like 192.168.1.20:${PcVaultExport.DEFAULT_PORT}"
            setText(keys.address())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            named("pcv:address")
        }
        list.addView(address, lp(MATCH, WRAP))
        list.addView(pill("📶 Send over Wi-Fi", primary = true) {
            if (!canOperate()) return@pill
            val base = PcVaultExport.base(address.text.toString())
            if (base == null) { Toast.makeText(this, "Type the address the PC vault shows, like 192.168.1.20:${PcVaultExport.DEFAULT_PORT}", Toast.LENGTH_LONG).show(); return@pill }
            keys.setAddress(address.text.toString())
            if (!decoy) PcVaultExport.start(this, refs, key, base = base)
            paint()
        }.named("pcv:wifi"), lp(WRAP, WRAP).apply { topMargin = dp(4); bottomMargin = dp(6) })
        note("The phone and the PC must be on the same Wi-Fi, with the PC vault program open and holding this key.")
        list.addView(pill("📁 Save encrypted files to a folder…") {
            if (canOperate()) {
                folderGeneration = keys.generation()
                guard.expectReturn()
                pickFolder.launch(null)
            }
        }.named("pcv:folder"), lp(WRAP, WRAP))
        note("For a USB drive, an SD card or a cloud folder: files named with random letters and ending .vbv, which only the PC vault with this key can open.")
    }

    /** 🔑 A new key waiting for its backup to be checked, the earlier one still kept, or the way to begin. */
    private fun paintMove() {
        fun add(label: String, name: String, primary: Boolean = false, go: () -> Unit) =
            list.addView(pill(label, primary = primary) { if (canOperate()) go() }.named(name), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
        if (keys.hasNext()) {
            head("🔑 Your new key")
            val next = keys.next()
            if (next == null) note("This phone can't read the new key any more. It wasn't used yet, so nothing is lost: cancel the change and begin again.")
            else {
                val ready = keys.nextVerified()
                list.addView(text("Key ${VaultCrypto.fingerprint(next)} · " + if (ready) "backup checked, ready to use" else "not in use yet", 14f, R.color.text, bold = true).named("pcv:nextKey"))
                note("Back it up to a file or write down its words, then check that backup with the buttons above. After that you can start using it.")
                add("💾 Back up the new key to a file…", "pcv:nextFile", primary = !ready) { backupToFile(next, record = false) }
                add("🔤 Show the new key's words", "pcv:nextWords") { showWords(next, record = false) }
                if (ready) add("Start using the new key", "pcv:useNext", primary = true) { startUsing() }
            }
            add("Cancel the change", "pcv:dropNext") {
                message(if (keys.dropNext()) "You keep the key you have." else "The new key can't be dropped now: something may already be locked with it.")
                paint()
            }
        } else if (keys.hasEarlier()) {
            head("🔑 Your earlier key")
            val earlier = keys.earlier()
            if (earlier != null) list.addView(text("Key ${VaultCrypto.fingerprint(earlier)}", 14f, R.color.text, bold = true).named("pcv:earlierKey"))
            note(Reseal.EARLIER + if (earlier == null) " This phone can't read it any more: check its backup file or its words with the buttons above to put it back." else "")
            if (earlier != null) add("💾 Back up the earlier key to a file…", "pcv:earlierFile") { backupToFile(earlier, record = false) }
            add("Forget the earlier key…", "pcv:forgetEarlier") { forgetEarlier() }
        } else if (keys.canMove()) add("🔁 Move to a new key…", "pcv:move") {
            protectedDialog(AlertDialog.Builder(this).setTitle(Reseal.TITLE).setMessage(Reseal.WHAT)
                .setPositiveButton("Make the new key") { _, _ ->
                    if (canOperate()) {
                        val made = VaultCrypto.newKey()
                        val kept = try { keys.prepare(made) } finally { made.fill(0) }
                        if (!kept) message("The new key couldn't be kept. You still have the key you had.")
                        paint()
                    }
                }.setNegativeButton("Cancel", null))
        }
    }

    private fun startUsing() {
        protectedDialog(AlertDialog.Builder(this).setTitle("Start using the new key?")
            .setMessage("New files are locked with it from now on. The key you have now stays on this phone as your earlier key. This can't be turned back.")
            .setPositiveButton("Start using it") { _, _ ->
                if (canOperate()) {
                    message(if (keys.useNext()) "The new key is in use. Your earlier key is kept." else "The change couldn't be saved. You still have the key you had.")
                    paint()
                }
            }.setNegativeButton("Cancel", null))
    }

    private fun forgetEarlier() {
        val words = Reseal.words(keys.earlierRefusal())
        val b = AlertDialog.Builder(this).setTitle(words.title).setMessage(words.message)
        if (!words.may) b.setPositiveButton("OK", null)
        else b.setPositiveButton("Forget it") { _, _ ->
            if (canOperate()) {
                // Looked at again as it goes: what came to need it since keeps it.
                if (!keys.forgetEarlier(evenIfSent = true)) message("The earlier key is still needed, and was kept.")
                paint()
            }
        }.setNegativeButton("Keep it", null)
        protectedDialog(b)
    }

    private fun makeKey() {
        if (!canOperate() || keys.has()) return
        val made = VaultCrypto.newKey()
        keys.refusal(made)?.let { why -> refused(why); return }
        if (!keys.set(made)) {
            Toast.makeText(this, "This phone's secure storage refused to keep a key", Toast.LENGTH_LONG).show()
            return
        }
        paint()
        keys.get()?.let { backupToFile(it) }
    }

    /** 🔑 The key can't change while files on the PC need it. */
    private fun refused(why: KeyDependents.Refusal, goOn: (() -> Unit)? = null) {
        val b = AlertDialog.Builder(this).setTitle(why.title).setMessage(why.message)
        if (why.canGoOn && goOn != null) b.setPositiveButton("Replace it") { _, _ -> goOn() }.setNegativeButton("Cancel", null)
        else b.setPositiveButton("OK", null)
        protectedDialog(b)
    }

    private fun acceptRecovery(key: ByteArray, generation: String?) {
        if (!compatibleResult(generation)) return
        val next = keys.next()
        val isNext = next != null && java.security.MessageDigest.isEqual(next, key)
        next?.fill(0)
        if (isNext) {
            keys.recordNextVerified()
            message("Recovery checked. The backup opens the new key, and you can start using it.")
            paint()
            return
        }
        // With a key in use: when that one is gone, whichever comes back is put back below.
        if (keys.hasEarlier() && keys.get() != null && VaultKey.generationOf(key) == keys.earlierGeneration()) {
            message(if (keys.restoreEarlier(key)) "Recovery checked. The backup opens your earlier key." else "This phone could not store the recovered key.")
            paint()
            return
        }
        val matches = keys.matchesInstalled(key)
        if (matches == false) {
            message("This backup belongs to a different vault key.")
            return
        }
        val installed = keys.get()
        if (installed != null) {
            if (!java.security.MessageDigest.isEqual(installed, key)) {
                message("This backup belongs to a different vault key.")
                return
            }
            keys.recordVerified()
            message("Recovery checked. The backup opens the current vault key.")
            paint()
            return
        }
        fun install(evenIfSent: Boolean = false) {
            if (!compatibleResult(generation)) return
            keys.refusal(key)?.let { why ->
                if (!(why.canGoOn && evenIfSent)) { refused(why) { install(evenIfSent = true) }; return }
            }
            if (!keys.set(key, evenIfSent)) { message("This phone could not store the recovered key."); return }
            keys.recordVerified()
            message("Key ${VaultCrypto.fingerprint(key)} recovered. Compare it with the key on your PC.")
            paint()
        }
        // An old, unreadable wrapped key has no digest to compare against.
        if (generation != null && matches == null) {
            protectedDialog(AlertDialog.Builder(this)
                .setTitle("Use recovered key ${VaultCrypto.fingerprint(key)}?")
                .setMessage("Compare this fingerprint with the key on your PC before replacing the unreadable key on this phone.")
                .setPositiveButton("Use recovered key") { _, _ -> install() }
                .setNegativeButton("Cancel", null))
        } else install()
    }

    /** [record] is false for the new or the earlier key: what is noted is about the one in use. */
    private fun backupToFile(key: ByteArray, record: Boolean = true) {
        if (!canOperate()) return
        val generation = keys.generation() ?: return
        askPassphrase("💾 A passphrase for the key backup", confirm = true) { pass ->
            Thread {
                val text = try { runCatching { VaultCrypto.lockKey(key, pass) }.getOrNull() }
                    finally { pass.fill('\u0000') }
                runOnUiThread {
                    if (!compatibleResult(generation)) return@runOnUiThread
                    if (text == null) { message("Could not create the key backup."); return@runOnUiThread }
                    pendingBackup = text
                    backupGeneration = generation
                    backupRecorded = record
                    guard.expectReturn()
                    saveKey.launch("vb-pc-vault-${VaultCrypto.fingerprint(key)}.vbkey")
                }
            }.start()
        }
    }

    internal fun askPassphrase(title: String, confirm: Boolean, then: (CharArray) -> Unit): AlertDialog {
        fun field(hint: String, name: String) = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            protectInput(this)
            named(name)
        }
        val a = field("Passphrase", "pcv:pass")
        val b = field("The same again", "pcv:pass2")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            if (confirm) addView(text("At least $MIN_PASS characters; a few words together are easy to remember and hard to guess. It can't be recovered if forgotten.", 13f, R.color.muted))
            addView(a)
            if (confirm) addView(b)
        }
        val d = protectedDialog(AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK", null).setNegativeButton("Cancel", null))
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!canOperate()) { d.dismiss(); return@setOnClickListener }
            val p = a.text.toString()
            when {
                confirm && p.length < MIN_PASS -> Toast.makeText(this, "At least $MIN_PASS characters", Toast.LENGTH_SHORT).show()
                confirm && p != b.text.toString() -> Toast.makeText(this, "The two don't match", Toast.LENGTH_SHORT).show()
                p.isEmpty() -> Unit
                else -> { d.dismiss(); then(p.toCharArray()) }
            }
        }
        return d
    }

    private fun showWords(key: ByteArray, record: Boolean = true) {
        if (!canOperate()) return
        val words = VaultCrypto.toWords(key)
        val shown = words.chunked(4).mapIndexed { i, row -> row.mapIndexed { j, w -> "${i * 4 + j + 1}. $w" }.joinToString("   ") }.joinToString("\n")
        if (record) keys.recordWordsShown()
        protectedDialog(AlertDialog.Builder(this)
            .setTitle("🔤 Recovery words for key ${VaultCrypto.fingerprint(key)}")
            .setMessage("Write these ${words.size} words down in order, on paper, and keep it somewhere safe. Anyone who has them can open the videos sent to the PC.\n\n$shown")
            .setPositiveButton("Done") { _, _ -> if (canOperate()) paint() })
    }

    private fun protectInput(input: EditText) {
        input.isSaveEnabled = false
        input.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        input.imeOptions = input.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }

    private fun askWords() {
        if (!canOperate()) return
        val generation = keys.generation()
        val check = keys.get() != null
        val typed = EditText(this).apply {
            hint = "The ${VaultCrypto.KEY_BYTES + 2} words, in order"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            protectInput(this)
            minLines = 4
            named("pcv:wordsIn")
        }
        val d = protectedDialog(AlertDialog.Builder(this).setTitle(if (check) "Check recovery words" else "🔤 Restore the key from its words")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), 0); addView(typed, lp(MATCH, WRAP)) })
            .setPositiveButton(if (check) "Check" else "Restore", null).setNegativeButton("Cancel", null))
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!compatibleResult(generation)) { d.dismiss(); return@setOnClickListener }
            val key = VaultCrypto.fromWords(typed.text.toString())
            if (key == null) Toast.makeText(this, "Those words don't make a key: check the spelling and the order", Toast.LENGTH_LONG).show()
            else { d.dismiss(); acceptRecovery(key, generation) }
        }
    }

    companion object {
        const val EXTRA_SELECTION = "pcVaultSelection"
        const val EXTRA_REFS = "refs"
        const val MIN_PASS = 10
        fun intent(context: Context, refs: List<VideoRef>): Intent = Intent(context, PcVaultActivity::class.java)
            .putExtra(EXTRA_SELECTION, PcVaultSelection.write(context, refs))
    }
}

/** The PC-vault key as the screen uses it: the phone's ([RealKeyBox]) or a decoy session's ([DecoyKeyBox]). */
internal interface KeyBox {
    fun has(): Boolean
    /** A copy, which the caller may zero. */
    fun get(): ByteArray?
    fun generation(): String?
    fun matchesInstalled(candidate: ByteArray): Boolean?
    fun set(key: ByteArray, evenIfSent: Boolean = false): Boolean
    /** Why [set] would refuse [next]; a decoy session's key is needed by nothing. */
    fun refusal(next: ByteArray): KeyDependents.Refusal? = null
    fun backedUp(): Boolean
    fun status(): String
    fun recordFileSaved()
    fun recordWordsShown()
    fun recordVerified()
    fun address(): String
    fun setAddress(a: String)

    /* Moving to a new key: [VaultKey]'s next and earlier ones. Copies, which the caller may zero. */
    fun canMove(): Boolean
    fun prepare(key: ByteArray): Boolean
    fun hasNext(): Boolean
    fun next(): ByteArray?
    fun nextVerified(): Boolean
    fun recordNextVerified()
    fun dropNext(): Boolean
    fun useNext(): Boolean
    fun hasEarlier(): Boolean
    fun earlier(): ByteArray?
    fun earlierGeneration(): String?
    fun earlierRefusal(): KeyDependents.Refusal?
    fun forgetEarlier(evenIfSent: Boolean): Boolean
    fun restoreEarlier(key: ByteArray): Boolean
}

internal class RealKeyBox(private val context: Context) : KeyBox {
    override fun has() = VaultKey.has(context)
    override fun get() = VaultKey.get(context)
    override fun generation() = VaultKey.generation(context)
    override fun matchesInstalled(candidate: ByteArray) = VaultKey.matchesInstalled(context, candidate)
    override fun set(key: ByteArray, evenIfSent: Boolean) = VaultKey.set(context, key, evenIfSent)
    override fun refusal(next: ByteArray) = VaultKey.refusal(context, next)
    override fun backedUp() = VaultKey.backedUp(context)
    override fun status() = VaultKey.status(context)
    override fun recordFileSaved() = VaultKey.recordFileSaved(context)
    override fun recordWordsShown() = VaultKey.recordWordsShown(context)
    override fun recordVerified() = VaultKey.recordVerified(context)
    override fun address() = VaultKey.address(context)
    override fun setAddress(a: String) = VaultKey.setAddress(context, a)
    override fun canMove() = VaultKey.canMove(context)
    override fun prepare(key: ByteArray) = VaultKey.prepare(context, key)
    override fun hasNext() = VaultKey.hasNext(context)
    override fun next() = VaultKey.next(context)
    override fun nextVerified() = VaultKey.nextVerified(context)
    override fun recordNextVerified() { VaultKey.recordNextVerified(context) }
    override fun dropNext() = VaultKey.dropNext(context)
    override fun useNext() = VaultKey.useNext(context)
    override fun hasEarlier() = VaultKey.hasEarlier(context)
    override fun earlier() = VaultKey.earlier(context)
    override fun earlierGeneration() = VaultKey.earlierGeneration(context)
    override fun earlierRefusal() = VaultKey.earlierRefusal(context)
    override fun forgetEarlier(evenIfSent: Boolean) = VaultKey.forgetEarlier(context, evenIfSent)
    override fun restoreEarlier(key: ByteArray) = VaultKey.restoreEarlier(context, key)
}

/**
 * 🎭 The decoy session's PC-vault key, kept in [DecoyMemory]: made, restored and checked exactly as
 * [VaultKey] does it, with the same answers and words, and gone when the decoy session locks.
 */
internal object DecoyKeyBox : KeyBox {
    class State {
        var key: ByteArray? = null
        var generation: String? = null
        var fileSaved = false
        var wordsShown = false
        var verified = false
        var address = ""
        var next: ByteArray? = null
        var nextVerified = false
        var earlier: ByteArray? = null
        fun wipe() { listOf(key, next, earlier).forEach { it?.fill(0) }; key = null; next = null; earlier = null }
    }

    val slot = DecoyMemory.Slot("pcvault", ::State) { it.wipe() }

    private fun state() = DecoyMemory.get(slot)

    override fun has() = state().key != null
    override fun get() = state().key?.copyOf()
    override fun generation() = state().generation
    override fun matchesInstalled(candidate: ByteArray): Boolean? =
        state().key?.let { java.security.MessageDigest.isEqual(it, candidate) }

    override fun set(key: ByteArray, evenIfSent: Boolean): Boolean {
        if (key.size != VaultCrypto.KEY_BYTES) return false
        val next = State().apply {
            this.key = key.copyOf()
            generation = java.util.UUID.randomUUID().toString()
            address = state().address
            next = state().next?.copyOf(); nextVerified = state().nextVerified; earlier = state().earlier?.copyOf()
        }
        // Outside a decoy session nothing is kept, as a refusal of the phone's storage would show.
        return DecoyMemory.set(slot, next)
    }

    override fun backedUp() = state().verified
    override fun status() = statusOf(verified = state().verified, fileSaved = state().fileSaved, wordsShown = state().wordsShown)
    override fun recordFileSaved() { state().fileSaved = true }
    override fun recordWordsShown() { state().wordsShown = true }
    override fun recordVerified() { state().verified = true }
    override fun address() = state().address
    override fun setAddress(a: String) { state().address = a.trim() }

    /** The app, as [KeyDependents]' sources ask for it. Set by the screen. */
    @Volatile internal var app: Context? = null

    override fun canMove() = has() && !hasEarlier() && KeyDependents.canMove()
    override fun prepare(key: ByteArray): Boolean {
        val s = state()
        if (key.size != VaultCrypto.KEY_BYTES || s.next != null || !canMove() || s.key.contentEquals(key)) return false
        s.next = key.copyOf(); s.nextVerified = false
        return true
    }
    override fun hasNext() = state().next != null
    override fun next() = state().next?.copyOf()
    override fun nextVerified() = hasNext() && state().nextVerified
    override fun recordNextVerified() { if (hasNext()) state().nextVerified = true }
    override fun dropNext(): Boolean { state().let { it.next?.fill(0); it.next = null; it.nextVerified = false }; return true }
    override fun useNext(): Boolean {
        val s = state()
        if (!nextVerified() || !canMove()) return false
        s.earlier = s.key; s.key = s.next; s.next = null; s.nextVerified = false
        s.generation = java.util.UUID.randomUUID().toString()
        s.fileSaved = false; s.wordsShown = false; s.verified = true
        return true
    }
    override fun hasEarlier() = state().earlier != null
    override fun earlier() = state().earlier?.copyOf()
    override fun earlierGeneration() = state().earlier?.let(VaultKey::generationOf)
    override fun earlierRefusal(): KeyDependents.Refusal? {
        val name = earlierGeneration() ?: return null
        val needed = app?.let { KeyDependents.holding(it, name, decoy = true) }.orEmpty()
        return if (needed.isEmpty()) null else KeyDependents.Refusal(needed, sentFiles = false)
    }
    override fun forgetEarlier(evenIfSent: Boolean): Boolean {
        if (earlierRefusal() != null) return false
        state().let { it.earlier?.fill(0); it.earlier = null }
        return true
    }
    override fun restoreEarlier(key: ByteArray) = earlierGeneration() == VaultKey.generationOf(key)

    /** [VaultKey.status]'s words for a key made since that file's older flags (a decoy key always is). */
    fun statusOf(verified: Boolean, fileSaved: Boolean, wordsShown: Boolean): String = when {
        verified -> "recovery checked on this phone"
        fileSaved -> "backup file saved · recovery unchecked"
        wordsShown -> "recovery words shown · recovery unchecked"
        else -> "not backed up yet"
    }
}
