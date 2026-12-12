"""Shared fixture and assertions for the independent mobile system SQLite probes."""
from hashlib import sha256
import json

from sqlite_checkpoint_fixture import OPERATION_MANIFEST_SCHEMA, SCHEMA as CHECKPOINT_SCHEMA, manifest_digest
from sqlite_s2_segments import CHUNK_BYTES, SCHEMA as SEGMENTS, fingerprint
from verify_sqlite_s2_checkpoint import ROOT

PIN = ROOT / 'reports/c1-s2-segmented-checkpoint-20261202/verification.json'
SCHEMA = (*CHECKPOINT_SCHEMA, OPERATION_MANIFEST_SCHEMA)


def pinned_bodies(folder):
    expected = json.loads(PIN.read_text(encoding='utf-8'))['bodies']
    for label, body in expected.items():
        length, digest = fingerprint(folder / f's2-{label}.bin')
        assert (length, digest.hex()) == (body['bytes'], body['sha256'])
        assert (length + CHUNK_BYTES - 1) // CHUNK_BYTES == body['segments']
    return expected


def exercise_changed_resources(probe):
    lines = probe('verify-historical-resources', ';'.join((*SCHEMA, SEGMENTS))).splitlines()
    prefix = 'HISTORICAL_RESOURCES '
    marker, = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    healthy, conflict, damaged, missing, substituted, restored, head, operations, references, checksum, manifest = marker.split()
    assert (healthy, conflict, damaged, missing, substituted, restored) == (
        'REPLAYED', 'OPERATION_CONFLICT', 'REPAIR_REQUIRED', 'REPAIR_REQUIRED', 'REPAIR_REQUIRED', 'REPLAYED')
    assert (head, operations, references) == ('2', '2', '2')
    assert checksum == sha256(b'checkpoint with replacement image').hexdigest()
    asset = b'replacement image in revision two'
    assert manifest == manifest_digest([(sha256(asset).hexdigest(), len(asset))]).hex()
    return {'healthy': healthy, 'different_manifest': conflict, 'damaged_current_resource': damaged,
            'missing_current_reference': missing, 'substituted_current_reference': substituted,
            'restored_current_resource': restored, 'head_revision': int(head),
            'operation_rows': int(operations), 'resource_reference_rows': int(references),
            'head_sha256': checksum, 'head_manifest_sha256': manifest}


def exercise(probe, expected):
    hashes = {label: body['sha256'] for label, body in expected.items()}

    def reopen(revision):
        checksum = hashes['before' if revision == 1 else 'after']
        assert probe('verify', str(revision), checksum) == f'VERIFIED {revision}'

    def write(revision, phase, outcome):
        checksum = hashes['before' if revision == 1 else 'after']
        codes = (137,) if phase != 'none' else (0,)
        assert probe('write', str(revision), checksum, phase, hashes['before'], codes=codes) == outcome

    sqlite = probe('init', ';'.join((*SCHEMA, SEGMENTS)))
    assert sqlite.startswith('SQLITE ')
    write(1, 'first-segment', 'CUT first-segment')
    reopen(0)
    write(1, 'none', 'COMMITTED')
    reopen(1)
    for phase in ('first-segment', 'before-commit'):
        write(2, phase, 'CUT ' + phase)
        reopen(1)
    write(2, 'after-commit', 'CUT after-commit')
    reopen(2)
    write(2, 'none', 'REPLAYED')
    reopen(2)
    write(1, 'none', 'REPLAYED')
    reopen(2)
    assert probe('write', '1', hashes['after'], 'none', hashes['before']) == 'REJECTED operation conflict'
    reopen(2)
    probe('oversize')
    assert probe('verify-oversize') == 'REJECTED oversized segment 1'
    return {
        'status': 'passed',
        'sqlite': sqlite.removeprefix('SQLITE '),
        'write_connection': {'journal_mode': 'wal', 'synchronous': 'FULL'},
        'segment_bytes': CHUNK_BYTES,
        'bodies': expected,
        'resources': 16,
        'cuts': {'initial_first_segment': 'empty', 'replacement_first_segment': 1,
                 'replacement_before_commit': 1, 'replacement_after_commit': 2},
        'retry_after_commit': {'result': 'REPLAYED', 'operation_rows': 2, 'resource_reference_rows': 32},
        'historical_retry': {'result': 'REPLAYED', 'operation_revision': 1, 'head_revision': 2,
                             'mismatched_descriptor': 'REJECTED operation conflict', 'operation_rows': 2,
                             'resource_reference_rows': 32, 'head_sha256': hashes['after']},
        'oversized_row': {'bytes': 3 * 1024 * 1024, 'result': 'rejected at segment 1'},
    }
