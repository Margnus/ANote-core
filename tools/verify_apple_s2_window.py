"""Run the pinned mixed checkpoint through the existing Apple provider in a UIKit window."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
from hashlib import sha256
import json
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile
import time
import uuid

from mobile_sqlite_s2_fixture import pinned_bodies
from sqlite_checkpoint_fixture import commit, open_store
from sqlite_s2_segments import SegmentedCheckpoint
from verify_sqlite_s2_checkpoint import DOC, ROOT, assets

SIMCTL = ('xcrun', 'simctl')
TESTS = {
    'provider': ('testMixedS2ThroughOriginalProviderAndUIKitWindow', 'NOTECORE_APPLE_MIXED_S2'),
    'owner': ('testMixedS2ThroughOriginalPreviewModel', 'NOTECORE_APPLE_MIXED_OWNER'),
    'sqlite-owner': ('testMixedS2SQLiteThroughOriginalPreviewModel', 'NOTECORE_APPLE_MIXED_OWNER'),
    'highlighter': ('testMixedS2HighlighterThroughOriginalPreviewModel', 'NOTECORE_APPLE_MIXED_OWNER'),
    'pressure': ('testMixedS2PressureThroughOriginalPreviewModel', 'NOTECORE_APPLE_MIXED_OWNER'),
    'pressure-page-narrow': ('testMixedS2NarrowPressurePageThroughOriginalPreviewModel', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
    'pressure-page-wide': ('testMixedS2WidePressurePageThroughOriginalPreviewModel', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
    'pressure-page-wide-edit': ('testMixedS2EditsWidePressurePageThroughOriginalPreviewModel', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
    'pressure-page-wide-burst': ('testMixedS2KeepsConsecutivePressureEditsVisible', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
    'pressure-page-wide-zoom': ('testMixedS2ZoomDiscardsPendingPressureFrame', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
    'pressure-page-thin-fallback': ('testMixedS2KeepsThinPressureInReducedSampling', 'NOTECORE_APPLE_S2_PRESSURE_PAGE'),
}
INPUT = ROOT / 'build/s2-checkpoint-input-20261202'
PRESSURE_PAGE_WIDTHS = {'pressure-page-narrow': 4, 'pressure-page-wide': 8, 'pressure-page-wide-edit': 8,
                        'pressure-page-wide-burst': 8, 'pressure-page-wide-zoom': 8,
                        'pressure-page-thin-fallback': 16}


SQLITE_MEMORY_PHASES = ('before-stage', 'staged', 'provider-held', 'provider-released', 'reader-released')


def sqlite_memory_samples(log):
    rows = re.findall(r'^NOTECORE_APPLE_SQLITE_MEMORY phase=([\w-]+) pid=(\d+) uptimeNs=(\d+) '
                      r'footprint=(\d+) resident=(\d+)$', log, re.MULTILINE)
    if tuple(phase for phase, *_ in rows) != SQLITE_MEMORY_PHASES:
        raise ValueError('missing, repeated, or out-of-order SQLite handoff memory samples')
    samples = [dict(phase=phase, pid=int(pid), uptime_ns=int(timestamp), footprint_bytes=int(footprint),
                    resident_bytes=int(resident)) for phase, pid, timestamp, footprint, resident in rows]
    if (len({row['pid'] for row in samples}) != 1
            or any(min(row['pid'], row['uptime_ns'], row['footprint_bytes'], row['resident_bytes']) <= 0 for row in samples)
            or any(left['uptime_ns'] >= right['uptime_ns'] for left, right in zip(samples, samples[1:]))):
        raise ValueError('SQLite handoff memory samples require one process, positive values, and monotonic time')
    return samples


def verify_window_summary(summary, device, runtime):
    destinations = [entry['device'] for entry in summary['devicesAndConfigurations']]
    assert len(destinations) == 1
    actual = destinations[0]
    assert (actual['deviceId'], actual['osVersion'], actual['osBuildNumber']) == (
        device, runtime['version'], runtime['buildversion'])
    assert summary['totalTestCount'] == summary['passedTests'] == 1
    assert summary['failedTests'] == summary['skippedTests'] == 0


def pressure_page(completed, marker, expected, width, dense_edit, burst=False, zoom=False):
    row, = re.findall(rf'^{marker} (.+)$', completed, re.MULTILINE)
    fields = dict(item.split('=', 1) for item in row.split())
    assert fields.pop('sha') == expected['sha256']
    record = {key: int(value) for key, value in fields.items()}
    wide, thin = width == 8, width == 16
    frame_count = 3 if burst else 2 if wide else 1
    additional = 3 if burst else 2 if thin else int(dense_edit or zoom)
    assert record == {'width': width, 'originals': 16, 'strokes': 10000 + additional,
                      'mixed': 100, 'publications': frame_count, 'resized': int(wide and not (dense_edit or burst or zoom)),
                      'thinColumns': 64 if thin else 0, 'affineColumns': 64 if thin else 0, 'charge': 0, 'files': 0}
    stages = re.findall(r'NOTECORE_RENDER staged-frame-result ack=(\w+) slices=(\d+) work=(\d+) reason=(\S+)', completed)
    if zoom:
        assert len(stages) == 3 and stages[1] == ('FAILED', '1', '0', 'cancelled')
        stages = [stages[0], stages[2]]
    expected_stages = [('PUBLISHED', 'none')] * frame_count
    assert [(ack, reason) for ack, _, _, reason in stages] == expected_stages
    assert all(0 < int(work) <= 100_000_000 for _, _, work, _ in stages)
    if not thin: assert int(stages[0][2]) == (97_584_358 if wide else 68_075_559)
    if dense_edit or burst:
        assert all(int(next_stage[2]) > int(stage[2]) for stage, next_stage in zip(stages, stages[1:]))
    elif wide and not zoom:
        assert int(stages[1][2]) < int(stages[0][2])
    reduced_work = [int(work) for work in re.findall(r'staged-reduced-sampling primaryWork=(\d+)', completed)]
    if thin:
        assert len(reduced_work) == 1 and 0 < reduced_work[0] <= 100_000_000
    elif zoom:
        assert len(reduced_work) <= 1 and all(0 < work <= 100_000_000 for work in reduced_work)
    else:
        assert not reduced_work
    presented = re.findall(r'NOTECORE_RENDER frame-presented w=(\d+) h=(\d+) charged=\d+ bitmap=0 source=provider', completed)
    expected_viewports = [('1024', '768')]
    if wide:
        expected_viewports.append(('1024', '768') if dense_edit or burst or zoom else ('960', '720'))
    if burst:
        expected_viewports.append(('1024', '768'))
    assert presented == expected_viewports
    assert len(re.findall(r'NOTECORE_RENDER provider-owner-settled charged=\d+', completed)) == frame_count
    assert len(re.findall(r'NOTECORE_RENDER owner-drained charged=0', completed)) == (2 if zoom else 1)
    evidence = {'stages': [{'ack': ack, 'slices': int(slices), 'work': int(work), 'reason': reason}
                          for ack, slices, work, reason in stages], 'profile': record, 'provider_settlements': frame_count,
                'primary_budget_failure_work': reduced_work}
    if burst:
        observation, = re.findall(r'^NOTECORE_APPLE_DENSE_PRESSURE_BURST (.+)$', completed, re.MULTILINE)
        append_pixels = json.loads(observation)
        expected_pixels = [[255, 34, 0, 255]] * 3
        assert append_pixels == {'revision': 4, 'rows': [354, 408, 455],
                                 'beforePrefix': expected_pixels, 'afterPrefix': expected_pixels,
                                 'afterFinal': expected_pixels}
        assert re.findall(r'append-prefix revision=(\d+) suffix=(\d+)', completed) == [('2', '2')]
        evidence.update(burst=append_pixels, prefix_revision=2, prefix_suffix_strokes=2)
    if dense_edit:
        observation, = re.findall(r'^NOTECORE_APPLE_DENSE_PRESSURE_EDIT (.+)$', completed, re.MULTILINE)
        edit = json.loads(observation)
        assert edit['revision'] == 2 and edit['sampleCount'] == 3 and edit['probe'] == [505, 354]
        colors = {}
        for phase in ('baseline', 'active', 'committed'):
            rgba = edit[phase]
            assert len(rgba) == 4 and all(type(channel) is int and 0 <= channel <= 255 for channel in rgba)
            colors[phase] = rgba[0] >= 224 and rgba[1] < 80 and rgba[2] < 80
        assert colors == {'baseline': False, 'active': True, 'committed': True}
        evidence['dense_edit'] = edit
    if zoom:
        observation, = re.findall(r'^NOTECORE_APPLE_DENSE_PRESSURE_ZOOM (.+)$', completed, re.MULTILINE)
        result = json.loads(observation)
        assert result == {'beforeZoom': [255, 34, 0, 255], 'waiting': [255, 255, 255, 255],
                          'afterZoom': [255, 34, 0, 255], 'revision': 2}
        evidence['zoom_during_append'] = result
        evidence['obsolete_frame_cancelled_before_raster'] = True
    if thin:
        assert re.findall(r'^NOTECORE_APPLE_AFFINE_PROVIDER (.+)$', completed, re.MULTILINE) == ['columns=64 blankAdjacent=128']
        observation, = re.findall(r'^NOTECORE_APPLE_AFFINE_WINDOW (.+)$', completed, re.MULTILINE)
        evidence['affine_window'] = {key: int(value) for key, value in (item.split('=') for item in observation.split())}
        evidence['affine_provider'] = {'covered_columns': 64, 'blank_adjacent_pixels': 128}
        captures = {}
        for row in re.findall(r'^NOTECORE_APPLE_AFFINE_CAPTURE (.+)$', completed, re.MULTILINE):
            fields = dict(item.split('=', 1) for item in row.split())
            kind = fields.pop('kind')
            assert kind not in captures
            captures[kind] = {key: float(value) if key == 'scale' else int(value) for key, value in fields.items()}
        assert set(captures) == {'direct', 'layer', 'system'}
        expected_1x = {'scale': 1.0, 'minGreen': 191, 'maxGreen': 191, 'minNeighbor': 255, 'minContrast': 64}
        assert captures['direct'] == captures['layer'] == expected_1x
        evidence['affine_capture_comparison'] = captures
    return evidence


@contextmanager
def sqlite_seed():
    folder = ROOT / 'build/s2-sqlite-apple-seed'
    folder.mkdir()
    try:
        with open_store(folder, initialize=True, segmented=True) as db:
            checkpoint = SegmentedCheckpoint.from_file(DOC, 1, INPUT / 's2-before.bin')
            receipt = commit(db, 's2-1', None, checkpoint, folder=folder,
                             resources=tuple(payload for payload, _ in assets().values()))
            assert (receipt.status, receipt.revision) == ('COMMITTED', 1)
            assert db.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchone() == (0, 0, 0)
        yield folder / 'checkpoint.sqlite'
    finally:
        shutil.rmtree(folder)


def verify(args, work):
    method, marker = TESTS[args.case]
    pressure_page_width = PRESSURE_PAGE_WIDTHS.get(args.case)
    is_pressure_page = pressure_page_width is not None
    test = 'NoteCorePreviewTests/BrushRenderHostTests/' + method
    expected = pinned_bodies(INPUT)['before']
    framework = ROOT / 'shared-core/build/bin/iosSimulatorArm64/releaseFramework'
    binary = framework / 'NoteCanvasPrototype.framework/NoteCanvasPrototype'
    assert binary.is_file()
    framework_hash = sha256(binary.read_bytes()).hexdigest()
    log = args.output / 'commands.log'

    def run(*command, codes=(0,), timeout=60):
        argv = list(map(str, command))
        try:
            result = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired as error:
            with log.open('a', encoding='utf-8') as stream:
                stream.write(f'timeout after {timeout}s {shlex.join(argv)}\n')
                for output in (error.stdout, error.stderr):
                    if output:
                        stream.write(output.decode(errors='replace'))
            raise
        with log.open('a', encoding='utf-8') as stream:
            stream.write(f'{result.returncode} {shlex.join(argv)}\n{result.stdout}{result.stderr}')
        if result.returncode not in codes:
            raise RuntimeError(f'Unexpected command exit {result.returncode}. See {log}')
        return result.stdout.strip()

    # The first simctl query on a hosted Mac may start CoreSimulatorService.
    runtimes = json.loads(run(*SIMCTL, 'list', 'runtimes', '-j', timeout=180))['runtimes']
    runtime, = [entry for entry in runtimes if entry['identifier'] == args.runtime and entry['isAvailable']]
    command = ('xcodebuild', '-project', ROOT / 'ios-app/NoteCorePreview.xcodeproj', '-scheme', 'NoteCorePreview',
               '-derivedDataPath', work / 'derived', 'CODE_SIGNING_ALLOWED=NO', 'ARCHS=arm64',
               'FRAMEWORK_SEARCH_PATHS=' + str(framework))
    if args.fixture_assets is not None:
        command += ('NOTECORE_M1_S2_ASSETS=' + str(args.fixture_assets.resolve()), 'NOTECORE_M1_S2_EXCLUDED=')
    run(*command, '-destination', 'generic/platform=iOS Simulator', 'build-for-testing', timeout=180)
    device = run(*SIMCTL, 'create', 'NoteCore-MixedS2-' + uuid.uuid4().hex, args.device_type, args.runtime)
    uuid.UUID(device)
    result_bundle = args.output / 'MixedS2.xcresult'
    test_command = (*command, '-destination', 'id=' + device, '-parallel-testing-enabled', 'NO',
                    '-only-testing:' + test, '-resultBundlePath', result_bundle,
                    'test-without-building')
    try:
        run(*SIMCTL, 'bootstatus', device, '-b', timeout=180)
        with (sqlite_seed() if args.case == 'sqlite-owner' else nullcontext()) as seed:
            if pressure_page_width == 16:
                capture_dir = ROOT / 'build/c1-affine-screen-sampling'
                capture_dir.mkdir()
                try:
                    with ThreadPoolExecutor(max_workers=1) as executor:
                        test_result = executor.submit(run, *test_command, timeout=args.xctest_timeout)
                        while not test_result.done() and not (capture_dir / 'ready').is_file():
                            time.sleep(0.1)
                        if (capture_dir / 'ready').is_file():
                            pending = capture_dir / 'pending.png'
                            run(*SIMCTL, 'io', device, 'screenshot', '--type=png', pending, timeout=15)
                            screen_sha = sha256(pending.read_bytes()).hexdigest()
                            pending.rename(capture_dir / 'screen.png')
                        completed = test_result.result()
                finally:
                    shutil.rmtree(capture_dir)
            else:
                completed = run(*test_command, timeout=args.xctest_timeout)
            if seed:
                sqlite_record, = re.findall(r'^NOTECORE_APPLE_SQLITE_OWNER (.+)$', completed, re.MULTILINE)
                sqlite_fields = {name: int(value) for name, value in
                                 (item.split('=', 1) for item in sqlite_record.split())}
                assert sqlite_fields == {'bytes': expected['bytes'], 'segments': expected['segments'],
                                         'walBeforeOpen': 0, 'pinnedWhileProviderHeld': 16,
                                         'eligibleAfterRelease': 16, 'substitutedResourceRefused': 1,
                                         'damagedOriginalRefused': 1, 'damagedStageRefused': 1}
                assert ' skipped' not in re.search(r'Executed 1 test.*', completed)[0]
                seed_sha = sha256(seed.read_bytes()).hexdigest()
        assert 'Executed 1 test, with 0 failures' in completed
        if args.fixture_assets is not None:
            assert 'NOTECORE_APPLE_S2_FIXTURE source=bundle' in completed

        if is_pressure_page or args.case == 'sqlite-owner':
            summary_text = run('xcrun', 'xcresulttool', 'get', 'test-results', 'summary', '--path', result_bundle)
            summary = json.loads(summary_text)
            (args.output / 'xctest-summary.json').write_text(summary_text + '\n', encoding='utf-8')
            verify_window_summary(summary, device, runtime)
            summary_sha = sha256((args.output / 'xctest-summary.json').read_bytes()).hexdigest()
        if is_pressure_page:
            fields = {'sha': expected['sha256']}
            extra_evidence = pressure_page(completed, marker, expected, pressure_page_width,
                                           args.case == 'pressure-page-wide-edit',
                                           burst=args.case == 'pressure-page-wide-burst',
                                           zoom=args.case == 'pressure-page-wide-zoom')
            common = ROOT / 'canvas-core/src/commonMain/appIntegration/kotlin/dev/notecore/canvas/prototype'
            inputs = (Path(__file__).resolve(), ROOT / 'ios-app/NoteCorePreviewTests/BrushRenderHostTests.swift',
                      ROOT / 'ios-app/NoteCorePreview/NoteCorePreviewApp.swift',
                      ROOT / 'ios-app/NoteCorePreview/NativeInkCanvas.swift',
                      ROOT / 'ios-app/NoteCorePreview/AppleBrushRenderExperiment.swift',
                      ROOT / 'ios-app/NoteCorePreview.xcodeproj/project.pbxproj',
                      common / 'BrushRenderOwnerPoc.kt', common / 'BrushTilePixelsPoc.kt',
                      common / 'StagedBrushPagePoc.kt')
            extra_evidence['source_sha256'] = {path.relative_to(ROOT).as_posix(): sha256(path.read_bytes()).hexdigest()
                                               for path in inputs}
            extra_evidence['xctest_summary_sha256'] = summary_sha
            if pressure_page_width == 16:
                extra_evidence['simulator_screenshot_sha256'] = screen_sha
        else:
            record, = re.findall(rf'^{marker} (.+)$', completed, re.MULTILINE)
            fields = dict(item.split('=', 1) for item in record.split())
            extra_evidence = {}
        assert fields['sha'] == expected['sha256']
        expected_fields = {} if is_pressure_page else {'mixed': 100, 'originals': 16, 'charge': 0}
        if args.case != 'provider' and not is_pressure_page:
            expected_fields.update(strokes=10001, revision=2, publications=3, initialWork=97152944, files=0)
            assert 0 < int(fields['resizedWork']) < int(fields['updatedWork']) <= 100_000_000
            assert int(fields['windowDraws']) >= 3
            presented = re.findall(r'NOTECORE_RENDER frame-presented w=(\d+) h=(\d+) charged=\d+ bitmap=0 source=provider', completed)
            assert presented == [('1024', '768'), ('1024', '768'), ('960', '720')]
            settled = re.findall(r'NOTECORE_RENDER provider-owner-settled charged=(\d+)', completed)
            assert len(settled) == 3 and settled[-1] == '0'
            extra_evidence = {'provider_settlements': len(settled), 'active_overlay_pixel': True,
                              'resized_committed_pixel': True, 'legacy_export_unavailable': True}
        elif args.case == 'provider':
            expected_fields.update(work=97152944, slices=12116, releases=1)
            assert int(fields['colors']) > 12 and int(fields['windowDraws']) > 0
        for key, value in expected_fields.items():
            assert int(fields[key]) == value
    finally:
        try:
            run(*SIMCTL, 'shutdown', device, codes=(0, 1, 149))
        finally:
            run(*SIMCTL, 'delete', device)

    if is_pressure_page:
        viewports = [[1024, 768]]
        if args.case == 'pressure-page-wide': viewports.append([960, 720])
        scope = 'Original PreviewModel dense pressure page in the controlled in-memory host.'
        if args.case == 'pressure-page-wide-edit':
            viewports.append([1024, 768])
            scope = 'Original PreviewModel and UIKit window, synthetic pressure edit and both provider settlements.'
        if args.case == 'pressure-page-wide-burst':
            viewports.extend([[1024, 768], [1024, 768]])
            scope = 'Original PreviewModel and UIKit window, three edits spanning two paused replacement jobs.'
        if args.case == 'pressure-page-wide-zoom':
            viewports.append([1024, 768])
            scope = 'Original PreviewModel and UIKit window, viewport zoom during a paused pressure edit replacement.'
        extra_evidence['commands_sha256'] = sha256(log.read_bytes()).hexdigest()
    elif args.case != 'provider':
        viewports = [[1024, 768], [1024, 768], [960, 720]]
        scope = ('Controlled memory notebook through the original PreviewModel, UIKit canvas and tracked provider. '
                 'Synthetic canvas pen samples, no file writes. Physical-device metrics and minimum iOS are pending.')
    else:
        viewports = [[1024, 768]]
        scope = ('Mixed S2 through a test UIKit window using the original Swift executor, Kotlin/Native owner '
                 'and tracked Core Graphics provider. Ordinary PreviewModel, physical-device metrics, '
                 'and minimum iOS execution are not covered.')
    assert sha256(binary.read_bytes()).hexdigest() == framework_hash, 'Framework changed during the test'
    evidence = {'status': 'passed', 'runtime': runtime['version'], 'runtime_build': runtime['buildversion'],
                'viewports': viewports, 'scope': scope, 'framework_sha256': framework_hash,
                'test': test, 'checkpoint_sha256': fields.pop('sha'),
                **{key: int(value) for key, value in fields.items()}, **extra_evidence}
    if args.case == 'sqlite-owner':
        tests = ROOT / 'ios-app/NoteCorePreviewTests'
        evidence.update(scope='SQLite snapshot staged inside XCTest sandbox and consumed by the original PreviewModel. '
                              'Resource eligibility verified while the last Core Graphics provider was held and after release.',
                        sqlite_handoff=sqlite_fields, memory_phase_samples=sqlite_memory_samples(completed),
                        continuous_memory_peak_verified=False,
                        seed_db_sha256=seed_sha, xctest_summary_sha256=summary_sha,
                        commands_sha256=sha256(log.read_bytes()).hexdigest(),
                        source_sha256={path.relative_to(ROOT).as_posix(): sha256(path.read_bytes()).hexdigest()
                                       for path in (Path(__file__).resolve(), tests / 'MixedS2SnapshotHandoff.swift',
                                                    tests / 'BrushRenderHostTests.swift',
                                                    ROOT / 'tools/probes/SqliteProbeSupport.swift',
                                                    ROOT / 'ios-app/NoteCorePreview.xcodeproj/project.pbxproj',
                                                    ROOT / 'tools/sqlite_checkpoint_fixture.py',
                                                    ROOT / 'tools/sqlite_s2_segments.py')})
    if args.case == 'highlighter':
        pixels, = re.findall(r'^NOTECORE_APPLE_HIGHLIGHTER (.+)$', completed, re.MULTILINE)
        observation = json.loads(pixels)
        assert observation['alpha'] == 127 and observation['retrace'] and observation['sampleXs'] == [510, 514]
        common = ROOT / 'canvas-core/src/commonMain/appIntegration/kotlin/dev/notecore/canvas/prototype'
        inputs = (Path(__file__).resolve(), ROOT / 'ios-app/NoteCorePreviewTests/BrushRenderHostTests.swift',
                  common / 'BrushRenderOwnerPoc.kt', common / 'StagedBrushPagePoc.kt')
        evidence.update(highlighter=observation, commands_sha256=sha256(log.read_bytes()).hexdigest(),
                        source_sha256={path.relative_to(ROOT).as_posix(): sha256(path.read_bytes()).hexdigest()
                                       for path in inputs})
    if args.case == 'pressure':
        pixels, = re.findall(r'^NOTECORE_APPLE_S2_PRESSURE (.+)$', completed, re.MULTILINE)
        observation = json.loads(pixels)
        assert observation['sampleCount'] == 132
        assert observation['probes'] == [[490, 354], [490, 356], [535, 356], [535, 354]]
        assert 0 <= observation['maxEdgeChannelDelta'] <= 16
        evidence.update(pressure=observation, commands_sha256=sha256(log.read_bytes()).hexdigest())
    (args.output / 'verification.json').write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--case', choices=TESTS, default='provider')
    parser.add_argument('--runtime', default='com.apple.CoreSimulator.SimRuntime.iOS-27-0')
    parser.add_argument('--device-type', default='com.apple.CoreSimulator.SimDeviceType.iPad-Pro-11-inch-M4-8GB')
    parser.add_argument('--fixture-assets', type=Path, help='Package the m1-s2 directory in XCTest')
    parser.add_argument('--xctest-timeout', type=int, default=240,
                        help='Wall-clock seconds for XCTest launch, execution and result collection')
    args = parser.parse_args()
    if args.fixture_assets is not None and args.case == 'sqlite-owner':
        parser.error('--fixture-assets is for the canonical S2 body, not the SQLite seed')
    if args.xctest_timeout <= 0:
        parser.error('--xctest-timeout must be positive')
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='mixed-s2-apple-', dir=ROOT / 'build') as folder:
        verify(args, Path(folder))
