package app.videobrowser.desk.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.BackgroundUi
import app.videobrowser.desk.DeskApp
import app.videobrowser.desk.DeskPrefs
import app.videobrowser.desk.PickMenu
import app.videobrowser.desk.VERSION
import app.videobrowser.desk.clip.KeyMap

/** ⚙ What the owner can choose. */
@Composable
internal fun SettingsDialog(app: DeskApp, ui: BackgroundUi, close: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text("⚙ Settings") }, confirmButton = { TextButton(onClick = close) { Text("Done") } },
    text = {
        val p = app.prefs.values
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Tick("Start videos with the sound off", p.muted) { on -> app.prefs.update { it.copy(muted = on) } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("When a video ends")
                PickMenu(p.after.label, DeskPrefs.After.entries, p.after, { it.label }) { x -> app.prefs.update { it.copy(after = x) } }
            }
            if (ui.traySupported) Tick("Keep running in the tray when the window closes", ui.values.keepInTray, ui.setKeepInTray)
            if (ui.autostartSupported) Tick("Start with Windows", ui.values.startWithWindows, ui.setStartWithWindows)
            Text("VB Desk $VERSION", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
        }
    },
)

@Composable
private fun Tick(text: String, on: Boolean, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Checkbox(on, set)
    Text(text)
}

/** ❓ How things are done here, tab by tab, and the player's keys. */
@Composable
internal fun HelpDialog(close: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text("❓ Help and keys") }, confirmButton = { TextButton(onClick = close) { Text("OK") } },
    modifier = Modifier.widthIn(max = 760.dp),
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((head, text) in HELP) { Text(head, fontWeight = FontWeight.Bold); Text(text) }
            Text("⌨ In the player", Modifier.padding(top = 8.dp), fontWeight = FontWeight.Bold)
            for ((k, what) in KeyMap.TABLE) Row { Text(k, Modifier.width(210.dp)); Text(what) }
        }
    },
)

private val HELP = listOf(
    "🎞 Videos" to "Click a video to play it. Tick ☐ on several, then play them one after another or side by side (up to 12), make them favorites, tag them, or put them in a playlist. ⋯ under a video has the same for one.",
    "✂ Clips" to "Every clip of every video. A click plays the clip over and over in its video, where you can also change it. ⋯ names, tags, rates, turns off, saves as a video, or deletes it.",
    "▦ Wall" to "Your clips on up to 12 tiles. Put the mouse on a tile for its buttons: back, pause, next, 📌 stay on this clip, sound, ▤ pick a clip, ⤢ open it big, ✕ off the wall. A click on a tile goes to its next clip. Choose which clips play by stars, tag, playlist or favorites.",
    "🔒 Private" to "The same tabs for your private videos, after your PIN here and a tap on your phone. Ctrl+L locks it at once.",
    "🎬 Saves" to "Clips, edits and side-by-side videos saved as new video files, here or on the phone.",
    "Sound" to "Videos start with the sound off (⚙ Settings). With several on screen, one has sound at a time.",
    "Your phone keeps everything" to "What you change here is sent to VB Player on your phone. While the phone is away, changes wait here and go when it's back.",
)
