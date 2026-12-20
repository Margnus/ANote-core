"""Host-result retention and ordinary UI evidence checks."""
import json
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock

from verify_apple_candidate import (
    JOURNEY_TEST, PDF_JOURNEY_TEST, expected_ordinary_ui_tests, file_provider_stores,
    ordinary_ui_notes, publish_pdf_picker_fixture, run_host_tests, sha,
    verify_ordinary_ui_tests,
)
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from verify_ios_host import expected_host_tests
from unittest.mock import patch


class HostCatalogTest(unittest.TestCase):
    def test_current_source_matches_explicit_catalog(self):
        self.assertTrue(expected_host_tests())

    def test_missing_obsolete_and_duplicate_tests_are_refused(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            tests = root / 'ios-app/NoteCorePreviewTests'
            tests.mkdir(parents=True)
            for source, expected in [('func testNew() {}', {'testOld()'}),
                                     ('func testSame() {}\nfunc testSame() {}', {'testSame()'}),
                                     ('', set())]:
                (tests / 'Probe.swift').write_text(source, encoding='utf-8')
                with patch('verify_ios_host.ROOT', root), patch('verify_ios_host.EXPECTED', expected):
                    with self.assertRaises(ValueError):
                        expected_host_tests()


class OrdinaryUIEvidenceTest(unittest.TestCase):
    def test_all_source_cases_are_required_and_must_pass(self):
        expected = expected_ordinary_ui_tests()
        success = [{'name': name, 'nodeType': 'Test Case', 'result': 'Passed'} for name in sorted(expected)]
        summary = {'result': 'Passed', 'totalTestCount': len(expected), 'failedTests': 0,
                   'skippedTests': 0, 'expectedFailures': 0}
        verify_ordinary_ui_tests(summary, {'testNodes': [{'children': success}]}, expected)
        for required in (JOURNEY_TEST, PDF_JOURNEY_TEST):
            missing = [case for case in success if case['name'] == required]
            for invalid in (missing, missing * 2, [*success, *missing],
                            [success[0], {**success[1], 'result': 'Skipped'}]):
                with self.subTest(required=required, invalid=invalid):
                    with self.assertRaises(AssertionError):
                        verify_ordinary_ui_tests(summary, {'testNodes': invalid}, expected)

    def test_saved_notes_are_matched_by_title_and_originals_preserved(self):
        with tempfile.TemporaryDirectory() as temporary:
            notes = Path(temporary)
            original = notes / 'original.ncp'
            original.write_text('existing note', encoding='utf-8')
            originals = {original.name: sha(original)}
            pen = notes / 'a.ncp'
            journey = notes / 'b.ncp'
            pen.write_text('NCPREVIEW\t2\nD\ta\tPenSlotUI-synthetic\n', encoding='utf-8')
            journey.write_text('NCPREVIEW\t2\nD\tb\tAppleUI-synthetic\n', encoding='utf-8')
            _, added = ordinary_ui_notes(notes, originals)
            self.assertEqual(added['AppleUI'][0], journey)
            self.assertEqual(added['PenSlotUI'][0], pen)
            journey.write_text(pen.read_text(encoding='utf-8'), encoding='utf-8')
            with self.assertRaises(AssertionError):
                ordinary_ui_notes(notes, originals)
            original.write_text('modified note', encoding='utf-8')
            with self.assertRaisesRegex(AssertionError, 'Original files changed'):
                ordinary_ui_notes(notes, originals)


class PDFPickerFixtureTest(unittest.TestCase):
    def test_discovers_local_provider_and_publishes_idempotently(self):
        with tempfile.TemporaryDirectory() as temporary:
            device_root = Path(temporary)
            group = device_root / 'data/Containers/Shared/AppGroup/ABC'
            group.mkdir(parents=True)
            (group / 'File Provider Storage').mkdir()
            with (group / '.com.apple.mobile_container_manager.metadata.plist').open('wb') as stream:
                plistlib.dump({'MCMMetadataIdentifier': 'group.com.apple.FileProvider.LocalStorage'}, stream)
            pending = device_root / 'data/Containers/Shared/AppGroup/PENDING'
            pending.mkdir()
            with (pending / '.com.apple.mobile_container_manager.metadata.plist').open('wb') as stream:
                plistlib.dump({'MCMMetadataIdentifier': 'group.com.apple.FileProvider.LocalStorage'}, stream)
            self.assertEqual(file_provider_stores(device_root), [group / 'File Provider Storage'])
            target = publish_pdf_picker_fixture(file_provider_stores(device_root))
            self.assertEqual(target.name, 'notecore-pdf-picker.pdf')
            first = target.read_bytes()
            self.assertEqual(publish_pdf_picker_fixture(file_provider_stores(device_root)), target)
            self.assertEqual(target.read_bytes(), first)

    def test_existing_unrelated_fixture_is_never_replaced(self):
        with tempfile.TemporaryDirectory() as temporary:
            store = Path(temporary)
            target = store / 'NoteCore-UI-Backup/notecore-pdf-picker.pdf'
            target.parent.mkdir()
            target.write_bytes(b'unrelated user file')
            with self.assertRaisesRegex(RuntimeError, 'Refusing to replace'):
                publish_pdf_picker_fixture([store])
            self.assertEqual(target.read_bytes(), b'unrelated user file')

    def test_missing_or_multiple_provider_stores_are_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            store = Path(temporary)
            with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                publish_pdf_picker_fixture([])
            with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                publish_pdf_picker_fixture([store, store])


class HostResultRetentionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.output = Path(self.temporary.name)
        self.result = self.output / 'host.xcresult'
        self.result.mkdir()
        self.report = {}
        self.command = ['xcodebuild', 'test']

    def test_success_returns_both_authoritative_payloads(self):
        capture = Mock(side_effect=[json.dumps({'result': 'Passed'}), json.dumps({'testNodes': []})])
        run = Mock()
        summary, tree = run_host_tests(run, capture, self.command, self.result, self.output, self.report)
        self.assertEqual(summary, {'result': 'Passed'})
        self.assertEqual(tree, {'testNodes': []})
        run.assert_called_once_with('app-host', self.command, 900)
        self.assertEqual(capture.call_count, 2)

    def test_failed_xctest_keeps_assertions_and_original_error(self):
        failure = subprocess.CalledProcessError(65, self.command)
        detail = {'testNodes': [{'name': 'testRead', 'result': 'Failed', 'message': 'fixture refusal'}]}
        capture = Mock(side_effect=[json.dumps({'result': 'Failed'}), json.dumps(detail)])
        with self.assertRaises(subprocess.CalledProcessError) as caught:
            run_host_tests(Mock(side_effect=failure), capture, self.command, self.result, self.output, self.report)
        self.assertIs(caught.exception, failure)
        self.assertEqual(json.loads((self.output / 'xctest-tests.json').read_text(encoding='utf-8')), detail)

    def test_timeout_keeps_available_results(self):
        failure = subprocess.TimeoutExpired(self.command, 900)
        capture = Mock(return_value='{}')
        with self.assertRaises(subprocess.TimeoutExpired) as caught:
            run_host_tests(Mock(side_effect=failure), capture, self.command, self.result, self.output, self.report)
        self.assertIs(caught.exception, failure)
        self.assertTrue((self.output / 'xctest-summary.json').is_file())
        self.assertTrue((self.output / 'xctest-tests.json').is_file())

    def test_missing_bundle_does_not_invent_results(self):
        failure = subprocess.CalledProcessError(65, self.command)
        self.result.rmdir()
        capture = Mock()
        with self.assertRaises(subprocess.CalledProcessError):
            run_host_tests(Mock(side_effect=failure), capture, self.command, self.result, self.output, self.report)
        capture.assert_not_called()
        self.assertFalse((self.output / 'xctest-summary.json').exists())

    def test_result_extraction_failure_preserves_execution_error(self):
        failure = subprocess.CalledProcessError(65, self.command)
        capture = Mock(side_effect=['{}', ValueError('incomplete result JSON')])
        with self.assertRaises(subprocess.CalledProcessError) as caught:
            run_host_tests(Mock(side_effect=failure), capture, self.command, self.result, self.output, self.report)
        self.assertIs(caught.exception, failure)
        self.assertIn('incomplete result JSON', self.report['host_result_capture_error'])
        self.assertTrue((self.output / 'xctest-summary.json').is_file())


if __name__ == '__main__':
    unittest.main()
