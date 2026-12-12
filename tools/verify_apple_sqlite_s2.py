"""Exercise pinned S2 bodies using system SQLite in a disposable iOS simulator."""
import argparse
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


def run_recorded(log, *command, codes=(0,), timeout=60):
    argv = list(map(str, command))
    try:
        result = subprocess.run(argv, capture_output=True, text=True, encoding='utf-8',
                                errors='replace', timeout=timeout)
    except subprocess.TimeoutExpired as error:
        # TimeoutExpired carries bytes for partial output, even in text mode.
        stdout = (error.stdout or b'').decode('utf-8', errors='replace')
        stderr = (error.stderr or b'').decode('utf-8', errors='replace')
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'TIMEOUT {timeout}s {shlex.join(argv)}\n{stdout}{stderr}\n')
        raise
    with log.open('a', encoding='utf-8') as stream:
        stream.write(f'{result.returncode} {shlex.join(argv)}\n{result.stdout}{result.stderr}')
    if result.returncode not in codes:
        raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
    return result.stdout.strip()


def verify(args, work):
    expected = pinned_bodies(args.input)
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), timeout=60):
        return run_recorded(log, *command, codes=codes, timeout=timeout)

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
        ready = run(*SIMCTL, 'spawn', device, binary, work, 'ready', timeout=180)
        if not ready.startswith('READY SQLITE ') or (work / 's2.sqlite').exists():
            raise RuntimeError(f'Readiness probe did not start cleanly. See {log}')

        def probe(*command, codes=(0,)):
            return run(*SIMCTL, 'spawn', device, binary, work, *command, codes=codes)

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
