"""Desktop render controls tested against real, synthetic media."""
import hmac
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

from pcvault_crypto import open_container, seal_container
from pcvault_jobs import CutJobs, JobConflict
import pcvault_render as render
from pcvault_storage import VaultStore


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
class RenderControlTests(unittest.TestCase):
    parts = ((600, 1000), (0, 400), (600, 1000))
    labels = ("Second", "First", "Repeat")

    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        cls.source = Path(folder.name) / "original.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-nostdin",
                        "-f", "lavfi", "-i", "testsrc2=s=96x64:r=25:d=2",
                        "-f", "lavfi", "-i", "sine=frequency=500:duration=2",
                        "-c:v", "libx264", "-c:a", "aac", str(cls.source)], check=True)

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.scratch = self.root / "scratch"
        self.enterContext(patch.object(render, "_temp_root", return_value=self.scratch))
        self.key = secrets.token_bytes(32)
        self.store = VaultStore(self.root / "vault", self.key)
        self.jobs = CutJobs(self.store.root / "edits", self.key)
        self.original = self.jobs.register(self.source)
        self.job = secrets.token_hex(16)
        self.cancel = threading.Event()

    def run_job(self, **options):
        return self.jobs.run_sequence(self.store, self.original, self.job, self.parts,
                                      names=self.labels, cancel=self.cancel, **options)

    def assert_clean(self):
        self.assertFalse(list(self.jobs.root.glob(".render-*")))
        self.assertFalse(list(self.scratch.glob("job-*")))
        self.assertFalse(list(self.scratch.glob("lease-*")))
        self.assertFalse(list(self.root.rglob("*.pending")))

    def test_muted_master_and_phone_keep_markers_and_progress_counts_repeats(self):
        private = self.root / "private.vbv"
        with private.open("xb") as out, self.source.open("rb") as src:
            seal_container(self.key, {"name": "personal.mp4", "size": self.source.stat().st_size}, src, out)
        self.original = self.store.import_file(private)
        updates = []
        phone = self.run_job(mute=True, progress=lambda *update: updates.append(update))
        self.assertEqual(sorted(set(done for done, _, _ in updates)), [0, 1, 2, 3])
        self.assertEqual([done for done, _, _ in updates], sorted(done for done, _, _ in updates))
        self.assertTrue(all(total == 3 and stage and "personal" not in stage
                            for _, total, stage in updates))
        master = self.store.path_for((phone.parent / "master-id").read_text("ascii"))
        for index, path in enumerate((master, phone)):
            movie = self.root / f"decoded-{index}.mp4"
            with path.open("rb") as src, movie.open("xb") as out:
                _, meta = open_container(self.key, src, out)
            self.assertEqual([clip["name"] for clip in meta["clips"]], list(self.labels))
            _, audio, duration = render._probe(movie)
            self.assertIsNone(audio)
            self.assertEqual(duration, 1200)
            subprocess.run(["ffmpeg", "-v", "error", "-xerror", "-i", str(movie),
                            "-f", "null", "-"], check=True)
        with self.assertRaises(JobConflict):
            self.run_job(mute=False)
        self.assertEqual(self.run_job(mute=True), phone)
        self.assertEqual(self.store.path_for(self.original).read_bytes(), private.read_bytes())
        self.assert_clean()

    def test_unmuted_legacy_digest_and_cancelled_retry_preserve_existing_outputs(self):
        with self.assertRaises(render.RenderError):
            self.run_job(mute="false")
        phone = self.run_job()
        payload = json.dumps([self.original, 720, self.parts, self.labels], separators=(",", ":")).encode("ascii")
        legacy = hmac.digest(self.jobs.index_key, b"vb-desktop-sequence-v1/" + payload, "sha256")
        self.assertEqual((phone.parent / "request").read_bytes(), legacy)
        master = self.store.path_for((phone.parent / "master-id").read_text("ascii"))
        before = (master.read_bytes(), phone.read_bytes())
        self.cancel.set()
        with self.assertRaises(render.RenderCancelled):
            self.run_job()
        self.cancel.clear()
        self.assertEqual(self.run_job(mute=False), phone)
        self.assertEqual((master.read_bytes(), phone.read_bytes()), before)
        self.assert_clean()

    def test_cancelling_active_ffmpeg_reaps_child_and_cleans_job(self):
        children = []
        launch = subprocess.Popen

        def intercept(command, **kwargs):
            if Path(command[0]).stem.lower() != "ffmpeg":
                return launch(command, **kwargs)
            # Pace the synthetic input so the real encoder cannot finish first.
            paced = list(command)
            paced.insert(paced.index("-i"), "-re")
            process = launch(paced, **kwargs)
            children.append(process)
            self.cancel.set()
            return process

        with patch.object(render.subprocess, "Popen", side_effect=intercept):
            with self.assertRaises(render.RenderCancelled):
                self.run_job()
        self.assertEqual(len(children), 1)
        self.assertIsNotNone(children[0].returncode)
        self.assertNotEqual(children[0].returncode, 0)
        self.assertEqual(list(self.jobs.results.iterdir()), [])
        self.assertEqual(self.store.ids(), [])
        self.assert_clean()

    def test_cancel_at_commit_leaves_no_output_and_same_job_can_retry(self):
        def on_update(done, total, stage):
            if stage == "Saving to vault":
                self.assertEqual((done, total), (3, 3))
                self.cancel.set()

        with self.assertRaises(render.RenderCancelled):
            self.run_job(progress=on_update)
        self.assertEqual(list(self.jobs.results.iterdir()), [])
        self.assertEqual(self.store.ids(), [])
        self.assert_clean()
        self.cancel.clear()
        self.assertTrue(self.run_job().exists())
        self.assertEqual(len(self.store.ids()), 1)
        self.assert_clean()

    def test_direct_sequence_cancel_after_first_staged_file_rolls_back_both(self):
        master = self.root / "master.vbv"
        phone = self.root / "phone.vbv"
        publish = render._publish

        def after_publish(staged, destination):
            publish(staged, destination)
            self.cancel.set()

        with patch.object(render, "_publish", side_effect=after_publish):
            with self.assertRaises(render.RenderCancelled):
                render.render_sequence(self.source, self.parts, master, android_copy=phone,
                                       key=self.key, cancel=self.cancel)
        self.assertFalse(master.exists())
        self.assertFalse(phone.exists())
        self.assert_clean()


if __name__ == "__main__":
    unittest.main()
