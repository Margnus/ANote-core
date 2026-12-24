#!/usr/bin/env python3
"""Current-source Apple CI on an isolated simulator; UI scope is separate from host/physical evidence."""
from concurrent.futures import ThreadPoolExecutor
from threading import Event
import base64
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import sqlite3
import subprocess
import sys
import uuid
from gradle_download_retry import run_gradle
from apple_runtime import select_runtime, verify_test_runtime

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'build/apple-candidate'
JOURNEY_TEST = 'testTwoPageInkHistoryBackgroundSaveAndProcessReopen()'
PDF_JOURNEY_TEST = 'testPDFSystemPickerImportAndReopen()'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inputs():
    paths = set()
    for module in ('canvas-core', 'shared-core'):
        for source_set in ('commonMain', 'commonTest', 'iosMain', 'iosSimulatorArm64Test'):
            paths.update((ROOT / module / 'src' / source_set).rglob('*.kt'))
    paths.update((ROOT / 'ios-app').rglob('*.swift'))
    paths.update((ROOT / 'fixtures').rglob('*.json'))
    paths.update((ROOT / 'fixtures/transfer').glob('*.ncp'))
    paths.update(ROOT / p for p in ('build.gradle.kts', 'settings.gradle.kts', 'gradle.properties',
        'tools/ios_pdf_picker_fixture.py', 'android-app/src/androidTest/assets/pdf/crop-rotations.pdf',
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


def _failure_json(path, errors):
    if not path.is_file():
        return None
    try:
        return json.loads(path.read_text(encoding='utf-8'))
    except (OSError, ValueError) as error:
        errors.append(f'{path.name}: {error}')
        return None


def ui_failure_details(output):
    """Best-effort XCTest assertions from retained result JSON, never the test verdict."""
    output = Path(output)
    errors = []
    summary = _failure_json(output / 'ui-summary.json', errors)
    tree = _failure_json(output / 'ui-tests.json', errors)
    lines = []
    raw_by_case = {}
    seen = set()

    def add(line):
        line = str(line).strip()
        if not line or line in seen:
            return
        seen.add(line)
        lines.append(line[:1500])

    def walk(nodes, case=None):
        if not isinstance(nodes, list):
            return
        for node in nodes:
            if not isinstance(node, dict):
                continue
            name = node.get('name')
            name = name if isinstance(name, str) else ''
            current_case = case
            if node.get('nodeType') == 'Test Case':
                current_case = name
            elif node.get('nodeType') == 'Failure Message' and name:
                raw_by_case.setdefault(current_case, []).append(name)
                add(f'{current_case}: {name}' if current_case and current_case not in name else name)
            walk(node.get('children', []), current_case)

    if isinstance(tree, dict):
        walk(tree.get('testNodes', []))
    if isinstance(summary, dict) and isinstance(summary.get('testFailures'), list):
        for failure in summary['testFailures']:
            if not isinstance(failure, dict):
                continue
            text = failure.get('failureText')
            if not isinstance(text, str) or not text.strip():
                continue
            test = failure.get('testIdentifierString') or failure.get('testName') or 'failed UI test'
            test_name = str(failure.get('testName') or test).rsplit('/', 1)[-1]
            if any(text in raw for raw in raw_by_case.get(test_name, [])):
                continue
            add(f'{test}: {text}')
    if errors and not lines:
        add('xcresult failure detail extraction failed: ' + '; '.join(errors))
    return '\n'.join(lines[:20])[:12000]


def verify_ordinary_ui_tests(summary, tree, expected):
    cases = list(test_cases(tree['testNodes']))
    assert len(cases) == len(expected) and {case['name'] for case in cases} == expected, cases
    assert all(case['result'] == 'Passed' for case in cases), cases
    assert summary['result'] == 'Passed' and summary['totalTestCount'] == len(expected)
    assert summary['failedTests'] == summary['skippedTests'] == summary['expectedFailures'] == 0


def checkpoint_body(db, identity, head):
    body = bytearray()
    for ordinal, payload in db.execute(
            'SELECT ordinal,payload FROM checkpoint_segment WHERE document_id=? ORDER BY ordinal', (identity,)):
        if ordinal * 262144 != len(body) or not 0 < len(payload) <= 262144 or len(body) + len(payload) > 41943040:
            raise ValueError('Invalid segment')
        body.extend(payload)
    if not body or head != b'S2CHUN1\0' + len(body).to_bytes(8, 'big') + hashlib.sha256(body).digest():
        raise ValueError('Invalid checkpoint digest')
    return bytes(body)


def sql_checkpoints(notes, output):
    """Read one consistent DB snapshot into isolated evidence, never the app directory."""
    database = notes / 'notecore.sqlite'
    if not database.exists():
        return notes
    folder = output / ('checkpoints-' + uuid.uuid4().hex)
    folder.mkdir()
    db = sqlite3.connect(database.as_uri() + '?mode=ro', uri=True)
    try:
        db.execute('BEGIN')
        for identity, head in db.execute(
                "SELECT id,head_descriptor FROM document WHERE kind='paged' AND deleted_at IS NULL AND workspace_id='local'"):
            if not re.fullmatch(r'[a-zA-Z0-9-]{1,128}', identity):
                raise ValueError('Invalid local identity')
            body = checkpoint_body(db, identity, head)
            if body.split(b'\n', 2)[1].split(b'\t')[1] != identity.encode():
                raise ValueError('Wrong checkpoint identity')
            (folder / (identity + '.ncp')).write_bytes(body)
    finally:
        db.close()
    return folder


def capture_before_termination(notes, originals, title, output):
    if not re.fullmatch(r'AppleUI-[0-9A-Fa-f-]{36}', title):
        raise ValueError('Unexpected UI checkpoint request')
    matching = []
    for path in sql_checkpoints(notes, output).glob('*.ncp'):
        if path.name in originals:
            continue
        data = path.read_bytes()
        rows = data.splitlines()
        if len(rows) < 2 or rows[0] != b'NCPREVIEW\t2':
            continue
        document = rows[1].split(b'\t')
        if len(document) >= 3 and document[0] == b'D' and document[2] == title.encode():
            matching.append((path.name, data))
    if len(matching) != 1:
        raise ValueError(f'Expected one new saved AppleUI checkpoint, found {len(matching)}')
    name, data = matching[0]
    retained = output / 'ordinary-ui-before-termination.ncp'
    retained.write_bytes(data)
    return name, retained


def observe_checkpoint(device, capture, originals, output, stop):
    # The runner is installed by xcodebuild, potentially minutes after CI starts.
    # Wait for its own Documents directory, then acknowledge only the requested note.
    def container(bundle):
        location = capture('xcrun', 'simctl', 'get_app_container', device, bundle, 'data', timeout=8).strip()
        if not Path(location).is_absolute():
            raise ValueError('Invalid simulator container')
        return Path(location) / 'Documents'

    runner = None
    while not stop.wait(0.5 if runner else 2):
        if runner is None or not runner.is_dir():
            try:
                runner = container('dev.notecore.preview.uitests.xctrunner')
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                continue
            if not runner.is_dir():
                continue
            # A previous run must never satisfy the new handshake.
            for marker in ('a08-ready', 'a08-captured'):
                (runner / marker).unlink(missing_ok=True)
            (runner / 'a08-enabled').touch()
        request = runner / 'a08-ready'
        if request.is_file():
            title = request.read_text(encoding='utf-8')
            notes = container('dev.notecore.preview') / 'PreviewNotes'
            snapshot = capture_before_termination(notes, originals, title, output)
            receipt = runner / 'a08-captured.tmp'
            receipt.write_text(title, encoding='utf-8')
            (runner / 'a08-enabled').unlink()
            request.unlink()
            receipt.replace(runner / 'a08-captured')
            return snapshot
    raise ValueError('Missing pre-termination request from the UI test runner')


def verify_restart_snapshot(snapshot, final):
    name, retained = snapshot
    if name != final.name or retained.read_bytes() != final.read_bytes():
        raise ValueError('AppleUI checkpoint identity or bytes changed across restart')
    return sha(retained)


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


def pdf_sql_evidence(database, retained, expected_sha):
    """Validate the authoritative SQL snapshot before materializing JSON for the existing verifier."""
    records = []
    db = sqlite3.connect(database.as_uri() + '?mode=ro', uri=True)
    try:
        db.execute('BEGIN')
        if db.execute('PRAGMA user_version').fetchone() not in ((1,), (2,)):
            raise ValueError('Unsupported PDF database version')
        for identity, title, revision, head, manifest in db.execute(
                "SELECT id,title,revision,head_descriptor,manifest_digest FROM document "
                "WHERE workspace_id='local' AND kind='pdf' AND deleted_at IS NULL AND format_version=1"):
            if str(uuid.UUID(identity)) != identity:
                raise ValueError('Invalid PDF identity')
            body = checkpoint_body(db, identity, head)
            magic, owner, source, size, count, imported, name, ink = body.split(b'\n', 7)
            if (magic != b'NCPDF1' or owner != identity.encode() or name != base64.b64encode(title.encode())
                    or not re.fullmatch(b'[a-f0-9]{64}', source) or int(size) <= 0 or int(count) <= 0):
                raise ValueError('Invalid PDF checkpoint')
            if source.decode() != expected_sha:
                continue
            refs = db.execute(
                'SELECT m.ordinal,m.workspace_id,m.role,m.size_bytes,m.sha256,r.size_bytes,r.mime,r.state '
                'FROM resource_manifest m LEFT JOIN resource r ON m.workspace_id=r.workspace_id AND m.sha256=r.sha256 '
                'WHERE m.document_id=? AND m.revision=?', (identity, revision)).fetchall()
            if (refs != [(0, 'local', 'pdf_source', int(size), expected_sha, int(size), 'application/pdf', 'promoted')]
                    or manifest != hashlib.sha256(b'0|pdf_source|' + size + b'|' + source + b'\n').hexdigest()
                    or (retained / f'{identity}.pdf').stat().st_size != int(size)):
                raise ValueError('PDF resource or manifest mismatch')
            annotation = json.loads(ink)
            if (int(count) != 4 or annotation.get('schema') != 1 or annotation.get('id') != identity
                    or annotation.get('source_sha256') != expected_sha or annotation.get('page_count') != 4):
                raise ValueError('PDF annotation binding mismatch')
            record = dict(id=identity, title=title, sha256=expected_sha, byteCount=int(size),
                          pageCount=int(count), importedAt=int(imported) / 1000)
            metadata = retained / f'{identity}.json'
            metadata.write_text(json.dumps(record), encoding='utf-8')
            (retained / f'{identity}.annotations.json').write_bytes(ink)
            records.append((metadata, record))
    finally:
        db.close()
    return records


def collect_pdf_m3_evidence(container, backup_directory, output, expected_source_sha):
    """Retain the real imported source, annotations and Files export before simulator disposal."""
    library = container / 'Documents/PDFlibrary'
    evidence = output / 'pdf-m3'
    exports = evidence / 'exports'
    exports.mkdir(parents=True, exist_ok=True)
    retained_library = evidence / 'PDFlibrary'
    if library.is_dir():
        shutil.copytree(library, retained_library, dirs_exist_ok=True)

    database = container / 'Documents/PreviewNotes/notecore.sqlite'
    if database.exists():
        matching_records = pdf_sql_evidence(database, retained_library, expected_source_sha)
    else:
        matching_records = []
        for metadata_path in sorted(library.glob('*.json')):
            if metadata_path.name.endswith('.annotations.json'):
                continue
            record = json.loads(metadata_path.read_text(encoding='utf-8'))
            if record.get('sha256') == expected_source_sha and record.get('pageCount') == 4:
                matching_records.append((metadata_path, record))
    assert len(matching_records) == 1, (
        f'Expected one imported four-page fixture record, found {len(matching_records)}')
    metadata_path, record = matching_records[0]
    record_id = record['id']
    private_source = library / f'{record_id}.pdf'
    annotations = retained_library / f'{record_id}.annotations.json'
    assert private_source.is_file() and annotations.is_file(), 'PDF source or annotations are missing'
    assert sha(private_source) == expected_source_sha, 'Private PDF copy changed during annotation/export'

    files_source = backup_directory / 'notecore-pdf-picker.pdf'
    assert files_source.is_file() and sha(files_source) == expected_source_sha, (
        'Original Files PDF changed during import/export')
    shutil.copy2(files_source, evidence / 'files-source.pdf')

    provider_root = backup_directory.parent
    search_roots = (('file-provider', provider_root), ('app-container', container))
    journey_files = []
    for location, root in search_roots:
        if not root.is_dir():
            continue
        for path in sorted(root.rglob('notecore-pdf-m3-*')):
            if path.is_file():
                relative = path.relative_to(root).as_posix()
                journey_files.append((f'{location}:{relative}', location, relative, path))

    for index, (_, location, relative, path) in enumerate(journey_files):
        destination = exports / f'{index:02d}' / location / Path(relative).name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, destination)

    cancelled = [description for description, _, _, path in journey_files
                 if '-cancelled' in path.name]
    successful = [entry for entry in journey_files if '-cancelled' not in entry[3].name]
    assert not cancelled, f'Cancelled export left Files artifacts: {cancelled}'
    assert len(successful) == 1, (
        f'Expected one successful M3 export in {[root for _, root in search_roots]}, '
        f'found {[description for description, _, _, _ in successful]}')
    export_description, export_location, export_relative, exported = successful[0]
    exported_copy = exports / f'{journey_files.index(successful[0]):02d}' / export_location / exported.name

    provider_files = sorted(path.name for path in backup_directory.iterdir() if path.is_file())
    return {
        'record_id': record_id,
        'metadata': (retained_library / metadata_path.name).relative_to(output).as_posix(),
        'private_source': {
            'path': (retained_library / private_source.name).relative_to(output).as_posix(),
            'sha256': expected_source_sha,
            'unchanged': True,
        },
        'files_source': {
            'path': 'pdf-m3/files-source.pdf',
            'sha256': expected_source_sha,
            'unchanged': True,
        },
        'annotations': {
            'path': (retained_library / annotations.name).relative_to(output).as_posix(),
            'sha256': sha(annotations),
        },
        'export': {
            'original_name': exported.name,
            'actual_location': export_description,
            'path': exported_copy.relative_to(output).as_posix(),
            'sha256': sha(exported),
            'bytes': exported.stat().st_size,
        },
        'cancelled_export': {'matching_files': cancelled, 'without_file': True},
        'fixture_directory_files': provider_files,
        'searched_roots': [location for location, _ in search_roots],
    }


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
        from ios_pdf_picker_fixture import (
            ios_pdf_picker_backup_directory, prepare_ios_pdf_picker_fixture)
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
        report['stage'] = 'pdf_picker_fixture'
        pdf_source_sha = prepare_ios_pdf_picker_fixture(device)
        report['pdf_picker_fixture_sha256'] = pdf_source_sha
        report['stage'] = 'ordinary_app_ui_tests'
        container = Path(capture('xcrun', 'simctl', 'get_app_container', device, 'dev.notecore.preview', 'data').strip())
        notes = container / 'Documents/PreviewNotes'
        legacy = {p.name: sha(p) for p in notes.glob('*.ncp')}
        originals = {p.name: sha(p) for p in sql_checkpoints(notes, OUTPUT).glob('*.ncp')}
        ui_result = OUTPUT / 'ui.xcresult'
        ui_command = ['xcodebuild', '-quiet', '-project', 'ios-app/NoteCorePreview.xcodeproj',
            '-scheme', 'NoteCorePreview', '-sdk', 'iphonesimulator', '-destination', 'platform=iOS Simulator,id=' + device,
            '-derivedDataPath', str(OUTPUT / 'xcode'), 'CODE_SIGNING_ALLOWED=NO',
            '-resultBundlePath', str(ui_result), '-collect-test-diagnostics', 'never',
            '-only-testing:NoteCorePreviewUITests', '-parallel-testing-enabled', 'NO', 'test']
        try:
            stop = Event()
            with ThreadPoolExecutor(max_workers=1) as pool:
                observer = pool.submit(observe_checkpoint, device, capture, originals, OUTPUT, stop)
                try:
                    run('ordinary-ui', ui_command, 900)
                finally:
                    stop.set()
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
        report['stage'] = 'pdf_m3_evidence'
        pdf_m3_evidence = collect_pdf_m3_evidence(
            container, ios_pdf_picker_backup_directory(device), OUTPUT, pdf_source_sha)
        notes = container / 'Documents/PreviewNotes'
        assert {p.name: sha(p) for p in notes.glob('*.ncp')} == legacy, 'Legacy NCP files changed'
        assert (notes / 'notecore.sqlite').is_file(), 'Missing unified store'
        after, added_notes = ordinary_ui_notes(sql_checkpoints(notes, OUTPUT), originals)
        actual_file, lines = added_notes['AppleUI']
        report['stage'] = 'ordinary_app_checkpoint_comparison'
        before_digest = verify_restart_snapshot(observer.result(), actual_file)
        pen_note, _ = added_notes['PenSlotUI']
        pages = [line for line in lines if line[0] == 'G']
        strokes = [line for line in lines if line[0] == 'S']
        assert len(pages) == 2 and len(strokes) == 3
        assert [sum(s[2] == page[2] for s in strokes) for page in pages] == [2, 1]
        assert all(int(s[8]) > 1 for s in strokes), 'No real dragged sample sequences'
        (OUTPUT / 'ordinary-ui-note.ncp').write_bytes(actual_file.read_bytes())
        (OUTPUT / 'ordinary-ui-pen-note.ncp').write_bytes(pen_note.read_bytes())
        report['ordinary_ui'] = {'tests': len(expected_ui), 'checks': sorted(expected_ui), 'summary': ui_summary,
            'pdf_m3': pdf_m3_evidence,
            'original_files_sha256': originals, 'final_files_sha256': after,
            'pre_termination_sha256': before_digest, 'saved_note_sha256': sha(actual_file), 'pen_note_sha256': sha(pen_note),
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
