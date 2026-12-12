"""Record a bounded Perfetto file and pull it byte-exactly; no M-1 metric acceptance."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import uuid

from capture_android_m1 import PACKAGES, PREVIEW_PACKAGE, require_package

FULL = 'full'
DIAGNOSTIC_NO_GFX = 'diagnostic-no-gfx'


def trace_config(seconds, package, profile):
    require_package(package)
    if type(seconds) is not int or not 5 <= seconds <= 3600:
        raise ValueError('trace duration must be 5..3600 seconds')
    if profile not in (FULL, DIAGNOSTIC_NO_GFX):
        raise ValueError('unknown trace capture profile')
    template = Path(__file__).resolve().parent / 'probes/m1-android-perfetto.pbtxt'
    config, count = re.subn(rb'(?m)^duration_ms: [0-9]+\r?$',
                            f'duration_ms: {seconds * 1000}'.encode(), template.read_text(encoding='utf-8').encode())
    if count != 1:
        raise ValueError('expected exactly one trace duration in the reviewed configuration')
    config, count = re.subn(rb'(?m)^([ \t]*atrace_apps:[ \t]*)"dev\.notecore\.preview"[ \t]*\r?$',
                            lambda match: match[1] + f'"{package}"'.encode(), config)
    if count != 1:
        raise ValueError('expected exactly one preview package in the reviewed configuration')
    if profile == DIAGNOSTIC_NO_GFX:
        config, count = re.subn(rb'(?m)^[ \t]*atrace_categories:[ \t]*"gfx"[ \t]*\n', b'', config)
        if count != 1:
            raise ValueError('expected exactly one gfx category in the reviewed configuration')
    return config


def record_with_ack(command, config, directory, timeout, ready):
    # The foreground client acknowledges the actual traced service connection on stderr.
    stderr_path = directory / 'record.stderr.txt'
    with (directory / 'record.stdout.txt').open('wb') as stdout, stderr_path.open('wb') as stderr:
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=stdout, stderr=stderr) as process:
            try:
                process.stdin.write(config)
                process.stdin.close()
                deadline = time.monotonic() + min(30, timeout)
                while not re.search(rb'Connected to the Perfetto traced service, TTL: [0-9]+s',
                                    stderr_path.read_bytes()):
                    if process.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError('Perfetto did not acknowledge recording; raw output retained')
                    time.sleep(0.05)
                if process.poll() is not None:
                    raise RuntimeError('Perfetto stopped before the workload began')
                ready()
                process.wait(timeout=timeout)
                return process.returncode
            finally:
                if process.poll() is None:
                    process.kill()


def capture(adb, serial, output, seconds=310, package=PREVIEW_PACKAGE, profile=FULL, *, on_recording=None):
    config = trace_config(seconds, package, profile)
    output = Path(output)
    output.mkdir(parents=True, exist_ok=False)
    remote = '/data/misc/perfetto-traces/notecore-m1-' + uuid.uuid4().hex + '.pftrace'
    artifacts = {}
    now = lambda: datetime.now(timezone.utc).isoformat()
    report = {'schema': 1, 'status': 'incomplete', 'serial': serial, 'seconds': seconds, 'package': package,
              'capture_profile': profile,
              'remote_path': remote, 'remote_removed': False, 'artifacts': artifacts,
              'started_utc': now(), 'trace_metrics_verified': False, 'm1_accepted': False,
              'scope': 'Byte-exact Perfetto transport; pair with process/APK snapshots and inspect trace signals'}
    (output / 'config.pbtxt').write_bytes(config)
    report['config_sha256'] = hashlib.sha256(config).hexdigest()

    def run(label, *args, timeout=30, data=None):
        try:
            result = subprocess.run([adb, '-s', serial, *args], input=data,
                                    capture_output=True, timeout=timeout)
            stdout, stderr, code = result.stdout, result.stderr, result.returncode
        except subprocess.TimeoutExpired as error:
            stdout, stderr, code = error.stdout or b'', error.stderr or b'', None
        (output / (label + '.stdout.txt')).write_bytes(stdout)
        (output / (label + '.stderr.txt')).write_bytes(stderr)
        artifacts[label] = {'returncode': code, 'sha256': hashlib.sha256(stdout).hexdigest(),
                            'stderr_sha256': hashlib.sha256(stderr).hexdigest()}
        if code != 0:
            raise RuntimeError(f'{label} ' + ('timed out' if code is None else 'failed') + '; raw output retained')
        return stdout.decode('utf-8', errors='strict').strip()

    def digest(label):
        fields = run(label, 'shell', 'sha256sum', remote).split()
        if len(fields) != 2 or fields[1] != remote or not re.fullmatch('[0-9a-f]{64}', fields[0]):
            raise ValueError('invalid remote trace digest')
        return fields[0]

    try:
        if run('state', 'get-state') != 'device':
            raise ValueError('device is not ready')
        fingerprint = run('fingerprint-before', 'shell', 'getprop', 'ro.build.fingerprint')
        if not fingerprint:
            raise ValueError('missing device fingerprint')
        # Never stream protobuf through adb shell stdout: Windows can translate LF bytes.
        record_args = ('shell', 'perfetto', '--txt', '-c', '-', '-o', remote)
        if on_recording is None:
            run('record', *record_args, timeout=seconds + 30, data=config)
        else:
            code = None
            try:
                code = record_with_ack([adb, '-s', serial, *record_args], config, output,
                                       seconds + 30, on_recording)
            finally:
                artifacts['record'] = {'returncode': code, **{
                    key: hashlib.sha256(path.read_bytes()).hexdigest()
                    for stream, key in (('stdout', 'sha256'), ('stderr', 'stderr_sha256'))
                    if (path := output / f'record.{stream}.txt').is_file()
                }}
            if code:
                raise RuntimeError('record failed; raw output retained')
        expected = digest('remote-sha256-before')
        trace = output / 'interaction.pftrace'
        run('pull', 'pull', remote, str(trace), timeout=120)
        if not trace.is_file() or trace.stat().st_size == 0:
            raise ValueError('pulled trace is empty or missing')
        actual = hashlib.sha256(trace.read_bytes()).hexdigest()
        report.update(trace_sha256=actual, trace_bytes=trace.stat().st_size)
        if actual != expected or digest('remote-sha256-after') != expected:
            raise ValueError('trace bytes changed between device and host')
        if run('fingerprint-after', 'shell', 'getprop', 'ro.build.fingerprint') != fingerprint:
            raise ValueError('device fingerprint changed during capture')
        report['fingerprint'] = fingerprint
        report['status'] = 'trace-file-collected'
        # Delete only this invocation's generated remote file after verified local retention.
        try:
            run('cleanup', 'shell', 'rm', remote)
            report['remote_removed'] = True
        except (OSError, ValueError, RuntimeError) as error:
            report['cleanup_error'] = str(error)
        return report
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
        report['error'] = str(error)
        raise
    except KeyboardInterrupt:
        report['error'] = 'capture interrupted; remote trace may remain at the recorded path'
        raise
    finally:
        report['finished_utc'] = now()
        receipt = json.dumps(report, ensure_ascii=False, indent=2) + '\n'
        (output / 'trace.json').write_bytes(receipt.encode('utf-8'))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', required=True)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--output', required=True, help='New evidence directory')
    parser.add_argument('--seconds', type=int, default=310)
    parser.add_argument('--package', choices=PACKAGES, default=PREVIEW_PACKAGE)
    parser.add_argument('--diagnostic-no-gfx', action='store_true', help='Omit only gfx for a diagnostic comparison')
    args = parser.parse_args()
    profile = DIAGNOSTIC_NO_GFX if args.diagnostic_no_gfx else FULL
    result = capture(args.adb, args.serial, args.output, args.seconds, args.package, profile)
    print(json.dumps(result, ensure_ascii=False, indent=2))
