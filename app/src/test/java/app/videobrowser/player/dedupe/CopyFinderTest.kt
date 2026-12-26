package app.videobrowser.player.dedupe

import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesRig.Film
import app.videobrowser.player.dedupe.CopiesRig.app
import app.videobrowser.player.dedupe.CopiesRig.films
import app.videobrowser.player.dedupe.CopiesRig.idle
import app.videobrowser.player.dedupe.CopiesRig.video
import app.videobrowser.player.dedupe.CopyPairs.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId

/** 🛩 Which videos are compared, what is found, and where it's kept (docs/ROADMAP-5.md §7.2, §7.4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CopyFinderTest {
    private val big = video(1, "Trip.mp4", 3840, 2160)
    private val small = video(2, "Trip small.mp4", 1280, 720)
    private val real = Store.Viewer(true, false)
    private val public = Store.Viewer(false, false)

    @Before fun setUp() = CopiesRig.setUp()
    @After fun tearDown() = CopiesRig.tearDown()

    private fun show(vararg v: Pair<VideoRef, Film>) { v.forEach { (r, f) -> films[r.key] = f }; CopiesRig.library = v.map { it.first } }
    private fun run(stop: () -> Boolean = { false }) = CopiesTask.run(app, stop)
    private fun found(v: Store.Viewer = public) = CopyList.of(app, CopiesRig.library, v)
    private fun candidates(vararg v: VideoRef, recorded: (VideoRef) -> String? = { null }) = CopyFinder.candidates(v.toList(), recorded, ZoneId.of("America/New_York")).toList()

    /* ---------- which are compared ---------- */

    @Test fun djiNamesComeFirstWhateverTheirLengths() {
        val album = video(3, "dji_fly_20261220_143005_42_1765800000000_video.mp4", 1280, 720, ms = 30_000)
        val dated = video(4, "DJI_20261220143005_0042_D.MP4", 3840, 2160, ms = 90_000)
        val c = candidates(big, small, album, dated)
        assertEquals(CopyFinder.Candidate(album, dated, named = true), c.first())
        assertEquals(CopyFinder.Candidate(small, big, named = false), c.last()); assertEquals(2, c.size)
        for (not in listOf("DJI_20261220143006_0042_D.MP4", "DJI_20261220143005_0043_D.MP4")) assertTrue(candidates(album, dated.copy(name = not)).isEmpty())
        // The older names have only the number: the time comes from the file, in its own clock or in UTC.
        val plain = dated.copy(name = "DJI_0042.MP4")
        assertTrue(candidates(album, plain).isEmpty())
        for (at in listOf("20261220T143005.000Z", "20261220T193005.000Z")) assertTrue(at, candidates(album, plain) { at }.single().named)
        assertTrue(candidates(album, plain) { "20261220T143006.000Z" }.isEmpty())
        assertTrue(candidates(album, plain) { "nonsense" }.isEmpty())
    }

    @Test fun lengthShapeAndSizeDecideOtherwise() {
        fun pair(v: VideoRef, b: VideoRef = big) = candidates(b, v).size
        assertEquals(1, pair(small))
        assertEquals("1.5 s apart", 1, pair(small.copy(durationMs = 58_500))); assertEquals(0, pair(small.copy(durationMs = 58_499)))
        assertEquals("1 % of a long one", 1, pair(small.copy(durationMs = 990_000), big.copy(durationMs = 1_000_000)))
        assertEquals("another shape", 0, pair(small.copy(width = 960)))
        assertEquals("upright", 1, pair(small.copy(width = 720, height = 1280)))
        assertEquals("not clearly smaller", 0, pair(small.copy(width = 3000, height = 1688)))
        assertEquals("unless DJI's app saved it", 1, pair(small.copy(width = 3000, height = 1688, folder = "DJI Album")))
        assertEquals("the same file twice is for Kept twice", 0, pair(small.copy(size = big.size)))
        assertEquals("nothing known of it", 0, pair(small.copy(width = 0)))
        assertEquals("only on the PC", 0, pair(small.asStored("0123456789abcdef")))
        assertEquals("a link", 0, pair(small.copy(uri = "http://10.0.0.2/a.mp4")))
    }

    @Test fun theOriginalIsTheLargerThenTheBetterThenTheOlder() {
        assertEquals(big to small, CopyFinder.ordered(small, big))
        val better = small.copy(name = "b.mp4", size = small.size * 2)
        assertEquals(better to small, CopyFinder.ordered(small, better))
        val older = small.copy(name = "o.mp4", modified = 1)
        assertEquals(older to small, CopyFinder.ordered(small, older))
    }

    @Test fun aBigLibraryIsGoneThroughAPairAtATimeAndCanBeStopped() {
        // 8,000 clips of a minute, half 4K and half 720p: hundreds of thousands of pairs.
        val many = List(8_000) { i -> if (i % 2 == 0) video(i, "b$i.mp4", 3840, 2160, ms = 60_000L + i % 600) else video(i, "s$i.mp4", 1280, 720, ms = 60_000L + i % 600) }
        var asked = 0
        val first = CopyFinder.candidates(many, { null }) { _, _ -> asked++; true }.take(50).toList()
        assertEquals(50, first.size); assertTrue("$asked", asked <= 51)
        assertTrue("the newest video, and those nearest its length", first.all { (it.copy.modified == many.last().modified || it.original.modified == many.last().modified) })
        val apart = first.map { Math.abs(it.copy.durationMs - it.original.durationMs) }
        assertEquals(apart.sorted(), apart)
        var steps = 0
        assertEquals("stopped though nothing was found", 0, CopyFinder.candidates(many, { null }, stop = { ++steps > 1_000 }) { _, _ -> false }.count())
        assertEquals(1_001, steps)
    }

    @Test fun stoppedAndGoneOnWithEveryPairComesOnce() {
        val many = List(400) { i -> if (i % 2 == 0) video(i, "b$i.mp4", 3840, 2160, ms = 60_000L + i % 60) else video(i, "s$i.mp4", 1280, 720, ms = 60_000L + i % 60) }
        fun pairs(l: List<CopyFinder.Candidate>) = l.map { setOf(it.copy.key, it.original.key) }
        val all = pairs(CopyFinder.candidates(many, { null }).toList())
        val far = CopyPairs.Progress()
        val seen = ArrayList<Set<String>>()
        var nights = 0
        while (++nights < 1_000) {
            var left = 6_000
            // One that comes on the third night, and one that is away on the fourth.
            val here = if (nights < 3) many.drop(1) else if (nights == 4) many.dropLast(1) else many
            far.begin(here.mapTo(HashSet()) { it.key }, all = nights != 4)
            seen += pairs(CopyFinder.candidates(here, { null }, stop = { --left < 0 }, done = { it.key in far.done }, finished = { far.done[it.key] = far.night }) { a, b -> !far.met(a.key, b.key) }.toList())
            if (left >= 0 && nights > 4) break
        }
        assertTrue("$nights", nights in 10..60)
        assertEquals("none left out", all.toSet(), seen.toSet())
        assertTrue("and few asked twice: ${seen.size} of ${all.size}", seen.size < all.size * 12 / 10)
    }

    @Test fun strangersOfOneLengthAreRuledOutByKeyFramesAlone() {
        val many = List(12) { i -> video(i + 1, "v$i.mp4", if (i % 2 == 0) 3840 else 1280, if (i % 2 == 0) 2160 else 720) }
        show(*many.mapIndexed { i, v -> v to Film(100 + i) }.toTypedArray())
        assertFalse(run())
        assertTrue("36 pairs, each video read once: ${CopiesRig.opened.get()}", CopiesRig.opened.get() <= 12 + 2 * 6)
        assertTrue(CopyPairs.publicPairs(app).size <= 6)
    }

    @Test fun oneThatCantBeReadIsNotTriedForEachVideoOfItsLength() {
        val many = List(10) { i -> video(i + 10, "v$i.mp4", 3840, 2160) }
        show(small to Film(3, broken = true), *many.mapIndexed { i, v -> v to Film(100 + i) }.toTypedArray())
        run()
        assertEquals(1, CopyPairs.publicPairs(app).size)
    }

    @Test fun onTheBatteryAVideoJustHiddenIsLookedAtBrieflyOrNotAtAll() {
        PrivacyShift.start(app); CopiesStep.start(app)
        show(big to Film(3), small to Film(3))
        CopiesTask.nowMs = { 0 }
        Store.setPrivate(listOf(big), true); idle()
        assertEquals(0, CopiesRig.opened.get()); assertTrue(found(real).isEmpty())
        run()
        assertEquals("the night finds it", 1, found(real).size)
    }

    /* ---------- what is found ---------- */

    @Test fun findsACopyAndHowMuchLaterItStarts() {
        show(big to Film(3), small to Film(3, late = 750), video(5, "Other.mp4", 1280, 720) to Film(8))
        assertFalse(run())
        val c = found().single()
        assertEquals(small.key, c.copy.key); assertEquals(big.key, c.original.key); assertEquals(750L, c.offsetMs); assertEquals(CopyList.Kind.PUBLIC, c.kind)
        assertTrue("the other film isn't one, and isn't said to be", CopyPairs.publicPairs(app).none { it.state == State.SAME && it.has(setOf(video(5, "Other.mp4", 1280, 720).key)) })
        assertTrue("only found, nothing touched", Store.all().isEmpty())
        // All of it known: no file is opened again.
        val n = CopiesRig.opened.get()
        assertFalse(run()); assertEquals(n, CopiesRig.opened.get())
    }

    @Test fun deletingIsOfferedOnlyWhenTheOriginalWasReadAllThrough() {
        show(big to Film(3), small to Film(3)); run()
        assertTrue(found().single().canDelete)
        for ((why, o, tail) in listOf(
            Triple("can't be read from 83 % on", Film(3, readTo = 50_000), true), Triple("only its very end can't", Film(3, readTo = 59_000), true),
            Triple("the same picture from 83 % on", Film(3, frozenAt = 50_000), true), Triple("cut short", Film(3), false),
        )) {
            CopyPairs.resetForTest(app); KeepCheck.tail = { _, _ -> tail }
            show(big to o, small to Film(3)); run()
            assertFalse(why, found().any { it.canDelete })
        }
    }

    @Test fun aCopyWithASoundOfItsOwnIsOnlyMovedFrom() {
        val wind = SoundMatchTest.Sound(1) to 2; val music = SoundMatchTest.Sound(2) to 2
        for ((why, o, c, ok) in listOf(
            listOf("both silent", null, null, true), listOf("a silent copy", wind, null, true), listOf("the same", wind, wind, true),
            listOf("music on a silent flight", null, music, false), listOf("another sound", wind, music, false),
        )) {
            CopyPairs.resetForTest(app); CopiesRig.contents.clear()
            @Suppress("UNCHECKED_CAST") for ((v, s) in listOf(big to o, small to c)) if (s != null) CopiesRig.contents[v.key] = SoundMatchTest.Made(listOf(s as Pair<SoundMatchTest.Sound, Int>))
            show(big to Film(3), small to Film(3)); run()
            found().single().let { assertEquals("$why: ${it.why}", ok, it.canDelete); assertEquals(why as String, ok, "sound" !in it.why) }
        }
        CopyPairs.resetForTest(app); CopyContents.open = { _, _ -> error("an odd file") }
        run(); assertFalse("can't be told", found().single().canDelete)
    }

    /* ---------- a big library, night after night ---------- */

    @Test fun eachNightGoesOnFromWhereTheLastOneStoppedAndItEnds() {
        // Of one length: 100 pairs, 20 videos. A night is stopped after a few pictures.
        val many = List(20) { i -> video(i + 1, "v$i.mp4", if (i % 2 == 0) 3840 else 1280, if (i % 2 == 0) 2160 else 720) }
        show(*many.mapIndexed { i, v -> v to Film(100 + i) }.toTypedArray())
        val asked = ArrayList<Int>()
        var nights = 0
        while (nights < 200) {
            var reads = 0
            CopiesRig.onRead = { reads++ }
            nights++
            val done = CopyPairs.progress(app)!!.done.size
            val more = run { reads >= 140 }
            assertTrue("never back", CopyPairs.progress(app)!!.done.size >= done)
            asked += reads
            if (!more) break
        }
        assertTrue("$nights nights: $asked", nights in 3..20)
        assertEquals(20, CopyPairs.progress(app)!!.done.size)
        // Then nothing is looked at again, until there is something new: held against all of them, once.
        var steps = 0
        CopiesRig.opened.set(0); assertFalse(run { steps++; false }); assertEquals(0, CopiesRig.opened.get())
        assertTrue("not even the pairs gone through again: $steps", steps < 40)
        val copy = video(50, "copy.mp4", 1280, 720)
        CopiesRig.library += copy; films[copy.key] = Film(100)
        assertFalse(run())
        assertEquals(many[0].key, found().single().original.key)
        // An older video that comes later isn't missed either.
        val old = video(51, "old.mp4", 640, 360).copy(modified = 1)
        CopiesRig.library += old; films[old.key] = Film(102)
        assertFalse(run()); assertTrue(found().any { it.copy.key == old.key })
        assertFalse("and none of them named", CopiesRig.publicText().let { "v3.mp4" in it.substringAfter("copies_search", "") })
    }

    @Test fun oneThatCantBeReadHoldsUpNothing() {
        val many = List(6) { i -> video(i + 10, "v$i.mp4", 3840, 2160) }
        show(small to Film(3, broken = true), *many.mapIndexed { i, v -> v to Film(100 + i) }.toTypedArray())
        repeat(CopiesTask.MAX_TRIES + 1) { run() }
        CopiesRig.opened.set(0); run()
        assertEquals("given up on after a few nights, not after a few for each other video", 0, CopiesRig.opened.get())
        assertTrue(many.all { CopyPairs.nameOf(app, it.key)!! in CopyPairs.progress(app)!!.done })
    }

    @Test fun aSavedListIsReadOnceNotForEachPair() {
        // As full as it gets, and asked about as often as 4,000 videos need: read each time, this takes hours.
        val l = List(3_000) { i -> CopyPairs.Entry("a$i|1", "b$i|1", State.DIFFERENT) }
        CopyPairs.put(app, l[0])
        val p = app.getSharedPreferences("copies", 0)
        val one = org.json.JSONArray(p.getString("pairs", "")).getJSONObject(0)
        p.edit().putString("pairs", org.json.JSONArray(l.map { e -> org.json.JSONObject(one.toString()).put("c", e.copy).put("o", e.original) }).toString()).commit()
        val t = System.nanoTime()
        for (i in 0 until 214_752) {
            CopyPairs.find(app, "a${i % 3_000}|1", "b${(i * 7) % 3_000}|1")
            if (i % 500 == 0) assertTrue("too slow: $i in ${(System.nanoTime() - t) / 1_000_000} ms", System.nanoTime() - t < 20_000_000_000)
        }
        assertEquals(State.DIFFERENT, CopyPairs.find(app, "b7|1", "a7|1")!!.state)
        CopyPairs.put(app, l[7].copy(state = State.APART)); assertEquals(State.APART, CopyPairs.find(app, "a7|1", "b7|1")!!.state)
    }

    @Test fun aDarkVideoIsUnsureAndNeverOffered() {
        show(big to Film(3, dark = true), small to Film(3, dark = true))
        run()
        assertEquals(State.UNSURE, CopyPairs.find(app, small.key, big.key)!!.state)
        assertTrue(found().isEmpty())
    }

    @Test fun ofThreeSizesEachCopyIsOfferedWithTheBiggest() {
        val mid = video(6, "Mid.mp4", 1920, 1080)
        show(big to Film(3), mid to Film(3), small to Film(3))
        run()
        assertEquals(setOf(mid.key to big.key, small.key to big.key), found().map { it.copy.key to it.original.key }.toSet())
        assertEquals(2, found().size)
    }

    @Test fun oneThatCantBeReadIsTriedAFewNightsOnly() {
        show(big to Film(3), small to Film(3, broken = true))
        repeat(CopiesTask.MAX_TRIES) { assertFalse(run()) }
        val n = CopiesRig.opened.get()
        run()
        assertEquals(n, CopiesRig.opened.get()); assertTrue(found().isEmpty())
    }

    @Test fun stoppedAnywhereItGoesOnLater() {
        show(big to Film(3), small to Film(3, late = 500))
        var reads = 0
        CopiesRig.onRead = { reads++ }
        for (at in listOf(0, 5, 25, 60)) { reads = 0; assertTrue("$at", run { reads >= at }) }
        assertTrue("being stopped isn't failing", CopyPairs.find(app, small.key, big.key)?.tries ?: 0 == 0)
        assertFalse(run())
        assertEquals(500L, found().single().offsetMs)
    }

    @Test fun notTheSameIsForGood() {
        show(big to Film(3), small to Film(3))
        run()
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.APART))
        run()
        assertTrue(found().isEmpty())
        // A name changed since: still.
        CopiesStep.start(app)
        val b = big.copy(name = "Renamed.mp4")
        Store.touch(big); Store.relocate(big, b, false); idle()
        show(b to Film(3), small to Film(3))
        run()
        assertTrue(found().isEmpty())
        // Said while it was being compared.
        CopyPairs.resetForTest(app)
        CopiesRig.onRead = { CopyPairs.put(app, CopyPairs.Entry(small.key, b.key, State.APART)) }
        run()
        assertEquals(State.APART, CopyPairs.find(app, small.key, b.key)!!.state)
    }

    @Test fun whatIsKeptOfVideosGoneGoes() {
        show(big to Film(3), small.copy(durationMs = 59_000) to Film(3))
        run()
        assertEquals(1, CopyPairs.publicPairs(app).size); assertEquals(2, File(app.filesDir, "phash").listFiles()!!.count { it.isFile })
        CopiesRig.library = emptyList(); run()
        assertEquals("Android not ready isn't an empty phone", 1, CopyPairs.publicPairs(app).size)
        CopiesRig.library = listOf(big); run()
        assertTrue(CopyPairs.publicPairs(app).isEmpty()); assertEquals(1, File(app.filesDir, "phash").listFiles()!!.count { it.isFile })
    }

    /* ---------- private videos ---------- */

    @Test fun neverAcrossPublicAndPrivateInPublic() {
        Store.setPrivate(listOf(big), true)
        show(big to Film(3), small to Film(3, late = 250))
        run()
        assertTrue(found().isEmpty())
        assertTrue(CopyPairs.publicPairs(app).isEmpty())
        assertFalse(CopiesRig.publicText().contains("trip", ignoreCase = true))
        val c = found(real).single()
        assertEquals(CopyList.Kind.LEAK, c.kind); assertEquals(small.key, c.copy.key); assertEquals(big.key, c.original.key); assertTrue(c.canDelete); assertEquals(250L, c.offsetMs)
        assertTrue("nothing under the decoy PIN", found(Store.Viewer(true, true)).isEmpty())
        // The public one the larger: it's still the public one that is shown to everybody.
        Store.setPrivate(listOf(big), false); Store.setPrivate(listOf(small), true)
        found(real).single().let { assertEquals(big.key, it.copy.key); assertFalse("never the better file", it.canDelete) }
        // Both private: an ordinary pair, in there.
        Store.setPrivate(listOf(big), true)
        found(real).single().let { assertEquals(CopyList.Kind.PRIVATE, it.kind); assertEquals(small.key, it.copy.key); assertEquals(250L, it.offsetMs) }
        assertTrue(found().isEmpty())
    }

    @Test fun whatWasFoundFollowsAVideoIntoThePrivateAreaAndOut() {
        PrivacyShift.start(app); CopiesStep.start(app)
        val other = video(7, "Fair.mp4", 3840, 2160, ms = 200_000)
        val otherSmall = video(8, "Fair small.mp4", 1280, 720, ms = 200_000)
        // Lengths a little apart, so that prints are kept too.
        show(big to Film(3), small.copy(durationMs = 59_500) to Film(3), other to Film(5), otherSmall to Film(5))
        run()
        CopyPairs.put(app, CopyPairs.Entry(otherSmall.key, other.key, State.APART))
        assertEquals(2, CopyPairs.publicPairs(app).size)
        Store.setPrivate(listOf(big, other), true); idle()
        assertTrue(CopyPairs.publicPairs(app).isEmpty())
        assertFalse(CopiesRig.publicText().contains("trip", ignoreCase = true)); assertFalse(CopiesRig.publicText().contains("fair", ignoreCase = true))
        assertFalse("nor its print, by a name anyone can work out", PrintFiles.publicFile(app, big.key).exists())
        assertTrue(PrintFiles.privateFile(app, big.key)!!.exists())
        assertEquals("what the owner said holds there too", listOf(small.key), found(real).map { it.copy.key })
        Store.setPrivate(listOf(big, other), false); idle()
        run()
        assertEquals(setOf(State.SAME, State.APART), CopyPairs.publicPairs(app).map { it.state }.toSet())
        assertTrue(CopyPairs.privatePairs(app).isEmpty())
        assertTrue(PrintFiles.publicFile(app, big.key).exists())
    }

    @Test fun aVideoJustHiddenIsLookedUpAtOnceButNotEveryStart() {
        PrivacyShift.start(app); CopiesStep.start(app)
        show(big to Film(3), small to Film(3), video(5, "Other.mp4", 1280, 720) to Film(8))
        Store.setPrivate(listOf(big), true); idle()
        assertEquals("found without waiting for the night", small.key, found(real).single().copy.key)
        assertTrue(CopiesRig.publicText().let { !it.contains("trip", ignoreCase = true) })
        // The app starts again: private already, so nothing is read.
        CopyPairs.resetForTest(app)
        val n = CopiesRig.opened.get()
        CopiesStep.resetForTest(); PrivacyShift.resetForTest()
        PrivacyShift.start(app); CopiesStep.start(app); idle()
        assertEquals(n, CopiesRig.opened.get())
    }

    @Test fun hiddenWhileItIsBeingLookedAtItLeavesNothingPublic() {
        PrivacyShift.start(app); CopiesStep.start(app)
        show(big to Film(3), small.copy(durationMs = 59_500) to Film(3))
        var n = 0
        CopiesRig.onRead = { if (++n == 45) Store.setPrivate(listOf(big), true) }
        run(); idle()
        assertTrue(n > 45)
        assertFalse(CopiesRig.publicText(), CopiesRig.publicText().contains("trip", ignoreCase = true))
        assertFalse(PrintFiles.publicFile(app, big.key).exists())
        assertEquals(1, found(real).size)
    }

    @Test fun movedIntoTheVaultUnderAnotherNameKeepsWhatWasSaid() {
        PrivacyShift.start(app); CopiesStep.start(app)
        show(big to Film(3), small to Film(3))
        run()
        CopyPairs.put(app, CopyPairs.Entry(small.key, big.key, State.APART))
        val f = File(app.filesDir, "Trip (1).mp4").apply { writeText("x") }
        val inside = big.copy(uri = "file://" + f.path, name = f.name, mediaId = -1)
        Store.touch(big); Store.setPrivate(listOf(big), true); idle()
        Store.relocate(big, inside, true); idle()
        assertEquals(State.APART, CopyPairs.find(app, small.key, inside.key)!!.state)
        assertNull(CopyPairs.find(app, small.key, big.key))
        // Deleted: nothing of it is left.
        Store.forget(listOf(inside)); idle()
        assertTrue(CopyPairs.privatePairs(app).isEmpty())
        f.delete()
    }

    @Test fun aPrivateFileThatSaysNothingOfItselfIsMeasuredOnce() {
        val f = File(app.filesDir, "Hidden.mp4").apply { writeText("x") }
        val hidden = VideoRef("file://" + f.path, f.name, big.size)
        Store.setPrivate(listOf(hidden), true)
        show(small to Film(3)); films[hidden.key] = Film(3)
        var asked = 0
        CopiesTask.facts = { _, _ -> asked++; CopiesTask.Facts(60_000, 3840, 2160) }
        run(); run()
        assertEquals(1, asked)
        assertEquals(CopyList.Kind.LEAK, found(real).single().kind)
        f.delete()
        assertTrue("its file gone", found(real).isEmpty())
        assertNotNull(Store.get(hidden.key))
    }
}
