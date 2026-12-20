"""Host-result retention and ordinary UI evidence checks."""
import json
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from verify_apple_candidate import (
    JOURNEY_TEST, PDF_JOURNEY_TEST, expected_ordinary_ui_tests,
    ordinary_ui_notes, run_host_tests, sha, verify_ordinary_ui_tests,
)
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from ios_pdf_picker_fixture import (
    file_provider_stores, prepare_ios_pdf_picker_fixture, publish_pdf_picker_fixture,
)
from verify_ios_host import expected_host_tests


class PickerFixtureTest(unittest.TestCase):
    def test_isolated_device_publication_and_conflicts(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(Path, 'home', return_value=Path(temporary)):
            root = Path(temporary) / 'Library/Developer/CoreSimulator/Devices'
            group = root / 'ci-device/data/Containers/Shared/AppGroup/group'
            group.mkdir(parents=True)
            (group / 'File Provider Storage').mkdir()
            metadata = group / '.com.apple.mobile_container_manager.metadata.plist'
            metadata.write_bytes(plistlib.dumps({'MCMMetadataIdentifier': 'group.com.apple.FileProvider.LocalStorage'}))
            with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                prepare_ios_pdf_picker_fixture('other-device')
            target = group / 'File Provider Storage/NoteCore-UI-Backup/notecore-pdf-picker.pdf'
            digest = prepare_ios_pdf_picker_fixture('ci-device')
            self.assertEqual(sha(target), digest)
            self.assertEqual(prepare_ios_pdf_picker_fixture('ci-device'), digest)
            target.write_bytes(b'unrelated')
            with self.assertRaisesRegex(RuntimeError, 'Refusing'):
                prepare_ios_pdf_picker_fixture('ci-device')
            self.assertEqual(target.read_bytes(), b'unrelated')

    def test_pending_and_multiple_provider_stores_are_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            group_root = Path(temporary) / 'data/Containers/Shared/AppGroup'
            stores = []
            for name, create_store in (('ready', True), ('pending', False)):
                group = group_root / name
                group.mkdir(parents=True)
                (group / '.com.apple.mobile_container_manager.metadata.plist').write_bytes(
                    plistlib.dumps({'MCMMetadataIdentifier': 'group.com.apple.FileProvider.LocalStorage'}))
                store = group / 'File Provider Storage'
                if create_store:
                    store.mkdir()
                stores.append(store)
            self.assertEqual(file_provider_stores(Path(temporary)), [stores[0]])
            stores[1].mkdir()
            self.assertEqual(len(file_provider_stores(Path(temporary))), 2)
            with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                publish_pdf_picker_fixture(stores)
            with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                publish_pdf_picker_fixture([])

    def test_missing_store_launches_files_without_creating_provider_directory(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(Path, 'home', return_value=Path(temporary)):
            device_root = Path(temporary) / 'Library/Developer/CoreSimulator/Devices/ci-device'
            device_root.mkdir(parents=True)
            with patch('ios_pdf_picker_fixture.subprocess.run') as launch:
                with self.assertRaisesRegex(RuntimeError, 'Expected one'):
                    prepare_ios_pdf_picker_fixture('ci-device', initialize_timeout=0)
            launch.assert_called_once()
            self.assertIn('com.apple.DocumentsApp', launch.call_args.args[0])
            self.assertFalse((device_root / 'data/Containers/Shared/AppGroup').exists())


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
