#!/usr/bin/env python3
"""Lane 3A's lines for Z3 (item 11, the phone's half). Run from a repo root, LAST: after 3c, 3e, 3h, 3d, 3g, z3-desk.patch
and 3b-z3.py. `--check` only looks whether every anchor is there. Nothing is written unless all of them are.

OffloadHub.start must be in whenever anything else here is: without it a stored video has no index, so the library
would let go of it, and no screen would be known to be open when a file is to be deleted."""
import re, sys
B = 'app/src/main/java/app/videobrowser/player/'
T = 'app/src/test/java/app/videobrowser/player/'
out, problems = {}, []
def text(f):
    if f not in out: out[f] = open(f, encoding='utf-8').read()
    return out[f]
def sub(f, a, b):
    s = text(f)
    if s.count(a) != 1: problems.append('%s: %d times: %s' % (f, s.count(a), a.strip()[:110])); return
    out[f] = s.replace(a, b)
def after(f, a, new): sub(f, a, a + new)
def before(f, a, new): sub(f, a, new + a)

if 'OffloadHub' in text(B + 'VBApp.kt'): print('Already applied.'); sys.exit(1)

# The start: after StoredRepo.start, before anything can start a server or a job.
before(B + 'VBApp.kt', "        // ✨ Suggestions and scene cuts of a hidden video go; a renamed one's follow it.\n",
"""        // 📦 The videos kept only on the PC: where they are, how they are read, and what of them a hidden video leaves (ROADMAP-5 §13).
        runCatching { app.videobrowser.player.offload.OffloadHub.start(this) }
""")
after(B + 'jobs/NightTasks.kt', "        app.videobrowser.player.backup.BackupNow,\n",
"""        app.videobrowser.player.offload.OffloadTask,
        // Never due by itself either: what the owner taps on 📦 Free up space.
        app.videobrowser.player.offload.OffloadNow,
""")
after(B + 'desk/DeskRoutes.kt', "            *app.videobrowser.player.backup.BackupRoutes(app.videobrowser.player.backup.BackupHub.get(appContext)).all.toTypedArray(),\n",
"            *app.videobrowser.player.offload.OffloadRoutes { app.videobrowser.player.offload.OffloadHub.get(appContext) }.all.toTypedArray(),\n")
a = '        <activity\n            android:name=".ui.BackupActivity"\n            android:exported="false" />\n'
after('app/src/main/AndroidManifest.xml', a, '        <activity\n            android:name=".ui.FreeUpActivity"\n            android:exported="false" />\n')

# Ways in: Settings, 🧽 Free up space, the library's menu for a video that is only on the PC, and the private menu.
after(B + 'ui/SettingsActivity.kt', '            "backups to your pc vb desk restore keep nightly", lp(WRAP, WRAP).apply { topMargin = dp(8) })\n',
"""        add(pill(FreeUpActivity.TITLE) { startActivity(FreeUpActivity.intent(this)) }.named("settings:freeUp"),
            "free up space keep only on my pc move videos bring back storage", lp(WRAP, WRAP).apply { topMargin = dp(8) })
""")
after(B + 'ui/CleanupActivity.kt', '.named("cleanup:shrink"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })\n',
'            addView(pill("📦 Keep on my PC") { startActivity(FreeUpActivity.intent(this@CleanupActivity)) }.named("cleanup:pc"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })\n')
L = B + 'ui/LibraryPanel.kt'
before(L, "            // 🖥 Only on the PC: there's no file on the phone to delete.\n",
'            if (!pickMode && refs.isNotEmpty() && refs.all { it.isStored }) menu.add(0, MENU_BRING_BACK, 3, "📲 Bring back to the phone")\n')
before(L, "            MENU_DELETE -> refs.filterNot { it.isStored }",
"""            MENU_BRING_BACK -> {
                refs.mapNotNull { it.storedId }.forEach { app.videobrowser.player.offload.OffloadNow.ask(context, app.videobrowser.player.offload.OffloadNow.Ask.Back(it, privateMode)) }
                selected.clear(); selectedRefs.clear(); paintSelection()
                context.startActivity(FreeUpActivity.intent(context, privateMode))
            }
""")
used = {int(x) for x in re.findall(r'const val MENU_[A-Z_]+ = (\d+)', text(L))}
after(L, "        const val MENU_SEND_PC = 32\n", "        const val MENU_BRING_BACK = %d\n" % next(i for i in range(36, 100) if i not in used))
# The same entry under REAL and DECOY, with the next free id.
P = B + 'ui/PrivateActivity.kt'
used = {int(x) for x in re.findall(r'menu\.add\(0, (\d+),', text(P))}
n = next(i for i in range(15, 100) if i not in used)
before(P, '            menu.add(0, 5, 5, "Change the PIN")\n', '            menu.add(0, %d, 4, FreeUpActivity.TITLE)\n' % n)
after(P, "                    13 -> PrivateBackupDialog.open(this@PrivateActivity)\n",
      "                    %d -> startActivity(FreeUpActivity.intent(this@PrivateActivity, private = true))\n" % n)

# 🛡 No way to delete a video's file while the PC may be deleting its copy because of it (offload-rules S13).
G = 'OffloadGuard'
def imports(f):
    i = text(f).index('import app.videobrowser.player.')
    out[f] = out[f][:i] + 'import app.videobrowser.player.offload.OffloadGuard\n' + out[f][i:]
for f in ('ui/VideoActions.kt', 'data/Vault.kt', 'ui/TrashActivity.kt', 'ui/CacheCopiesActivity.kt'): imports(B + f)
V = B + 'ui/VideoActions.kt'
# Deleting in the library, the player, Cleanup, Duplicates, Shrink, the vault's storage, and what an export replaces.
sub(V, """        io.execute {
            val done = ArrayList<VideoRef>()
            val failed = ArrayList<VideoRef>()
""", """        io.execute {
            val done = ArrayList<VideoRef>()
            val failed = ArrayList<VideoRef>()
            // 🛡 The PC may be deleting its copy of these right now.
            val stay = %s.take(activity.applicationContext, refs)
            failed += stay
""" % G)
sub(V, "                if (toTrash.isNotEmpty()) trashFiles(toTrash, trashed, failed, needTrash)\n                deleteFiles(others, media, done, failed, needAsk)\n",
"                if ((toTrash - stay).isNotEmpty()) trashFiles(toTrash - stay, trashed, failed, needTrash)\n                deleteFiles(others - stay, media - stay, done, failed, needAsk)\n")
sub(V, "                    if (done.isNotEmpty() || failed.isNotEmpty() || trashed.isNotEmpty()) finished(done, failed, copiesOf, trashed)\n",
"                    if (done.isNotEmpty() || failed.isNotEmpty() || trashed.isNotEmpty()) finished(done, failed, copiesOf, trashed)\n                    if (stay.isNotEmpty()) Toast.makeText(activity, %s.SAID, Toast.LENGTH_LONG).show()\n" % G)
# The gallery's original of a video now in the vault.
sub(V, "            val ask = ArrayList<VideoRef>()\n            for (r in list) {\n                val uri = Uri.parse(r.uri)\n                try {\n                    if (app.contentResolver.delete(uri, null, null) > 0 || !exists(uri))",
"            val ask = ArrayList<VideoRef>()\n            val stay = %s.take(app, list)\n            for (r in list - stay) {\n                val uri = Uri.parse(r.uri)\n                try {\n                    if (app.contentResolver.delete(uri, null, null) > 0 || !exists(uri))" % G)
sub(V, "                when {\n                    ask.isEmpty() -> movedMessage(list.size)\n",
"                if (stay.isNotEmpty()) Toast.makeText(activity, %s.SAID, Toast.LENGTH_LONG).show()\n                when {\n                    stay.isNotEmpty() -> stillInGallery(ask + stay)\n                    ask.isEmpty() -> movedMessage(list.size)\n" % G)
# Into the vault and back out: refused before anything is copied.
U = B + 'data/Vault.kt'
after(U, '        require(canMoveIn(ref)) { "not a video in the phone\'s library" }\n', "        if (%s.take(context, listOf(ref)).isNotEmpty()) throw IOException(%s.WORDS)\n" % (G, G))
after(U, '        require(VideoFiles.isPrivateFile(context, ref.uri)) { "not one of VB Player\'s private videos" }\n', "        if (%s.take(context, listOf(ref)).isNotEmpty()) throw IOException(%s.WORDS)\n" % (G, G))
# Deleted for good out of Recently deleted.
sub(B + 'ui/TrashActivity.kt', "            launch(false, refs) {", """            if (%s.take(this, refs).isNotEmpty()) { Toast.makeText(this, %s.SAID, Toast.LENGTH_LONG).show(); return }
            launch(false, refs) {""" % (G, G))
# The copies of videos.
sub(B + 'ui/CacheCopiesActivity.kt', '                !nothingNew() -> "something was saved for it just now"\n',
'                !nothingNew() -> "something was saved for it just now"\n                %s.take(app, listOf(c.copy)).isNotEmpty() -> %s.WORDS\n' % (G, G))
out[T + 'offload/OffloadGuardSitesTest.kt'] = '''package app.videobrowser.player.offload

import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.MainActivity
import app.videobrowser.player.ui.VideoActions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

/** 🛡 Every way VB Player has to delete a video's file asks [OffloadGuard] first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OffloadGuardSitesTest {
    private val c: android.content.Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var v: VideoRef
    @Before fun setUp() { OffloadRig.fresh(c); v = GalleryFake.add(1, "Lake.mp4", OffloadRig.bytes(300_000, 1)); Store.touch(v) }
    @After fun tearDown() { OffloadGuard.resetForTest(c); app.videobrowser.player.backup.BackupRig.clean(c) }

    /** A file that deletes videos and isn't known here fails this: it needs [OffloadGuard.take], then a line. */
    @Test fun everyFileThatDeletesVideosAsks() {
        val src = File("src/main/java/app/videobrowser/player")
        val goes = Regex("""contentResolver\\.delete\\(|\\bcr\\.delete\\(|resolver\\.delete\\(|deleteDocument\\(|Trash\\.(setDirect\\([^\\n]*true\\)|request\\([^\\n]*true\\)|deleteRequest\\()|createDeleteRequest\\(|Vault\\.delete\\(""")
        val asks = setOf("ui/VideoActions.kt", "ui/CacheCopiesActivity.kt", "ui/TrashActivity.kt", "data/Vault.kt", "offload/OffloadDelete.kt")
        // What VB Player was just writing itself, pictures, notes and other documents: no video the PC could have.
        val not = setOf("edits/VideoFiles.kt", "player/Frames.kt", "offload/BringBack.kt", "drone/DroneSiblings.kt", "pcvault/PcVaultExport.kt", "ui/SettingsActivity.kt", "data/Trash.kt")
        val found = src.walk().filter { it.extension == "kt" && goes.containsMatchIn(it.readText()) }.map { it.relativeTo(src).path }.toSet()
        assertEquals(emptySet<String>(), found - asks - not)
        for (f in asks) assertTrue(f, "OffloadGuard.take(" in File(src, f).readText())
    }

    @Test fun aHeldVideoIsNotDeletedFromTheLibraryAndTheOwnerIsToldWhy() {
        assertTrue(OffloadGuard.hold(c, v.uri))
        val a = Robolectric.buildActivity(MainActivity::class.java).create().get()
        val f = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }.get(a)
        val actions = ((f as? Lazy<*>)?.value ?: f) as VideoActions
        actions.deleteNow(listOf(v))
        val end = System.nanoTime() + 5_000_000_000
        while (ShadowToast.getTextOfLatestToast() != OffloadGuard.SAID && System.nanoTime() < end) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }
        assertEquals(OffloadGuard.SAID, ShadowToast.getTextOfLatestToast()); assertTrue(GalleryFake.there(v)); assertNotNull(Store.get(v.key))
    }

    @Test fun aHeldVideoIsNotMovedIntoTheVaultNorOutOfIt() {
        val kept = Vault.copyIn(c, v)
        assertTrue("on its way out: no reason for the PC to delete anything", OffloadGuard.going(c, v.uri))
        OffloadGuard.stayed(c, listOf(v)); assertTrue(OffloadGuard.hold(c, v.uri)); assertTrue(OffloadGuard.hold(c, kept.uri))
        assertEquals(OffloadGuard.WORDS, runCatching { Vault.copyIn(c, v) }.exceptionOrNull()?.message)
        assertEquals(OffloadGuard.WORDS, runCatching { Vault.putBack(c, kept) }.exceptionOrNull()?.message)
        assertTrue(File(Uri.parse(kept.uri).path!!).isFile); assertTrue(GalleryFake.there(v)); assertEquals(1, GalleryFake.items.size)
        assertFalse(OffloadGuard.going(c, v.uri))
    }
}
'''

# Tests that list what is registered.
R = T + 'jobs/NightRunnerTest.kt'
sub(R, 'listOf("backup", "backup.now", "suggest"', 'listOf("backup", "backup.now", "offload", "offload.now", "suggest"')
sub(R, 'assertEquals(listOf(NightRunner.HOME, NightRunner.HOME, NightRunner.QUIET', 'assertEquals(listOf(NightRunner.HOME, NightRunner.HOME, NightRunner.HOME, NightRunner.HOME, NightRunner.QUIET')
sub(T + 'VBAppWiringTest.kt', '"suggest.SuggestStep.start(this)",', '"suggest.SuggestStep.start(this)", "offload.OffloadHub.start(this)",')
D = T + 'DeskRoutesTest.kt'
sub(D, '        assertEquals(listOf("jobs", "filekey"), DeskRoutes.all.drop(11).map { it.feature }.distinct())\n',
'        assertEquals(listOf("offload", "offload", "offload"), DeskRoutes.all.drop(11).take(3).map { it.feature })\n        assertTrue("the store window serves them", DeskRoutes.all.drop(11).take(3).all { it.storeOnly })\n'
'        assertEquals(listOf("jobs", "filekey"), DeskRoutes.all.drop(14).map { it.feature }.distinct())\n')
for f in (D, T + 'DeskServerTest.kt'):
    a = '"remote", "backup", "jobs", "filekey"'
    if a not in text(f): problems.append(f + ': the features')
    out[f] = text(f).replace(a, '"remote", "backup", "offload", "jobs", "filekey"')

before('docs/ROADMAP-5.md', '## 14. Build order\n', '''### 13.11 As built: the phone's half (lane 3A)

`offload/` in the app: `OffloadHub` (plan, copying, what the PC says, what may be asked of it), `OffloadDelete` (the only
place where the phone's own file goes), `BringBack`, `OffloadSource` (playing), `OffloadTask` and `OffloadNow` (night and tap),
`ui/FreeUpActivity`. The protocol is `docs/DESK.md` §8.23. Where it differs from the text above:

1. **Public videos only** (Q2 of §16 is open). In the private area the screen says "Nothing to free", the same under both
   PINs. A video whose only copy is on the PC can't be hidden: bring it back first. One that became private all the
   same (a restored backup) can only be brought back, into the vault, and isn't played from the PC.
2. **Two taps, not one.** Choosing copies the videos and has them checked; the phone's files go only after a second question,
   five at a time, as that is the last moment something can be wrong. The night run never deletes from the phone.
3. **Android 11 and later: always through Recently deleted**, so the space is free after 30 days or when the owner empties it. The
   file there is read whole once more and the PC's copy must have been checked within the hour; until then the
   video shows under "Waiting for your PC to confirm". **Android 10 and earlier:** Android's leave first, then a new challenge
   and a whole read, then the delete.
4. **The PC's copy after bringing back goes only when the owner says so**, and only while the phone's file is that very video.
5. A video changed on the phone after it was copied stays, and so does the PC's older one, until the owner decides.
6. While any screen that may have a video open is open (all but a few lists), nothing is deleted: "Close it first".
7. The PC is asked to delete a copy only while its reason holds, looked at anew each time; the video's file on the phone is then
   left alone for 5 minutes by everything in VB Player (`OffloadGuard`, asked by every way to delete a video), and a file
   VB Player is deleting is never such a reason. If the file goes all the same (in another app), the PC's copy counts again.
   An id the PC was ever asked to delete is never proof for deleting the phone's file.
8. `OffloadMediaSource` isn't a class of its own: `MediaOpener` makes both kinds of source from one `StoredSource`.

''')

if problems: print('\n'.join(['Nothing changed. Not found:'] + problems)); sys.exit(1)
if '--check' in sys.argv: print('Every anchor is there.'); sys.exit(0)
for f, s in out.items(): open(f, 'w', encoding='utf-8').write(s)
print('3A: done, private menu id', n, *sorted(out), sep='\n  ')
