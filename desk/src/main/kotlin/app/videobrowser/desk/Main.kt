package app.videobrowser.desk

import app.videobrowser.desk.media.FfmpegTools
import app.videobrowser.desk.render.PhoneJobs
import app.videobrowser.desk.render.RenderLog
import app.videobrowser.desk.render.RenderQueue
import app.videobrowser.desk.screens.Jobs
import app.videobrowser.desk.screens.JobsScreen
import app.videobrowser.desk.screens.StoreScreen
import app.videobrowser.desk.background.OffloadWorker
import app.videobrowser.desk.store.SyncFolders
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import app.videobrowser.desk.secure.NoDumps
import app.videobrowser.desk.secure.WindowCrash
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberWindowState
import app.videobrowser.desk.background.Autostart
import app.videobrowser.desk.background.BackupWorker
import app.videobrowser.desk.background.Background
import app.videobrowser.desk.background.BackgroundSettings
import app.videobrowser.desk.background.DeskTray
import app.videobrowser.desk.background.Finder
import app.videobrowser.desk.background.HomeNetwork
import app.videobrowser.desk.background.NetworkId
import app.videobrowser.desk.background.OwnRequests
import app.videobrowser.desk.background.TrayRules
import app.videobrowser.desk.screens.BackupScreen
import app.videobrowser.desk.screens.HelpDialog
import app.videobrowser.desk.screens.SettingsDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Every window's title, always (docs/DESK.md §8.13): never a video's, a folder's or a playlist's
 * name, and the same whether the private area is open or not.
 */
const val WINDOW_TITLE = "VB Desk"

/** This version (as in `build.gradle.kts`). */
const val VERSION = "1.5.0"

/** 🖥 VB Desk: the phone's videos, one player, and the clip wall, on a Windows PC. */
fun main(args: Array<String>) {
    // Idle connections to the phone end soon after use (the phone ends them after 30 s anyway).
    System.setProperty("jdk.httpclient.keepalive.timeout", "20")
    // No crash box or Windows Error Reporting dump, and crash reports without messages.
    NoDumps.apply()
    // Pictures are decoded from memory; ImageIO would otherwise cache streams in temp files.
    javax.imageio.ImageIO.setUseCache(false)
    // One VB Desk at a time for each user: a second start shows the first one's window, and ends here.
    val one = OneDesk.start(args) ?: return
    desk(args, one)
}

/**
 * The window's handler for exceptions in composition, layout, drawing, input and effects: wipe
 * and quit, report without messages, show nothing ([WindowCrash]); never Compose's "Error" box.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun windowExceptions(app: DeskApp): WindowExceptionHandlerFactory = WindowCrash.factory(onCrash = { app.quit() })

/**
 * 🌙 The background settings and what they drive (ROADMAP-5 §1.7), for the window's menu.
 * [status] never names a video or a phone.
 */
internal class BackgroundUi(
    val values: BackgroundSettings.Values,
    val status: Background.Status,
    val autostartSupported: Boolean,
    val traySupported: Boolean,
    val setKeepInTray: (Boolean) -> Unit,
    val setStartWithWindows: (Boolean) -> Unit,
)

/** The background pieces for [app]: the finder (pinned to the paired phone) and the mailbox. */
internal fun backgroundFor(app: DeskApp, home: java.nio.file.Path?): Background {
    val finder = Finder(
        probe = { host, port ->
            val id = app.identity
            val p = app.phone
            id != null && p != null && Finder.pinnedProbe(id, p.fpBytes)(host, port)
        },
        network = NetworkId.forThisPc(),
        home = HomeNetwork(home),
    )
    return Background(finder, onMoved = { _, host -> app.scope.launch { app.moveTo(host) } })
}

@OptIn(ExperimentalComposeUiApi::class)
private fun desk(args: Array<String>, one: OneDesk) = application {
    // Every client VB Desk makes asks [OwnRequests] before each request (ROADMAP-5 §1.7): hidden in
    // the tray, nothing goes to the phone away from home. Made right below, before the app starts.
    val own = remember { arrayOfNulls<OwnRequests>(1) }
    val app = remember { DeskApp(clientFor = { id, p -> own[0]?.client(id, p) ?: PhoneClient(id, p, gate = { false }) }) }
    val home = remember { runCatching { DeskFiles.privateDir(DeskFiles.home()) }.getOrNull() }
    val settings = remember { BackgroundSettings(home) }
    var values by remember { mutableStateOf(settings.values) }
    val autostart = remember { Autostart.forThisPc() }
    val tray = remember { isTraySupported }
    var shown by remember { mutableStateOf(!TrayRules.startHidden(args, settings.values, tray)) }
    val bg = remember { backgroundFor(app, home).also(app::useBackground) }
    val requests = remember { OwnRequests(bg).also { it.shown = shown; own[0] = it } }
    // 💾 The phone's backups on this PC (null: VB Desk's folder can't be used).
    val backups = remember { home?.let { h -> BackupWorker(h, client = { app.client }, phone = { app.phone }).also { it.register(bg) } } }
    // 🎬 Saves as videos (ROADMAP-5 §9): the phone's folder here holds what it fetches.
    val jobs = remember {
        home?.let { h ->
            val tools = FfmpegTools(Jobs.localDir())
            val log = RenderLog(h) { Sealer.forThisPc() }
            val store = { backups?.open(make = true)?.blob?.root?.takeIf { SyncFolders().allowed(it) } }
            Jobs(RenderQueue(tools, log, { app.client }, { app.priv }, { app.features }, store), PhoneJobs { app.client }, tools, log).also { j ->
                backups?.serve(RenderQueue.DIR, j.renders::locate)
                backups?.onDelete(RenderQueue.DIR, j.renders::deleted)
            }
        }
    }
    // 📦 The videos kept only on this PC (ROADMAP-5 §13), in the same folder.
    val offload = remember {
        backups?.let { b ->
            OffloadWorker(home!!, client = { app.client }, phone = { app.phone }, backups = b).also { o ->
                o.register(bg)
                b.onDeleteAsked(OffloadWorker.OFFLOAD, o::deleted)
            }
        }
    }
    // Shown: the window's requests may go (and say "Away from home" when they can't reach it).
    // Hidden: the gate shuts once the owner's lock has had its time (what's queued, then the lock).
    LaunchedEffect(shown) {
        if (shown) { requests.shown = true; app.refreshNow() }
        else if (requests.shown) { delay(HIDE_GRACE_MS); requests.shown = false }
    }
    var status by remember { mutableStateOf(Background.Status.IDLE) }
    LaunchedEffect(Unit) {
        bg.onStatus = { s -> if (s == Background.Status.CONNECTED) { backups?.connected(); offload?.connected() }; app.scope.launch { status = s } }
        bg.start()
        // A Run value left by an older copy in another folder is put right (or removed).
        withContext(Dispatchers.IO) { autostart.apply(settings.values.startWithWindows) }
        Vlc.warmUp(); app.start()
    }
    // VB Desk was started once more: this window it is, also out of the tray.
    LaunchedEffect(Unit) { one.listen { app.scope.launch { shown = true; delay(200); OneDesk.toFront() } } }
    // Follows the phone VB Desk talks to (paired, moved, forgotten).
    LaunchedEffect(app.phone) { bg.attach(app.client, app.phone); backups?.start(); jobs?.renders?.start(); offload?.start() }
    val quitAll = { one.quitting(); bg.stop(); app.quit(); jobs?.renders?.close(); offload?.close(); backups?.close(); Vlc.shutdown(); exitApplication() }
    val ui = BackgroundUi(
        values, status, autostart.supported, tray,
        setKeepInTray = { on -> values = settings.update { it.copy(keepInTray = on) }; if (!on) shown = true },
        setStartWithWindows = { on ->
            values = settings.update { it.copy(startWithWindows = on) }
            app.scope.launch(Dispatchers.IO) { autostart.apply(on) }
        },
    )
    if (TrayRules.showTray(values, tray)) DeskTray(status.text, onOpen = { shown = true }, onQuit = quitAll)
    val chrome = WindowChrome(ui, backups, jobs, offload, shown, onClose = {
        when (TrayRules.onClose(values, tray)) {
            // To the tray: the owner's own lock (what's queued goes first), and the player stops;
            // the window's content leaves the composition, so the wall's tiles stop too.
            TrayRules.Close.HIDE -> { app.priv.lockByOwner(); app.playing = null; shown = false }
            TrayRules.Close.QUIT -> quitAll()
        }
    })
    // The window is made inside the crash handler's provider (Window reads it where it is called).
    CompositionLocalProvider(LocalWindowChrome provides chrome, LocalWindowExceptionHandlerFactory provides remember(app) { windowExceptions(app) }) { DeskWindow(app) }
}

/** How long the window's requests may still go after it is hidden: the owner's lock sends what's queued (2 s), then locks (2 tries of 5 s). */
internal const val HIDE_GRACE_MS = 15_000L

/** What the window takes from the application around it: the ⋯ menu's background rows, the backups, shown or in the tray, and closing. */
internal class WindowChrome(val ui: BackgroundUi, val backups: BackupWorker?, val jobs: Jobs?, val offload: OffloadWorker?, val shown: Boolean, val onClose: () -> Unit)

private val LocalWindowChrome = compositionLocalOf<WindowChrome> { error("no window chrome") }

@Composable
private fun androidx.compose.ui.window.ApplicationScope.DeskWindow(app: DeskApp) {
    val chrome = LocalWindowChrome.current
    val ui = chrome.ui
    val shown = chrome.shown
    val onClose = chrome.onClose
    val ws = rememberWindowState(width = 1280.dp, height = 820.dp)
    val full = remember { mutableStateOf(false) }
    // Back to the size it had (or maximized) when it leaves full screen.
    var before by remember { mutableStateOf(androidx.compose.ui.window.WindowPlacement.Floating) }
    LaunchedEffect(full.value) {
        val filled = androidx.compose.ui.window.WindowPlacement.Fullscreen
        if (full.value) { if (ws.placement != filled) before = ws.placement; ws.placement = filled } else if (ws.placement == filled) ws.placement = before
    }
    Window(
        // Quitting: every player is stopped and released, and libVLC let go, before the JVM goes
        // (the private area is wiped and the phone told first). To the tray: only hidden.
        onCloseRequest = onClose,
        visible = shown,
        title = WINDOW_TITLE,
        state = ws,
        // Ctrl+L is the owner's lock while the private area is open (ROADMAP-5 §4.5); any other
        // key counts as use for its idle timer (never read otherwise).
        onPreviewKeyEvent = { e ->
            if (e.type == KeyEventType.KeyDown && e.isCtrlPressed && e.key == Key.L && app.priv.lockKey()) true
            else {
                app.priv.touch()
                when {
                    e.type != KeyEventType.KeyDown -> false
                    e.key == Key.F11 -> { full.value = !full.value; true }
                    e.key == Key.Escape && full.value -> { full.value = false; true }
                    else -> false
                }
            }
        },
    ) {
        // The window to keep out of screen captures while the private area shows.
        val w = window
        LaunchedEffect(w) { app.priv.guard.windows = { listOfNotNull(runCatching { com.sun.jna.Native.getWindowID(w) }.getOrNull()) } }
        // Private playback counts as use only while the owner can see the window (ROADMAP-5 §1.9).
        LaunchedEffect(ws) { snapshotFlow { ws.isMinimized }.collect { app.priv.watching = !it } }
        MaterialTheme(colorScheme = darkColorScheme()) {
            Surface(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    // Clicks, moves and the wheel count as use too (seen first, never consumed).
                    awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); app.priv.touch() } }
                },
                color = MaterialTheme.colorScheme.background,
            ) {
                // In the tray nothing is composed: a hidden window keeps its content, so the wall's
                // tiles would go on streaming the phone's clips. Leaving the composition releases
                // every tile (each screen's DisposableEffect lets its players go).
                if (shown) CompositionLocalProvider(LocalFullScreen provides full) { Shell(app, ui, chrome.backups, chrome.jobs, chrome.offload) }
            }
        }
    }
}

/** Everything in the window. */
@Composable
internal fun Shell(app: DeskApp, ui: BackgroundUi, backups: BackupWorker?, jobs: Jobs?, offload: OffloadWorker?) {
    val id = app.identity
    val full = LocalFullScreen.current.value
    val thumbs = app.thumbs
    val a = Area(
        app, app.editor, app.stage, app.prefs, app.client, { app.links() }, emptyArray(), app.loading, thumbs, { mid, at -> thumbs?.get(mid, atMs = at) }, secret = false,
        empty = if (app.loading) "Loading the phone's videos…" else "No videos from the phone yet.", jobs = jobs,
        features = { app.features }, asks = app.asks,
        open = { app.playing = it }, toWall = { app.stage.side.clear(); app.playing = null; app.tab = DeskApp.Tab.WALL },
    )
    LaunchedEffect(app.sleepAt) { if (app.sleepAt > 0) { delay((app.sleepAt - System.currentTimeMillis()).coerceAtLeast(0)); app.sleep() } }
    val there = app.tab != DeskApp.Tab.PRIVATE
    when {
        app.identityTrouble != null -> Message(app.identityTrouble!!) {
            if (app.storeBroken) Button(onClick = { app.start() }) { Text("⟳ Try again") }
            else Button(onClick = { app.newKey() }) { Text("🗝 Make a new key") }
        }
        id == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        app.phone == null -> PairScreen(id) { app.paired(it) }
        there && app.playing != null -> Column { EditorWatch(a); PlayerScreen(a, app.playing!!) }
        there && app.stage.side.isNotEmpty() -> SideScreen(a)
        !there && (app.priv.playing != null || app.priv.stage.side.isNotEmpty()) -> PrivateScreen(app, jobs)
        else -> Column(Modifier.fillMaxSize()) {
            if (!full) TopBar(app, ui)
            app.trouble?.let { Trouble(app, it) }
            if (there) EditorWatch(a)
            when (app.tab) {
                DeskApp.Tab.VIDEOS -> VideosScreen(a)
                DeskApp.Tab.CLIPS -> ClipsScreen(a)
                DeskApp.Tab.WALL -> WallScreen(a)
                DeskApp.Tab.PRIVATE -> PrivateScreen(app, jobs)
                DeskApp.Tab.JOBS -> if (jobs != null) JobsScreen(jobs, app.library, app.library.edits, onPlay = { a.wall(WallPick(edit = it.id)) }) else Message("VB Desk can't use its folder on this PC.")
                DeskApp.Tab.BACKUPS -> if (backups != null) BackupScreen(backups) else Message("VB Desk can't use its folder on this PC.")
                DeskApp.Tab.STORE -> if (offload != null) StoreScreen(offload, remember(app.library) { app.library.videos.filter { it.storeId.isNotEmpty() }.associate { it.storeId to it.ref.name } })
                else Message("VB Desk can't use its folder on this PC.")
            }
        }
    }
}

@Composable
private fun TopBar(app: DeskApp, ui: BackgroundUi) {
    var menu by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf("") }
    when (page) {
        "settings" -> SettingsDialog(app, ui) { page = "" }
        "help" -> HelpDialog { page = "" }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TabRow(selectedTabIndex = app.tab.ordinal, modifier = Modifier.width(900.dp)) {
            Tab(app.tab == DeskApp.Tab.VIDEOS, onClick = { app.tab = DeskApp.Tab.VIDEOS }, text = { Text("🎞 Videos") })
            Tab(app.tab == DeskApp.Tab.CLIPS, onClick = { app.tab = DeskApp.Tab.CLIPS }, text = { Text("✂ Clips") })
            Tab(app.tab == DeskApp.Tab.WALL, onClick = { app.tab = DeskApp.Tab.WALL }, text = { Text("▦ Wall") })
            Tab(app.tab == DeskApp.Tab.PRIVATE, onClick = { app.tab = DeskApp.Tab.PRIVATE }, text = { Text("🔒 Private") })
            Tab(app.tab == DeskApp.Tab.BACKUPS, onClick = { app.tab = DeskApp.Tab.BACKUPS }, text = { Text("💾 Backups") })
            Tab(app.tab == DeskApp.Tab.JOBS, onClick = { app.tab = DeskApp.Tab.JOBS }, text = { Text("🎬 Saves") })
            Tab(app.tab == DeskApp.Tab.STORE, onClick = { app.tab = DeskApp.Tab.STORE }, text = { Text("📦 Only here") })
        }
        Spacer(Modifier.weight(1f))
        LockButton(app)
        if (app.loading) CircularProgressIndicator(Modifier.padding(end = 8.dp).width(20.dp))
        if (ui.status == Background.Status.AWAY) Text("🏠 Away from home  ", style = MaterialTheme.typography.bodyMedium)
        Text("📱 ${app.phone?.name.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
        if (app.sleepAt > 0) TextButton(onClick = { app.sleepAt = 0 }) { Text("😴 ${java.time.Instant.ofEpochMilli(app.sleepAt).atZone(java.time.ZoneId.systemDefault()).toLocalTime().toString().take(5)} ✕") }
        TextButton(onClick = { app.refreshNow() }) { Text("⟳") }
        Box {
            TextButton(onClick = { menu = true }) { Text("⋯") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("⚙ Settings") }, onClick = { menu = false; page = "settings" })
                DropdownMenuItem(text = { Text("❓ Help and keys") }, onClick = { menu = false; page = "help" })
                for (min in listOf(15, 30, 60, 90)) DropdownMenuItem(
                    text = { Text("😴 Stop everything in $min min") }, onClick = { menu = false; app.sleepAt = System.currentTimeMillis() + min * 60_000L },
                )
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
