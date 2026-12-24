import hashlib
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from verify_b03_api26 import (check_legacy_open, check_retry, crash_summary, database_summary,
                              input_method_shown, legacy_open_summary, legacy_path, retry_summary, storage_summary)


class B03Test(unittest.TestCase):
    def test_corruption_requires_two_refusals_and_original_preservation(self):
        case = 'sqlite_corrupt_open'
        status = 'INSTRUMENTATION_RESULT: sqlite_corrupt_open_status=passed\r\n'
        code = 'INSTRUMENTATION_CODE: -1\r\n'
        payload = 'INSTRUMENTATION_RESULT: sqlite_corrupt_open=generations=2 refused=2 original_preserved=true\r\n'
        result = status + payload + code
        self.assertTrue(storage_summary(case, result)['original_preserved'])
        for bad in (status + code, payload + code, status + payload, result + code, result + status,
                    result + payload, result.replace('true', 'false'), result.replace('refused=2', 'refused=1'),
                    result.replace('-1', '0'), 'log: ' + result):
            with self.subTest(output=bad), self.assertRaises(ValueError):
                storage_summary(case, bad)

    def test_large_blob_requires_full_size_and_both_generations(self):
        def summary(**changes):
            values = dict(api=26, bytes=17825792, max_heap_bytes=50331648, first_reopen=True,
                          second_save_reopen=True, previous_restore=True, swapped_backup_verified=True,
                          private_note='excluded')
            values.update(changes)
            return storage_summary('sqlite_large_blob', 'INSTRUMENTATION_RESULT: sqlite_large_blob='
                                   + json.dumps(values) + '\nINSTRUMENTATION_RESULT: sqlite_large_blob_status=passed'
                                   + '\nINSTRUMENTATION_CODE: -1')
        self.assertNotIn('private_note', summary())
        for bad in (dict(api=25), dict(bytes=17825791), dict(max_heap_bytes=True), dict(first_reopen=1),
                    dict(second_save_reopen=False), dict(previous_restore=None), dict(swapped_backup_verified=False)):
            with self.subTest(changes=bad), self.assertRaises(ValueError):
                summary(**bad)

    def test_fixture_filename_matches_notebook(self):
        self.assertEqual(legacy_path(), 'files/preview-notes/19efdae2-e14b-44a7-a024-ecd87bf11476.ncp')

    def test_instrumentation_requires_one_exact_result_and_code(self):
        marker = 'INSTRUMENTATION_RESULT: sqlite_full_retry_status=passed\r\n'
        code = 'INSTRUMENTATION_CODE: -1\r\n'
        check_retry(marker + code)
        for result in (marker, code, marker + marker + code, marker + code + code,
                       marker + code.replace('-1', '0'), marker.replace('passed', 'failed') + code,
                       'log: ' + marker + code):
            with self.subTest(result=result), self.assertRaises(ValueError):
                check_retry(result)

    def test_retry_metrics_require_ack_progress_and_omit_unrecognized_values(self):
        prefix = 'INSTRUMENTATION_RESULT: sqlite_full_retry='
        data = dict(api=26, maxPages=8, ackAfterFailure=1, retryAck=2, sqliteFullControl=True,
                    retained=True, firstConnectionClosed=True, reopened=True, title='private')
        self.assertNotIn('title', retry_summary(prefix + json.dumps(data)))
        for update in [dict(api=27), dict(retryAck=1), dict(retained=False)]:
            with self.assertRaises(ValueError):
                retry_summary(prefix + json.dumps({**data, **update}))

    def test_legacy_open_requires_one_exact_status_and_code(self):
        marker = 'INSTRUMENTATION_RESULT: legacy_ncp_migration_status=passed\r\n'
        code = 'INSTRUMENTATION_CODE: -1\r\n'
        check_legacy_open(marker + code)
        for result in (marker, code, marker + marker + code, marker + code + code,
                       marker + code.replace('-1', '0'), marker.replace('passed', 'failed') + code,
                       'log: ' + marker + code):
            with self.subTest(result=result), self.assertRaises(ValueError):
                check_legacy_open(result)

    def test_legacy_open_metrics_require_exact_fixture_and_omit_unrecognized_values(self):
        prefix = 'INSTRUMENTATION_RESULT: legacy_ncp_migration='
        flags = ('catalog_before_migration', 'source_bytes_preserved', 'checkpoint_bytes_exact',
                 'origin_legacy_ncp', 'reopened_without_ncp', 'deleted_at_null', 'database_integrity_ok', 'unified_reopened_without_sources')
        data = dict(api=26, revision=11, pages=3, strokes=3, backup_rows=0,
                    **{key: True for key in flags}, title='private', id='private-id')
        summary = legacy_open_summary(prefix + json.dumps(data))
        self.assertNotIn('title', summary)
        self.assertNotIn('id', summary)
        for update in [dict(api=27), dict(revision=2), dict(pages=2), dict(strokes=2),
                       dict(backup_rows=1), dict(unified_reopened_without_sources=False), dict(origin_legacy_ncp=False)]:
            with self.subTest(update=update), self.assertRaises(ValueError):
                legacy_open_summary(prefix + json.dumps({**data, **update}))

    def test_crash_summary_excludes_exception_messages_and_foreign_frames(self):
        log = '''E/AndroidRuntime(123): FATAL EXCEPTION: main
E/AndroidRuntime(123): Process: dev.notecore.preview, PID: 123
E/AndroidRuntime(123): java.lang.IllegalStateException: secret note title and /private/path
E/AndroidRuntime(123): \tat dev.notecore.app.NoteStore.list(NoteStore.kt:782)
E/AndroidRuntime(123): \tat android.os.Handler.handleCallback(Handler.java:751)
W/Other(123): java.lang.RuntimeException: unrelated'''
        self.assertEqual(crash_summary(log), [dict(
            exceptions=['java.lang.IllegalStateException'],
            appFrames=['dev.notecore.app.NoteStore.list(NoteStore.kt:782)'],
        )])

    def test_input_method_summary_keeps_only_boolean(self):
        self.assertTrue(input_method_shown('mInputShown=true secret input content'))
        self.assertFalse(input_method_shown('mInputShown=false'))
        self.assertTrue(input_method_shown('mIsInputViewShown=true'))
        self.assertIsNone(input_method_shown('no matching state'))

    def test_database_summary_returns_only_metadata(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'alpha.sqlite'
            db = sqlite3.connect(path)
            db.executescript('''
                CREATE TABLE document (
                    id TEXT PRIMARY KEY, title TEXT, revision INTEGER, modified_at INTEGER,
                    deleted_at INTEGER, origin TEXT
                );
                CREATE TABLE checkpoint_segment (document_id TEXT, payload BLOB);
                CREATE TABLE document_backup (document_id TEXT PRIMARY KEY);
            ''')
            db.execute('INSERT INTO document VALUES (?, ?, ?, ?, ?, ?)',
                       ('private-id', 'secret title', 3, 10, None, 'app'))
            db.execute('INSERT INTO checkpoint_segment VALUES (?, ?)', ('private-id', b'checkpoint'))
            db.execute('INSERT INTO document_backup VALUES (?)', ('private-id',))
            db.commit()
            db.close()
            summary = database_summary(str(path))
        title_hash = hashlib.sha256(b'secret title').hexdigest()[:16]
        self.assertEqual(summary, dict(integrity='ok', rows=[dict(
            titleSha256=title_hash, revision=3, deleted=False, origin='app',
            checkpointBytes=10, hasPrevious=True,
        )]))
        self.assertNotIn('secret title', json.dumps(summary))
        self.assertNotIn('private-id', json.dumps(summary))
        self.assertNotIn('"checkpoint"', json.dumps(summary['rows'][0]))
