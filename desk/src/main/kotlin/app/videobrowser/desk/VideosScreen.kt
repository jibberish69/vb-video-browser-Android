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
}

/**
 * 🎞 An area's videos: find, sort, narrow, playlists (and the private area's folders), and picking
 * several to play one after another or side by side, tag, or put in a playlist.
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
        if (picks.any) PickBar(a, picks, open, { ask = it })
        else if (open != null) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { shown.firstOrNull()?.let { a.play(it, shown, inTurn = true) } }, enabled = shown.isNotEmpty()) { Text("▶ Play all, one after another") }
            TextButton(onClick = { a.wall(WallPick(playlist = open.id)) }) { Text("▦ Its clips on the wall") }
            TextButton(onClick = { ask = Ask.Rename(open) }) { Text("✏ Rename") }
            TextButton(onClick = { ask = Ask.Delete(open) }) { Text("🗑 Delete playlist") }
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
                        items(videos, key = { it.mid }) { v -> VideoCard(a, v, picks, { a.play(v, shown) }, { ask = it }) }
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
private fun PickBar(a: Area, picks: Picks, open: DeskPlaylist?, ask: (Ask) -> Unit) {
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
        if (open != null) TextButton(onClick = { if (a.editor.takeOut(open, picks.ids.toList())) picks.clear() }) { Text("Take out of ${open.name}") }
        TextButton(onClick = { picks.clear() }) { Text("✕ Done") }
    }
}

@Composable
private fun AddToList(a: Area, mids: List<String>, ask: (Ask) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { menu = true }) { Text("📃 Add to playlist ▾") }
        DropdownMenu(menu, onDismissRequest = { menu = false }) { ListItems(a, mids, { menu = false }, ask) }
    }
}

@Composable
private fun ListItems(a: Area, mids: List<String>, close: () -> Unit, ask: (Ask) -> Unit) {
    Item("＋ New playlist…", close) { ask(Ask.NewList(mids)) }
    for (pl in a.library.playlists) Item("📃 ${pl.name}", close) { a.editor.addTo(pl, mids) }
}

/** One video: a click plays it (or picks it, once something is picked). */
@Composable
private fun VideoCard(a: Area, v: DeskVideo, picks: Picks, onPlay: () -> Unit, ask: (Ask) -> Unit) {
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
