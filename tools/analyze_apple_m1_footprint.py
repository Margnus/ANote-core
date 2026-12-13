"""Re-export sampled physical footprint from a verified iPad Instruments capture."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

from capture_apple_m1 import capture_artifacts, sha256
from verify_apple_m1_session import verify

SCHEMA = 'sysmon-process'
XPATH = f"/trace-toc/run[@number='1']/data/table[@schema='{SCHEMA}']"
FIELDS = {'time': 'start-time', 'process': 'process', 'recently-died': 'boolean',
          'memory-physical-footprint': 'size-in-bytes', 'pid': 'pid'}


def footprint_samples(xml, pid):
    root = ET.parse(xml).getroot()
    tables = root.findall('node')
    if root.tag != 'trace-query-result' or len(tables) != 1:
        raise ValueError('expected one Instruments query result table')
    table, = tables
    schema = table.findall('schema')
    if len(schema) != 1 or schema[0].get('name') != SCHEMA:
        raise ValueError('expected the raw sysmon-process table')
    columns = [(col.findtext('mnemonic'), col.findtext('engineering-type')) for col in schema[0].findall('col')]
    positions = {}
    for field, kind in FIELDS.items():
        matches = [i for i, (mnemonic, _) in enumerate(columns) if mnemonic == field]
        if len(matches) != 1 or columns[matches[0]][1] != kind:
            raise ValueError(f'missing, repeated, or unrecognized column: {field}')
        positions[field] = matches[0]

    definitions = {}
    for row in table.findall('row'):
        for value in row.iter():
            key = value.get('id')
            if key is not None:
                if not key or key in definitions or 'ref' in value.attrib:
                    raise ValueError('invalid Instruments value definition')
                definitions[key] = value

    def resolve(value, kind):
        if value.tag != kind:
            raise ValueError(f'expected an Instruments {kind} value')
        reference = value.get('ref')
        if reference is None:
            return value
        target = definitions.get(reference)
        if len(value) or (value.text or '').strip() or target is None or target.tag != kind:
            raise ValueError(f'invalid Instruments {kind} reference')
        return target

    samples = []
    process = None
    for row in table.findall('row'):
        if len(row) != len(columns):
            raise ValueError('Instruments row does not match its columns')
        values = {name: resolve(row[positions[name]], kind) for name, kind in FIELDS.items()}
        identity = values['process']
        nested_pid = identity.findall('pid')
        if (values['pid'].text != str(pid) or len(nested_pid) != 1
                or resolve(nested_pid[0], 'pid').text != str(pid)
                or values['recently-died'].text != '0'
                or (process is not None and identity is not process)):
            raise ValueError('memory samples do not belong to one live target process')
        process = identity
        timestamp = int(values['time'].text or '-1')
        footprint = int(values['memory-physical-footprint'].text or '-1')
        if timestamp < 0 or footprint <= 0 or (samples and timestamp <= samples[-1][0]):
            raise ValueError('memory sample values or time order are invalid')
        samples.append((timestamp, footprint))
    if len(samples) < 2:
        raise ValueError('expected at least two physical footprint samples')
    return samples


def summarize_samples(samples):
    footprints = sorted(footprint for _, footprint in samples)
    gaps = [right[0] - left[0] for left, right in zip(samples, samples[1:])]
    return {'samples': len(samples), 'first_ns': samples[0][0], 'last_ns': samples[-1][0],
            'max_sample_gap_ns': max(gaps), 'p95_bytes': footprints[(95 * len(footprints) + 99) // 100 - 1],
            'max_sample_bytes': footprints[-1]}


def sampled_footprint(xml, pid):
    return summarize_samples(footprint_samples(xml, pid))


def summarize_window(samples, annotation, capture_sha):
    if not isinstance(annotation, dict) or annotation.get('capture_sha256') != capture_sha:
        raise ValueError('workload window does not match the capture receipt')
    workload = annotation.get('workload')
    start, end = annotation.get('start_ns'), annotation.get('end_ns')
    if (not isinstance(workload, str) or not workload.strip() or type(start) is not int
            or type(end) is not int or not 0 <= start < end):
        raise ValueError('expected a named workload and increasing trace-relative nanoseconds')
    if not samples[0][0] <= start < end <= samples[-1][0]:
        raise ValueError('workload window is not bracketed by footprint samples')
    selected = [row for row in samples if start <= row[0] <= end]
    if len(selected) < 2:
        raise ValueError('expected at least two footprint samples inside the workload window')
    metrics = summarize_samples(selected)
    return {'workload': workload, 'start_ns': start, 'end_ns': end, **metrics,
            'start_to_first_sample_ns': metrics['first_ns'] - start,
            'last_sample_to_end_ns': end - metrics['last_ns']}


def analyze(capture, ipa, xml_output, *, window=None):
    capture = capture.resolve(strict=True)
    if xml_output.resolve().is_relative_to(capture):
        raise ValueError('write the derived XML outside the capture directory')
    provenance = verify(capture, ipa, replay_toc=True)
    if not provenance['trace_target_verified']:
        raise ValueError('a capture with verified iPad, process and install identity is required')
    toc = ET.parse(capture / 'trace-toc.stdout').getroot()
    tables = toc.findall(f"./run[@number='1']/data/table[@schema='{SCHEMA}']")
    if len(tables) != 1 or tables[0].get('target-pid') != 'SINGLE':
        raise ValueError('capture lacks a unique single-target sysmon-process table')
    receipt = capture / 'capture.json'
    data = json.loads(receipt.read_bytes())
    pid = data['pid']
    with xml_output.open('xb') as output:
        subprocess.run(['xcrun', 'xctrace', 'export', '--input', str(capture / 'recording.trace'),
                        '--xpath', XPATH], stdout=output, check=True, timeout=120)
    samples = footprint_samples(xml_output, pid)
    metrics = summarize_samples(samples)
    if window is not None:
        raw = window.read_bytes()
        metrics['workload_window'] = summarize_window(samples, json.loads(raw), provenance['capture_sha256'])
        metrics['workload_annotation_sha256'] = hashlib.sha256(raw).hexdigest()
    if sha256(receipt) != provenance['capture_sha256'] or capture_artifacts(capture) != data['artifact_sha256']:
        raise ValueError('capture changed during memory export')
    return {'status': 'sampled-footprint-verified', 'pid': pid, 'source_table': SCHEMA,
            'capture_sha256': provenance['capture_sha256'], 'ipa_sha256': provenance['ipa_sha256'],
            'trace_hardware_udid_verified': provenance['trace_hardware_udid_verified'],
            'raw_xml_sha256': sha256(xml_output), **metrics,
            'scope': 'Sampled physical footprint for the attached process across the exported trace.',
            'continuous_peak_verified': False, 'm1_accepted': False}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--capture', type=Path, required=True)
    parser.add_argument('--ipa', type=Path, required=True)
    parser.add_argument('--xml-output', type=Path, required=True)
    parser.add_argument('--window', type=Path, help='summarize a capture-bound workload interval in trace-relative ns')
    args = parser.parse_args()
    try:
        print(json.dumps(analyze(args.capture, args.ipa, args.xml_output, window=args.window), indent=2))
    except (OSError, KeyError, TypeError, ValueError, ET.ParseError, subprocess.SubprocessError) as error:
        parser.exit(1, f'{error}\n')
