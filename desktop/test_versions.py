import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from media_process import process_options
from pcvault_story import Drafts, Story, Part


class BackupTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.orig = "a" * 32
        self.store = Drafts(self.root, os.urandom(32))
        self.story = Story(1000, (Part(500, 700, "My private shot", 3), Part(20, 100)))
        self.target = self.root / "version.vbedit"

    def test_private_backup_does_not_replace_a_previous_or_working_version(self):
        self.store.save(self.orig, Story(1000))
        self.store.backup(self.orig, self.story, self.target)
        self.assertEqual(self.store.load(self.orig, 1000).parts, ())
        before = self.target.read_bytes()
        self.assertNotIn(b"My private shot", before)
        self.assertNotIn(self.orig.encode(), before)
        with self.assertRaises(FileExistsError):
            self.store.backup(self.orig, Story(1000), self.target)
        self.assertEqual(before, self.target.read_bytes())
        copy = self.store.read_copy(self.orig, 1000, self.target)
        self.assertEqual(copy.parts, self.story.parts)

    def test_wrong_key_source_duration_or_corrupt_backup_never_replaces_story(self):
        self.store.backup(self.orig, self.story, self.target)
        other_store = Drafts(self.root / "other", os.urandom(32))
        for store, ident, ms in ((other_store, self.orig, 1000), (self.store, "b"*32, 1000),
                                 (self.store, self.orig, 999)):
            with self.assertRaises(ValueError):
                store.read_copy(ident, ms, self.target)
        self.target.write_bytes(self.target.read_bytes()[:-3])
        with self.assertRaises(ValueError):
            self.store.read_copy(self.orig, 1000, self.target)

    def test_verification_failure_never_publishes_partial_file(self):
        with patch.object(self.store, "_decode", side_effect=ValueError("Damaged")):
            with self.assertRaises(ValueError):
                self.store.backup(self.orig, self.story, self.target)
        self.assertFalse(self.target.exists())
        self.assertEqual(list(self.root.glob(".vb-export-*")), [])

    def test_media_tools_do_not_inherit_report_or_proxy_settings(self):
        with patch.dict(os.environ, {"ffreport": "file=example", "HTTPS_PROXY": "other",
                                     "ALL_PROXY": "other", "no_proxy": "not-local"}):
            env = process_options()["env"]
            self.assertEqual(env["no_proxy"], "127.0.0.1")
            for k in ("ffreport", "HTTPS_PROXY", "ALL_PROXY"):
                self.assertNotIn(k, env)
