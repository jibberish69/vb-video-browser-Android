import json
from pathlib import Path
import random
import tempfile
import unittest
from unittest.mock import patch

from pcvault_story import Drafts, Part, Story


class StoryTests(unittest.TestCase):
    def test_move_duplicate_edit_and_delete_honor_playback_order(self):
        intro = Part(0, 700, "Intro")
        detail = Part(1500, 2100, "Detail", 2)
        end = Part(2300, 4000, "End")
        story = Story(4000, [intro, detail])
        story.add(end)
        story.move(0, 2)
        story.duplicate(0)
        story.replace(1, Part(100, 200))
        story.delete(2)
        self.assertEqual(story.parts, (detail, Part(100, 200), intro))
        self.assertEqual(story.ranges, ((1500, 2100), (1500, 2100), (100, 200), (0, 700)))
        self.assertEqual(story.total_ms, 2000)
        story.move(2, 0)
        self.assertEqual(story.parts, (intro, detail, Part(100, 200)))

    def test_split_preserves_every_repeat_in_order(self):
        story = Story(100, [Part(0, 10), Part(40, 70, "Focus", 3)])
        for bad in (40, 70, 71, 51.0):
            with self.assertRaises(ValueError):
                story.split(1, bad)
        self.assertFalse(story.can_undo)
        story.split(1, 55)
        self.assertEqual(story.parts, (Part(0, 10),) + (Part(40, 55, "Focus"), Part(55, 70, "Focus")) * 3)
        self.assertEqual(story.total_ms, 100)
        story.undo()
        self.assertEqual(story.parts[1], Part(40, 70, "Focus", 3))

    def test_invert_merges_unsorted_overlapping_adjacent_and_repeated_skips(self):
        skips = (Part(600, 800), Part(40, 400, repeat=3), Part(85, 87),
                 Part(400, 500), Part(700, 900), Part(999, 1000))
        story = Story(1000, skips)
        story.invert()
        self.assertEqual(story.ranges, ((0, 40), (500, 600), (900, 999)))
        self.assertEqual(story.total_ms, 239)
        story.undo()
        self.assertEqual(story.parts, skips)

    def test_inverted_ranges_partition_the_source(self):
        rng = random.Random(703)
        for _ in range(100):
            cuts = [Part(*sorted(rng.sample(range(101), 2))) for _ in range(rng.randrange(15))]
            story = Story(100, cuts)
            expected = [t for t in range(100) if not any(p.start <= t < p.end for p in cuts)]
            if not expected:
                with self.assertRaises(ValueError):
                    story.invert()
                self.assertEqual(story.parts, tuple(cuts))
            else:
                story.invert()
                self.assertEqual([t for a, b in story.ranges for t in range(a, b)], expected)

    def test_invert_refuses_empty_or_too_many_gaps_without_changes(self):
        story = Story(100)
        story.invert()
        self.assertEqual(story.ranges, ((0, 100),))
        with self.assertRaises(ValueError):
            story.invert()
        self.assertEqual(story.ranges, ((0, 100),))
        intervals = tuple(Part(x, x + 1) for x in range(1, 97, 2))
        story = Story(100, intervals)
        with self.assertRaises(ValueError):
            story.invert()
        self.assertEqual(story.parts, intervals)
        self.assertFalse(story.can_undo)

    def test_undo_redo_bulk_and_branching(self):
        story = Story(1000)
        self.assertFalse(story.undo())
        story.extend(Part(i, i + 1) for i in range(6))
        self.assertTrue(story.undo())
        self.assertFalse(story.parts)
        self.assertFalse(story.can_undo)
        self.assertTrue(story.can_redo)
        self.assertFalse(story.clear())
        with self.assertRaises(ValueError):
            story.extend([Part(0, 1), Part(900, 1001)])
        self.assertFalse(story.parts)
        self.assertTrue(story.redo())
        self.assertEqual(len(story.parts), 6)
        story.clear()
        story.undo()
        story.move(1, 1)
        self.assertTrue(story.can_redo)
        story.delete(2)
        self.assertFalse(story.redo())
        self.assertEqual(len(story.parts), 5)

    def test_rejects_non_integer_times_repeats_names_and_bad_indices(self):
        for bad in (False, -1, 0, 1.0, "10", None):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                Story(bad)
        for args in ((-1, 1), (0, 0), (3, 2), (False, 1), (0, True), (0.1, 1), (0, "5"),
                     (0, 10, 12), (0, 10, "x\n"), (0, 10, "x" * 241), (0, 10, "", True),
                     (0, 10, "", 0), (0, 10, "", 10), (0, 10, "", 2.0)):
            with self.subTest(args=args), self.assertRaises(ValueError):
                Part(*args)
        story = Story(10, [Part(0, 10)])
        for i in (True, 1, -1, None, 0.0):
            with self.subTest(i=i), self.assertRaises(ValueError):
                story.move(0, i)
            with self.assertRaises(ValueError):
                story.delete(i)
        for bad in (None, [None], [Part(0, 11)]):
            with self.assertRaises(ValueError):
                story.extend(bad)
        self.assertFalse(story.can_undo)

    def test_expanded_limit_and_total_duration_are_inclusive_and_atomic(self):
        story = Story(5000, [Part(0, 1000, repeat=8)] * 6)
        self.assertEqual(len(story.ranges), 48)
        for change in (lambda: story.add(Part(0, 1)), lambda: story.duplicate(0),
                       lambda: story.split(0, 30), lambda: story.replace(1, Part(4, 5, repeat=9))):
            with self.assertRaises(ValueError):
                change()
        self.assertFalse(story.can_undo)
        story = Story(50_000_000, [Part(0, 4_800_000, repeat=9)])
        self.assertEqual(story.total_ms, 43_200_000)
        with self.assertRaises(ValueError):
            story.add(Part(0, 1))
        self.assertFalse(story.can_undo)


class DraftTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = bytes(range(32))
        self.source = "a" * 32
        self.drafts = Drafts(self.root, self.key)
        self.story = Story(4000, [Part(3000, 3901, "Private clip 🎬", 2), Part(0, 100)])

    def test_restart_restores_only_latest_snapshot_and_no_plaintext(self):
        self.assertIsNone(self.drafts.load(self.source, 4000))
        self.drafts.save(self.source, self.story)
        path, = self.drafts.folder.iterdir()
        blob = path.read_bytes()
        self.assertNotIn(b"Private clip", blob)
        self.assertNotIn(b"durationMs", blob)
        self.drafts.save(self.source, self.story)
        self.assertNotEqual(blob, path.read_bytes())
        self.story.duplicate(1)
        self.drafts.save(self.source, self.story)
        fresh = Drafts(self.root, self.key)
        loaded = fresh.load(self.source, 4000)
        self.assertEqual(loaded.parts, self.story.parts)
        self.assertFalse(loaded.can_undo)
        self.assertFalse(loaded.can_redo)
        self.assertEqual(list(fresh.folder.iterdir()), [path])

    def test_empty_and_largest_valid_story_round_trip(self):
        for parts in ((), (Part(0, 1, "🎬" * 240),) * 48):
            self.drafts.save(self.source, Story(10, parts))
            self.assertEqual(self.drafts.load(self.source, 10).parts, parts)
        self.assertTrue(self.drafts.delete(self.source))
        self.assertFalse(self.drafts.delete(self.source))
        self.assertIsNone(self.drafts.load(self.source, 10))

    def test_swapping_source_files_wrong_key_and_wrong_duration_fail(self):
        other = "b" * 32
        self.drafts.save(self.source, self.story)
        original, = self.drafts.folder.iterdir()
        self.drafts.save(other, Story(4000))
        swapped, = set(self.drafts.folder.iterdir()) - {original}
        swapped.write_bytes(original.read_bytes())
        with self.assertRaises(ValueError):
            self.drafts.load(other, 4000)
        with self.assertRaises(ValueError):
            Drafts(self.root, bytes(32)).load(self.source, 4000)
        with self.assertRaises(ValueError):
            self.drafts.load(self.source, 4001)
        self.assertEqual(self.drafts.load(self.source, 4000).parts, self.story.parts)

    def test_invalid_identifiers_key_and_duration_never_create_a_draft(self):
        for bad in ("../bad", "F" * 32, "b" * 31, "x" * 32, 3, None):
            with self.assertRaises(ValueError):
                self.drafts.save(bad, self.story)
            with self.assertRaises(ValueError):
                self.drafts.load(bad, 4000)
            with self.assertRaises(ValueError):
                self.drafts.delete(bad)
        with self.assertRaises(ValueError):
            Drafts(self.root, b"bad")
        with self.assertRaises(ValueError):
            self.drafts.load(self.source, True)
        self.assertFalse(list(self.drafts.folder.iterdir()))

    def test_damaged_truncated_oversized_and_malformed_drafts_are_rejected(self):
        self.drafts.save(self.source, self.story)
        path, = self.drafts.folder.iterdir()
        blob = path.read_bytes()
        for bad in (b"", b"VBS2" + blob[4:], blob[:-1], blob[:-1] + bytes([blob[-1] ^ 1]),
                    blob + bytes(65536)):
            path.write_bytes(bad)
            with self.assertRaises(ValueError):
                self.drafts.load(self.source, 4000)
            self.assertEqual(path.read_bytes(), bad)
        # Authenticated but invalid data must still pass through model validation.
        invalid = (False, [{}], ["bad"], [{"start": 1, "end": 4001, "name": "x", "repeat": 1}])
        for index, parts in enumerate(invalid):
            nonce = index.to_bytes(12, "big")
            raw = json.dumps({"durationMs": 4000, "parts": parts}).encode()
            sealed = self.drafts._cipher.encrypt(nonce, raw, b"VBS1" + bytes.fromhex(self.source))
            path.write_bytes(b"VBS1" + nonce + sealed)
            with self.assertRaises(ValueError):
                self.drafts.load(self.source, 4000)

    def test_failed_replacement_leaves_prior_snapshot_and_no_scratch(self):
        self.drafts.save(self.source, self.story)
        with patch("pcvault_jobs.os.replace", side_effect=OSError("disk full")), self.assertRaises(OSError):
            self.drafts.save(self.source, Story(4000))
        self.assertEqual(self.drafts.load(self.source, 4000).parts, self.story.parts)
        self.assertEqual(len(list(self.drafts.folder.iterdir())), 1)


if __name__ == "__main__":
    unittest.main()
