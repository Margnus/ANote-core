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
import subprocess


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


def decoded_frame_count(ffprobe, path):
    try:
        result = subprocess.run(
            [ffprobe, '-v', 'error', '-select_streams', 'V', '-count_frames',
             '-show_entries', 'stream=nb_read_frames', '-of', 'json', str(path)],
            capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=600,
        )
    except subprocess.TimeoutExpired as error:
        raise ValueError('ffprobe timed out counting video frames') from error
    if result.returncode or result.stderr.strip():
        raise ValueError('ffprobe could not decode the video: ' + result.stderr.strip())
    streams = json.loads(result.stdout).get('streams', [])
    if len(streams) != 1:
        raise ValueError('expected one video stream for unambiguous frame numbering')
    count = streams[0].get('nb_read_frames', '')
    if not isinstance(count, str) or not re.fullmatch('[1-9][0-9]*', count):
        raise ValueError('ffprobe did not report a positive decoded frame count')
    return int(count)


def decoded_cadence(ffprobe, path, fps):
    try:
        result = subprocess.run(
            [ffprobe, '-v', 'error', '-select_streams', 'V', '-show_frames', '-show_streams',
             '-show_entries', 'stream=index,time_base:frame=stream_index,pts',
             '-of', 'json', str(path)],
            capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=600,
        )
    except subprocess.TimeoutExpired as error:
        raise ValueError('ffprobe timed out checking video timestamps') from error
    if result.returncode or result.stderr.strip():
        raise ValueError('ffprobe could not decode the video: ' + result.stderr.strip())
    output = json.loads(result.stdout)
    streams = output.get('streams', [])
    if len(streams) != 1:
        raise ValueError('expected one video stream for unambiguous frame numbering')
    index = streams[0].get('index')
    time_base = Fraction(streams[0].get('time_base', '0'))
    if type(index) is not int or not 0 < time_base <= 1 / fps:
        raise ValueError('video time base cannot resolve the declared cadence')
    rows = output.get('frames', [])
    if len(rows) < 2:
        raise ValueError('expected at least two timestamped video frames')
    timestamps = []
    for row in rows:
        value = row.get('pts')
        if row.get('stream_index') != index or type(value) not in (int, str) or not re.fullmatch(r'-?\d+', str(value)):
            raise ValueError('missing timestamp or unexpected video stream')
        timestamps.append(int(value))
    period = 1 / (fps * time_base)
    tolerance = int(period.denominator != 1)
    if tolerance and period < 2:
        raise ValueError('video time base cannot distinguish dropped frames at the declared cadence')
    origin = timestamps[0]
    errors = []
    for ordinal, (previous, current) in enumerate(zip(timestamps, timestamps[1:]), 1):
        step = current - previous
        error = abs(current - origin - ordinal * period)
        if step <= 0 or abs(step - period) > tolerance or error > tolerance:
            raise ValueError(f'video timestamp cadence differs at decoded frame {ordinal}')
        errors.append(error)
    return {'frames': len(timestamps), 'time_base': str(time_base),
            'max_timestamp_error_ticks': str(max(errors))}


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


def summarize(manifest, annotations, ffprobe=None, *, verify_cadence=False):
    manifest_bytes = manifest.read_bytes()
    annotation_bytes = annotations.read_bytes()
    run, fps = read_run(manifest_bytes)
    if verify_cadence and ffprobe is None:
        raise ValueError('video cadence verification requires ffprobe')
    frame_ms = 1000 / fps
    base = annotations.resolve().parent
    clip_hashes = {}
    frame_counts = {}
    cadences = {}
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
                    digest = file_digest(path)
                    if ffprobe is not None and digest not in frame_counts:
                        if verify_cadence:
                            cadences[digest] = decoded_cadence(ffprobe, path, fps)
                            frame_counts[digest] = cadences[digest]['frames']
                        else:
                            frame_counts[digest] = decoded_frame_count(ffprobe, path)
                        if file_digest(path) != digest:
                            raise ValueError('clip changed while decoding video frames')
                    clip_hashes[clip] = digest
                first, last = frame(row['first_frame']), frame(row['last_frame'])
                if first > last:
                    raise ValueError('reversed clip frame range')
                if ffprobe is not None and last >= frame_counts[clip_hashes[clip]]:
                    raise ValueError(f'last frame {last} is outside the decoded video')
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
        'decoded_frame_counts': (
            {clip: frame_counts[digest] for clip, digest in clip_hashes.items()} if ffprobe is not None else None
        ),
        'decoded_cadence': {clip: cadences[digest] for clip, digest in clip_hashes.items()} if verify_cadence else None,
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
    parser.add_argument('--ffprobe', nargs='?', const='ffprobe', metavar='EXECUTABLE',
                        help='Decode referenced clips and check every annotated range against the video frame count')
    parser.add_argument('--verify-cadence', action='store_true',
                        help='require every decoded frame timestamp to match the declared camera cadence')
    args = parser.parse_args()
    try:
        result = summarize(args.manifest, args.annotations, args.ffprobe, verify_cadence=args.verify_cadence)
    except (OSError, KeyError, TypeError, ValueError, ZeroDivisionError) as error:
        parser.error(str(error))
    print(json.dumps(result, ensure_ascii=True, indent=2))
    return 0 if result['annotated_p95_verdict'] == 'within-target' else 2


if __name__ == '__main__':
    raise SystemExit(main())
