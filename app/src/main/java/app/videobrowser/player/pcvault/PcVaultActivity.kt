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
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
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
import app.videobrowser.player.data.Vault
import app.videobrowser.player.edits.VideoFiles
import java.util.concurrent.atomic.AtomicReference
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🖥 PC vault: the key that locks videos sent to the PC (made here, backed up as a
 * passphrase-locked file and as recovery words), and sending the private videos picked: over the
 * home network to the PC vault program, or as encrypted files into a folder. In the private area
 * only, and never under the 🎭 decoy PIN.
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
    private var readGeneration: String? = null
    private var archiveGeneration: String? = null
    private var folderGeneration: String? = null
    private var pendingFolder: Uri? = null

    private fun realSession() = Privacy.unlocked && !Privacy.decoy && !isFinishing && !isDestroyed

    private fun canOperate() = realSession() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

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
        canOperate() && VaultKey.generation(this) == generation

    private val saveKey = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val text = pendingBackup
        val generation = backupGeneration
        pendingBackup = null
        backupGeneration = null
        if (uri == null || text == null || generation == null || !compatibleResult(generation)) return@registerForActivityResult
        val app = applicationContext
        Thread {
            val saved = runCatching {
                app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }.isSuccess
            runOnUiThread {
                if (saved && VaultKey.generation(app) == generation) VaultKey.recordFileSaved(app)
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
        readGeneration = VaultKey.generation(this)
        guard.expectReturn()
        openKey.launch(arrayOf("*/*"))
    }

    private val openArchive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val generation = archiveGeneration
        archiveGeneration = null
        if (uri == null || generation == null || !compatibleResult(generation)) return@registerForActivityResult
        // Only the document explicitly chosen here is ever opened. Never follow a URI in its metadata.
        val source = uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
            uri.authority !in setOf("$packageName.files", "$packageName.vault")
        val cached = uri.scheme == "file" && runCatching {
            java.io.File(requireNotNull(uri.path)).canonicalFile.parentFile == cacheDir.canonicalFile
        }.getOrDefault(false)
        if (source || cached) readArchive(uri, generation)
        else message("Choose a .vbv file with the Android document picker.")
    }

    private fun chooseArchive() {
        if (!canOperate()) return
        archiveGeneration = VaultKey.generation(this) ?: return
        guard.expectReturn()
        openArchive.launch(arrayOf("*/*"))
    }

    private class CheckedArchive(val checked: VaultArchiveCheck.Result, val record: VaultArchiveRecord)

    private fun archiveProblem(video: VideoRef): String? {
        val app = applicationContext
        val space = Vault.freeBytes(app)
        return when {
            Store.writeBlocked -> "Resolve the library error before restoring a video."
            Store.get(video.key) != null || Store.isPrivate(video.key) || Store.inBin(video.key) ||
                VideoFiles.privateVideos(app) { 0L }.any { it.key == video.key } ->
                "A video or saved record with this name and size already exists. Nothing will be replaced."
            space > 0 && space < video.size -> "This phone needs more free space to keep a copy."
            else -> null
        }
    }

    private fun archiveMessage(title: String, text: String) {
        protectedDialog(AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Done", null))
    }

    private fun reviewArchive(uri: Uri, generation: String, checked: VaultArchiveCheck.Result,
                              record: VaultArchiveRecord?, problem: String?) {
        val details = buildString {
            if (record != null) append(record.video.name).append("\n\n")
            append("The vault key verified all ${java.text.NumberFormat.getIntegerInstance().format(checked.mediaBytes)} bytes of video.")
            if (record != null) {
                append("\nSaved clips · ${record.clips.size}     Marks · ${record.marks.size}")
            }
            append("\n\n")
            append(problem ?: "Restore creates a decrypted copy in VB Player’s private storage. It stays out of the gallery. The encrypted .vbv file remains unchanged. Use the Settings backup for timelines.")
        }
        if (record == null || problem != null) {
            archiveMessage("File verified", details)
            return
        }
        protectedDialog(AlertDialog.Builder(this)
            .setTitle("File verified")
            .setMessage(details)
            .setNegativeButton("Done", null)
            .setPositiveButton("Restore to Private") { _, _ ->
                if (compatibleResult(generation)) readArchive(uri, generation, CheckedArchive(checked, record))
            })
    }

    /** First authenticate and discard. Only a user-confirmed second pass can create a private copy. */
    private fun readArchive(uri: Uri, generation: String, approved: CheckedArchive? = null) {
        val stopped = AtomicBoolean(false)
        val signal = CancellationSignal()
        val source = AtomicReference<java.io.InputStream?>()
        val dialog = protectedDialog(AlertDialog.Builder(this)
            .setTitle(if (approved == null) "Checking encrypted video" else "Restoring to Private")
            .setMessage("Reading the file…")
            .setNegativeButton("Stop", null)) {
            stopped.set(true)
            Thread {
                signal.cancel()
                runCatching { source.getAndSet(null)?.close() }
            }.start()
        }
        fun active() = !stopped.get() && dialog.isShowing && compatibleResult(generation)
        val app = applicationContext
        fun cancelled() = stopped.get() || !Privacy.unlocked || Privacy.decoy || VaultKey.generation(app) != generation
        Thread {
            var lastUpdate = 0L
            val progress: (Long) -> Unit = { count ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastUpdate >= 250L) {
                    lastUpdate = now
                    runOnUiThread {
                        if (active()) dialog.setMessage(if (approved == null) "${Format.size(count)} checked"
                            else "${Format.size(count)} of ${Format.size(approved.checked.mediaBytes)} restored")
                    }
                }
            }
            var pending: Vault.PendingArchive? = null
            val key = VaultKey.get(app)
            val failure = try {
                if (key == null || cancelled()) throw VaultCrypto.Cancelled()
                val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw IOException()
                val checked = descriptor.use {
                    it.createInputStream().use { input ->
                        source.set(input)
                        if (approved == null) VaultArchiveCheck.verify(key, input, ::cancelled, progress)
                        else {
                            if (archiveProblem(approved.record.video) != null) throw IOException()
                            pending = Vault.stageArchive(app, approved.record.video) { out ->
                                VaultArchiveCheck.copyVerified(key, input, out, approved.checked, ::cancelled, progress)
                            }
                            approved.checked
                        }
                    }
                }
                if (cancelled()) throw VaultCrypto.Cancelled()
                if (approved == null) {
                    val record = runCatching { VaultArchiveRecord.parse(checked) }.getOrNull()
                    val problem = if (record == null) "The size, video name or clip details could not be safely restored. The file was left unchanged."
                        else archiveProblem(record.video)
                    runOnUiThread { if (active()) reviewArchive(uri, generation, checked, record, problem) }
                } else {
                    val copy = checkNotNull(pending)
                    val ref = copy.ref
                    val text = Store.Codec.encode(mapOf(ref.key to approved.record.at(ref)), setOf(ref.key))
                    runOnUiThread {
                        if (!active()) {
                            copy.finish(false)
                            return@runOnUiThread
                        }
                        Store.restoreAsync(text, keepBoth = false, importing = ref, active = ::active) { result ->
                            copy.finish(result != null)
                            if (!active()) return@restoreAsync
                            if (result == null) archiveMessage("Video not restored",
                                Store.lastError?.message ?: "No saved record was replaced. The encrypted file is unchanged.")
                            else archiveMessage("Restored to Private",
                                "${ref.name}\n\nSaved clips · ${result.newClips}     Marks · ${result.newMarks}\n\nThe encrypted file is unchanged.")
                        }
                    }
                }
                return@Thread
            } catch (_: VaultCrypto.UnsupportedChunkSize) {
                "Check this file on the PC" to "The file uses larger chunks than this phone supports."
            } catch (_: VaultCrypto.Damaged) {
                "File could not be verified" to "Choose a complete, unchanged .vbv file exported with this vault key."
            } catch (_: Exception) {
                if (approved == null) "File could not be read" to "Check that the file is available, then choose it again."
                else "Video not restored" to "Check available space and whether a matching video already exists. The encrypted file is unchanged."
            } finally {
                source.set(null)
                key?.fill(0)
            }
            pending?.finish(false)
            runOnUiThread { if (active()) archiveMessage(failure.first, failure.second) }
        }.start()
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null || !realSession()) return@registerForActivityResult
        pendingFolder = tree
        startFolderWhenReady()
    }

    private fun startFolderWhenReady() {
        val tree = pendingFolder ?: return
        if (loadingSelection || !canOperate()) return
        pendingFolder = null
        if (!compatibleResult(folderGeneration)) return
        val key = VaultKey.get(this) ?: return
        if (refs.isNotEmpty()) PcVaultExport.start(this, refs, key, tree = tree)
        paint()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!realSession()) { finish(); return }
        pendingBackup = savedInstanceState?.getString("pendingBackup")
        backupGeneration = savedInstanceState?.getString("backupGeneration")
        readGeneration = savedInstanceState?.getString("readGeneration")
        archiveGeneration = savedInstanceState?.getString("archiveGeneration")
        folderGeneration = savedInstanceState?.getString("folderGeneration")
        pendingFolder = savedInstanceState?.getString("pendingFolder")?.let(Uri::parse)
        val selection = intent.getStringExtra(EXTRA_SELECTION)
        if (selection != null) {
            loadingSelection = true
            Thread {
                val selected = runCatching { PcVaultSelection.read(this, selection) }.getOrNull()
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    if (!realSession()) { finish(); return@runOnUiThread }
                    loadingSelection = false
                    if (selected == null) {
                        message("The saved selection could not be opened. Select the videos again.")
                        finish()
                    } else {
                        refs = selected.filter { Store.isPrivate(it.key) && !it.isRemote }
                        paint()
                        startFolderWhenReady()
                    }
                }
            }.start()
        } else {
            @Suppress("DEPRECATION")
            refs = (intent.getParcelableArrayListExtra<VideoRef>(EXTRA_REFS) ?: arrayListOf()).filter { Store.isPrivate(it.key) && !it.isRemote }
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
        folderGeneration?.let { outState.putString("folderGeneration", it) }
        pendingFolder?.let { outState.putString("pendingFolder", it.toString()) }
        readGeneration?.let { outState.putString("readGeneration", it) }
        archiveGeneration?.let { outState.putString("archiveGeneration", it) }
    }

    override fun onStart() {
        super.onStart()
        if (!realSession()) { finish(); return }
        if (!guard.start()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        PcVaultExport.addListener(changed)
        if (::list.isInitialized) paint()
    }

    override fun onResume() {
        super.onResume()
        if (realSession()) startFolderWhenReady()
    }

    override fun onStop() {
        super.onStop()
        sensitiveDialog?.dismiss()
        sensitiveDialog = null
        PcVaultExport.removeListener(changed)
        guard.stop()
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            PcVaultSelection.discard(this, intent.getStringExtra(EXTRA_SELECTION))
        }
        super.onDestroy()
    }

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(14), 0, dp(4)) })
    private fun note(s: String) = list.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })

    private fun paint() {
        if (!realSession()) { finish(); return }
        list.removeAllViews()
        val has = VaultKey.has(this)
        val key = if (has) VaultKey.get(this) else null
        head("🔑 The vault key")
        when {
            !has -> {
                note("Videos sent to the PC are locked with one key, made on this phone. The PC vault needs the same key to open them, so it is backed up two ways: a small file locked with a passphrase, and a list of words to write down.")
                list.addView(pill("🔑 Make the key", primary = true) { makeKey() }.named("pcv:make"), lp(WRAP, WRAP))
                note("\nHave a key already (another phone, or a reinstall)?")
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
        list.addView(text("Key ${VaultCrypto.fingerprint(key)} · ${VaultKey.status(this)}", 14f, R.color.text, bold = true).named("pcv:key"))
        note("Keep the passphrase or recovery words somewhere safe. Check either backup here by entering it again.")
        list.addView(pill("💾 Back up to a file…", primary = !VaultKey.backedUp(this)) { backupToFile(key) }.named("pcv:backupFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
        list.addView(pill("🔤 Show the recovery words") { showWords(key) }.named("pcv:words"), lp(WRAP, WRAP))
        list.addView(pill("Check a saved backup file…") { chooseBackupFile() }.named("pcv:checkFile"), lp(WRAP, WRAP))
        list.addView(pill("Check my written words…") { askWords() }.named("pcv:checkWords"), lp(WRAP, WRAP))

        list.addView(pill("✂ Edit a video on the PC…") {
            if (canOperate()) startActivity(Intent(this, PcRemoteCutActivity::class.java))
        }.named("pcv:remoteEdit"), lp(WRAP, WRAP))

        list.addView(pill("Check or restore a .vbv video…") { chooseArchive() }.named("pcv:checkArchive"), lp(WRAP, WRAP))
        note("Verify first. You can then restore a private copy with its saved clips and marks. Restore originals before the Settings backup.")

        head("📤 Send phone videos to your laptop")
        val job = PcVaultExport.current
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
            if (job.sent > 0 && job.where == "the PC vault") {
                note("On your laptop, select the received video in VB PC Vault and choose Play on this PC. To keep a separate, unencrypted file, use Save video copy.")
            }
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
            setText(VaultKey.address(this@PcVaultActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.muted))
            named("pcv:address")
        }
        list.addView(address, lp(MATCH, WRAP))
        list.addView(pill("📶 Send encrypted to laptop", primary = true) {
            if (!canOperate()) return@pill
            val base = PcVaultExport.base(address.text.toString())
            if (base == null) { Toast.makeText(this, "Type the address the PC vault shows, like 192.168.1.20:${PcVaultExport.DEFAULT_PORT}", Toast.LENGTH_LONG).show(); return@pill }
            VaultKey.setAddress(this, address.text.toString())
            PcVaultExport.start(this, refs, key, base = base)
            paint()
        }.named("pcv:wifi"), lp(WRAP, WRAP).apply { topMargin = dp(4); bottomMargin = dp(6) })
        note("Open VB PC Vault on the laptop, unlock it with the matching key, and start its receiver. Use the displayed address on trusted Wi-Fi or your private network. Select the received video on the laptop to play it.")
        list.addView(pill("📁 Save encrypted files to a folder…") {
            if (canOperate()) {
                folderGeneration = VaultKey.generation(this)
                guard.expectReturn()
                pickFolder.launch(null)
            }
        }.named("pcv:folder"), lp(WRAP, WRAP))
        note("For a USB drive, an SD card or a cloud folder: files named with random letters and ending .vbv, which only the PC vault with this key can open.")
    }

    private fun makeKey() {
        if (!canOperate() || VaultKey.has(this)) return
        if (!VaultKey.set(this, VaultCrypto.newKey())) {
            Toast.makeText(this, "This phone's secure storage refused to keep a key", Toast.LENGTH_LONG).show()
            return
        }
        paint()
        VaultKey.get(this)?.let { backupToFile(it) }
    }

    private fun acceptRecovery(key: ByteArray, generation: String?) {
        if (!compatibleResult(generation)) return
        val matches = VaultKey.matchesInstalled(this, key)
        if (matches == false) {
            message("This backup belongs to a different vault key.")
            return
        }
        val installed = VaultKey.get(this)
        if (installed != null) {
            if (!java.security.MessageDigest.isEqual(installed, key)) {
                message("This backup belongs to a different vault key.")
                return
            }
            VaultKey.recordVerified(this)
            message("Recovery checked. The backup opens the current vault key.")
            paint()
            return
        }
        fun install() {
            if (!compatibleResult(generation)) return
            if (!VaultKey.set(this, key)) { message("This phone could not store the recovered key."); return }
            VaultKey.recordVerified(this)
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

    private fun backupToFile(key: ByteArray) {
        if (!canOperate()) return
        val generation = VaultKey.generation(this) ?: return
        askPassphrase("💾 A passphrase for the key backup", confirm = true) { pass ->
            Thread {
                val text = try { runCatching { VaultCrypto.lockKey(key, pass) }.getOrNull() }
                    finally { pass.fill('\u0000') }
                runOnUiThread {
                    if (!compatibleResult(generation)) return@runOnUiThread
                    if (text == null) { message("Could not create the key backup."); return@runOnUiThread }
                    pendingBackup = text
                    backupGeneration = generation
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

    private fun showWords(key: ByteArray) {
        if (!canOperate()) return
        val words = VaultCrypto.toWords(key)
        val shown = words.chunked(4).mapIndexed { i, row -> row.mapIndexed { j, w -> "${i * 4 + j + 1}. $w" }.joinToString("   ") }.joinToString("\n")
        VaultKey.recordWordsShown(this)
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
        val generation = VaultKey.generation(this)
        val check = VaultKey.get(this) != null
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
