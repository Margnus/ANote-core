#!/usr/bin/env python3
"""Current-source Apple CI on an isolated simulator; UI scope is separate from host/physical evidence."""
import hashlib
import json
import os
from pathlib import Path
import platform
import plistlib
import re
import shutil
import subprocess
import sys
import time
import uuid
from gradle_download_retry import run_gradle
from apple_runtime import select_runtime, verify_test_runtime

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'build/apple-candidate'
JOURNEY_TEST = 'testTwoPageInkHistoryBackgroundSaveAndProcessReopen()'
PDF_JOURNEY_TEST = 'testPDFSystemPickerImportAndReopen()'
PDF_PICKER_FIXTURE = ROOT / 'android-app/src/androidTest/assets/pdf/crop-rotations.pdf'
PDF_PICKER_SHA256 = '8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def file_provider_stores(device_root):
    group_root = device_root / 'data/Containers/Shared/AppGroup'
    stores = []
    for metadata in group_root.glob('*/.com.apple.mobile_container_manager.metadata.plist'):
        with metadata.open('rb') as stream:
            identifier = plistlib.load(stream).get('MCMMetadataIdentifier')
        if identifier == 'group.com.apple.FileProvider.LocalStorage':
            store = metadata.parent / 'File Provider Storage'
            if store.is_dir():
                stores.append(store)
    return stores


def publish_pdf_picker_fixture(stores):
    if len(stores) != 1 or not stores[0].is_dir():
        raise RuntimeError(f'Expected one local Files provider store, found {stores}')
    if sha(PDF_PICKER_FIXTURE) != PDF_PICKER_SHA256:
        raise RuntimeError('PDF picker fixture does not match the four-page acceptance digest')
    target_directory = stores[0] / 'NoteCore-UI-Backup'
    target_directory.mkdir(parents=True, exist_ok=True)
    target = target_directory / 'notecore-pdf-picker.pdf'
    if target.exists():
        if not target.is_file() or sha(target) != PDF_PICKER_SHA256:
            raise RuntimeError(f'Refusing to replace unrelated existing picker fixture: {target}')
    else:
        shutil.copy2(PDF_PICKER_FIXTURE, target)
    if sha(target) != PDF_PICKER_SHA256:
        raise RuntimeError('Failed to publish the PDF picker fixture')
    return target


def prepare_pdf_picker_fixture(device):
    device_root = (Path.home() / 'Library/Developer/CoreSimulator/Devices' / device)
    stores = file_provider_stores(device_root)
    if not stores:
        # A fresh simulator normally has the local provider already; initialize
        # Files as a bounded fallback before requiring its group container.
        subprocess.run(['xcrun', 'simctl', 'launch', device, 'com.apple.DocumentsApp'],
                       cwd=ROOT, capture_output=True, text=True, timeout=30, check=False)
        deadline = time.monotonic() + 20
        while not stores and time.monotonic() < deadline:
            time.sleep(0.5)
            stores = file_provider_stores(device_root)
    return publish_pdf_picker_fixture(stores)


def inputs():
    paths = set()
    for module in ('canvas-core', 'shared-core'):
        for source_set in ('commonMain', 'commonTest', 'iosMain', 'iosSimulatorArm64Test'):
            paths.update((ROOT / module / 'src' / source_set).rglob('*.kt'))
    paths.update((ROOT / 'ios-app').rglob('*.swift'))
    paths.update((ROOT / 'fixtures').rglob('*.json'))
    paths.update((ROOT / 'fixtures/transfer').glob('*.ncp'))
    paths.add(PDF_PICKER_FIXTURE)
    paths.update(ROOT / p for p in ('build.gradle.kts', 'settings.gradle.kts', 'gradle.properties',
        'canvas-core/build.gradle.kts', 'shared-core/build.gradle.kts',
        'ios-app/NoteCorePreview.xcodeproj/project.pbxproj',
        'ios-app/NoteCorePreview.xcodeproj/xcshareddata/xcschemes/NoteCorePreview.xcscheme',
        'gradlew', 'gradle/wrapper/gradle-wrapper.properties', 'gradle/wrapper/gradle-wrapper.jar',
        '.github/workflows/apple-candidate.yml', '.github/workflows/ios17.yml', 'ci/prepare_ios17.py', 'ci/verify_apple_candidate.py', 'ci/gradle_download_retry.py', 'ci/apple_runtime.py', 'ci/test_apple_runtime.py',
        'ci/test_gradle_download_retry.py', 'ci/test_apple_candidate_results.py', 'tools/verify_ios_host.py'))
    return {p.relative_to(ROOT).as_posix(): sha(p) for p in sorted(paths)}


def expected_native(module):
    expected = set()
    for source_set in ('commonTest', 'iosSimulatorArm64Test'):
        for path in (ROOT / module / 'src' / source_set).rglob('*.kt'):
            text = path.read_text(encoding='utf-8')
            methods = re.findall(r'@Test\s+fun\s+(\w+)\s*\(', text)
            if not methods:
                continue
            classes = re.findall(r'^class (\w+Test)\b', text, re.MULTILINE)
            package = re.search(r'^package (\S+)', text, re.MULTILINE)
            assert len(classes) == 1 and package and '@Ignore' not in text, path
            expected.update(package.group(1) + '.' + classes[0] + '.' + method for method in methods)
    assert expected
    return expected


def expected_ordinary_ui_tests():
    source = (ROOT / 'ios-app/NoteCorePreviewUITests/PreviewJourneyUITests.swift').read_text(encoding='utf-8')
    methods = re.findall(r'^    func (test\w+)\(\)', source, re.MULTILINE)
    expected = {method + '()' for method in methods}
    pen_test = r'testPenSlot\w+Persists?AcrossProcessRestart\(\)'
    assert len(methods) == len(expected) == 3 and {JOURNEY_TEST, PDF_JOURNEY_TEST} <= expected
    assert any(re.fullmatch(pen_test, test) for test in expected)
    return expected


def test_cases(nodes):
    for node in nodes:
        if node.get('nodeType') == 'Test Case':
            yield node
        yield from test_cases(node.get('children', []))


def verify_ordinary_ui_tests(summary, tree, expected):
    cases = list(test_cases(tree['testNodes']))
    assert len(cases) == len(expected) and {case['name'] for case in cases} == expected, cases
    assert all(case['result'] == 'Passed' for case in cases), cases
    assert summary['result'] == 'Passed' and summary['totalTestCount'] == len(expected)
    assert summary['failedTests'] == summary['skippedTests'] == summary['expectedFailures'] == 0


def ordinary_ui_notes(notes, originals):
    after = {path.name: sha(path) for path in notes.glob('*.ncp')}
    assert all(after.get(name) == digest for name, digest in originals.items()), 'Original files changed'
    added = set(after) - set(originals)
    assert len(added) == 2, added
    by_title_prefix = {}
    for name in sorted(added):
        path = notes / name
        lines = [line.split('\t') for line in path.read_text(encoding='utf-8').splitlines()]
        assert lines[0] == ['NCPREVIEW', '2'] and lines[1][0] == 'D', name
        prefix, _, suffix = lines[1][2].partition('-')
        assert prefix in ('AppleUI', 'PenSlotUI') and suffix and prefix not in by_title_prefix, name
        by_title_prefix[prefix] = (path, lines)
    return after, by_title_prefix


def capture_ui_result(capture, result, output):
    payloads = []
    for kind, name in (('summary', 'ui-summary.json'), ('tests', 'ui-tests.json')):
        payload = json.loads(capture('xcrun', 'xcresulttool', 'get', 'test-results', kind,
                                     '--path', str(result), '--format', 'json'))
        (output / name).write_bytes((json.dumps(payload, indent=2) + '\n').encode('utf-8'))
        payloads.append(payload)
    capture('xcrun', 'xcresulttool', 'export', 'attachments', '--path', str(result),
            '--output-path', str(output / 'ui-attachments'))
    return payloads


def capture_host_result(capture, result, output):
    payloads = []
    for kind, name in (('summary', 'xctest-summary.json'), ('tests', 'xctest-tests.json')):
        payload = json.loads(capture('xcrun', 'xcresulttool', 'get', 'test-results', kind,
                                     '--path', str(result), '--format', 'json'))
        (output / name).write_bytes((json.dumps(payload, indent=2) + '\n').encode('utf-8'))
        payloads.append(payload)
    return payloads


def run_host_tests(run, capture, command, result, output, report):
    try:
        run('app-host', command, 900)
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        if result.is_dir():
            try:
                capture_host_result(capture, result, output)
            except (subprocess.SubprocessError, ValueError, OSError) as capture_error:
                report['host_result_capture_error'] = repr(capture_error)
        raise
    return capture_host_result(capture, result, output)


def main():
    assert os.environ.get('GITHUB_ACTIONS') == 'true', 'Only the isolated hosted CI environment is intended'
    assert platform.system() == 'Darwin' and platform.machine() == 'arm64'
    OUTPUT.mkdir(parents=True, exist_ok=True)
    report = {'status': 'running', 'stage': 'environment',
              'scope': 'New GitHub-hosted arm64 Mac and isolated simulator, current-source Native and app-host tests. No original Mac/AVD evidence inherited.',
              'ordinary_ui_verified': False, 'physical_device_verified': False,
              'c1_complete': False, 'goal_complete': False, 'native': {}}

    def capture(*command, timeout=120):
        return subprocess.run(command, cwd=ROOT, capture_output=True, check=True, text=True,
                              encoding='utf-8', timeout=timeout).stdout

    def run(label, command, timeout):
        path = OUTPUT / (label + '.log')
        print(label, flush=True)
        if any(Path(arg).name == 'gradlew' for arg in command[:2]):
            run_gradle(command, ROOT, path, timeout)
            return path.read_text(encoding='utf-8')
        with path.open('w', encoding='utf-8', newline='\n') as log:
            subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT,
                           timeout=timeout, check=True)
        return path.read_text(encoding='utf-8')

    before = inputs()
    try:
        sys.path.insert(0, str(ROOT / 'tools'))
        from verify_ios_host import expected_host_tests, host_test_selection
        expected_host = expected_host_tests()
        expected_ui = expected_ordinary_ui_tests()
        report.update(commit=capture('git', 'rev-parse', 'HEAD').strip(), run_id=os.environ['GITHUB_RUN_ID'],
                      xcode=capture('xcodebuild', '-version').strip(), os=capture('sw_vers').strip(),
                      source_and_build_input_sha256=before)
        assert report['commit'] == os.environ['GITHUB_SHA']
        os.environ['GRADLE_USER_HOME'] = str(ROOT / '.gradle-user-home')
        os.environ['KONAN_DATA_DIR'] = str(ROOT / '.konan')
        report['stage'] = 'kotlin_native_build'
        run('native-build', ['bash', str(ROOT / 'gradlew'), '--no-daemon', '--console=plain',
            '-PenableAppleTargets=true', ':canvas-core:linkDebugTestIosSimulatorArm64',
            ':shared-core:linkDebugTestIosSimulatorArm64', ':shared-core:linkDebugFrameworkIosSimulatorArm64'], 1500)
        framework = ROOT / 'shared-core/build/bin/iosSimulatorArm64/debugFramework/NoteCanvasPrototype.framework/NoteCanvasPrototype'
        report['framework_sha256'] = sha(framework)
        report['stage'] = 'isolated_simulator'
        devices = json.loads(capture('xcrun', 'simctl', 'list', 'devices', 'available', '--json'))['devices']
        runtimes = json.loads(capture('xcrun', 'simctl', 'list', 'runtimes', '--json'))['runtimes']
        required = os.environ.get('NOTECORE_REQUIRED_IOS_RUNTIME')
        runtime, template = select_runtime(devices, runtimes, required)
        runtime_info, = [r for r in runtimes if r['identifier'] == runtime and r.get('isAvailable')]
        report.update(required_runtime=required, selected_runtime=runtime_info)
        name = 'NoteCoreCI-' + uuid.uuid4().hex[:12]
        device = capture('xcrun', 'simctl', 'create', name, template['deviceTypeIdentifier'], runtime).strip()
        report['device'] = {'udid': device, 'name': name, 'runtime': runtime, 'type': template['deviceTypeIdentifier']}
        capture('xcrun', 'simctl', 'boot', device)
        run('simulator-boot', ['xcrun', 'simctl', 'bootstatus', device, '-b'], 240)
        prepare_pdf_picker_fixture(device)
        report['pdf_picker_fixture_sha256'] = PDF_PICKER_SHA256
        for module in ('canvas-core', 'shared-core'):
            report['stage'] = module + '_native_tests'
            binary = ROOT / module / 'build/bin/iosSimulatorArm64/debugTest/test.kexe'
            expected = expected_native(module)
            text = run(module + '-native', ['xcrun', 'simctl', 'spawn', device, str(binary), '--ktest_logger=GTEST'], 240)
            passed = re.findall(r'^\[\s+OK\s+\]\s+(\S+)', text, re.MULTILINE)
            assert len(passed) == len(expected) and set(passed) == expected, (module, len(passed), len(expected))
            assert f'[  PASSED  ] {len(expected)} tests.' in text
            report['native'][module] = {'tests': len(passed), 'checks': sorted(expected), 'binary_sha256': sha(binary)}
        report['stage'] = 'swift_app_host_tests'
        result = OUTPUT / 'host.xcresult'
        summary, tree = run_host_tests(run, capture, ['xcodebuild', '-quiet', '-project', 'ios-app/NoteCorePreview.xcodeproj',
            '-scheme', 'NoteCorePreview', '-sdk', 'iphonesimulator', '-destination', 'platform=iOS Simulator,id=' + device,
            '-derivedDataPath', str(OUTPUT / 'xcode'), 'CODE_SIGNING_ALLOWED=NO',
            '-resultBundlePath', str(result), '-collect-test-diagnostics', 'never',
            *host_test_selection(), '-parallel-testing-enabled', 'NO', 'test'], result, OUTPUT, report)
        actual = list(test_cases(tree['testNodes']))
        assert {node['name'] for node in actual} == expected_host and all(node['result'] == 'Passed' for node in actual)
        assert summary['result'] == 'Passed' and summary['totalTestCount'] == len(expected_host)
        assert summary['failedTests'] == summary['skippedTests'] == summary['expectedFailures'] == 0
        verify_test_runtime(summary, device, runtime_info)
        report['app_host'] = {'tests': len(actual), 'checks': sorted(expected_host), 'summary': summary}
        report['stage'] = 'ordinary_app_ui_tests'
        container = Path(capture('xcrun', 'simctl', 'get_app_container', device, 'dev.notecore.preview', 'data').strip())
        notes = container / 'Documents/PreviewNotes'
        originals = {p.name: sha(p) for p in notes.glob('*.ncp')}
        ui_result = OUTPUT / 'ui.xcresult'
        ui_command = ['xcodebuild', '-quiet', '-project', 'ios-app/NoteCorePreview.xcodeproj',
            '-scheme', 'NoteCorePreview', '-sdk', 'iphonesimulator', '-destination', 'platform=iOS Simulator,id=' + device,
            '-derivedDataPath', str(OUTPUT / 'xcode'), 'CODE_SIGNING_ALLOWED=NO',
            '-resultBundlePath', str(ui_result), '-collect-test-diagnostics', 'never',
            '-only-testing:NoteCorePreviewUITests', '-parallel-testing-enabled', 'NO', 'test']
        try:
            run('ordinary-ui', ui_command, 900)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            if ui_result.is_dir():
                try:
                    capture_ui_result(capture, ui_result, OUTPUT)
                except (subprocess.SubprocessError, ValueError, OSError) as capture_error:
                    report['ui_result_capture_error'] = repr(capture_error)
            raise
        ui_summary, ui_tree = capture_ui_result(capture, ui_result, OUTPUT)
        verify_ordinary_ui_tests(ui_summary, ui_tree, expected_ui)
        verify_test_runtime(ui_summary, device, runtime_info)
        assert list((OUTPUT / 'ui-attachments').rglob('*.png')), 'No UI screenshots retained'
        # Re-resolve the installed container rather than assuming its path survived launch.
        container = Path(capture('xcrun', 'simctl', 'get_app_container', device, 'dev.notecore.preview', 'data').strip())
        notes = container / 'Documents/PreviewNotes'
        after, added_notes = ordinary_ui_notes(notes, originals)
        actual_file, lines = added_notes['AppleUI']
        pen_note, _ = added_notes['PenSlotUI']
        pages = [line for line in lines if line[0] == 'G']
        strokes = [line for line in lines if line[0] == 'S']
        assert len(pages) == 2 and len(strokes) == 3
        assert [sum(s[2] == page[2] for s in strokes) for page in pages] == [2, 1]
        assert all(int(s[8]) > 1 for s in strokes), 'No real dragged sample sequences'
        (OUTPUT / 'ordinary-ui-note.ncp').write_bytes(actual_file.read_bytes())
        (OUTPUT / 'ordinary-ui-pen-note.ncp').write_bytes(pen_note.read_bytes())
        report['ordinary_ui'] = {'tests': len(expected_ui), 'checks': sorted(expected_ui), 'summary': ui_summary,
            'original_files_sha256': originals, 'final_files_sha256': after,
            'saved_note_sha256': sha(actual_file), 'pen_note_sha256': sha(pen_note),
            'pages': 2, 'strokes_per_page': [2, 1],
            'scope': 'Separate XCUITest process, ordinary App UI, simulated finger input; saved-write process reopen only. No Pencil, in-flight IO kill or physical performance claim.'}
        report['ordinary_ui_verified'] = True
        report['ios17_runtime_verified'] = runtime_info['version'].split('.')[0] == '17'
        assert before == inputs(), 'Inputs changed during candidate verification'
        assert sha(framework) == report['framework_sha256']
        report.update(status='passed', stage='complete')
    except BaseException as error:
        report.update(status='failed', error=repr(error))
        raise
    finally:
        report['evidence_sha256'] = {p.relative_to(ROOT).as_posix(): sha(p)
                                     for p in OUTPUT.rglob('*') if p.is_file() and p.name != 'report.json'
                                     and not any(part in ('xcode', 'host.xcresult', 'ui.xcresult') for part in p.relative_to(OUTPUT).parts)}
        (OUTPUT / 'report.json').write_bytes((json.dumps(report, ensure_ascii=False, indent=2) + '\n').encode('utf-8'))


if __name__ == '__main__':
    main()
