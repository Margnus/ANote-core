"""Fail-closed destination selection and XCTest receipt checks, without simulator claims."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from apple_runtime import select_runtime, verify_test_runtime
from prepare_ios17 import IOS_17_0, exact_runtime, main as prepare_runtime

IOS17 = 'com.apple.CoreSimulator.SimRuntime.iOS-17-5'
IOS18 = 'com.apple.CoreSimulator.SimRuntime.iOS-18-5'


class RuntimeSelectionTest(unittest.TestCase):
    def setUp(self):
        self.runtime = {'identifier': IOS17, 'isAvailable': True,
                        'version': '17.5', 'buildversion': '21F79'}

    def test_downloaded_runtime_without_template_is_selected_exactly(self):
        rt, device = select_runtime({}, [self.runtime], IOS17)
        self.assertEqual(rt, IOS17)
        self.assertTrue(device['deviceTypeIdentifier'].endswith('.iPhone-15'))

    def test_missing_unavailable_and_empty_request_never_fall_back(self):
        other = dict(self.runtime, identifier=IOS18)
        for requested, inventory in [(IOS17, [other]),
                                     (IOS17, [dict(self.runtime, isAvailable=False)]), ('', [other])]:
            with self.subTest(requested=requested, inventory=inventory):
                with self.assertRaises(ValueError):
                    select_runtime({}, inventory, requested)

    def test_default_prefers_available_ipad(self):
        phone = {'name': 'iPhone', 'isAvailable': True, 'deviceTypeIdentifier': 'phone'}
        pad = dict(phone, name='iPad', deviceTypeIdentifier='pad')
        self.assertEqual(select_runtime({IOS17: [phone, pad]}, [self.runtime]), (IOS17, pad))
        with self.assertRaises(ValueError):
            select_runtime({IOS17: [pad]}, [dict(self.runtime, isAvailable=False)])

    def test_actual_xctest_device_version_and_build_are_required(self):
        device = {'deviceId': 'same-uuid', 'osVersion': '17.5', 'osBuildNumber': '21F79'}
        def summary(devices):
            return {'devicesAndConfigurations': [{'device': d} for d in devices]}
        verify_test_runtime(summary([device]), 'same-uuid', self.runtime)
        for actual in [[], [dict(device, deviceId='other')], [dict(device, osVersion='18.5')],
                       [dict(device, osBuildNumber='other')], [device, dict(device, osVersion='18.5')]]:
            with self.subTest(actual=actual):
                with self.assertRaises(ValueError):
                    verify_test_runtime(summary(actual), 'same-uuid', self.runtime)

    def test_exact_preflight_rejects_wrong_metadata_and_duplicate_inventory(self):
        exact = dict(self.runtime, identifier=IOS_17_0, version='17.0', buildversion='21A328')
        self.assertIsNone(exact_runtime({'runtimes': [self.runtime]}, IOS_17_0))
        self.assertEqual(exact_runtime({'runtimes': [exact, self.runtime]}, IOS_17_0), exact)
        for candidates in ([dict(exact, version='17.0.1')], [dict(exact, buildversion='21A342')], [exact, exact]):
            with self.subTest(candidates=candidates), self.assertRaises(ValueError):
                exact_runtime({'runtimes': candidates}, IOS_17_0)

    def test_preflight_requests_exact_download_only_if_missing(self):
        exact = dict(self.runtime, identifier=IOS_17_0, version='17.0', buildversion='21A328')
        uuid = 'deaff90f-b022-4bdd-abcb-dea683dba26e'
        for preinstalled in (False, True):
            with self.subTest(preinstalled=preinstalled), TemporaryDirectory() as temporary:
                commands = []

                def run(command, *, stdout, **_):
                    commands.append(command)
                    if command[:4] == ('xcrun', 'simctl', 'list', 'runtimes'):
                        installed = preinstalled or any('-downloadPlatform' in args for args in commands)
                        stdout.write(json.dumps({'runtimes': [self.runtime, exact] if installed else [self.runtime]}))
                    elif command[:3] == ('xcrun', 'simctl', 'create'):
                        self.assertEqual(command[-1], IOS_17_0)
                        stdout.write(uuid + '\n')
                    elif command == ('git', 'rev-parse', 'HEAD'):
                        stdout.write('a' * 40 + '\n')

                output = Path(temporary)
                with patch.dict('os.environ', {'GITHUB_ACTIONS': 'true', 'NOTECORE_REQUIRED_IOS_RUNTIME': IOS_17_0}), \
                        patch('prepare_ios17.OUTPUT', output), patch('prepare_ios17.subprocess.run', side_effect=run):
                    prepare_runtime()
                report = json.loads((output / 'report.json').read_text(encoding='utf-8'))
                self.assertEqual(report['status'], 'runtime-boot-verified')
                self.assertEqual(report['runtime_preinstalled'], preinstalled)
                self.assertEqual(report['requested_build'], '21A328')
                downloads = [args for args in commands if '-downloadPlatform' in args]
                self.assertEqual(downloads, [] if preinstalled else [('xcodebuild', '-downloadPlatform', 'iOS', '-buildVersion', '17.0')])


if __name__ == '__main__':
    unittest.main()
