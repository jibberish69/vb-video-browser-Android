import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from pcvault_story import Drafts, Part, Story


class HistoryTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = os.urandom(32)
        self.ident = "a" * 32
        self.drafts = Drafts(self.root, self.key)
        self.active = self.drafts.folder / (self.ident + ".vbedit")
        self.versions = self.root / "draft-history" / self.ident

    @staticmethod
    def edit(n):
        return Story(5000, [Part(n, 4000, f"Family scene {n}", 2)])

    def save(self, *indices):
        for n in indices:
            self.drafts.save(self.ident, self.edit(n))

    def history(self):
        return [story.parts[0].start for _, story in self.drafts.history(self.ident, 5000)]

    def test_retains_five_previous_distinct_edits_across_restarts(self):
        self.assertEqual(self.history(), [])
        for n in range(10):
            self.save(n, n)
            saved = 1_750_000_000 + n * 10
            os.utime(self.active, (saved, saved))
        self.drafts = Drafts(self.root, self.key)
        self.assertEqual(self.history(), [8, 7, 6, 5, 4])
        dates = [when for when, _ in self.drafts.history(self.ident, 5000)]
        self.assertTrue(all(type(when) is float for when in dates))
        self.assertEqual(dates, [1_750_000_000 + n * 10 for n in range(8, 3, -1)])
        self.assertEqual(len(list(self.versions.glob("*.vbedit"))), 5)
        for file in self.root.rglob("*"):
            if file.is_file():
                self.assertNotIn(b"Family scene", file.read_bytes())
                self.assertNotIn(b"durationMs", file.read_bytes())

    def test_restoring_or_repeating_edits_never_duplicates_an_entry(self):
        self.save(1, 2, 3, 1, 2, 2, 2)
        self.assertEqual(self.history(), [1, 3])
        self.assertEqual(len(list(self.versions.glob("*.vbedit"))), 2)
        saved = self.drafts.history(self.ident, 5000)[1][1]
        self.drafts.recover(self.ident, saved)
        self.assertEqual(self.drafts.load(self.ident, 5000).parts, self.edit(3).parts)
        self.assertEqual(self.history(), [2, 1])
        self.assertFalse(list(self.versions.glob("*.damaged")))

    def test_bad_or_misplaced_versions_are_neither_used_nor_pruned(self):
        self.save(1, 2, 3, 4, 5)
        other = "b" * 32
        versions = sorted(self.versions.glob("*.vbedit"))
        self.drafts.save(other, self.edit(50))
        versions[0].write_bytes((self.drafts.folder / (other + ".vbedit")).read_bytes())
        versions[1].write_bytes(versions[1].read_bytes()[:-1])
        versions[2].write_bytes(self.drafts._encode(self.ident, Story(4500)))
        preserve = {p: p.read_bytes() for p in versions[:3]}
        self.assertEqual(self.history(), [4])
        self.assertEqual(Drafts(self.root, bytes(32)).history(self.ident, 5000), [])
        self.save(*range(6, 14))
        self.assertEqual(self.history(), [12, 11, 10, 9, 8])
        for path, blob in preserve.items():
            self.assertEqual(path.read_bytes(), blob)

    def test_replacement_failure_and_retry_preserve_all_five_versions(self):
        self.save(*range(6))
        before = self.active.read_bytes()
        with patch("pcvault_jobs.os.replace", side_effect=OSError("full")):
            for _ in range(3):
                with self.assertRaises(OSError):
                    self.save(6)
                self.assertEqual(self.active.read_bytes(), before)
                self.assertEqual(self.history(), [4, 3, 2, 1, 0])
        self.assertEqual(len(list(self.versions.glob("*.vbedit"))), 6)
        self.save(6)
        self.assertEqual(self.history(), [5, 4, 3, 2, 1])
        self.assertEqual(len(list(self.versions.glob("*.vbedit"))), 5)

    def test_archival_failure_and_concurrent_save_leave_current_untouched(self):
        self.save(1)
        before = self.active.read_bytes()
        with patch("pcvault_story._new_output", side_effect=OSError("full")), self.assertRaises(OSError):
            self.save(2)
        with self.drafts._writer(self.ident), self.assertRaises(ValueError):
            Drafts(self.root, self.key).save(self.ident, self.edit(3))
        self.assertEqual(self.active.read_bytes(), before)
        self.assertEqual(self.history(), [])

    def test_locked_old_version_does_not_fail_committed_save_and_retries(self):
        self.save(*range(6))
        self.assertFalse(self.drafts.cleanup_pending)
        oldest = min(self.versions.glob("*.vbedit"))
        unlink = Path.unlink

        def locked(path, *args, **kwargs):
            if path == oldest:
                raise PermissionError("sharing violation")
            return unlink(path, *args, **kwargs)

        with patch.object(Path, "unlink", locked):
            self.save(6)
        self.assertTrue(self.drafts.cleanup_pending)
        self.assertTrue(oldest.exists())
        self.assertEqual(self.drafts.load(self.ident, 5000).parts, self.edit(6).parts)
        self.assertEqual(self.history(), [5, 4, 3, 2, 1])
        self.save(6)
        self.assertFalse(self.drafts.cleanup_pending)
        self.assertFalse(oldest.exists())
        self.assertEqual(self.history(), [5, 4, 3, 2, 1])

    def test_cleanup_sync_failure_is_nonfatal_after_recovery_only(self):
        self.save(1, 2, 3)
        self.active.write_bytes(b"damaged")
        saved = self.drafts.history(self.ident, 5000)[0][1]
        with patch("pcvault_story._sync_directory", side_effect=OSError("quarantine sync failed")), \
                self.assertRaises(OSError):
            self.drafts.recover(self.ident, saved)
        self.assertEqual(self.active.read_bytes(), b"damaged")
        # Quarantine succeeds, then syncing the removal of a duplicate fails.
        with patch("pcvault_story._sync_directory", side_effect=[None, OSError("cleanup sync failed")]):
            self.drafts.recover(self.ident, saved)
        self.assertTrue(self.drafts.cleanup_pending)
        self.assertEqual(self.drafts.load(self.ident, 5000).parts, saved.parts)
        self.assertEqual(self.history(), [1])
        with patch("pcvault_story._sync_directory") as sync:
            self.save(2)
        sync.assert_called_once_with(self.versions)
        self.assertFalse(self.drafts.cleanup_pending)

    def test_damaged_file_is_preserved_in_full_only_on_explicit_recovery(self):
        self.save(1, 2, 3)
        damaged = self.active.read_bytes() + os.urandom(80_000)
        self.active.write_bytes(damaged)
        with self.assertRaises(ValueError):
            self.save(4)
        self.assertEqual(self.active.read_bytes(), damaged)
        self.assertFalse(list(self.versions.glob("*.damaged")))
        recovered = self.drafts.history(self.ident, 5000)[0][1]
        with patch("pcvault_story._new_output", side_effect=OSError("full")), self.assertRaises(OSError):
            self.drafts.recover(self.ident, recovered)
        self.assertEqual(self.active.read_bytes(), damaged)
        self.drafts.recover(self.ident, recovered)
        self.assertEqual(self.drafts.load(self.ident, 5000).parts, self.edit(2).parts)
        quarantined, = self.versions.glob("*.damaged")
        self.assertRegex(quarantined.name, r"^[a-f0-9]{32}\.damaged$")
        self.assertEqual(quarantined.read_bytes(), damaged)
        self.assertEqual(self.history(), [1])
        self.save(*range(10, 19))
        self.assertEqual(quarantined.read_bytes(), damaged)

    def test_external_backup_recovery_rechecks_authentication_and_edits(self):
        self.save(1)
        self.active.write_bytes(b"")
        export = self.root / "copy.vbedit"
        self.drafts.backup(self.ident, self.edit(6), export)
        snapshot = self.drafts.read_copy(self.ident, 5000, export)
        with self.assertRaises(ValueError):
            self.drafts.recover("b" * 32, snapshot)
        with self.assertRaises(ValueError):
            Drafts(self.root, bytes(32)).recover(self.ident, snapshot)
        with self.assertRaises(ValueError):
            self.drafts.recover(self.ident, self.edit(8))
        snapshot.clear()
        with self.assertRaises(ValueError):
            self.drafts.recover(self.ident, snapshot)
        self.assertEqual(self.active.read_bytes(), b"")
        snapshot.undo()
        self.drafts.recover(self.ident, snapshot)
        self.assertEqual(self.drafts.load(self.ident, 5000).parts, self.edit(6).parts)

    def test_authenticated_duration_mismatch_cannot_overwrite_existing_story(self):
        self.save(1)
        before = self.active.read_bytes()
        other = Story(5001)
        target = self.root / "older.vbedit"
        self.drafts.backup(self.ident, other, target)
        with self.assertRaises(ValueError):
            self.drafts.save(self.ident, other)
        with self.assertRaises(ValueError):
            self.drafts.recover(self.ident, self.drafts.read_copy(self.ident, 5001, target))
        self.assertEqual(self.active.read_bytes(), before)
        self.assertFalse(list(self.versions.glob("*.damaged")))

    def test_history_rejects_traversal_and_linked_storage(self):
        for ident in ("../other", "", None):
            with self.assertRaises(ValueError):
                self.drafts.history(ident, 5000)
        other = self.root / "elsewhere"
        other.mkdir()
        try:
            self.versions.parent.symlink_to(other, target_is_directory=True)
        except OSError:
            self.skipTest("Local symlinks unavailable")
        with self.assertRaises(ValueError):
            self.save(1)
        with self.assertRaises(ValueError):
            self.history()
        self.assertFalse(list(other.iterdir()))


if __name__ == "__main__":
    unittest.main()
