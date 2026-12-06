"""Run the full mixed checkpoint through the existing native Android frame bridge."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import time
import uuid

from mobile_sqlite_s2_fixture import pinned_bodies
from sqlite_checkpoint_fixture import commit, open_store
from sqlite_s2_segments import SegmentedCheckpoint
from verify_sqlite_s2_checkpoint import DOC, ROOT, assets

PRESSURE_PAGE_CASES = {'mixed_s2_pressure_page_narrow': 4, 'mixed_s2_pressure_page_wide': 8,
                       'mixed_s2_pressure_page_thin_fallback': 16}


def verify(args, work):
    sdk = Path(os.environ['ANDROID_HOME'])
    adb = sdk / 'platform-tools/adb'
    serial = f'emulator-{args.port}'
    name = 'NoteCoreS2Surface-' + uuid.uuid4().hex
    package = 'dev.notecore.preview'
    runner = package + '.test/dev.notecore.app.ViewportInstrumentation'
    bodies = pinned_bodies(args.input)
    originals = assets()
    body = args.input / 's2-before.bin'
    sqlite_handoff = args.case == 'mixed_s2_sqlite_store'
    pressure_page_width = PRESSURE_PAGE_CASES.get(args.case)
    if sqlite_handoff:
        seed = work / 'seed'
        seed.mkdir()
        with open_store(seed, initialize=True, segmented=True) as db:
            checkpoint = SegmentedCheckpoint.from_file(DOC, 1, body)
            receipt = commit(db, 's2-1', None, checkpoint, folder=seed,
                             resources=tuple(payload for payload, _ in originals.values()))
            assert (receipt.status, receipt.revision) == ('COMMITTED', 1)
            assert db.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchone() == (0, 0, 0)
        body = seed / 'checkpoint.sqlite'
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), data=None, timeout=60):
        argv = list(map(str, command))
        result = subprocess.run(argv, input=data, capture_output=True, timeout=timeout)
        stdout, stderr = (value.decode(errors='replace') for value in (result.stdout, result.stderr))
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'{result.returncode} {shlex.join(argv)}\n{stdout}{stderr}')
        if result.returncode not in codes:
            raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
        return stdout.strip()

    def device(*command, **options):
        return run(adb, '-s', serial, *command, **options)

    assert not any(row.split()[:1] == [serial] for row in run(adb, 'devices').splitlines())
    avds = work / 'avds'
    avd = avds / (name + '.avd')
    avd.mkdir(parents=True)
    (avds / (name + '.ini')).write_text(f'avd.ini.encoding=UTF-8\npath={avd}\ntarget=android-36\n',
                                      encoding='utf-8')
    config = {'AvdId': name, 'abi.type': 'arm64-v8a', 'hw.cpu.arch': 'arm64', 'hw.cpu.ncore': '4',
              'hw.ramSize': '4096', 'image.sysdir.1': str(args.image.resolve()) + '/',
              'tag.id': args.image.parent.name, 'disk.dataPartition.size': '2147483648',
              'hw.lcd.width': '1080', 'hw.lcd.height': '1040', 'hw.lcd.density': '160'}
    (avd / 'config.ini').write_text(''.join(f'{key}={value}\n' for key, value in config.items()), encoding='utf-8')
    environment = {**os.environ, 'ANDROID_AVD_HOME': str(avds), 'ANDROID_EMULATOR_HOME': str(work),
                   'ANDROID_USER_HOME': str(work)}
    with (args.output / 'emulator.log').open('wb') as stream:
        emulator = subprocess.Popen([sdk / 'emulator/emulator', '-avd', name, '-port', str(args.port),
                                     '-no-window', '-no-audio', '-no-snapshot', '-gpu', 'swiftshader_indirect'],
                                    env=environment, stdout=stream, stderr=subprocess.STDOUT)
        try:
            for _ in range(100):
                assert emulator.poll() is None
                if device('shell', 'getprop', 'sys.boot_completed', codes=(0, 1), timeout=10) == '1':
                    break
                time.sleep(2)
            else:
                raise RuntimeError('Emulator did not boot')
            assert device('emu', 'avd', 'name').splitlines() == [name, 'OK']
            assert device('shell', 'getprop', 'ro.build.version.sdk') == '36'
            build = device('shell', 'getprop', 'ro.build.fingerprint')
            device('shell', 'wm', 'dismiss-keyguard')
            device('shell', 'wm', 'size', '1080x1040')
            device('shell', 'wm', 'density', '160')
            for apk in ('debug/android-app-debug.apk', 'androidTest/debug/android-app-debug-androidTest.apk'):
                assert device('install', ROOT / 'android-app/build/outputs/apk' / apk).endswith('Success')
            device('shell', 'run-as', package, 'mkdir', '-p', 'cache/mixed-s2')
            def stage(name, content):
                device('shell', '-T', f'run-as {package} sh -c "cat > cache/mixed-s2/{name}"', data=content)
            stage('checkpoint.sqlite' if sqlite_handoff else 'body', body.read_bytes())
            for digest, (payload, _) in originals.items():
                stage(digest, payload)
            try:
                observation_timeout = {None: 160, 4: 300, 8: 420, 16: 420}[pressure_page_width]
                result = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'notecore_case', args.case, runner,
                                timeout=observation_timeout)
            finally:
                render_log = device('logcat', '-d', '-s', 'NoteCoreRender', 'AndroidRuntime', timeout=20)
            if pressure_page_width and 'INSTRUMENTATION_RESULT: mixed_s2_status=passed' not in result:
                device('shell', 'dumpsys', 'activity', 'exit-info', package, timeout=30)
                device('logcat', '-d', '-b', 'crash', timeout=20)
                device('logcat', '-d', '-s', 'ActivityManager', 'lmkd', 'lowmemorykiller', 'libc', timeout=20)
            assert 'INSTRUMENTATION_RESULT: mixed_s2_status=passed' in result, result
            line, = [row for row in result.splitlines() if row.startswith('INSTRUMENTATION_RESULT: mixed_s2=')]
            receipt = json.loads(line.split('=', 1)[1])
            assert receipt['checkpointSha256'] == bodies['before']['sha256']
        finally:
            if emulator.poll() is None:
                emulator.terminate()
                try:
                    emulator.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    emulator.kill()
                    emulator.wait()

    report = {'status': 'passed', 'api': 36, 'build': build, 'viewport': [1024, 768], **receipt,
              'scope': 'Full canonical S2 checkpoint in an instrumentation Activity using Android Canvas and the '
                       'existing AndroidInkFrameExperiment and SurfaceControl. No normal NoteStore adoption, '
                       'Apple host execution, device heap, or production storage evidence.'}
    if args.case == 'mixed_s2_store':
        report['scope'] = ('Full typed S2 in the original Android NoteStore, InkSurfaceHost and InkCanvasView '
                           'using controlled in-memory admission. No production save, ordinary file opening, '
                           'physical device, or Apple host evidence.')
    if args.case == 'mixed_s2_detach':
        assert receipt['windowDetachedAfterBufferQueued'] and receipt['releaseCallbacks'] == receipt['windowPublications'] == 3
        report['scope'] = ('Full typed S2 through the original Android host. Activity Window teardown requested '
                           'after the resized buffer is queued. Scope excludes physical GPU delays and disk writes.')
    if args.case == 'mixed_s2_connected_retirement':
        assert receipt['windowConnectedAtQueuedRetirement'] and not receipt['windowDetachedAfterBufferQueued']
        assert receipt['connectedRemovalStayedQueued']
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3 and receipt['revision'] == 2
        report['scope'] = ('Original NoteStore retired while a resized buffer was queued on an attached ViewRoot. '
                           'Checks actual buffer release and returns the edited in-memory canonical root.')
    if args.case == 'mixed_s2_highlighter':
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3
        assert receipt['highlighter']['alpha'] == 127 and receipt['highlighter']['sampleXs'] == [510, 514]
        assert receipt['highlighter']['retrace'] and receipt['resizedCommittedPixel']
        report['scope'] = ('Original Android host, complete S2 and a retraced translucent stroke across a tile boundary. '
                           'Compares observed active and committed window pixels against a single-opacity blend.')
    if args.case == 'mixed_s2_pressure':
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3
        pressure = receipt['pressure']
        assert pressure['sampleCount'] == 132
        assert pressure['probes'] == [[490, 354], [490, 356], [535, 356], [535, 354]]
        assert 0 <= pressure['maxEdgeChannelDelta'] <= 16
        assert receipt['resizedCommittedPixel']
        work_units = [int(value) for value in re.findall(r'staged-frame-result ack=PUBLISHED slices=\d+ work=(\d+)', render_log)]
        initial, committed, resized = work_units
        assert initial == 97_152_944 and initial < committed <= 100_000_000 and 0 < resized < committed
        report['published_work_units'] = dict(zip(('initial', 'committed', 'resized'), work_units))
        report['scope'] = 'Original Android host, complete S2 and a 132-sample pressure edit followed by native resize and release.'
    if pressure_page_width:
        wide = pressure_page_width == 8
        thin = pressure_page_width == 16
        assert receipt == {'checkpointSha256': bodies['before']['sha256'], 'width': pressure_page_width,
                           'publications': 2 if wide else 1, 'releases': 2 if wide else 1, 'resizedCommittedPixel': wide,
                           'thinColumns': 64 if thin else 0, 'affineColumns': 64 if thin else 0,
                           'rootPreserved': True, 'filesWritten': 0}
        stages = re.findall(r'staged-frame-result ack=(\w+) slices=(\d+) work=(\d+) reason=(\S+)', render_log)
        expected_stages = [('PUBLISHED', 'null')] * (2 if wide else 1)
        assert [(ack, reason) for ack, _, _, reason in stages] == expected_stages
        assert all(0 < int(work) <= 100_000_000 for _, _, work, _ in stages)
        if not thin: assert int(stages[0][2]) == (97_584_358 if wide else 68_075_559)
        if wide: assert int(stages[1][2]) < int(stages[0][2])
        reduced_work = [int(work) for work in re.findall(r'staged-reduced-sampling primaryWork=(\d+)', render_log)]
        if thin: assert len(reduced_work) == 1 and 0 < reduced_work[0] <= 100_000_000
        else: assert not reduced_work
        report['primary_budget_failure_work'] = reduced_work
        expected_dimensions = [('1024', '768'), ('960', '720')] if wide else [('1024', '768')]
        assert re.findall(r'frame-scheduled w=(\d+) h=(\d+)', render_log) == expected_dimensions
        report['stages'] = [{'ack': ack, 'slices': int(slices), 'work': int(work), 'reason': reason}
                            for ack, slices, work, reason in stages]
        report['scope'] = ('Original Android host: complete wide pressure page with a thin 2x2 strip amid reduced sampling.'
                           if thin else 'Original Android host: complete pressure pages published at 2x2 sampling.')
    if sqlite_handoff:
        assert receipt['sqliteStagedBytes'] == bodies['before']['bytes'] and receipt['sqliteSegments'] == 111
        assert receipt['resourcesPinnedAfterCatalogRemoval'] == receipt['resourcesEligibleAfterHostRelease'] == 16
        assert receipt['walBytesBeforeHostOpen'] == 0
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3 and receipt['resizedCommittedPixel']
        report['scope'] = ('API 36 SQLite snapshot staged inside the instrumentation sandbox and consumed by the '
                           'original NoteStore and InkSurfaceHost through controlled mixed-memory admission. '
                           'Resource collector eligibility verified before and after lease release.')
        report['seed_db_sha256'] = hashlib.sha256(body.read_bytes()).hexdigest()
    if sqlite_handoff or pressure_page_width or args.case in ('mixed_s2_connected_retirement', 'mixed_s2_detach',
                                                             'mixed_s2_highlighter', 'mixed_s2_pressure'):
        report['apk_sha256'] = {name: hashlib.sha256((ROOT / 'android-app/build/outputs/apk' / name).read_bytes()).hexdigest()
                                for name in ('debug/android-app-debug.apk', 'androidTest/debug/android-app-debug-androidTest.apk')}
        tests = ROOT / 'android-app/src/androidTest/java/dev/notecore/app'
        app = ROOT / 'android-app/src/main/java/dev/notecore/app'
        canvas = ROOT / 'canvas-core/src/androidMain/kotlin/dev/notecore/canvas/prototype'
        inputs = (Path(__file__).resolve(), tests / 'MixedS2SurfaceChecks.kt', tests / 'ViewportInstrumentation.kt',
                  app / 'NoteStore.kt', app / 'InkSurfaceHost.kt', canvas / 'AndroidInkFrameExperiment.kt')
        if sqlite_handoff:
            inputs += (tests / 'MixedS2SnapshotHandoff.kt', ROOT / 'tools/sqlite_checkpoint_fixture.py',
                       ROOT / 'tools/sqlite_s2_segments.py')
        if pressure_page_width or args.case in ('mixed_s2_highlighter', 'mixed_s2_pressure'):
            common = ROOT / 'canvas-core/src/commonMain/kotlin/dev/notecore/canvas/prototype'
            inputs += (app / 'InkCanvasView.kt', common / 'BrushRenderOwnerPoc.kt', common / 'StagedBrushPagePoc.kt')
        report['source_sha256'] = {path.relative_to(ROOT).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest()
                                   for path in inputs}
        report['raw_sha256'] = {path.name: hashlib.sha256(path.read_bytes()).hexdigest()
                                for path in sorted(args.output.iterdir())}
    (args.output / 'verification.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', type=Path, required=True)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--case', choices=('mixed_s2_surface', 'mixed_s2_store', 'mixed_s2_detach', 'mixed_s2_sqlite_store',
                                           'mixed_s2_connected_retirement', 'mixed_s2_highlighter', 'mixed_s2_pressure',
                                           *PRESSURE_PAGE_CASES),
                        default='mixed_s2_surface')
    parser.add_argument('--port', type=int, default=5584)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='s2-android-surface-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
