#!/usr/bin/env python3
"""Independent unittest coverage for the alpha-v1 fixture and read-only mapper."""

import contextlib
import hashlib
import io
import json
import shutil
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import generate_fixture  # noqa: E402
import verify_alpha_v1 as verifier  # noqa: E402

DATABASE = "alpha-v1.sqlite"
SCHEMA = "schema.sql"
SEED = "seed.json"
MANIFEST = "manifest.json"
SOURCE_FILES = (DATABASE, SCHEMA, SEED, MANIFEST)
ACTIVE_ID = "synthetic-active"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def file_hash(path):
    return sha256(path.read_bytes())


class AlphaV1FixtureTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="notecore-alpha-v1-test-")
        self.root = Path(self.temporary.name)
        for name in SOURCE_FILES:
            shutil.copyfile(HERE / name, self.root / name)
        self.database = self.root / DATABASE
        self.manifest = self.root / MANIFEST

    def tearDown(self):
        self.temporary.cleanup()

    def _connect(self):
        return sqlite3.connect(str(self.database))

    def _checkpoint(self, table, note_id):
        connection = self._connect()
        try:
            row = connection.execute(
                f"SELECT checkpoint FROM {table} WHERE id = ?", (note_id,)
            ).fetchone()
        finally:
            connection.close()
        self.assertIsNotNone(row)
        return row[0]

    def _set_checkpoint(self, table, note_id, checkpoint):
        connection = self._connect()
        try:
            connection.execute(
                f"UPDATE {table} SET checkpoint = ? WHERE id = ?",
                (checkpoint, note_id),
            )
            connection.commit()
        finally:
            connection.close()

    def _set_user_version(self, version):
        connection = self._connect()
        try:
            connection.execute(f"PRAGMA user_version = {int(version)}")
            connection.commit()
        finally:
            connection.close()

    def _set_document_title(self, note_id, title):
        connection = self._connect()
        try:
            connection.execute(
                "UPDATE note_document SET title = ? WHERE id = ?",
                (title, note_id),
            )
            connection.commit()
        finally:
            connection.close()

    def _repin_mutated_database(self):
        manifest = json.loads(self.manifest.read_text(encoding="utf-8"))
        data = self.database.read_bytes()
        manifest["files"]["database"]["bytes"] = len(data)
        manifest["files"]["database"]["sha256"] = sha256(data)
        self.manifest.write_text(
            json.dumps(manifest, sort_keys=True, indent=2) + "\n",
            encoding="utf-8",
        )

    def _verify_copy(self):
        return verifier.verify_fixture(self.root)

    def _assert_rejected(self, code):
        with self.assertRaises(verifier.VerificationError) as caught:
            self._verify_copy()
        self.assertEqual(caught.exception.code, code)
        return caught.exception

    def test_user_version_zero_and_two_are_rejected(self):
        for version in (0, 2):
            with self.subTest(version=version):
                self._set_user_version(version)
                self._repin_mutated_database()
                error = self._assert_rejected("user_version_mismatch")
                self.assertEqual(error.details["expected"], 1)
                self.assertEqual(error.details["actual"], version)

    def test_current_checkpoint_corruption_is_rejected_without_backup_substitution(self):
        expected_current = self._checkpoint("note_document", ACTIVE_ID)
        unchanged_backup = self._checkpoint("note_backup", ACTIVE_ID)
        self.assertNotEqual(expected_current, unchanged_backup)

        # Replace current with the valid backup bytes: choosing the other
        # generation must never satisfy the expected current-generation hash.
        self._set_checkpoint("note_document", ACTIVE_ID, unchanged_backup)
        self._repin_mutated_database()
        error = self._assert_rejected("checkpoint_mismatch")

        self.assertEqual(error.details["table"], "note_document")
        self.assertEqual(error.details["generation"], "current")
        self.assertEqual(error.details["id"], ACTIVE_ID)
        self.assertEqual(
            error.details["expected_sha256"], sha256(expected_current)
        )
        self.assertEqual(
            error.details["actual_sha256"], sha256(unchanged_backup)
        )
        self.assertEqual(
            self._checkpoint("note_backup", ACTIVE_ID), unchanged_backup
        )

    def test_backup_checkpoint_corruption_is_rejected_without_current_substitution(self):
        unchanged_current = self._checkpoint("note_document", ACTIVE_ID)
        expected_backup = self._checkpoint("note_backup", ACTIVE_ID)
        self.assertNotEqual(unchanged_current, expected_backup)

        self._set_checkpoint("note_backup", ACTIVE_ID, unchanged_current)
        self._repin_mutated_database()
        error = self._assert_rejected("checkpoint_mismatch")

        self.assertEqual(error.details["table"], "note_backup")
        self.assertEqual(error.details["generation"], "backup")
        self.assertEqual(error.details["id"], ACTIVE_ID)
        self.assertEqual(error.details["expected_sha256"], sha256(expected_backup))
        self.assertEqual(
            error.details["actual_sha256"], sha256(unchanged_current)
        )
        self.assertEqual(
            self._checkpoint("note_document", ACTIVE_ID), unchanged_current
        )

    def test_repeated_read_only_mapping_is_deterministic_and_sources_stay_fixed(self):
        before = {name: file_hash(HERE / name) for name in SOURCE_FILES}
        first = verifier.verify_fixture(HERE)
        second = verifier.verify_fixture(HERE)

        self.assertEqual(first, second)
        self.assertEqual(
            json.dumps(first, sort_keys=True),
            json.dumps(second, sort_keys=True),
        )
        self.assertTrue(first["source_unchanged"])
        self.assertFalse(first["canonical_codec_verified"])
        self.assertFalse(first["migration_executed"])
        self.assertNotIn(str(HERE), json.dumps(first))
        self.assertEqual(
            before, {name: file_hash(HERE / name) for name in SOURCE_FILES}
        )
        for suffix in ("-wal", "-shm", "-journal"):
            self.assertFalse((HERE / (DATABASE + suffix)).exists())

        with contextlib.closing(verifier.open_read_only(HERE / DATABASE)) as connection:
            self.assertEqual(
                connection.execute("PRAGMA query_only").fetchone()[0], 1
            )
            with self.assertRaises(sqlite3.OperationalError):
                connection.execute("PRAGMA user_version = 2")

        self.assertEqual(
            before, {name: file_hash(HERE / name) for name in SOURCE_FILES}
        )

    def test_backup_only_orphan_and_current_only_are_preserved(self):
        report = verifier.verify_fixture(HERE)
        mappings = {row["id"]: row for row in report["generations"]}

        self.assertEqual(
            report["counts"],
            {
                "document_rows": 5,
                "backup_rows": 5,
                "unique_ids": 6,
                "paired": 4,
                "current_only": 1,
                "backup_only": 1,
            },
        )
        orphan = mappings["synthetic-backup-only-orphan"]
        self.assertEqual(orphan["state"], "backup-only")
        self.assertIsNone(orphan["current"])
        self.assertEqual(orphan["backup"]["revision"], 9)
        self.assertEqual(orphan["backup"]["backed_up_at"], 1700000060000)

        legacy = mappings["synthetic-legacy"]
        self.assertEqual(legacy["state"], "current-only")
        self.assertIsNone(legacy["backup"])
        self.assertEqual(legacy["current"]["origin"], "legacy-ncp")

        # Independent set union over two scalar queries, deliberately not a
        # SQL INNER JOIN, confirms the orphan is present in both source tables.
        uri = (HERE / DATABASE).resolve().as_uri() + "?mode=ro"
        connection = sqlite3.connect(uri, uri=True)
        try:
            document_ids = {
                row[0] for row in connection.execute("SELECT id FROM note_document")
            }
            backup_ids = {
                row[0] for row in connection.execute("SELECT id FROM note_backup")
            }
        finally:
            connection.close()
        self.assertIn(orphan["id"], backup_ids - document_ids)
        self.assertEqual(document_ids | backup_ids, set(mappings))

    def test_soft_delete_and_restored_position_use_current_generation(self):
        uri = (HERE / DATABASE).resolve().as_uri() + "?mode=ro"
        connection = sqlite3.connect(uri, uri=True)
        connection.row_factory = sqlite3.Row
        try:
            trashed = connection.execute(
                "SELECT revision, modified_at, deleted_at FROM note_document "
                "WHERE id = 'synthetic-trashed'"
            ).fetchone()
            self.assertEqual(trashed["revision"], 4)
            self.assertEqual(trashed["modified_at"], 1700000200000)
            self.assertEqual(trashed["deleted_at"], 1700000250000)
            self.assertGreater(trashed["deleted_at"], trashed["modified_at"])

            restored = connection.execute(
                "SELECT revision, modified_at, deleted_at FROM note_document "
                "WHERE id = 'synthetic-restored'"
            ).fetchone()
            previous = connection.execute(
                "SELECT revision, modified_at FROM note_backup "
                "WHERE id = 'synthetic-restored'"
            ).fetchone()
            self.assertEqual(restored["revision"], 1)
            self.assertIsNone(restored["deleted_at"])
            self.assertEqual(restored["modified_at"], 1700000600000)
            self.assertEqual(previous["revision"], 8)
            self.assertEqual(previous["modified_at"], 1700000300000)
            self.assertGreater(restored["modified_at"], previous["modified_at"])

            active_order = [
                row[0]
                for row in connection.execute(
                    "SELECT id FROM note_document WHERE deleted_at IS NULL "
                    "ORDER BY modified_at DESC"
                )
            ]
            trash_order = [
                row[0]
                for row in connection.execute(
                    "SELECT id FROM note_document WHERE deleted_at IS NOT NULL "
                    "ORDER BY modified_at DESC"
                )
            ]
        finally:
            connection.close()

        self.assertEqual(
            active_order,
            [
                "synthetic-restored",
                "synthetic-same-revision",
                "synthetic-legacy",
                "synthetic-active",
            ],
        )
        self.assertEqual(trash_order, ["synthetic-trashed"])
        self.assertNotIn("synthetic-backup-only-orphan", active_order)
        self.assertNotIn("synthetic-backup-only-orphan", trash_order)

    def test_same_revision_still_has_distinct_generation_checkpoints(self):
        report = verifier.verify_fixture(HERE)
        mapping = next(
            row
            for row in report["generations"]
            if row["id"] == "synthetic-same-revision"
        )
        self.assertEqual(mapping["current"]["revision"], 5)
        self.assertEqual(mapping["backup"]["revision"], 5)
        self.assertNotEqual(
            mapping["current"]["checkpoint_sha256"],
            mapping["backup"]["checkpoint_sha256"],
        )

    def test_preexisting_sqlite_sidecars_are_rejected(self):
        for suffix in ("-wal", "-shm", "-journal"):
            with self.subTest(suffix=suffix):
                sidecar = self.root / (DATABASE + suffix)
                sidecar.write_bytes(b"")
                try:
                    error = self._assert_rejected("unexpected_sqlite_sidecar")
                    self.assertEqual(error.details["files"], [DATABASE + suffix])
                finally:
                    sidecar.unlink()

    def test_binary_metadata_and_mixed_ids_produce_structured_rejections(self):
        mixed_ids = verifier._sorted_id_diagnostics({b"\x00\xff", "synthetic-z"})
        self.assertEqual(len(mixed_ids), 2)
        self.assertTrue(all(isinstance(note_id, str) for note_id in mixed_ids))

        binary_title = b"\x00\xff unexpected SQLite title"
        self._set_document_title(ACTIVE_ID, binary_title)
        self._repin_mutated_database()
        error = self._assert_rejected("row_metadata_mismatch")
        self.assertEqual(error.details["actual"], binary_title)

        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            verifier._print_json(
                {
                    "status": "rejected",
                    "error": {"details": error.details},
                }
            )
        payload = json.loads(output.getvalue())
        actual = payload["error"]["details"]["actual"]
        self.assertEqual(actual["type"], "bytes")
        self.assertEqual(actual["bytes"], len(binary_title))
        self.assertEqual(actual["sha256"], sha256(binary_title))

    def test_generator_refuses_overwrite_and_can_logically_rebuild(self):
        before = file_hash(self.database)
        with self.assertRaises(generate_fixture.GenerationError):
            generate_fixture.generate_database(
                HERE / SCHEMA, HERE / SEED, self.database
            )
        self.assertEqual(file_hash(self.database), before)

        # Rebuild only the disposable temp copy, then pin its new DB bytes in
        # the temp manifest. Cross-SQLite binary identity is not required.
        self.database.unlink()
        summary = generate_fixture.generate_database(
            HERE / SCHEMA, HERE / SEED, self.database
        )
        self.assertEqual(summary["document_rows"], 5)
        self.assertEqual(summary["backup_rows"], 5)
        self._repin_mutated_database()
        report = self._verify_copy()
        self.assertEqual(report["status"], "ok")
        self.assertEqual(report["database"]["sha256"], summary["database_sha256"])
        self.assertEqual(report["counts"]["unique_ids"], 6)


if __name__ == "__main__":
    unittest.main()
