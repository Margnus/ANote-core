"""Host-result retention and ordinary UI evidence checks."""
import hashlib
import sqlite3
import json
import plistlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock

from verify_apple_candidate import (
    JOURNEY_TEST, PDF_JOURNEY_TEST, collect_pdf_m3_evidence, expected_ordinary_ui_tests,
    ordinary_ui_notes, run_host_tests, sha, ui_failure_details, verify_ordinary_ui_tests,
    capture_before_termination, observe_checkpoint, verify_restart_snapshot,
)
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from ios_pdf_picker_fixture import prepare_ios_pdf_picker_fixture
from verify_ios_host import expected_host_tests
from unittest.mock import patch


class PickerFixtureTest(unittest.TestCase):
    def test_isolated_device_publication_and_conflicts(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(Path, 'home', return_value=Path(temporary)):
            root = Path(temporary) / 'Library/Developer/CoreSimulator/Devices'
            group = root / 'ci-device/data/Containers/Shared/AppGroup/group'
            group.mkdir(parents=True)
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


class CheckpointEvidenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.notes = self.root / 'app/Documents/PreviewNotes'
        self.notes.mkdir(parents=True)
        self.runner = self.root / 'runner/Documents'
        self.runner.mkdir(parents=True)
        self.note = self.notes / 'new.ncp'
        self.title = 'AppleUI-4D9236BA-B55C-4C6B-A9A1-B0D1C1D14B1A'
        self.note.write_bytes(('NCPREVIEW\t2\nD\tid\t' + self.title + '\n').encode())

    def test_sql_checkpoint_ignores_legacy_and_rejects_equal_length_corruption(self):
        data = self.note.read_bytes()
        db = sqlite3.connect(self.notes / 'notecore.sqlite')
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE document(id,head_descriptor,kind,deleted_at,workspace_id);
            CREATE TABLE checkpoint_segment(document_id,ordinal,payload);
        """)
        head = b'S2CHUN1\0' + len(data).to_bytes(8, 'big') + hashlib.sha256(data).digest()
        db.execute("INSERT INTO document VALUES('id',?,'paged',NULL,'local')", (head,))
        db.execute("INSERT INTO checkpoint_segment VALUES('id',0,?)", (data,))
        db.commit()
        name, retained = capture_before_termination(self.notes, {}, self.title, self.root)
        self.assertEqual(name, 'id.ncp')
        self.assertEqual(retained.read_bytes(), data)
        db.execute('UPDATE checkpoint_segment SET payload=zeroblob(length(payload))')
        db.commit()
        with self.assertRaisesRegex(ValueError, 'digest'):
            capture_before_termination(self.notes, {}, self.title, self.root)

    def test_acknowledge_only_after_copy_and_reject_changed_bytes_or_name(self):
        request = self.runner / 'a08-ready'
        request.write_text('stale')
        (self.runner / 'a08-captured').write_text('stale')
        capture = Mock(side_effect=[subprocess.CalledProcessError(1, 'simctl'),
                                    str(self.runner.parent), str(self.notes.parent.parent)])
        stop = Mock()
        def poll(delay):
            self.assertLessEqual(stop.wait.call_count, 3)
            if delay == 0.5:
                self.assertTrue((self.runner / 'a08-enabled').exists())
                self.assertFalse(request.exists())
                self.assertFalse((self.runner / 'a08-captured').exists())
                request.write_text(self.title)
            return False
        stop.wait.side_effect = poll
        snapshot = observe_checkpoint('device', capture, {}, self.root, stop)
        self.assertFalse((self.runner / 'a08-enabled').exists())
        self.assertFalse(request.exists())
        self.assertEqual((self.runner / 'a08-captured').read_text(), self.title)
        self.assertEqual(verify_restart_snapshot(snapshot, self.note), sha(self.note))
        with self.assertRaises(ValueError):
            verify_restart_snapshot(snapshot, snapshot[1])
        self.note.write_bytes(self.note.read_bytes() + b'changed')
        with self.assertRaises(ValueError):
            verify_restart_snapshot(snapshot, self.note)

    def test_missing_duplicate_invalid_and_preexisting_are_refused(self):
        for originals, title in [({}, 'AppleUI-bad'), ({self.note.name: sha(self.note)}, self.title),
                                 ({}, self.title.replace('4D92', '9999'))]:
            with self.assertRaises(ValueError):
                capture_before_termination(self.notes, originals, title, self.root)
        (self.notes / 'duplicate.ncp').write_bytes(self.note.read_bytes())
        with self.assertRaises(ValueError):
            capture_before_termination(self.notes, {}, self.title, self.root)
        self.assertFalse((self.root / 'ordinary-ui-before-termination.ncp').exists())

    def test_missing_runner_request_is_not_a_pass(self):
        stop = Mock()
        stop.wait.return_value = True
        with self.assertRaisesRegex(ValueError, 'Missing pre-termination'):
            observe_checkpoint('device', Mock(), {}, self.root, stop)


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


class PDFM3EvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.output = root / 'output'
        self.container = root / 'container'
        self.backup = root / 'Files/NoteCore-UI-Backup'
        self.library = self.container / 'Documents/PDFlibrary'
        self.library.mkdir(parents=True)
        self.backup.mkdir(parents=True)
        self.record_id = 'PDF-test-record'
        self.private_source = self.library / f'{self.record_id}.pdf'
        self.private_source.write_bytes(b'%PDF-1.7 fixture')
        self.source_sha = sha(self.private_source)
        (self.library / f'{self.record_id}.annotations.json').write_text(
            '{"schema":1,"pages":[]}', encoding='utf-8')
        self.write_metadata()
        (self.backup / 'notecore-pdf-picker.pdf').write_bytes(self.private_source.read_bytes())

    def write_metadata(self):
        (self.library / f'{self.record_id}.json').write_text(json.dumps({
            'id': self.record_id, 'sha256': self.source_sha, 'pageCount': 4,
        }), encoding='utf-8')

    def test_pdf_sql_is_authoritative_and_rejects_missing_reference(self):
        identity = '1fefb585-0c2e-4577-995f-5f7874064ecc'
        source = self.private_source.read_bytes()
        (self.library / f'{identity}.pdf').write_bytes(source)
        notes = self.container / 'Documents/PreviewNotes'
        notes.mkdir()
        database = notes / 'notecore.sqlite'
        db = sqlite3.connect(database)
        self.addCleanup(db.close)
        db.executescript("""
            PRAGMA user_version=1;
            CREATE TABLE document(id,title,revision,head_descriptor,manifest_digest,workspace_id,kind,deleted_at,format_version);
            CREATE TABLE checkpoint_segment(document_id,ordinal,payload);
            CREATE TABLE resource_manifest(document_id,revision,ordinal,workspace_id,sha256,size_bytes,role);
            CREATE TABLE resource(workspace_id,sha256,size_bytes,mime,state);
        """)
        ink = json.dumps(dict(schema=1, id=identity, source_sha256=self.source_sha, page_count=4, pages=[])).encode()
        body = f'NCPDF1\n{identity}\n{self.source_sha}\n{len(source)}\n4\n10\nUERG\n'.encode() + ink
        head = b'S2CHUN1\0' + len(body).to_bytes(8, 'big') + hashlib.sha256(body).digest()
        digest = hashlib.sha256(f'0|pdf_source|{len(source)}|{self.source_sha}\n'.encode()).hexdigest()
        db.execute("INSERT INTO document VALUES(?,'PDF',1,?,?,'local','pdf',NULL,1)", (identity, head, digest))
        db.execute("INSERT INTO checkpoint_segment VALUES(?,0,?)", (identity, body))
        db.execute("INSERT INTO resource_manifest VALUES(?,1,0,'local',?,?,'pdf_source')",
                   (identity, self.source_sha, len(source)))
        db.execute("INSERT INTO resource VALUES('local',?,?,'application/pdf','promoted')", (self.source_sha, len(source)))
        db.commit()
        (self.backup / 'notecore-pdf-m3-success.pdf').write_bytes(b'%PDF exported')
        report = collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)
        self.assertEqual(report['record_id'], identity)
        self.assertEqual((self.output / report['annotations']['path']).read_bytes(), ink)
        self.assertFalse((self.library / f'{identity}.json').exists())
        db.execute('DELETE FROM resource_manifest')
        db.commit()
        with self.assertRaisesRegex(ValueError, 'manifest mismatch'):
            collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)

    def test_pdf_sql_accepts_schema_v2_and_rejects_v3(self):
        identity = '1fefb585-0c2e-4577-995f-5f7874064ecc'
        source = self.private_source.read_bytes()
        (self.library / f'{identity}.pdf').write_bytes(source)
        notes = self.container / 'Documents/PreviewNotes'
        notes.mkdir()
        database = notes / 'notecore.sqlite'
        db = sqlite3.connect(database)
        self.addCleanup(db.close)
        db.executescript("""
            PRAGMA user_version=2;
            CREATE TABLE document(id,title,revision,head_descriptor,manifest_digest,workspace_id,kind,deleted_at,format_version);
            CREATE TABLE checkpoint_segment(document_id,ordinal,payload);
            CREATE TABLE resource_manifest(document_id,revision,ordinal,workspace_id,sha256,size_bytes,role);
            CREATE TABLE resource(workspace_id,sha256,size_bytes,mime,state);
            CREATE TABLE reading_position(workspace_id,document_id,record_text,updated_at,PRIMARY KEY(workspace_id,document_id));
        """)
        ink = json.dumps(dict(schema=1, id=identity, source_sha256=self.source_sha, page_count=4, pages=[])).encode()
        body = f'NCPDF1\n{identity}\n{self.source_sha}\n{len(source)}\n4\n10\nUERG\n'.encode() + ink
        head = b'S2CHUN1\0' + len(body).to_bytes(8, 'big') + hashlib.sha256(body).digest()
        digest = hashlib.sha256(f'0|pdf_source|{len(source)}|{self.source_sha}\n'.encode()).hexdigest()
        db.execute("INSERT INTO document VALUES(?,'PDF',1,?,?,'local','pdf',NULL,1)", (identity, head, digest))
        db.execute("INSERT INTO checkpoint_segment VALUES(?,0,?)", (identity, body))
        db.execute("INSERT INTO resource_manifest VALUES(?,1,0,'local',?,?,'pdf_source')",
                   (identity, self.source_sha, len(source)))
        db.execute("INSERT INTO resource VALUES('local',?,?,'application/pdf','promoted')", (self.source_sha, len(source)))
        db.commit()
        (self.backup / 'notecore-pdf-m3-success.pdf').write_bytes(b'%PDF exported')
        report = collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)
        self.assertEqual(report['record_id'], identity)
        db.execute('PRAGMA user_version=3')
        db.commit()
        with self.assertRaisesRegex(ValueError, 'Unsupported PDF database version'):
            collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)

    def test_success_retains_nested_provider_export_and_cancelled_absence(self):
        destination = self.backup.parent / 'Exports'
        destination.mkdir()
        exported = destination / 'notecore-pdf-m3-1700000000.pdf'
        exported.write_bytes(b'%PDF-1.7 exported')
        report = collect_pdf_m3_evidence(
            self.container, self.backup, self.output, self.source_sha)
        self.assertTrue(report['private_source']['unchanged'])
        self.assertTrue(report['files_source']['unchanged'])
        self.assertTrue(report['cancelled_export']['without_file'])
        self.assertTrue(report['export']['actual_location'].startswith('file-provider:'))
        self.assertEqual(report['export']['sha256'], sha(exported))
        for key in ('metadata', 'private_source', 'annotations', 'export'):
            path = report[key]['path'] if isinstance(report[key], dict) else report[key]
            self.assertTrue((self.output / path).is_file(), path)

    def test_success_retains_export_written_inside_app_container(self):
        destination = self.container / 'Documents/Exports'
        destination.mkdir(parents=True)
        exported = destination / 'notecore-pdf-m3-1700000001.pdf'
        exported.write_bytes(b'%PDF-1.7 app export')
        report = collect_pdf_m3_evidence(
            self.container, self.backup, self.output, self.source_sha)
        self.assertTrue(report['export']['actual_location'].startswith('app-container:'))
        self.assertEqual(report['export']['sha256'], sha(exported))
        self.assertTrue((self.output / report['export']['path']).is_file())

    def test_cancelled_file_and_changed_source_are_rejected(self):
        cancelled = self.backup / 'notecore-pdf-m3-1700000000-cancelled.pdf'
        cancelled.write_bytes(b'%PDF cancelled')
        with self.assertRaisesRegex(AssertionError, 'Cancelled export left Files artifacts'):
            collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)
        cancelled.unlink()
        (self.backup / 'notecore-pdf-m3-1700000000.pdf').write_bytes(b'%PDF exported')
        self.private_source.write_bytes(b'changed')
        with self.assertRaisesRegex(AssertionError, 'Private PDF copy changed'):
            collect_pdf_m3_evidence(self.container, self.backup, self.output, self.source_sha)


class UIFailureDetailsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.output = Path(self.temporary.name)

    def write_json(self, name, payload):
        (self.output / name).write_text(json.dumps(payload), encoding='utf-8')

    def test_summary_failure_is_used_without_test_tree(self):
        self.write_json('ui-summary.json', {'testFailures': [{
            'testIdentifierString': 'PreviewJourneyUITests/testPDFSystemPickerImportAndReopen()',
            'failureText': 'Asynchronous wait failed: expected export status',
        }]})
        details = ui_failure_details(self.output)
        self.assertIn('PreviewJourneyUITests/testPDFSystemPickerImportAndReopen()', details)
        self.assertIn('expected export status', details)

    def test_failure_message_retains_source_line_and_avoids_summary_duplicate(self):
        message = 'PreviewJourneyUITests.swift:415: XCTAssertTrue failed - save button missing'
        self.write_json('ui-tests.json', {'testNodes': [{
            'nodeType': 'Test Case', 'name': PDF_JOURNEY_TEST,
            'children': [{'nodeType': 'Failure Message', 'name': message}],
        }]})
        self.write_json('ui-summary.json', {'testFailures': [{
            'testIdentifierString': 'PreviewJourneyUITests/testPDFSystemPickerImportAndReopen()',
            'failureText': 'XCTAssertTrue failed - save button missing',
        }]})
        details = ui_failure_details(self.output)
        self.assertIn(message, details)
        self.assertIn(PDF_JOURNEY_TEST, details)
        self.assertEqual(details.count('save button missing'), 1)

    def test_common_failure_text_does_not_suppress_another_tests_summary(self):
        message = 'PreviewJourneyUITests.swift:104: XCTAssertTrue failed'
        self.write_json('ui-tests.json', {'testNodes': [{
            'nodeType': 'Test Case', 'name': JOURNEY_TEST,
            'children': [{'nodeType': 'Failure Message', 'name': message}],
        }]})
        pdf_identifier = 'PreviewJourneyUITests/testPDFSystemPickerImportAndReopen()'
        self.write_json('ui-summary.json', {'testFailures': [
            {'testName': JOURNEY_TEST, 'failureText': 'XCTAssertTrue failed'},
            {'testName': PDF_JOURNEY_TEST, 'testIdentifierString': pdf_identifier,
             'failureText': 'XCTAssertTrue failed'},
        ]})
        details = ui_failure_details(self.output)
        self.assertIn(message, details)
        self.assertIn(f'{pdf_identifier}: XCTAssertTrue failed', details)

    def test_missing_and_corrupt_json_degrade_without_raising(self):
        self.assertEqual(ui_failure_details(self.output), '')
        (self.output / 'ui-summary.json').write_text('{', encoding='utf-8')
        details = ui_failure_details(self.output)
        self.assertIn('xcresult failure detail extraction failed', details)
        self.assertIn('ui-summary.json', details)

        self.write_json('ui-summary.json', {'testFailures': [{
            'testName': [JOURNEY_TEST], 'failureText': 'still usable',
        }]})
        details = ui_failure_details(self.output)
        self.assertIn('still usable', details)

    def test_both_failure_annotations_use_the_retained_result_json(self):
        root = Path(__file__).resolve().parents[1]
        for workflow in ('apple-candidate.yml', 'ios17.yml'):
            text = (root / '.github/workflows' / workflow).read_text(encoding='utf-8')
            with self.subTest(workflow=workflow):
                self.assertIn('ui_failure_details(output)', text)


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
