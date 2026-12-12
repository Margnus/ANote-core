"""Exercise binary transport and failure ownership with a fake ADB, never device metrics."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch

from analyze_android_m1_trace import verify_capture
from capture_android_m1 import PREVIEW_PACKAGE, PROFILE_PACKAGE
from capture_android_m1_trace import DIAGNOSTIC_NO_GFX, FULL, capture, record_with_ack, trace_config


def checks():
    payload = b'\x0a\x03\x00\x0d\x0a\x80\xff\x0a'
    digest = hashlib.sha256(payload).hexdigest()
    cases = ['exact-binary', 'recording-callback-artifacts', 'profile-package', 'diagnostic-no-gfx', 'translated-newlines', 'empty-pull', 'digest-changed',
             'record-timeout', 'pull-failed', 'fingerprint-changed', 'cleanup-failed',
             'cleanup-unavailable', 'malformed-digest', 'interrupted']
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        for case in cases:
            package = PROFILE_PACKAGE if case == 'profile-package' else PREVIEW_PACKAGE
            profile = DIAGNOSTIC_NO_GFX if case == 'diagnostic-no-gfx' else FULL
            calls = []
            remote = [None]
            digest_calls = [0]
            fingerprints = [0]

            def run(argv, **kwargs):
                assert argv[:3] == ['fake-adb', '-s', 'selected-device']
                args = argv[3:]
                calls.append(args)
                output, code = b'', 0
                if args == ['get-state']:
                    output = b'device'
                elif args[:2] == ['shell', 'getprop']:
                    fingerprints[0] += 1
                    output = b'changed' if case == 'fingerprint-changed' and fingerprints[0] == 2 else b'fixed'
                elif args[:2] == ['shell', 'perfetto']:
                    remote[0] = args[-1]
                    assert remote[0].startswith('/data/misc/perfetto-traces/notecore-m1-')
                    assert b'duration_ms: 5000' in kwargs['input'] and kwargs['timeout'] == 35
                    assert f'atrace_apps: "{package}"'.encode() in kwargs['input']
                    assert (b'atrace_categories: "gfx"' in kwargs['input']) == (profile == FULL)
                    assert kwargs['input'] == trace_config(5, package, profile)
                    if case == 'record-timeout':
                        raise subprocess.TimeoutExpired(argv, 35, output=b'partial', stderr=b'timeout')
                    if case == 'interrupted':
                        raise KeyboardInterrupt()
                elif args[:2] == ['shell', 'sha256sum']:
                    digest_calls[0] += 1
                    sha = '0' * 64 if case == 'digest-changed' and digest_calls[0] == 2 else digest
                    output = (sha + '  ' + remote[0]).encode()
                    if case == 'malformed-digest':
                        output = (sha + '  /different-file.pftrace').encode()
                elif args[0] == 'pull':
                    data = payload.replace(b'\n', b'\r\n') if case == 'translated-newlines' else payload
                    Path(args[-1]).write_bytes(b'' if case == 'empty-pull' else data)
                    code = 1 if case == 'pull-failed' else 0
                elif args[:2] == ['shell', 'rm']:
                    assert args[2] == remote[0]
                    if case == 'cleanup-unavailable':
                        raise OSError('ADB unavailable after verified pull')
                    code = 1 if case == 'cleanup-failed' else 0
                else:
                    raise AssertionError(args)
                return subprocess.CompletedProcess(argv, code, output, b'')

            released = []
            def acknowledged(command, config, directory, timeout, ready):
                result = run(command, input=config, timeout=timeout)
                (directory / 'record.stdout.txt').write_bytes(result.stdout)
                (directory / 'record.stderr.txt').write_bytes(result.stderr)
                ready()
                return result.returncode

            error = None
            with patch('capture_android_m1_trace.subprocess.run', side_effect=run), patch(
                    'capture_android_m1_trace.record_with_ack', side_effect=acknowledged):
                try:
                    callback = (lambda: released.append(True)) if case == 'recording-callback-artifacts' else None
                    capture('fake-adb', 'selected-device', root / case, seconds=5, package=package, profile=profile,
                            on_recording=callback)
                except (ValueError, RuntimeError, KeyboardInterrupt) as caught:
                    error = caught
            if case == 'recording-callback-artifacts':
                assert released == [True]
                assert verify_capture(root / case)['status'] == 'trace-file-collected'
            receipt = (root / case / 'trace.json').read_bytes()
            assert receipt.endswith(b'\n') and b'\r\n' not in receipt
            report = json.loads(receipt)
            assert not report['m1_accepted'] and not report['trace_metrics_verified']
            for label, record in report['artifacts'].items():
                for suffix, key in [('.stdout.txt', 'sha256'), ('.stderr.txt', 'stderr_sha256')]:
                    assert hashlib.sha256((root / case / (label + suffix)).read_bytes()).hexdigest() == record[key]
            removed = any(args[:2] == ['shell', 'rm'] for args in calls)
            if case in ('exact-binary', 'recording-callback-artifacts', 'profile-package', 'diagnostic-no-gfx',
                        'cleanup-failed', 'cleanup-unavailable'):
                assert error is None and report['status'] == 'trace-file-collected'
                assert report['trace_sha256'] == digest and removed
                assert report['remote_removed'] == (case in ('exact-binary', 'recording-callback-artifacts', 'profile-package', 'diagnostic-no-gfx'))
            else:
                assert error is not None and report['status'] == 'incomplete' and not removed
            if case == 'record-timeout':
                assert (root / case / 'record.stdout.txt').read_bytes() == b'partial'
            if case == 'profile-package':
                assert verify_capture(root / case)['package'] == PROFILE_PACKAGE
                report['package'] = PREVIEW_PACKAGE
                (root / case / 'trace.json').write_text(json.dumps(report), encoding='utf-8')
                try:
                    verify_capture(root / case)
                except ValueError as error:
                    assert 'configuration does not identify' in str(error)
                else:
                    raise AssertionError('relabeled trace accepted')
            if case == 'diagnostic-no-gfx':
                directory = root / case
                assert verify_capture(directory)['capture_profile'] == DIAGNOSTIC_NO_GFX
                report['capture_profile'] = FULL
                (directory / 'trace.json').write_text(json.dumps(report), encoding='utf-8')
                try:
                    verify_capture(directory)
                except ValueError as error:
                    assert 'differs from the bound capture profile' in str(error)
                else:
                    raise AssertionError('diagnostic trace relabeled as full')
        release = root / 'release'
        program = (
            'import sys, time; from pathlib import Path\n'
            'assert sys.stdin.buffer.read() == b"known config"\n'
            'print("Connected to the Perfetto traced service, TTL: 5s", file=sys.stderr, flush=True)\n'
            'deadline = time.monotonic() + 3\n'
            'while not Path(sys.argv[1]).exists() and time.monotonic() < deadline: time.sleep(.01)\n'
            'assert Path(sys.argv[1]).exists()'
        )
        assert record_with_ack([sys.executable, '-c', program, str(release)], b'known config', root, 4,
                               lambda: release.touch()) == 0
        release.unlink()
        try:
            record_with_ack([sys.executable, '-c', 'import sys; sys.stdin.read()'],
                            b'known config', root, 1, lambda: release.touch())
        except RuntimeError as error:
            assert 'did not acknowledge recording' in str(error) and not release.exists()
        else:
            raise AssertionError('workload released without a recorder acknowledgment')
        cases.append('recorder-acknowledgment-gates-workload')
        for seconds in (0, 4, 3601, True, 5.5):
            with patch('capture_android_m1_trace.subprocess.run') as mocked:
                try:
                    capture('fake-adb', 'device', root / 'invalid', seconds)
                except ValueError:
                    pass
                else:
                    raise AssertionError(seconds)
                mocked.assert_not_called()
                assert not (root / 'invalid').exists()
    return {'status': 'passed', 'scope': 'fake ADB protocol only', 'checks': cases + ['invalid-duration'],
            'm1_accepted': False}


if __name__ == '__main__':
    print(json.dumps(checks(), indent=2))
