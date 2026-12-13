"""Check that an iPad capture still matches its original IPA and raw Instruments files."""
import argparse
from datetime import datetime
import json
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

from capture_apple_m1 import (
    CAPTURE_FILES, LEGACY_CAPTURE_FILES, HARDWARE_UDID, capture_artifacts, installed_executable,
    preview_process, read_candidate, sha256, validate_trace,
)


def verify_replayed_toc(trace, recorded):
    command = ['xcrun', 'xctrace', 'export', '--input', str(trace), '--toc']
    try:
        replayed = subprocess.run(command, capture_output=True, check=True, timeout=120).stdout
    except subprocess.SubprocessError as error:
        raise ValueError('could not re-export the Instruments trace TOC') from error
    try:
        if ET.canonicalize(replayed, strip_text=True) != ET.canonicalize(recorded, strip_text=True):
            raise ValueError('archived trace TOC differs from the recorded TOC')
    except ET.ParseError as error:
        raise ValueError('trace TOC contains invalid XML') from error


def verify(directory, ipa, *, replay_toc=False):
    receipt = directory / 'capture.json'
    if receipt.is_symlink():
        raise ValueError('capture receipt must be a regular file')
    data = json.loads(receipt.read_bytes())
    if (data['schema'] not in (2, 3, 4, 5) or data['status'] != 'trace-collected'
            or data['m1_accepted'] is not False or data['installed_binary_sha256_verified'] is not False):
        raise ValueError('expected a completed capture with pending device acceptance')
    device = data['device_udid']
    if not HARDWARE_UDID.fullmatch(device):
        raise ValueError('invalid hardware UDID')
    if type(data['pid']) is not int or data['pid'] < 1:
        raise ValueError('invalid process ID')
    started = datetime.fromisoformat(data['started_utc'])
    finished = datetime.fromisoformat(data['finished_utc'])
    if started.tzinfo is None or finished.tzinfo is None or finished < started:
        raise ValueError('invalid capture timestamps')
    executable, candidate = read_candidate(ipa)
    if candidate != data['candidate']:
        raise ValueError('IPA does not match the capture receipt')
    steps = data['steps']
    checked_install = data['schema'] >= 3
    checked_target = data['schema'] >= 4
    checked_hardware = data['schema'] >= 5
    expected_steps = CAPTURE_FILES if checked_install else LEGACY_CAPTURE_FILES
    if set(steps) != expected_steps or any(
        step['status'] != 'recorded' or step['returncode'] != 0 for step in steps.values()
    ):
        raise ValueError('missing or failed recording step')
    device_steps = {'device': 'details', 'installed': 'apps',
                    'process-before': 'processes', 'process-after': 'processes'}
    if checked_install:
        device_steps['installed-after'] = 'apps'
    for name, topic in device_steps.items():
        if steps[name]['command'][:7] != ['xcrun', 'devicectl', 'device', 'info', topic, '--device', device]:
            raise ValueError(f'{name} command does not match the recorded device')
        if checked_install and topic == 'apps' and steps[name]['command'][-2:] != ['--bundle-id', candidate['bundle']]:
            raise ValueError(f'{name} command does not match the candidate bundle')
    if steps['record']['command'][:7] != [
        'xcrun', 'xctrace', 'record', '--device', device, '--attach', str(data['pid']),
    ]:
        raise ValueError('Instruments command does not match the recorded device and PID')
    artifacts = capture_artifacts(directory)
    if not {f'{name}.{stream}' for name in steps for stream in ('stdout', 'stderr')}.issubset(artifacts):
        raise ValueError('missing raw recording output')
    if artifacts != data['artifact_sha256']:
        raise ValueError('capture artifact digest mismatch or unexpected file')
    location = None
    if checked_install:
        location, later = (installed_executable((directory / (name + '.stdout')).read_bytes(), executable, candidate)
                           for name in ('installed', 'installed-after'))
        if location != later:
            raise ValueError('installed preview location changed during trace')
    before, after = (preview_process((directory / (name + '.stdout')).read_bytes(), executable, data['pid'], location)
                     for name in ('process-before', 'process-after'))
    if not checked_install and before != after:
        raise ValueError('preview executable changed during trace')
    validate_trace(directory, expected_pid=data['pid'] if checked_target else None, expected_path=location,
                   expected_device=device if checked_hardware else None)
    if replay_toc:
        verify_replayed_toc(directory / 'recording.trace', (directory / 'trace-toc.stdout').read_bytes())
        if capture_artifacts(directory) != artifacts:
            raise ValueError('capture changed while replaying the trace TOC')
    return {'status': 'trace-evidence-verified', 'capture_sha256': sha256(receipt),
            'ipa_sha256': candidate['ipa_sha256'], 'artifact_count': len(artifacts),
            'installed_app_metadata_verified': checked_install,
            'trace_target_verified': checked_target, 'trace_hardware_udid_verified': checked_hardware,
            'trace_toc_replayed': replay_toc,
            'installed_binary_sha256_verified': False, 'trace_metrics_verified': False, 'm1_accepted': False}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--capture', type=Path, required=True)
    parser.add_argument('--ipa', type=Path, required=True)
    parser.add_argument('--replay-toc', action='store_true',
                        help='re-export the TOC from recording.trace using the selected local Xcode')
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.capture, args.ipa, replay_toc=args.replay_toc), indent=2))
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.exit(1, f'{error}\n')
