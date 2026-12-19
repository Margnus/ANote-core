"""Verify Android M-1 snapshot pairs and summarize process-bound PSS point series."""
import argparse
from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import re

from capture_android_m1 import (
    PREVIEW_PACKAGE, device_memory_kib, is_emulator_device, process_identity, require_package,
    verify_metric_identity,
)


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


SAMPLE_ARTIFACTS = ('pid-before', 'pid-after', 'stat-before', 'stat-after', 'frames', 'memory')


def timestamp(value):
    time = datetime.fromisoformat(value)
    if time.tzinfo is None:
        raise ValueError('expected timezone in snapshot timestamps')
    return time


def read_capture(directory, apk_digest, *, series=False, emulator_preflight=False):
    receipt = directory / 'snapshot.json'
    data = json.loads(receipt.read_bytes())
    package = require_package(data.get('package', PREVIEW_PACKAGE))
    expected_status = 'series-collected' if series else 'snapshot-collected'
    expected_origin = 'emulator-preflight' if emulator_preflight else 'device-candidate'
    if (data['schema'] not in (2, 3) or data['status'] != expected_status
            or data['emulator_detected'] is not emulator_preflight or data['origin'] != expected_origin):
        raise ValueError(f'{directory}: expected a complete {expected_origin} {expected_status} capture')
    if not data['candidate_apk_matches_installed'] or any(
        data[key] != apk_digest for key in ('candidate_apk_sha256', 'installed_apk_sha256')
    ):
        raise ValueError(f'{directory}: snapshot APK does not match the supplied candidate')
    samples = data['samples']
    count = data['requested_samples']
    minimum, maximum = (2, 3600) if series else (1, 1)
    if type(count) is not int or not minimum <= count <= maximum or len(samples) != count:
        raise ValueError(f'{directory}: incomplete sample count')
    prefixes = [f'sample-{index:04d}-' if series else '' for index in range(count)]
    expected = {prefix + label for prefix in prefixes for label in SAMPLE_ARTIFACTS}
    required = {'state', 'qemu', 'boot-qemu', 'fingerprint', 'apk-path', 'apk-path-after',
                'installed-apk-sha256', 'installed-apk-sha256-after'} | expected
    if data['schema'] == 3:
        required.add('device-meminfo')
    artifacts = data['artifacts']
    if (not required.issubset(artifacts)
            or (series and {label for label in artifacts if label.startswith('sample-')} != expected)):
        raise ValueError(f'{directory}: missing raw snapshot files')
    for label, entry in artifacts.items():
        if not re.fullmatch(r'[a-z0-9-]+', label) or entry['returncode'] != 0:
            raise ValueError(f'{directory}: invalid snapshot command {label}')
        for suffix, key in (('.txt', 'sha256'), ('.stderr.txt', 'stderr_sha256')):
            path = directory / (label + suffix)
            if sha256(path) != entry[key]:
                raise ValueError(f'{path}: digest mismatch')

    def raw(label):
        return (directory / (label + '.txt')).read_text(encoding='utf-8').strip()

    raw_emulator = is_emulator_device(data['serial'], raw('qemu'), raw('boot-qemu'))
    if raw('state') != 'device' or raw_emulator != emulator_preflight:
        raise ValueError(f'{directory}: raw snapshot identifies an emulator or unavailable device')
    mem_total_kib = None
    if data['schema'] == 3:
        mem_total_kib = device_memory_kib(raw('device-meminfo'))
        if data.get('device_mem_total_kib') != mem_total_kib:
            raise ValueError(f'{directory}: device MemTotal differs from raw snapshot')

    package_path = raw('apk-path')
    if not package_path.startswith('package:/data/app/') or raw('apk-path-after') != package_path:
        raise ValueError(f'{directory}: installed APK path changed')
    if any(raw(label).split() != [apk_digest, package_path.removeprefix('package:')]
           for label in ('installed-apk-sha256', 'installed-apk-sha256-after')):
        raise ValueError(f'{directory}: raw installed APK digest differs')
    started = timestamp(data['started_utc'])
    finished = timestamp(data['finished_utc'])
    if finished < started:
        raise ValueError(f'{directory}: invalid snapshot timestamps')
    fingerprint = raw('fingerprint')
    if not fingerprint:
        raise ValueError(f'{directory}: missing device fingerprint')
    device = (data['serial'], fingerprint, package_path, package, mem_total_kib)
    return data, device, started, finished, sha256(receipt), raw, prefixes


def read_sample(raw, sample, prefix, package, index):
    if (sample['index'] != index or sample['status'] != 'snapshot-collected'
            or sample['artifact_prefix'] != prefix):
        raise ValueError('invalid sample record')
    pid = raw(prefix + 'pid-before')
    identity = sample['process_identity']
    if (not re.fullmatch(r'[1-9][0-9]{0,9}', pid) or raw(prefix + 'pid-after') != pid
            or any(process_identity(raw(prefix + label), pid) != identity for label in ('stat-before', 'stat-after'))):
        raise ValueError('process identity does not match the raw snapshot')
    for label in ('frames', 'memory'):
        verify_metric_identity(raw(prefix + label), pid, label, package)
    return identity


def read_snapshot(directory, apk_digest, *, emulator_preflight=False):
    data, device, started, finished, digest, raw, _ = read_capture(
        directory, apk_digest, emulator_preflight=emulator_preflight)
    identity = read_sample(raw, data['samples'][0], '', device[3], 0)
    return (*device[:3], identity, *device[3:]), started, finished, digest


def verify_memory_series(directory, apk, *, emulator_preflight=False):
    apk_digest = sha256(apk)
    data, device, started, finished, digest, raw, prefixes = read_capture(
        directory, apk_digest, series=True, emulator_preflight=emulator_preflight)
    serial, fingerprint, _, package, mem_total_kib = device
    identity = data['samples'][0]['process_identity']
    previous_end = started
    observations = []
    memory_starts = []
    for index, (sample, prefix) in enumerate(zip(data['samples'], prefixes)):
        if read_sample(raw, sample, prefix, package, index) != identity:
            raise ValueError('process identity changed between samples')
        sample_start, sample_end = (timestamp(sample[key]) for key in ('started_utc', 'finished_utc'))
        memory = data['artifacts'][prefix + 'memory']
        memory_start, memory_end = (timestamp(memory[key]) for key in ('started_utc', 'finished_utc'))
        if not previous_end <= sample_start <= memory_start <= memory_end <= sample_end <= finished:
            raise ValueError('memory command timestamps are outside their sample window')
        if memory_starts and memory_start <= memory_starts[-1]:
            raise ValueError('memory command timestamps are not strictly increasing')
        values = re.findall(r'(?m)^[ \t]*TOTAL PSS:[ \t]+([0-9]{1,12})(?=[ \t]|$)', raw(prefix + 'memory'))
        if len(values) != 1 or not 0 < int(values[0]) <= (mem_total_kib or math.inf):
            raise ValueError('expected one positive TOTAL PSS in raw meminfo output')
        observations.append({'index': index, 'command_started_utc': memory_start.isoformat(),
                             'command_finished_utc': memory_end.isoformat(), 'pss_kib': int(values[0])})
        memory_starts.append(memory_start)
        previous_end = sample_end
    values = sorted(sample['pss_kib'] for sample in observations)
    return {'status': 'memory-series-verified', 'origin': data['origin'], 'serial': serial,
            'fingerprint': fingerprint, 'package': package, 'device_mem_total_kib': mem_total_kib,
            'process_identity': identity, 'apk_sha256': apk_digest, 'snapshot_sha256': digest,
            'samples': observations, 'sampled_pss_p95_kib': values[(95 * len(values) + 99) // 100 - 1],
            'sampled_pss_max_kib': values[-1],
            'max_command_start_gap_seconds': max((y - x).total_seconds() for x, y in zip(memory_starts, memory_starts[1:])),
            'scope': 'Point PSS observations; no continuous peak or workload acceptance',
            'm1_accepted': False}


def verify(pre, post, apk, trace, *, emulator_preflight=False):
    apk_digest = sha256(apk)
    before, _, pre_finished, pre_digest = read_snapshot(pre, apk_digest, emulator_preflight=emulator_preflight)
    after, post_started, _, post_digest = read_snapshot(post, apk_digest, emulator_preflight=emulator_preflight)
    if before != after:
        raise ValueError('device, MemTotal, APK path or process changed between snapshots')
    if pre.resolve() == post.resolve() or post_started < pre_finished:
        raise ValueError('expected distinct snapshots in pre/post order')
    if trace.stat().st_size == 0:
        raise ValueError('trace file is empty')
    return {'status': 'snapshot-pair-verified', 'serial': before[0], 'process_identity': before[3],
            'package': before[4], 'device_mem_total_kib': before[5], 'emulator_preflight': emulator_preflight,
            'fingerprint': before[1], 'apk_sha256': apk_digest, 'pre_sha256': pre_digest, 'post_sha256': post_digest,
            'trace_sha256': sha256(trace), 'trace_metrics_verified': False, 'm1_accepted': False}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    for flag in ('pre', 'post', 'trace', 'series'):
        parser.add_argument('--' + flag, type=Path)
    parser.add_argument('--emulator-preflight', action='store_true', help='verify recorded emulator controls')
    args = parser.parse_args()
    pair = (args.pre, args.post, args.trace)
    if args.series is not None and any(pair):
        parser.error('--series cannot be combined with --pre/--post/--trace')
    if args.series is None and not all(pair):
        parser.error('provide --pre/--post/--trace or --series')
    try:
        result = (verify_memory_series(args.series, args.apk, emulator_preflight=args.emulator_preflight)
                  if args.series is not None else verify(
                      args.pre, args.post, args.apk, args.trace, emulator_preflight=args.emulator_preflight))
        print(json.dumps(result, indent=2))
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.exit(1, f'{error}\n')
