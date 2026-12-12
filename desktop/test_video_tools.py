"""Folder selection is opt-in, scoped to video processes and reversible."""
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from media_process import TOOLS, find_suite, require_tool, select_folder, selected_folder, tool_path


class ToolsTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(select_folder, None)
        self.parent = Path(tmp.name) / "FFmpeg full"
        self.bin = self.parent / "bin"
        self.bin.mkdir(parents=True)
        self.files = {}
        for name in TOOLS:
            path = self.bin / (name + ".exe" if os.name == "nt" else name)
            path.write_bytes(b"placeholder")
            path.chmod(0o700)
            self.files[name] = path

    def test_change_and_reset_without_launching_binaries_or_editing_path(self):
        original = os.environ.get("PATH")
        with patch("media_process.subprocess.Popen") as execute, patch("media_process.shutil.which", return_value=None):
            self.assertEqual(find_suite(self.parent), self.bin)
            self.assertEqual(find_suite(self.bin), self.bin)
            self.assertIsNone(selected_folder())
            select_folder(self.parent)
            for name in TOOLS:
                self.assertEqual(require_tool(name), str(self.files[name]))
            select_folder(None)
            self.assertIsNone(tool_path("ffmpeg"))
            self.assertEqual(os.environ.get("PATH"), original)
            execute.assert_not_called()

    def test_missing_or_moved_program_never_falls_back_to_another_folder(self):
        select_folder(self.bin)
        with self.assertRaises(ValueError):
            select_folder(self.parent.parent)
        self.assertEqual(selected_folder(), self.bin)
        self.files["ffprobe"].unlink()
        with self.assertRaises(ValueError):
            find_suite(self.parent)
        with self.assertRaises(FileNotFoundError):
            require_tool("ffprobe")
        with self.assertRaises(ValueError):
            tool_path("../other")

    def test_locked_setup_apply_cancel_and_reset(self):
        try:
            import tkinter as tk
            from vault_gui import VaultWindow
        except ImportError:
            self.skipTest("Tk required")
        try:
            root = tk.Tk()
        except tk.TclError:
            self.skipTest("No display attached")
        self.addCleanup(root.destroy)
        with patch("media_process.shutil.which", return_value=None), patch("vault_gui.ToolPicker") as picker:
            window = VaultWindow(root)
            self.addCleanup(lambda: root.after_cancel(window.poll_task))
            self.assertEqual(window.video_tools.cget("text"), "Set up video tools...")
            picker.return_value.result = self.bin
            window.video_tools.invoke()
            self.assertEqual(selected_folder(), self.bin)
            self.assertEqual(window.video_tools.cget("text"), "Video tools...")
            picker.return_value.result = None
            window.video_tools.invoke()
            self.assertEqual(selected_folder(), self.bin)
            window.server = object()
            window.controls()
            self.assertIn("disabled", window.video_tools.state())
            window.server = None
            window.controls()
            picker.return_value.result = ""
            window.video_tools.invoke()
            self.assertIsNone(selected_folder())
            self.assertIsNone(window.store)
