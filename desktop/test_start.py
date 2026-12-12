import contextlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import vault_start as start


class LauncherTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.here = Path(folder.name) / "a folder with spaces"
        self.here.mkdir()
        self.runtime = self.here / ".vb-runtime"
        self.enterContext(patch.multiple(start, HERE=self.here, RUNTIME=self.runtime))
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.run = self.enterContext(patch.object(start.subprocess, "run"))

    def test_policy_matches_distribution(self):
        expected = Path(__file__).with_name("requirements.txt").read_text().strip()
        self.assertEqual(start.REQUIREMENT, expected)
        import cryptography
        for version, ok in (("43.0.1", False), ("44.0.0", True), ("50.9.9", True), ("51.0.0", False)):
            with patch.object(cryptography, "__version__", version):
                self.assertEqual(start.crypto_ready(), ok)

    def test_no_implicit_install(self):
        for reply in ("", "n", "no", "not sure"):
            with patch("builtins.input", return_value=reply):
                self.assertEqual(start.install_and_restart(), 1)
        with patch("builtins.input", side_effect=EOFError):
            self.assertEqual(start.install_and_restart(), 1)
        self.run.assert_not_called()
        self.assertFalse(self.runtime.exists())

    def test_consent_creates_environment_and_uses_only_local_pip(self):
        python = self.runtime / ("Scripts/python.exe" if os.name == "nt" else "bin/python")

        def fake_run(cmd, **kwargs):
            if "venv" in cmd:
                python.parent.mkdir(parents=True)
                python.touch()
                (self.runtime / "pyvenv.cfg").touch()
            return subprocess.CompletedProcess(cmd, 0)

        self.run.side_effect = fake_run
        with patch("builtins.input", return_value="YES"):
            self.assertEqual(start.install_and_restart(), 0)
        create, install, restart = [call.args[0] for call in self.run.call_args_list]
        self.assertEqual(create, [sys.executable, "-I", "-m", "venv", str(self.runtime)])
        self.assertEqual(install[0], str(python))
        self.assertIn("--require-virtualenv", install)
        self.assertIn(start.REQUIREMENT, install)
        self.assertEqual(restart, [str(python), "-I", str(self.here / "vault_start.py"), "--after-install"])

    def test_incomplete_environment_and_failed_retry_stop_before_install(self):
        self.runtime.mkdir()
        with patch("builtins.input", return_value="y"):
            self.assertEqual(start.install_and_restart(), 1)
        with patch.object(sys, "argv", ["vault_start.py", "--after-install"]), patch("builtins.input") as ask:
            self.assertEqual(start.install_and_restart(), 1)
            ask.assert_not_called()
        self.run.assert_not_called()

    def test_reports_setup_failure(self):
        self.run.side_effect = subprocess.CalledProcessError(1, ["venv"])
        with patch("builtins.input", return_value="yes"):
            self.assertEqual(start.install_and_restart(), 1)
        self.assertIn("Setup failed", self.output.getvalue())

    def test_media_tools_are_optional_and_local_bin_wins(self):
        local = self.here / "ffmpeg" / "bin"
        local.mkdir(parents=True)
        with patch.dict(os.environ, {"PATH": "fallback"}), patch.object(start.shutil, "which", side_effect=lambda name: name if name != "ffplay" else None):
            start.configure_media()
            self.assertEqual(os.environ["PATH"].split(os.pathsep), [str(local), "fallback"])
            self.assertIn("Missing video tools: ffplay", self.output.getvalue())
        self.run.assert_not_called()

    def test_working_environment_launches_without_prompts_or_dependency_changes(self):
        try:
            import tkinter
        except ImportError:
            self.skipTest("Tkinter is unavailable")
        with patch.object(sys, "path", sys.path.copy()), patch.object(start.runpy, "run_path") as launch, \
             patch.object(start, "configure_media") as media, patch("builtins.input") as ask, \
             patch.object(start, "crypto_ready", return_value=True):
            self.assertEqual(start.main(), 0)
            media.assert_called_once_with()
            launch.assert_called_once_with(str(self.here / "vault_gui.py"), run_name="__main__")
            ask.assert_not_called()
            self.run.assert_not_called()

    def test_missing_tk_shows_repair_steps_before_setup(self):
        with patch.dict(sys.modules, {"tkinter": None}), patch("builtins.input") as ask:
            self.assertEqual(start.main(), 1)
            ask.assert_not_called()
            self.run.assert_not_called()
            self.assertIn(start.TK_HELP, self.output.getvalue())
