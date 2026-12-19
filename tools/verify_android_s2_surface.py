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
import zipfile

from mobile_sqlite_s2_fixture import pinned_bodies
from sqlite_checkpoint_fixture import commit, open_store
from sqlite_s2_segments import SegmentedCheckpoint
from verify_android_sdk_candidate import sdk_executable
from verify_sqlite_s2_checkpoint import DOC, ROOT, assets

PRESSURE_PAGE_CASES = {'mixed_s2_pressure_page_narrow': 4, 'mixed_s2_pressure_page_wide': 8,
                       'mixed_s2_pressure_page_wide_edit': 8,
                       'mixed_s2_pressure_page_wide_burst': 8,
                       'mixed_s2_pressure_page_wide_undo': 8,
                       'mixed_s2_pressure_page_thin_fallback': 16}


def image_properties(image):
    properties = dict(line.split('=', 1) for line in (image / 'source.properties').read_text(encoding='utf-8').splitlines()
                      if '=' in line and not line.startswith('#'))
    api = int(properties['AndroidVersion.ApiLevel'])
    abi = properties['SystemImage.Abi']
    if api < 33 or abi not in ('arm64-v8a', 'x86_64') or not (image / 'system.img').is_file():
        raise ValueError('Expected an API 33+ arm64-v8a or x86_64 Android system image')
    return api, abi, properties['SystemImage.TagId']


def verify(args, work):
    sdk = Path(os.environ['ANDROID_HOME'])
    adb = sdk_executable(sdk, 'platform-tools/adb')
    emulator_executable = sdk_executable(sdk, 'emulator/emulator')
    image = args.image.resolve()
    api, abi, tag = image_properties(image)
    default_apk_directory = ROOT / 'android-app/build/outputs/apk'
    apk_directory = args.apk_dir.resolve() if args.apk_dir else default_apk_directory
    profile = args.case == 'mixed_s2_profile_store'
    variant = 'profile' if profile else 'debug'
    apk_outputs = (f'{variant}/android-app-{variant}.apk',
                   f'androidTest/{variant}/android-app-{variant}-androidTest.apk')
    apk_hashes = {name: hashlib.sha256((apk_directory / name).read_bytes()).hexdigest() for name in apk_outputs}
    serial = f'emulator-{args.port}'
    name = 'NoteCoreS2Surface-' + uuid.uuid4().hex
    package = 'dev.notecore.preview.profile' if profile else 'dev.notecore.preview'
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

    def run(*command, codes=(0,), timeout=60):
        argv = list(map(str, command))
        result = subprocess.run(argv, capture_output=True, timeout=timeout)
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
    (avds / (name + '.ini')).write_text(f'avd.ini.encoding=UTF-8\npath={avd.as_posix()}\ntarget=android-{api}\n',
                                      encoding='utf-8')
    config = {'AvdId': name, 'abi.type': abi, 'hw.cpu.arch': 'arm64' if abi == 'arm64-v8a' else abi,
              'hw.cpu.ncore': '4', 'hw.ramSize': '4096', 'image.sysdir.1': image.as_posix() + '/',
              'tag.id': tag, 'disk.dataPartition.size': '2147483648',
              'hw.lcd.width': '1080', 'hw.lcd.height': '1040', 'hw.lcd.density': '160'}
    (avd / 'config.ini').write_text(''.join(f'{key}={value}\n' for key, value in config.items()), encoding='utf-8')
    environment = {**os.environ, 'ANDROID_AVD_HOME': str(avds), 'ANDROID_EMULATOR_HOME': str(work),
                   'ANDROID_USER_HOME': str(work)}
    with (args.output / 'emulator.log').open('wb') as stream:
        emulator = subprocess.Popen([emulator_executable, '-avd', name, '-port', str(args.port),
                                     '-no-window', '-no-audio', '-no-snapshot', '-gpu', 'swiftshader_indirect'],
                                    env=environment, stdout=stream, stderr=subprocess.STDOUT,
                                    creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        owns_endpoint = False
        try:
            for _ in range(100):
                assert emulator.poll() is None
                if device('shell', 'getprop', 'sys.boot_completed', codes=(0, 1, 255), timeout=10) == '1':
                    break
                time.sleep(2)
            else:
                raise RuntimeError('Emulator did not boot')
            # ADB on Windows may insert blank lines in emulator console replies.
            owns_endpoint = device('emu', 'avd', 'name').split() == [name, 'OK']
            assert owns_endpoint
            assert device('shell', 'getprop', 'ro.build.version.sdk') == str(api)
            assert device('shell', 'getprop', 'ro.product.cpu.abi') == abi
            build = device('shell', 'getprop', 'ro.build.fingerprint')
            device('shell', 'wm', 'dismiss-keyguard')
            device('shell', 'wm', 'size', '1080x1040')
            device('shell', 'wm', 'density', '160')
            for apk, installed_package in zip(apk_outputs, (package, package + '.test')):
                assert device('install', apk_directory / apk).endswith('Success')
                installed_path = device('shell', 'pm', 'path', installed_package)
                assert installed_path.startswith('package:') and '\n' not in installed_path
                installed_bytes = subprocess.run(
                    [adb, '-s', serial, 'exec-out', 'cat', installed_path.removeprefix('package:')],
                    capture_output=True, check=True, timeout=120,
                ).stdout
                assert hashlib.sha256(installed_bytes).hexdigest() == apk_hashes[apk]
            staged_hashes = {}
            if profile:
                with zipfile.ZipFile(apk_directory / apk_outputs[1]) as archive:
                    fixture = {name.removeprefix('assets/m1-s2/'): hashlib.sha256(archive.read(name)).hexdigest()
                               for name in archive.namelist() if name.startswith('assets/m1-s2/') and not name.endswith('/')}
                assert fixture == {'body': bodies['before']['sha256'], **{key: key for key in originals}}
                with zipfile.ZipFile(apk_directory / apk_outputs[0]) as archive:
                    assert not any(name.startswith('assets/m1-s2/') for name in archive.namelist())
                staged_hashes = fixture
            else:
                device('shell', 'run-as', package, 'mkdir', '-p', 'cache/mixed-s2')
                transfer_dir = '/data/local/tmp/' + name
                device('shell', 'mkdir', transfer_dir)

                def stage(filename, source):
                    remote = transfer_dir + '/' + filename
                    target = 'cache/mixed-s2/' + filename
                    device('push', source, remote)
                    device('shell', 'run-as', package, 'cp', remote, target)
                    expected = hashlib.sha256(source.read_bytes()).hexdigest()
                    actual = device('shell', 'run-as', package, 'sha256sum', target).split()
                    assert actual == [expected, target], (filename, actual)
                    staged_hashes[filename] = expected

                stage('checkpoint.sqlite' if sqlite_handoff else 'body', body)
                for digest, (_, entry) in originals.items():
                    # The asset bytes were verified by assets() before the emulator started.
                    source = ROOT / 'fixtures/image-orientation' / entry['file']
                    stage(digest, source)
            try:
                if pressure_page_width is not None:
                    observation_timeout = {4: 300, 8: 420, 16: 420}[pressure_page_width]
                else:
                    # Original NoteStore cases may observe three complete frames serially.
                    observation_timeout = 160 if args.case == 'mixed_s2_surface' else 840
                result = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'notecore_case', args.case, runner,
                                timeout=observation_timeout)
            finally:
                render_log = device('logcat', '-d', '-v', 'threadtime', '-v', 'monotonic',
                                    '-s', 'NoteCoreRender', 'AndroidRuntime', timeout=20)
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
                try:
                    if owns_endpoint:
                        device('emu', 'kill', codes=(0, 1, 255), timeout=10)
                    else:
                        emulator.terminate()
                    emulator.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    emulator.kill()
                    emulator.wait()

    assert apk_hashes == {name: hashlib.sha256((apk_directory / name).read_bytes()).hexdigest() for name in apk_outputs}
    report = {'status': 'passed', 'api': api, 'abi': abi, 'build': build, 'viewport': [1024, 768],
              'installed_apks_verified': True, 'staged_input_sha256': staged_hashes, **receipt,
              'scope': 'Full canonical S2 checkpoint in an instrumentation Activity using Android Canvas and the '
                       'existing AndroidInkFrameExperiment and SurfaceControl. No normal NoteStore adoption, '
                       'Apple host execution, device heap, or production storage evidence.'}
    if profile:
        assert receipt['profilePackage'] == package and receipt['profileProcessPid'] > 0 and receipt['packagedFixture']
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3 and receipt['resizedCommittedPixel']
        assert receipt['afterStrokes'] == 10001 and receipt['mixedObjects'] == 100 and receipt['filesWritten'] == 0
        report['scope'] = 'Non-debuggable Android Profile app with packaged test fixture and original NoteStore/SurfaceControl; emulator control.'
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
        undo_during_edit = args.case == 'mixed_s2_pressure_page_wide_undo'
        burst = args.case == 'mixed_s2_pressure_page_wide_burst'
        dense_edit = burst or undo_during_edit or args.case == 'mixed_s2_pressure_page_wide_edit'
        thin = pressure_page_width == 16
        frame_count = 3 if burst else 2 if wide else 1
        expected_receipt = {'checkpointSha256': bodies['before']['sha256'], 'width': pressure_page_width,
                            'publications': frame_count, 'releases': frame_count,
                            'resizedCommittedPixel': wide and not dense_edit,
                            'thinColumns': 64 if thin else 0, 'affineColumns': 64 if thin else 0,
                            'rootPreserved': True, 'filesWritten': 0}
        if dense_edit:
            baseline = receipt['originalArgbBeforeEdit']
            transition = receipt['heldTransition']
            expected_receipt.update(editedRevision=4 if burst else 3 if undo_during_edit else 2,
                                    strokeCount=10003 if burst else 10000 if undo_during_edit else 10001,
                                    originalArgbBeforeEdit=baseline, heldTransition=transition)
            if undo_during_edit:
                expected_receipt['staleAppendClearedBeforeRelease'] = True
            if burst:
                burst_probes = dict.fromkeys(('beforePrefix', 'afterPrefix', 'afterFinal'), [0xffff2200] * 3)
                expected_receipt.update(burstProbeRows=[354, 408, 455], burstProbes=burst_probes)
            assert isinstance(transition, list) and len(transition) == 3
            timestamps = []
            for sample in transition:
                assert set(sample) == {'afterCommitMs', 'originalArgb', 'editArgb'}
                timestamps.append(sample['afterCommitMs'])
                for key in ('originalArgb', 'editArgb'):
                    assert type(sample[key]) is int and 0 <= sample[key] <= 0xFFFFFFFF
            assert all(type(ms) is int and ms >= 100 for ms in timestamps)
            assert all(end - begin >= 100 for begin, end in zip(timestamps, timestamps[1:]))
            assert type(baseline) is int and 0 <= baseline <= 0xFFFFFFFF
            assert (baseline & 255) - (baseline >> 16 & 255) >= 40
            assert all(sample['originalArgb'] == baseline for sample in transition), transition
            for sample in transition:
                color = sample['editArgb']
                assert color >> 16 & 255 >= 224 and color >> 8 & 255 < 80 and color & 255 < 80, transition
            report['controlled_worker_pause'] = True
            report['transition_continuity_at_probes'] = True
        assert receipt == expected_receipt
        stages = re.findall(r'staged-frame-result ack=(\w+) slices=(\d+) work=(\d+) reason=(\S+)', render_log)
        if undo_during_edit:
            assert [(ack, reason) for ack, _, _, reason in stages] == [
                ('PUBLISHED', 'null'), ('FAILED', 'cancelled'), ('PUBLISHED', 'null')]
            report['cancelled_work'] = int(stages[1][2])
            stages = [stage for stage in stages if stage[0] == 'PUBLISHED']
        expected_stages = [('PUBLISHED', 'null')] * frame_count
        assert [(ack, reason) for ack, _, _, reason in stages] == expected_stages
        assert all(0 < int(work) <= 100_000_000 for _, _, work, _ in stages)
        if not thin: assert int(stages[0][2]) == (97_584_358 if wide else 68_075_559)
        if undo_during_edit:
            assert stages[1][2] == stages[0][2]
        elif dense_edit:
            assert all(int(next_stage[2]) > int(stage[2]) for stage, next_stage in zip(stages, stages[1:]))
        elif wide:
            assert int(stages[1][2]) < int(stages[0][2])
        reduced_work = [int(work) for work in re.findall(r'staged-reduced-sampling primaryWork=(\d+)', render_log)]
        if thin: assert len(reduced_work) == 1 and 0 < reduced_work[0] <= 100_000_000
        else: assert not reduced_work
        report['primary_budget_failure_work'] = reduced_work
        expected_dimensions = [('1024', '768')]
        if wide:
            expected_dimensions.append(('1024', '768') if dense_edit else ('960', '720'))
        if burst:
            expected_dimensions.append(('1024', '768'))
            assert re.findall(r'append-prefix revision=(\d+) suffix=(\d+)', render_log) == [('2', '2')]
            report['prefix_revision'] = 2
            report['prefix_suffix_strokes'] = 2
        assert re.findall(r'frame-scheduled w=(\d+) h=(\d+)', render_log) == expected_dimensions
        report['stages'] = [{'ack': ack, 'slices': int(slices), 'work': int(work), 'reason': reason}
                            for ack, slices, work, reason in stages]
        report['scope'] = ('Original Android host: complete wide pressure page with a thin 2x2 strip amid reduced sampling.'
                           if thin else 'Original Android host: complete pressure pages published at 2x2 sampling.')
        if dense_edit:
            report['scope'] = ('Original Android host: active and committed stylus input on the complete width-8 '
                               'pressure page, original scene objects retained and both native buffers released.')
        if undo_during_edit:
            report['scope'] = ('Original Android host: undo invalidates the visible append while its replacement '
                               'frame is paused, then publishes the original page content at the new revision.')
        if burst:
            report['scope'] = ('Original Android host: three commits spanning a paused complete prefix and a paused '
                               'final revision, native probes and all buffer releases verified.')
    if sqlite_handoff:
        assert receipt['substitutedResourceRefused'] is True and receipt['damagedOriginalRefused'] is True
        assert receipt['damagedStageRefused'] is True
        assert receipt['sqliteStagedBytes'] == bodies['before']['bytes'] and receipt['sqliteSegments'] == 111
        assert receipt['resourcesPinnedAfterCatalogRemoval'] == receipt['resourcesEligibleAfterHostRelease'] == 16
        assert receipt['resourcesPinnedWhileBufferHeld'] == 16
        samples = receipt['memoryPhaseSamples']
        assert [row['phase'] for row in samples] == [
            'before-stage', 'staged', 'buffer-held', 'buffer-released', 'reader-released']
        assert len({row['pid'] for row in samples}) == 1
        assert all(row['totalPssKiB'] > 0 and row['javaUsedBytes'] > 0 and row['nativeAllocatedBytes'] > 0 for row in samples)
        assert all(first['uptimeNs'] < second['uptimeNs'] for first, second in zip(samples, samples[1:]))
        report['continuous_memory_peak_verified'] = False
        assert receipt['walBytesBeforeHostOpen'] == 0
        assert receipt['releaseCallbacks'] == receipt['windowPublications'] == 3 and receipt['resizedCommittedPixel']
        report['scope'] = ('SQLite snapshot staged inside the instrumentation sandbox and consumed by the '
                           'original NoteStore and InkSurfaceHost through controlled mixed-memory admission. '
                           'Resource collector eligibility verified before and after lease release.')
        report['seed_db_sha256'] = hashlib.sha256(body.read_bytes()).hexdigest()
    if profile or sqlite_handoff or pressure_page_width or args.case in ('mixed_s2_connected_retirement', 'mixed_s2_detach',
                                                             'mixed_s2_highlighter', 'mixed_s2_pressure'):
        report['apk_sha256'] = apk_hashes
        tests = ROOT / 'android-app/src/androidTest/java/dev/notecore/app'
        app = ROOT / 'android-app/src/main/java/dev/notecore/app'
        canvas = ROOT / 'canvas-core/src/androidMain/appIntegration/kotlin/dev/notecore/canvas/prototype'
        inputs = (Path(__file__).resolve(), tests / 'MixedS2SurfaceChecks.kt', tests / 'ViewportInstrumentation.kt',
                  app / 'NoteStore.kt', app / 'InkSurfaceHost.kt', canvas / 'AndroidInkFrameExperiment.kt')
        if profile:
            inputs += (ROOT / 'tools/prepare_android_m1_s2_assets.py', ROOT / 'android-app/build.gradle.kts')
        if sqlite_handoff:
            inputs += (tests / 'MixedS2SnapshotHandoff.kt', ROOT / 'tools/sqlite_checkpoint_fixture.py',
                       ROOT / 'tools/sqlite_s2_segments.py')
        if pressure_page_width or args.case in ('mixed_s2_highlighter', 'mixed_s2_pressure'):
            common = ROOT / 'canvas-core/src/commonMain/appIntegration/kotlin/dev/notecore/canvas/prototype'
            inputs += (app / 'InkCanvasView.kt', common / 'BrushRenderOwnerPoc.kt', common / 'StagedBrushPagePoc.kt',
                       common / 'BrushTilePixelsPoc.kt')
        if apk_directory != default_apk_directory:
            # The builder of a supplied pair must establish its own App source binding.
            inputs = (Path(__file__).resolve(),)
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
    parser.add_argument('--apk-dir', type=Path, help='Directory containing the App and instrumentation APK layout')
    parser.add_argument('--case', choices=('mixed_s2_surface', 'mixed_s2_store', 'mixed_s2_profile_store', 'mixed_s2_detach', 'mixed_s2_sqlite_store',
                                           'mixed_s2_connected_retirement', 'mixed_s2_highlighter', 'mixed_s2_pressure',
                                           *PRESSURE_PAGE_CASES),
                        default='mixed_s2_surface')
    parser.add_argument('--port', type=int, default=5584)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='s2-android-surface-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
