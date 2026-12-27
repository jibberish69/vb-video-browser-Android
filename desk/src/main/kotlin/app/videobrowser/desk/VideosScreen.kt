package app.videobrowser.desk

import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.util.Format

/** What the lists ask in a dialog. */
private sealed class Ask {
    class Tags(val mids: List<String>) : Ask()
    class NewList(val mids: List<String>) : Ask()
    class Rename(val list: DeskPlaylist) : Ask()
    class Delete(val list: DeskPlaylist) : Ask()
    class Info(val video: DeskVideo) : Ask()
    /** 🙋 Something the phone asks its owner about. */
    class Files(val kind: PhoneAsk.Kind, val videos: List<DeskVideo>) : Ask()
    /** 📁 A name for a new folder with these videos in it. */
    class NewFolder(val mids: List<String>) : Ask()
    class FolderName(val folder: String) : Ask()
    class FolderDrop(val folder: String) : Ask()
}

private const val FOLDERS = "sort the vault into folders from here"

/**
 * 🎞 An area's videos: find, sort, narrow, playlists (and the private area's folders), and picking
 * several to play one after another or side by side, tag, put in a playlist or a folder, or have
 * the phone delete them or move them in or out of its vault (it asks its owner first, [PhoneAsk]).
 */
@Composable
internal fun VideosScreen(a: Area) {
    val lib = a.library
    val p = a.prefs.values
    val at = a.stage.videos
    val filters = at.filters
    // "p<id>" for a playlist, "f<name>" for a folder, null for every video.
    val asked = at.list
    val list = asked?.takeIf { if (it.startsWith("p")) it.drop(1) in lib.playlistById else it.drop(1) in lib.folders }
    val open = list?.takeIf { it.startsWith("p") }?.let { lib.playlistById[it.drop(1)] }
    val picks = at.picks
    LaunchedEffect(lib) { picks.keep { it in lib.byMid } }
    var ask by remember { mutableStateOf<Ask?>(null) }
    Column(Modifier.fillMaxSize()) {
        var find = ""
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            find = findBox(a.secret, at)
            PickMenu("⇅ ${p.sort.label}", Sort.entries, p.sort, { it.label }) { s -> a.prefs.update { it.copy(sort = s) } }
            PickMenu("☰ ${p.group.label}", Group.entries, p.group, { it.label }) { g -> a.prefs.update { it.copy(group = g) } }
            CardSize(a.prefs)
        }
        val shown = remember(lib, find, list, filters, p.sort) { LibraryView.videos(lib, list, find, filters, p.sort) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(filters.fav, onClick = { at.filters = filters.copy(fav = !filters.fav) }, label = { Text("★ Favorites") })
                FilterChip(filters.started, onClick = { at.filters = filters.copy(started = !filters.started) }, label = { Text("▶ Carry on") })
                FilterChip(filters.never, onClick = { at.filters = filters.copy(never = !filters.never) }, label = { Text("🆕 Never played") })
                FilterChip(filters.clips, onClick = { at.filters = filters.copy(clips = !filters.clips) }, label = { Text("✂ Has clips") })
                PickMenu("⏳ ${filters.length.label}", Length.entries, filters.length, { it.label }) { at.filters = filters.copy(length = it) }
                val tags = remember(lib) { LibraryView.videoTags(lib) }
                if (tags.isNotEmpty() || filters.tag.isNotEmpty()) PickMenu(if (filters.tag.isEmpty()) "🏷 Any tag" else "#${filters.tag}", listOf("") + tags, filters.tag, { if (it.isEmpty()) "Any tag" else "#$it" }) { at.filters = filters.copy(tag = it) }
                if (filters != Filters()) TextButton(onClick = { at.filters = Filters() }) { Text("✕ Clear") }
            }
            Text("${shown.size} videos", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { if (shown.all { it.mid in picks }) picks.clear() else picks.all(shown.map { it.mid }) }, enabled = shown.isNotEmpty()) { Text("☑ All") }
        }
        if (lib.playlists.isNotEmpty() || lib.folders.isNotEmpty()) Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(list == null, onClick = { at.list = null }, label = { Text("All") })
            for (f in lib.folders) FilterChip(list == "f$f", onClick = { at.list = "f$f" }, label = { Text("📁 $f", maxLines = 1) })
            for (pl in lib.playlists) FilterChip(list == "p${pl.id}", onClick = { at.list = "p${pl.id}" }, label = { Text("📃 ${pl.name}", maxLines = 1) })
        }
        if (picks.any) PickBar(a, picks, open, shown, { ask = it })
        else if (open != null) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { shown.firstOrNull()?.let { a.play(it, shown, inTurn = true) } }, enabled = shown.isNotEmpty()) { Text("▶ Play all, one after another") }
            TextButton(onClick = { a.wall(WallPick(playlist = open.id)) }) { Text("▦ Its clips on the wall") }
            TextButton(onClick = { ask = Ask.Rename(open) }) { Text("✏ Rename") }
            TextButton(onClick = { ask = Ask.Delete(open) }) { Text("🗑 Delete playlist") }
        } else if (a.secret && list != null) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val folder = list.drop(1)
            TextButton(onClick = { shown.firstOrNull()?.let { a.play(it, shown, inTurn = true) } }, enabled = shown.isNotEmpty()) { Text("▶ Play all, one after another") }
            TextButton(onClick = { if (a.can(Ops.OPS2, FOLDERS)) ask = Ask.FolderName(folder) }) { Text("✏ Rename folder") }
            TextButton(onClick = { if (a.can(Ops.OPS2, FOLDERS)) ask = Ask.FolderDrop(folder) }) { Text("🗑 Delete folder") }
        }
        when {
            lib.videos.isEmpty() -> Message(a.empty)
            shown.isEmpty() -> Message("Nothing here matches.") { if (filters != Filters()) Button(onClick = { at.filters = Filters() }) { Text("✕ Clear the filters") } }
            else -> {
                val parts = remember(shown, p.group) { LibraryView.sections(shown, p.group) }
                LazyVerticalGrid(GridCells.Adaptive(p.card.dp), Modifier.fillMaxSize().padding(8.dp), state = at.grid) {
                    for ((head, videos) in parts) {
                        if (head.isNotEmpty()) item(key = "h:$head", span = { GridItemSpan(maxLineSpan) }) {
                            Text("$head  ·  ${videos.size}", Modifier.padding(6.dp, 12.dp, 6.dp, 2.dp), fontWeight = FontWeight.Bold)
                        }
                        items(videos, key = { it.mid }) { v -> VideoCard(a, v, picks, open, shown, { a.play(v, shown) }, { ask = it }) }
                    }
                }
            }
        }
    }
    Asked(a, ask, picks) { ask = null }
}

/** − + for how big the pictures in the lists are. */
@Composable
internal fun CardSize(prefs: DeskPrefs) {
    val c = prefs.values.card
    TextButton(onClick = { prefs.update { it.copy(card = (c - 40).coerceIn(DeskPrefs.CARDS)) } }, enabled = c > DeskPrefs.CARDS.first) { Text("▫ Smaller") }
    TextButton(onClick = { prefs.update { it.copy(card = (c + 40).coerceIn(DeskPrefs.CARDS)) } }, enabled = c < DeskPrefs.CARDS.last) { Text("◻ Bigger") }
}

/** What to do with the picked videos. */
@Composable
private fun PickBar(a: Area, picks: Picks, open: DeskPlaylist?, shown: List<DeskVideo>, ask: (Ask) -> Unit) {
    val lib = a.library
    val videos = picks.ids.mapNotNull { lib.byMid[it] }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).background(MaterialTheme.colorScheme.primaryContainer).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${videos.size} picked", color = MaterialTheme.colorScheme.onPrimaryContainer)
        TextButton(onClick = { videos.firstOrNull()?.let { a.play(it, videos, inTurn = true) } }) { Text("▶ One after another") }
        TextButton(onClick = { a.stage.side.clear(); a.stage.side.addAll(videos.take(TileMath.MAX_TILES).map { it.mid }) }) {
            Text(if (videos.size > TileMath.MAX_TILES) "⊞ First ${TileMath.MAX_TILES} side by side" else "⊞ Side by side")
        }
        val allFav = videos.isNotEmpty() && videos.all { it.fav }
        TextButton(onClick = { a.editor.favorite(picks.ids.toList(), !allFav) }) { Text(if (allFav) "☆ Not a favorite" else "★ Favorite") }
        TextButton(onClick = { ask(Ask.Tags(picks.ids.toList())) }) { Text("🏷 Tags") }
        AddToList(a, picks.ids.toList(), ask)
        if (open != null) {
            TextButton(onClick = { if (a.editor.takeOut(open, picks.ids.toList())) picks.clear() }) { Text("Take out of ${open.name}") }
            PickMenu("⇅ Move", LibraryView.Move.entries, null, { it.label }) { move(a, open, picks.ids.toSet(), it, shown) }
        }
        if (a.secret) Menu("📁 Folder ▾") { close -> FolderItems(a, videos, close, ask) }
        Menu("📱 On the phone ▾") { close -> FileItems(a, videos, close, ask) }
        TextButton(onClick = { picks.clear() }) { Text("✕ Done") }
    }
}

@Composable
private fun AddToList(a: Area, mids: List<String>, ask: (Ask) -> Unit) = Menu("📃 Add to playlist ▾") { close -> ListItems(a, mids, close, ask) }

/** ▾ A button that opens a menu of [items]; each closes it. */
@Composable
private fun Menu(label: String, items: @Composable (close: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { menu = true }) { Text(label) }
        DropdownMenu(menu, onDismissRequest = { menu = false }) { items { menu = false } }
    }
}

/** ⇅ The playlist's [picked] videos move [way], past what's on screen. */
private fun move(a: Area, list: DeskPlaylist, picked: Set<String>, way: LibraryView.Move, shown: List<DeskVideo>) {
    if (a.can(Ops.OPS2, "put playlists in another order from here")) a.editor.order(list, LibraryView.moved(list.mids, picked, way, shown.map { it.mid }))
}

/** 📁 The private area's folders, for [videos]. */
@Composable
private fun FolderItems(a: Area, videos: List<DeskVideo>, close: () -> Unit, ask: (Ask) -> Unit) {
    val mids = videos.map { it.mid }
    Item("＋ New folder…", close) { if (a.can(Ops.OPS2, FOLDERS)) ask(Ask.NewFolder(mids)) }
    for (f in a.library.folders) if (videos.any { it.vaultFolder != f }) Item("📁 $f", close) { if (a.can(Ops.OPS2, FOLDERS)) a.editor.putInFolder(mids, f) }
    if (videos.any { it.vaultFolder.isNotEmpty() }) Item("Out of its folder", close) { if (a.can(Ops.OPS2, FOLDERS)) a.editor.putInFolder(mids, "") }
}

/** 🙋 What the phone can do to the files of [videos]; it asks its owner first. */
@Composable
private fun FileItems(a: Area, videos: List<DeskVideo>, close: () -> Unit, ask: (Ask) -> Unit) {
    fun files(kind: PhoneAsk.Kind) { if (a.can(PhoneAsk.FEATURE, kind.of(videos.size) + " from here")) ask(Ask.Files(kind, videos)) }
    if (videos.size == 1) Item("✏ Rename…", close) { files(PhoneAsk.Kind.RENAME) }
    if (a.secret) Item("🔓 Put back in the gallery…", close) { files(PhoneAsk.Kind.UNHIDE) }
    else Item("🔒 Move into the vault…", close) { files(PhoneAsk.Kind.HIDE) }
    Item("🗑 Delete from the phone…", close) { files(PhoneAsk.Kind.DELETE) }
}

@Composable
private fun ListItems(a: Area, mids: List<String>, close: () -> Unit, ask: (Ask) -> Unit) {
    Item("＋ New playlist…", close) { ask(Ask.NewList(mids)) }
    for (pl in a.library.playlists) Item("📃 ${pl.name}", close) { a.editor.addTo(pl, mids) }
}

/** One video: a click plays it (or picks it, once something is picked). */
@Composable
private fun VideoCard(a: Area, v: DeskVideo, picks: Picks, open: DeskPlaylist?, shown: List<DeskVideo>, onPlay: () -> Unit, ask: (Ask) -> Unit) {
    val picked = v.mid in picks
    Column(
        Modifier.padding(6.dp).then(if (picked) Modifier.border(3.dp, MaterialTheme.colorScheme.primary) else Modifier)
            .clickable { if (picks.any) picks.flip(v.mid) else onPlay() },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), Alignment.Center) {
            Shot(a, v, -1)
            Badge(Format.dur(v.ref.durationMs), Modifier.align(Alignment.BottomEnd))
            if (v.clips.isNotEmpty()) Badge("✂ ${v.clips.size}", Modifier.align(Alignment.TopStart))
            Box(Modifier.align(Alignment.TopEnd)) { Small(if (picked) "☑" else "☐", on = picked) { picks.flip(v.mid) } }
            if (LibraryView.started(v) && v.ref.durationMs > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth((v.pos.toFloat() / v.ref.durationMs).coerceIn(0f, 1f)).height(3.dp).background(MaterialTheme.colorScheme.primary))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (v.fav) "★ " else "") + v.ref.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            var menu by remember { mutableStateOf(false) }
            Box {
                Text("⋯", Modifier.clickable { menu = true }.padding(8.dp, 2.dp))
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    val close = { menu = false }
                    Item(if (v.fav) "☆ Not a favorite" else "★ Favorite", close) { a.editor.favorite(listOf(v.mid), !v.fav) }
                    Item("🏷 Tags…", close) { ask(Ask.Tags(listOf(v.mid))) }
                    Item("☑ Pick", close) { picks.flip(v.mid) }
                    if (v.clips.any { it.on }) Item("▦ Its clips on the wall", close) { a.wall(WallPick(clips = v.clips.filter { it.on }.map { ClipRow.id(v.mid, it.id) }.toSet())) }
                    Item("ℹ About this video", close) { ask(Ask.Info(v)) }
                    HorizontalDivider()
                    FileItems(a, listOf(v), close, ask)
                    if (open != null) {
                        HorizontalDivider()
                        for (way in LibraryView.Move.entries) Item(way.label, close) { move(a, open, setOf(v.mid), way, shown) }
                    }
                    if (a.secret) { HorizontalDivider(); FolderItems(a, listOf(v), close, ask) }
                    HorizontalDivider()
                    ListItems(a, listOf(v.mid), close, ask)
                }
            }
        }
        if (v.tags.isNotEmpty()) Text(v.tags.joinToString(" ") { "#$it" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

/** A video's picture at [atMs] (-1: its own), fetched as it comes into view. */
@Composable
internal fun Shot(a: Area, v: DeskVideo, atMs: Long) {
    val pic by produceState<ImageBitmap?>(null, v.mid, atMs, a.pictures) { value = if (a.pictures == null) null else a.picture(v.mid, atMs) }
    Canvas(Modifier.fillMaxSize().clipToBounds()) { pic?.let { picture(it, 0f, v.look) } }
}

@Composable
private fun Asked(a: Area, ask: Ask?, picks: Picks, close: () -> Unit) {
    val lib = a.library
    when (ask) {
        null -> {}
        is Ask.Tags -> {
            val had = remember(ask) { ask.mids.mapNotNull { lib.byMid[it]?.tags?.toSet() }.reduceOrNull { x, y -> x intersect y }.orEmpty() }
            TagsDialog(if (ask.mids.size == 1) "🏷 Tags" else "🏷 Tags for ${ask.mids.size} videos", a.secret, LibraryView.videoTags(lib), had, close) { a.editor.tagVideos(ask.mids, had, it) }
        }
        is Ask.NewList -> AskText("📃 New playlist", a.secret, ok = "Make it", close = close) { if (a.editor.newPlaylist(it, ask.mids)) picks.clear() }
        is Ask.Rename -> AskText("✏ Rename the playlist", a.secret, ask.list.name, close = close) { a.editor.rename(ask.list, it) }
        is Ask.Delete -> Sure("🗑 Delete ${ask.list.name}?", "Only the playlist goes. Its videos stay on your phone.", "Delete", close) { a.editor.delete(ask.list) }
        is Ask.Info -> InfoDialog(ask.video, close)
        is Ask.Files -> AskFiles(a, ask.kind, ask.videos, close)
        is Ask.NewFolder -> AskText("📁 New folder", a.secret, ok = "Make it", max = Ops.MAX_FOLDER, close = close) { if (a.editor.putInFolder(ask.mids, it) != null) picks.clear() }
        is Ask.FolderName -> AskText("✏ Rename the folder", a.secret, ask.folder, max = Ops.MAX_FOLDER, close = close) { n -> a.editor.renameFolder(ask.folder, n)?.let { a.stage.videos.list = "f$it" } }
        is Ask.FolderDrop -> Sure("🗑 Delete the folder ${ask.folder}?", "Only the folder goes. Its videos stay in the private area.", "Delete", close) { a.editor.deleteFolder(ask.folder) }
    }
}

/** 🙋 Says what the phone will ask about, and asks it. */
@Composable
private fun AskFiles(a: Area, kind: PhoneAsk.Kind, videos: List<DeskVideo>, close: () -> Unit) {
    val asks = a.asks ?: return
    val what = videos.singleOrNull()?.let { "“${it.ref.name}”" } ?: PhoneAsk.videos(videos.size)
    val one = videos.size == 1
    when (kind) {
        PhoneAsk.Kind.RENAME -> {
            val v = videos.first()
            AskText(
                "✏ Rename the video", a.secret, v.ref.name.substringBeforeLast('.'), ok = "Rename", close = close,
                note = "The file on your phone gets this name. If another app made the video, the phone asks you first.",
            ) { n -> if (n != v.ref.name.substringBeforeLast('.')) asks.ask(kind, videos, n) }
        }
        PhoneAsk.Kind.DELETE -> Sure("🗑 Delete $what from your phone?", "Your phone asks you first. Nothing is deleted until you say yes there.", "Ask my phone", close) { asks.ask(kind, videos) }
        PhoneAsk.Kind.HIDE -> Sure(
            "🔒 Move $what into the vault?",
            "${if (one) "It leaves" else "They leave"} the phone's gallery, so WhatsApp, Photos and other apps can't see ${if (one) "it" else "them"}. Your phone asks you first.", "Ask my phone", close,
        ) { asks.ask(kind, videos) }
        PhoneAsk.Kind.UNHIDE -> Sure("🔓 Put $what back in the gallery?", "Other apps on the phone can see ${if (one) "it" else "them"} again then. Your phone asks you first.", "Ask my phone", close) { asks.ask(kind, videos) }
    }
}

/** ℹ What is known about [v]. */
@Composable
internal fun InfoDialog(v: DeskVideo, close: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text("ℹ About this video") }, confirmButton = { TextButton(onClick = close) { Text("OK") } },
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((k, x) in LibraryView.info(v)) Row { Text(k, Modifier.width(110.dp), fontWeight = FontWeight.Bold); Text(x) }
        }
    },
)
