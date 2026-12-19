"""Bind raw FrameTimeline packets to parsed rows; refuse incomplete performance windows."""
import argparse
import csv
from datetime import datetime
from decimal import Decimal, InvalidOperation
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess

from capture_android_m1 import PREVIEW_PACKAGE, require_package
from capture_android_m1_trace import FULL, trace_config
from verify_android_m1_session import verify

MAX_SIGNED_TIME = (1 << 63) - 1
MAX_EXACT_COUNTER = 1 << 53


def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def packets(stream):
    """Read Trace Processor's text conversion, retaining exact integer timestamps.

    Root packet braces are at column zero; nested fields and escaped string
    contents cannot terminate a packet. Do not parse protobuf uint64 via floats.
    """
    current = None
    size = count = 0
    for line in stream:
        if line.rstrip('\r\n') == 'packet {':
            if current is not None:
                raise ValueError('nested root packet')
            current, size = [], 0
        elif current is not None:
            if line.rstrip('\r\n') == '}':
                count += 1
                if count > 2_000_000:
                    raise ValueError('packet count limit exceeded')
                yield ''.join(current)
                current = None
            else:
                size += len(line)
                if size > 16 * 1024 * 1024:
                    raise ValueError('packet text limit exceeded')
                current.append(line)
        elif line.strip():
            raise ValueError('unexpected text outside packet')
    if current is not None or count == 0:
        raise ValueError('truncated or empty packet conversion')


def integer(packet, field, *, root=False):
    pattern = (r'^  ' if root else r'^\s+') + re.escape(field) + r': (-?[0-9]+)\s*$'
    values = re.findall(pattern, packet, re.MULTILINE)
    if len(values) != 1:
        raise ValueError('missing or duplicate field: ' + field)
    return int(values[0])


def check_capture_window(receipt, pre, post):
    points = [datetime.fromisoformat(value) for value in
              (pre['finished_utc'], receipt['started_utc'], receipt['finished_utc'], post['started_utc'])]
    if any(value.tzinfo is None for value in points) or points != sorted(points):
        raise ValueError('trace capture is not bounded by the supplied snapshots')


def verify_capture(capture):
    receipt = json.loads((capture/'trace.json').read_text(encoding='utf-8'))
    trace = capture/'interaction.pftrace'
    digest = sha(trace)
    if (receipt['schema'] != 1 or receipt['status'] != 'trace-file-collected'
            or receipt['trace_sha256'] != digest or receipt['trace_bytes'] != trace.stat().st_size
            or trace.stat().st_size == 0 or receipt['config_sha256'] != sha(capture/'config.pbtxt')):
        raise ValueError('trace or configuration does not match capture receipt')
    package = require_package(receipt.get('package', PREVIEW_PACKAGE))
    if 'package' in receipt:
        apps = re.findall(r'(?m)^[ \t]*atrace_apps:[ \t]*"([^"]+)"[ \t]*$',
                          (capture/'config.pbtxt').read_text(encoding='utf-8'))
        if apps != [package]:
            raise ValueError('trace configuration does not identify the bound package')
    if 'capture_profile' in receipt:
        expected = trace_config(receipt['seconds'], package, receipt['capture_profile'])
        if (capture/'config.pbtxt').read_bytes() != expected:
            raise ValueError('trace configuration differs from the bound capture profile')
    required = {'state', 'fingerprint-before', 'record', 'remote-sha256-before',
                'pull', 'remote-sha256-after', 'fingerprint-after'}
    if not required.issubset(receipt['artifacts']):
        raise ValueError('missing trace capture artifacts')
    for label, entry in receipt['artifacts'].items():
        if not re.fullmatch(r'[a-z0-9-]+', label) or (label in required and entry['returncode'] != 0):
            raise ValueError('invalid trace capture command')
        for suffix, key in (('.stdout.txt', 'sha256'), ('.stderr.txt', 'stderr_sha256')):
            if sha(capture/(label+suffix)) != entry[key]:
                raise ValueError('trace command digest differs: '+label)
    for phase in ('before', 'after'):
        if (capture/f'fingerprint-{phase}.stdout.txt').read_text(encoding='utf-8').strip() != receipt['fingerprint']:
            raise ValueError('raw device identity differs')
        if (capture/f'remote-sha256-{phase}.stdout.txt').read_text(encoding='utf-8').split() != [digest, receipt['remote_path']]:
            raise ValueError('raw device trace digest differs')
    return receipt


def trace_signals(config):
    return {field: re.findall(r'\b' + field + r':\s*("[^"\n]+"|[0-9]+)', config)
            for field in ('name', 'atrace_categories', 'atrace_apps', 'duration_ms', 'proc_stats_poll_ms')}


def audit(stream, pid, frame_rows, stats_rows, expected_signals=None):
    starts, ends = {}, {}
    unknown_events = set()
    failed_events = set()
    atrace_errors = []
    invalid_packets = []
    clock_failures = []
    service_stats = []
    embedded_signals = []
    frame_event_count = 0
    for packet in packets(stream):
        if expected_signals is not None and '  trace_config {\n' in packet:
            embedded_signals.append(trace_signals(packet))
        if '  trace_stats {' in packet:
            fields = {}
            for name in ('chunks_discarded', 'patches_discarded', 'invalid_packets', 'flushes_failed'):
                values = re.findall(r'^    '+name+r': ([0-9]+)$', packet, re.MULTILINE)
                if len(values) != 1:
                    raise ValueError('missing or duplicate service statistic: '+name)
                fields[name] = int(values[0])
            service_stats.append(fields)
        if '  ftrace_stats {' in packet:
            for field, target in [('unknown_ftrace_events', unknown_events), ('failed_ftrace_events', failed_events)]:
                target.update(re.findall(r'^\s+' + field + r': "([^"\r\n]*)"$', packet, re.MULTILINE))
            atrace_errors.extend(re.findall(r'^\s+atrace_errors: "([^"\r\n]*)"$', packet, re.MULTILINE))
        if '.frame_timeline_event] {' not in packet:
            continue
        frame_event_count += 1
        sequence = integer(packet, 'trusted_packet_sequence_id', root=True)
        producer = integer(packet, 'trusted_pid', root=True)
        cookie = integer(packet, 'cookie')
        clock = integer(packet, 'timestamp_clock_id', root=True)
        timestamp = integer(packet, 'timestamp', root=True)
        key = (producer, sequence, cookie)
        kind_match = re.findall(r'^    (expected_surface_frame_start|actual_surface_frame_start|expected_display_frame_start|actual_display_frame_start|frame_end) \{', packet, re.MULTILINE)
        if len(kind_match) != 1:
            raise ValueError('unsupported FrameTimeline event')
        kind = kind_match[0]
        event = {'producer_pid': producer, 'sequence': sequence, 'cookie': cookie,
                 'kind': kind, 'clock': clock, 'timestamp': timestamp}
        if clock != 6:
            clock_failures.append(event)
        if not 0 <= timestamp <= MAX_SIGNED_TIME:
            invalid_packets.append(event)
        target = ends if kind == 'frame_end' else starts
        if key in target:
            raise ValueError('duplicate FrameTimeline cookie in its producer/sequence scope')
        if kind != 'frame_end':
            event['pid'] = integer(packet, 'pid')
            event['token'] = integer(packet, 'token')
        target[key] = event

    app_frames = []
    for key, start in starts.items():
        if start['kind'] != 'actual_surface_frame_start' or start['pid'] != pid:
            continue
        end = ends.get(key)
        reason = None
        if start['clock'] != 6 or (end is not None and end['clock'] != 6):
            reason = 'unsupported-clock'
        elif not 0 <= start['timestamp'] <= MAX_SIGNED_TIME:
            reason = 'invalid-start-time'
        elif end is None:
            reason = 'missing-end'
        elif not 0 <= end['timestamp'] <= MAX_SIGNED_TIME:
            reason = 'end-outside-signed-int64'
        elif end['timestamp'] < start['timestamp']:
            reason = 'end-before-start'
        app_frames.append({'producer_pid': key[0], 'sequence': key[1], 'cookie': key[2],
                           'token': start['token'], 'start': start['timestamp'],
                           'end': end['timestamp'] if end else None, 'failure': reason})
    for event in invalid_packets:
        start = starts.get((event['producer_pid'], event['sequence'], event['cookie']))
        event['affected_pid'] = start.get('pid') if start else None

    parsed = [(int(row['surface_frame_token']), int(row['ts']), int(row['dur'])) for row in frame_rows]
    expected = [(f['token'], f['start'], -1 if f['failure'] else f['end'] - f['start']) for f in app_frames]
    # A missing/corrupt end must stay incomplete; it cannot disappear from the denominator.
    projection_matches = sorted(parsed) == sorted(expected)
    nonzero_stats = [dict(row, value=int(row['value'])) for row in stats_rows if int(row['value']) != 0]
    blockers = [row for row in nonzero_stats if row['severity'] in ('error', 'data_loss') or
                any(part in row['name'] for part in ('discard', 'overwritten', 'overrun', 'setup_error'))]
    reasons = []
    if not app_frames: reasons.append('no-target-app-frames')
    if any(f['failure'] for f in app_frames): reasons.append('incomplete-target-app-frames')
    if invalid_packets: reasons.append('invalid-raw-timestamps')
    if clock_failures: reasons.append('unsupported-clock')
    if not projection_matches: reasons.append('raw-parsed-frame-mismatch')
    if unknown_events or failed_events or atrace_errors: reasons.append('ftrace-configuration-incomplete')
    if blockers: reasons.append('trace-health-blockers')
    if not service_stats:
        reasons.append('missing-raw-service-stats')
    elif any(any(snapshot.values()) for snapshot in service_stats):
        reasons.append('raw-service-health-blockers')
    config_matches = None if expected_signals is None else embedded_signals == [expected_signals]
    if config_matches is False: reasons.append('raw-trace-config-mismatch')
    return {'status': 'window-rejected' if reasons else 'frame-window-consistent',
            'window_rejection_reasons': reasons, 'pid': pid, 'frame_timeline_events': frame_event_count,
            'app_frames': len(app_frames), 'complete_app_frames': sum(f['failure'] is None for f in app_frames),
            'raw_parsed_projection_matches': projection_matches,
            'raw_trace_config_matches': config_matches,
            'invalid_app_frames': [f for f in app_frames if f['failure']],
            'invalid_timestamp_packets': invalid_packets, 'unsupported_clock_packets': clock_failures,
            'unknown_ftrace_events': sorted(unknown_events), 'failed_ftrace_events': sorted(failed_events),
            'atrace_errors': atrace_errors, 'nonzero_stats': nonzero_stats, 'health_blockers': blockers,
            'service_stats_snapshots': service_stats,
            'service_counter_scope': 'v46 chunks/patches discarded are service-wide cumulative counters, not session loss counts; snapshots retain order, not inferred timestamps or attribution',
            'performance_thresholds_verified': False, 'm1_accepted': False,
            'scope': 'Raw/parsed frame consistency and conservative trace-health admission only; no physical pen, workload, refresh-rate or total memory acceptance'}


def rss_query(pid, package):
    return ("SELECT p.upid, t.id AS track_id, c.ts, c.value FROM counter c "
            "JOIN process_counter_track t ON t.id=c.track_id JOIN process p ON p.upid=t.upid "
            f"WHERE p.pid={int(pid)} AND p.name='{require_package(package)}' AND t.name='mem.rss' ORDER BY c.ts;")


def audit_rss(stream, pid, rows):
    """Cross-check sampled process RSS without using it as a total-memory gate."""
    raw = []
    for packet in packets(stream):
        if '  process_stats {\n' not in packet:
            continue
        target = [process for process in re.findall(r'(?ms)^    processes \{\n(.*?)^    \}$', packet)
                  if re.findall(r'(?m)^      pid: ([0-9]+)$', process) == [str(pid)]]
        if not target:
            continue
        if len(target) != 1:
            raise ValueError('multiple target processes in a raw process-stats packet')
        if '      vm_rss_kb:' not in target[0]:
            continue
        timestamp = integer(packet, 'timestamp', root=True)
        value = integer(target[0], 'vm_rss_kb') * 1024
        clocks = re.findall(r'(?m)^  timestamp_clock_id: ([0-9]+)$', packet)
        if (clocks not in ([], ['6']) or not 0 <= timestamp <= MAX_SIGNED_TIME
                or not 0 <= value <= MAX_EXACT_COUNTER):
            raise ValueError('raw RSS sample has unsupported clock, time or size')
        raw.append((timestamp, value))

    parsed, tracks = [], set()
    for row in rows:
        timestamp = int(row['ts'])
        value = Decimal(row['value'])
        if (not 0 <= timestamp <= MAX_SIGNED_TIME or not value.is_finite()
                or not 0 <= value <= MAX_EXACT_COUNTER or value != value.to_integral_value()):
            raise ValueError('parsed RSS sample has invalid time or size')
        tracks.add((int(row['upid']), int(row['track_id'])))
        parsed.append((timestamp, int(value)))

    report = {'status': 'rss-window-rejected', 'raw_samples': len(raw), 'parsed_samples': len(parsed),
              'continuous_peak_verified': False, 'total_memory_verified': False}
    if not raw and not parsed:
        return dict(report, reason='no-target-rss-samples')
    if len(tracks) > 1 or len({timestamp for timestamp, _ in raw}) != len(raw):
        return dict(report, reason='ambiguous-target-rss-series')
    if sorted(raw) != parsed:
        return dict(report, reason='raw-parsed-rss-mismatch')
    return dict(report, status='raw-parsed-rss-consistent', first_sample_ns=parsed[0][0],
                last_sample_ns=parsed[-1][0], sampled_peak_bytes=max(value for _, value in parsed),
                max_sample_gap_ns=max((b[0] - a[0] for a, b in zip(parsed, parsed[1:])), default=None))


def frame_window_options(data):
    keys = ('workload', 'start_boottime_ns', 'end_boottime_ns', 'refresh_hz', 'trace_sha256')
    if not isinstance(data, dict) or not all(key in data for key in keys):
        raise ValueError('expected workload, start_boottime_ns, end_boottime_ns, refresh_hz and trace_sha256')
    start, end, hz = (data[key] for key in keys[1:4])
    if any(type(value) is not int for value in (start, end, hz)) or not 0 <= start < end <= MAX_SIGNED_TIME:
        raise ValueError('expected a nonempty signed BOOTTIME interval and an integer refresh rate')
    if hz not in (60, 120) or not isinstance(data['workload'], str) or not data['workload'].strip():
        raise ValueError('expected a named workload at 60 or 120 Hz')
    digest = data['trace_sha256']
    if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise ValueError('expected the lowercase SHA-256 of the reviewed raw trace')
    return {key: data[key] for key in keys}


def frame_duration_window(frame_audit, frame_rows, window, trace_bounds, trace_sha256):
    start, end = window['start_boottime_ns'], window['end_boottime_ns']
    interval = end - start
    report = {**window, 'status': 'frame-duration-window-rejected', 'interval_ns': interval,
              'five_minute_window': interval >= 300_000_000_000,
              'capture_profile': frame_audit.get('capture_profile', 'legacy-unspecified')}
    if window['trace_sha256'] != trace_sha256:
        return dict(report, reason='workload-window-trace-mismatch')
    if not trace_bounds[0] <= start < end <= trace_bounds[1]:
        return dict(report, reason='workload-window-outside-trace')
    if frame_audit['status'] != 'frame-window-consistent':
        return dict(report, reason='raw-frame-window-rejected')
    durations = sorted(int(row['dur']) for row in frame_rows if start <= int(row['ts']) < end)
    if not durations:
        return dict(report, reason='no-target-frames-in-workload-window')
    count = len(durations)
    exceeded = sum(duration * window['refresh_hz'] > 1_000_000_000 for duration in durations)
    return dict(report, status='frame-duration-summary-computed', frames=count,
                p50_ns=durations[(count * 50 + 99) // 100 - 1],
                p95_ns=durations[(count * 95 + 99) // 100 - 1], max_ns=durations[-1],
                over_budget_frames=exceeded, over_budget_fraction=exceeded/count)


def analyze(capture, pre, post, apk, processor, output, frame_window=None, *, emulator_preflight=False):
    trace = capture / 'interaction.pftrace'
    receipt = verify_capture(capture)
    digest = receipt['trace_sha256']
    session = verify(pre, post, apk, trace, emulator_preflight=emulator_preflight)
    if session['trace_sha256'] != digest:
        raise ValueError('trace digest changed between capture and session verification')
    check_capture_window(receipt, json.loads((pre/'snapshot.json').read_text(encoding='utf-8')),
                         json.loads((post/'snapshot.json').read_text(encoding='utf-8')))
    if session['serial'] != receipt['serial'] or session['fingerprint'] != receipt['fingerprint']:
        raise ValueError('trace and snapshots refer to different device identities')
    package = session['package']
    if package != receipt.get('package', PREVIEW_PACKAGE):
        raise ValueError('trace and snapshots refer to different NoteCore packages')
    pid = session['process_identity']['pid']
    if type(pid) is not int or pid <= 0:
        raise ValueError('invalid target PID')
    report = {'status': 'analysis-incomplete', 'trace_sha256': digest, 'session': session,
              'capture_receipt_sha256': sha(capture/'trace.json'), 'config_sha256': receipt['config_sha256'],
              'capture_profile': receipt.get('capture_profile', 'legacy-unspecified'),
              'full_capture_profile': receipt.get('capture_profile') == FULL,
              'emulator_preflight': emulator_preflight, 'm1_accepted': False,
              'analyzer_sha256': sha(Path(__file__)), 'processor_sha256': sha(processor)}
    output.mkdir(parents=True, exist_ok=False)

    def run(label, args):
        command = json.dumps([str(processor), *args], indent=2) + '\n'
        (output / (label + '.args.json')).write_bytes(command.encode('utf-8'))
        with (output/(label+'.stdout.txt')).open('wb') as stdout, (output/(label+'.stderr.txt')).open('wb') as stderr:
            result = subprocess.run([str(processor), *args], stdout=stdout, stderr=stderr, timeout=180)
        if result.returncode:
            raise ValueError(label + ' failed; original processor output retained')
        return (output/(label+'.stdout.txt')).read_text(encoding='utf-8')

    def query(label, sql, columns):
        (output / (label + '.sql')).write_bytes((sql + '\n').encode('utf-8'))
        data = run(label, ['query', '--no-progress', '--format', 'csv', str(trace), sql])
        reader = csv.DictReader(io.StringIO(data))
        if set(reader.fieldnames or []) != columns:
            raise ValueError('unexpected processor columns: ' + label)
        return list(reader)

    try:
        window = None
        if frame_window is not None:
            raw_window = frame_window.read_bytes()
            (output / 'frame-window.json').write_bytes(raw_window)
            window = frame_window_options(json.loads(raw_window))
        report['processor_version'] = run('version', ['--version']).strip()
        text = output/'trace.textproto'
        run('convert', ['convert', 'text', str(trace), str(text)])
        frame_sql = f"SELECT surface_frame_token,ts,dur FROM actual_frame_timeline_slice WHERE upid IN (SELECT upid FROM process WHERE pid={pid} AND name='{package}');"
        stats_sql = 'SELECT name,idx,value,severity,source FROM stats;'
        frame_rows = query('frames', frame_sql, {'surface_frame_token', 'ts', 'dur'})
        stats_rows = query('stats', stats_sql, {'name', 'idx', 'value', 'severity', 'source'})
        if not stats_rows:
            raise ValueError('missing processor health statistics')
        expected_signals = (trace_signals((capture/'config.pbtxt').read_text(encoding='utf-8'))
                            if 'capture_profile' in receipt else None)
        with text.open(encoding='utf-8') as stream:
            report.update(audit(stream, pid, frame_rows, stats_rows, expected_signals))
        if window is not None:
            bounds = query('trace-bounds', 'SELECT start_ts, end_ts FROM trace_bounds;', {'start_ts', 'end_ts'})
            if len(bounds) != 1:
                raise ValueError('expected exactly one trace time range')
            trace_bounds = (int(bounds[0]['start_ts']), int(bounds[0]['end_ts']))
            report['frame_duration'] = frame_duration_window(report, frame_rows, window, trace_bounds, digest)
        try:
            rss_rows = query('rss', rss_query(pid, package), {'upid', 'track_id', 'ts', 'value'})
            with text.open(encoding='utf-8') as stream:
                report['rss'] = audit_rss(stream, pid, rss_rows)
        except (OSError, ValueError, InvalidOperation, subprocess.TimeoutExpired) as error:
            report['rss'] = {'status': 'rss-window-rejected', 'reason': str(error),
                             'continuous_peak_verified': False, 'total_memory_verified': False}
        report['text_conversion_sha256'] = sha(text)
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
        report['error'] = str(error)
        raise
    finally:
        report['evidence_sha256'] = {p.name:sha(p) for p in output.iterdir() if p.is_file() and p.name!='verification.json'}
        verification = json.dumps(report, ensure_ascii=False, indent=2) + '\n'
        (output / 'verification.json').write_bytes(verification.encode('utf-8'))
    return report


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('capture','pre','post','apk','processor','output'):
        parser.add_argument('--'+name,type=Path,required=True)
    parser.add_argument('--frame-window', type=Path, help='Reviewed workload interval and refresh rate in JSON')
    parser.add_argument('--emulator-preflight', action='store_true', help='analyze recorded emulator controls')
    args=parser.parse_args()
    result=analyze(args.capture,args.pre,args.post,args.apk,args.processor,args.output,args.frame_window,
                   emulator_preflight=args.emulator_preflight)
    keys = ('status','capture_profile','full_capture_profile','window_rejection_reasons','app_frames',
            'complete_app_frames','rss','frame_duration','emulator_preflight','m1_accepted')
    print(json.dumps({k:result[k] for k in keys if k in result},indent=2))
    duration_status = result.get('frame_duration', {}).get('status')
    verified = result['status'] == 'frame-window-consistent' and duration_status != 'frame-duration-window-rejected'
    raise SystemExit(0 if verified else 2)
