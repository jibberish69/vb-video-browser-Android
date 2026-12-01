package app.videobrowser.player.pcvault

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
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
    private val changed = { if (!isDestroyed) paint() }
    /** The key's backup text, waiting for the place to save it. */
    private var pendingBackup: String? = null

    private val saveKey = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val text = pendingBackup
        pendingBackup = null
        if (uri == null || text == null) return@registerForActivityResult
        val ok = runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) } }.isSuccess
        if (ok) VaultKey.setBackedUp(this)
        Toast.makeText(this, if (ok) "🔑 Key backup saved. Keep it and its passphrase somewhere safe: the PC vault needs both." else "Couldn't save the backup there", Toast.LENGTH_LONG).show()
        paint()
    }
    private val openKey = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = runCatching { contentResolver.openInputStream(uri)!!.use { it.readBytes().take(8192).toByteArray().toString(Charsets.UTF_8) } }.getOrNull()
        if (text == null) { Toast.makeText(this, "Couldn't read that file", Toast.LENGTH_LONG).show(); return@registerForActivityResult }
        askPassphrase("🔑 The backup's passphrase", confirm = false) { pass ->
            val key = VaultCrypto.unlockKey(text, pass)
            if (key == null) Toast.makeText(this, "That isn't a key backup, or the passphrase is wrong", Toast.LENGTH_LONG).show()
            else restored(key)
        }
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val key = VaultKey.get(this)
        if (tree == null || key == null) return@registerForActivityResult
        PcVaultExport.start(this, refs, key, tree = tree)
        paint()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        // 🎭 Under the decoy PIN there is nothing to send and no key to show.
        if (Privacy.decoy) { finish(); return }
        @Suppress("DEPRECATION")
        refs = (intent.getParcelableArrayListExtra<VideoRef>(EXTRA_REFS) ?: arrayListOf()).filter { Store.isPrivate(it.key) && !it.isRemote }
        savedInstanceState?.getString("pendingBackup")?.let { pendingBackup = it }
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
    }

    override fun onStart() {
        super.onStart()
        if (!guard.start()) return
        PcVaultExport.addListener(changed)
        if (::list.isInitialized) paint()
    }

    override fun onStop() {
        super.onStop()
        PcVaultExport.removeListener(changed)
        guard.stop()
    }

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(14), 0, dp(4)) })
    private fun note(s: String) = list.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })

    private fun paint() {
        list.removeAllViews()
        val has = VaultKey.has(this)
        val key = if (has) VaultKey.get(this) else null
        head("🔑 The vault key")
        when {
            !has -> {
                note("Videos sent to the PC are locked with one key, made on this phone. The PC vault needs the same key to open them, so it is backed up two ways: a small file locked with a passphrase, and a list of words to write down.")
                list.addView(pill("🔑 Make the key", primary = true) { makeKey() }.named("pcv:make"), lp(WRAP, WRAP))
                note("\nHave a key already (another phone, or a reinstall)?")
                list.addView(pill("📂 Restore from a backup file…") { guard.expectReturn(); openKey.launch(arrayOf("*/*")) }.named("pcv:restoreFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
                list.addView(pill("🔤 Restore from the words…") { askWords() }.named("pcv:restoreWords"), lp(WRAP, WRAP))
                return
            }
            key == null -> {
                note("This phone can't unlock its saved key any more (that happens after the phone's screen lock is reset, or the app's data is moved to another phone). Restore it from your backup; the videos already on the PC are not affected.")
                list.addView(pill("📂 Restore from a backup file…", primary = true) { guard.expectReturn(); openKey.launch(arrayOf("*/*")) }.named("pcv:restoreFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
                list.addView(pill("🔤 Restore from the words…") { askWords() }.named("pcv:restoreWords"), lp(WRAP, WRAP))
                return
            }
        }
        key!!
        list.addView(text("Key ${VaultCrypto.fingerprint(key)}" + if (VaultKey.backedUp(this)) " · backed up ✓" else " · ⚠ not backed up yet", 14f, R.color.text, bold = true).named("pcv:key"))
        note(if (VaultKey.backedUp(this)) "The PC vault shows the same eight characters when it has this key."
            else "Back it up now: without a backup, losing or resetting this phone means videos already on the PC can never be opened.")
        list.addView(pill("💾 Back up to a file…", primary = !VaultKey.backedUp(this)) { backupToFile(key) }.named("pcv:backupFile"), lp(WRAP, WRAP).apply { bottomMargin = dp(6) })
        list.addView(pill("🔤 Show the recovery words") { showWords(key) }.named("pcv:words"), lp(WRAP, WRAP))

        head("📤 Send to the PC vault")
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
                "✓ ${job.sent} sent to ${job.where}",
                if (job.skipped > 0) "${job.skipped} passed over (there already, or no longer private)" else null,
                if (job.cancelled) "stopped" else null,
                if (job.failed.isNotEmpty()) "⚠ ${job.failed.size} failed: " + job.failed.take(3).joinToString("; ") { "${it.first.name} (${it.second})" } else null,
            )
            list.addView(text(parts.joinToString(" · "), 14f, R.color.text).named("pcv:result"), lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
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
        list.addView(pill("📶 Send over Wi-Fi", primary = true) {
            val base = PcVaultExport.base(address.text.toString())
            if (base == null) { Toast.makeText(this, "Type the address the PC vault shows, like 192.168.1.20:${PcVaultExport.DEFAULT_PORT}", Toast.LENGTH_LONG).show(); return@pill }
            VaultKey.setAddress(this, address.text.toString())
            PcVaultExport.start(this, refs, key, base = base)
            paint()
        }.named("pcv:wifi"), lp(WRAP, WRAP).apply { topMargin = dp(4); bottomMargin = dp(6) })
        note("The phone and the PC must be on the same Wi-Fi, with the PC vault program open and holding this key.")
        list.addView(pill("📁 Save encrypted files to a folder…") { guard.expectReturn(); pickFolder.launch(null) }.named("pcv:folder"), lp(WRAP, WRAP))
        note("For a USB drive, an SD card or a cloud folder: files named with random letters and ending .vbv, which only the PC vault with this key can open.")
    }

    private fun makeKey() {
        if (!VaultKey.set(this, VaultCrypto.newKey())) {
            Toast.makeText(this, "This phone's secure storage refused to keep a key", Toast.LENGTH_LONG).show()
            return
        }
        paint()
        VaultKey.get(this)?.let { backupToFile(it) }
    }

    private fun restored(key: ByteArray) {
        if (!VaultKey.set(this, key)) { Toast.makeText(this, "This phone's secure storage refused to keep the key", Toast.LENGTH_LONG).show(); return }
        VaultKey.setBackedUp(this)
        Toast.makeText(this, "🔑 Key ${VaultCrypto.fingerprint(key)} restored", Toast.LENGTH_LONG).show()
        paint()
    }

    private fun backupToFile(key: ByteArray) = askPassphrase("💾 A passphrase for the key backup", confirm = true) { pass ->
        // Stretching the passphrase takes a moment: off the main thread.
        Thread {
            val text = VaultCrypto.lockKey(key, pass)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                pendingBackup = text
                guard.expectReturn()
                saveKey.launch("vb-pc-vault-${VaultCrypto.fingerprint(key)}.vbkey")
            }
        }.start()
    }

    internal fun askPassphrase(title: String, confirm: Boolean, then: (CharArray) -> Unit): AlertDialog {
        fun field(hint: String, name: String) = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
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
        val d = AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK", null).setNegativeButton("Cancel", null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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

    private fun showWords(key: ByteArray): AlertDialog {
        val words = VaultCrypto.toWords(key)
        val shown = words.chunked(4).mapIndexed { i, row -> row.mapIndexed { j, w -> "${i * 4 + j + 1}. $w" }.joinToString("   ") }.joinToString("\n")
        VaultKey.setBackedUp(this)
        return AlertDialog.Builder(this)
            .setTitle("🔤 Recovery words for key ${VaultCrypto.fingerprint(key)}")
            .setMessage("Write these ${words.size} words down in order, on paper, and keep it somewhere safe. Anyone who has them can open the videos sent to the PC.\n\n$shown")
            .setPositiveButton("I've written them down") { _, _ -> paint() }
            .show()
    }

    private fun askWords(): AlertDialog {
        val typed = EditText(this).apply {
            hint = "The ${VaultCrypto.KEY_BYTES + 2} words, in order"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            named("pcv:wordsIn")
        }
        val d = AlertDialog.Builder(this).setTitle("🔤 Restore the key from its words")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), 0); addView(typed, lp(MATCH, WRAP)) })
            .setPositiveButton("Restore", null).setNegativeButton("Cancel", null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val key = VaultCrypto.fromWords(typed.text.toString())
            if (key == null) Toast.makeText(this, "Those words don't make a key: check the spelling and the order", Toast.LENGTH_LONG).show()
            else { d.dismiss(); restored(key) }
        }
        return d
    }

    companion object {
        const val EXTRA_REFS = "refs"
        const val MIN_PASS = 10
        fun intent(context: Context, refs: List<VideoRef>) = Intent(context, PcVaultActivity::class.java).putParcelableArrayListExtra(EXTRA_REFS, ArrayList(refs))
    }
}
