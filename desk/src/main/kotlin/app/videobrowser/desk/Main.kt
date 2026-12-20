package app.videobrowser.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

/** 🖥 VB Desk: the phone's public videos, one player, and the clip wall, on a Windows PC. */
fun main() {
    // Idle connections to the phone end soon after use (the phone ends them after 30 s anyway).
    System.setProperty("jdk.httpclient.keepalive.timeout", "20")
    desk()
}

private fun desk() = application {
    val app = remember { DeskApp() }
    LaunchedEffect(Unit) { Vlc.warmUp(); app.start() }
    Window(
        // Every player is stopped and released, and libVLC let go, before the JVM goes.
        onCloseRequest = { app.quit(); Vlc.shutdown(); exitApplication() },
        // A fixed title: never a video's name (docs/DESK.md §10).
        title = "VB Desk",
        state = rememberWindowState(width = 1280.dp, height = 820.dp),
    ) {
        MaterialTheme(colorScheme = darkColorScheme()) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Shell(app) }
        }
    }
}

@Composable
private fun Shell(app: DeskApp) {
    val id = app.identity
    when {
        app.identityTrouble != null -> Message(app.identityTrouble!!) {
            if (app.storeBroken) Button(onClick = { app.start() }) { Text("⟳ Try again") }
            else Button(onClick = { app.newKey() }) { Text("🗝 Make a new key") }
        }
        id == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        app.phone == null -> PairScreen(id) { app.paired(it) }
        app.playing != null -> PlayerScreen(app, app.playing!!) { app.playing = null }
        else -> Column(Modifier.fillMaxSize()) {
            TopBar(app)
            app.trouble?.let { Trouble(app, it) }
            when (app.tab) {
                DeskApp.Tab.VIDEOS -> VideosScreen(app)
                DeskApp.Tab.WALL -> WallScreen(app)
            }
        }
    }
}

@Composable
private fun TopBar(app: DeskApp) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TabRow(selectedTabIndex = app.tab.ordinal, modifier = Modifier.width(320.dp)) {
            Tab(app.tab == DeskApp.Tab.VIDEOS, onClick = { app.tab = DeskApp.Tab.VIDEOS }, text = { Text("🎞 Videos") })
            Tab(app.tab == DeskApp.Tab.WALL, onClick = { app.tab = DeskApp.Tab.WALL }, text = { Text("▦ Wall") })
        }
        Spacer(Modifier.weight(1f))
        if (app.loading) CircularProgressIndicator(Modifier.padding(end = 8.dp).width(20.dp))
        Text("📱 ${app.phone?.name.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { app.refreshNow() }) { Text("⟳ Refresh") }
        Box {
            TextButton(onClick = { menu = true }) { Text("⋯") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("🗑 Forget this phone") }, onClick = { menu = false; app.forget() })
            }
        }
    }
}

/** The phone can't be reached: try again, or give its new address (the pin stays). */
@Composable
private fun Trouble(app: DeskApp, text: String) {
    var host by remember(app.phone) { mutableStateOf(app.phone?.host.orEmpty()) }
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
        OutlinedTextField(host, { host = it }, label = { Text("Phone's address") }, singleLine = true, modifier = Modifier.width(200.dp))
        Button(onClick = { if (host.trim() == app.phone?.host) app.refreshNow() else app.moveTo(host) }) { Text("Try again") }
    }
}

@Composable
internal fun Message(text: String, action: @Composable () -> Unit = {}) {
    Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 560.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            action()
        }
    }
}
