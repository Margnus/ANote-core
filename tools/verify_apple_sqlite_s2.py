"""Exercise pinned S2 bodies using system SQLite in a disposable iOS simulator."""
import argparse
import json
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import uuid

from mobile_sqlite_s2_fixture import exercise, pinned_bodies
from verify_sqlite_s2_checkpoint import ASSETS, ROOT, assets

SIMCTL = ('xcrun', 'simctl')


def verify(args, work):
    expected = pinned_bodies(args.input)
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), timeout=60):
        argv = list(map(str, command))
        result = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'{result.returncode} {shlex.join(argv)}\n{result.stdout}{result.stderr}')
        if result.returncode not in codes:
            raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
        return result.stdout.strip()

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

        def probe(*command, codes=(0,)):
            return run(*SIMCTL, 'spawn', device, binary, work, *command, codes=codes)

        evidence = exercise(probe, expected)
    finally:
        try:
            run(*SIMCTL, 'shutdown', device, codes=(0, 1, 149))
        finally:
            run(*SIMCTL, 'delete', device)

    evidence.update(environment={'runtime': runtime['version'], 'build': runtime['buildversion'],
                                 'device_type': args.device_type, 'binary_target': 'arm64 iOS 17 simulator'},
                    scope='System SQLite3 in fresh simctl spawn processes on the simulator. '
                          'Original resources are prestaged. No App integration, physical device, or heap evidence.')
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
