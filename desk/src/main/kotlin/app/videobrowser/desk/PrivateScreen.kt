package app.videobrowser.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import app.videobrowser.desk.screens.Jobs
import app.videobrowser.desk.screens.PrivateJobs
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** libVLC options for private media: no media library, no recent list (docs/DESK.md §8.13). */
private val PRIVATE_MEDIA = arrayOf(":no-media-library")

/**
 * 🔒 The Private tab (docs/DESK.md §8.13): Unlock, the PIN pad, "Tap Allow on your phone", and
 * once open the private library with the same grid, player and wall as the public one. Whether
 * the phone took the real PIN or the decoy one, this looks the same: the PC can't tell.
 */
@Composable
internal fun PrivateScreen(app: DeskApp, jobs: Jobs? = null) {
    val p = app.priv
    when (p.step) {
        PrivateArea.Step.LOCKED -> Message(
            p.message ?: "Your private videos stay on your phone. Opening them here takes your PIN on this PC and a tap on your phone.",
        ) { Button(onClick = { p.openPad() }) { Text("🔒 Unlock") } }
        PrivateArea.Step.PAD -> PinPadScreen(p)
        PrivateArea.Step.WAITING -> Waiting(p)
        PrivateArea.Step.OPEN -> OpenArea(app, p, jobs)
    }
}

@Composable
private fun Waiting(p: PrivateArea) {
    val left by produceState(60L, p.waitingUntil) {
        while (true) {
            value = ((p.waitingUntil - System.nanoTime() / 1_000_000 + 999) / 1000).coerceAtLeast(0)
            delay(250)
        }
    }
    Message("") {
        Text("Tap Allow on your phone", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("$left s", style = MaterialTheme.typography.bodyLarge)
        OutlinedButton(onClick = { p.cancelWait() }) { Text("Cancel") }
    }
}

@Composable
private fun OpenArea(app: DeskApp, p: PrivateArea, jobs: Jobs?) {
    val m = p.mirror ?: return
    val c = app.client ?: return
    val upstream = remember(c, m) { p.upstream(c, m) }
    val editor = LibraryEditor.of(p) ?: return
    // Private media never goes through a link: callbacks only.
    val a = Area(
        p, editor, p.stage, app.prefs, upstream, { null }, PRIVATE_MEDIA, loading = false, pictures = m, picture = { mid, at -> p.picture(mid, at) }, secret = true,
        empty = "No private videos.", jobs = jobs, pc = { p.privateClient() }, features = { app.features }, asks = p.asks(), open = { p.playing = it }, toWall = { p.stage.side.clear(); p.playing = null; p.tab = PrivateArea.Tab.WALL },
    )
    p.playing?.let { v -> Column { EditorWatch(a); PlayerScreen(a, v) }; return }
    if (p.stage.side.isNotEmpty()) { SideScreen(a); return }
    Column(Modifier.fillMaxSize()) {
        if (!LocalFullScreen.current.value) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TabRow(selectedTabIndex = p.tab.ordinal, modifier = Modifier.width(520.dp)) {
                Tab(p.tab == PrivateArea.Tab.VIDEOS, onClick = { p.tab = PrivateArea.Tab.VIDEOS }, text = { Text("🎞 Videos") })
                Tab(p.tab == PrivateArea.Tab.CLIPS, onClick = { p.tab = PrivateArea.Tab.CLIPS }, text = { Text("✂ Clips") })
                Tab(p.tab == PrivateArea.Tab.WALL, onClick = { p.tab = PrivateArea.Tab.WALL }, text = { Text("▦ Wall") })
                Tab(p.tab == PrivateArea.Tab.JOBS, onClick = { p.tab = PrivateArea.Tab.JOBS }, text = { Text("🎬 Saves") })
            }
            Spacer(Modifier.weight(1f))
            FilledTonalButton(onClick = { p.lockByOwner() }) { Text("🔒 Lock") }
        }
        if (p.captureNotBlocked) Text(
            "Screen capture can't be blocked on this Windows",
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(8.dp),
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        EditorWatch(a)
        when (p.tab) {
            // The find box and the names typed read keys themselves, never through a text field (no IME, no clipboard).
            PrivateArea.Tab.VIDEOS -> VideosScreen(a)
            PrivateArea.Tab.CLIPS -> ClipsScreen(a)
            PrivateArea.Tab.WALL -> WallScreen(a)
            PrivateArea.Tab.JOBS -> if (jobs != null) PrivateJobs(jobs, p, m.library, m.library.edits, c.phone.fp, onPlay = { a.wall(WallPick(edit = it.id)) })
        }
    }
}

/** The digit a key types on the pad (the number row and the number pad), null for any other. */
internal fun padDigit(key: Key): Char? {
    val row = listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)
    val pad = listOf(Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4, Key.NumPad5, Key.NumPad6, Key.NumPad7, Key.NumPad8, Key.NumPad9)
    val i = row.indexOf(key).takeIf { it >= 0 } ?: pad.indexOf(key).takeIf { it >= 0 } ?: return null
    return '0' + i
}

/**
 * 🔢 The PIN pad: 0 to 9, ⌫ and OK as buttons (and the keyboard's digits, ⌫, Enter and Esc),
 * dots for what's typed. Not a text field, so nothing of the PIN reaches an IME, autofill, an
 * undo history or the clipboard. It's cleared when the window loses focus.
 */
@Composable
private fun PinPadScreen(p: PrivateArea) {
    val pad = p.pad
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { if (!focused) pad.focusLost() }
    val blockedFor by produceState(0L, p.padBlockedUntil) {
        while (true) {
            value = ((p.padBlockedUntil - System.nanoTime() / 1_000_000 + 999) / 1000).coerceAtLeast(0)
            if (value == 0L) break
            delay(250)
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(
        Modifier.fillMaxSize().focusRequester(focus).focusable().onKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (e.key) {
                Key.Backspace -> { pad.back(); true }
                Key.Enter, Key.NumPadEnter -> { if (blockedFor == 0L) p.submit(); true }
                Key.Escape -> { p.cancelPad(); true }
                else -> padDigit(e.key)?.let { pad.press(it); true } ?: false
            }
        },
        Alignment.Center,
    ) {
        Column(Modifier.widthIn(max = 360.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Your PIN", style = MaterialTheme.typography.titleMedium)
            Text(
                if (pad.length == 0) "–" else List(pad.length) { "●" }.joinToString(" "),
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
            )
            p.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (blockedFor > 0) Text("Wait $blockedFor s", style = MaterialTheme.typography.bodySmall)
            val rows = listOf(listOf('1', '2', '3'), listOf('4', '5', '6'), listOf('7', '8', '9'))
            for (r in rows) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (d in r) PadKey(d.toString()) { pad.press(d) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PadKey("⌫") { pad.back() }
                PadKey("0") { pad.press('0') }
                PadKey("OK", enabled = pad.ready && blockedFor == 0L) { p.submit() }
            }
            TextButton(onClick = { p.cancelPad() }) { Text("Cancel") }
        }
    }
}

@Composable
private fun PadKey(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    // Buttons never take focus away from the pad's key handling for long: the pad asks again.
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(84.dp, 56.dp)) {
        Text(label, style = MaterialTheme.typography.titleLarge)
    }
}

/** The 🔒 Lock button in the top bar while the private area is open. */
@Composable
internal fun LockButton(app: DeskApp) {
    if (app.priv.isOpen) TextButton(onClick = { app.priv.lockByOwner() }) { Text("🔒 Lock") }
}
