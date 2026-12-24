#!/usr/bin/env python3
"""Thin facade for NoteCore verification, launch, drive, observe, and cleanup.

Standard-library only. Lives under .agents/skills/verify-notecore/ so adding or
editing this helper does not invalidate tools/*.py bindings in gradle-verification.sha256.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
PACKAGE = 'dev.notecore.preview'
MAIN_ACTIVITY = 'dev.notecore.app.MainActivity'
NOTES_DIR = 'files/preview-notes'
SQLITE_DB_NAME = 'notecore.sqlite'
SQLITE_SUFFIXES = ('', '-wal', '-journal')
APK_PATH = ROOT / 'dist' / 'NoteCore-0.1.0-preview.apk'
IOS_APP_PATH = ROOT / 'ios-app' / 'build' / 'Build' / 'Products' / 'Debug-iphonesimulator' / 'NoteCorePreview.app'


def ensure_repo_root() -> bool:
    return (ROOT / 'settings.gradle.kts').is_file() and (ROOT / 'tools').is_dir()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def exe_name(base: str) -> str:
    return base + '.exe' if os.name == 'nt' else base


def parse_java_major(version_text: str) -> int | None:
    match = re.search(r'version\s+"(\d+)(?:\.(\d+))?', version_text)
    if not match:
        return None
    major = int(match.group(1))
    if major == 1 and match.group(2):
        return int(match.group(2))
    return major


def inspect_jdk(java_home: Path) -> dict:
    java_bin = java_home / 'bin' / exe_name('java')
    jlink_bin = java_home / 'bin' / exe_name('jlink')
    info = {
        'path': str(java_home),
        'exists': java_home.is_dir(),
        'java_present': java_bin.is_file(),
        'jlink_present': jlink_bin.is_file(),
        'major_version': None,
        'version_line': None,
        'jdk17_ready': False,
    }
    if not java_bin.is_file():
        return info
    try:
        proc = subprocess.run(
            [str(java_bin), '-version'],
            capture_output=True,
            text=True,
            encoding='utf-8',
            errors='replace',
            timeout=15,
        )
        combined = (proc.stderr or '') + '\n' + (proc.stdout or '')
        first_line = next((line.strip() for line in combined.splitlines() if line.strip()), '')
        info['version_line'] = first_line
        major = parse_java_major(combined)
        info['major_version'] = major
        info['jdk17_ready'] = major == 17 and info['jlink_present']
    except (OSError, subprocess.SubprocessError) as exc:
        info['version_line'] = f'error: {exc}'
    return info


def discover_jdk17() -> list[dict]:
    search_roots = [
        Path.home() / '.jdks',
        Path(r'C:\Program Files\Java'),
        Path(r'C:\Program Files\Android\Android Studio\jbr'),
        Path('/Library/Java/JavaVirtualMachines'),
        Path.home() / 'Library' / 'Java' / 'JavaVirtualMachines',
    ]
    seen: set[str] = set()
    found: list[dict] = []
    candidates: list[Path] = []
    for base in search_roots:
        if not base.is_dir():
            continue
        candidates.append(base)
        candidates.append(base / 'Contents' / 'Home')
        try:
            for child in sorted(base.iterdir()):
                if child.is_dir():
                    candidates.append(child)
                    candidates.append(child / 'Contents' / 'Home')
        except OSError:
            continue
    for cand in candidates:
        key = str(cand.resolve()) if cand.exists() else str(cand)
        if key in seen or not cand.is_dir():
            continue
        if not (cand / 'bin' / exe_name('java')).is_file():
            continue
        seen.add(key)
        info = inspect_jdk(cand)
        if info['jdk17_ready']:
            found.append(info)
    return found


def resolve_adb(explicit: str | None = None) -> str | None:
    if explicit:
        return explicit if Path(explicit).is_file() or shutil.which(explicit) else None
    from_path = shutil.which('adb')
    if from_path:
        return from_path
    adb_exe = exe_name('adb')
    for env_key in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        val = os.environ.get(env_key)
        if val:
            candidate = Path(val) / 'platform-tools' / adb_exe
            if candidate.is_file():
                return str(candidate)
    fallback = Path(r'H:\work\android-sdk-windows\platform-tools\adb.exe')
    if fallback.is_file():
        return str(fallback)
    return None


def require_emulator(serial: str | None) -> str:
    if not serial:
        print('ERROR: --serial emulator-XXXX is required.', file=sys.stderr)
        raise SystemExit(2)
    if not serial.startswith('emulator-'):
        print(
            f'ERROR: Refusing non-emulator serial "{serial}". '
            'Automated launch/drive/observe/clean commands are restricted to dedicated emulator-* devices.',
            file=sys.stderr,
        )
        raise SystemExit(2)
    return serial


def require_adb(explicit: str | None) -> str:
    adb = resolve_adb(explicit)
    if not adb:
        print('ERROR: adb not found. Pass --adb or set ANDROID_HOME.', file=sys.stderr)
        raise SystemExit(2)
    return adb


def run_adb(adb: str, serial: str, *args: str, timeout: int = 45, check: bool = True) -> subprocess.CompletedProcess:
    proc = subprocess.run(
        [adb, '-s', serial, *args],
        capture_output=True,
        text=True,
        encoding='utf-8',
        errors='replace',
        timeout=timeout,
    )
    if check and proc.returncode != 0:
        raise RuntimeError(f'adb {" ".join(args)} failed ({proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()}')
    return proc


def list_ncp_files(adb: str, serial: str) -> list[str]:
    proc = run_adb(adb, serial, 'shell', 'run-as', PACKAGE, 'ls', NOTES_DIR, check=False)
    if proc.returncode != 0:
        return []
    return sorted(line.strip() for line in proc.stdout.splitlines() if line.strip().endswith('.ncp'))


def snapshot_ncp_hashes(adb: str, serial: str) -> dict[str, str]:
    result: dict[str, str] = {}
    for name in list_ncp_files(adb, serial):
        proc = subprocess.run(
            [adb, '-s', serial, 'exec-out', 'run-as', PACKAGE, 'cat', f'{NOTES_DIR}/{name}'],
            capture_output=True,
            timeout=45,
        )
        if proc.returncode != 0:
            raise RuntimeError(f'Failed to read {name}: {proc.stderr.decode("utf-8", errors="replace")}')
        result[name] = sha256_bytes(proc.stdout)
    return result


def snapshot_sqlite_library(adb: str, serial: str) -> dict[str, dict]:
    listing = run_adb(adb, serial, 'shell', 'run-as', PACKAGE, 'ls', NOTES_DIR, check=False)
    present = {line.strip() for line in listing.stdout.splitlines() if line.strip()} if listing.returncode == 0 else set()
    files: dict[str, dict] = {}
    for filename in sorted({name + suffix for name in (SQLITE_DB_NAME, 'alpha-library.sqlite')
                            for suffix in SQLITE_SUFFIXES}):
        if filename not in present:
            continue
        proc = subprocess.run(
            [adb, '-s', serial, 'exec-out', 'run-as', PACKAGE, 'cat', f'{NOTES_DIR}/{filename}'],
            capture_output=True,
            timeout=45,
        )
        if proc.returncode == 0:
            files[filename] = {'bytes': len(proc.stdout), 'sha256': sha256_bytes(proc.stdout)}
    return {'present': SQLITE_DB_NAME in files, 'files': files}


def read_ncp_header_title(adb: str, serial: str, name: str) -> tuple[str | None, str | None]:
    proc = subprocess.run(
        [adb, '-s', serial, 'exec-out', 'run-as', PACKAGE, 'cat', f'{NOTES_DIR}/{name}'],
        capture_output=True,
        timeout=45,
    )
    if proc.returncode != 0:
        return None, None
    lines = proc.stdout.decode('utf-8', errors='replace').splitlines()
    if len(lines) < 2:
        return None, None
    format_row = lines[0].split('\t')
    root_row = lines[1].split('\t')
    if len(format_row) >= 2 and format_row[0] == 'NCPREVIEW' and format_row[1] == '2' and len(root_row) >= 3:
        return 'v2', root_row[2]
    return format_row[0] if format_row else None, None


def git_info() -> dict:
    try:
        head = subprocess.run(
            ['git', '-C', str(ROOT), 'rev-parse', '--short', 'HEAD'],
            capture_output=True, text=True, encoding='utf-8', timeout=15,
        )
        status = subprocess.run(
            ['git', '-C', str(ROOT), 'status', '--porcelain'],
            capture_output=True, text=True, encoding='utf-8', timeout=15,
        )
        dirty = [line for line in status.stdout.splitlines() if line.strip()]
        return {
            'git_head': head.stdout.strip() if head.returncode == 0 else None,
            'git_dirty_count': len(dirty),
            'git_dirty_files': dirty,
        }
    except (OSError, subprocess.SubprocessError) as exc:
        return {'git_head': None, 'git_dirty_count': None, 'error': str(exc)}


def list_adb_devices(adb: str) -> dict:
    proc = subprocess.run(
        [adb, 'devices'],
        capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=15,
    )
    dedicated: list[str] = []
    physical: list[str] = []
    other: list[dict] = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        if state != 'device':
            other.append({'serial': serial, 'state': state})
        elif serial.startswith('emulator-'):
            dedicated.append(serial)
        else:
            physical.append(serial)
    return {
        'dedicated_emulators': dedicated,
        'physical_devices': physical,
        'other_devices': other,
    }


def cmd_doctor(args: argparse.Namespace) -> int:
    repo_valid = ensure_repo_root()
    py_ok = sys.version_info >= (3, 9)
    java_home_raw = os.environ.get('JAVA_HOME', '')
    active_java = inspect_jdk(Path(java_home_raw)) if java_home_raw else {
        'path': None, 'exists': False, 'java_present': False, 'jlink_present': False,
        'major_version': None, 'version_line': None, 'jdk17_ready': False,
    }
    discovered = [] if active_java['jdk17_ready'] else discover_jdk17()
    hints = []
    if not active_java['jdk17_ready'] and discovered:
        best = discovered[0]['path']
        if os.name == 'nt':
            hints.append(f'$env:JAVA_HOME = "{best}"')
        else:
            hints.append(f'export JAVA_HOME="{best}"')

    adb = resolve_adb(args.adb)
    devices_info = list_adb_devices(adb) if adb else {
        'dedicated_emulators': [], 'physical_devices': [], 'other_devices': [],
    }
    warnings = []
    if devices_info['physical_devices']:
        warnings.append(
            f'Physical Android device(s) detected ({", ".join(devices_info["physical_devices"])}); '
            'automated launch/drive/observe/clean commands only accept dedicated emulator-* serials.'
        )

    serial_info: dict | None = None
    serial_guard_ok = True
    if args.serial:
        if not args.serial.startswith('emulator-'):
            serial_guard_ok = False
            warnings.append(
                f'--serial "{args.serial}" is not a dedicated emulator-* serial; refused by safety guard.'
            )
            serial_info = {'serial': args.serial, 'guard': 'refused_non_emulator'}
        elif args.serial in devices_info['dedicated_emulators'] and adb:
            ncp_files = list_ncp_files(adb, args.serial)
            sqlite_info = snapshot_sqlite_library(adb, args.serial)
            serial_info = {
                'serial': args.serial,
                'online': True,
                'sqlite_present': sqlite_info['present'],
                'sqlite_files': list(sqlite_info['files']),
                'ncp_count': len(ncp_files),
            }
        else:
            serial_info = {'serial': args.serial, 'online': False, 'ncp_count': None}

    preview_build_path = ROOT / 'reports' / 'preview-build.json'
    apk_info: dict = {'path': str(APK_PATH), 'exists': APK_PATH.is_file(), 'sha256': None, 'matches_preview_build': None}
    if APK_PATH.is_file():
        apk_info['sha256'] = sha256_file(APK_PATH)
        if preview_build_path.is_file():
            try:
                build_meta = json.loads(preview_build_path.read_text(encoding='utf-8'))
                recorded_sha = build_meta.get('sha256') or build_meta.get('apk_sha256')
                if recorded_sha:
                    apk_info['recorded_sha256'] = recorded_sha
                    apk_info['matches_preview_build'] = apk_info['sha256'] == recorded_sha
            except (OSError, json.JSONDecodeError):
                apk_info['matches_preview_build'] = None

    verification_path = ROOT / 'reports' / 'verification.json'
    verification_status = None
    if verification_path.is_file():
        try:
            verification_status = json.loads(verification_path.read_text(encoding='utf-8')).get('status')
        except (OSError, json.JSONDecodeError):
            verification_status = 'unreadable'

    if sys.platform == 'darwin':
        simctl = shutil.which('xcrun')
        ios_info = {
            'ios_status': 'available' if simctl else 'missing_xcrun',
            'app_bundle_exists': IOS_APP_PATH.is_dir(),
            'requested_device': args.device,
        }
    else:
        ios_info = {'ios_status': 'skipped_non_macos', 'app_bundle_exists': IOS_APP_PATH.is_dir()}

    status_doc_path = ROOT / 'docs' / '当前开发状态.md'
    status_doc_bytes = status_doc_path.stat().st_size if status_doc_path.is_file() else None
    if status_doc_bytes is not None and status_doc_bytes > 32768:
        warnings.append(
            f'docs/当前开发状态.md is {status_doc_bytes} bytes (> 32 KiB); '
            'read only the top ~80 lines on cold start and archive older entries to docs/历史开发状态-YYYYMMDD.md.'
        )

    report = {
        'status': 'passed' if (repo_valid and py_ok and active_java['jdk17_ready'] and serial_guard_ok) else 'failed',
        'os': sys.platform,
        'python_version': sys.version.split()[0],
        'repo_root': str(ROOT),
        'repo_valid': repo_valid,
        **git_info(),
        'java': active_java,
        'discovered_jdk17': discovered,
        'hints': hints,
        'gradle_user_home_exists': (ROOT / '.gradle-user-home').is_dir(),
        'adb': adb,
        **devices_info,
        'serial_check': serial_info,
        'apk': apk_info,
        'verification_json_status': verification_status,
        'status_doc_bytes': status_doc_bytes,
        'gradle_verification_stamp_exists': (ROOT / 'reports' / 'gradle-verification.sha256').is_file(),
        'ios': ios_info,
        'warnings': warnings,
    }
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(f'verify-notecore doctor: {report["status"]}')
        print(f'  OS/Python: {report["os"]} / Python {report["python_version"]}')
        print(f'  Repo: {report["repo_root"]} (HEAD={report["git_head"]}, dirty={report["git_dirty_count"]})')
        print(f'  JAVA_HOME: {active_java["path"]} (major={active_java["major_version"]}, jlink={active_java["jlink_present"]}, ready={active_java["jdk17_ready"]})')
        for hint in hints:
            print(f'  Hint: {hint}')
        print(f'  ADB: {adb or "not found"}')
        print(f'  Emulators: {devices_info["dedicated_emulators"]} | Physical: {devices_info["physical_devices"]}')
        if serial_info:
            print(f'  Serial check: {serial_info}')
        print(f'  APK exists={apk_info["exists"]} matches_preview_build={apk_info["matches_preview_build"]}')
        print(f'  Reports: verification.json={verification_status}, gradle_stamp={report["gradle_verification_stamp_exists"]}')
        print(f'  iOS: {ios_info["ios_status"]}')
        for warning in warnings:
            print(f'  WARNING: {warning}')
    return 0 if report['status'] == 'passed' else 1


def cmd_verify(args: argparse.Namespace) -> int:
    suite = args.suite
    if suite == 'core':
        scripts = [
            'tools/verify_portable_inputs.py',
            'tools/check_architecture.py',
            'tools/validate_fixture_catalog.py',
        ]
        failed = False
        for rel in scripts:
            script = ROOT / rel
            proc = subprocess.run([sys.executable, str(script)], cwd=ROOT, text=True, encoding='utf-8', errors='replace')
            print(f'[{rel}] exit={proc.returncode}', flush=True)
            if proc.returncode != 0:
                failed = True
        return 1 if failed else 0

    if suite == 'jvm':
        java_home_raw = os.environ.get('JAVA_HOME', '')
        active_java = inspect_jdk(Path(java_home_raw)) if java_home_raw else {'jdk17_ready': False}
        if not active_java['jdk17_ready']:
            discovered = discover_jdk17()
            hint = f' Discovered JDK 17: {discovered[0]["path"]}' if discovered else ''
            print(f'ERROR: Active JAVA_HOME is not JDK 17 with jlink.{hint}', file=sys.stderr)
            return 1
        env = dict(os.environ, GRADLE_USER_HOME=str(ROOT / '.gradle-user-home'))
        wrapper = str(ROOT / ('gradlew.bat' if os.name == 'nt' else 'gradlew'))
        gradle_proc = subprocess.run(
            [wrapper, '--no-daemon', '--console=plain', 'verifyPrototype', ':canvas-core:runPrototype'],
            cwd=ROOT, env=env,
        )
        if gradle_proc.returncode != 0:
            return gradle_proc.returncode
        collect_proc = subprocess.run([sys.executable, str(ROOT / 'tools' / 'collect_verification.py')], cwd=ROOT, env=env)
        return collect_proc.returncode

    if suite == 'audit':
        if args.read_only:
            tools_dir = str(ROOT / 'tools')
            if tools_dir not in sys.path:
                sys.path.insert(0, tools_dir)
            import audit_c1_evidence  # type: ignore

            report = audit_c1_evidence.audit(ROOT)
            print(json.dumps({
                'status': report['status'],
                'read_only': True,
                'reports': {name: value['binding_state'] for name, value in report['reports'].items()},
                'errors': report['errors'],
            }, ensure_ascii=False, indent=2))
            return 0 if report['status'] == 'passed' else 1
        proc = subprocess.run([sys.executable, str(ROOT / 'tools' / 'audit_c1_evidence.py')], cwd=ROOT)
        return proc.returncode

    print(f'ERROR: Unknown suite "{suite}".', file=sys.stderr)
    return 2


def cmd_launch(args: argparse.Namespace) -> int:
    if args.platform == 'ios':
        if sys.platform != 'darwin':
            print('ERROR: iOS launch requires macOS with Xcode/simctl.', file=sys.stderr)
            return 2
        if not args.device:
            print('ERROR: --device <UDID> is required for iOS launch.', file=sys.stderr)
            return 2
        proc = subprocess.run(
            [sys.executable, str(ROOT / 'tools' / 'ios_runtime_smoke.py'), '--device', args.device],
            cwd=ROOT,
        )
        return proc.returncode

    serial = require_emulator(args.serial)
    adb = require_adb(args.adb)
    run_adb(adb, serial, 'shell', 'am', 'force-stop', PACKAGE)
    start_out = run_adb(adb, serial, 'shell', 'am', 'start', '-W', '-n', f'{PACKAGE}/{MAIN_ACTIVITY}').stdout
    if 'Status: ok' not in start_out:
        print(f'ERROR: Launch did not report Status: ok:\n{start_out}', file=sys.stderr)
        return 1
    pid_proc = run_adb(adb, serial, 'shell', 'pidof', PACKAGE, check=False)
    pid = pid_proc.stdout.strip()
    result = {'status': 'passed' if pid else 'failed', 'serial': serial, 'package': PACKAGE, 'pid': pid}
    if args.screenshot:
        out_path = Path(args.screenshot)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        img = subprocess.run([adb, '-s', serial, 'exec-out', 'screencap', '-p'], capture_output=True, check=True, timeout=45).stdout
        out_path.write_bytes(img)
        result['screenshot'] = str(out_path)
        result['screenshot_sha256'] = sha256_bytes(img)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if pid else 1


def cmd_drive(args: argparse.Namespace) -> int:
    flow = args.flow
    if flow == 'ios-launch':
        if sys.platform != 'darwin':
            print('ERROR: ios-launch requires macOS with Xcode/simctl.', file=sys.stderr)
            return 2
        if not args.device:
            print('ERROR: --device <UDID> is required for ios-launch.', file=sys.stderr)
            return 2
        return subprocess.run([sys.executable, str(ROOT / 'tools' / 'ios_runtime_smoke.py'), '--device', args.device], cwd=ROOT).returncode

    if flow == 'ios-ui-audit':
        return subprocess.run([sys.executable, str(ROOT / 'tools' / 'verify_ios_preview_ui.py')], cwd=ROOT).returncode

    serial = require_emulator(args.serial)
    adb = require_adb(args.adb)

    if flow == 'paged-smoke':
        before = snapshot_ncp_hashes(adb, serial)
        proc = subprocess.run(
            [sys.executable, str(ROOT / 'tools' / 'android_paged_smoke.py'), '--serial', serial, '--adb', adb],
            cwd=ROOT,
        )
        after = snapshot_ncp_hashes(adb, serial)
        changed = [name for name, digest in before.items() if after.get(name) != digest]
        created = sorted(set(after) - set(before))
        cleaned: list[str] = []
        if args.clean_after and created:
            for name in created:
                run_adb(adb, serial, 'shell', 'run-as', PACKAGE, 'rm', f'{NOTES_DIR}/{name}')
                cleaned.append(name)
        summary = {
            'flow': flow,
            'exit_code': proc.returncode,
            'pre_existing_count': len(before),
            'pre_existing_changed_or_missing': changed,
            'created_files': created,
            'cleaned_files': cleaned,
        }
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 1 if (proc.returncode != 0 or changed) else 0

    if flow == 'viewport-smoke':
        return subprocess.run(
            [sys.executable, str(ROOT / 'tools' / 'android_viewport_smoke.py'), '--serial', serial, '--adb', adb],
            cwd=ROOT,
        ).returncode

    if flow == 'input-host':
        return subprocess.run(
            [sys.executable, str(ROOT / 'tools' / 'verify_android_input_host.py'), '--serial', serial, '--adb', adb],
            cwd=ROOT,
        ).returncode

    print(f'ERROR: Unknown flow "{flow}".', file=sys.stderr)
    return 2


def cmd_observe(args: argparse.Namespace) -> int:
    serial = require_emulator(args.serial)
    adb = require_adb(args.adb)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')
    out_dir = Path(args.out_dir) if args.out_dir else ROOT / 'build' / 'verify-notecore' / stamp
    out_dir.mkdir(parents=True, exist_ok=True)

    pid = run_adb(adb, serial, 'shell', 'pidof', PACKAGE, check=False).stdout.strip()
    run_adb(adb, serial, 'shell', 'uiautomator', 'dump', '/sdcard/NoteCoreObserve.xml', check=False)
    xml_proc = run_adb(adb, serial, 'exec-out', 'cat', '/sdcard/NoteCoreObserve.xml', check=False)
    (out_dir / 'ui.xml').write_text(xml_proc.stdout, encoding='utf-8', newline='\n')

    png_proc = subprocess.run([adb, '-s', serial, 'exec-out', 'screencap', '-p'], capture_output=True, timeout=45)
    screenshot_sha = None
    if png_proc.returncode == 0 and png_proc.stdout.startswith(b'\x89PNG\r\n\x1a\n'):
        (out_dir / 'screen.png').write_bytes(png_proc.stdout)
        screenshot_sha = sha256_bytes(png_proc.stdout)

    ncp_hashes = snapshot_ncp_hashes(adb, serial)
    (out_dir / 'ncp-inventory.json').write_text(
        json.dumps(ncp_hashes, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n'
    )
    sqlite_info = snapshot_sqlite_library(adb, serial)
    (out_dir / 'sqlite-inventory.json').write_text(
        json.dumps(sqlite_info, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n'
    )

    log_proc = run_adb(adb, serial, 'logcat', '-d', timeout=60, check=False)
    filtered_lines = [
        line for line in log_proc.stdout.splitlines()
        if 'NOTECORE_RENDER' in line or 'dev.notecore' in line
    ]
    (out_dir / 'logcat-notecore.txt').write_text(
        '\n'.join(filtered_lines) + ('\n' if filtered_lines else ''), encoding='utf-8', newline='\n'
    )

    summary = {
        'observed_at': datetime.now(timezone.utc).isoformat(),
        'serial': serial,
        'package': PACKAGE,
        'pid': pid or None,
        'out_dir': str(out_dir),
        'screenshot_sha256': screenshot_sha,
        'sqlite_present': sqlite_info['present'],
        'sqlite_files': list(sqlite_info['files']),
        'ncp_count': len(ncp_hashes),
        'logcat_lines': len(filtered_lines),
    }
    summary_path = out_dir / 'summary.json'
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    print(str(summary_path))
    return 0


def cmd_clean(args: argparse.Namespace) -> int:
    serial = require_emulator(args.serial)
    adb = require_adb(args.adb)
    prefixes = tuple(p.strip() for p in args.prefix.split(',') if p.strip())
    if not prefixes:
        print('ERROR: At least one non-empty --prefix is required.', file=sys.stderr)
        return 2

    before = snapshot_ncp_hashes(adb, serial)
    matched: list[dict] = []
    for name in sorted(before):
        fmt, title = read_ncp_header_title(adb, serial, name)
        if title and title.startswith(prefixes):
            matched.append({'file': name, 'format': fmt, 'title': title, 'sha256': before[name]})

    deleted: list[str] = []
    untouched_ok = True
    if args.apply and matched:
        for item in matched:
            run_adb(adb, serial, 'shell', 'run-as', PACKAGE, 'rm', f'{NOTES_DIR}/{item["file"]}')
            deleted.append(item['file'])
        after = snapshot_ncp_hashes(adb, serial)
        matched_names = {item['file'] for item in matched}
        expected_remaining = {k: v for k, v in before.items() if k not in matched_names}
        untouched_ok = after == expected_remaining

    result = {
        'mode': 'apply' if args.apply else 'dry-run',
        'serial': serial,
        'prefixes': list(prefixes),
        'total_ncp_before': len(before),
        'matched': matched,
        'deleted': deleted,
        'remaining_untouched': untouched_ok,
        'sqlite_untouched': True,
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if untouched_ok else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description='NoteCore verification facade CLI')
    sub = parser.add_subparsers(dest='command', required=True)

    p_doc = sub.add_parser('doctor', help='Read-only environment, JDK17, device, and artifact check')
    p_doc.add_argument('--json', action='store_true')
    p_doc.add_argument('--serial')
    p_doc.add_argument('--adb')
    p_doc.add_argument('--device')
    p_doc.set_defaults(func=cmd_doctor)

    p_ver = sub.add_parser('verify', help='Run core checks, JVM prototype verification, or evidence audit')
    p_ver.add_argument('--suite', choices=('core', 'jvm', 'audit'), default='core')
    p_ver.add_argument('--read-only', action='store_true', help='For audit suite: do not rewrite reports/c1-evidence-audit.json')
    p_ver.set_defaults(func=cmd_verify)

    p_launch = sub.add_parser('launch', help='Launch ordinary preview app on a dedicated emulator/simulator')
    p_launch.add_argument('--platform', choices=('android', 'ios'), default='android')
    p_launch.add_argument('--serial')
    p_launch.add_argument('--device')
    p_launch.add_argument('--adb')
    p_launch.add_argument('--screenshot')
    p_launch.set_defaults(func=cmd_launch)

    p_drive = sub.add_parser('drive', help='Run existing smoke or host verification flows')
    p_drive.add_argument('--flow', choices=('paged-smoke', 'viewport-smoke', 'input-host', 'ios-launch', 'ios-ui-audit'), required=True)
    p_drive.add_argument('--serial')
    p_drive.add_argument('--device')
    p_drive.add_argument('--adb')
    p_drive.add_argument('--clean-after', action='store_true', help='For paged-smoke: delete only newly created synthetic .ncp files')
    p_drive.set_defaults(func=cmd_drive)

    p_obs = sub.add_parser('observe', help='Capture PID, UI XML, screenshot, .ncp hashes, and filtered logcat')
    p_obs.add_argument('--serial', required=True)
    p_obs.add_argument('--adb')
    p_obs.add_argument('--out-dir')
    p_obs.set_defaults(func=cmd_observe)

    p_cln = sub.add_parser('clean', help='Remove only synthetic .ncp notes matching title prefixes (dry-run by default)')
    p_cln.add_argument('--serial', required=True)
    p_cln.add_argument('--adb')
    p_cln.add_argument('--prefix', default='NoteCorePaged_,NoteCoreVerify_')
    p_cln.add_argument('--apply', action='store_true')
    p_cln.set_defaults(func=cmd_clean)

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    return args.func(args)


if __name__ == '__main__':
    raise SystemExit(main())
