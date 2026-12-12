from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from pcvault_crypto import read_metadata
from pcvault_preview import FrameSource
from studio_demo import make_demo


class DemoTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_isolated_sample_has_three_distinct_animated_clips(self):
        owner, store, jobs, ident = make_demo()
        root = Path(owner.name)
        with owner:
            self.assertTrue(store.root.is_relative_to(root))
            self.assertTrue(jobs.root.is_relative_to(root))
            self.assertEqual(store.ids(), [ident])
            self.assertEqual(list(root.rglob("*.mp4")), [])
            self.assertEqual(list(root.rglob("*.vbv")), [store.path_for(ident)])
            with store.path_for(ident).open("rb") as encrypted:
                meta = read_metadata(store.key, encrypted)
            self.assertEqual([clip["name"] for clip in meta["clips"]],
                             ["Desert sunrise", "Jade coast", "Moonlit ridge"])
            self.assertEqual([(c["start"], c["end"]) for c in meta["clips"] if c["on"]],
                             [(0, 3000), (3000, 6000), (6000, 9000)])
            with FrameSource(store, jobs, ident) as source:
                self.assertEqual(source.duration_ms, meta["durationMs"])
                self.assertEqual((source.duration_ms, source.frame_ms), (9000, 42))
                skies = []
                for clip in meta["clips"]:
                    first, last = [source.frame(ms, 128, 72).split(b"\n", 3)[3]
                                   for ms in (clip["start"] + 100, clip["end"] - 100)]
                    skies.append(first[:3])
                    self.assertGreater(sum(abs(a-b) > 20 for a, b in zip(first, last)), 1000)
                self.assertGreater(skies[0][0], 140)
                self.assertGreater(skies[1][1], 110)
                self.assertLess(max(skies[2]), 105)
            for path in root.rglob("*"):
                if path.is_file():
                    self.assertNotIn(store.key, path.read_bytes())
                    self.assertNotIn(b"Moonlit ridge", path.read_bytes())
        self.assertFalse(root.exists())

    def test_missing_or_timed_out_encoder_removes_partial_demo(self):
        for failure in (FileNotFoundError(), subprocess.TimeoutExpired("ffmpeg", 30)):
            with self.subTest(failure=type(failure)), tempfile.TemporaryDirectory() as tmp:
                owner = tempfile.TemporaryDirectory(dir=tmp)
                (Path(owner.name) / "practice.mp4").write_bytes(b"partial")
                with patch("studio_demo.require_tool", return_value="ffmpeg"), patch("studio_demo.tempfile.TemporaryDirectory", return_value=owner), \
                     patch("studio_demo.subprocess.run", side_effect=failure) as run:
                    with self.assertRaisesRegex(ValueError, "FFmpeg"):
                        make_demo()
                    self.assertEqual(run.call_args.kwargs["timeout"], 30)
                    self.assertEqual(list(Path(tmp).iterdir()), [])
