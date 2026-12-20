package app.videobrowser.player.pcvault

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.dp

/** The PC reads its own source and keeps a private master. Only the encrypted phone copy comes back. */
class PcRemoteCutActivity : VBActivity() {
    private val guard = Privacy.Guard(this)
    private lateinit var form: LinearLayout
    private lateinit var address: EditText
    private lateinit var source: EditText
    private lateinit var start: EditText
    private lateinit var end: EditText
    private lateinit var result: TextView
    private lateinit var recent: Button
    private var recentDialog: AlertDialog? = null
    private var lookupSequence = 0
    private var formGeneration: String? = null
    private var chosenUpload: String? = null
    private var preselectRecent = false
    private lateinit var useClip: Button
    private lateinit var render: Button
    private lateinit var clear: Button
    private lateinit var fromFile: Button
    private val changed = { refresh() }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && Privacy.unlocked && !Privacy.decoy && !PcRemoteCutJobs.busy) {
            val key = VaultKey.get(this)
            if (key != null) PcRemoteCutJobs.importFile(this, uri, key)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        guard.create()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!Privacy.unlocked || Privacy.decoy) { finish(); return }
        val scroll = ScrollView(this)
        form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        scroll.addView(form)
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val pending = runCatching { PcRemoteCutJobs.pending(this) }.getOrNull()
        formGeneration = VaultKey.generation(this)
        val restored = savedInstanceState?.takeIf { it.containsKey("vaultGeneration") && it.getString("vaultGeneration") == formGeneration }
        preselectRecent = pending == null && restored == null
        label("Cut on PC", 22f)
        label("Choose one range from a video in your PC vault. The PC keeps the master. A verified copy is saved to this phone’s private area.")
        address = field("PC vault address", pending?.server ?: restored?.getString("host") ?: VaultKey.address(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        source = field("PC source ID", pending?.source ?: restored?.getString("source") ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        chosenUpload = if (restored?.getBoolean("pickedUpload") == true && pending == null) source.text.toString() else null
        source.doAfterTextChanged { if (it.toString() != chosenUpload) chosenUpload = null }
        recent = button("Choose a recent upload") { loadRecent(choose = true) }
        label("Choose a video sent from this phone to this PC, or enter the ID from the PC vault.")
        label("Enter seconds or a timecode, such as 1:03:25.250.")
        val timeInput = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        start = field("Start time", pending?.startMs?.let(::seconds) ?: restored?.getString("start") ?: "0", timeInput)
        end = field("End time", pending?.endMs?.let(::seconds) ?: restored?.getString("end").orEmpty(), timeInput)
        val length = label("")
        fun showLength() {
            val a = PcCutRequest.milliseconds(start.text.toString())
            val b = PcCutRequest.milliseconds(end.text.toString())
            length.text = when {
                start.text.isBlank() || end.text.isBlank() -> ""
                a == null || b == null -> "Use seconds or a timecode with up to three decimal places."
                b <= a -> "End time must be after the start."
                else -> "Cut length: ${seconds(b - a)} seconds"
            }
        }
        start.doAfterTextChanged { showLength() }
        end.doAfterTextChanged { showLength() }
        showLength()
        var previousServer = PcVaultExport.base(address.text.toString())
        address.doAfterTextChanged {
            val server = PcVaultExport.base(it.toString())
            if (previousServer != server) {
                previousServer = server
                lookupSequence++
                if (chosenUpload != null) {
                    source.setText("")
                    start.setText("0")
                    end.setText("")
                }
            }
        }
        useClip = button("Use a saved clip") {
            PcCutClipPicker.show(this, { address.text.toString() }, { source.text.toString() }) { a, b ->
                start.setText(seconds(a))
                end.setText(seconds(b))
            }
        }
        render = button("Render and save both copies") { submit() }
        clear = button("Clear saved request") {
            PcRemoteCutJobs.forget(this)
            result.text = "Request cleared on this phone. Any completed PC master stays in the vault."
        }
        result = label("")
        result.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fromFile = button("Import an encrypted PC video from a folder") {
            guard.expectReturn()
            pick.launch(arrayOf("application/octet-stream", "*/*"))
        }
        label("Folder import restores the video file only. Clip lists and project edits stay with the source.")
        button("Back") { finish() }
    }

    private fun loadRecent(choose: Boolean) {
        val server = PcVaultExport.base(address.text.toString())
        if (server == null) {
            if (choose) result.text = "Enter the PC vault address first."
            return
        }
        val generation = VaultKey.generation(this)
        if (generation != formGeneration) { finish(); return }
        if (generation == null) {
            if (choose) result.text = "Restore your PC vault key first."
            return
        }
        val number = ++lookupSequence
        fun active() = number == lookupSequence && !isFinishing && !isDestroyed &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && source.isEnabled &&
            Privacy.unlocked && !Privacy.decoy && !PcRemoteCutJobs.busy &&
            VaultKey.generation(this) == generation && PcVaultExport.base(address.text.toString()) == server
        if (choose) result.text = "Finding uploads to this PC…"
        Thread({
            val sources = runCatching {
                VaultKey.get(this)?.let { key ->
                    try { PcVaultExport.recentSources(this, key, server) }
                    finally { key.fill(0) }
                }.orEmpty()
            }
            runOnUiThread {
                if (!active()) return@runOnUiThread
                val rows = sources.getOrNull()
                if (rows.isNullOrEmpty()) {
                    if (choose) result.text = if (rows == null) "Could not read recent uploads." else
                        "No recent uploads match this PC and the videos in your private area."
                } else if (!choose) {
                    if (source.text.isBlank()) {
                        chosenUpload = rows.first().id
                        source.setText(chosenUpload)
                    }
                } else {
                    result.text = ""
                    val titles = rows.map { "${it.ref.name}  ·  ${it.id.takeLast(8)}" }.toTypedArray()
                    val dialog = AlertDialog.Builder(this)
                        .setTitle("Uploads to this PC")
                        .setItems(titles) { _, index ->
                            if (active()) {
                                val row = rows[index]
                                val ref = Store.get(row.ref.key)?.ref
                                if (ref != row.ref || !Store.isPrivate(row.ref.key)) {
                                    result.text = "That source changed. Choose a recent upload again."
                                } else {
                                    chosenUpload = row.id
                                    if (source.text.toString() != row.id) {
                                        source.setText(row.id)
                                        start.setText("0")
                                        end.setText("")
                                    }
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .create()
                    recentDialog = dialog
                    dialog.setOnDismissListener { if (recentDialog === dialog) recentDialog = null }
                    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    dialog.show()
                }
            }
        }, "pc-vault-recent-uploads").start()
    }

    private fun seconds(ms: Long): String = java.math.BigDecimal.valueOf(ms, 3).stripTrailingZeros().toPlainString()

    private fun label(value: String, points: Float = 15f): TextView = TextView(this).apply {
        text = value
        textSize = points
        setPadding(0, dp(6), 0, dp(4))
        form.addView(this)
    }

    private fun field(title: String, value: String, kind: Int): EditText {
        val caption = label(title)
        return EditText(this).apply {
            id = View.generateViewId()
            caption.labelFor = id
            inputType = kind
            setSingleLine()
            setText(value)
            isSaveEnabled = false
            form.addView(this)
        }
    }

    private fun button(title: String, action: () -> Unit): Button = Button(this).apply {
        text = title
        isAllCaps = false
        setOnClickListener { action() }
        form.addView(this)
    }

    private fun submit() {
        if (!Privacy.unlocked || Privacy.decoy || PcRemoteCutJobs.busy) return
        if (VaultKey.generation(this) != formGeneration) { finish(); return }
        val server = PcVaultExport.base(address.text.toString())
        val begin = PcCutRequest.milliseconds(start.text.toString())
        val finishAt = PcCutRequest.milliseconds(end.text.toString())
        val id = source.text.toString().trim().lowercase(java.util.Locale.ROOT)
        if (server == null || !id.matches(Regex("[0-9a-f]{32}")) || begin == null || finishAt == null || finishAt <= begin) {
            result.text = "Enter a PC address, a 32-character video ID and an end time after the start. Times accept up to three decimal places."
            return
        }
        val key = VaultKey.get(this)
        if (key == null) { result.text = "Restore your PC vault key first."; return }
        try {
            val saved = PcRemoteCutJobs.pending(this)
            val request = saved ?: PcCutRequest(server, id, begin, finishAt, VaultCrypto.hex(VaultCrypto.randomBytes(16)))
            if (request.server != server || request.source != id || request.startMs != begin || request.endMs != finishAt) {
                key.fill(0)
                result.text = "Clear the previous request before changing its source or cut times."
                return
            }
            VaultKey.setAddress(this, server)
            PcRemoteCutJobs.render(this, request, key)
        } catch (_: Exception) {
            key.fill(0)
            result.text = "The pending request could not be saved. Check storage or clear the previous request."
        }
    }

    private fun refresh() {
        if (!::form.isInitialized || !Privacy.unlocked || Privacy.decoy) return
        val saved = runCatching { PcRemoteCutJobs.pending(this) }
        val pending = saved.getOrNull() != null
        val busy = PcRemoteCutJobs.busy
        val editable = !busy && !pending && saved.isSuccess
        listOf(address, source, start, end).forEach { it.isEnabled = editable }
        recent.isEnabled = editable
        useClip.isEnabled = editable
        render.isEnabled = !busy && saved.isSuccess
        render.text = if (pending) "Retry saved cut" else "Render and save both copies"
        clear.visibility = if (!busy && (pending || saved.isFailure)) View.VISIBLE else View.GONE
        fromFile.isEnabled = !busy
        result.text = when {
            saved.isFailure -> "The saved request cannot be read. Clear it to create a new one."
            PcRemoteCutJobs.message.isNotEmpty() -> PcRemoteCutJobs.message
            pending -> "A saved cut is waiting. Retry to retrieve the same PC master and Android copy."
            else -> ""
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::form.isInitialized || !guard.start() || Privacy.decoy || VaultKey.generation(this) != formGeneration) { finish(); return }
        form.visibility = View.VISIBLE
        PcRemoteCutJobs.observe(changed)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (preselectRecent && ::source.isInitialized && source.isEnabled) {
            preselectRecent = false
            loadRecent(choose = false)
        }
    }

    override fun onPause() {
        lookupSequence++
        recentDialog?.dismiss()
        super.onPause()
    }

    override fun onStop() {
        if (::form.isInitialized) form.visibility = View.INVISIBLE
        PcRemoteCutJobs.remove(changed)
        guard.stop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::end.isInitialized || !Privacy.unlocked || Privacy.decoy) return
        outState.putString("vaultGeneration", formGeneration)
        outState.putBoolean("pickedUpload", chosenUpload != null)
        outState.putString("host", address.text.toString())
        outState.putString("source", source.text.toString())
        outState.putString("start", start.text.toString())
        outState.putString("end", end.text.toString())
    }
}
