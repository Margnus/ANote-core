"""Run only on the clean, dedicated API 26 hosted emulator. Never archive raw UI or note data."""
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'build/b03-api26'
PACKAGE = 'dev.notecore.preview'
SERIAL = 'emulator-5554'
FIXTURE = ROOT / 'fixtures/transfer/android-paged-v2.ncp'
DIGEST = 'b5df828070ca8fd08e6a0465e80148c65e633a552bb6172189cd06264a2785c3'


def storage_summary(case, output):
    """Reject missing/duplicate markers and retain only known, non-content fields."""
    lines = output.splitlines()
    prefix = 'INSTRUMENTATION_RESULT: ' + case
    for marker, value in ((prefix + '_status=', 'passed'), ('INSTRUMENTATION_CODE: ', '-1')):
        if [line for line in lines if line.startswith(marker.rstrip())] != [marker + value]:
            raise ValueError('incomplete storage instrumentation result: ' + case)
    payload, = [line[len(prefix) + 1:] for line in lines if line.startswith(prefix + '=')]
    if case == 'sqlite_corrupt_open':
        if payload != 'generations=2 refused=2 original_preserved=true':
            raise ValueError('corruption protection not verified')
        return dict(generations=2, refused=2, original_preserved=True)
    if case != 'sqlite_large_blob':
        raise ValueError('unexpected storage case')
    data = json.loads(payload)
    flags = ('first_reopen', 'second_save_reopen', 'previous_restore', 'swapped_backup_verified')
    numbers = ('api', 'bytes', 'max_heap_bytes')
    if (not isinstance(data, dict) or any(type(data.get(k)) is not int for k in numbers)
            or data['api'] != 26 or data['bytes'] != 17 * 1024 * 1024 or data['max_heap_bytes'] <= 0
            or any(data.get(k) is not True for k in flags)):
        raise ValueError('incomplete large checkpoint verification')
    return {k: data[k] for k in (*numbers, *flags)}


def check_retry(output):
    lines = output.splitlines()
    results = [line for line in lines if line.startswith('INSTRUMENTATION_RESULT: sqlite_full_retry_status=')]
    codes = [line for line in lines if line.startswith('INSTRUMENTATION_CODE:')]
    if results != ['INSTRUMENTATION_RESULT: sqlite_full_retry_status=passed'] or codes != ['INSTRUMENTATION_CODE: -1']:
        raise ValueError('unexpected SQLite retry status or completion code')


def check_legacy_open(output):
    lines = output.splitlines()
    results = [line for line in lines if line.startswith('INSTRUMENTATION_RESULT: legacy_ncp_migration_status=')]
    codes = [line for line in lines if line.startswith('INSTRUMENTATION_CODE:')]
    if results != ['INSTRUMENTATION_RESULT: legacy_ncp_migration_status=passed'] or codes != ['INSTRUMENTATION_CODE: -1']:
        raise ValueError('unexpected legacy NCP migration status or completion code')


def legacy_open_summary(output):
    prefix = 'INSTRUMENTATION_RESULT: legacy_ncp_migration='
    payload, = [line[len(prefix):] for line in output.splitlines() if line.startswith(prefix)]
    data = json.loads(payload)
    if any(type(data.get(k)) is not int for k in ('api', 'revision', 'pages', 'strokes', 'backup_rows')):
        raise ValueError('invalid legacy NCP metrics')
    if (data['api'] != 26 or data['revision'] != 11 or data['pages'] != 3 or
            data['strokes'] != 3 or data['backup_rows'] != 0):
        raise ValueError('unexpected legacy NCP content or backup generation')
    flags = ('catalog_before_migration', 'source_bytes_preserved', 'checkpoint_bytes_exact',
             'origin_legacy_ncp', 'reopened_without_ncp', 'deleted_at_null', 'database_integrity_ok', 'unified_reopened_without_sources')
    if not all(data.get(k) is True for k in flags):
        raise ValueError('incomplete legacy NCP migration checks')
    return {k: data[k] for k in ('api', 'revision', 'pages', 'strokes', 'backup_rows', *flags)}


def legacy_path():
    data = FIXTURE.read_bytes()
    if hashlib.sha256(data).hexdigest() != DIGEST:
        raise ValueError('legacy input changed')
    identifier = data.decode('utf-8').splitlines()[1].split('\t')[1]
    if not re.fullmatch('[a-f0-9-]{36}', identifier):
        raise ValueError('invalid fixture ID')
    return 'files/preview-notes/' + identifier + '.ncp'


def retry_summary(output):
    prefix = 'INSTRUMENTATION_RESULT: sqlite_full_retry='
    payload, = [line[len(prefix):] for line in output.splitlines() if line.startswith(prefix)]
    data = json.loads(payload)
    if any(type(data.get(k)) is not int for k in ('api', 'maxPages', 'ackAfterFailure', 'retryAck')):
        raise ValueError('invalid SQLite metrics')
    if data['api'] != 26 or data['maxPages'] <= 0 or data['retryAck'] <= data['ackAfterFailure']:
        raise ValueError('invalid SQLite runtime or ACK sequence')
    flags = ('sqliteFullControl', 'retained', 'firstConnectionClosed', 'reopened')
    if not all(data.get(k) is True for k in flags):
        raise ValueError('incomplete SQLite checks')
    return {k: data[k] for k in ('api', 'maxPages', 'ackAfterFailure', 'retryAck', *flags)}


def crash_summary(log):
    """Keep exception types and app frames only; log messages may contain paths or document data."""
    lines = log.splitlines()
    crashes = []
    for index, line in enumerate(lines):
        if 'FATAL EXCEPTION' not in line:
            continue
        exceptions, frames = [], []
        for entry in lines[index:index + 60]:
            match = re.search(r'\b([A-Za-z_$][\w.$]*(?:Exception|Error))\b', entry)
            if match and 'AndroidRuntime' in entry and match.group(1) not in exceptions:
                exceptions.append(match.group(1))
            frame = re.search(r'\bat (dev\.notecore\.[\w.$]+\([^)]*\))', entry)
            if frame and frame.group(1) not in frames:
                frames.append(frame.group(1))
        crashes.append(dict(exceptions=exceptions[-4:], appFrames=frames[-12:]))
    return crashes[-3:]


def input_method_shown(log):
    """Extract only the boolean IME state; never retain the raw dumpsys output."""
    for key in ('mInputShown', 'mIsInputViewShown'):
        match = re.search(r'\b' + key + r'=(true|false)\b', log)
        if match:
            return match.group(1) == 'true'
    return None


def database_summary(path):
    """Query only metadata in a temporary private copy; never return IDs or checkpoints."""
    db = sqlite3.connect(path, timeout=5)
    try:
        integrity = db.execute('PRAGMA integrity_check').fetchall()
        rows = db.execute("""
            SELECT d.title, d.revision, d.deleted_at, d.origin, (SELECT sum(length(payload)) FROM checkpoint_segment WHERE document_id=d.id),
                   EXISTS(SELECT 1 FROM document_backup b WHERE b.document_id = d.id)
            FROM document d ORDER BY d.modified_at DESC
        """).fetchall()
        return {
            'integrity': 'ok' if integrity == [('ok',)] else 'failed',
            'rows': [{
                'titleSha256': hashlib.sha256(title.encode('utf-8')).hexdigest()[:16],
                'revision': revision,
                'deleted': deleted_at is not None,
                'origin': origin,
                'checkpointBytes': checkpoint_bytes,
                'hasPrevious': bool(has_previous),
            } for title, revision, deleted_at, origin, checkpoint_bytes, has_previous in rows],
        }
    finally:
        db.close()


def failure_diagnostics(adb, expected_title_hash=None):
    serial = SERIAL

    def run(*args):
        return subprocess.run([adb, '-s', serial, *args], stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=30, check=False)

    result = {}
    try:
        run('shell', 'uiautomator', 'dump', '/sdcard/B03-failure.xml')
        dumped = run('exec-out', 'cat', '/sdcard/B03-failure.xml').stdout
        tree = ET.fromstring(dumped)
        texts = [node.get('text', '') for node in tree.iter('node')]
        synthetic = []
        for node in tree.iter('node'):
            value = node.get('text', '')
            if not value.startswith(('NoteCorePaged_', '回收站 · NoteCorePaged_')):
                continue
            title = value.split('\n', 1)[0].removeprefix('回收站 · ').removesuffix('（未保存）')
            synthetic.append({
                'titleSha256': hashlib.sha256(title.encode('utf-8')).hexdigest()[:16],
                'unsaved': '（未保存）' in value.split('\n', 1)[0],
                'bounds': node.get('bounds'),
            })
        result['ui'] = {
            'appVisible': any(node.get('package') == PACKAGE for node in tree.iter('node')),
            'libraryVisible': '新建笔记' in texts and 'PDF 笔记（internal）' in texts,
            'editorVisible': any(node.get('content-desc', '').startswith('手写画布，')
                                 for node in tree.iter('node')),
            'syntheticRows': len(synthetic),
            'unsavedSyntheticRows': sum(row['unsaved'] for row in synthetic),
            'rows': synthetic,
            'expectedTitleSha256': expected_title_hash,
            'listViewBounds': [node.get('bounds') for node in tree.iter('node')
                               if node.get('class') == 'android.widget.ListView'][-2:],
            'focusedEditTexts': sum(node.get('class') == 'android.widget.EditText' and
                                    node.get('focused') == 'true' for node in tree.iter('node')),
            'catalogMessage': next((value for value in texts if value in {
                '正在读取笔记…', '暂时无法读取笔记，请稍后重试。', '还没有笔记，写下第一个想法。',
                '没有匹配标题的笔记。', '回收站是空的。',
            }), None),
        }
    except (OSError, subprocess.SubprocessError, ET.ParseError) as error:
        result['uiError'] = type(error).__name__
    try:
        process = run('shell', 'pidof', PACKAGE)
        result['processAlive'] = bool(process.stdout.decode('utf-8', 'replace').strip())
        log = run('logcat', '-d', '-v', 'brief').stdout.decode('utf-8', 'replace')
        result['crashes'] = crash_summary(log)
        ime = run('shell', 'dumpsys', 'input_method').stdout.decode('utf-8', 'replace')
        result['inputMethodShown'] = input_method_shown(ime)
    except (OSError, subprocess.SubprocessError) as error:
        result['logError'] = type(error).__name__
    try:
        # Stop the app before copying so WAL/journal files describe one recoverable state.
        run('shell', 'am', 'force-stop', PACKAGE)
        with tempfile.TemporaryDirectory(prefix='notecore-b03-db-') as directory:
            base = Path(directory) / 'notecore.sqlite'
            for suffix in ('', '-wal', '-shm', '-journal'):
                copied = run('exec-out', 'run-as', PACKAGE, 'cat',
                             'files/preview-notes/notecore.sqlite' + suffix)
                if copied.returncode == 0 and copied.stdout:
                    base.with_name(base.name + suffix).write_bytes(copied.stdout)
            if base.is_file():
                result['database'] = database_summary(str(base))
            else:
                result['databaseError'] = 'missing'
    except (OSError, sqlite3.Error, subprocess.SubprocessError) as error:
        result['databaseError'] = type(error).__name__
    return result


def verify(report):
    adb = str(Path(os.environ['ANDROID_HOME']) / 'platform-tools/adb')

    def device(*args, timeout=45, **kwargs):
        return subprocess.run([adb, '-s', SERIAL, *args], check=True, timeout=timeout,
                              stdout=subprocess.PIPE, **kwargs).stdout

    def shell(*args):
        return device('shell', *args).decode('utf-8').strip()

    def stage(label):
        report['stage'] = label
        print(label, flush=True)
        (OUTPUT / 'stage.txt').write_text(label + '\n', encoding='utf-8')

    stage('boot')
    device('wait-for-device', timeout=180)
    for _ in range(120):
        if shell('getprop', 'sys.boot_completed') == '1':
            break
        time.sleep(2)
    else:
        raise TimeoutError('boot')
    if device('emu', 'avd', 'name').splitlines()[:1] != [b'B03']:
        raise ValueError('unexpected AVD')
    for key, expected in [('ro.build.version.sdk', '26'), ('ro.product.cpu.abi', 'x86_64')]:
        if shell('getprop', key) != expected:
            raise ValueError('unexpected runtime ' + key)
        report[key] = expected
    stage('unlock')
    shell('input', 'keyevent', 'KEYCODE_WAKEUP')
    shell('input', 'keyevent', 'KEYCODE_MENU')
    shell('input', 'keyevent', 'HOME')
    shell('svc', 'power', 'stayon', 'true')
    shell('wm', 'size', '1080x1920')
    shell('wm', 'density', '360')
    shell('touch /sdcard/B03-write-probe && rm /sdcard/B03-write-probe')
    for _ in range(6):
        shell('input', 'keyevent', 'HOME')
        shell('uiautomator', 'dump', '/sdcard/B03-home.xml')
        if b'launcher' in device('exec-out', 'cat', '/sdcard/B03-home.xml').lower():
            break
        time.sleep(2)
    else:
        raise RuntimeError('launcher not visible after unlock')
    stage('install')
    for path in ['debug/android-app-debug.apk', 'androidTest/debug/android-app-debug-androidTest.apk']:
        apk = ROOT / 'android-app/build/outputs/apk' / path
        if b'Success' not in device('install', '-t', str(apk), timeout=120):
            raise RuntimeError('install failed')
        report[apk.name] = hashlib.sha256(apk.read_bytes()).hexdigest()
    stage('legacy_seed')
    target = legacy_path()
    shell('run-as', PACKAGE, 'mkdir', '-p', 'files/preview-notes')
    device('shell', '-T', f"run-as {PACKAGE} sh -c 'set -C; cat > {target}'", input=FIXTURE.read_bytes())

    def verify_legacy():
        if hashlib.sha256(device('exec-out', 'run-as', PACKAGE, 'cat', target)).hexdigest() != DIGEST:
            raise ValueError('legacy bytes differ')

    verify_legacy()
    report['fixture_sha256'] = DIGEST
    stage('alpha_library')
    try:
        result = subprocess.run([sys.executable, 'tools/android_paged_smoke.py', '--adb', adb, '--serial',
                                 SERIAL, '--alpha-library'], cwd=ROOT, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, timeout=900, check=True)
    except subprocess.CalledProcessError as error:
        if error.stderr:
            print(error.stderr.decode('utf-8', 'replace'), end='', file=sys.stderr)
        match = re.search(r'"expectedTitleSha256": "([0-9a-f]{16})"',
                          error.stderr.decode('utf-8', 'replace') if error.stderr else '')
        expected_hash = match.group(1) if match else None
        report['libraryExitCode'] = error.returncode
        report['failureDiagnostics'] = failure_diagnostics(adb, expected_hash)
        raise
    expected = dict(status='passed', notes=2, strokes=[2, 1], restored=True, pdf_library=True,
                    unchanged_legacy_files=1)
    if json.loads(result.stdout) != expected:
        raise ValueError('unexpected library result')
    report['library'] = expected
    stage('unified_reopen')
    result = subprocess.run([sys.executable, 'tools/android_paged_smoke.py', '--adb', adb, '--serial',
                             SERIAL, '--reopen-only'], cwd=ROOT, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=900, check=True)
    reopened = json.loads(result.stdout)
    if not (reopened.get('status') == 'passed' and reopened.get('restored') is True
            and reopened.get('process_changed') is True and reopened.get('pages') == 2
            and reopened.get('strokes') == 2 and reopened.get('sha256') != reopened.get('previous_sha256')
            and all(re.fullmatch('[0-9a-f]{64}', reopened.get(k, '')) for k in ('sha256', 'previous_sha256'))):
        raise ValueError('unified recovery not verified')
    report['unified_reopen'] = reopened
    stage('legacy_ncp_open')
    legacy_id = Path(legacy_path()).stem
    output = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'notecore_case', 'legacy_ncp_migration',
                    '-e', 'legacy_ncp_id', legacy_id, '-e', 'legacy_ncp_sha256', DIGEST,
                    PACKAGE + '.test/dev.notecore.app.ViewportInstrumentation', timeout=180).decode('utf-8')
    report['diagnostics'] = re.findall(
        r'INSTRUMENTATION_CODE: -?\d+|[a-zA-Z]+(?:Exception|Error)|[A-Za-z]+\.kt:\d+', output)[-10:]
    check_legacy_open(output)
    report['legacy_ncp_migration'] = legacy_open_summary(output)
    stage('sqlite_full_retry')
    output = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'notecore_case', 'sqlite_full_retry',
                    PACKAGE + '.test/dev.notecore.app.ViewportInstrumentation', timeout=180).decode('utf-8')
    report['diagnostics'] = re.findall(
        r'INSTRUMENTATION_CODE: -?\d+|[a-zA-Z]+(?:Exception|Error)|[A-Za-z]+\.kt:\d+', output)[-10:]
    check_retry(output)
    report['sqlite_full_retry'] = retry_summary(output)
    for case in ('sqlite_corrupt_open', 'sqlite_large_blob'):
        stage(case)
        output = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'notecore_case', case,
                        PACKAGE + '.test/dev.notecore.app.ViewportInstrumentation', timeout=180).decode('utf-8')
        report['diagnostics'] = re.findall(
            r'INSTRUMENTATION_CODE: -?\d+|[a-zA-Z]+(?:Exception|Error)|[A-Za-z]+\.kt:\d+', output)[-10:]
        report[case] = storage_summary(case, output)
    stage('legacy_recheck')
    verify_legacy()
    stage('passed')


def main():
    if os.environ.get('GITHUB_REF') != 'refs/heads/integration/b03-api26' or os.environ.get('GITHUB_ACTIONS') != 'true':
        raise RuntimeError('B03 requires the isolated hosted workflow')
    report = dict(commit=os.environ['GITHUB_SHA'], run_id=os.environ['GITHUB_RUN_ID'], status='failed')
    OUTPUT.mkdir(parents=True, exist_ok=True)
    try:
        verify(report)
        report['status'] = 'passed'
    except Exception as error:
        report['error_type'] = type(error).__name__
        raise
    finally:
        summary = json.dumps(report, indent=2)
        (OUTPUT / 'report.json').write_text(summary + '\n', encoding='utf-8')
        print(summary)
        with Path(os.environ['GITHUB_STEP_SUMMARY']).open('a', encoding='utf-8') as stream:
            stream.write('### B03 API 26\n\n```json\n' + summary + '\n```\n')


if __name__ == '__main__':
    main()
