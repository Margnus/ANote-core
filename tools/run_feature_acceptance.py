#!/usr/bin/env python3
"""Run the simulator feature acceptance matrix on Android and iOS."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import plistlib
import re
import shlex
import shutil
import subprocess
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

from mobile_sqlite_s2_fixture import pinned_bodies
from verify_sqlite_s2_checkpoint import assets

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
           or Path.home() / 'Library/Android/sdk')
ADB = SDK / 'platform-tools' / 'adb'
EMULATOR = SDK / 'emulator' / 'emulator'
AVD = 'NoteCorePreview'
ANDROID_SERIAL = 'emulator-5554'
IOS_UDID = '7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0'
REPORT_ROOT = ROOT / 'reports' / 'simulator-feature-acceptance'
RECOVERY_REPORT = ROOT / 'reports' / 'view-pending-process.json'
S2_INPUT = ROOT / 'build' / 's2-checkpoint-input'
ANDROID_STATUS = {
    'title_contract': 'title', 'preview_edit': 'edit', 'input_batches': 'input',
    'tool_terminal': 'tool_terminal', 'recovery_open_budget': 'recovery_open_budget',
    'catalog_retry': 'catalog_retry', 'minimum_api': 'minimum_api',
    'storage_retention': 'storage', 'owner_retirement': 'owner',
    'mixed_tile_dependencies': 'mixed_tile', 'image_ownership': 'image_owner',
    'font_fallback': 'font', 'pdf_geometry': 'pdf', 'pdf_import_reader': 'pdf_preview',
    'mixed_s2_surface': 'mixed_s2',
}

DEFAULT_JAVA_HOME = Path.home() / 'Library/Java/JavaVirtualMachines/jbr-17.0.14/Contents/Home'
GRADLE_USER_HOME = Path(os.environ.get('GRADLE_USER_HOME') or Path.home() / '.gradle')

FEATURES = [
    # Android instrumentation cases
    {'id': 'android-title-contract', 'name': '笔记标题契约', 'platform': 'android', 'group': '基础笔记', 'case': 'title_contract'},
    {'id': 'android-preview-edit', 'name': '预览编辑', 'platform': 'android', 'group': '基础笔记', 'case': 'preview_edit'},
    {'id': 'android-input-batches', 'name': '输入批次', 'platform': 'android', 'group': '输入与工具', 'case': 'input_batches'},
    {'id': 'android-tool-terminal', 'name': '工具抬手终点', 'platform': 'android', 'group': '输入与工具', 'case': 'tool_terminal'},
    {'id': 'android-recovery-open-budget', 'name': '恢复打开预算', 'platform': 'android', 'group': '恢复与存储', 'case': 'recovery_open_budget'},
    {'id': 'android-catalog-retry', 'name': '资料库重试', 'platform': 'android', 'group': '资料库', 'case': 'catalog_retry'},
    {'id': 'android-minimum-api', 'name': '最低 API 兼容', 'platform': 'android', 'group': '平台与兼容', 'case': 'minimum_api'},
    {'id': 'android-storage-retention', 'name': '存储保留', 'platform': 'android', 'group': '恢复与存储', 'case': 'storage_retention'},
    {'id': 'android-owner-retirement', 'name': 'Owner 退休', 'platform': 'android', 'group': '恢复与存储', 'case': 'owner_retirement'},
    {'id': 'android-mixed-tile-dependencies', 'name': '混排瓦片依赖', 'platform': 'android', 'group': '混排与平台', 'case': 'mixed_tile_dependencies'},
    {'id': 'android-image-ownership', 'name': '图片所有权', 'platform': 'android', 'group': '混排与平台', 'case': 'image_ownership'},
    {'id': 'android-font-fallback', 'name': '字体回退', 'platform': 'android', 'group': '混排与平台', 'case': 'font_fallback'},
    {'id': 'android-pdf-geometry', 'name': 'PDF 几何', 'platform': 'android', 'group': 'PDF', 'case': 'pdf_geometry'},
    {'id': 'android-pdf-import-reader', 'name': 'PDF 副本校验 / 翻页 / 批注 / 范围导出', 'platform': 'android', 'group': 'PDF', 'case': 'pdf_import_reader'},
    {'id': 'android-mixed-s2-surface', 'name': '混排 S2 表面', 'platform': 'android', 'group': '混排与平台', 'case': 'mixed_s2_surface'},
    # iOS XCTest / UI test cases
    {'id': 'ios-pen-slot-attributes', 'name': '笔槽属性持久化', 'platform': 'ios', 'group': '笔槽与笔刷',
     'test': 'NoteCorePreviewUITests/PreviewJourneyUITests/testPenSlotAttributesPersistAcrossProcessRestart'},
    {'id': 'ios-two-page-ink-history', 'name': '双页书写 / 撤销重做 / 后台保存 / 进程重开', 'platform': 'ios', 'group': '基础笔记',
     'test': 'NoteCorePreviewUITests/PreviewJourneyUITests/testTwoPageInkHistoryBackgroundSaveAndProcessReopen'},
    {'id': 'ios-highlighter-reopen', 'name': '荧光笔保存重开', 'platform': 'ios', 'group': '笔槽与笔刷',
     'test': 'NoteCorePreviewTests/PagedHostTests/testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk'},
    {'id': 'ios-eraser-batch', 'name': '橡皮超限批次', 'platform': 'ios', 'group': '输入与工具',
     'test': 'NoteCorePreviewTests/PagedHostTests/testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit'},
    {'id': 'ios-lasso-move', 'name': '套索移动 / 撤销重做 / 重开', 'platform': 'ios', 'group': '输入与工具',
     'test': 'NoteCorePreviewTests/PagedHostTests/testLassoMoveCanUndoRedoAndSurvivesModelReopen'},
    {'id': 'ios-tool-gestures-up', 'name': '工具抬手合并触点', 'platform': 'ios', 'group': '输入与工具',
     'test': 'NoteCorePreviewTests/PagedHostTests/testToolGesturesConsumeUpWithoutMove'},
    {'id': 'ios-coalesced-input', 'name': '合并输入采样', 'platform': 'ios', 'group': '输入与工具',
     'test': 'NoteCorePreviewTests/PagedHostTests/testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions'},
    {'id': 'ios-producer-batch', 'name': '最大 producer 批次', 'platform': 'ios', 'group': '输入与工具',
     'test': 'NoteCorePreviewTests/PagedHostTests/testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery'},
    {'id': 'ios-paged-save-close', 'name': '分页保存与新 owner 读取', 'platform': 'ios', 'group': '恢复与存储',
     'test': 'NoteCorePreviewTests/PagedHostTests/testPagedSaveCloseAndNewOwnerReadAllPages'},
    {'id': 'ios-pdf-import-reader', 'name': 'PDF 副本校验 / 翻页 / 批注 / 范围导出', 'platform': 'ios', 'group': 'PDF',
     'test': 'NoteCorePreviewTests/PagedHostTests/testPDFPreviewImportValidationAndReaderPaging'},
    {'id': 'ios-pdf-system-picker', 'name': 'iOS 系统文件选择器 / 批注 / 范围导出 / 进程重开', 'platform': 'ios', 'group': 'PDF',
     'test': 'NoteCorePreviewUITests/PreviewJourneyUITests/testPDFSystemPickerImportAndReopen',
     'requires_pdf_picker_fixture': True},
    {'id': 'ios-android-file-import-export', 'name': 'Android 文件导入 / 导出', 'platform': 'ios', 'group': '资料库与导入导出',
     'test': 'NoteCorePreviewTests/PagedHostTests/testActualAndroidFileImportsFreshIdsAndExportsAllPages'},
    {'id': 'ios-import-departed-window', 'name': '离开窗口后的导入', 'platform': 'ios', 'group': '资料库与导入导出',
     'test': 'NoteCorePreviewTests/PagedHostTests/testImportFromDepartedWindowSavesCopyForLibraryReopen'},
    {'id': 'ios-late-import-open', 'name': '迟到导入不能替换活动 owner', 'platform': 'ios', 'group': '资料库与导入导出',
     'test': 'NoteCorePreviewTests/PagedHostTests/testLateImportCannotReplaceNewActiveOwner'},
    {'id': 'ios-late-open', 'name': '迟到打开不能替换活动 owner', 'platform': 'ios', 'group': '资料库与导入导出',
     'test': 'NoteCorePreviewTests/PagedHostTests/testLateOpenCannotReplaceNewActiveOwner'},
]

QUICK_IDS = [
    'android-title-contract',
    'android-preview-edit',
    'android-input-batches',
    'android-tool-terminal',
    'ios-pen-slot-attributes',
    'ios-two-page-ink-history',
    'ios-highlighter-reopen',
    'ios-eraser-batch',
]


def write_text(path, value):
    with path.open('w', encoding='utf-8', newline='\n') as stream:
        stream.write(value)


def command_text(command):
    return shlex.join(str(item) for item in command)


def run(command, *, cwd=None, env=None, timeout=None):
    return subprocess.run(command, cwd=cwd, env=env, timeout=timeout, text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


def select_java_home():
    candidates = []
    if os.environ.get('JAVA_HOME'):
        candidates.append(Path(os.environ['JAVA_HOME']))
    if DEFAULT_JAVA_HOME not in candidates:
        candidates.append(DEFAULT_JAVA_HOME)
    for candidate in candidates:
        java = candidate / 'bin' / 'java'
        if not java.is_file():
            continue
        result = run([java, '-version'], timeout=20)
        match = re.search(r'version "(\d+)(?:\.(\d+))?', result.stdout)
        if not match:
            continue
        feature = int(match.group(1))
        major = int(match.group(2)) if feature == 1 and match.group(2) else feature
        if major >= 11:
            return candidate
    raise RuntimeError('Android build requires JDK 11 or newer; set JAVA_HOME accordingly')


def ensure_android(serial, output_dir, build=True, needs_s2=False):
    devices = run([ADB, 'devices'], timeout=20)
    devices.check_returncode()
    connected = {fields[0] for line in devices.stdout.splitlines()
                 if len(fields := line.split()) >= 2 and fields[1] == 'device'}
    emulator = None
    if serial not in connected:
        if serial != ANDROID_SERIAL:
            raise RuntimeError(f'Android emulator {serial} is not connected')
        print(f'[*] Starting Android AVD {AVD}...', flush=True)
        env = {**os.environ, 'ANDROID_AVD_HOME': str(ROOT / '.android-avd'),
               'ANDROID_SDK_ROOT': str(SDK)}
        with (output_dir / 'android-emulator.log').open('wb') as log:
            emulator = subprocess.Popen(
                [EMULATOR, '-avd', AVD, '-no-window', '-no-audio', '-no-boot-anim',
                 '-gpu', 'swiftshader_indirect', '-no-snapshot', '-read-only', '-port', '5554'],
                cwd=ROOT, env=env, start_new_session=True, stdout=log, stderr=subprocess.STDOUT)
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        if emulator is not None and emulator.poll() is not None:
            raise RuntimeError('Android emulator exited. See android-emulator.log')
        state = run([ADB, '-s', serial, 'shell', 'getprop', 'sys.boot_completed'], timeout=20)
        if state.returncode == 0 and state.stdout.strip() == '1':
            break
        time.sleep(1)
    else:
        raise RuntimeError('Android emulator did not boot')

    def prop(name):
        result = run([ADB, '-s', serial, 'shell', 'getprop', name], timeout=20)
        result.check_returncode()
        return result.stdout.strip()

    avd_name = prop('ro.boot.qemu.avd_name')
    if not avd_name or (serial == ANDROID_SERIAL and avd_name != AVD):
        raise RuntimeError(f'Unexpected Android AVD on {serial}: {avd_name!r}')
    api = int(prop('ro.build.version.sdk'))
    print(f'[*] Android emulator {avd_name} (API {api}) is ready', flush=True)

    if build:
        print('[*] Building Android debug and androidTest APKs...')
        env = os.environ.copy()
        env['JAVA_HOME'] = str(select_java_home())
        env['GRADLE_USER_HOME'] = str(GRADLE_USER_HOME)
        tasks = [':android-app:assembleDebug', ':android-app:assembleDebugAndroidTest']
        if needs_s2:
            tasks.append(':shared-core:generateS2CheckpointFixtures')
        result = run(['./gradlew', *tasks, '-PenableAndroidTargets=true', '--offline', '--console=plain'],
                     cwd=ROOT, env=env, timeout=1200)
        write_text(output_dir / 'android-build.log', result.stdout)
        if result.returncode:
            raise RuntimeError(f'Android build failed: {result.stdout[-2000:]}')
    debug_apk = ROOT / 'android-app/build/outputs/apk/debug/android-app-debug.apk'
    test_apk = ROOT / 'android-app/build/outputs/apk/androidTest/debug/android-app-debug-androidTest.apk'
    print('[*] Installing Android APKs...')
    artifacts = {}
    for apk in (debug_apk, test_apk):
        result = run([ADB, '-s', serial, 'install', '-r', apk], timeout=300)
        write_text(output_dir / f'{apk.name}.install.log', result.stdout)
        if result.returncode or 'Success' not in result.stdout.splitlines():
            raise RuntimeError(f'Failed to install {apk.name}: {result.stdout[-2000:]}')
        artifacts[apk.name] = hashlib.sha256(apk.read_bytes()).hexdigest()
    return {'serial': serial, 'avd': avd_name, 'api': api, 'apk_sha256': artifacts}


def ensure_ios(output_dir):
    print(f'[*] Ensuring iOS simulator {IOS_UDID} is booted...', flush=True)
    result = run(['xcrun', 'simctl', 'bootstatus', IOS_UDID, '-b'], timeout=300)
    write_text(output_dir / 'ios-boot.log', result.stdout)
    if result.returncode:
        raise RuntimeError(f'iOS simulator did not boot: {result.stdout[-2000:]}')
    return {'udid': IOS_UDID}


def prepare_ios_pdf_picker_fixture():
    """Place the fixed PDF in the simulator's local Files provider, without touching unrelated files."""
    expected = '8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee'
    source = ROOT / 'android-app/src/androidTest/assets/pdf/crop-rotations.pdf'
    if hashlib.sha256(source.read_bytes()).hexdigest() != expected:
        raise RuntimeError('PDF picker fixture does not match the four-page acceptance digest')
    group_root = (Path.home() / 'Library/Developer/CoreSimulator/Devices' / IOS_UDID /
                  'data/Containers/Shared/AppGroup')
    stores = []
    for metadata in group_root.glob('*/.com.apple.mobile_container_manager.metadata.plist'):
        with metadata.open('rb') as stream:
            identifier = plistlib.load(stream).get('MCMMetadataIdentifier')
        if identifier == 'group.com.apple.FileProvider.LocalStorage':
            stores.append(metadata.parent / 'File Provider Storage')
    if len(stores) != 1 or not stores[0].is_dir():
        raise RuntimeError(f'Expected one local Files provider store, found {stores}')
    target_directory = stores[0] / 'NoteCore-UI-Backup'
    target_directory.mkdir(parents=True, exist_ok=True)
    target = target_directory / 'notecore-pdf-picker.pdf'
    if target.exists():
        digest = hashlib.sha256(target.read_bytes()).hexdigest()
        if digest != expected:
            raise RuntimeError(f'Refusing to replace unrelated existing picker fixture: {target} ({digest})')
    else:
        shutil.copy2(source, target)
    if hashlib.sha256(target.read_bytes()).hexdigest() != expected:
        raise RuntimeError('Failed to publish the PDF picker fixture')
    print(f'[*] iOS Files fixture ready: {target}', flush=True)


def stage_s2(serial):
    body_hash = pinned_bodies(S2_INPUT)['before']['sha256']
    files = {'body': (S2_INPUT / 's2-before.bin', body_hash)}
    files.update({digest: (ROOT / 'fixtures' / 'image-orientation' / entry['file'], digest)
                  for digest, (_, entry) in assets().items()})
    shell = [ADB, '-s', serial]
    owner = ['run-as', 'dev.notecore.preview']
    run([*shell, 'shell', *owner, 'mkdir', '-p', 'cache/mixed-s2'], timeout=30).check_returncode()
    transfer = '/data/local/tmp/notecore-feature-' + uuid.uuid4().hex
    try:
        for name, (source, digest) in files.items():
            target = 'cache/mixed-s2/' + name
            run([*shell, 'push', source, transfer], timeout=120).check_returncode()
            run([*shell, 'shell', *owner, 'cp', transfer, target], timeout=30).check_returncode()
            result = run([*shell, 'shell', *owner, 'sha256sum', target], timeout=30)
            if result.returncode or result.stdout.split() != [digest, target]:
                raise RuntimeError(f'Failed to verify staged S2 file {name}: {result.stdout}')
    finally:
        run([*shell, 'shell', 'rm', '-f', transfer], timeout=30)
    return body_hash


def android_command(feature, serial):
    case = feature['case']
    command = [ADB, '-s', serial, 'shell', 'am', 'instrument', '-w', '-r',
               '-e', 'notecore_case', case]
    if case == 'recovery_open_budget':
        evidence = json.loads(RECOVERY_REPORT.read_text(encoding='utf-8'))['evidence_sha256']
        fixture, = (path for path in evidence if path.endswith('/prepare.ncp'))
        data = (ROOT / fixture).read_bytes()
        if hashlib.sha256(data).hexdigest() != evidence[fixture]:
            raise RuntimeError(f'Recovery fixture differs from the recorded digest: {fixture}')
        command.extend(['-e', 'recovery_open_base64', base64.b64encode(data).decode('ascii')])
    return command + ['dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation']


def ios_command(feature):
    return ['xcodebuild', 'test', '-project', 'ios-app/NoteCorePreview.xcodeproj',
            '-scheme', 'NoteCorePreview', '-destination', f'id={IOS_UDID}',
            '-derivedDataPath', 'ios-app/build', '-parallel-testing-enabled', 'NO',
            'CODE_SIGNING_ALLOWED=NO', f"-only-testing:{feature['test']}"]


def passed_feature(feature, output):
    if feature['platform'] == 'android':
        marker = f"INSTRUMENTATION_RESULT: {ANDROID_STATUS[feature['case']]}_status=passed"
        final_codes = re.findall(r'^INSTRUMENTATION_CODE: (.+)$', output, re.MULTILINE)
        return final_codes == ['-1'] and marker in output.splitlines()
    _, suite, method = feature['test'].split('/')
    completed = re.search(rf"^Test Case '-\[[^ ]*\b{re.escape(suite)} {re.escape(method)}\]' passed \(",
                          output, re.MULTILINE)
    return completed is not None and '** TEST SUCCEEDED **' in output.splitlines()


def execute_feature(feature, output_dir, target, blocked_reason):
    started = datetime.now(timezone.utc)
    print(f"[{feature['id']}] {feature['name']} ...", flush=True)
    command = []
    returncode = None
    log_path = output_dir / f"{feature['id']}.log"
    try:
        if blocked_reason:
            raise RuntimeError(blocked_reason)
        if feature['platform'] == 'android':
            if feature['case'] == 'minimum_api' and target['api'] not in (26, 32):
                raise RuntimeError(f"Minimum API requires Android API 26 or 32, found {target['api']}")
            if feature['case'] == 'mixed_s2_surface':
                target['s2_body_sha256'] = stage_s2(target['serial'])
            command = android_command(feature, target['serial'])
        else:
            if feature.get('requires_pdf_picker_fixture'):
                prepare_ios_pdf_picker_fixture()
            command = ios_command(feature)
        with log_path.open('wb') as stream:
            result = subprocess.run(command, cwd=ROOT, timeout=1800,
                                    stdout=stream, stderr=subprocess.STDOUT)
        returncode = result.returncode
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        with log_path.open('a', encoding='utf-8', newline='\n') as stream:
            stream.write(f'\n{error}\n')
    output = log_path.read_text(encoding='utf-8', errors='replace')
    passed = returncode == 0 and passed_feature(feature, output)
    finished = datetime.now(timezone.utc)
    return {
        'id': feature['id'],
        'name': feature['name'],
        'platform': feature['platform'],
        'group': feature['group'],
        'command': command_text(command),
        'started_at': started.isoformat(),
        'finished_at': finished.isoformat(),
        'duration_seconds': round((finished - started).total_seconds(), 3),
        'returncode': returncode,
        'passed': passed,
        'log': log_path.relative_to(ROOT).as_posix(),
        'summary': output[-1000:],
    }


def write_reports(results, output_dir, targets, source_commit, *, expected_total=None, complete=True):
    json_path = output_dir / 'report.json'
    markdown_path = output_dir / 'report.md'
    total = len(results) if expected_total is None else expected_total
    payload = {
        'schema': 'simulator-feature-acceptance-1',
        'status': ('passed' if all(item['passed'] for item in results) else 'failed')
                  if complete else 'running',
        'generated_at': datetime.now(timezone.utc).isoformat(),
        'source_commit': source_commit,
        'targets': targets,
        'complete': complete,
        'total': total,
        'completed': len(results),
        'passed': sum(item['passed'] for item in results),
        'failed': sum(not item['passed'] for item in results),
        'results': results,
    }
    write_text(json_path, json.dumps(payload, ensure_ascii=False, indent=2) + '\n')
    lines = [
        '# 模拟器功能验收报告',
        '',
        f'- 生成时间：{payload["generated_at"]}',
        f'- 状态：{payload["status"]}',
        f'- 总功能点：{payload["total"]}',
        f'- 已完成：{payload["completed"]}',
        f'- 通过：{payload["passed"]}',
        f'- 失败：{payload["failed"]}',
        '',
        '| 编号 | 平台 | 功能点 | 结果 | 耗时 |',
        '|---|---|---|---|---|',
    ]
    for item in results:
        status = '✅' if item['passed'] else '❌'
        lines.append(f"| {item['id']} | {item['platform']} | {item['name']} | {status} | {item['duration_seconds']}s |")
    lines.extend(['', '## 命令与日志', ''])
    for item in results:
        lines.append(f"- `{item['id']}`：`{item['command']}`")
        lines.append(f"  - 日志：`{item['log']}`")
    write_text(markdown_path, '\n'.join(lines) + '\n')
    return json_path, markdown_path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--list', action='store_true', help='list feature points')
    parser.add_argument('--platform', choices=('android', 'ios'))
    parser.add_argument('--case', action='append', help='one or more feature ids')
    parser.add_argument('--quick', action='store_true', help='run a representative subset')
    parser.add_argument('--android-serial', default=ANDROID_SERIAL, help='Android emulator serial')
    parser.add_argument('--no-build', action='store_true', help='skip Android APK build')
    args = parser.parse_args()

    if args.list:
        for feature in FEATURES:
            print(f"{feature['id']}\t{feature['platform']}\t{feature['name']}")
        return

    if not re.fullmatch(r'emulator-[0-9]+', args.android_serial):
        parser.error('--android-serial must refer to an emulator')
    selected = FEATURES
    if not args.case and args.android_serial == ANDROID_SERIAL:
        selected = [feature for feature in selected if feature['id'] != 'android-minimum-api']
    if args.quick:
        selected = [feature for feature in FEATURES if feature['id'] in QUICK_IDS]
    if args.platform:
        selected = [feature for feature in selected if feature['platform'] == args.platform]
    if args.case:
        wanted = set(args.case)
        selected = [feature for feature in selected if feature['id'] in wanted]
        missing = wanted - {feature['id'] for feature in selected}
        if missing:
            parser.error(f'Unknown feature ids: {", ".join(sorted(missing))}')
    if not selected:
        parser.error('No feature points selected')

    timestamp = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S-%fZ')
    output_dir = REPORT_ROOT / timestamp
    output_dir.mkdir(parents=True, exist_ok=False)
    source_commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()

    targets = {}
    setup_errors = {}
    needs_s2 = any(feature['id'] == 'android-mixed-s2-surface' for feature in selected)
    for platform in dict.fromkeys(feature['platform'] for feature in selected):
        try:
            targets[platform] = (ensure_android(args.android_serial, output_dir,
                                                build=not args.no_build, needs_s2=needs_s2)
                                 if platform == 'android' else ensure_ios(output_dir))
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
            setup_errors[platform] = f'{platform} setup failed: {error}'

    results = []
    json_path, markdown_path = write_reports(
        results, output_dir, targets, source_commit,
        expected_total=len(selected), complete=False)
    for index, feature in enumerate(selected):
        results.append(execute_feature(
            feature, output_dir, targets.get(feature['platform']),
            setup_errors.get(feature['platform'])))
        json_path, markdown_path = write_reports(
            results, output_dir, targets, source_commit,
            expected_total=len(selected), complete=index == len(selected) - 1)
    failed = [item for item in results if not item['passed']]
    print()
    print(f'[*] Report: {json_path}')
    print(f'[*] Markdown: {markdown_path}')
    print(f"[*] Passed {sum(item['passed'] for item in results)}/{len(results)} feature points")
    if failed:
        print('[!] Failed feature points:')
        for item in failed:
            print(f"    - {item['id']}: {item['name']}")
        raise SystemExit(1)
    print('[*] All selected feature points passed')


if __name__ == '__main__':
    main()
