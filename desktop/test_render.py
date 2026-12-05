"""Exercise real FFmpeg cuts, including variable-frame-rate portrait source and vault returns."""

from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import pcvault_render as renderer
from pcvault_crypto import VaultError, open_container, seal_container


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "install FFmpeg and ffprobe")
class RenderTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.root = Path(cls.temp.name)
        cls.source = cls.root / "source.mp4"
        # Each input frame carries its original number as eight vertical binary bands.
        data = bytearray()
        for number in range(180):
            row = b"".join(bytes([225 if number & (1 << j) else 22]) * 8 for j in range(8))
            data.extend(row * 64)
        cls.key = bytes(range(32))
        subprocess.run([
            "ffmpeg", "-nostdin", "-v", "error", "-f", "rawvideo", "-pixel_format", "gray",
            "-video_size", "64x64", "-framerate", "30", "-i", "pipe:0", "-f", "lavfi", "-i",
            "sine=frequency=440:sample_rate=48000:duration=6", "-vf",
            "select='lt(mod(n,5),3)',scale=810:1440:flags=neighbor,setsar=1,format=yuv420p",
            "-fps_mode:v", "passthrough", "-enc_time_base:v", "1:30", "-c:v", "libx264",
            "-threads:v", "2", "-g", "60", "-keyint_min", "60", "-sc_threshold", "0",
            "-c:a", "aac", str(cls.source),
        ], input=data, check=True)
        cls.private = cls.root / "private.vbv"
        with cls.private.open("xb") as out, cls.source.open("rb") as inp:
            seal_container(cls.key, {"name": "../Private movie.mp4", "size": cls.source.stat().st_size}, inp, out)

    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.dir = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.work = self.dir / "render-work"
        self.stack.enter_context(mock.patch.object(renderer, "_temp_root", return_value=self.work))

    def frame_data(self, path):
        ids = subprocess.check_output([
            "ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v", "-vf",
            "scale=8:1:flags=area,format=gray", "-fps_mode:v", "passthrough", "-f", "rawvideo", "pipe:1",
        ])
        numbers = [sum((1 << j) for j, sample in enumerate(ids[i:i+8]) if sample > 128)
                   for i in range(0, len(ids), 8)]
        data = json.loads(subprocess.check_output([
            "ffprobe", "-v", "error", "-select_streams", "v", "-show_entries",
            "frame=best_effort_timestamp_time", "-of", "json", str(path),
        ]))
        return numbers, [float(x["best_effort_timestamp_time"]) for x in data["frames"]]

    def test_private_precise_vfr_cut_on_both_devices(self):
        digest = hashlib.sha256(self.private.read_bytes()).digest()
        master, phone = self.dir / "master.vbv", self.dir / "phone.vbv"
        # This fixture and its metadata are generated above. Report an encoder
        # diagnostic on CI without ever exposing a real vault owner's media logs.
        original_run = subprocess.run
        def diagnostic(*args, **kwargs):
            result = original_run(*args, **kwargs)
            if result.returncode and result.stderr:
                print(result.stderr.decode("utf-8", errors="replace")[-4000:], file=sys.stderr)
            return result
        with mock.patch.object(renderer.subprocess, "run", side_effect=diagnostic):
            renderer.render_cut(self.private, 3100, 4620, master, android_copy=phone, key=self.key)
        self.assertEqual(digest, hashlib.sha256(self.private.read_bytes()).digest())
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})
        expected = [n for n in range(93, 139) if n % 5 < 3]
        for file, dimensions in [(master, (810, 1440)), (phone, (720, 1280))]:
            movie = file.with_suffix(".mp4")
            self.assertEqual(file.read_bytes()[:4], b"VBV1")
            with file.open("rb") as inp, movie.open("wb") as out:
                _, meta = open_container(self.key, inp, out)
            self.assertEqual(meta["size"], movie.stat().st_size)
            self.assertEqual((meta["width"], meta["height"]), dimensions)
            self.assertEqual(meta["durationMs"], 1520)
            self.assertTrue(meta["name"].startswith("Private movie cut"))
            self.assertTrue(meta["name"].endswith(".mp4"))
            self.assertGreater(meta["modified"], 1_000_000_000_000)
            actual, pts = self.frame_data(movie)
            self.assertEqual(expected, actual)
            for n, t in zip(expected, pts):
                self.assertAlmostEqual(t, n / 30 - 3.1, delta=0.001)
            _, audio, duration = renderer._probe(movie)
            self.assertIsNotNone(audio)
            self.assertEqual(duration, 1520)
            self.assertAlmostEqual(float(audio["duration"]), 1.520, delta=0.002)

    def test_plain_master_and_audio_free_source(self):
        source = self.dir / "silent.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-i", str(self.source), "-an", "-c:v",
                        "copy", str(source)], check=True)
        master = self.dir / "out.mp4"
        renderer.render_cut(source, 1000, 1600, master)
        expected = [n for n in range(30, 48) if n % 5 < 3]
        self.assertEqual(expected, self.frame_data(master)[0])
        _, audio, duration = renderer._probe(master)
        self.assertIsNone(audio)
        self.assertEqual(duration, 600)

    def test_standalone_mov_matroska_and_webm_inputs(self):
        for suffix in (".mov", ".mkv", ".webm"):
            with self.subTest(suffix=suffix):
                source = self.dir / ("input" + suffix)
                opts = ["-c:v", "copy"] if suffix != ".webm" else [
                    "-vf", "scale=90:160", "-c:v", "libvpx-vp9", "-threads", "1",
                    "-deadline", "realtime", "-cpu-used", "8"]
                subprocess.run(["ffmpeg", "-v", "error", "-i", str(self.source),
                                "-an", "-t", "0.8", *opts, str(source)], check=True)
                target = self.dir / (suffix[1:] + "-cut.mp4")
                renderer.render_cut(source, 0, 400, target)
                self.assertEqual(400, renderer._probe(target)[2])

    def test_reject_overwrite_privacy_downgrade_and_unverifiable_input(self):
        master = self.dir / "reserved.mp4"
        master.write_bytes(b"keep")
        with self.assertRaises(FileExistsError):
            renderer.render_cut(self.source, 100, 300, master)
        self.assertEqual(master.read_bytes(), b"keep")
        with self.assertRaises(renderer.RenderError):
            renderer.render_cut(self.private, 100, 300, self.dir / "plain.mp4", key=self.key)
        with self.assertRaises(VaultError):
            renderer.render_cut(self.private, 100, 300, self.dir / "out.vbv", key=bytes(32))
        for start, end in [(300, 100), (1000, 60000)]:
            with self.assertRaises(renderer.RenderError):
                renderer.render_cut(self.source, start, end, self.dir / "out.mp4")
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})
        self.assertEqual({p.name for p in self.dir.iterdir()}, {"reserved.mp4", self.work.name})

    def test_conflicting_second_output_rolls_back_only_this_job(self):
        master = self.dir / "master.mp4"
        phone = self.dir / "phone.mp4"
        real_publish = renderer._publish
        def conflict(staged, destination):
            if destination == phone:
                phone.write_bytes(b"another job")
            real_publish(staged, destination)
        with mock.patch.object(renderer, "_publish", side_effect=conflict):
            with self.assertRaises(FileExistsError):
                renderer.render_cut(self.source, 200, 500, master, android_copy=phone)
        self.assertFalse(master.exists())
        self.assertEqual(phone.read_bytes(), b"another job")
        self.assertFalse(list(self.dir.glob(".vb-cut-*")))

    def test_next_render_reaps_orphaned_private_work_but_keeps_running_work(self):
        self.work.mkdir()
        stale = self.work / "job-stale"
        stale.mkdir()
        (stale / "input.media").write_bytes(b"private")
        (self.work / "lease-stale").touch()
        (self.work / "lease-orphaned").touch()
        with renderer.private_workspace() as active:
            self.assertFalse(stale.exists())
            self.assertFalse((self.work / "lease-orphaned").exists())
            with renderer.private_workspace():
                self.assertTrue(active.exists())
        self.assertEqual({p.name for p in self.work.iterdir()}, {".leases"})


if __name__ == "__main__":
    unittest.main()
