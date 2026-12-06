"""Bounded hosted-runner check for an actual iOS17 runtime; never App acceptance."""
import json
import os
from pathlib import Path
import subprocess
import uuid

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'build/ios17-preflight'
PREFIX = 'com.apple.CoreSimulator.SimRuntime.iOS-'
IOS_17_0 = PREFIX + '17-0'
IOS_17_5 = PREFIX + '17-5'
SUPPORTED = {IOS_17_0: ('17.0', '21A328'), IOS_17_5: ('17.5', '21F79')}


def exact_runtime(inventory, identifier):
    version, build = SUPPORTED[identifier]
    matches = [r for r in inventory['runtimes'] if r['identifier'] == identifier and r.get('isAvailable')]
    if not matches:
        return None
    if len(matches) != 1 or (matches[0].get('version'), matches[0].get('buildversion')) != (version, build):
        raise ValueError(f'Expected a single available {identifier} at {version} ({build})')
    return matches[0]


def main():
    assert os.environ.get('GITHUB_ACTIONS') == 'true'
    OUTPUT.mkdir(parents=True, exist_ok=True)
    identifier = os.environ.get('NOTECORE_REQUIRED_IOS_RUNTIME', IOS_17_5)
    report = {'status': 'running', 'app_verified': False, 'physical_device_verified': False,
              'runtime_identifier': identifier}
    device = None

    def run(label, *args, timeout=120):
        with (OUTPUT / (label + '.log')).open('w', encoding='utf-8', newline='\n') as log:
            subprocess.run(args, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=timeout, check=True)
        return (OUTPUT / (label + '.log')).read_text(encoding='utf-8')

    try:
        version, build = SUPPORTED[identifier]
        report.update(requested_version=version, requested_build=build)
        report['commit'] = run('commit', 'git', 'rev-parse', 'HEAD').strip()
        run('disk-before', 'df', '-h')
        run('xcode', 'xcodebuild', '-version')
        inventory = json.loads(run('runtimes-before', 'xcrun', 'simctl', 'list', 'runtimes', '--json'))
        runtime = exact_runtime(inventory, identifier)
        report['runtime_preinstalled'] = runtime is not None
        if runtime is None:
            run('download', 'xcodebuild', '-downloadPlatform', 'iOS', '-buildVersion', version, timeout=900)
            inventory = json.loads(run('runtimes-after', 'xcrun', 'simctl', 'list', 'runtimes', '--json'))
            runtime = exact_runtime(inventory, identifier)
        if runtime is None:
            raise ValueError(f'Requested iOS runtime unavailable: {identifier} ({build})')
        report['runtime'] = runtime
        device = run('create', 'xcrun', 'simctl', 'create', 'NoteCore-iOS17-' + uuid.uuid4().hex,
                     'com.apple.CoreSimulator.SimDeviceType.iPhone-15', identifier).strip()
        uuid.UUID(device)
        run('boot', 'xcrun', 'simctl', 'boot', device)
        try:
            run('bootstatus', 'xcrun', 'simctl', 'bootstatus', device, '-b', timeout=240)
        except subprocess.TimeoutExpired:
            # The observer timed out, not necessarily the booted simulator. Inspect
            # the same UUID before continuing observation; never recreate/reboot it.
            report['initial_boot_observer_timed_out'] = True
            inventory = json.loads(run('devices-after-observer-timeout', 'xcrun', 'simctl', 'list', 'devices', '--json'))
            matches = [d for group in inventory['devices'].values() for d in group if d['udid'] == device]
            report['device_after_observer_timeout'] = matches
            if len(matches) != 1 or matches[0].get('state') != 'Booted':
                raise
            # Booted is necessary, not sufficient. Only an actual bootstatus success
            # can pass this preflight; a second timeout remains a real failure.
            run('bootstatus-continued', 'xcrun', 'simctl', 'bootstatus', device, '-b', timeout=240)
        report.update(status='runtime-boot-verified', device=device)
    except BaseException as error:
        report.update(status='failed', error=repr(error))
        raise
    finally:
        if device:
            try:
                run('shutdown', 'xcrun', 'simctl', 'shutdown', device)
            except subprocess.SubprocessError as error:
                report['shutdown_error'] = repr(error)
            try:
                run('delete', 'xcrun', 'simctl', 'delete', device)
                report['temporary_device_deleted'] = True
            except subprocess.SubprocessError as error:
                report.update(status='failed', cleanup_error=repr(error))
        (OUTPUT / 'report.json').write_bytes((json.dumps(report, indent=2) + '\n').encode('utf-8'))
    assert report['status'] == 'runtime-boot-verified', report


if __name__ == '__main__':
    main()
