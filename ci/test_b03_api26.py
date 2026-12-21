import json
import unittest

from verify_b03_api26 import check_retry, crash_summary, legacy_path, retry_summary


class B03Test(unittest.TestCase):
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
