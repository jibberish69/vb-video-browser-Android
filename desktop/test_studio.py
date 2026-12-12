"""Editor tests. GUI integration runs when a desktop display is available."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from threading import Event
import unittest
from unittest.mock import patch

from pcvault_crypto import open_container, seal_container
from pcvault_jobs import CutJobs
from pcvault_storage import VaultStore
from pcvault_story import Drafts, Part
from studio_session import Preferences, Session, at_pixel, viewport

try:
    import tkinter as tk
    from clip_studio import Studio
    from vault_gui import VaultWindow
except ImportError:
    tk = None


class SessionTests(unittest.TestCase):
    def test_seek_is_clamped_and_zoom_centers_without_going_out_of_bounds(self):
        self.assertEqual(viewport(65000, 60000, "Fit"), (0, 65000))
        self.assertEqual(viewport(65000, 60000, "15 sec"), (50000, 65000))
        self.assertEqual(viewport(30000, 10000, "5 sec"), (7500, 12500))
        self.assertEqual(viewport(3000, 1000, "5 sec"), (0, 3000))
        self.assertEqual(viewport(20000, 1, "15 sec"), (0, 15000))
        self.assertEqual([at_pixel(v, 100, (300, 800)) for v in [-1, 0, 10, 100, 101]],
                         [300, 300, 350, 800, 800])

    def test_preferences_round_trip_and_unsupported_values(self):
        with tempfile.TemporaryDirectory() as root:
            defaults = Preferences()
            custom = Preferences(15, 1080, 5, True, True, "Plum")
            self.assertEqual(Preferences.load(root), defaults)
            custom.save(root)
            self.assertEqual(Preferences.load(root), custom)
            path = custom.file(root)
            self.assertNotIn(str(root), path.read_text())
            path.write_text(path.read_text().replace("1080", "2048"))
            self.assertEqual(Preferences.load(root), defaults)
            path.write_bytes(b"unreadable")
            self.assertEqual(Preferences.load(root), defaults)
            for key, value in (("loop", 1), ("jump", True), ("phone", "720"), ("accent", "#bad")):
                with self.assertRaises(ValueError):
                    Preferences(**{key: value})

    def test_stop_works_while_a_long_filmstrip_is_decoding(self):
        entered, release = Event(), Event()

        class Reader:
            duration_ms, frame_ms, playing, failed = 5000, 40, False, False

            def __enter__(self):
                return self

            def __exit__(self, *args):
                pass

            def filmstrip(self, *args, **kwargs):
                entered.set()
                release.wait(10)
                return ()

            def play(self, *_args):
                self.playing = True

            def stop(self):
                self.playing = False

        with tempfile.TemporaryDirectory() as tmp:
            store = VaultStore(tmp, os.urandom(32))
            reader = Reader()
            with patch("studio_session.FrameSource", return_value=reader):
                session = Session(store, None, "a" * 32)
                try:
                    self.assertEqual(session.events.get(timeout=3)[0], "ready")
                    session.play(((0, 5000),), True)
                    self.assertEqual(session.events.get(timeout=3)[0], "playing")
                    session.filmstrip("view", 0, 5000, 5, 80, 40)
                    self.assertTrue(entered.wait(3))
                    session.stop()
                    self.assertEqual(session.events.get(timeout=3)[0], "stopped")
                    self.assertFalse(reader.playing)
                finally:
                    release.set()
                    session.close()
                    session.thread.join(3)
                self.assertFalse(session.thread.is_alive())

    def test_worker_plays_in_order_exits_and_stops_on_error(self):
        class FakeReader:
            duration_ms, frame_ms, playing, failed = 1000, 40, False, False
            def __enter__(self):
                return self

            def __exit__(self, *args):
                self.closed = True

            def play(self, a, b):
                self.starts.append(a)
                self.failed = a == 300

            def stop(self):
                self.failed = False

        with tempfile.TemporaryDirectory() as tmp:
            store = VaultStore(tmp, os.urandom(32))
            reader = FakeReader()
            reader.starts = []
            with patch("studio_session.FrameSource", return_value=reader):
                session = Session(store, None, "a" * 32)
                try:
                    self.assertEqual(session.events.get(timeout=3)[0], "ready")
                    session.play(((500, 600), (200, 300), (500, 600)), False)
                    while session.events.get(timeout=3)[0] != "stopped":
                        pass
                    self.assertEqual(reader.starts, [500, 200, 500])
                    session.play(((300, 400), (0, 200)), True)
                    self.assertEqual(session.events.get(timeout=3)[0], "playing")
                    self.assertEqual(session.events.get(timeout=3)[0], "stopped")
                    self.assertEqual(reader.starts[-1], 300)
                finally:
                    session.close()
                    session.thread.join(3)
                self.assertTrue(reader.closed)


@unittest.skipUnless(tk and shutil.which("ffmpeg") and shutil.which("ffprobe"), "Tk and FFmpeg required")
class StudioDesktopTests(unittest.TestCase):
    def setUp(self):
        try:
            self.root = tk.Tk()
        except tk.TclError:
            self.skipTest("No display attached")
        self.addCleanup(self.root.destroy)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.temp = Path(tmp.name)
        self.store = VaultStore(self.temp / "vault", os.urandom(32))
        self.jobs = CutJobs(self.store.root / "edits", self.store.key)
        self.source = self.temp / "in.mp4"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=s=144x72:r=20:d=6",
                        "-vcodec", "libx264", str(self.source)], check=True)
        meta = {"name": "Private example.mp4", "durationMs": 6000, "clips": [
            dict(name="A", start=500, end=1500), dict(name="B", start=2000, end=2500),
            dict(name="C", start=3200, end=3900, on=False), dict(name="Invalid", start=0, end=8000)]}
        self.original = self.temp / "in.vbv"
        with self.source.open("rb") as i, self.original.open("xb") as out:
            seal_container(self.store.key, meta, i, out)
        self.ident = self.store.import_file(self.original)
        self.errors = []
        self.root.report_callback_exception = lambda _cls, err, _tb: self.errors.append(err)
        self.enterContext(patch("tkinter.messagebox.showerror",
                                side_effect=lambda title, msg, **kw: self.errors.append(msg)))
        self.addCleanup(self.shutdown)

    def spin(self, condition, seconds=10):
        end = time.monotonic() + seconds
        while not condition() and time.monotonic() < end and not self.errors:
            self.root.update()
            time.sleep(.015)
        self.assertFalse(self.errors)
        self.assertTrue(condition(), "Timed out waiting for the GUI")

    def shutdown(self):
        for s in self.root.winfo_children():
            if isinstance(s, Studio):
                s.session.close()
                s.session.thread.join(20)

    def test_visual_mark_split_undo_redo_restore_keep_gaps_and_close(self):
        s = Studio(self.root, self.store, self.jobs, self.ident, "Video", False)
        self.spin(lambda: s.photo is not None)
        self.assertEqual(len(s.choices), 2)
        s.import_button.invoke()
        self.root.update()
        self.assertEqual(s.story.ranges, ((500, 1500), (2000, 2500)))
        s._highlight(0)
        s.seek(950)
        s.moves["split"].invoke()
        self.assertEqual(s.story.ranges, ((500, 950), (950, 1500), (2000, 2500)))
        s.undo_button.invoke()
        self.assertEqual(len(s.story.parts), 2)
        s.redo_button.invoke()
        self.assertEqual(len(s.story.parts), 3)
        s.invert.invoke()
        self.assertEqual(s.story.ranges, ((0, 500), (1500, 2000), (2500, 6000)))
        s._highlight(2)
        s.track.event_generate("<Button-1>", x=s.handles["in"], y=20)
        s.track.event_generate("<B1-Motion>", x=11 + (s.track.winfo_width()-22)//2, y=20)
        s.track.event_generate("<ButtonRelease-1>", x=200, y=20)
        s.repeat.set("2")
        s.name.set("Finale")
        s.update_button.invoke()
        self.assertAlmostEqual(s.story.parts[-1].start, 3000, delta=10)
        s.moves["up"].invoke()
        self.assertEqual(s.story.parts[1].name, "Finale")
        s.save_button.invoke()
        saved = s.story.parts
        s.close()
        self.spin(lambda: not s.winfo_exists())
        self.assertFalse(s.session.thread.is_alive())
        again = Studio(self.root, self.store, self.jobs, self.ident, "Video", False)
        self.spin(lambda: again.photo is not None)
        self.assertEqual(again.story.parts, saved)
        again.clear.invoke()
        with patch("tkinter.messagebox.askyesnocancel", return_value=None):
            again.close()
            self.assertFalse(again.closing)
        with patch("tkinter.messagebox.askyesnocancel", return_value=False):
            again.close()
        self.spin(lambda: not again.winfo_exists())
        self.assertEqual(Drafts(self.store.root, self.store.key).load(self.ident, 6000).parts, saved)

    def test_encrypted_catalog_to_studio_to_two_outputs_and_lock(self):
        w = VaultWindow(self.root)
        self.addCleanup(lambda: self.root.after_cancel(w.poll_task))
        w.store, w.jobs = self.store, self.jobs
        w.refresh(focus=self.ident)
        self.spin(lambda: not w.busy)
        self.assertEqual(w.selected()[1], self.ident)

        def edit():
            s = w.studio
            if not s or s.photo is None:
                self.root.after(50, edit)
                return
            try:
                s.import_button.invoke()
                s.moves["up"].invoke()
                s.repeat.set("2")
                s.update_button.invoke()
                self.assertEqual(s.story.ranges, ((2000, 2500), (2000, 2500), (500, 1500)))
                with patch("tkinter.messagebox.askokcancel", return_value=True):
                    s.render_button.invoke()
            finally:
                if not s.closing:
                    s._shutdown()

        self.root.after(50, edit)
        watchdog = self.root.after(12000, lambda: w.studio and w.studio._shutdown())
        w.edit.invoke()
        self.root.after_cancel(watchdog)
        self.spin(lambda: not w.busy, seconds=30)
        kind, master = w.selected()
        self.assertEqual(kind, "PC master")
        self.assertNotEqual(master, self.ident)
        phone = next(self.jobs.results.glob("*/android.vbv"))
        for path in (self.store.path_for(master), phone):
            with path.open("rb") as data:
                _, info = open_container(self.store.key, data)
            self.assertEqual(info["durationMs"], 2000)
            self.assertEqual([(c["name"], c["start"], c["end"]) for c in info["clips"]],
                             [("B", 0, 500), ("B", 500, 1000), ("A", 1000, 2000)])
        self.assertEqual(self.store.path_for(self.ident).read_bytes(), self.original.read_bytes())
        self.assertFalse(list(self.store.root.rglob("*.mp4")))
        self.assertIn(self.ident, w.drafts)
        w.sort("edit")
        w.draft_filter.invoke()
        self.assertEqual(w.visible_rows, [("Vault video", "Private example.mp4", self.ident)])
        w.close_vault()
        self.assertFalse(w.drafts)
        self.assertFalse(w.only_drafts.get())
        self.assertEqual(w.view.get_children(), ())
        self.assertIsNone(w.store)
        self.assertIn("disabled", w.edit.state())

    def test_pending_fields_and_new_saved_clips_survive_save_and_cancel(self):
        s = Studio(self.root, self.store, self.jobs, self.ident, "Example", False)
        self.spin(lambda: s.photo is not None)
        s.clip_choice.current(1)
        s.pick_clip(None)
        self.assertTrue(s._pending())
        with patch("tkinter.messagebox.askyesnocancel", return_value=True):
            self.assertTrue(s.save())
        self.assertEqual(s.story.parts, (Part(2000, 2500, "B"),))
        s.name.set("Revised")
        s.start.set("1.750")
        with patch("tkinter.messagebox.askyesnocancel", return_value=None):
            s.close()
            self.assertFalse(s.closing)
            self.assertEqual(s.name.get(), "Revised")
        with patch("tkinter.messagebox.askyesnocancel", return_value=True):
            self.assertTrue(s.save())
        restored = Drafts(self.store.root, self.store.key).load(self.ident, 6000)
        self.assertEqual(restored.parts, (Part(1750, 2500, "Revised"),))
        s.start.set("8.500")
        with patch("tkinter.messagebox.askyesnocancel", return_value=True):
            self.assertFalse(s.save())
            self.assertEqual(s.start.get(), "8.500")
        s.reset_selection()
        s.close()
        self.spin(lambda: not s.winfo_exists())

    def test_encrypted_version_restore_can_be_undone(self):
        s = Studio(self.root, self.store, self.jobs, self.ident, "Example", False)
        self.spin(lambda: s.photo is not None)
        s.import_all()
        copy = self.temp / "A.vbedit"
        with patch("tkinter.filedialog.asksaveasfilename", return_value=str(copy)):
            s.backup()
        self.assertTrue(copy.is_file())
        s.change("delete")
        self.assertEqual(len(s.story.parts), 1)
        with patch("tkinter.filedialog.askopenfilename", return_value=str(copy)), \
             patch("tkinter.messagebox.askokcancel", return_value=True):
            s.restore_copy()
        self.assertEqual(len(s.story.parts), 2)
        s.undo_button.invoke()
        self.assertEqual(len(s.story.parts), 1)
        with patch("tkinter.messagebox.askyesnocancel", return_value=False):
            s.close()
        self.spin(lambda: not s.winfo_exists())

    def test_demo_runs_without_opening_real_vault(self):
        w = VaultWindow(self.root)
        self.addCleanup(lambda: self.root.after_cancel(w.poll_task))
        folder = self.temp / "personal"
        w.folder.set(str(folder))
        w.try_demo.invoke()
        self.spin(lambda: not w.busy, seconds=45)
        sample = Path(w.demo_owner.name)
        self.assertTrue(w.store.root.is_relative_to(sample))
        self.assertFalse(folder.exists())
        self.assertTrue(w.selected()[1])
        for control in (w.register, w.ingest, w.listen, w.copy, w.file_key, w.word_key):
            self.assertIn("disabled", control.state())
        w.lock.invoke()
        self.assertFalse(sample.exists())
        self.assertFalse(folder.exists())
        self.assertEqual(w.folder.get(), str(folder))
        self.assertIsNone(w.store)
        self.assertIsNone(w.demo_owner)

    def test_scan_subset_review_append_replace_undo_and_cancel(self):
        # Hard cuts would be unreliable on testsrc2. Use three flat shots
        # and scan a window whose endpoints do not match the source endpoints.
        path = self.temp / "shots.mp4"
        shots = b"".join(bytes([level]) * (64 * 32 * 3 * 20) for level in (0, 255, 0))
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
                        "-s", "64x32", "-framerate", "10", "-i", "pipe:0", "-c:v", "libx264",
                        "-threads", "1", "-pix_fmt", "yuv420p", str(path)], input=shots, check=True, timeout=20)
        ident = self.jobs.register(path)
        s = Studio(self.root, self.store, self.jobs, ident, "Shots", True)
        self.spin(lambda: s.photo is not None)
        s.start.set("0.5")
        s.end.set("5.5")
        s.repeat.set("2")
        s.add()
        original = s.story.parts
        subset = (Part(500, 2000, "Scene 1"), Part(4000, 5500, "Scene 3"))
        with patch("clip_studio.ScanOptions") as options, patch("clip_studio.ReviewScenes") as review, \
             patch("tkinter.messagebox.askokcancel", return_value=True), \
             patch("tkinter.messagebox.askyesnocancel", return_value=False):
            options.return_value.result = (500, 5500, 86, 1000)
            for decision, expected in ((None, original), (("append", subset), original + subset),
                                       (("replace", subset), subset)):
                review.reset_mock()
                review.return_value.result = decision
                s.find.invoke()
                self.spin(lambda: s.scanning is None, seconds=20)
                self.assertEqual(options.call_args.args[2], (500, 5500))
                review.assert_called_once_with(s, 500, 5500, (2000, 4000), 2)
                self.assertEqual(s.story.parts, expected)
                self.assertEqual(s.grab_current(), s)
                if decision:
                    s.undo_button.invoke()
                    self.assertEqual(s.story.parts, original)
            prefs = Preferences.load(self.store.root)
            self.assertEqual((prefs.sensitivity, prefs.minimum_ms), (86, 1000))
            review.reset_mock()
            s.find.invoke()
            s.scanning.action.invoke()
            self.spin(lambda: s.scanning is None)
            review.assert_not_called()
            self.assertEqual(s.story.parts, original)
            s.close()
            self.spin(lambda: not s.winfo_exists())

    def test_filmstrip_selection_zoom_visibility_and_late_frame_discard(self):
        s = Studio(self.root, self.store, self.jobs, self.ident, "Example", False)
        self.spin(lambda: s.photo is not None)
        self.assertFalse(s.show_film.get())
        s.show_film.set(True)
        s.toggle_film()
        self.spin(lambda: len(s.thumbnails) > 1, seconds=20)
        self.assertTrue(s.film.winfo_ismapped())
        self.assertTrue(Preferences.load(self.store.root).filmstrip)
        before = (s.start.get(), s.end.get())
        last = s.thumbnails[-1][0]
        self.assertGreater(last, 5000)
        s.film.event_generate("<Button-1>", x=s.film.winfo_width() - 2, y=20)
        self.assertEqual(s.position, last)
        self.assertEqual((s.start.get(), s.end.get()), before)
        old_key = s.tile_key
        s.zoom.set("5 sec")
        s.seek(6000)
        self.spin(lambda: bool(s.thumbnails) and s.tile_key != old_key, seconds=20)
        self.assertEqual(s.tile_key[:2], (1000, 6000))
        self.assertTrue(all(1000 <= t < 6000 for t, _ in s.thumbnails))
        active = s.tile_key
        s.show_film.set(False)
        s.toggle_film()
        self.root.update()
        self.assertFalse(s.film.winfo_ismapped())
        self.assertFalse(Preferences.load(self.store.root).filmstrip)
        self.assertIsNone(s.tile_key)
        s._tiles_ready(active, [(0, b"not a PPM")], "")
        self.assertFalse(s.thumbnails)
        self.assertFalse(s.film.find_all())
        s.close()
        self.spin(lambda: not s.winfo_exists())

    def test_phone_size_is_shared_with_quick_cut_for_the_same_vault(self):
        from dataclasses import replace

        self.jobs.remember_desktop_phone_height(1080)
        Preferences(phone=720, sensitivity=42).save(self.store.root)
        s = Studio(self.root, self.store, self.jobs, self.ident, "Example", False)
        self.spin(lambda: s.photo is not None)
        self.assertEqual(s.settings.phone, 1080)
        self.assertIn("1080p", s.render_button.cget("text"))
        with patch("clip_studio.Settings") as settings:
            settings.return_value.result = replace(s.settings, phone=720)
            s.prefs_button.invoke()
        self.assertIn("720p", s.render_button.cget("text"))
        self.assertEqual(Preferences.load(self.store.root).sensitivity, 42)
        self.assertEqual(self.jobs.desktop_phone_height(), 720)
        s.close()
        self.spin(lambda: not s.winfo_exists())
        w = VaultWindow(self.root)
        self.addCleanup(lambda: self.root.after_cancel(w.poll_task))
        w.store, w.jobs = self.store, self.jobs
        with patch("vault_gui.CutDialog") as dialog:
            dialog.return_value.result = None
            w.choose_cut(self.ident, [])
            self.assertEqual(dialog.call_args.args[3], 720)
            self.assertFalse(w.busy)

    def test_damaged_working_draft_allows_safe_version_export_and_recovery(self):
        drafts = Drafts(self.store.root, self.store.key)
        broken = drafts._path(self.ident)
        broken.write_bytes(b"damaged")
        s = Studio(self.root, self.store, self.jobs, self.ident, "Example", False)
        self.spin(lambda: s.photo is not None)
        self.assertIsNone(s.drafts)
        self.assertEqual(s.copy_menu.entrycget(2, "state"), "normal")
        s.import_all()
        parts = s.story.parts
        with patch("tkinter.messagebox.askokcancel", return_value=False) as prompt:
            s.render()
            self.assertIn("unsaved edits", prompt.call_args.args[1])
        self.assertFalse(s.closing)
        copy = self.temp / "rescue.vbedit"
        with patch("tkinter.filedialog.asksaveasfilename", return_value=str(copy)):
            s.backup()
        self.assertEqual(drafts.read_copy(self.ident, 6000, copy).parts, parts)
        self.assertEqual(broken.read_bytes(), b"damaged")
        with patch("tkinter.filedialog.askopenfilename", return_value=str(copy)), \
             patch("tkinter.messagebox.askokcancel", return_value=True):
            s.restore_copy()
        self.assertIsNotNone(s.drafts)
        self.assertEqual(drafts.load(self.ident, 6000).parts, parts)
        s.close()
        self.spin(lambda: not s.winfo_exists())
