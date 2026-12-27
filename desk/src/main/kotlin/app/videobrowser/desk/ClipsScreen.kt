package app.videobrowser.desk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.videobrowser.desk.screens.Save
import app.videobrowser.desk.screens.SaveVideoDialog
import app.videobrowser.player.util.Format

/** What the clip list asks in a dialog. */
private sealed class AskClip {
    class Tags(val rows: List<ClipRow>) : AskClip()
    class Rename(val row: ClipRow) : AskClip()
    class Delete(val rows: List<ClipRow>) : AskClip()
    class SaveIt(val row: ClipRow) : AskClip()
}

/** ✂ Every clip of an area, as on the phone's Clips tab: find, sort, stars, tags, names, on or off, delete, play, save as a video. */
@Composable
internal fun ClipsScreen(a: Area) {
    val lib = a.library
    val p = a.prefs.values
    val at = a.stage.clips
    val stars = at.stars
    val tag = at.tag
    val picks = at.picks
    var ask by remember { mutableStateOf<AskClip?>(null) }
    val all = remember(lib) { lib.videos.flatMap { v -> v.clips.map { ClipRow(v, it) } }.associateBy { it.id } }
    LaunchedEffect(all) { picks.keep { it in all } }
    Column(Modifier.fillMaxSize()) {
        var find = ""
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            find = findBox(a.secret, at)
            PickMenu("⇅ ${p.clipSort.label}", ClipSort.entries, p.clipSort, { it.label }) { s -> a.prefs.update { it.copy(clipSort = s) } }
            StarsMenu(stars) { at.stars = it }
            val tags = remember(lib) { LibraryView.clipTags(lib) }
            if (tags.isNotEmpty() || tag.isNotEmpty()) PickMenu(if (tag.isEmpty()) "🏷 Any tag" else "#$tag", listOf("") + tags, tag, { if (it.isEmpty()) "Any tag" else "#$it" }) { at.tag = it }
            CardSize(a.prefs)
        }
        val shown = remember(lib, find, stars, tag, p.clipSort) { LibraryView.clips(lib, find, stars, tag, p.clipSort) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${shown.size} clips", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { a.wall(WallPick(clips = shown.filter { it.clip.on }.map { it.id }.toSet())) }, enabled = shown.any { it.clip.on }) { Text("▦ Play these on the wall") }
            TextButton(onClick = { if (shown.all { it.id in picks }) picks.clear() else picks.all(shown.map { it.id }) }, enabled = shown.isNotEmpty()) { Text("☑ All") }
        }
        if (picks.any) {
            val rows = picks.ids.mapNotNull { all[it] }
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${rows.size} picked", color = MaterialTheme.colorScheme.onPrimaryContainer)
                TextButton(onClick = { a.wall(WallPick(clips = picks.ids.toSet())) }) { Text("▦ On the wall") }
                PickMenu("★ Stars", (0..5).toList(), null, ::starsText) { n -> a.editor.changeClips(rows) { it.copy(rating = n) } }
                TextButton(onClick = { ask = AskClip.Tags(rows) }) { Text("🏷 Tags") }
                val off = rows.none { it.clip.on }
                TextButton(onClick = { a.editor.changeClips(rows) { it.copy(on = off) } }) { Text(if (off) "Turn on" else "Turn off") }
                val away = rows.isNotEmpty() && rows.all { it.clip.offWall }
                TextButton(onClick = { offWall(a, rows, !away) }) { Text(if (away) "▦ Back on the wall" else "✕ Off the wall") }
                TextButton(onClick = { ask = AskClip.Delete(rows) }) { Text("🗑 Delete") }
                TextButton(onClick = { picks.clear() }) { Text("✕ Done") }
            }
        }
        when {
            all.isEmpty() -> Message("No clips yet. Open a video and press I where a clip starts, O where it ends, and S to save it.")
            shown.isEmpty() -> Message("Nothing here matches.")
            else -> LazyVerticalGrid(GridCells.Adaptive(p.card.dp), Modifier.fillMaxSize().padding(8.dp), state = at.grid) {
                items(shown, key = { it.id }) { r -> ClipCard(a, r, picks) { ask = it } }
            }
        }
    }
    when (val q = ask) {
        null -> {}
        is AskClip.Tags -> {
            val had = remember(q) { q.rows.map { it.clip.tags.toSet() }.reduceOrNull { x, y -> x intersect y }.orEmpty() }
            TagsDialog(if (q.rows.size == 1) "🏷 Tags" else "🏷 Tags for ${q.rows.size} clips", a.secret, LibraryView.clipTags(lib), had, { ask = null }) { a.editor.tagClips(q.rows, had, it) }
        }
        is AskClip.Rename -> AskText("✏ Name this clip (empty: its times)", a.secret, q.row.clip.name, blankToo = true, close = { ask = null }) { n -> a.editor.changeClips(listOf(q.row)) { it.copy(name = n) } }
        is AskClip.Delete -> Sure(
            if (q.rows.size == 1) "🗑 Delete this clip?" else "🗑 Delete ${q.rows.size} clips?", "The clips go from your phone too. The videos stay.", "Delete", { ask = null },
        ) { a.editor.deleteClips(q.rows) }
        is AskClip.SaveIt -> a.jobs?.let { SaveVideoDialog(it, Save.OfClip(q.row.video, q.row.clip), a.pc()) { ask = null } }
    }
}

/** ✕ Takes clips off the wall for good, on the phone too ([off]), or puts them back. They stay in their videos. */
internal fun offWall(a: Area, rows: List<ClipRow>, off: Boolean): Boolean =
    a.can(Ops.OPS2, "take clips off the wall for good") && a.editor.changeClips(rows) { it.copy(offWall = off) }

internal fun starsText(n: Int) = if (n == 0) "No stars" else "★".repeat(n)

@Composable
internal fun StarsMenu(stars: Int, onPick: (Int) -> Unit) =
    PickMenu(if (stars == 0) "★ Any stars" else "★".repeat(stars) + if (stars < 5) " and up" else "", (0..5).toList(), stars, { if (it == 0) "Any stars" else "★".repeat(it) + if (it < 5) " and up" else "" }, onPick)

/** One clip, with its first picture. A click opens its video there, looping the clip. */
@Composable
private fun ClipCard(a: Area, r: ClipRow, picks: Picks, ask: (AskClip) -> Unit) {
    val c = r.clip
    val picked = r.id in picks
    Column(
        Modifier.padding(6.dp).alpha(if (c.on) 1f else 0.5f).then(if (picked) Modifier.border(3.dp, MaterialTheme.colorScheme.primary) else Modifier)
            .clickable { if (picks.any) picks.flip(r.id) else a.play(r.video, clip = c.id) },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), Alignment.Center) {
            Shot(a, r.video, c.start)
            Badge(Format.precise(c.length), Modifier.align(Alignment.BottomEnd))
            Badge((if (c.on) "" else "Off ") + (if (c.offWall) "Off the wall " else "") + "★".repeat(c.rating), Modifier.align(Alignment.TopStart))
            Box(Modifier.align(Alignment.TopEnd)) { Small(if (picked) "☑" else "☐", on = picked) { picks.flip(r.id) } }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("✂ " + Format.clipTitle(c), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            var menu by remember { mutableStateOf(false) }
            Box {
                Text("⋯", Modifier.clickable { menu = true }.padding(8.dp, 2.dp))
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    val close = { menu = false }
                    Item("✏ Name…", close) { ask(AskClip.Rename(r)) }
                    Item("🏷 Tags…", close) { ask(AskClip.Tags(listOf(r))) }
                    Row(Modifier.padding(horizontal = 12.dp)) {
                        for (n in 0..5) Text(if (n == 0) "☆" else "$n★", Modifier.clickable { menu = false; a.editor.changeClips(listOf(r)) { it.copy(rating = n) } }.padding(5.dp))
                    }
                    Item(if (c.on) "Turn off (it isn't played)" else "Turn on", close) { a.editor.changeClips(listOf(r)) { it.copy(on = !it.on) } }
                    Item(if (c.offWall) "▦ Back on the wall" else "✕ Off the wall for good", close) { offWall(a, listOf(r), !c.offWall) }
                    if (a.jobs != null) Item("🎬 Save as a video…", close) { ask(AskClip.SaveIt(r)) }
                    Item("🗑 Delete…", close) { ask(AskClip.Delete(listOf(r))) }
                }
            }
        }
        Text(r.video.ref.name + c.tags.joinToString("") { "  #$it" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}
