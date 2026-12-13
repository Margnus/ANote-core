"""Verify IPA evidence binding without a connected iPad."""

from argparse import Namespace
import hashlib
import json
from pathlib import Path
import plistlib
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zipfile

from analyze_apple_m1_footprint import FIELDS, analyze, sampled_footprint
from capture_apple_m1 import capture, capture_artifacts, sha256
from verify_apple_m1_session import verify


class AppleCaptureTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.ipa = Path(directory.name) / 'preview.ipa'
        self.output = Path(directory.name) / 'evidence'
        self.args = Namespace(ipa=self.ipa, output=self.output, pid=17, device='00008112-1234567890ABCDEF',
                              template='Time Profiler', seconds=1)

    def write_ipa(self, executable):
        bundle = 'Payload/NoteCorePreview.app/'
        info = {'CFBundleExecutable': 'NoteCorePreview', 'CFBundleSupportedPlatforms': ['iPhoneOS'],
                'CFBundleIdentifier': 'dev.notecore.preview', 'CFBundleVersion': '42',
                'CFBundleShortVersionString': '1.0'}
        with zipfile.ZipFile(self.ipa, 'w') as archive:
            archive.writestr(bundle + 'Info.plist', plistlib.dumps(info))
            if executable is not None:
                archive.writestr(bundle + 'NoteCorePreview', executable)

    def toc(self, *, pid=17, platform='iOS', app_directory='test-install'):
        app = f'/private/var/containers/Bundle/Application/{app_directory}/NoteCorePreview.app/NoteCorePreview'
        return (f'<trace-toc><run number="1"><info><target><device platform="{platform}" model="iPad Pro" '
                f'uuid="{self.args.device.lower()}"/>'
                f'<process type="attached" pid="{pid}"/></target></info>'
                f'<processes><process pid="{pid}" path="{app}"/></processes>'
                '<data><table schema="time-profile"/></data></run></trace-toc>').encode()

    def runner(self, replacement=None, trace_content=b'fixture trace', toc=None,
               installed_build='42', relocated=False, wrong_process=False):
        if toc is None:
            toc = self.toc()

        app_path = '/var/containers/Bundle/Application/test-install/NoteCorePreview.app'
        app_queries = 0

        def run(command, *, stdout, stderr, timeout):
            nonlocal app_queries
            if 'processes' in command:
                running_path = app_path.replace('test-install', 'other-install') if wrong_process else app_path
                stdout.write(json.dumps({'result': {'runningProcesses': [{
                    'processIdentifier': self.args.pid, 'executable': running_path + '/NoteCorePreview',
                }]}}).encode())
            elif 'apps' in command:
                app_queries += 1
                install_path = app_path.replace('test-install', 'other-install') if relocated and app_queries == 2 else app_path
                stdout.write(json.dumps({'result': {'apps': [{
                    'bundleIdentifier': 'dev.notecore.preview', 'bundleVersion': installed_build,
                    'version': '1.0', 'url': 'file:////private' + install_path + '/',
                }]}}).encode())
            elif 'devicectl' in command:
                stdout.write(b'{"result": {}}')
            elif 'record' in command:
                trace = Path(command[command.index('--output') + 1])
                trace.mkdir()
                if trace_content is not None:
                    (trace / 'trace-store').write_bytes(trace_content)
                if replacement is not None:
                    self.write_ipa(replacement)
            elif 'export' in command:
                stdout.write(toc)
            return subprocess.CompletedProcess(command, 0)

        return patch('capture_apple_m1.subprocess.run', side_effect=run)

    def report(self):
        return json.loads((self.output / 'capture.json').read_text(encoding='utf-8'))

    def test_missing_executable_refuses_before_contacting_device(self):
        self.write_ipa(None)
        with patch('capture_apple_m1.subprocess.run') as run:
            with self.assertRaisesRegex(ValueError, 'nonempty preview executable'):
                capture(self.args)
            run.assert_not_called()
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_trace_binds_both_digests_to_the_supplied_candidate(self):
        binary = b'fixture executable'
        self.write_ipa(binary)
        with self.runner():
            capture(self.args)
        report = self.report()
        self.assertEqual(report['status'], 'trace-collected')
        self.assertEqual(report['candidate']['ipa_sha256'], hashlib.sha256(self.ipa.read_bytes()).hexdigest())
        self.assertEqual(report['candidate']['ipa_executable_sha256'], hashlib.sha256(binary).hexdigest())
        self.assertFalse(report['installed_binary_sha256_verified'])
        checked = verify(self.output, self.ipa)
        self.assertEqual(checked['status'], 'trace-evidence-verified')
        self.assertTrue(checked['installed_app_metadata_verified'])
        self.assertTrue(checked['trace_target_verified'])
        self.assertTrue(checked['trace_hardware_udid_verified'])
        self.assertFalse(checked['trace_metrics_verified'])
        self.assertFalse(checked['m1_accepted'])

    def test_replayed_toc_binds_archive_to_the_recorded_output(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        export = ['xcrun', 'xctrace', 'export', '--input', str(self.output / 'recording.trace'), '--toc']
        original = self.toc()
        reformatted = original.replace(b'><', b'>\n  <')
        with patch('verify_apple_m1_session.subprocess.run',
                   return_value=subprocess.CompletedProcess(export, 0, reformatted)) as run:
            self.assertTrue(verify(self.output, self.ipa, replay_toc=True)['trace_toc_replayed'])
            run.assert_called_once_with(export, capture_output=True, check=True, timeout=120)
        # A different archived recording can have fresh manifest hashes and the original saved TOC.
        (self.output / 'recording.trace' / 'trace-store').write_bytes(b'other trace bytes')
        receipt = self.report()
        receipt['artifact_sha256'] = capture_artifacts(self.output)
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        self.assertFalse(verify(self.output, self.ipa)['trace_toc_replayed'])
        with patch('verify_apple_m1_session.subprocess.run',
                   return_value=subprocess.CompletedProcess(export, 0, self.toc(pid=18))):
            with self.assertRaisesRegex(ValueError, 'archived trace TOC differs'):
                verify(self.output, self.ipa, replay_toc=True)

    def test_footprint_replays_trace_and_requires_one_live_process(self):
        self.write_ipa(b'fixture executable')
        toc = self.toc().replace(b'schema="time-profile"', b'schema="sysmon-process" target-pid="SINGLE"')
        with self.runner(toc=toc):
            capture(self.args)
        columns = ''.join(f'<col><mnemonic>{name}</mnemonic><engineering-type>{kind}</engineering-type></col>'
                          for name, kind in FIELDS.items())
        raw = (f'<trace-query-result><node><schema name="sysmon-process">{columns}</schema>'
               '<row><start-time>1</start-time><process id="10"><pid id="20">17</pid></process>'
               '<boolean id="30">0</boolean><size-in-bytes>1024</size-in-bytes><pid ref="20"/></row>'
               '<row><start-time>8</start-time><process ref="10"/><boolean ref="30"/>'
               '<size-in-bytes>4096</size-in-bytes><pid ref="20"/></row>'
               '</node></trace-query-result>').encode()

        def replay(command, **kwargs):
            if '--toc' in command:
                return subprocess.CompletedProcess(command, 0, toc)
            self.assertIn('--xpath', command)
            kwargs['stdout'].write(raw)
            return subprocess.CompletedProcess(command, 0)

        output = self.ipa.with_name('footprint.xml')
        window = self.ipa.with_name('workload-window.json')
        window.write_text(json.dumps({'workload': 'S2', 'start_ns': 1, 'end_ns': 8,
                                      'capture_sha256': sha256(self.output / 'capture.json')}), encoding='utf-8')
        with patch('analyze_apple_m1_footprint.subprocess.run', side_effect=replay) as run:
            result = analyze(self.output, self.ipa, output, window=window)
        self.assertEqual(run.call_count, 2)
        self.assertEqual(output.read_bytes(), raw)
        self.assertEqual((result['samples'], result['max_sample_gap_ns'], result['p95_bytes'], result['max_sample_bytes']),
                         (2, 7, 4096, 4096))
        self.assertFalse(result['continuous_peak_verified'])
        self.assertFalse(result['m1_accepted'])
        self.assertEqual(result['workload_window']['samples'], 2)
        self.assertEqual(result['workload_window']['last_sample_to_end_ns'], 0)
        self.assertEqual(result['workload_annotation_sha256'], sha256(window))
        for wrong, expected in (
            (raw.replace(b'>17</pid>', b'>18</pid>'), 'one live target process'),
            (raw.replace(b'<process ref="10"/>', b'<process><pid ref="20"/></process>'), 'one live target process'),
            (raw.replace(b'<boolean ref="30"/>', b'<boolean>1</boolean>'), 'one live target process'),
            (raw.replace(b'<process ref="10"/>', b'<process ref="20"/>'), 'invalid Instruments process reference'),
            (raw.replace(b'<start-time>8</start-time>', b'<start-time>1</start-time>'), 'time order'),
            (raw.replace(b'memory-physical-footprint', b'memory-resident-size'), 'unrecognized column'),
        ):
            with self.subTest(refusal=expected):
                output.write_bytes(wrong)
                with self.assertRaisesRegex(ValueError, expected):
                    sampled_footprint(output, 17)

    def test_old_installed_build_is_refused_before_recording(self):
        self.write_ipa(b'fixture executable')
        with self.runner(installed_build='41'):
            with self.assertRaisesRegex(ValueError, 'version or build'):
                capture(self.args)
        self.assertNotIn('record', self.report()['steps'])

    def test_matching_executable_name_in_another_install_is_refused(self):
        self.write_ipa(b'fixture executable')
        with self.runner(wrong_process=True):
            with self.assertRaisesRegex(ValueError, 'installed preview location'):
                capture(self.args)
        self.assertNotIn('record', self.report()['steps'])

    def test_replaced_install_location_invalidates_the_trace(self):
        self.write_ipa(b'fixture executable')
        with self.runner(relocated=True):
            with self.assertRaisesRegex(ValueError, 'location changed'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_rehashed_install_receipt_still_has_to_match_the_ipa(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        receipt = self.report()
        raw = self.output / 'installed-after.stdout'
        listing = json.loads(raw.read_bytes())
        listing['result']['apps'][0]['bundleVersion'] = '41'
        raw.write_text(json.dumps(listing), encoding='utf-8')
        receipt['artifact_sha256'] = capture_artifacts(self.output)
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'version or build'):
            verify(self.output, self.ipa)

    def test_legacy_capture_keeps_metadata_unverified(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        receipt = self.report()
        receipt['schema'] = 2
        del receipt['steps']['installed-after']
        (self.output / 'installed-after.stdout').unlink()
        (self.output / 'installed-after.stderr').unlink()
        (self.output / 'installed.stdout').write_text('{"result": {}}', encoding='utf-8')
        receipt['artifact_sha256'] = capture_artifacts(self.output)
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        checked = verify(self.output, self.ipa)
        self.assertFalse(checked['installed_app_metadata_verified'])
        self.assertFalse(checked['trace_target_verified'])

    def test_trace_from_a_different_pid_is_incomplete(self):
        self.write_ipa(b'fixture executable')
        with self.runner(toc=self.toc(pid=18)):
            with self.assertRaisesRegex(ValueError, 'trace attached PID'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_trace_from_mac_is_incomplete(self):
        self.write_ipa(b'fixture executable')
        with self.runner(toc=self.toc(platform='macOS')):
            with self.assertRaisesRegex(ValueError, 'iPad target'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_trace_from_another_ipad_is_incomplete(self):
        self.write_ipa(b'fixture executable')
        altered = self.toc().replace(self.args.device.lower().encode(), b'00008112-FEDCBA0987654321')
        with self.runner(toc=altered):
            with self.assertRaisesRegex(ValueError, 'hardware UDID'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')
        self.assertTrue((self.output / 'trace-toc.stdout').is_file())

    def test_legacy_toc_needs_no_hardware_field_but_new_schema_does(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        receipt = self.report()
        (self.output / 'trace-toc.stdout').write_bytes(
            self.toc().replace(f'uuid="{self.args.device.lower()}"'.encode(), b''))
        receipt['artifact_sha256'] = capture_artifacts(self.output)
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'hardware UDID'):
            verify(self.output, self.ipa)
        receipt['schema'] = 4
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        checked = verify(self.output, self.ipa)
        self.assertTrue(checked['trace_target_verified'])
        self.assertFalse(checked['trace_hardware_udid_verified'])

    def test_rehashed_trace_target_path_still_has_to_match_the_install(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        receipt = self.report()
        (self.output / 'trace-toc.stdout').write_bytes(self.toc(app_directory='other-install'))
        receipt['artifact_sha256'] = capture_artifacts(self.output)
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'trace process path'):
            verify(self.output, self.ipa)

    def test_package_replaced_during_capture_is_incomplete(self):
        self.write_ipa(b'original')
        original = hashlib.sha256(self.ipa.read_bytes()).hexdigest()
        with self.runner(replacement=b'replacement'):
            with self.assertRaisesRegex(ValueError, 'IPA changed during trace'):
                capture(self.args)
        report = self.report()
        self.assertEqual(report['status'], 'incomplete')
        self.assertEqual(report['candidate']['ipa_sha256'], original)

    def test_successful_recorder_without_trace_data_is_incomplete(self):
        self.write_ipa(b'fixture executable')
        with self.runner(trace_content=b''):
            with self.assertRaisesRegex(ValueError, 'empty Instruments trace'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_successful_export_without_tables_is_incomplete(self):
        self.write_ipa(b'fixture executable')
        with self.runner(toc=b'<trace-toc><run number="1"><data /></run></trace-toc>'):
            with self.assertRaisesRegex(ValueError, 'no recorded tables'):
                capture(self.args)
        self.assertEqual(self.report()['status'], 'incomplete')

    def test_modified_trace_store_fails_offline_verification(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        (self.output / 'recording.trace' / 'trace-store').write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            verify(self.output, self.ipa)

    def test_offline_verification_rejects_another_ipa_with_same_bundle_metadata(self):
        self.write_ipa(b'original')
        with self.runner():
            capture(self.args)
        self.write_ipa(b'replacement')
        with self.assertRaisesRegex(ValueError, 'IPA does not match'):
            verify(self.output, self.ipa)

    def test_offline_verification_rejects_inconsistent_record_device(self):
        self.write_ipa(b'fixture executable')
        with self.runner():
            capture(self.args)
        receipt = self.report()
        receipt['steps']['record']['command'][4] = '00008112-0000000000000000'
        (self.output / 'capture.json').write_text(json.dumps(receipt), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'Instruments command does not match'):
            verify(self.output, self.ipa)


if __name__ == '__main__':
    unittest.main()
