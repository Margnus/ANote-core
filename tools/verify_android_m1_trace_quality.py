"""Adversarial raw/parsed FrameTimeline checks; synthetic traces are not performance evidence."""
import io
import json
from pathlib import Path
import tempfile
from textwrap import indent

from analyze_android_m1_trace import (
    MAX_SIGNED_TIME, audit, audit_rss, check_capture_window, frame_duration_window, frame_window_options,
    sha, trace_signals, verify_capture,
)
from capture_android_m1 import PREVIEW_PACKAGE
from capture_android_m1_trace import DIAGNOSTIC_NO_GFX, FULL, trace_config


def packet(kind, timestamp, cookie=1, pid=123, sequence=2, clock=6):
    content = f'      cookie: {cookie}\n'
    if kind != 'frame_end':
        content += f'      token: {cookie + 100}\n      pid: {pid}\n'
    return (f'packet {{\n  timestamp_clock_id: {clock}\n  timestamp: {timestamp}\n'
            '  [com.android.internal.FrameworksNativeTracePacket.frame_timeline_event] {\n'
            f'    {kind} {{\n{content}    }}\n  }}\n'
            f'  trusted_packet_sequence_id: {sequence}\n  trusted_pid: 7\n}}\n')


def rss_packet(timestamp, pid, kib):
    return (f'packet {{\n  timestamp: {timestamp}\n  process_stats {{\n    processes {{\n'
            f'      pid: {pid}\n      vm_rss_kb: {kib}\n'
            '    }\n  }\n}\n')


def stats_packet(**overrides):
    fields = dict(chunks_discarded=0, patches_discarded=0, invalid_packets=0, flushes_failed=0)
    fields.update(overrides)
    content = ''.join(f'    {name}: {value}\n' for name, value in fields.items())
    return 'packet {\n  trace_stats {\n' + content + '  }\n}\n'


def rss_checks():
    data = rss_packet(100, 123, 2) + rss_packet(150, 456, 9) + rss_packet(200, 123, 3)
    rows = [dict(upid='10', track_id='20', ts='100', value='2048.000000'),
            dict(upid='10', track_id='20', ts='200', value='3072.000000')]
    good = audit_rss(io.StringIO(data), 123, rows)
    assert good == {'status': 'raw-parsed-rss-consistent', 'raw_samples': 2, 'parsed_samples': 2,
                    'continuous_peak_verified': False, 'total_memory_verified': False,
                    'first_sample_ns': 100, 'last_sample_ns': 200, 'sampled_peak_bytes': 3072,
                    'max_sample_gap_ns': 100}
    assert audit_rss(io.StringIO(data), 999, [])['reason'] == 'no-target-rss-samples'
    assert audit_rss(io.StringIO(data), 123, rows[:1])['reason'] == 'raw-parsed-rss-mismatch'
    assert audit_rss(io.StringIO(data), 123, [rows[0], dict(rows[1], value='4096')])['reason'] == 'raw-parsed-rss-mismatch'
    assert audit_rss(io.StringIO(data), 123, [rows[0], dict(rows[1], ts='201')])['reason'] == 'raw-parsed-rss-mismatch'
    for field in ('upid', 'track_id'):
        extra = dict(rows[1], **{field: '30'})
        assert audit_rss(io.StringIO(data), 123, [rows[0], extra])['reason'] == 'ambiguous-target-rss-series'
    assert audit_rss(io.StringIO(data + rss_packet(200, 123, 3)), 123, rows)['reason'] == 'ambiguous-target-rss-series'
    for invalid in ('NaN', 'Infinity', '-1024', '2048.1'):
        try:
            audit_rss(io.StringIO(data), 123, [dict(rows[0], value=invalid), rows[1]])
        except ValueError:
            pass
        else:
            raise AssertionError(invalid)
    return ['rss-bound-to-raw-process-samples', 'rss-missing-and-altered-samples-refused',
            'rss-ambiguous-process-or-track-refused', 'rss-invalid-values-refused']


def duration_checks():
    start, end = 100_000_000, 300_100_000_000
    digest = 'a' * 64
    window = dict(workload='pen', start_boottime_ns=start, end_boottime_ns=end, refresh_hz=60,
                  trace_sha256=digest)
    assert frame_window_options(window) == window
    missing_digest = {key: value for key, value in window.items() if key != 'trace_sha256'}
    for invalid in (missing_digest, dict(window, workload=' '), dict(window, refresh_hz=90),
                    dict(window, refresh_hz=60.0), dict(window, start_boottime_ns=True),
                    dict(window, end_boottime_ns=start), dict(window, trace_sha256='a' * 63),
                    dict(window, trace_sha256='g' * 64), dict(window, trace_sha256=42)):
        try:
            frame_window_options(invalid)
        except ValueError:
            pass
        else:
            raise AssertionError(invalid)
    good = {'status': 'frame-window-consistent'}
    for hz, within, above in ((60, 16_666_666, 16_666_667), (120, 8_333_333, 8_333_334)):
        rows = [dict(ts=str(start-1), dur='100000000'), dict(ts=str(start), dur=str(within)),
                dict(ts=str(end-1), dur=str(above)), dict(ts=str(end), dur='100000000')]
        result = frame_duration_window(good, rows, dict(window, refresh_hz=hz), (0, end+1), digest)
        assert result['five_minute_window'] is True and result['frames'] == 2
        assert (result['p50_ns'], result['p95_ns'], result['max_ns']) == (within, above, above)
        assert result['over_budget_frames'] == 1 and result['over_budget_fraction'] == .5
    assert frame_duration_window(good, rows, window, (0, end-1), digest)['reason'] == 'workload-window-outside-trace'
    assert frame_duration_window(good, [], window, (0, end), digest)['reason'] == 'no-target-frames-in-workload-window'
    wrong_trace = frame_duration_window(good, rows, window, (0, end), 'b' * 64)
    assert wrong_trace['status'] == 'frame-duration-window-rejected'
    assert wrong_trace['reason'] == 'workload-window-trace-mismatch' and 'p95_ns' not in wrong_trace
    bad = frame_duration_window({'status': 'window-rejected'}, rows, window, (0, end), digest)
    assert bad['reason'] == 'raw-frame-window-rejected' and 'p95_ns' not in bad
    return ['duration-splits-exact-60-and-120-hz-periods', 'duration-binds-reviewed-start-and-end',
            'duration-refuses-an-invalid-raw-frame-window', 'duration-refuses-annotation-from-another-trace']


def checks():
    checked=[]
    start=packet('actual_surface_frame_start',100)
    end=packet('frame_end',120)
    row={'surface_frame_token':'101','ts':'100','dur':'20'}

    def run(name,text,rows,stats=(),rejected=None,append_clean_stats=True):
        result=audit(io.StringIO(text + (stats_packet() if append_clean_stats else '')),123,rows,stats)
        if rejected:
            assert result['status']=='window-rejected' and rejected in result['window_rejection_reasons'],result
        else:
            assert result['status']=='frame-window-consistent',result
        assert not result['performance_thresholds_verified'] and not result['m1_accepted']
        checked.append(name)
        return result

    run('complete-pair-matches-independent-parsed-row',start+end,[row])
    result=run('uint64-overflow-remains-exact-and-in-denominator',
               start+packet('frame_end',MAX_SIGNED_TIME+542603152304660),
               [dict(row,dur='-1')],rejected='incomplete-target-app-frames')
    assert result['invalid_app_frames'][0]['end']==MAX_SIGNED_TIME+542603152304660
    assert result['raw_parsed_projection_matches'] and result['app_frames']==1
    run('missing-end-refused',start,[dict(row,dur='-1')],rejected='incomplete-target-app-frames')
    run('end-before-start-refused',start+packet('frame_end',90),[dict(row,dur='-1')],rejected='incomplete-target-app-frames')
    run('parsed-row-cannot-hide-invalid-frame',start+packet('frame_end',MAX_SIGNED_TIME+1),[],rejected='raw-parsed-frame-mismatch')
    run('parsed-duration-change-refused',start+end,[dict(row,dur='21')],rejected='raw-parsed-frame-mismatch')
    run('cookie-is-scoped-to-producer-and-sequence',start+end+packet('actual_surface_frame_start',200,sequence=3)+packet('frame_end',230,sequence=3),
        [row,dict(row,ts='200',dur='30')])
    run('unsupported-clock-is-not-assumed-boottime',packet('actual_surface_frame_start',100,clock=3)+packet('frame_end',120,clock=3),
        [row],rejected='unsupported-clock')
    run('empty-target-population-refused',packet('actual_surface_frame_start',100,pid=456)+end,[],rejected='no-target-app-frames')
    unknown='packet {\n  ftrace_stats {\n    unknown_ftrace_events: "vendor/missing"\n  }\n}\n'
    result=run('missing-vendor-events-remain-visible',start+end+unknown,[row],rejected='ftrace-configuration-incomplete')
    assert result['unknown_ftrace_events']==['vendor/missing']
    run('discarded-chunks-block-admission-even-with-info-severity',start+end,[row],
        [{'name':'traced_chunks_discarded','value':'1','severity':'info'}],rejected='trace-health-blockers')
    run('global-timestamp-errors-not-silently-filtered',start+end,[row],
        [{'name':'trace_sorter_negative_timestamp_dropped','value':'1','severity':'error'}],rejected='trace-health-blockers')
    result=run('cumulative-service-counters-retain-order-without-window-attribution',
               start+stats_packet(chunks_discarded=6)+end+stats_packet(chunks_discarded=7),[row],
               [{'name':'traced_chunks_discarded','value':'7','severity':'info'}],
               rejected='trace-health-blockers',append_clean_stats=False)
    assert [s['chunks_discarded'] for s in result['service_stats_snapshots']]==[6,7]
    run('missing-raw-service-stats-refused',start+end,[row],
        [{'name':'traced_chunks_discarded','value':'0','severity':'info'}],
        rejected='missing-raw-service-stats',append_clean_stats=False)
    for field in ('chunks_discarded', 'patches_discarded', 'invalid_packets', 'flushes_failed'):
        result = run('raw-nonzero-' + field + '-blocks-even-with-clean-parsed-stats',
                     start+end+stats_packet(**{field: 1}),[row],
                     [{'name':'traced_chunks_discarded','value':'0','severity':'info'}],
                     rejected='raw-service-health-blockers')
        assert result['health_blockers'] == [] and result['service_stats_snapshots'][0][field] == 1
        window = dict(workload='pen', start_boottime_ns=100, end_boottime_ns=120, refresh_hz=60,
                      trace_sha256='a' * 64)
        summary = frame_duration_window(result, [row], window, (100, 120), window['trace_sha256'])
        assert summary['reason'] == 'raw-frame-window-rejected' and 'p95_ns' not in summary
    for name,text in [('duplicate-end',start+end+end),('truncated',start+end[:-3]),('empty',''),
                      ('inexact-timestamp',start.replace('timestamp: 100','timestamp: 100.0')+end)]:
        try:audit(io.StringIO(text),123,[row],[])
        except ValueError:checked.append(name+'-refused')
        else:raise AssertionError(name)
    values=['2026-11-28T08:00:00+00:00','2026-11-28T08:00:01+00:00',
            '2026-11-28T08:00:06+00:00','2026-11-28T08:00:07+00:00']
    def window(v):
        check_capture_window({'started_utc':v[1],'finished_utc':v[2]},
                             {'finished_utc':v[0]},{'started_utc':v[3]})
    window(values)
    for invalid in ([values[1],values[0],values[2],values[3]], [values[0],values[1],values[3],values[2]],
                    [v.replace('+00:00','') for v in values]):
        try:window(invalid)
        except ValueError:pass
        else:raise AssertionError(invalid)
    checked.append('trace-must-be-inside-snapshot-window-with-timezones')
    with tempfile.TemporaryDirectory() as temporary:
        root=Path(temporary)
        (root/'interaction.pftrace').write_bytes(b'raw-trace\x00\xff')
        (root/'config.pbtxt').write_text('duration_ms: 5000\n',encoding='utf-8')
        digest=sha(root/'interaction.pftrace')
        receipt={'schema':1,'status':'trace-file-collected','trace_sha256':digest,
                 'trace_bytes':11,'config_sha256':sha(root/'config.pbtxt'),
                 'fingerprint':'device-build','remote_path':'/remote/unique.pftrace','artifacts':{}}
        for label in ('state','fingerprint-before','record','remote-sha256-before',
                      'pull','remote-sha256-after','fingerprint-after','cleanup'):
            value=('device-build' if label.startswith('fingerprint') else
                   digest+'  /remote/unique.pftrace' if label.startswith('remote-sha256') else '')
            for suffix in ('.stdout.txt','.stderr.txt'):
                (root/(label+suffix)).write_text(value if suffix=='.stdout.txt' else '',encoding='utf-8')
            receipt['artifacts'][label]={'returncode':0,'sha256':sha(root/(label+'.stdout.txt')),
                                        'stderr_sha256':sha(root/(label+'.stderr.txt'))}
        # Cleanup failure does not invalidate verified local retention.
        receipt['artifacts']['cleanup']['returncode']=1
        (root/'trace.json').write_text(json.dumps(receipt),encoding='utf-8')
        verify_capture(root)
        checked.append('capture-binding-allows-recorded-cleanup-failure')
        for filename in ('config.pbtxt','interaction.pftrace','record.stderr.txt','remote-sha256-after.stdout.txt'):
            path=root/filename
            original=path.read_bytes();path.write_bytes(original+b'changed')
            try:verify_capture(root)
            except ValueError:checked.append(filename+'-tamper-refused')
            else:raise AssertionError(filename)
            finally:path.write_bytes(original)
        del receipt['artifacts']['record']
        (root/'trace.json').write_text(json.dumps(receipt),encoding='utf-8')
        try:verify_capture(root)
        except ValueError:checked.append('missing-capture-command-refused')
        else:raise AssertionError('missing record')
    full = trace_config(5, PREVIEW_PACKAGE, FULL).decode()
    diagnostic = trace_config(5, PREVIEW_PACKAGE, DIAGNOSTIC_NO_GFX).decode()
    assert diagnostic == full.replace('      atrace_categories: "gfx"\n', '')
    config_packet = 'packet {\n  trace_config {\n' + indent(diagnostic, '    ') + '  }\n}\n'
    embedding_pass = audit(io.StringIO(config_packet + start + end + stats_packet()), 123, [row], [], trace_signals(diagnostic))
    assert embedding_pass['status'] == 'frame-window-consistent' and embedding_pass['raw_trace_config_matches']
    for stream, expected in ((start + end, full), (config_packet + start + end, full),
                             (config_packet * 2 + start + end, diagnostic)):
        embedding_fail = audit(io.StringIO(stream), 123, [row], [], trace_signals(expected))
        assert 'raw-trace-config-mismatch' in embedding_fail['window_rejection_reasons']
    checked.append('embedded-trace-config-prevents-relabeled-diagnostics')
    return {'status':'passed','checks':checked + rss_checks() + duration_checks(),
            'scope':'Synthetic admission checks only','m1_accepted':False}


if __name__=='__main__':
    print(json.dumps(checks(),indent=2))
