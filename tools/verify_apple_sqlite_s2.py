"""Exercise pinned S2 bodies using system SQLite in a disposable iOS simulator."""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import time
import uuid

from mobile_sqlite_s2_fixture import SEGMENTS, SCHEMA, exercise, exercise_changed_resources, pinned_bodies
from verify_sqlite_s2_checkpoint import ASSETS, ROOT, assets

SIMCTL = ('xcrun', 'simctl')


def append_log(log, text):
    with log.open('a', encoding='utf-8') as stream:
        stream.write(text)


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec='seconds')


def stream_text(value):
    if isinstance(value, bytes):
        return value.decode('utf-8', errors='replace')
    return value or ''


def related_processes(root_pid, markers):
    """Return the direct process tree plus guests from this exact temporary binary."""
    result = subprocess.run(
        ('ps', '-axo', 'pid=,ppid=,state=,etime=,command='),
        capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=5)
    if result.returncode != 0:
        raise RuntimeError(f'ps failed with {result.returncode}')
    processes = {}
    for line in result.stdout.splitlines():
        parts = line.split(None, 4)
        if len(parts) < 4:
            continue
        try:
            pid, ppid = int(parts[0]), int(parts[1])
        except ValueError:
            continue
        processes[pid] = {
            'ppid': ppid, 'state': parts[2], 'elapsed': parts[3],
            'command': parts[4] if len(parts) == 5 else '',
        }
    children = {}
    for pid, info in processes.items():
        children.setdefault(info['ppid'], []).append(pid)
    selected = {root_pid: 'tree'}
    pending = [root_pid]
    while pending:
        parent = pending.pop()
        for child in children.get(parent, ()):
            if child not in selected:
                selected[child] = 'tree'
                pending.append(child)
    marker_text = tuple(map(str, markers))
    for pid, info in processes.items():
        if any(marker and marker in info['command'] for marker in marker_text):
            selected[pid] = 'tree+marker' if pid in selected else 'marker'
    rows = []
    for pid, reason in sorted(selected.items()):
        info = processes.get(pid, {'ppid': '?', 'state': '?', 'elapsed': '?'})
        rows.append((pid, info, reason))
    return rows


def capture_process_diagnostics(log, root_pid, markers=(), sample_path='/usr/bin/sample', limit=4):
    """Best-effort samples before simctl is killed; never include full process argv in the log."""
    try:
        rows = related_processes(root_pid, markers)
        lines = ['TIMEOUT PROCESS SNAPSHOT pid ppid state elapsed selection\n']
        for pid, info, reason in rows:
            lines.append(f'{pid} {info["ppid"]} {info["state"]} {info["elapsed"]} {reason}\n')
        append_log(log, ''.join(lines))
    except Exception as error:
        append_log(log, f'TIMEOUT PROCESS SNAPSHOT FAILED {type(error).__name__}\n')
        return

    for pid, info, reason in rows[:limit]:
        if not Path(sample_path).is_file():
            append_log(log, f'TIMEOUT SAMPLE UNAVAILABLE pid={pid}\n')
            continue
        sample_file = log.parent / f'timeout-{root_pid}-{pid}.sample'
        try:
            result = subprocess.run(
                (str(sample_path), str(pid), '1', '-file', str(sample_file)),
                capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=8)
            size = sample_file.stat().st_size if sample_file.is_file() else 0
            append_log(log, f'TIMEOUT SAMPLE pid={pid} selection={reason} '
                            f'exit={result.returncode} bytes={size} file={sample_file.name}\n')
        except Exception as error:
            append_log(log, f'TIMEOUT SAMPLE FAILED pid={pid} {type(error).__name__}\n')
    if len(rows) > limit:
        append_log(log, f'TIMEOUT PROCESS SAMPLE LIMIT omitted={len(rows) - limit}\n')


def run_recorded(log, *command, codes=(0,), timeout=60, process_markers=()):
    argv = list(map(str, command))
    started = time.monotonic()
    started_at = utc_now()
    append_log(log, f'START {started_at} timeout={timeout}s {shlex.join(argv)}\n')
    process = subprocess.Popen(
        argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, encoding='utf-8', errors='replace')
    try:
        stdout, stderr = process.communicate(timeout=timeout)
    except subprocess.TimeoutExpired as error:
        # TimeoutExpired carries bytes for partial output, even in text mode.
        stdout = stream_text(error.stdout)
        stderr = stream_text(error.stderr)
        try:
            append_log(log, f'TIMEOUT {timeout}s elapsed={time.monotonic() - started:.1f}s '
                            f'pid={process.pid} {shlex.join(argv)}\n{stdout}{stderr}\n')
            capture_process_diagnostics(log, process.pid, process_markers)
        except Exception as diagnostic_error:
            # A full disk or unavailable diagnostic tool must not replace the original timeout.
            try:
                append_log(log, f'TIMEOUT DIAGNOSTIC FAILED {type(diagnostic_error).__name__}\n')
            except Exception:
                pass
        try:
            process.kill()
            process.wait(timeout=10)
        except Exception:
            pass
        for stream in (process.stdout, process.stderr):
            try:
                stream.close()
            except Exception:
                pass
        raise
    append_log(log, f'{process.returncode} {shlex.join(argv)}\n{stdout}{stderr}')
    if process.returncode not in codes:
        raise RuntimeError(f'Unexpected command exit {process.returncode}. See {log}')
    return stdout.strip()


def verify(args, work):
    expected = pinned_bodies(args.input)
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), timeout=60, process_markers=()):
        return run_recorded(log, *command, codes=codes, timeout=timeout,
                            process_markers=process_markers)

    binary = work / 'SqliteS2Apple'
    run('xcrun', '--sdk', 'iphonesimulator', 'swiftc', '-target', 'arm64-apple-ios17.0-simulator',
        '-module-cache-path', work / 'module-cache', ROOT / 'tools/probes/SqliteProbeSupport.swift',
        ROOT / 'tools/probes/SqliteS2Apple.swift', '-lsqlite3', '-o', binary)
    platform = run('xcrun', 'vtool', '-show-build', binary)
    assert 'minos 17.0' in platform and 'IOSSIMULATOR' in platform
    runtime_info = json.loads(run(*SIMCTL, 'list', 'runtimes', '-j'))['runtimes']
    runtime, = [entry for entry in runtime_info if entry['identifier'] == args.runtime and entry['isAvailable']]
    for label in expected:
        filename = f's2-{label}.bin'
        shutil.copyfile(args.input / filename, work / filename)
    resources = work / 'resources'
    resources.mkdir()
    for key, (_, entry) in assets().items():
        shutil.copyfile(ASSETS / entry['file'], resources / key)

    device = run(*SIMCTL, 'create', 'NoteCore-S2-' + uuid.uuid4().hex, args.device_type, args.runtime)
    uuid.UUID(device)
    try:
        run(*SIMCTL, 'bootstatus', device, '-b', timeout=180)
        # A fresh guest can acknowledge bootstatus before its first spawn is responsive.
        # Check the same binary without opening the store or replaying a mutating action.
        ready = run(*SIMCTL, 'spawn', device, binary, work, 'ready', timeout=180,
                    process_markers=(binary,))
        if not ready.startswith('READY SQLITE ') or (work / 's2.sqlite').exists():
            raise RuntimeError(f'Readiness probe did not start cleanly. See {log}')

        def probe(*command, codes=(0,)):
            return run(*SIMCTL, 'spawn', device, binary, work, *command, codes=codes,
                       process_markers=(binary,))

        evidence = exercise(probe, expected)
        evidence['historical_replay_changed_resources'] = exercise_changed_resources(probe)
        assert ready == f"READY SQLITE {evidence['sqlite']}"
        before, after = (expected[label]['sha256'] for label in ('before', 'after'))
        def probe_receipt(case):
            prefix = 'NOTECORE_SQLITE '
            lines = probe(case, ';'.join((*SCHEMA, SEGMENTS)), before, after).splitlines()
            if case == 'verify-overlap':
                assert [line for line in lines if not line.startswith(prefix)] == ['COMMITTED', 'COMMITTED', 'REPLAYED']
            result, = [json.loads(line[len(prefix):]) for line in lines if line.startswith(prefix)]
            assert result['old_sha256'] == before and result['new_sha256'] == after
            return result

        receipt = probe_receipt('verify-overlap')
        assert 0 <= receipt['checkpointed_pages'] < receipt['log_pages']
        assert receipt['max_segment_bytes'] == evidence['segment_bytes']
        assert receipt['wal_bytes_after_reader_closed'] == 0 and receipt['resources'] == evidence['resources']
        contention = receipt['writer_contention']
        assert contention['result'] == 'SQLITE_BUSY' and contention['configured_busy_timeout_ms'] == 150
        assert contention['failed_begin_wait_ns'] > 0 and contention['retry_begin_wait_ns'] > 0
        assert contention['visible_sha256_after_timeout'] == before
        assert (contention['operation_rows_after_timeout'], contention['reference_rows_after_timeout']) == (1, 16)
        assert (contention['operation_rows_after_retry_and_replay'],
                contention['reference_rows_after_retry_and_replay']) == (2, 32)
        cache = receipt['overlap_page_cache_bytes']
        assert set(cache) == {'old_reader', 'writer', 'new_reader'} and all(value > 0 for value in cache.values())
        evidence['overlapping_read'] = receipt
        staged = probe_receipt('verify-staging')
        for label, key in (('before', 'old_bytes'), ('after', 'new_bytes')):
            assert staged[key] == expected[label]['bytes']
        assert (staged['directory_mode'], staged['file_mode']) == ('0700', '0600')
        assert staged['wal_truncated_before_consume']
        assert staged['intercepted_write_reclaimed'] and staged['corrupt_stage_reclaimed']
        assert staged['failed_stages_remaining'] == 0 and staged['operation_resource_rows'] == 32
        evidence['staged_read'] = staged
        schema = ';'.join((*SCHEMA, SEGMENTS))
        assert probe('staging-prepare', schema, before).endswith('STAGING_READY')
        directory = work / 'crash-staging'
        full_bytes = expected['before']['bytes']

        def check_orphan(length):
            orphan, = [entry for entry in directory.glob('snapshot-*') if entry.is_file() and not entry.is_symlink()]
            assert orphan.stat().st_size == length and orphan.stat().st_mode & 0o777 == 0o600
            return orphan

        assert probe('staging-cut-first', before, codes=(137,)).splitlines()[0] == 'CUT staging-cut-first'
        check_orphan(evidence['segment_bytes'])
        assert probe('staging-recover', before) == f'STAGING_RECOVERED 1 {full_bytes} {before}'

        ready = work / 'staging-owner-ready'
        proceed = work / 'staging-owner-proceed'
        hold_command = list(map(str, (*SIMCTL, 'spawn', device, binary, work, 'staging-cut-delivered', before)))
        with tempfile.TemporaryFile() as hold_log:
            with subprocess.Popen(hold_command, stdout=hold_log, stderr=subprocess.STDOUT) as holder:
                try:
                    deadline = time.monotonic() + 45
                    while not ready.is_file() and holder.poll() is None and time.monotonic() < deadline:
                        time.sleep(0.05)
                    assert ready.is_file() and holder.poll() is None
                    orphan = check_orphan(full_bytes)
                    assert ready.read_text(encoding='utf-8') == orphan.name
                    assert probe('staging-recover', before) == 'OWNER_BUSY'
                    assert check_orphan(full_bytes) == orphan
                    proceed.touch(exist_ok=False)
                    assert holder.wait(timeout=20) == 137
                finally:
                    if holder.poll() is None:
                        holder.kill()
                        holder.wait(timeout=10)
                    hold_log.seek(0)
                    trace = hold_log.read().decode()
                    with log.open('a', encoding='utf-8') as stream:
                        stream.write(f'{holder.returncode} {shlex.join(hold_command)}\n{trace}')
            assert trace.splitlines()[0] == 'CUT staging-cut-delivered'
        check_orphan(full_bytes)
        assert probe('staging-recover', before) == f'STAGING_RECOVERED 1 {full_bytes} {before}'
        assert probe('staging-recover', before) == f'STAGING_RECOVERED 0 {full_bytes} {before}'
        evidence['staging_recovery'] = {'signal': 'SIGKILL', 'first_segment_orphan_bytes': evidence['segment_bytes'],
                                        'delivered_orphan_bytes': full_bytes, 'reclaimed_each': 1,
                                        'live_owner_refused_sweep': True, 'repeat_sweep_reclaimed': 0,
                                        'unrelated_entries_preserved': True, 'reopened_sha256': before}

    finally:
        try:
            run(*SIMCTL, 'shutdown', device, codes=(0, 1, 149))
        finally:
            run(*SIMCTL, 'delete', device)

    evidence.update(environment={'runtime': runtime['version'], 'runtime_identifier': runtime['identifier'],
                                 'build': runtime['buildversion'],
                                 'device_type': args.device_type, 'binary_target': 'arm64 iOS 17 simulator',
                                 'binary_sha256': sha256(binary.read_bytes()).hexdigest()},
                    raw_commands_sha256=sha256(log.read_bytes()).hexdigest(),
                    source_sha256={name: sha256((ROOT / name).read_bytes()).hexdigest() for name in (
                        'tools/verify_apple_sqlite_s2.py', 'tools/mobile_sqlite_s2_fixture.py', 'tools/probes/SqliteS2Apple.swift',
                        'tools/probes/SqliteProbeSupport.swift', 'tools/sqlite_checkpoint_fixture.py')},
                    scope='System SQLite3 in fresh simctl spawn processes on the simulator. '
                          'Distinct connections verify writer contention, retry, and old/new read snapshots. '
                          'Page-cache counters are sampled while both readers are open. '
                          'Original resources are prestaged. No App integration, physical device, or process heap evidence.')
    (args.output / 'verification.json').write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--runtime', default='com.apple.CoreSimulator.SimRuntime.iOS-27-0')
    parser.add_argument('--device-type', default='com.apple.CoreSimulator.SimDeviceType.iPhone-17')
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='dev041-s2-apple-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
