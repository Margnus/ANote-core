#!/usr/bin/env python3
"""Verify complete, unique coverage across simulator acceptance reports."""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from run_feature_acceptance import FEATURES, ROOT

SCHEMA = 'simulator-feature-acceptance-coverage-1'


def load_report(path: Path) -> dict:
    data = json.loads(path.read_text(encoding='utf-8'))
    assert data.get('schema') == 'simulator-feature-acceptance-1', (path, 'schema')
    assert data.get('status') == 'passed', (path, data.get('status'))
    assert data.get('complete', True) is True, (path, 'incomplete report')
    assert data.get('failed') == 0, (path, data.get('failed'))
    assert data.get('passed') == data.get('total') == len(data.get('results', [])), path
    return data


def verify(paths: list[Path], *, require_same_android_apks: bool = False) -> dict:
    expected = {item['id']: item for item in FEATURES}
    seen: dict[str, str] = {}
    report_summaries = []
    android_hashes: dict[str, dict[str, str]] = {}

    for path in paths:
        data = load_report(path)
        report_summaries.append({
            'report': path.resolve().relative_to(ROOT).as_posix()
            if path.resolve().is_relative_to(ROOT) else str(path.resolve()),
            'generated_at': data['generated_at'],
            'source_commit': data['source_commit'],
            'passed': data['passed'],
            'total': data['total'],
            'android_apk_sha256': data.get('targets', {}).get('android', {}).get('apk_sha256'),
        })
        targets = data.get('targets', {})
        if 'android' in targets:
            android = targets['android']
            hashes = android.get('apk_sha256')
            assert isinstance(hashes, dict) and hashes, (path, 'missing Android APK hashes')
            for name, digest in hashes.items():
                assert isinstance(digest, str) and len(digest) == 64, (path, name, digest)
                android_hashes.setdefault(name, {})[path.as_posix()] = digest
        for item in data['results']:
            feature_id = item['id']
            assert feature_id in expected, (path, 'unknown feature', feature_id)
            assert feature_id not in seen, ('duplicate feature id', feature_id, seen.get(feature_id), path)
            assert item.get('platform') == expected[feature_id]['platform'], (path, feature_id)
            assert item.get('passed') is True and item.get('returncode') == 0, (path, feature_id)
            log = Path(item['log'])
            if not log.is_absolute():
                log = ROOT / log
            assert log.is_file(), (path, feature_id, 'missing log', log)
            seen[feature_id] = path.as_posix()

    missing = sorted(set(expected) - set(seen))
    assert not missing, ('missing feature ids', missing)
    assert len(seen) == len(FEATURES)

    same_android_apks = (all(len(set(values.values())) == 1 for values in android_hashes.values())
                         if android_hashes else None)
    if require_same_android_apks:
        assert same_android_apks, ('Android reports used different APKs', android_hashes)

    return {
        'schema': SCHEMA,
        'status': 'passed',
        'reports': report_summaries,
        'unique_feature_ids': len(seen),
        'expected_feature_ids': len(expected),
        'missing_feature_ids': missing,
        'duplicate_feature_ids': [],
        'all_results_passed': True,
        'all_retained_logs_exist': True,
        'android_apk_sha256': {
            name: next(iter(values.values())) for name, values in sorted(android_hashes.items())
        },
        'same_android_apks_required': require_same_android_apks,
        'same_android_apks': same_android_apks,
        'scope': 'Selected automated simulator entries only; no physical device, stylus, production SQLite or complete C1 acceptance.',
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('reports', nargs='+', type=Path, help='report.json files to aggregate')
    parser.add_argument('--output', type=Path, help='Optional JSON receipt path')
    parser.add_argument('--require-same-android-apks', action='store_true',
                        help='Reject Android reports built from different App/test APK bytes')
    args = parser.parse_args()
    try:
        result = verify(args.reports, require_same_android_apks=args.require_same_android_apks)
    except (AssertionError, KeyError, json.JSONDecodeError) as error:
        raise SystemExit(f'Feature coverage verification failed: {error}') from error
    encoded = json.dumps(result, ensure_ascii=False, indent=2) + '\n'
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(encoded, encoding='utf-8')
    print(json.dumps({key: result[key] for key in (
        'status', 'unique_feature_ids', 'expected_feature_ids', 'same_android_apks')},
        ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
