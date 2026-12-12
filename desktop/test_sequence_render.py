"""Check real PC sequence files, including retained frame IDs and tone order."""
import array
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import pcvault_render as renderer
from pcvault_crypto import open_container, seal_container
from pcvault_jobs import ChangedSource, CutJobs, JobConflict
from pcvault_storage import VaultStore


class SequenceBoundsTests(unittest.TestCase):
    def test_limits_and_immutable_snapshot(self):
        parts = [[0, 900_000] for _ in range(48)]
        snapshot = renderer.checked_sequence(parts, 1080)
        parts[0][1] += 1
        self.assertEqual(snapshot, ((0, 900_000),) * 48)
        for bad in (parts, [(0, 1)] * 49, [], None, [None], ["01"], [(0,)], [(0, 1, 2)],
                    [(-1, 20)], [(False, 2)], [(0, 1.0)], [(4, 4)], [(3, 2)], [(0, 1 << 54)]):
            with self.subTest(bad=bad), self.assertRaises(renderer.RenderError):
                renderer.checked_sequence(bad, 720)
        for size in (480, True, 720.0, "1080", None):
            with self.subTest(size=size), self.assertRaises(renderer.RenderError):
                renderer.checked_sequence([(0, 2)], size)


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
class SequenceRenderTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        fixture = tempfile.TemporaryDirectory()
        cls.addClassCleanup(fixture.cleanup)
        cls.movie = Path(fixture.name) / "input.mp4"
        # IDs in binary bands at 25 fps. Drop every fourth frame for VFR.
        frames = bytearray()
        for n in range(100):
            row = b"".join(bytes([220 if n & (1 << bit) else 25]) * 8 for bit in range(8))
            frames.extend(row * 64)
        subprocess.run([
            "ffmpeg", "-nostdin", "-v", "error", "-f", "rawvideo", "-pixel_format", "gray",
            "-video_size", "64x64", "-framerate", "25", "-i", "pipe:0",
            "-f", "lavfi", "-i", "sine=frequency=400:sample_rate=44100:duration=2",
            "-f", "lavfi", "-i", "sine=frequency=1000:sample_rate=44100:duration=2",
            "-filter_complex", "[1:a][2:a]concat=n=2:v=0:a=1[tone]", "-map", "0:v", "-map", "[tone]",
            "-vf", "select='lt(mod(n,4),3)',format=yuv420p", "-fps_mode:v", "passthrough",
            "-enc_time_base:v", "1:25", "-c:v", "libx264", "-c:a", "aac", str(cls.movie),
        ], input=frames, check=True)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.work = self.root / "scratch"
        self.enterContext(patch.object(renderer, "_temp_root", return_value=self.work))
        self.key = secrets.token_bytes(32)
        self.store = VaultStore(self.root / "vault", self.key)
        self.jobs = CutJobs(self.store.root / "edits", self.key)

    def read_output(self, path, name, expected_length):
        dest = self.root / name
        with path.open("rb") as data, dest.open("xb") as out:
            _, metadata = open_container(self.key, data, out)
        self.assertEqual(metadata["durationMs"], expected_length)
        self.assertEqual(metadata["size"], dest.stat().st_size)
        return dest

    def check_frames(self, path, parts):
        pixels = subprocess.check_output([
            "ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-vf",
            "scale=8:1:flags=area,format=gray", "-fps_mode:v", "passthrough", "-enc_time_base:v", "1:1000000",
            "-f", "rawvideo", "pipe:1",
        ])
        actual = [sum(1 << j for j, color in enumerate(pixels[i:i+8]) if color > 128)
                  for i in range(0, len(pixels), 8)]
        data = json.loads(subprocess.check_output([
            "ffprobe", "-v", "error", "-select_streams", "v", "-show_entries",
            "frame=best_effort_timestamp_time", "-of", "json", str(path),
        ]))
        expected = []
        offset = 0
        for start, end in parts:
            kept = [n for n in range(100) if start <= n * 40 < end and n % 4 < 3]
            for i, n in enumerate(kept):
                expected.append((n, offset + (n * 40 - start if i else 0)))
            offset += end - start
        self.assertEqual(actual, [n for n, _ in expected])
        self.assertEqual(len(data["frames"]), len(actual))
        for frame, (_, ms) in zip(data["frames"], expected):
            self.assertAlmostEqual(float(frame["best_effort_timestamp_time"]), ms / 1000, delta=0.001)

    def check_tones(self, path):
        raw = subprocess.check_output([
            "ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a:0", "-ac", "1",
            "-ar", "48000", "-f", "s16le", "pipe:1",
        ])
        samples = array.array("h", raw)
        if sys.byteorder != "little":
            samples.byteswap()
        # Count rising zero crossings over the middle 300 ms of each part.
        for start, frequency in ((100, 1000), (600, 400), (1100, 1000)):
            region = samples[start*48:(start+300)*48]
            count = sum(a <= 0 < b for a, b in zip(region, region[1:]))
            self.assertAlmostEqual(count, frequency * 0.3, delta=3)

    def test_private_vfr_reorder_repeat_audio_two_outputs_and_retry(self):
        private = self.root / "original.vbv"
        with self.movie.open("rb") as src, private.open("xb") as out:
            seal_container(self.key, {"name": "../input.mp4", "size": self.movie.stat().st_size}, src, out)
        source_id = self.store.import_file(private)
        job = secrets.token_hex(16)
        parts = [(2411, 2911), (200, 700), (2411, 2911)]
        with patch.object(renderer, "_encode", wraps=renderer._encode) as encode:
            mobile = self.jobs.run_sequence(self.store, source_id, job, parts, 1080)
        self.assertEqual(encode.call_count, 2)
        master_id = (mobile.parent / "master-id").read_text("ascii")
        master = self.store.path_for(master_id)
        for path, name in ((mobile, "mobile.mp4"), (master, "master.mp4")):
            decoded = self.read_output(path, name, 1500)
            self.check_frames(decoded, parts)
            self.check_tones(decoded)
            _, audio, duration = renderer._probe(decoded)
            self.assertEqual(duration, 1500)
            self.assertAlmostEqual(float(audio["duration"]), 1.5, delta=0.002)
        self.assertEqual(self.store.path_for(source_id).read_bytes(), private.read_bytes())
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})
        before = mobile.read_bytes()
        reopened = CutJobs(self.jobs.root, self.key)
        with patch("pcvault_jobs.render_sequence", side_effect=AssertionError("retry must not render")):
            retry = reopened.run_sequence(self.store, source_id, job, tuple(parts), 1080)
            self.assertEqual(before, retry.read_bytes())
            with self.assertRaises(JobConflict):
                reopened.run_sequence(self.store, source_id, job, parts, 720)
            with self.assertRaises(JobConflict):
                reopened.run_sequence(self.store, source_id, job, [parts[1], *parts[::2]], 1080)
            with self.assertRaises(JobConflict):
                reopened.run(self.store, source_id, job, *parts[0])
        self.assertEqual(len(self.store.ids()), 2)

    def test_silent_registered_video_and_changed_revision(self):
        source = self.root / "silent.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-i", str(self.movie), "-an", "-c:v", "copy",
                        str(source)], check=True)
        source_id = self.jobs.register(source)
        parts = [(110, 600), (2451, 2900), (21, 580)]
        mobile = self.jobs.run_sequence(self.store, source_id, secrets.token_hex(16), parts)
        decoded = self.read_output(mobile, "phone.mp4", 1498)
        self.check_frames(decoded, parts)
        self.assertIsNone(renderer._probe(decoded)[1])
        source.write_bytes(b"revision")
        with self.assertRaises(ChangedSource):
            self.jobs.run_sequence(self.store, source_id, secrets.token_hex(16), parts)
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})

    def test_48_repeats_across_both_outputs_and_no_plaintext_downgrade(self):
        source = self.root / "uploaded.vbv"
        with self.movie.open("rb") as src, source.open("xb") as out:
            seal_container(self.key, {"name": "input.mp4", "size": self.movie.stat().st_size}, src, out)
        parts = [(0, 40)] * 48
        master = self.root / "master.vbv"
        mobile = self.root / "mobile.vbv"
        with self.assertRaises(renderer.RenderError):
            renderer.render_sequence(source, parts, master, key=self.key, android_copy=self.root / "plain.mp4")
        self.assertFalse(master.exists())
        self.assertFalse((self.root / "plain.mp4").exists())
        renderer.render_sequence(source, parts, master, key=self.key, android_copy=mobile)
        for path in (master, mobile):
            decoded = self.read_output(path, path.stem + ".mp4", 1920)
            self.check_frames(decoded, parts)

    def test_failures_publish_nothing(self):
        source = self.jobs.register(self.movie)
        for bad in ([(0, 250), (3900, 5000)], [(11, 12), (0, 250)]):
            with self.subTest(bad=bad), self.assertRaises(renderer.RenderError):
                self.jobs.run_sequence(self.store, source, secrets.token_hex(16), bad)
        self.assertEqual(list(self.jobs.results.iterdir()), [])
        self.assertEqual(list(self.store.ids()), [])
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})
        self.assertFalse(list(self.jobs.root.glob(".render-*")))


if __name__ == "__main__":
    unittest.main()
