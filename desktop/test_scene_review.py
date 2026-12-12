"""Scene review selection logic can be exercised without a display."""
import unittest

from pcvault_story import MAX_RANGES, MAX_TOTAL_MS, Part

try:
    import tkinter as tk
    from scene_review import ReviewScenes, scene_parts, selection
except ImportError as exc:
    if exc.name not in ("tkinter", "_tkinter"):
        raise
    tk = None


@unittest.skipUnless(tk, "Tkinter is optional on headless systems")
class SceneReviewTests(unittest.TestCase):
    def test_exact_scan_edges_and_nonzero_offset(self):
        self.assertEqual(scene_parts(983, 5001, (1000, 3141)),
                         (Part(983, 1000, "Scene 1"), Part(1000, 3141, "Scene 2"), Part(3141, 5001, "Scene 3")))
        self.assertEqual(scene_parts(60, 101, []), (Part(60, 101, "Scene 1"),))

    def test_only_strictly_increasing_inner_integer_cuts(self):
        for cuts in ([10], [101], [45, 20], [66, 66], [True], [20.2], [0], [120]):
            with self.subTest(cuts=cuts), self.assertRaises(ValueError):
                scene_parts(10, 101, cuts)

    def test_click_order_keeps_original_scene_numbers_and_counts_once(self):
        scenes = scene_parts(88, 500, [100, 201, 399])
        chosen = selection(scenes, [3, 0, 2, 0], 5)
        self.assertEqual(chosen.parts, (scenes[0], scenes[2], scenes[3]))
        self.assertEqual(chosen.duration, 12 + 198 + 101)
        self.assertTrue(chosen.append and chosen.replace)
        none = selection(scenes, [], 5)
        self.assertEqual((none.duration, none.append, none.replace), (0, False, False))

    def test_plays_include_repeated_clips_and_replace_has_separate_limit(self):
        scenes = scene_parts(0, 49, range(1, 49))
        for count, existing, append, replace in ((1, 47, True, True), (2, 47, False, True),
                                                 (1, 48, False, True), (48, 0, True, True),
                                                 (49, 0, False, False)):
            with self.subTest(count=count, existing=existing):
                chosen = selection(scenes, range(count), existing)
                self.assertEqual((chosen.append, chosen.replace), (append, replace))
        with self.assertRaises(ValueError):
            selection(scenes, [1], MAX_RANGES + 1)

    def test_long_video_can_keep_a_subset(self):
        scenes = scene_parts(0, MAX_TOTAL_MS + 1, (MAX_TOTAL_MS,))
        self.assertTrue(selection(scenes, [0], 0).append)
        too_long = selection(scenes, [0, 1], 0)
        self.assertFalse(too_long.append or too_long.replace)
