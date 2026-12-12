"""Exercise pinned S2 bodies through Android API 26's framework SQLite database."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import time
import uuid

from mobile_sqlite_s2_fixture import CHUNK_BYTES, SCHEMA, SEGMENTS, exercise, exercise_changed_resources, pinned_bodies
from verify_sqlite_s2_checkpoint import ASSETS, ROOT, assets


def verify(args, work):
    sdk, jdk = (Path(os.environ[key]) for key in ('ANDROID_HOME', 'JAVA_HOME'))
    android_jar = sdk / 'platforms/android-36/android.jar'
    adb = sdk / 'platform-tools/adb'
    log = args.output / 'commands.log'
    expected = pinned_bodies(args.input)
    token = uuid.uuid4().hex
    name = 'NoteCoreS2-' + token
    remote = '/data/local/tmp/notecore-s2-' + token
    serial = f'emulator-{args.port}'

    def run(*command, codes=(0,), timeout=60):
        command = list(map(str, command))
        result = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'{result.returncode} {shlex.join(command)}\n{result.stdout}{result.stderr}')
        if result.returncode not in codes:
            raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
        return result.stdout.strip(), result.stderr.strip()

    def device(*command, **options):
        return run(adb, '-s', serial, *command, **options)

    def probe(*command, codes=(0,)):
        argv = [f'CLASSPATH={remote}/probe.zip', 'app_process', '/system/bin',
                'dev.notecore.probes.SqliteS2Android', remote, *command]
        return device('shell', shlex.join(argv), codes=codes, timeout=90)[0]

    classes = work / 'classes'
    classes.mkdir()
    run(jdk / 'bin/javac', '--release', '8', '-cp', android_jar, '-d', classes,
        ROOT / 'tools/probes/SqliteS2Android.java')
    dex = work / 'probe.zip'
    run(jdk / 'bin/java', '-Xmx512m', '-cp', sdk / 'build-tools/36.0.0/lib/d8.jar',
        'com.android.tools.r8.D8', '--min-api', '26', '--lib', android_jar, '--output', dex,
        *sorted(classes.rglob('*.class')))

    assert not any(row.split()[:1] == [serial] for row in run(adb, 'devices')[0].splitlines())
    avds = work / 'avds'
    avd = avds / (name + '.avd')
    avd.mkdir(parents=True)
    (avds / (name + '.ini')).write_text(f'avd.ini.encoding=UTF-8\npath={avd}\ntarget=android-26\n', encoding='utf-8')
    config = {'AvdId': name, 'abi.type': 'arm64-v8a', 'hw.cpu.arch': 'arm64', 'hw.cpu.ncore': '4',
              'hw.ramSize': '2048', 'image.sysdir.1': str(args.image.resolve()) + '/', 'tag.id': 'default',
              'tag.display': 'Default Android System Image', 'disk.dataPartition.size': '2147483648',
              'hw.lcd.width': '1080', 'hw.lcd.height': '1920', 'hw.lcd.density': '420'}
    (avd / 'config.ini').write_text(''.join(f'{key}={value}\n' for key, value in config.items()), encoding='utf-8')
    environment = {**os.environ, 'ANDROID_AVD_HOME': str(avds), 'ANDROID_EMULATOR_HOME': str(work),
                   'ANDROID_USER_HOME': str(work)}
    with (args.output / 'emulator.log').open('wb') as stream:
        emulator = subprocess.Popen([sdk / 'emulator/emulator', '-avd', name, '-port', str(args.port),
                                     '-no-window', '-no-audio', '-no-snapshot', '-gpu', 'swiftshader_indirect'],
                                    env=environment, stdout=stream, stderr=subprocess.STDOUT)
        try:
            for _ in range(100):
                assert emulator.poll() is None, 'Emulator exited. See emulator.log.'
                # app_process is started only after the old guest's shell transport has settled.
                if device('shell', 'getprop', 'sys.boot_completed', codes=(0, 1, 255), timeout=10)[0] == '1':
                    break
                time.sleep(2)
            else:
                raise RuntimeError('Emulator did not boot')
            assert device('shell', 'getprop', 'ro.kernel.qemu.avd_name')[0] == name
            assert device('shell', 'getprop', 'ro.build.version.sdk')[0] == '26'
            build = device('shell', 'getprop', 'ro.build.fingerprint')[0]
            device('shell', 'mkdir', '-p', remote + '/resources')
            device('push', dex, remote + '/probe.zip')
            for label in expected:
                source = args.input / f's2-{label}.bin'
                device('push', source, remote + '/' + source.name)
            for key, (_, entry) in sorted(assets().items()):
                device('push', ASSETS / entry['file'], remote + '/resources/' + key)

            evidence = exercise(probe, expected)
            evidence['historical_replay_changed_resources'] = exercise_changed_resources(probe)
            before, after = (expected[label]['sha256'] for label in ('before', 'after'))
            result = probe('verify-overlap', ';'.join((*SCHEMA, SEGMENTS)), before, after)
            assert result == ('OVERLAP LOCKED_WHILE_READING REJECTED_MIXED_AUTOCOMMIT COMMITTED_AFTER_READ '
                              + before + ' ' + after)
            evidence['read_admission'] = {'transaction': 'beginTransactionNonExclusive',
                                          'concurrent_writer': 'SQLiteDatabaseLockedException',
                                          'autocommit_mixed_revision': 'digest mismatch',
                                          'writer_after_read': 'committed',
                                          'old_sha256': before, 'new_sha256': after,
                                          'operation_resource_rows': 32}
            staged = probe('verify-staging', ';'.join((*SCHEMA, SEGMENTS)), before, after)
            before_size, after_size = (expected[label]['bytes'] for label in ('before', 'after'))
            assert staged == (f'STAGED {before_size} {after_size} COMMITTED_WITH_OLD_STAGE '
                              f'IO_RECLAIMED CORRUPT_RECLAIMED {before} {after}')
            evidence['staged_read'] = {'old_bytes': before_size, 'new_bytes': after_size,
                                       'old_sha256': before, 'new_sha256': after,
                                       'writer_commit_before_old_consume': True,
                                       'failed_stages_remaining': 0, 'ledger_revisions_after_refusal': 2,
                                       'source': 'one-row CursorWindow reads into an isolated private file'}
            assert probe('staging-prepare', ';'.join((*SCHEMA, SEGMENTS)), before) == 'STAGING_READY'
            assert device('shell', 'ls', '-ld', remote + '/crash-read-staging')[0].startswith('drwx------ ')
            cuts = {}
            for phase, size in (('staging-cut-first', CHUNK_BYTES), ('staging-cut-delivered', before_size)):
                stdout = probe(phase, before, codes=(137,))
                prefix = 'LIVE_OWNER_PROTECTED\n' if phase == 'staging-cut-delivered' else ''
                assert stdout == prefix + f'CUT {phase}'
                # The name passed by the harness is scoped to this temporary emulator.
                listing = device('shell', f'ls -ln {remote}/crash-read-staging/verified-s2-*.part')[0]
                orphan, = [row for row in listing.splitlines() if row.startswith('-')]
                assert orphan.startswith('-rw------- ') and int(orphan.split()[4]) == size
                assert probe('staging-recover', before) == f'STAGING_RECOVERED 1 {before}'
                cuts[phase] = {'signal': 'SIGKILL', 'orphan_bytes': size, 'reclaimed': 1}
            assert probe('staging-recover', before) == f'STAGING_RECOVERED 0 {before}'
            evidence['staging_recovery'] = {'cuts': cuts, 'live_owner_refused_sweep': True,
                                            'repeat_sweep_reclaimed': 0, 'unrelated_entries_preserved': True,
                                            'directory_mode': '0700', 'stage_file_mode': '0600',
                                            'reopened_revision': 1, 'reopened_sha256': before}
        finally:
            if emulator.poll() is None:
                emulator.terminate()
                try:
                    emulator.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    emulator.kill()
                    emulator.wait()

    evidence.update(environment={'api': 26, 'build': build},
                    raw_commands_sha256=sha256(log.read_bytes()).hexdigest(),
                    source_sha256={name: sha256((ROOT / name).read_bytes()).hexdigest() for name in (
                        'tools/verify_android_sqlite_s2.py', 'tools/mobile_sqlite_s2_fixture.py',
                        'tools/probes/SqliteS2Android.java', 'tools/sqlite_checkpoint_fixture.py')},
                    scope='Framework SQLiteDatabase and one-row CursorWindow queries in fresh app_processes. '
                          'Original resources are prestaged. No App integration, physical device, or heap evidence.')
    (args.output / 'verification.json').write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', type=Path, required=True)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--port', type=int, default=5582)
    args = parser.parse_args()
    assert (args.image / 'system.img').is_file()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='dev041-s2-android-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
