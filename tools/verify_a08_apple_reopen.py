#!/usr/bin/env python3
"""Verify retained A08 Apple ordinary-app reopen evidence without Apple hardware."""
import argparse
import hashlib
import json
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JOURNEY_PATH = 'ios-app/NoteCorePreviewUITests/PreviewJourneyUITests.swift'
JOURNEY_TEST = 'testTwoPageInkHistoryBackgroundSaveAndProcessReopen()'
NOTE_EVIDENCE = 'build/apple-candidate/ordinary-ui-note.ncp'
SUMMARY_EVIDENCE = 'build/apple-candidate/ui-summary.json'
TESTS_EVIDENCE = 'build/apple-candidate/ui-tests.json'
EXPECTED_COMMIT = 'c1f77d705f099ae1e135e97592ab81d691e8030b'
EXPECTED = {
    'ios17': {
        'run_id': 51044888131,
        'run_attempt': 2,
        'job_id': 157616737829,
        'artifact_id': 17542042970,
        'artifact_name': 'ios17-verification-c1f77d705f099ae1e135e97592ab81d691e8030b-17.0-ordinary-app',
        'artifact_sha256': 'f26f2a595fa8b86bfefa93d8c89c8f0025fa37cded23556652aecaeaaa9d3696',
        'runtime_version': '17.0',
        'device_type_contains': 'iPhone',
    },
    'ipad185': {
        'run_id': 51044893955,
        'run_attempt': 1,
        'job_id': 157602067739,
        'artifact_id': 17541852446,
        'artifact_name': 'apple-candidate-c1f77d705f099ae1e135e97592ab81d691e8030b',
        'artifact_sha256': '7218dc386275c70b5ac013ff0e5b0496088dfe45863a0bbf77fa94a9ec9fd096',
        'runtime_version': '18.5',
        'device_type_contains': 'iPad',
    },
}


class EvidenceError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise EvidenceError(message)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    return sha256_bytes(Path(path).read_bytes())


def int_field(row, index, label):
    try:
        return int(row[index])
    except (IndexError, ValueError) as error:
        raise EvidenceError(f'invalid {label}') from error


def finite_field(row, index, label):
    try:
        value = float(row[index])
    except (IndexError, ValueError) as error:
        raise EvidenceError(f'invalid {label}') from error
    require(math.isfinite(value), f'non-finite {label}')
    return value


def hash_identity(value):
    return sha256_bytes(value.encode('utf-8'))


def parse_preview_ncp(data):
    """Parse the bounded NCP REVIEW v2 rows used by the ordinary UI fixture."""
    text = data.decode('utf-8')
    rows = [line.split('\t') for line in text.splitlines()]
    require(len(rows) >= 5 and rows[0] == ['NCPREVIEW', '2'], 'unsupported or missing NCPREVIEW v2 header')
    document = rows[1]
    require(len(document) == 6 and document[0] == 'D', 'invalid document row')
    require(bool(document[1]) and document[2].startswith('AppleUI-'), 'unexpected document identity or title')
    page_count = int_field(document, 3, 'page count')
    object_count = int_field(document, 4, 'object count')
    revision = int_field(document, 5, 'document revision')
    require(1 <= page_count <= 128 and 0 <= object_count <= 5000 and revision >= 0,
            'document counts or revision outside the preview contract')

    cursor = 2
    pages = []
    page_ids = set()
    layer_ids = set()
    for index in range(page_count):
        require(cursor < len(rows), f'missing page row {index}')
        row = rows[cursor]
        cursor += 1
        require(len(row) == 7 and row[0] == 'G', f'invalid page row {index}')
        page_id, layer_id = row[1], row[2]
        require(page_id not in page_ids and layer_id not in layer_ids, 'duplicate page or layer identity')
        page_ids.add(page_id)
        layer_ids.add(layer_id)
        width = finite_field(row, 3, 'page width')
        height = finite_field(row, 4, 'page height')
        require(width > 0 and height > 0, 'page dimensions must be positive')
        content_revision = int_field(row, 6, 'page content revision')
        require(0 <= content_revision <= revision, 'page content revision exceeds document revision')
        pages.append({
            'page_id_sha256': hash_identity(page_id),
            'layer_id': layer_id,
            'width': width,
            'height': height,
            'paper': row[5],
            'content_revision': content_revision,
            'object_revisions': [],
            'sample_count': 0,
        })

    page_by_layer = {page['layer_id']: page for page in pages}
    object_ids = set()
    total_samples = 0
    for index in range(object_count):
        require(cursor < len(rows), f'missing stroke row {index}')
        row = rows[cursor]
        cursor += 1
        require(len(row) == 15 and row[0] == 'S', f'invalid stroke row {index}')
        object_id, layer_id = row[1], row[2]
        require(object_id not in object_ids, f'duplicate stroke identity {index}')
        object_ids.add(object_id)
        require(layer_id in page_by_layer, f'stroke {index} references an unknown layer')
        object_revision = int_field(row, 3, 'stroke revision')
        require(0 < object_revision <= revision, 'stroke revision outside document revision')
        require(row[5] == '1', 'unexpected brush algorithm version')
        sample_count = int_field(row, 8, 'sample count')
        require(1 <= sample_count <= 20000, 'invalid stroke sample count')
        for field in range(9, 15):
            finite_field(row, field, 'stroke transform')
        actual_samples = 0
        for sample_index in range(sample_count):
            require(cursor < len(rows), f'missing sample {sample_index} for stroke {index}')
            sample = rows[cursor]
            cursor += 1
            require(len(sample) == 5 and sample[0] == 'P', f'invalid sample row {sample_index} for stroke {index}')
            for field in range(1, 5):
                finite_field(sample, field, 'sample value')
            actual_samples += 1
        require(actual_samples == sample_count, 'sample row count mismatch')
        page = page_by_layer[layer_id]
        page['object_revisions'].append(object_revision)
        page['sample_count'] += sample_count
        total_samples += sample_count

    require(cursor == len(rows) - 1 and rows[cursor] == ['END'], 'unexpected rows or missing END')
    for page in pages:
        page['stroke_count'] = len(page.pop('object_revisions'))
        del page['layer_id']
    return {
        'format_version': 2,
        'document_id_sha256': hash_identity(document[1]),
        'title_sha256': hash_identity(document[2]),
        'title_prefix': document[2].split('-', 1)[0],
        'revision': revision,
        'page_count': page_count,
        'object_count': object_count,
        'sample_count': total_samples,
        'pages': pages,
        'raw_sha256': sha256_bytes(data),
    }


def verify_journey_source(text):
    start = text.find(f'    func {JOURNEY_TEST[:-2]}')
    require(start >= 0, 'A08 journey method is missing from pinned UI test source')
    next_test = text.find('\n    func test', start + 1)
    method = text[start:next_test if next_test >= 0 else len(text)]
    anchors = [
        'app.buttons["加页"].tap()',
        'XCUIDevice.shared.press(.home)',
        'app.activate()',
        'app.buttons["保存"].tap()',
        '已保存到本机 · 3 笔',
        'app.terminate()',
        'app.launch()',
        'screenshot("process-reopened-page-two")',
    ]
    positions = []
    for anchor in anchors:
        # The journey also launches at startup; the restart anchor is the last launch.
        position = method.rfind(anchor) if anchor == 'app.launch()' else method.find(anchor)
        require(position >= 0, f'missing journey anchor: {anchor}')
        positions.append(position)
    require(positions == sorted(positions) and len(set(positions)) == len(positions),
            'journey anchors are out of order')
    require('XCTAssertTrue(app.wait(for: .notRunning, timeout: 10))' in method,
            'journey does not wait for process termination')

    def assert_two_pages_and_counts(segment, label):
        require('value(app.staticTexts["当前页码"], "1/2")' in segment, f'{label}: page 1/2 assertion missing')
        require('value(canvas, "2笔")' in segment, f'{label}: page-one two-stroke assertion missing')
        require('app.buttons["下一页"].tap()' in segment, f'{label}: next-page action missing')
        require('value(canvas, "1笔")' in segment, f'{label}: page-two one-stroke assertion missing')

    after_saved = method[positions[4]:positions[5]]
    assert_two_pages_and_counts(after_saved, 'first reopen')
    after_launch = method[method.rfind('app.launch()'):]
    assert_two_pages_and_counts(after_launch, 'process reopen')
    return {
        'source_path': JOURNEY_PATH,
        'source_sha256': sha256_bytes(text.encode('utf-8')),
        'test': JOURNEY_TEST,
        'sequence_verified': [
            'create and rename', 'two pages and ink history', 'HOME/background and foreground',
            'save three strokes', 'return and reopen both pages', 'wait for termination and relaunch',
            'reopen both pages and assert 2/1 strokes',
        ],
    }


def find_test_case(nodes, name):
    for node in nodes:
        if node.get('nodeType') == 'Test Case' and node.get('name') == name:
            return node
        found = find_test_case(node.get('children', []), name)
        if found is not None:
            return found
    return None


def verify_platform(directory, platform, journey_sha256):
    expected = EXPECTED[platform]
    directory = Path(directory)
    report = json.loads((directory / 'report.json').read_text(encoding='utf-8'))
    summary = json.loads((directory / 'ui-summary.json').read_text(encoding='utf-8'))
    tests = json.loads((directory / 'ui-tests.json').read_text(encoding='utf-8'))
    note_bytes = (directory / 'ordinary-ui-note.ncp').read_bytes()
    note_sha256 = sha256_bytes(note_bytes)

    require(report.get('status') == 'passed' and report.get('stage') == 'complete', f'{platform}: report did not pass')
    require(report.get('commit') == EXPECTED_COMMIT, f'{platform}: unexpected candidate')
    require(report.get('run_id') == str(expected['run_id']), f'{platform}: run ID mismatch')
    require(report.get('ordinary_ui_verified') is True, f'{platform}: ordinary UI not verified')
    require(report.get('physical_device_verified') is False and report.get('c1_complete') is False
            and report.get('goal_complete') is False, f'{platform}: unsupported completion claim in source report')
    require(report.get('selected_runtime', {}).get('version') == expected['runtime_version'],
            f'{platform}: runtime mismatch')
    require(expected['device_type_contains'] in report.get('device', {}).get('type', ''),
            f'{platform}: device type mismatch')
    input_hash = report.get('source_and_build_input_sha256', {}).get(JOURNEY_PATH)
    require(input_hash == journey_sha256, f'{platform}: pinned UI source hash mismatch')

    require(summary.get('result') == 'Passed' and summary.get('totalTestCount') == 3,
            f'{platform}: unexpected UI summary')
    require(summary.get('passedTests') == 3 and summary.get('failedTests') == 0
            and summary.get('skippedTests') == 0 and summary.get('expectedFailures') == 0,
            f'{platform}: UI tests were not all executed and passed')
    devices = summary.get('devicesAndConfigurations', [])
    require(len(devices) == 1 and devices[0].get('device', {}).get('osVersion') == expected['runtime_version'],
            f'{platform}: summary runtime mismatch')
    case = find_test_case(tests.get('testNodes', []), JOURNEY_TEST)
    require(case is not None and case.get('result') == 'Passed', f'{platform}: A08 journey did not pass')

    ordinary = report.get('ordinary_ui', {})
    require(ordinary.get('tests') == 3 and JOURNEY_TEST in ordinary.get('checks', []),
            f'{platform}: ordinary UI catalog mismatch')
    require(ordinary.get('pages') == 2 and ordinary.get('strokes_per_page') == [2, 1],
            f'{platform}: report page/stroke expectation mismatch')
    require(ordinary.get('saved_note_sha256') == note_sha256, f'{platform}: saved note hash mismatch')
    require(note_sha256 in ordinary.get('final_files_sha256', {}).values(),
            f'{platform}: note is absent from final file hashes')
    evidence_hashes = report.get('evidence_sha256', {})
    for key, path in ((NOTE_EVIDENCE, directory / 'ordinary-ui-note.ncp'),
                      (SUMMARY_EVIDENCE, directory / 'ui-summary.json'),
                      (TESTS_EVIDENCE, directory / 'ui-tests.json')):
        require(evidence_hashes.get(key) == sha256_file(path), f'{platform}: evidence hash mismatch for {key}')

    document = parse_preview_ncp(note_bytes)
    require(document['page_count'] == 2 and document['object_count'] == 3,
            f'{platform}: unexpected NCP page/object counts')
    require([page['stroke_count'] for page in document['pages']] == [2, 1],
            f'{platform}: NCP strokes per page do not match [2, 1]')
    require(all(page['sample_count'] > 0 for page in document['pages']),
            f'{platform}: a reopened page has no real sample points')
    return {
        'run_id': expected['run_id'],
        'run_attempt': expected['run_attempt'],
        'job_id': expected['job_id'],
        'run_url': f"https://github.com/Margnus/ANote-core/actions/runs/{expected['run_id']}/job/{expected['job_id']}",
        'artifact_id': expected['artifact_id'],
        'artifact_name': expected['artifact_name'],
        'artifact_sha256': expected['artifact_sha256'],
        'runtime_version': expected['runtime_version'],
        'device_type': report['device']['type'],
        'ui_tests': {'total': 3, 'passed': 3, 'failed': 0, 'skipped': 0, 'journey': 'Passed'},
        'source_report_sha256': sha256_file(directory / 'report.json'),
        'ui_summary_sha256': sha256_file(directory / 'ui-summary.json'),
        'ui_tests_sha256': sha256_file(directory / 'ui-tests.json'),
        'ordinary_ui_note': 'ordinary-ui-note.ncp',
        'ordinary_ui_note_sha256': note_sha256,
        'original_files_at_test_start': len(ordinary.get('original_files_sha256', {})),
        'document': document,
    }


def verify(evidence_dir):
    evidence_dir = Path(evidence_dir)
    journey = verify_journey_source((evidence_dir / 'PreviewJourneyUITests.swift').read_text(encoding='utf-8'))
    platforms = {name: verify_platform(evidence_dir / name, name, journey['source_sha256']) for name in EXPECTED}
    revisions = {name: item['document']['revision'] for name, item in platforms.items()}
    require(len(set(revisions.values())) == 1, f"cross-platform revision mismatch: {revisions}")
    return {
        'schema': 'a08-apple-reopen-verification-1',
        'status': 'passed',
        'scope': 'A08 ordinary App create/rename, two-page ink, background/foreground, save, normal terminate and process relaunch on iOS 17.0 iPhone and iPadOS 18.5 simulator. Final NCP revision and per-page content structure are independently parsed.',
        'candidate': EXPECTED_COMMIT,
        'journey': journey,
        'platforms': platforms,
        'cross_platform_comparison': {
            'same_document_revision': True,
            'revision': next(iter(revisions.values())),
            'pages': 2,
            'strokes_per_page': [2, 1],
            'geometry_or_point_bytes_identical': False,
            'note': 'Simulated finger gestures generate different sample counts and coordinates; comparison is revision, page membership, stroke counts, sample presence and persisted content structure, not cross-device pixel or point equality.',
        },
        'acceptance_mapping': {
            'a08_parent_closed': False,
            'ordinary_create_rename_draw_page_and_background_verified': True,
            'save_and_normal_process_relaunch_ui_assertions_verified': True,
            'final_revision_and_per_page_content_structure_verified': True,
            'byte_identical_checkpoint_before_and_after_termination_verified': False,
            'reason_parent_remains_open': 'The retained runs prove the reopen journey and final persisted structure, but did not hash the exact checkpoint immediately before termination. If A08 requires byte-identical pre/post-restart content, add that assertion after the unified Apple UI-test line lands and rerun on hosted simulators.',
        },
        'limitations': [
            'The UI test asserts page and stroke counts before normal termination and after relaunch; CI hashes the final NCP, but no raw checkpoint hash was captured immediately before termination, so byte-identical pre/post-restart checkpoint equality is not claimed.',
            'Termination occurs after a successful save and return to the library; this is not an in-flight-write kill, process crash, power-loss or unknown-ACK recovery test.',
            'The hosted simulators started with no preexisting Notes, so original-file preservation is not tested by these two runs.',
            'No physical iPhone/iPad, Apple Pencil, pressure, frame-rate, memory or performance evidence is added.',
            'This is the unfrozen NCP preview store, not production SQLite/DEV-041, complete S2, PDF overwrite/export acceptance or C1 closure.',
        ],
        'android_evidence': 'reports/a08-android-reopen-20261220/verification.json (referenced separately; not rerun by this Apple evidence package)',
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path,
                        default=ROOT / 'reports/a08-apple-reopen-20261222')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    result = verify(args.evidence_dir)
    output = args.output or args.evidence_dir / 'verification.json'
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({
        'status': result['status'],
        'candidate': result['candidate'],
        'revisions': {name: item['document']['revision'] for name, item in result['platforms'].items()},
        'output': str(output),
    }, ensure_ascii=False))


if __name__ == '__main__':
    main()
