"""Run the pinned mixed checkpoint through the existing Apple provider in a UIKit window."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import uuid

from mobile_sqlite_s2_fixture import pinned_bodies
from verify_sqlite_s2_checkpoint import ROOT

SIMCTL = ('xcrun', 'simctl')
TEST = 'NoteCorePreviewTests/BrushRenderHostTests/testMixedS2ThroughOriginalProviderAndUIKitWindow'


def verify(args, work):
    expected = pinned_bodies(ROOT / 'build/s2-checkpoint-input-20261202')['before']
    framework = ROOT / 'shared-core/build/bin/iosSimulatorArm64/releaseFramework'
    binary = framework / 'NoteCanvasPrototype.framework/NoteCanvasPrototype'
    assert binary.is_file()
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), timeout=60):
        argv = list(map(str, command))
        result = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'{result.returncode} {shlex.join(argv)}\n{result.stdout}{result.stderr}')
        if result.returncode not in codes:
            raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
        return result.stdout.strip()

    runtimes = json.loads(run(*SIMCTL, 'list', 'runtimes', '-j'))['runtimes']
    runtime, = [entry for entry in runtimes if entry['identifier'] == args.runtime and entry['isAvailable']]
    command = ('xcodebuild', '-project', ROOT / 'ios-app/NoteCorePreview.xcodeproj', '-scheme', 'NoteCorePreview',
               '-derivedDataPath', work / 'derived', 'CODE_SIGNING_ALLOWED=NO', 'ARCHS=arm64',
               'FRAMEWORK_SEARCH_PATHS=' + str(framework))
    run(*command, '-destination', 'generic/platform=iOS Simulator', 'build-for-testing', timeout=180)
    device = run(*SIMCTL, 'create', 'NoteCore-MixedS2-' + uuid.uuid4().hex, args.device_type, args.runtime)
    uuid.UUID(device)
    try:
        run(*SIMCTL, 'bootstatus', device, '-b', timeout=180)
        completed = run(*command, '-destination', 'id=' + device, '-parallel-testing-enabled', 'NO',
                        '-only-testing:' + TEST, '-resultBundlePath', args.output / 'MixedS2.xcresult',
                        'test-without-building', timeout=240)
        record, = re.findall(r'^NOTECORE_APPLE_MIXED_S2 (.+)$', completed, re.MULTILINE)
        fields = dict(item.split('=', 1) for item in record.split())
        assert 'Executed 1 test, with 0 failures' in completed
        assert fields['sha'] == expected['sha256']
        for key, value in {'mixed': 100, 'originals': 16, 'work': 97152944, 'slices': 12116,
                           'releases': 1, 'charge': 0}.items():
            assert int(fields[key]) == value
        assert int(fields['colors']) > 12 and int(fields['windowDraws']) > 0
    finally:
        try:
            run(*SIMCTL, 'shutdown', device, codes=(0, 1, 149))
        finally:
            run(*SIMCTL, 'delete', device)

    evidence = {'status': 'passed', 'runtime': runtime['version'], 'runtime_build': runtime['buildversion'],
                'viewport': [1024, 768], 'scope': 'Mixed S2 through a test UIKit window using the original Swift '
                'executor, Kotlin/Native owner and tracked Core Graphics provider. Ordinary PreviewModel, '
                'physical-device metrics, and minimum iOS execution are not covered.',
                'framework_sha256': sha256(binary.read_bytes()).hexdigest(),
                'test': TEST, 'checkpoint_sha256': fields.pop('sha'),
                **{key: int(value) for key, value in fields.items()}}
    (args.output / 'verification.json').write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--runtime', default='com.apple.CoreSimulator.SimRuntime.iOS-27-0')
    parser.add_argument('--device-type', default='com.apple.CoreSimulator.SimDeviceType.iPad-Pro-11-inch-M4-8GB')
    args = parser.parse_args()
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='mixed-s2-apple-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
