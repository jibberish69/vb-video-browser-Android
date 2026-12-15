package app.videobrowser.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.videobrowser.player.desk.DeskMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 🤝 First run: pair with the phone (docs/DESK.md §5). The phone shows its address, a code and
 * its fingerprint (Settings → Desktop access → Pair a PC). Here: type the address, compare the
 * phone's fingerprint as this PC sees it with the phone's screen, then type the code. The phone
 * is kept (pinned) only when both proofs check out.
 */
@Composable
internal fun PairScreen(id: DesktopIdentity, onPaired: (PairedPhone) -> Unit) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var seen by remember { mutableStateOf<Pair<PhoneClient.Pairing, PhoneClient.Pairing.Seen>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var trouble by remember { mutableStateOf<String?>(null) }

    fun connect() {
        val host = address.substringBefore(':').trim()
        val port = address.substringAfter(':', "").trim().toIntOrNull() ?: DeskMath.PORT
        busy = true; trouble = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { PhoneClient.Pairing(id, host, port).let { it to it.look() } } }
            busy = false
            r.onSuccess { seen = it }.onFailure { trouble = phoneTrouble(it) }
        }
    }

    fun pair() {
        val (pairing, s) = seen ?: return
        if (DeskMath.normalizeCode(code) == null) { trouble = "A code is 10 letters and numbers, like 7Q2K9-M4XHT."; return }
        busy = true; trouble = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { pairing.pair(s, code, DeskApp.pcName()) } }
            busy = false
            code = ""
            r.onSuccess(onPaired).onFailure { trouble = phoneTrouble(it) }
        }
    }

    Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("🤝 Pair with your phone", style = MaterialTheme.typography.headlineSmall)
            Text(
                "On the phone, in VB Player: Settings → 🖥 Desktop access → turn it on, then 🤝 Pair a PC. " +
                    "Both must be on the same home Wi-Fi.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    address, { address = it; seen = null }, label = { Text("Address shown on the phone") },
                    placeholder = { Text("192.168.1.20:39418") }, singleLine = true, modifier = Modifier.width(320.dp),
                )
                Button(onClick = ::connect, enabled = !busy && address.isNotBlank()) { Text("Connect") }
            }
            seen?.let { (_, s) ->
                Text("The phone's fingerprint, as this PC sees it. It must match the one on the phone's screen:", style = MaterialTheme.typography.bodyMedium)
                Fingerprint(DeskMath.showFingerprint(s.phoneFp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(code, { code = it }, label = { Text("Code shown on the phone") }, placeholder = { Text("XXXXX-XXXXX") }, singleLine = true, modifier = Modifier.width(320.dp))
                    Button(onClick = ::pair, enabled = !busy && code.isNotBlank()) { Text("Pair") }
                    TextButton(onClick = { seen = null }) { Text("Not the same") }
                }
            }
            trouble?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("This PC's fingerprint (the phone shows it once paired):", style = MaterialTheme.typography.bodySmall)
            Fingerprint(DeskMath.showFingerprint(id.fingerprint))
        }
    }
}

@Composable
private fun Fingerprint(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
}
