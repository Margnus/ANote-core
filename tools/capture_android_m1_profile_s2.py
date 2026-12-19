"""Capture the fixed S2 workload in one Android Profile instrumentation process."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from hashlib import sha256 as hash_bytes
import json
from pathlib import Path
import re
import subprocess
import time
import uuid

from analyze_android_m1_trace import check_capture_window, verify_capture
from capture_android_m1 import PROFILE_PACKAGE, capture as snapshot, is_emulator_device
from capture_android_m1_trace import capture as record, trace_config, FULL
from verify_android_m1_session import read_capture, read_sample, sha256, timestamp

RUNNER = PROFILE_PACKAGE + '.test/dev.notecore.app.ViewportInstrumentation'
S2_SHA256 = '2c13f54f3747e1f1e62a1691cc6214f3fb215fe2f6a6a4ef7709546cac3dd524'


def profile_snapshot(path, apk_digest, emulator_preflight):
    data, device, _, _, digest, raw, _ = read_capture(path, apk_digest, emulator_preflight=emulator_preflight)
    if device[3] != PROFILE_PACKAGE:
        raise ValueError('snapshot does not identify the Profile package')
    return data, device, read_sample(raw, data['samples'][0], '', PROFILE_PACKAGE, 0), digest


def instrumentation_result(text, pid):
    phases = re.findall(r'^INSTRUMENTATION_STATUS: m1_s2_capture_phase=(BEFORE|AFTER)\n'
                        r'INSTRUMENTATION_STATUS: m1_s2_capture_pid=(\d+)\n'
                        r'INSTRUMENTATION_STATUS_CODE: 0$', text, re.MULTILINE)
    if phases != [('BEFORE', str(pid)), ('AFTER', str(pid))]:
        raise ValueError('expected one ordered BEFORE and AFTER for the recorded PID')
    lines = re.findall(r'^INSTRUMENTATION_RESULT: mixed_s2=(.+)$', text, re.MULTILINE)
    if (len(lines) != 1 or text.splitlines()[-2:] != [
            'INSTRUMENTATION_RESULT: mixed_s2_status=passed', 'INSTRUMENTATION_CODE: -1']):
        raise ValueError('missing successful Profile S2 instrumentation result')
    result = json.loads(lines[0])
    expected = {'profileProcessPid': pid, 'profilePackage': PROFILE_PACKAGE, 'packagedFixture': True,
                'checkpointSha256': S2_SHA256, 'beforeStrokes': 10000, 'afterStrokes': 10001,
                'mixedObjects': 100, 'revision': 2, 'windowPublications': 3, 'releaseCallbacks': 3,
                'resizedCommittedPixel': True, 'filesWritten': 0}
    if any(result.get(key) != value for key, value in expected.items()):
        raise ValueError('S2 result does not match the fixed workload and recorded Profile process')
    return result


def candidate_binding(receipt, apk_digest, test_digest):
    payload = receipt.read_bytes()
    data = json.loads(payload)
    if not isinstance(data, dict):
        raise ValueError('expected a fixed Android Profile candidate receipt')
    source = data.get('source_commit')
    profile = data.get('android_profile')
    if (data.get('status') != 'candidate-preflight-verified' or not isinstance(source, str)
            or not re.fullmatch(r'[0-9a-f]{40}', source) or not isinstance(profile, dict)
            or profile.get('profileable_by_shell') is not True):
        raise ValueError('expected a fixed Android Profile candidate receipt')
    if (profile.get('apk_sha256'), profile.get('test_apk_sha256')) != (apk_digest, test_digest):
        raise ValueError('APK pair differs from the fixed Android Profile candidate')
    return {'source_commit': source, 'receipt_sha256': hash_bytes(payload).hexdigest(),
            'apk_sha256': apk_digest, 'test_apk_sha256': test_digest}


def verify_profile_run(directory, apk, test_apk, candidate_receipt=None):
    receipt = directory / 's2-capture.json'
    data = json.loads(receipt.read_bytes())
    emulator = data['emulator_preflight']
    if (data['status'] != 's2-capture-verified' or data['m1_accepted'] is not False
            or data['trace_metrics_verified'] is not False or type(emulator) is not bool):
        raise ValueError('expected a completed Profile S2 capture')
    apk_digest, test_digest = sha256(apk), sha256(test_apk)
    if (data['apk_sha256'], data['test_apk_sha256']) != (apk_digest, test_digest):
        raise ValueError('the supplied APK pair differs from the capture')
    candidate = None
    if candidate_receipt is not None:
        candidate = candidate_binding(candidate_receipt, apk_digest, test_digest)
    if 'fixed_candidate' in data and (candidate is None or data['fixed_candidate'] != candidate):
        raise ValueError('capture requires its original fixed Android Profile candidate receipt')
    pre, device, identity, pre_sha = profile_snapshot(directory / 'pre', apk_digest, emulator)
    post, post_device, post_identity, post_sha = profile_snapshot(directory / 'post', apk_digest, emulator)
    if (device != post_device or identity != post_identity or identity != data['process_identity']
            or data['snapshot_sha256'] != {'pre': pre_sha, 'post': post_sha}):
        raise ValueError('Profile snapshots do not match the capture device and process')
    trace = verify_capture(directory / 'trace')
    check_capture_window(trace, pre, post)
    if ((trace['serial'], trace['fingerprint'], trace['package'], trace['capture_profile']) !=
            (*device[:2], PROFILE_PACKAGE, FULL)
            or (trace['trace_sha256'], trace['trace_bytes'], trace['seconds']) !=
            (data['trace_sha256'], data['trace_bytes'], data['recording_seconds'])
            or not timestamp(trace['started_utc']) <= timestamp(data['after_observed_utc']) <= timestamp(trace['finished_utc'])):
        raise ValueError('Profile trace does not match the recording and observed workload window')
    log = directory / 'instrumentation.log'
    result = instrumentation_result(log.read_text(encoding='utf-8'), identity['pid'])
    if sha256(log) != data['instrumentation_sha256'] or result != data['result']:
        raise ValueError('raw Profile instrumentation differs from the capture receipt')
    # The recorder queried the installed test APK before and after the workload.
    adb_log = (directory / 'adb.log').read_text(encoding='utf-8')
    package_command = repr(('pm', 'path', PROFILE_PACKAGE + '.test'))
    installed = re.findall(rf"^0 {re.escape(package_command)}\npackage:(/data/app/[A-Za-z0-9_./+=@~-]+\.apk)$",
                           adb_log, re.MULTILINE)
    if len(installed) != 2 or len(set(installed)) != 1:
        raise ValueError('expected matching raw installed Profile test APK paths')
    path = installed[0]
    sha_command = repr(('sha256sum', path))
    measured = re.findall(rf'^0 {re.escape(sha_command)}\n([0-9a-f]{{64}})[ \t]+{re.escape(path)}$',
                          adb_log, re.MULTILINE)
    if measured != [test_digest, test_digest]:
        raise ValueError('raw installed Profile test APK hashes differ')
    report = {'status': 's2-capture-replayed', 'capture_sha256': sha256(receipt), 'process_identity': identity,
            'emulator_preflight': emulator, 'trace_sha256': trace['trace_sha256'],
            'trace_metrics_verified': False, 'm1_accepted': False}
    if candidate is not None:
        report.update(fixed_candidate=candidate, fixed_candidate_recorded='fixed_candidate' in data)
    return report


def capture(adb, serial, apk, test_apk, output, seconds, emulator_preflight=False, candidate_receipt=None):
    trace_config(seconds, PROFILE_PACKAGE, FULL)
    test_digest = sha256(test_apk)
    apk_digest = sha256(apk)
    candidate = candidate_binding(candidate_receipt, apk_digest, test_digest) if candidate_receipt else None
    output.mkdir(parents=True, exist_ok=False)
    instrumentation = output / 'instrumentation.log'
    token = uuid.uuid4().hex
    prefix = [adb, '-s', serial]
    report = {'status': 'incomplete', 'apk_sha256': apk_digest, 'test_apk_sha256': test_digest,
              'emulator_preflight': emulator_preflight, 'm1_accepted': False}
    if candidate is not None:
        report['fixed_candidate'] = candidate

    def shell(*args):
        result = subprocess.run([*prefix, 'shell', *args], capture_output=True, text=True, timeout=25)
        with (output / 'adb.log').open('a', encoding='utf-8') as log:
            log.write(f'{result.returncode} {args!r}\n{result.stdout}{result.stderr}\n')
        result.check_returncode()
        return result.stdout.strip()

    def check_test_package():
        reported = shell('pm', 'path', PROFILE_PACKAGE + '.test')
        match = re.fullmatch(r'package:(/data/app/[A-Za-z0-9_./+=@~-]+\.apk)', reported)
        if match is None:
            raise ValueError('expected one installed Profile test APK')
        path = match[1]
        if shell('sha256sum', path).split() != [test_digest, path]:
            raise ValueError('installed Profile test APK differs from the supplied APK')

    def wait_for_phase(process, phase, recording=None):
        deadline = time.monotonic() + 540
        while time.monotonic() < deadline:
            text = instrumentation.read_text(encoding='utf-8', errors='replace')
            for status in text.split('INSTRUMENTATION_STATUS_CODE:')[:-1]:
                if f'INSTRUMENTATION_STATUS: m1_s2_capture_phase={phase}\n' in status:
                    pid, = re.findall(r'^INSTRUMENTATION_STATUS: m1_s2_capture_pid=(\d+)$', status, re.MULTILINE)
                    return int(pid)
            if process.poll() is not None:
                raise RuntimeError(f'instrumentation exited before {phase}; raw output retained')
            if recording is not None and recording.done():
                recording.result()
                raise RuntimeError('recording completed before S2 reached AFTER')
            time.sleep(0.1)
        raise RuntimeError(f'instrumentation did not report {phase}')

    def release(phase):
        shell('am', 'broadcast', '-p', PROFILE_PACKAGE, '-a', 'dev.notecore.app.M1_S2_' + phase,
              '--es', 'token', token)

    def take_snapshot(label):
        snapshot(adb, serial, output / label, emulator_preflight, apk, package=PROFILE_PACKAGE)
        return profile_snapshot(output / label, apk_digest, emulator_preflight)

    try:
        is_emulator = is_emulator_device(serial, shell('getprop', 'ro.kernel.qemu'), shell('getprop', 'ro.boot.qemu'))
        if is_emulator != emulator_preflight:
            raise ValueError('device does not match the requested capture mode')
        check_test_package()
        with instrumentation.open('wb') as log:
            process = subprocess.Popen([*prefix, 'shell', 'am', 'instrument', '-w', '-r',
                                       '-e', 'notecore_case', 'mixed_s2_profile_store',
                                       '-e', 'notecore_capture_token', token, RUNNER], stdout=log, stderr=subprocess.STDOUT)
            try:
                pid = wait_for_phase(process, 'BEFORE')
                pre, before, identity, pre_digest = take_snapshot('pre')
                if identity['pid'] != pid:
                    raise ValueError('pre snapshot PID differs from the instrumentation PID')
                with ThreadPoolExecutor(max_workers=1) as executor:
                    future = executor.submit(record, adb, serial, output / 'trace', seconds, PROFILE_PACKAGE,
                                             on_recording=lambda: release('BEFORE'))
                    if wait_for_phase(process, 'AFTER', future) != pid:
                        raise ValueError('instrumentation PID changed during S2')
                    after_observed = datetime.now(timezone.utc).isoformat()
                    if re.search(rb'Wrote [0-9]+ bytes into ', (output / 'trace' / 'record.stderr.txt').read_bytes()):
                        raise RuntimeError('Perfetto had already stopped before the S2 checkpoint was observed')
                    future.result()
                post, after, after_identity, post_digest = take_snapshot('post')
                if before != after or identity != after_identity:
                    raise ValueError('device, package or process identity changed during S2')
                check_test_package()
                trace = verify_capture(output / 'trace')
                check_capture_window(trace, pre, post)
                if trace['fingerprint'] != before[1] or trace['serial'] != serial:
                    raise ValueError('Perfetto captured another device')
                release('AFTER')
                if process.wait(timeout=25) != 0:
                    raise RuntimeError('instrumentation failed; raw output retained')
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait()
        result = instrumentation_result(instrumentation.read_text(encoding='utf-8'), pid)
        report.update(status='s2-capture-verified', process_identity=identity, after_observed_utc=after_observed,
                      snapshot_sha256={'pre': pre_digest, 'post': post_digest}, trace_sha256=trace['trace_sha256'],
                      trace_bytes=trace['trace_bytes'], recording_seconds=trace['seconds'], trace_metrics_verified=False,
                      instrumentation_sha256=sha256(instrumentation), result=result)
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        report['error'] = str(error)
        raise
    finally:
        (output / 's2-capture.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb')
    parser.add_argument('--serial')
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--verify', type=Path, help='replay the checks against an archived capture')
    modes.add_argument('--check-candidate', action='store_true', help='verify the fixed APK pair before installation')
    parser.add_argument('--candidate-receipt', type=Path, help='bind the APK pair to its fixed Profile candidate')
    for name in ('apk', 'test-apk', 'output'):
        parser.add_argument('--' + name, type=Path, required=name != 'output')
    parser.add_argument('--seconds', type=int, default=310)
    parser.add_argument('--emulator-preflight', action='store_true')
    args = parser.parse_args()
    if args.check_candidate:
        if args.candidate_receipt is None:
            parser.error('--check-candidate requires --candidate-receipt')
        print(json.dumps(candidate_binding(args.candidate_receipt, sha256(args.apk), sha256(args.test_apk)), indent=2))
    elif args.verify is not None:
        print(json.dumps(verify_profile_run(args.verify, args.apk, args.test_apk, args.candidate_receipt), indent=2))
    else:
        if args.adb is None or args.serial is None or args.output is None:
            parser.error('capture requires --adb, --serial and --output')
        capture(args.adb, args.serial, args.apk, args.test_apk, args.output, args.seconds,
                args.emulator_preflight, args.candidate_receipt)
        print(args.output)
