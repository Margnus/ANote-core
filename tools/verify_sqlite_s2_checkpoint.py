"""Run a full mixed S2 authority checkpoint through the isolated DEV-041 transaction."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import errno
from hashlib import sha256
import json
import os
from pathlib import Path
import signal
import sqlite3
import struct
import subprocess
import sys
import tempfile
from threading import Event, get_ident
from unittest.mock import patch

from sqlite_checkpoint_fixture import (
    HOST_SEGMENTED_SCHEMA_VERSION, Rejected, commit, digest, manifest_digest, matches_resource, open_store, read_head,
)
from sqlite_s2_segments import CHUNK_BYTES, MAX_BODY_BYTES, InvalidSegments, SegmentedCheckpoint, fingerprint, verify_segments

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'build'
INK = ROOT / '.generated-fixtures/scale/S2-ink-dense-page.bin'
ASSETS = ROOT / 'fixtures/image-orientation'
DOC = 's2-mixed-budget'
LABELS = {'before': 1, 'after': 2}
CUT_SIGNAL = signal.SIGTERM if os.name == 'nt' else signal.SIGKILL


def assets():
    entries = json.loads((ASSETS / 'manifest.json').read_text(encoding='utf-8'))['cases']
    result = {}
    for entry in entries:
        body = (ASSETS / entry['file']).read_bytes()
        key = sha256(body).hexdigest()
        assert key == entry['sha256']
        result[key] = (body, entry)
    return result


def inspect_body(path, revision, sources):
    """Independent streaming reader compares every point word with the pinned ink fixture."""
    with path.open('rb') as body, INK.open('rb') as ink:
        def fields(fmt):
            return struct.unpack('>' + fmt, body.read(struct.calcsize('>' + fmt)))

        def text():
            length, = fields('I')
            assert length <= 4096
            value = body.read(length)
            assert len(value) == length
            return value.decode('utf-8')

        style = struct.pack('>diBB', 16.0, -16777216, 0, 0)
        assert body.read(8) == b'NCS2BIN1' and text() == DOC and fields('q') == (revision,)
        assert text() == 'S2 with images and text' and fields('I') == (1,)
        assert text() == 's2-page' and text() == 'ink'
        assert fields('dd') == (595.0, 2400.0) and text() == 'BLANK' and fields('q') == (revision,)
        assert ink.read(16) == b'NCSCALE1' + struct.pack('<II', 10000, 100)
        assert fields('I') == (10100,)
        points = 'ddfq' * 100
        refs = set()
        moved = 0
        for index in range(10000):
            assert fields('B') == (1,) and text() == f's2-{index}' and text() == 'ink'
            epoch, = fields('q')
            transform = fields('6d')
            assert epoch in (1, 2) and (revision == 2 or epoch == 1)
            assert transform == (1.0, 0.0, 0.0, 1.0, *((32.0, 8.0) if epoch == 2 else (0.0, 0.0)))
            moved += epoch == 2
            assert text() == 'MONOLINE'
            assert fields('IdI') == (1, 4.0, 0xff395284)
            assert fields('I') == (100,)
            assert body.read(2800) == struct.pack('>' + points, *struct.unpack('<' + points, ink.read(2800)))
            if (index + 1) % 100:
                continue
            mixed = index // 100
            assert fields('B') == ((3 if mixed % 2 else 2),)
            assert text() == f'mixed-{mixed}' and text() == 'ink' and fields('q') == (1,)
            transform = fields('6d')
            if mixed % 2:
                assert transform == (1.0, 0.0, 0.0, 1.0, 15.0 + mixed % 4 * 11, mixed * 20.0)
                label = text()
                assert label == f'课堂记录 {mixed} · 骨直令 📓' and fields('dd') == (105.0, 26.0)
                assert body.read(len(style)) == style
                assert fields('III') == (1, 0, len(label.encode('utf-16-le')) // 2)
                assert body.read(len(style)) == style
            else:
                key = text()
                image, entry = sources[key]
                refs.add(key)
                assert fields('q') == (len(image),) and text() == entry['format'].upper()
                assert fields('III') == (*entry['raw_size'], entry['orientation'])
        assert not body.read(1) and not ink.read(1)
        assert moved == (1040 if revision == 2 else 0) and refs == set(sources)


def worker(folder, name, operation, cut):
    if folder.parent != BUILD.resolve() or not folder.name.startswith('dev041-s2-'):
        raise ValueError('Invalid isolated directory')
    if (folder / '.fixture-scope').read_text(encoding='utf-8') != DOC:
        raise ValueError('Invalid isolated fixture')
    revision = LABELS[name]
    checkpoint = SegmentedCheckpoint.from_file(DOC, revision, folder / f's2-{name}.bin')

    def phase(point):
        if cut == point:
            print(json.dumps({'cut': point}), flush=True)
            os.kill(os.getpid(), CUT_SIGNAL)

    try:
        with open_store(folder, segmented=True) as db:
            receipt = commit(db, operation, revision - 1 if revision > 1 else None, checkpoint,
                             resources=tuple(body for body, _ in assets().values()), folder=folder, phase=phase)
        result = {'status': receipt.status, 'revision': receipt.revision}
    except Rejected as error:
        result = {'status': str(error)}
    print(json.dumps(result), flush=True)


def verify_historical_resource_replay(folder):
    """The isolated storage adapter accepts opaque checkpoint bodies with resource manifests."""
    folder.mkdir()
    old_asset = b'first revision image'
    new_asset = b'replacement image in revision two'
    new_checkpoint_path = folder / 'replacement.bin'
    old_checkpoint_path = folder / 'original.bin'
    old_checkpoint_path.write_bytes(b'checkpoint with first revision image')
    new_checkpoint_path.write_bytes(b'checkpoint with replacement image')
    old = SegmentedCheckpoint.from_file(DOC, 1, old_checkpoint_path)
    new = SegmentedCheckpoint.from_file(DOC, 2, new_checkpoint_path)
    current_asset = folder / 'resources' / digest(new_asset).hex()

    with open_store(folder, initialize=True, segmented=True) as db:
        assert commit(db, 'first', None, old, resources=(old_asset,), folder=folder).status == 'COMMITTED'
        assert commit(db, 'second', 1, new, resources=(new_asset,), folder=folder).status == 'COMMITTED'

    def replay(db):
        return commit(db, 'first', None, old, resources=(old_asset,), folder=folder)

    damaged = bytes(len(new_asset))
    outcomes = {}
    with open_store(folder, segmented=True) as db:
        assert replay(db).status == 'REPLAYED'
        current_asset.write_bytes(damaged)
        try:
            replay(db)
        except Rejected as failure:
            outcomes['damaged_current_resource'] = str(failure)
            assert str(failure) == 'REPAIR_REQUIRED'
        else:
            raise AssertionError('Historical replay accepted a damaged current resource')

        assert current_asset.read_bytes() == damaged
        head = read_head(db, DOC, segmented=True)
        assert head[0] == 2 and head[1] == new.canonical
        assert verify_segments(db, DOC, head[1]) == new_checkpoint_path.stat().st_size
        assert db.execute('SELECT count(*) FROM operation').fetchone() == (2,)
        assert db.execute('SELECT count(*) FROM operation_resource').fetchone() == (2,)
        assert db.execute('SELECT count(*) FROM import_task').fetchone() == (0,)
        current_asset.write_bytes(new_asset)
        old_key, new_key = (digest(asset).hex() for asset in (old_asset, new_asset))
        for condition, substitute in (('missing_current_reference', None), ('substituted_current_reference', old_key)):
            db.execute("DELETE FROM operation_resource WHERE operation_id='second'")
            if substitute is not None:
                db.execute("INSERT INTO operation_resource VALUES ('second',?)", (substitute,))
            try:
                replay(db)
            except Rejected as failure:
                assert str(failure) == 'REPAIR_REQUIRED'
                outcomes[condition] = str(failure)
            else:
                raise AssertionError(f'Historical replay accepted {condition}')
            refs = db.execute("SELECT sha256 FROM operation_resource WHERE operation_id='second'").fetchall()
            assert refs == ([] if substitute is None else [(substitute,)])
            assert read_head(db, DOC, segmented=True) == head
            assert current_asset.read_bytes() == new_asset
        db.execute("UPDATE operation_resource SET sha256=? WHERE operation_id='second'", (new_key,))
        receipt = replay(db)
        assert receipt.status == 'REPLAYED' and receipt.revision == 1
        assert read_head(db, DOC, segmented=True) == head
        outcomes['restored_current_resource'] = receipt.status
    return {**outcomes, 'head_revision': 2, 'operation_rows': 2, 'resource_reference_rows': 2}


def verify_replacement_preserves_damaged_base(folder):
    folder.mkdir()
    before, after = (folder / f'{name}.bin' for name in ('before', 'after'))
    before.write_bytes(b'first checkpoint')
    after.write_bytes(b'replacement checkpoint')
    old = SegmentedCheckpoint.from_file(DOC, 1, before)
    new = SegmentedCheckpoint.from_file(DOC, 2, after)
    original, replacement = b'first revision resource', b'different resource for revision two'
    old_key, new_key = (digest(asset).hex() for asset in (original, replacement))
    old_asset, new_asset = (folder / 'resources' / key for key in (old_key, new_key))
    damaged = bytes(len(original))

    with open_store(folder, initialize=True, segmented=True) as db:
        assert commit(db, 'first', None, old, resources=(original,), folder=folder).status == 'COMMITTED'
        base = read_head(db, DOC, segmented=True)

    def assert_refused(resources, *, pending, **options):
        with open_store(folder, segmented=True) as db:
            try:
                commit(db, 'second', 1, new, resources=resources, folder=folder, **options)
            except Rejected as error:
                assert str(error) == 'REPAIR_REQUIRED'
            else:
                raise AssertionError('Replacement consumed a base revision with a damaged original')
            assert old_asset.read_bytes() == damaged
            assert read_head(db, DOC, segmented=True) == base
            assert verify_segments(db, DOC, base[1]) == before.stat().st_size
            assert db.execute('SELECT id FROM operation').fetchall() == [('first',)]
            assert db.execute('SELECT operation_id FROM operation_manifest').fetchall() == [('first',)]
            assert db.execute('SELECT operation_id,sha256 FROM operation_resource').fetchall() == [('first', old_key)]
            holds = db.execute('SELECT operation_id,sha256,size FROM import_task_resource').fetchall()
            assert holds == ([('second', new_key, len(replacement))] if pending else [])
            assert db.execute('SELECT operation_id FROM import_task').fetchall() == ([('second',)] if pending else [])

    old_asset.write_bytes(damaged)
    assert_refused((), pending=False)
    assert_refused((replacement,), pending=False)
    assert not new_asset.exists()
    old_asset.write_bytes(original)

    def damage_after_publication(phase):
        assert phase == 'resource-published'
        assert new_asset.read_bytes() == replacement
        old_asset.write_bytes(damaged)

    assert_refused((replacement,), pending=True, phase=damage_after_publication)
    assert new_asset.read_bytes() == replacement
    old_asset.write_bytes(original)
    with open_store(folder, segmented=True) as db:
        receipt = commit(db, 'second', 1, new, resources=(replacement,), folder=folder)
        assert receipt.status == 'COMMITTED' and receipt.revision == 2
        assert db.execute('SELECT count(*) FROM import_task').fetchone() == (0,)
        assert read_head(db, DOC, segmented=True)[0] == 2
        assert commit(db, 'second', 1, new, resources=(replacement,), folder=folder).status == 'REPLAYED'
    return {'replacement_without_resources': 'REPAIR_REQUIRED',
            'replacement_before_reservation': 'REPAIR_REQUIRED',
            'replacement_after_publication': 'REPAIR_REQUIRED',
            'after_repair': 'COMMITTED', 'retry': 'REPLAYED', 'head_revision': 2}


def verify_resource_sync_failures(parent):
    parent.mkdir()
    observations = {}
    directories = ['resources', 'store'] if os.name == 'posix' else []
    for failure in ['file', *directories]:
        folder = parent / failure
        folder.mkdir()
        first = folder / 'first.bin'
        second = folder / 'second.bin'
        first.write_bytes(b'previous committed body')
        second.write_bytes(b'new complete body')
        prior = SegmentedCheckpoint.from_file(DOC, 1, first)
        replacement = SegmentedCheckpoint.from_file(DOC, 2, second)
        old_asset, new_asset = b'old complete original', b'new complete original'
        old_key, new_key = (digest(payload).hex() for payload in (old_asset, new_asset))

        with open_store(folder, initialize=True, segmented=True) as db:
            assert commit(db, 'prior', None, prior, resources=(old_asset,), folder=folder).status == 'COMMITTED'
            initial = read_head(db, DOC, segmented=True)
        resource = folder / 'resources' / new_key
        directory_ids = {(folder / 'resources').stat().st_ino: 'resources', folder.stat().st_ino: 'store'}
        real_sync = os.fsync
        calls = []

        def observe(fd, *, fail_at=None):
            location = directory_ids.get(os.fstat(fd).st_ino, 'file')
            calls.append(location)
            if location != 'file':
                assert resource.read_bytes() == new_asset
            if location == fail_at:
                raise OSError(errno.EIO, 'injected resource fsync failure')
            real_sync(fd)

        status = 'STAGING_FAILED' if failure == 'file' else 'RESOURCE_DIRECTORY_SYNC_FAILED'
        with open_store(folder, segmented=True) as db, patch(
                'sqlite_checkpoint_fixture.os.fsync', side_effect=lambda fd: observe(fd, fail_at=failure)):
            try:
                commit(db, 'next', 1, replacement, resources=(new_asset,), folder=folder)
            except Rejected as error:
                assert str(error) == status
            else:
                raise AssertionError('SQLite acknowledged an unsynchronized resource')

        sync_order = ['file', *directories]
        assert calls == sync_order[:sync_order.index(failure) + 1]
        assert not list((folder / 'staging').iterdir())
        if failure == 'file':
            assert not resource.exists()
            published_inode = None
        else:
            assert matches_resource(resource, new_key, len(new_asset))
            published_inode = resource.stat().st_ino
        assert matches_resource(folder / 'resources' / old_key, old_key, len(old_asset))

        with open_store(folder, segmented=True) as db:
            assert read_head(db, DOC, segmented=True) == initial
            assert db.execute('SELECT id FROM operation').fetchall() == [('prior',)]
            assert db.execute('SELECT operation_id,sha256 FROM operation_resource').fetchall() == [('prior', old_key)]
            assert db.execute('SELECT operation_id,sha256 FROM import_task_resource').fetchall() == [('next', new_key)]
            calls.clear()
            with patch('sqlite_checkpoint_fixture.os.fsync', side_effect=observe):
                receipt = commit(db, 'next', 1, replacement, resources=(new_asset,), folder=folder)
            assert receipt.status == 'COMMITTED' and receipt.revision == 2
            assert matches_resource(resource, new_key, len(new_asset))
            assert not list((folder / 'staging').iterdir())
            if published_inode is None:
                assert calls == sync_order
            else:
                assert resource.stat().st_ino == published_inode and calls == directories
            assert db.execute('SELECT count(*) FROM import_task').fetchone() == (0,)
            assert commit(db, 'next', 1, replacement, resources=(new_asset,), folder=folder).status == 'REPLAYED'
        observations[failure] = {'status': status, 'head_preserved': True, 'pending_reference_preserved': True,
                                 'private_stage_removed': True, 'published_before_retry': published_inode is not None,
                                 'retry_sync_order': calls}
        if published_inode is not None:
            observations[failure]['retry_reused_inode'] = True
    return {'status': 'passed', 'observations': observations}


def verify_concurrent_retry(folder, before, after, original, attachment):
    folder.mkdir()
    old_key, new_key = (digest(payload).hex() for payload in (original, attachment))
    target = folder / 'resources' / new_key
    with open_store(folder, initialize=True, segmented=True) as db:
        assert commit(db, 'prior', None, before, resources=(original,), folder=folder).status == 'COMMITTED'
        initial = read_head(db, DOC, segmented=True)
    parked, resume = Event(), Event()
    owner = get_ident()
    real_link = os.link
    collisions = []

    def link(stage, destination):
        retrying = get_ident() != owner and destination == target
        if retrying:
            parked.set()
            assert resume.wait(30), 'competing writer did not finish'
        try:
            return real_link(stage, destination)
        except FileExistsError:
            if retrying:
                collisions.append(destination.name)
            raise

    def first_attempt():
        with open_store(folder, segmented=True) as db:
            return commit(db, 'next', 1, after, resources=(attachment,), folder=folder)

    refused = {}
    with ThreadPoolExecutor(max_workers=1) as pool, patch('sqlite_checkpoint_fixture.os.link', side_effect=link):
        future = pool.submit(first_attempt)
        try:
            assert parked.wait(15), 'first writer did not reach resource publication'
            assert not target.exists()
            with open_store(folder, segmented=True) as db:
                assert read_head(db, DOC, segmented=True) == initial
                assert db.execute('SELECT operation_id,sha256 FROM import_task_resource').fetchall() == [
                    ('next', new_key)]
                for operation, payload, status in (
                    ('next', b'different manifest', 'OPERATION_CONFLICT'),
                    ('other', attachment, 'DOCUMENT_RESERVED'),
                ):
                    try:
                        commit(db, operation, 1, after, resources=(payload,), folder=folder)
                    except Rejected as error:
                        assert str(error) == status
                        refused[operation] = status
                    else:
                        raise AssertionError(f'published a conflicting operation {operation}')
                accepted = commit(db, 'next', 1, after, resources=(attachment,), folder=folder)
                assert accepted.status == 'COMMITTED' and accepted.revision == 2
                published_inode = target.stat().st_ino
        finally:
            resume.set()
        replay = future.result(timeout=30)
    assert replay.status == 'REPLAYED' and replay.revision == 2
    assert collisions == [new_key] and target.stat().st_ino == published_inode
    assert target.read_bytes() == attachment and (target.parent / old_key).read_bytes() == original
    assert {path.name for path in target.parent.iterdir()} == {old_key, new_key}
    assert not any((folder / 'staging').iterdir())
    with open_store(folder, segmented=True) as db:
        head = read_head(db, DOC, segmented=True)
        assert head == (2, after.canonical, digest(after.canonical))
        assert verify_segments(db, DOC, head[1]) == 29_086_022
        assert db.execute('SELECT ordinal FROM checkpoint_segment ORDER BY ordinal').fetchall() == [
            (ordinal,) for ordinal in range(111)]
        assert db.execute('SELECT id FROM operation ORDER BY id').fetchall() == [('next',), ('prior',)]
        assert db.execute('SELECT operation_id,sha256 FROM operation_resource ORDER BY operation_id').fetchall() == [
            ('next', new_key), ('prior', old_key)]
        assert db.execute('SELECT count(*) FROM import_task').fetchone() == (0,)
        assert db.execute('PRAGMA foreign_key_check').fetchall() == []
    return {'status': 'passed', 'first_attempt': 'REPLAYED', 'retry': 'COMMITTED',
            'no_clobber_collision': True, 'published_inode_preserved': True,
            'conflicting_attempts': refused, 'committed_revision': 2, 'segments': 111}


def verify(inputs):
    sources = assets()
    bodies = {}
    with tempfile.TemporaryDirectory(prefix='dev041-s2-', dir=BUILD) as work:
        folder = Path(work).resolve()
        (folder / '.fixture-scope').write_text(DOC, encoding='utf-8')
        for name, revision in LABELS.items():
            path = folder / f's2-{name}.bin'
            source = inputs / path.name
            # The fixture inputs were exported by actual JVM authority commits.
            with source.open('rb') as src, path.open('wb') as target:
                while block := src.read(CHUNK_BYTES):
                    target.write(block)
            inspect_body(path, revision, sources)
            size, fingerprint_sha = fingerprint(path)
            bodies[name] = {'bytes': size, 'sha256': fingerprint_sha.hex(),
                            'segments': (size + CHUNK_BYTES - 1) // CHUNK_BYTES}
        with open_store(folder, initialize=True, segmented=True):
            pass

        def invoke(name, expected, *, cut='none', operation=None):
            result = subprocess.run([sys.executable, str(Path(__file__).resolve()), str(folder),
                                     '--worker', name, operation or name, cut],
                                    capture_output=True, text=True, timeout=30)
            code = (int(CUT_SIGNAL) if os.name == 'nt' else -int(CUT_SIGNAL)) if cut != 'none' else 0
            assert result.returncode == code, (result.returncode, result.stderr, result.stdout)
            row = json.loads(result.stdout)
            assert row.get('cut') == cut if cut != 'none' else row['status'] == expected, row
            return row

        def read(name, *, after_first_segment=None):
            with open_store(folder, segmented=True) as db:
                db.execute('BEGIN')
                head = read_head(db, DOC, segmented=True)
                manifests = db.execute('SELECT count(*) FROM operation_manifest').fetchone()
                assert manifests == (0 if name is None else LABELS[name],)
                if name is None:
                    assert head is None
                    assert db.execute('SELECT count(*) FROM checkpoint_segment').fetchone() == (0,)
                    return
                assert head[0] == LABELS[name] and digest(head[1]) == head[2]
                resources = db.execute('''SELECT r.sha256,r.size FROM operation o
                    JOIN operation_resource x ON x.operation_id=o.id JOIN resource r ON r.sha256=x.sha256
                    WHERE o.document_id=? AND o.revision=?''', (DOC, head[0])).fetchall()
                assert dict(resources) == {key: len(body) for key, (body, _) in sources.items()}
                stored = db.execute('SELECT sha256 FROM operation_manifest WHERE operation_id=?', (name,)).fetchone()
                assert stored == (manifest_digest(sorted(resources)),)
                assert all(matches_resource(folder / 'resources' / key, key, size) for key, size in resources)
                with tempfile.TemporaryDirectory(dir=folder) as stage:
                    path = Path(stage) / 'read.bin'
                    count = largest = 0
                    with path.open('wb') as output:
                        class StagingSink:
                            def write(self, segment):
                                nonlocal count, largest
                                assert len(segment) <= CHUNK_BYTES
                                assert output.write(segment) == len(segment)
                                count += 1
                                largest = max(largest, len(segment))
                                if count == 1 and after_first_segment is not None:
                                    after_first_segment(head[1])
                                return len(segment)

                        size = verify_segments(db, DOC, head[1], output=StagingSink())
                    assert size == bodies[name]['bytes'] and fingerprint(path)[1].hex() == bodies[name]['sha256']
                    assert count == bodies[name]['segments']
                    inspect_body(path, head[0], sources)
                return {'revision': head[0], 'segments': count, 'max_transfer_bytes': largest,
                        'sha256': bodies[name]['sha256'], 'resources': len(resources)}

        observations = {}
        observations['initial_first_segment_cut'] = invoke('before', None, cut='first-segment')
        read(None)
        observations['initial_commit_receipt_lost'] = invoke('before', None, cut='after-commit')
        read('before')
        observations['initial_replay'] = invoke('before', 'REPLAYED')

        with open_store(folder, segmented=True) as db:
            db.execute('BEGIN')
            original = read_head(db, DOC, segmented=True)
            for bytes_accepted in (0, CHUNK_BYTES - 1, None):
                calls = []
                with tempfile.TemporaryFile(dir=folder) as staged:
                    class ShortStage:
                        def write(self, segment):
                            assert len(segment) == CHUNK_BYTES
                            calls.append(len(segment))
                            if bytes_accepted is None:
                                return None
                            return staged.write(segment[:bytes_accepted])

                    try:
                        verify_segments(db, DOC, original[1], output=ShortStage())
                    except InvalidSegments as error:
                        assert str(error) == 'STAGING_WRITE_INCOMPLETE'
                    else:
                        raise AssertionError('short staging write delivered a successful read')
                    assert calls == [CHUNK_BYTES] and staged.tell() == (bytes_accepted or 0)
                assert read_head(db, DOC, segmented=True) == original
                assert db.execute('SELECT count(*) FROM operation').fetchone() == (1,)
                assert db.execute('SELECT count(*) FROM operation_resource').fetchone() == (16,)
        observations['short_stage_write_refused'] = {'status': 'STAGING_WRITE_INCOMPLETE',
                                                      'attempted_writes_per_case': 1, 'cases': 3}
        read('before')
        with open_store(folder, segmented=True) as db:
            original_segment, = db.execute('SELECT payload FROM checkpoint_segment WHERE ordinal=1').fetchone()
            db.execute('UPDATE checkpoint_segment SET payload=zeroblob(length(payload)) WHERE ordinal=1')
        observations['corrupt_base_overwrite_refused'] = invoke('after', 'REPAIR_REQUIRED')
        with open_store(folder, segmented=True) as db:
            assert read_head(db, DOC, segmented=True)[0] == 1
            assert db.execute('SELECT count(*) FROM operation').fetchone() == (1,)
            assert not any(db.execute('SELECT payload FROM checkpoint_segment WHERE ordinal=1').fetchone()[0])
            db.execute('UPDATE checkpoint_segment SET payload=? WHERE ordinal=1', (original_segment,))
        read('before')
        observations['mid_replacement_cut'] = invoke('after', None, cut='first-segment')
        read('before')
        observations['before_commit_cut'] = invoke('after', None, cut='before-commit')
        read('before')
        overlapping = {}

        def replace_while_reader_is_open(old_descriptor):
            observations['replacement_receipt_lost'] = invoke('after', None, cut='after-commit')
            overlapping['fresh_reader'] = read('after')
            with open_store(folder, segmented=True) as fresh:
                # A descriptor from a previous transaction must not validate new segment rows.
                fresh.execute('BEGIN')
                try:
                    verify_segments(fresh, DOC, old_descriptor)
                except InvalidSegments as error:
                    assert str(error) == 'REPAIR_REQUIRED'
                else:
                    raise AssertionError('Cross-transaction descriptor and segments were accepted')
                overlapping['cross_snapshot_read'] = 'REPAIR_REQUIRED'
                fresh.execute('COMMIT')
                busy, log, copied = fresh.execute('PRAGMA wal_checkpoint(PASSIVE)').fetchone()
                assert busy == 0 and 0 <= copied < log
                overlapping['pinned_wal'] = {'log_pages': log, 'checkpointed_pages': copied}

        overlapping['open_reader'] = read('before', after_first_segment=replace_while_reader_is_open)
        with open_store(folder, segmented=True) as db:
            assert db.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchone() == (0, 0, 0)
            assert (folder / 'checkpoint.sqlite-wal').stat().st_size == 0
        overlapping['wal_bytes_after_reader_closed'] = 0
        observations['replacement_replay'] = invoke('after', 'REPLAYED')
        observations['conflicting_operation'] = invoke('after', 'OPERATION_CONFLICT', operation='before')

        for mode, sql in (
            ('corrupt', 'UPDATE checkpoint_segment SET payload=zeroblob(length(payload)) WHERE ordinal=1'),
            ('missing', 'DELETE FROM checkpoint_segment WHERE ordinal=1'),
        ):
            with open_store(folder, segmented=True) as db:
                row = db.execute('SELECT * FROM checkpoint_segment WHERE ordinal=1').fetchone()
                db.execute(sql)
            try:
                read('after')
            except InvalidSegments as error:
                assert str(error) == 'REPAIR_REQUIRED'
            else:
                raise AssertionError('Damaged body was accepted')
            observations[f'{mode}_replay_refused'] = invoke('after', 'REPAIR_REQUIRED')
            with open_store(folder, segmented=True) as db:
                damaged = db.execute('SELECT payload FROM checkpoint_segment WHERE ordinal=1').fetchone()
                assert damaged is None if mode == 'missing' else not any(damaged[0])
                db.execute('INSERT OR REPLACE INTO checkpoint_segment VALUES(?,?,?)', row)
        key = next(iter(sources))
        resource = folder / 'resources' / key
        original = resource.read_bytes()
        damaged = bytes(len(original))
        resource.write_bytes(damaged)
        observations['damaged_original_replay_refused'] = invoke('after', 'REPAIR_REQUIRED')
        assert resource.read_bytes() == damaged
        resource.write_bytes(original)
        read('after')
        too_large = folder / 'oversized.bin'
        with too_large.open('wb') as stage:
            stage.truncate(MAX_BODY_BYTES + 1)
        try:
            SegmentedCheckpoint.from_file(DOC, 3, too_large)
        except InvalidSegments as error:
            assert str(error) == 'SEGMENT_CAPACITY'
            observations['one_byte_past_body_cap'] = {'status': str(error)}
        else:
            raise AssertionError('Oversized checkpoint was accepted')
        historical_resources = verify_historical_resource_replay(folder / 'historical-resources')
        replacement_resources = verify_replacement_preserves_damaged_base(folder / 'damaged-base-resources')
        resource_sync = verify_resource_sync_failures(folder / 'resource-sync')
        original, attachment = [payload for payload, _ in sources.values()][:2]
        retry_race = verify_concurrent_retry(
            folder / 'concurrent-retry',
            SegmentedCheckpoint.from_file(DOC, 1, folder / 's2-before.bin'),
            SegmentedCheckpoint.from_file(DOC, 2, folder / 's2-after.bin'),
            original, attachment,
        )
        return {'status': 'passed', 'sqlite_version': sqlite3.sqlite_version, 'segment_bytes': CHUNK_BYTES,
                'schema_version': HOST_SEGMENTED_SCHEMA_VERSION,
                'bodies': bodies, 'operation_observations': observations, 'overlapping_read': overlapping,
                'historical_replay_changed_resources': historical_resources,
                'replacement_damaged_base_resources': replacement_resources,
                'resource_sync_failures': resource_sync,
                'concurrent_retry': retry_race,
                'scope': 'Host SQLite WAL/FULL, synthetic S2, exact binary reopen and 16 original resources. Segment transfer limit is not physical heap or production storage evidence.'}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('input', type=Path)
    parser.add_argument('--worker', nargs=3)
    args = parser.parse_args()
    if args.worker:
        worker(args.input.resolve(), *args.worker)
    else:
        print(json.dumps(verify(args.input.resolve()), indent=2))


if __name__ == '__main__':
    main()
