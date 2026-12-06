"""Summarize a single physical pen-to-photon video run from reviewed frame annotations."""

import argparse
from collections import Counter, defaultdict
import csv
from fractions import Fraction
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
import re


FIELDS = ('clip', 'first_frame', 'last_frame', 'contact_frame', 'ink_frame',
          'exclusion_reason', 'prediction_error_px')
MIN_SAMPLES = 200
TARGET_MS = {60: 45, 120: 25}


def file_digest(path):
    with path.open('rb') as stream:
        digest = sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def distribution(values):
    ordered = sorted(values)
    return {'p50': round(float(percentile(ordered, 50)), 6),
            'p95': round(float(percentile(ordered, 95)), 6),
            'max': round(float(ordered[-1]), 6)}


def percentile(ordered, percent):
    return ordered[(len(ordered) * percent + 99) // 100 - 1]


def frame(value):
    if not re.fullmatch('[0-9]+', value):
        raise ValueError('expected a nonnegative frame number')
    return int(value)


def read_run(manifest_bytes):
    run = json.loads(manifest_bytes)
    if not isinstance(run, dict):
        raise ValueError('expected a run metadata object')
    for field in ('platform', 'device', 'os_build', 'build_mode', 'environment', 'camera_fps'):
        if not isinstance(run.get(field), str) or not run[field].strip():
            raise ValueError(f'missing or invalid {field}')
    refresh = run.get('refresh_hz')
    if run['platform'] not in ('Android', 'iPadOS') or type(refresh) is not int or refresh not in TARGET_MS:
        raise ValueError('expected Android or iPadOS at 60 or 120 Hz')
    for field, digits in (('commit', 40), ('candidate_sha256', 64), ('fixture_sha256', 64)):
        if not re.fullmatch(f'[0-9a-f]{{{digits}}}', run[field]):
            raise ValueError(f'invalid {field}')
    fps = Fraction(run['camera_fps'])
    if fps <= 0:
        raise ValueError('camera_fps must be positive')
    return run, fps


def summarize(manifest, annotations):
    manifest_bytes = manifest.read_bytes()
    annotation_bytes = annotations.read_bytes()
    run, fps = read_run(manifest_bytes)
    frame_ms = 1000 / fps
    base = annotations.resolve().parent
    clip_hashes = {}
    ranges = defaultdict(list)
    excluded = Counter()
    delays, predictions = [], []
    with StringIO(annotation_bytes.decode('utf-8-sig'), newline='') as stream:
        rows = csv.DictReader(stream)
        if tuple(rows.fieldnames or ()) != FIELDS:
            raise ValueError('expected CSV columns: ' + ','.join(FIELDS))
        for row in rows:
            try:
                if None in row or None in row.values():
                    raise ValueError('wrong number of columns')
                clip = row['clip']
                if clip not in clip_hashes:
                    if not clip or Path(clip).is_absolute():
                        raise ValueError('clip must be a relative path')
                    path = (base / clip).resolve()
                    path.relative_to(base)
                    if not path.is_file() or path.stat().st_size == 0:
                        raise ValueError('clip is missing or empty')
                    clip_hashes[clip] = file_digest(path)
                first, last = frame(row['first_frame']), frame(row['last_frame'])
                if first > last:
                    raise ValueError('reversed clip frame range')
                ranges[clip_hashes[clip]].append((first, last, rows.line_num))
                reason = row['exclusion_reason'].strip()
                error = row['prediction_error_px']
                if reason:
                    if row['contact_frame'] or row['ink_frame'] or error:
                        raise ValueError('excluded rows must leave contact, ink and prediction fields empty')
                    excluded[reason] += 1
                    continue
                contact, ink = frame(row['contact_frame']), frame(row['ink_frame'])
                if not first <= contact <= ink <= last:
                    raise ValueError('contact and ink must be ordered inside the annotated range')
                delays.append((ink - contact) * frame_ms)
                if error:
                    prediction = Fraction(error)
                    if prediction < 0:
                        raise ValueError('prediction error must be nonnegative')
                    predictions.append(prediction)
            except (OSError, ValueError, ZeroDivisionError) as error:
                raise ValueError(f'annotations line {rows.line_num}: {error}') from error

    for intervals in ranges.values():
        ordered = sorted(intervals)
        for (_, last, previous), (first, _, current) in zip(ordered, ordered[1:]):
            if first <= last:
                raise ValueError(f'overlapping ranges in the same clip on lines {previous} and {current}')

    limit = TARGET_MS[run['refresh_hz']]
    verdict = 'insufficient-samples'
    if len(delays) >= MIN_SAMPLES:
        p95 = percentile(sorted(delays), 95)
        verdict = 'within-target' if p95 <= limit else 'over-target'
    return {
        'scope': 'Annotated optical frame counts. Review original footage, camera timing, and physical run metadata separately.',
        'run': run,
        'manifest_sha256': sha256(manifest_bytes).hexdigest(),
        'annotations_sha256': sha256(annotation_bytes).hexdigest(),
        'clip_sha256': clip_hashes,
        'valid_samples': len(delays),
        'excluded_samples': sum(excluded.values()),
        'exclusion_reasons': dict(excluded),
        'minimum_valid_samples': MIN_SAMPLES,
        'sample_resolution_ms': round(float(frame_ms), 6),
        'latency_ms': distribution(delays) if delays else None,
        'prediction_error_px': distribution(predictions) if predictions else None,
        'prediction_samples': len(predictions),
        'prediction_unmeasured': len(delays) - len(predictions),
        'p95_target_ms': limit,
        'annotated_p95_verdict': verdict,
        'm1_accepted': False,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', type=Path, required=True)
    parser.add_argument('--annotations', type=Path, required=True)
    args = parser.parse_args()
    try:
        result = summarize(args.manifest, args.annotations)
    except (OSError, KeyError, TypeError, ValueError, ZeroDivisionError) as error:
        parser.error(str(error))
    print(json.dumps(result, ensure_ascii=True, indent=2))
    return 0 if result['annotated_p95_verdict'] == 'within-target' else 2


if __name__ == '__main__':
    raise SystemExit(main())
