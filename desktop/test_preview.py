"""Synthetic media only. Exercise the loopback reader, decoder and selection preview."""

import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

from pcvault_crypto import seal_container
from pcvault_jobs import ChangedSource, CutJobs
from pcvault_preview import FrameSource, PreviewError, _RegisteredVideo
from pcvault_storage import VaultStore


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
class PreviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.store = VaultStore(self.root / "vault", bytes(range(32)))
        self.jobs = CutJobs(self.root / "jobs", self.store.key)
        self.movie = self.root / "sample.mp4"

    def fixture(self, encrypted=True, sound=True):
        # One GOP, with a red to blue change at precisely 1s and optional extra audio at EOF.
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error",
                        "-f", "lavfi", "-i", "color=red:s=64x32:r=10:d=1",
                        "-f", "lavfi", "-i", "color=blue:s=64x32:r=10:d=1",
                        *(["-f", "lavfi", "-i", "sine=d=3"] if sound else []),
                        "-filter_complex", "[0:v][1:v]concat=n=2:v=1:a=0",
                        "-c:v", "libx264", "-g", "40", "-sc_threshold", "0", "-c:a", "aac",
                        str(self.movie)], check=True, timeout=20)
        if not encrypted:
            return self.jobs.register(self.movie)
        encrypted_path = self.root / "encrypted.vbv"
        meta = {"name": "sample.mp4", "size": self.movie.stat().st_size, "durationMs": 99}
        with self.movie.open("rb") as src, encrypted_path.open("xb") as dest:
            seal_container(self.store.key, meta, src, dest)
        self.movie.unlink()
        return self.store.import_file(encrypted_path)

    def test_encrypted_frames_use_real_duration_letterbox_and_hold_last_picture(self):
        ident = self.fixture()
        before = set(self.root.rglob("*"))
        with FrameSource(self.store, self.jobs, ident) as source:
            address = source._server.server_address
            self.assertEqual(address[0], "127.0.0.1")
            self.assertEqual((source.duration_ms, source.frame_ms), (3000, 100))
            for position in (-50, 999, 1000, 1999, 3000, 100000):
                with self.subTest(position=position):
                    ppm = source.frame(position, 65, 65)
                    self.assertTrue(ppm.startswith(b"P6\n65 65\n255\n"))
                    pixels = ppm.split(b"\n", 3)[3]
                    self.assertEqual(len(pixels), 65 * 65 * 3)
                    self.assertEqual(pixels[:3], bytes(3))
                    center = (32 * 65 + 32) * 3
                    self.assertGreater(pixels[center + (0 if position < 1000 else 2)], 240)
            self.assertEqual(before, set(self.root.rglob("*")))
        self.assertFalse(source._worker.is_alive())
        with self.assertRaises(OSError):
            socket.create_connection(address, timeout=1).close()
        with self.assertRaises(PreviewError):
            source.frame(0, 100, 60)
        source.close()

    def test_local_source_validates_before_and_during_preview(self):
        ident = self.fixture(encrypted=False, sound=False)
        with FrameSource(self.store, self.jobs, ident) as source:
            self.assertEqual(source.duration_ms, 2000)
            self.assertTrue(source.frame(1500, 64, 32).startswith(b"P6\n"))
            self.movie.write_bytes(b"changed")
            with self.assertRaises(ChangedSource):
                source.frame(100, 64, 32)
            with self.assertRaises(ChangedSource):
                source.play(0, 1000)
        with self.assertRaises(ChangedSource):
            with FrameSource(self.store, self.jobs, ident):
                self.fail("Opened a different revision")

    def test_path_and_handle_stat_can_differ_but_each_must_stay_stable(self):
        from types import SimpleNamespace
        ident = self.fixture(encrypted=False, sound=False)
        record = self.jobs._registered_source(ident)
        st = self.movie.stat()
        handle = SimpleNamespace(st_ino=st.st_ino, st_size=st.st_size,
                                 st_dev=st.st_dev + 1, st_mtime_ns=st.st_mtime_ns,
                                 st_ctime_ns=st.st_ctime_ns + 1)
        with patch("pcvault_preview.os.fstat", return_value=handle):
            video = _RegisteredVideo(record)
            self.assertEqual(b"".join(video.blocks(0, 20)), self.movie.read_bytes()[:20])
            handle.st_ino += 1
            with self.assertRaises(OSError):
                next(video.blocks(0, 20))
            handle.st_ino -= 1
            self.movie.write_bytes(b"different")
            with self.assertRaises(ChangedSource):
                video.check()

    def test_probe_timeout_does_not_leak_token_or_leave_listener_running(self):
        ident = self.fixture()
        source = FrameSource(self.store, self.jobs, ident)
        with patch("pcvault_preview.subprocess.run",
                   side_effect=subprocess.TimeoutExpired("sample-private-url", 15)):
            with self.assertRaises(PreviewError) as error:
                with source:
                    self.fail("Opened after timeout")
        self.assertNotIn("sample-private-url", str(error.exception))
        self.assertFalse(source._worker.is_alive())
        self.assertIsNone(source._server)

    def test_control_limits_and_player_lifecycle(self):
        ident = self.fixture()
        with FrameSource(self.store, self.jobs, ident) as source:
            with patch("pcvault_preview.subprocess.Popen") as spawn, \
                 patch("media_process.shutil.which", return_value="ffplay"):
                for args in ((-1, 50), (20, 20), (False, 500), (0, 3001)):
                    with self.assertRaises(PreviewError):
                        source.play(*args)
                for args in ((0, -1, 20), (0, 4, 99999), (0, 45.5, 90), (None, 4, 3)):
                    with self.assertRaises(PreviewError):
                        source.frame(*args)
                spawn.assert_not_called()
                decoder, player = MagicMock(), MagicMock()
                spawn.side_effect = [decoder, player, decoder, player]
                with patch.dict(os.environ, {"FFREPORT": "sample", "HTTP_PROXY": "remote"}):
                    source.play(100, 800)
                command = spawn.call_args_list[0].args[0]
                self.assertEqual(command[command.index("-t") + 1], "0.700")
                self.assertEqual(command[command.index("-protocol_whitelist") + 1], "http,tcp")
                self.assertTrue(command[command.index("-i") + 1].startswith("http://127.0.0.1:"))
                self.assertEqual(command[-1], "pipe:1")
                self.assertEqual(spawn.call_args.args[0][-1], "pipe:0")
                for call in spawn.call_args_list:
                    self.assertNotIn("HTTP_PROXY", call.kwargs["env"])
                    self.assertNotIn("FFREPORT", call.kwargs["env"])
                player.poll.return_value = 1
                decoder.poll.return_value = 0
                self.assertTrue(source.failed)
                self.assertFalse(source.playing)
                source.play(0, 1200)
                player.poll.return_value = None
                decoder.poll.return_value = None
                self.assertTrue(source.playing)
                self.assertFalse(source.failed)
                with patch("pcvault_preview.time.monotonic", return_value=source._earliest_end - .3):
                    player.poll.return_value = 0
                    self.assertTrue(source.failed)
                player.poll.return_value = None
                player.wait.side_effect = [subprocess.TimeoutExpired("ffplay", 1), 0]
                source.stop()
                source.stop()
                player.terminate.assert_called_once()
                decoder.terminate.assert_called_once()
                player.kill.assert_called_once()
                self.assertFalse(source.playing)
                self.assertFalse(source.failed)

    def test_failed_player_launch_reaps_decoder(self):
        ident = self.fixture()
        with FrameSource(self.store, self.jobs, ident) as source, \
             patch("media_process.shutil.which", return_value="ffmpeg"), \
             patch("pcvault_preview.subprocess.Popen") as spawn:
            decoder = MagicMock()
            decoder.poll.return_value = None
            spawn.side_effect = [decoder, OSError("Could not launch")]
            with self.assertRaises(PreviewError):
                source.play(100, 500)
            decoder.terminate.assert_called_once()
            decoder.wait.assert_called_once()
            self.assertFalse(source.playing)

    @unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("ffplay"),
                         "headless SDL FFplay check requires Linux")
    def test_real_selection_plays_only_in_range_frames_and_audio(self):
        ident = self.fixture()
        with FrameSource(self.store, self.jobs, ident) as source, \
             patch.dict(os.environ, {"SDL_VIDEODRIVER": "dummy", "SDL_AUDIODRIVER": "dummy"}):
            # Inspect only timestamps from this test fixture, never the user's video.
            popen = subprocess.Popen

            def instrument(cmd, **options):
                if cmd[-1] == "pipe:0":
                    cmd[cmd.index("-loglevel") + 1] = "info"
                    cmd[-1:-1] = ["-nostats", "-vf", "showinfo", "-af", "ashowinfo"]
                    options["stderr"] = subprocess.PIPE
                return popen(cmd, **options)

            with patch("pcvault_preview.subprocess.Popen", side_effect=instrument):
                source.play(800, 1200)
                _, error = source._player.communicate(timeout=10)
                source._decoder.wait(timeout=5)
                self.assertFalse(source.failed)
            lines = error.decode(errors="replace").splitlines()

            def timestamps(tag):
                return [float(m.group(1)) for line in lines if tag in line
                        if (m := re.search(r"pts_time:\s*([0-9.e+-]+)", line))]
            self.assertEqual(timestamps("Parsed_showinfo"), [0.0, .1, .2, .3])
            audio = timestamps("Parsed_ashowinfo")
            self.assertTrue(audio)
            self.assertTrue(all(0 <= t < .4 for t in audio))
