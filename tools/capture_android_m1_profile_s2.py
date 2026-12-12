"""Capture the fixed S2 workload in one Android Profile instrumentation process."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import subprocess
import time
import uuid

from analyze_android_m1_trace import check_capture_window, verify_capture
from capture_android_m1 import PROFILE_PACKAGE, capture as snapshot, is_emulator_device
from capture_android_m1_trace import capture as record, trace_config, FULL
from verify_android_m1_session import read_capture, read_sample, sha256

RUNNER = PROFILE_PACKAGE + '.test/dev.notecore.app.ViewportInstrumentation'


def capture(adb, serial, apk, test_apk, output, seconds, emulator_preflight=False):
    trace_config(seconds, PROFILE_PACKAGE, FULL)
    test_digest = sha256(test_apk)
    apk_digest = sha256(apk)
    output.mkdir(parents=True, exist_ok=False)
    instrumentation = output / 'instrumentation.log'
    token = uuid.uuid4().hex
    prefix = [adb, '-s', serial]
    report = {'status': 'incomplete', 'apk_sha256': apk_digest, 'test_apk_sha256': test_digest,
              'emulator_preflight': emulator_preflight, 'm1_accepted': False}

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
        data, device, _, _, digest, raw, _ = read_capture(output / label, apk_digest,
                                                         emulator_preflight=emulator_preflight)
        identity = read_sample(raw, data['samples'][0], '', PROFILE_PACKAGE, 0)
        return data, device, identity, digest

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
        results = instrumentation.read_text(encoding='utf-8')
        record_line, = re.findall(r'^INSTRUMENTATION_RESULT: mixed_s2=(.+)$', results, re.MULTILINE)
        result = json.loads(record_line)
        if (result['profileProcessPid'] != pid or result['profilePackage'] != PROFILE_PACKAGE
                or 'INSTRUMENTATION_RESULT: mixed_s2_status=passed' not in results):
            raise ValueError('S2 result does not match the recorded Profile process')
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
    parser.add_argument('--adb', required=True)
    parser.add_argument('--serial', required=True)
    for name in ('apk', 'test-apk', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--seconds', type=int, default=310)
    parser.add_argument('--emulator-preflight', action='store_true')
    args = parser.parse_args()
    capture(args.adb, args.serial, args.apk, args.test_apk, args.output, args.seconds, args.emulator_preflight)
    print(args.output)
