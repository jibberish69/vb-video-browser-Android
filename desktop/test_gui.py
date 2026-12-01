import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from pcvault_crypto import seal_container
from pcvault_jobs import CutJobs
from pcvault_storage import VaultStore

try:
    from vault_gui import VaultWindow, catalog, filter_catalog, parse_time
except ImportError as exc:
    if exc.name not in ("tkinter", "_tkinter"):
        raise
    VaultWindow = None


@unittest.skipUnless(VaultWindow, "Tk is optional on headless systems")
class GuiTests(unittest.TestCase):
    def test_catalog_includes_imports_registered_sources_and_finished_masters(self):
        key = bytes(range(32))
        with tempfile.TemporaryDirectory() as tmp:
            store = VaultStore(tmp, key)
            jobs = CutJobs(Path(tmp) / "edits", key)
            normal = Path(tmp) / "Family.mp4"
            normal.write_bytes(b"ordinary PC video")
            source_id = jobs.register(normal)
            ids = []
            for name in ("Original.mp4", "Master.mp4"):
                incoming = Path(tmp) / "incoming.vbv"
                with incoming.open("wb") as dest:
                    seal_container(key, {"name": name}, io.BytesIO(b"secret"), dest)
                ids.append(store.import_file(incoming))
            job = jobs.results / ("a" * 32)
            job.mkdir()
            (job / "master-id").write_text(ids[1], encoding="ascii")
            rows = catalog(store, jobs, {})
            self.assertEqual(("PC master", "Master.mp4", ids[1]), rows[0])
            self.assertIn(("PC source", "Family.mp4", source_id), rows)
            self.assertIn(("Vault video", "Original.mp4", ids[0]), rows)
            self.assertFalse(any(p.suffix == ".mp4" for p in store.objects.iterdir()))

    def test_clock_times_preserve_milliseconds_and_reject_invalid_fields(self):
        for time, value in (("0", 0), ("12.009", 12009), ("3:02.25", 182250), ("1:00:02.1", 3602100)):
            self.assertEqual(parse_time(time), value)
        for time in ("", "-1", "nan", "2:60", "0:60:00", "1.9999", "1::2"):
            with self.subTest(time=time), self.assertRaises(ValueError):
                parse_time(time)

    def test_search_combines_words_and_partial_id_with_type(self):
        rows = [("Vault video", "Beach day", "abc123"), ("PC source", "Beach day", "abcd12")]
        self.assertEqual(filter_catalog(rows, "DAY BeAch abc", "PC source"), [rows[1]])
        self.assertEqual(filter_catalog(rows, "123", "All types"), [rows[0]])
        self.assertEqual(filter_catalog(rows, "beach", "PC master"), [])

    def test_cut_renders_selected_range_and_selects_master(self):
        window = MagicMock()
        window.selected.return_value = ("PC source", "source-id")
        with tempfile.TemporaryDirectory() as tmp, patch("vault_gui.CutDialog") as dialog:
            dialog.return_value.result = (1100, 2400)
            result = Path(tmp) / "android.vbv"
            (result.parent / "master-id").write_text("finished-master", encoding="ascii")
            window.jobs.run.return_value = result
            VaultWindow.make_cut(window)
            _, action, done = window.task.call_args.args
            done(action())
            store, source, job, start, end = window.jobs.run.call_args.args
            self.assertEqual((store, source, start, end), (window.store, "source-id", 1100, 2400))
            self.assertRegex(job, r"^[0-9a-f]{32}$")
            window.refresh.assert_called_once_with(focus="finished-master")

    def test_export_master_requires_explicit_plaintext_approval(self):
        window = MagicMock()
        window.selected.return_value = ("PC master", "a" * 32)
        with patch("vault_gui.filedialog.asksaveasfilename", return_value="Example.mp4"), \
             patch("vault_gui.messagebox.askokcancel", return_value=False):
            VaultWindow.export_master(window)
        window.task.assert_not_called()
        with patch("vault_gui.filedialog.asksaveasfilename", return_value="Example.mp4"), \
             patch("vault_gui.messagebox.askokcancel", return_value=True), \
             patch("vault_gui.extract_mp4") as extract:
            VaultWindow.export_master(window)
            window.task.call_args.args[1]()
            extract.assert_called_once_with(window.store, "a" * 32, Path("Example.mp4"))
