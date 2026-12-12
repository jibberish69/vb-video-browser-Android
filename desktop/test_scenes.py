"""Synthetic, local checks for Clip Studio scene suggestions and viewport thumbnails."""

import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

from pcvault_crypto import seal_container
from pcvault_jobs import CutJobs
from pcvault_preview import FrameSource, PreviewError, _capture
from pcvault_storage import VaultStore
from studio_scenes import SceneCancelled, _boundaries, detect


class ScanControlTests(unittest.TestCase):
    def test_cancel_in_progress_reaps_the_child_and_reader(self):
        cancel = threading.Event()
        children = []
        spawn = subprocess.Popen

        def launch(*args, **kwargs):
            child = spawn(*args, **kwargs)
            children.append(child)
            cancel.set()
            return child

        with patch("pcvault_preview._command", return_value=[sys.executable]), \
             patch("pcvault_preview.subprocess.Popen", side_effect=launch):
            with self.assertRaises(SceneCancelled):
                _capture(["-c", "import time; time.sleep(10)"], 256, cancel, 5)
        self.assertIsNotNone(children[0].poll())
        self.assertTrue(children[0].stdout.closed)

    def test_diagnostics_are_capped_and_sanitized_and_silent_decoder_times_out(self):
        with patch("pcvault_preview._command", return_value=[sys.executable]):
            for code, timeout in (("print('secret' * 50000)", 5),
                                  ("import sys; sys.exit('secret')", 5),
                                  ("import time; time.sleep(5)", .1)):
                with self.subTest(code=code), self.assertRaises(PreviewError) as error:
                    _capture(["-c", code], 128, threading.Event(), timeout)
                self.assertNotIn("secret", str(error.exception))

    def test_output_parser_rejects_malformed_or_extra_records(self):
        for raw in (b"secret", b"frame:0 pts:300 pts_time:0.3\nsecret",
                    b"frame:0 pts:300 pts_time:0.3\nlavfi.scd.score=12.500\n" * 48):
            with self.assertRaises(PreviewError) as error:
                _boundaries(raw, 0, 4000, 100)
            self.assertNotIn("secret", str(error.exception))


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
class SceneTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.store = VaultStore(self.root / "vault", bytes(range(32)))
        self.jobs = CutJobs(self.root / "jobs", self.store.key)
        self.cancel = threading.Event()

    def fixture(self, colors=(0, 30, 255, 0), frames=10, registered=False):
        path = self.root / "test.mp4"
        data = b"".join(bytes([level]) * (64 * 32 * 3 * frames) for level in colors)
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
                        "-s", "64x32", "-framerate", "10", "-i", "pipe:0", "-c:v", "libx264",
                        "-threads", "1", "-pix_fmt", "yuv420p", "-g", "120", "-sc_threshold", "0",
                        str(path)], input=data, check=True, timeout=20)
        if registered:
            ident = self.jobs.register(path)
        else:
            with path.open("rb") as source, io.BytesIO() as target:
                seal_container(self.store.key, {"name": "test.mp4", "size": path.stat().st_size}, source, target)
                target.seek(0)
                ident = self.store.receive(target, len(target.getvalue()))
            path.unlink()
        return self.enterContext(FrameSource(self.store, self.jobs, ident))

    def test_real_transition_times_sensitivity_and_minimum_including_both_ends(self):
        source = self.fixture()
        files = set(self.root.rglob("*"))
        with patch.dict(os.environ, {"HTTP_PROXY": "http://127.0.0.1:1", "FFREPORT": "file=secret.log"}):
            self.assertEqual(detect(source, 0, 4000, 90, 500, self.cancel), (1000, 2000, 3000))
            self.assertEqual(detect(source, 0, 4000, 1, 500, self.cancel), (2000, 3000))
            self.assertEqual(detect(source, 375, 2521, 90, 500, self.cancel), (1000, 2000))
            self.assertEqual(detect(source, 550, 2300, 90, 500, self.cancel), ())
            self.assertEqual(detect(source, 1000, 3000, 90, 1000, self.cancel), (2000,))
            self.assertEqual(detect(source, 0, 4000, 90, 1100, self.cancel), (2000,))
        self.assertEqual(files, set(self.root.rglob("*")))
        self.assertFalse(any(self.root.rglob("*.mp4")))

    def test_real_cut_limit_and_sparse_viewport_samples(self):
        source = self.fixture((0, 255) * 32, frames=2)
        self.assertEqual(detect(source, 0, 12800, 50, 100, self.cancel), tuple(range(200, 9600, 200)))
        samples = source.filmstrip(0, 12800, count=2)
        self.assertEqual([t for t, _ in samples], [3200, 9600])
        self.assertTrue(all(ppm.startswith(b"P6\n96 54\n255\n") for _, ppm in samples))

    def test_nearby_samples_are_one_command_with_correct_timestamps_and_pixels(self):
        source = self.fixture()
        with patch("pcvault_preview._capture", wraps=_capture) as capture:
            samples = source.filmstrip(0, 4000, 4, 33, 33, self.cancel)
        self.assertEqual(capture.call_count, 1)
        self.assertEqual([t for t, _ in samples], [500, 1500, 2500, 3500])
        for (_, ppm), level in zip(samples, (0, 30, 255, 0)):
            self.assertTrue(ppm.startswith(b"P6\n33 33\n255\n"))
            rgb = ppm.split(b"\n", 3)[3]
            self.assertEqual(len(rgb), 33 * 33 * 3)
            self.assertEqual(rgb[:3], bytes(3))
            self.assertAlmostEqual(rgb[len(rgb) // 2], level, delta=4)

    def test_pre_cancel_invalid_options_and_empty_selection_never_launch(self):
        source = self.fixture()
        with patch("pcvault_preview.subprocess.Popen") as launch:
            for values in ((0, 4001, 50, 1), (100, 100, 50, 1), (0, 4000, True, 1),
                           (0, 4000, 101, 1), (0, 4000, 0, 1), (0, 4000, 50, 0)):
                with self.assertRaises(PreviewError):
                    detect(source, *values, self.cancel)
            self.assertEqual(detect(source, 100, 400, 50, 200, self.cancel), ())
            for args in ((0, 4000, 17), (100, 20), (0, 4000, 8, 481, 10)):
                with self.assertRaises(PreviewError):
                    source.filmstrip(*args)
            self.cancel.set()
            with self.assertRaises(SceneCancelled):
                detect(source, 0, 4000, 50, 100, self.cancel)
            with self.assertRaises(SceneCancelled):
                source.filmstrip(0, 4000, cancel=self.cancel)
            launch.assert_not_called()

    def test_registered_source_rejects_edit_after_open(self):
        source = self.fixture(registered=True)
        self.assertEqual(detect(source, 0, 4000, 90, 500, self.cancel), (1000, 2000, 3000))
        (self.root / "test.mp4").write_bytes(b"changed")
        with self.assertRaises(PreviewError):
            detect(source, 0, 4000, 90, 500, self.cancel)
