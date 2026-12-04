"""Exercise DEV-041 attachment retirement on disposable SQLite and files."""
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import signal
import sqlite3
import stat
import subprocess
import sys
import tempfile
import time
import uuid

from sqlite_s2_segments import (
    CHUNK_BYTES, SCHEMA as SEGMENT_SCHEMA, SegmentedCheckpoint, descriptor, verify_segments, write_segments,
)
from verify_resource_gc_rules import QUERY, ROOT

SPACE = 'fixture-space'
PAYLOAD = b'NoteCore synthetic published attachment'
DIGEST = hashlib.sha256(PAYLOAD).hexdigest()
KEY = (SPACE, DIGEST)
CUTS = ('reserved', 'linked', 'source-removed', 'delete-pending', 'tombstone-removed')
SOURCE_NAME = 'published.bin'
TOMBSTONE_NAME = 'retired.bin'
DOCUMENT_ID = 'handoff-document'
OWNER_LOCK = 'snapshot-owner.lock'
OWNER_PREFIX = 'staged-snapshot/'
SCHEMA = """
CREATE TABLE resource(id TEXT UNIQUE NOT NULL, space TEXT NOT NULL, hash TEXT NOT NULL,
                      state TEXT NOT NULL, verified INTEGER NOT NULL, promoted_at INTEGER,
                      retirement_device INTEGER, retirement_inode INTEGER,
                      PRIMARY KEY(space,hash));
CREATE TABLE resource_ref(space TEXT NOT NULL, hash TEXT NOT NULL, kind TEXT NOT NULL, owner TEXT NOT NULL,
                          PRIMARY KEY(space,hash,kind,owner), FOREIGN KEY(space,hash) REFERENCES resource(space,hash));
CREATE TRIGGER refuse_reference_to_retiring BEFORE INSERT ON resource_ref
WHEN NOT EXISTS(SELECT 1 FROM resource WHERE space=NEW.space AND hash=NEW.hash AND state='promoted')
BEGIN SELECT RAISE(ABORT,'RESOURCE_NOT_AVAILABLE'); END;
CREATE TABLE task(id TEXT PRIMARY KEY, attempt TEXT NOT NULL, state TEXT NOT NULL);
"""


@contextmanager
def writer(db):
    db.execute('BEGIN IMMEDIATE')
    try:
        yield
        db.execute('COMMIT')
    except BaseException:
        if db.in_transaction:
            db.execute('ROLLBACK')
        raise


def connect(folder):
    db = sqlite3.connect(folder / 'catalog.sqlite', isolation_level=None)
    db.execute('PRAGMA foreign_keys=ON')
    db.execute('PRAGMA synchronous=FULL')
    return db


def state(db):
    return db.execute('SELECT state FROM resource WHERE space=? AND hash=?', KEY).fetchone()[0]


def update(db, value):
    assert db.execute('UPDATE resource SET state=? WHERE space=? AND hash=?', (value, *KEY)).rowcount == 1


def fail_at(stage, cut):
    if stage == cut:
        print(json.dumps({'cut': stage, 'pid': os.getpid()}), flush=True)
        os._exit(73)


def reserved_file_identity(db):
    identity = db.execute('SELECT retirement_device,retirement_inode FROM resource WHERE space=? AND hash=?',
                          KEY).fetchone()
    assert None not in identity
    return identity


def file_identity(path):
    try:
        metadata = path.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != len(PAYLOAD):
        raise ValueError('Unexpected resource type or size')
    if hashlib.sha256(path.read_bytes()).hexdigest() != DIGEST:
        raise ValueError('Unexpected resource contents')
    return (metadata.st_dev, metadata.st_ino)


def retirement(folder, cut):
    source, tombstone = (folder / name for name in (SOURCE_NAME, TOMBSTONE_NAME))
    with closing(connect(folder)) as db:
        with writer(db):
            current = state(db)
            if current == 'promoted':
                if not db.execute(QUERY, (SPACE, 2)).fetchone():
                    return 'PROTECTED'
                try:
                    original = file_identity(source)
                except ValueError:
                    return 'REPAIR_REQUIRED'
                if original is None or os.path.lexists(tombstone):
                    return 'REPAIR_REQUIRED'
                db.execute("""UPDATE resource SET state='retiring',retirement_device=?,retirement_inode=?
                              WHERE space=? AND hash=?""", (*original, *KEY))
        fail_at('reserved', cut)
        with writer(db):
            current = state(db)
            if current == 'retiring':
                expected = reserved_file_identity(db)
                try:
                    source_id, tombstone_id = file_identity(source), file_identity(tombstone)
                    if any(identity is not None and identity != expected for identity in (source_id, tombstone_id)):
                        return 'REPAIR_REQUIRED'
                    if source_id is not None:
                        if tombstone_id is None:
                            os.link(source, tombstone)
                            fail_at('linked', cut)
                            tombstone_id = file_identity(tombstone)
                        if source_id != tombstone_id:
                            return 'REPAIR_REQUIRED'
                        source.unlink()
                        fail_at('source-removed', cut)
                    elif tombstone_id is None:
                        return 'REPAIR_REQUIRED'
                except (ValueError, FileExistsError):
                    return 'REPAIR_REQUIRED'
                update(db, 'delete-pending')
        fail_at('delete-pending', cut)
        with writer(db):
            current = state(db)
            if current == 'retired':
                return 'RETIRED' if not os.path.lexists(source) and not os.path.lexists(tombstone) else 'REPAIR_REQUIRED'
            assert current == 'delete-pending', current
            if os.path.lexists(source):
                return 'REPAIR_REQUIRED'
            try:
                tombstone_id = file_identity(tombstone)
                if tombstone_id is not None:
                    if tombstone_id != reserved_file_identity(db):
                        return 'REPAIR_REQUIRED'
                    tombstone.unlink()
                    fail_at('tombstone-removed', cut)
            except ValueError:
                return 'REPAIR_REQUIRED'
            update(db, 'retired')
        return 'RETIRED'


def reader(folder):
    with closing(connect(folder)) as db:
        reference = (*KEY, 'reader-pin', 'reader-new')
        try:
            with writer(db):
                db.execute('INSERT INTO resource_ref VALUES(?,?,?,?)', reference)
        except sqlite3.IntegrityError as error:
            assert 'RESOURCE_NOT_AVAILABLE' in str(error)
            return 'RESOURCE_NOT_AVAILABLE'
        with (folder / SOURCE_NAME).open('rb') as payload:
            print(json.dumps({'status': 'READ_ADMITTED', 'pid': os.getpid()}), flush=True)
            (folder / 'reader.ready').touch()
            if sys.stdin.readline() != 'release\n':
                raise RuntimeError('Reader lost release signal')
            assert payload.read() == PAYLOAD
        with writer(db):
            assert db.execute('DELETE FROM resource_ref WHERE space=? AND hash=? AND kind=? AND owner=?',
                              reference).rowcount == 1
        return 'RELEASED'


def worker(folder, command):
    if (folder.parent != (ROOT / 'build').resolve() or not folder.name.startswith('dev041-retirement-')
            or (folder / '.fixture-scope').read_bytes() != b'dev041-retirement'):
        raise ValueError('Expected a dedicated synthetic fixture')
    if command == 'reader':
        status = reader(folder)
    elif command == 'snapshot-reader':
        hold_snapshot_reader(folder)
        return
    elif command == 'recover-snapshot-readers':
        print(json.dumps({'pid': os.getpid(), **recover_snapshot_readers(folder)}), flush=True)
        return
    elif command in (*CUTS, 'retire'):
        status = retirement(folder, command)
    else:
        raise ValueError(command)
    print(json.dumps({'status': status, 'pid': os.getpid()}), flush=True)


@contextmanager
def fixture():
    with tempfile.TemporaryDirectory(prefix='dev041-retirement-', dir=ROOT / 'build') as temp:
        folder = Path(temp)
        (folder / '.fixture-scope').write_bytes(b'dev041-retirement')
        (folder / 'source-input.bin').write_bytes(PAYLOAD)
        (folder / SOURCE_NAME).write_bytes(PAYLOAD)
        with closing(connect(folder)) as db:
            assert db.execute('PRAGMA journal_mode=WAL').fetchone() == ('wal',)
            db.executescript(SCHEMA)
            db.execute("INSERT INTO resource(id,space,hash,state,verified,promoted_at) VALUES('attachment',?,?,'promoted',1,1)", KEY)
        yield folder


def invoke(folder, command, status=None, cut=None):
    process = subprocess.run([sys.executable, __file__, str(folder), command], input='', encoding='utf-8',
                             capture_output=True, timeout=15)
    assert process.returncode == (73 if cut else 0), (command, process.stderr)
    event = json.loads(process.stdout)
    assert event.get('cut' if cut else 'status') == (cut or status)
    return event


def verify_state(folder, expected, source, tombstone, original):
    with closing(connect(folder)) as db:
        assert state(db) == expected and db.execute('PRAGMA foreign_key_check').fetchall() == []
        assert db.execute('PRAGMA integrity_check').fetchone() == ('ok',)
    assert (folder / 'source-input.bin').read_bytes() == PAYLOAD
    for name, present in ((SOURCE_NAME, source), (TOMBSTONE_NAME, tombstone)):
        assert file_identity(folder / name) == (original if present else None)


def check_crashes():
    observations = []
    for cut, expected in zip(CUTS, (('retiring', True, False), ('retiring', True, True),
                                    ('retiring', False, True), ('delete-pending', False, True),
                                    ('delete-pending', False, False))):
        with fixture() as folder:
            original = file_identity(folder / SOURCE_NAME)
            stopped = invoke(folder, cut, cut=cut)
            verify_state(folder, *expected, original)
            refused = invoke(folder, 'reader', status='RESOURCE_NOT_AVAILABLE')
            recovered = invoke(folder, 'retire', status='RETIRED')
            repeated = invoke(folder, 'retire', status='RETIRED')
            results = [stopped, refused, recovered, repeated]
            assert len({event['pid'] for event in results}) == len(results)
            verify_state(folder, 'retired', False, False, original)
            observations.append({'stage': cut, 'observed_state': expected, 'process_receipts': results})
    return observations


def check_references():
    with fixture() as folder, closing(connect(folder)) as db:
        with writer(db):
            db.execute("INSERT INTO task VALUES('import','first','requested')")
            db.execute("INSERT INTO resource_ref VALUES(?,?,'running-task','first')", KEY)
        assert invoke(folder, 'retire', status='PROTECTED')
        with writer(db):
            assert db.execute("UPDATE task SET state='cancelled' WHERE id='import' AND attempt='stale' AND state='requested'").rowcount == 0
        assert invoke(folder, 'retire', status='PROTECTED')

        # The reader commits its own pin and opens the file before sending the test handshake.
        with subprocess.Popen([sys.executable, __file__, str(folder), 'reader'], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding='utf-8') as child:
            try:
                deadline = time.monotonic() + 15
                while not (folder / 'reader.ready').exists() and child.poll() is None and time.monotonic() < deadline:
                    time.sleep(.05)
                assert (folder / 'reader.ready').exists() and child.poll() is None, 'Reader failed to admit'
                admitted = json.loads(child.stdout.readline())
                assert admitted == {'status': 'READ_ADMITTED', 'pid': child.pid}
                with writer(db):
                    assert db.execute("UPDATE task SET state='cancelled' WHERE id='import' AND attempt='first' AND state='requested'").rowcount == 1
                    assert db.execute("DELETE FROM resource_ref WHERE space=? AND hash=? AND kind='running-task' AND owner='first'", KEY).rowcount == 1
                    assert db.execute("DELETE FROM resource_ref WHERE space=? AND hash=? AND kind='reader-pin' AND owner='reader-old'", KEY).rowcount == 0
                assert invoke(folder, 'retire', status='PROTECTED')
                assert db.execute('SELECT kind,owner FROM resource_ref').fetchall() == [('reader-pin', 'reader-new')]
                output, error = child.communicate('release\n', timeout=15)
                assert child.returncode == 0 and not error
                assert json.loads(output)['status'] == 'RELEASED'
            finally:
                if child.poll() is None:
                    child.kill()
            original = file_identity(folder / SOURCE_NAME)
            invoke(folder, 'retire', status='RETIRED')
            verify_state(folder, 'retired', False, False, original)
            assert db.execute('SELECT state FROM task').fetchone() == ('cancelled',)
    return {'stale_task_confirmed': False, 'task_pin_released_on_confirmation': True,
            'live_reader_blocked_retirement_after_task_cancel': True, 'stale_reader_release_rejected': True,
            'reader_verified_payload_before_release': True}


def snapshot_head(db):
    row = db.execute('SELECT revision,checkpoint FROM document WHERE id=?', (DOCUMENT_ID,)).fetchone()
    references = db.execute("""SELECT space,hash FROM resource_ref WHERE kind='document' AND owner=?
                               ORDER BY space,hash""", (DOCUMENT_ID,)).fetchall()
    return row, references


def stage_snapshot(folder, output):
    with closing(connect(folder)) as db:
        db.execute('BEGIN')
        head = snapshot_head(db)
        (_, checkpoint), _ = head
        verify_segments(db, DOCUMENT_ID, checkpoint, output=output)
        db.execute('COMMIT')
    return head


def admit_snapshot(db, expected, owner):
    with writer(db):
        if snapshot_head(db) != expected:
            return 'STALE_SNAPSHOT'
        _, references = expected
        db.executemany("INSERT INTO resource_ref VALUES(?,?,'reader-pin',?)",
                       [(*key, owner) for key in references])
    return 'ADMITTED'


def publish_snapshot(db, checkpoint, *, with_resource):
    with writer(db):
        db.execute("""INSERT INTO document VALUES(?,?,?) ON CONFLICT(id)
                      DO UPDATE SET revision=excluded.revision,checkpoint=excluded.checkpoint""",
                   (checkpoint.document_id, checkpoint.revision, checkpoint.canonical))
        write_segments(db, checkpoint, lambda _: None)
        db.execute("DELETE FROM resource_ref WHERE kind='document' AND owner=?", (checkpoint.document_id,))
        if with_resource:
            db.execute("INSERT INTO resource_ref VALUES(?,?,'document',?)", (*KEY, checkpoint.document_id))


def snapshot_fixture(folder, db):
    db.execute('CREATE TABLE document (id TEXT PRIMARY KEY, revision INTEGER NOT NULL, checkpoint BLOB NOT NULL)')
    db.execute(SEGMENT_SCHEMA)
    checkpoints = []
    for revision in (1, 2):
        path = folder / f'checkpoint-{revision}.bin'
        path.write_bytes(bytes([revision]) * (CHUNK_BYTES + 19))
        checkpoints.append(SegmentedCheckpoint.from_file(DOCUMENT_ID, revision, path))
    return checkpoints


class OwnerLockUnavailable(Exception):
    pass


@contextmanager
def snapshot_owner_lock(folder, db):
    import fcntl

    path = folder / OWNER_LOCK
    try:
        fd = os.open(path, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK)
    except OSError as error:
        raise OwnerLockUnavailable('LOCK_IDENTITY_UNKNOWN') from error
    try:
        opened = os.fstat(fd)
        identity = db.execute('SELECT device,inode FROM snapshot_reader_scope WHERE space=?', (SPACE,)).fetchone()
        if not stat.S_ISREG(opened.st_mode) or identity != (opened.st_dev, opened.st_ino):
            raise OwnerLockUnavailable('LOCK_IDENTITY_UNKNOWN')
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise OwnerLockUnavailable('OWNER_BUSY') from error
        try:
            named = path.lstat()
        except OSError as error:
            raise OwnerLockUnavailable('LOCK_IDENTITY_UNKNOWN') from error
        if (named.st_dev, named.st_ino) != identity:
            raise OwnerLockUnavailable('LOCK_IDENTITY_UNKNOWN')
        yield
    finally:
        os.close(fd)


def hold_snapshot_reader(folder):
    with closing(connect(folder)) as db, snapshot_owner_lock(folder, db), tempfile.TemporaryFile(dir=folder) as staged:
        head = stage_snapshot(folder, staged)
        owner = OWNER_PREFIX + uuid.uuid4().hex
        assert admit_snapshot(db, head, owner) == 'ADMITTED'
        with (folder / SOURCE_NAME).open('rb') as asset:
            assert hashlib.sha256(asset.read()).hexdigest() == DIGEST
            print(json.dumps({'status': 'RESOURCE_OPEN', 'pid': os.getpid(), 'owner': owner}), flush=True)
            (folder / 'snapshot-reader.ready').touch()
            if sys.stdin.readline() != 'release\n':
                raise RuntimeError('Reader lost release signal')
        with writer(db):
            assert db.execute("DELETE FROM resource_ref WHERE space=? AND hash=? AND kind='reader-pin' AND owner=?",
                              (*KEY, owner)).rowcount == 1


def recover_snapshot_readers(folder):
    with closing(connect(folder)) as db:
        try:
            with snapshot_owner_lock(folder, db), writer(db):
                removed = db.execute("""DELETE FROM resource_ref WHERE space=? AND kind='reader-pin'
                                        AND substr(owner,1,?)=?""", (SPACE, len(OWNER_PREFIX), OWNER_PREFIX)).rowcount
        except OwnerLockUnavailable as error:
            return {'status': str(error), 'released': 0}
    return {'status': 'RECOVERED', 'released': removed}


def check_snapshot_owner_death():
    with fixture() as folder, closing(connect(folder)) as db:
        before, after = snapshot_fixture(folder, db)
        publish_snapshot(db, before, with_resource=True)
        lock = folder / OWNER_LOCK
        lock.touch(0o600, exist_ok=False)
        metadata = lock.lstat()
        db.execute('CREATE TABLE snapshot_reader_scope(space TEXT PRIMARY KEY, device INTEGER, inode INTEGER)')
        db.execute('INSERT INTO snapshot_reader_scope VALUES(?,?,?)', (SPACE, metadata.st_dev, metadata.st_ino))
        argv = [sys.executable, '-B', __file__, str(folder), 'snapshot-reader']
        with subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              encoding='utf-8') as child:
            try:
                deadline = time.monotonic() + 15
                ready = folder / 'snapshot-reader.ready'
                while not ready.exists() and child.poll() is None and time.monotonic() < deadline:
                    time.sleep(.05)
                assert ready.exists() and child.poll() is None, 'Reader did not reach resource-open'
                reader_receipt = json.loads(child.stdout.readline())
                assert reader_receipt['pid'] == child.pid and reader_receipt['status'] == 'RESOURCE_OPEN'
                publish_snapshot(db, after, with_resource=False)
                original = file_identity(folder / SOURCE_NAME)
                live = invoke(folder, 'recover-snapshot-readers', status='OWNER_BUSY')
                assert live['released'] == 0
                assert invoke(folder, 'retire', status='PROTECTED')

                held = folder / 'original-owner.lock'
                lock.rename(held)
                lock.touch(0o600, exist_ok=False)
                replaced = invoke(folder, 'recover-snapshot-readers', status='LOCK_IDENTITY_UNKNOWN')
                assert replaced['released'] == 0
                assert db.execute("SELECT owner FROM resource_ref").fetchall() == [(reader_receipt['owner'],)]
                assert invoke(folder, 'retire', status='PROTECTED')
                held.replace(lock)
                child.kill()
                assert child.wait(timeout=15) == -signal.SIGKILL
            finally:
                if child.poll() is None:
                    child.kill()
        assert invoke(folder, 'retire', status='PROTECTED')
        another_space = 'unrelated-space'
        with writer(db):
            db.execute("""INSERT INTO resource(id,space,hash,state,verified,promoted_at)
                          VALUES('other-attachment',?,?,'promoted',1,1)""", (another_space, DIGEST))
            other = [(*KEY, 'reader-pin', 'other-coordinator'), (*KEY, 'history', OWNER_PREFIX + 'historical-version'),
                     (another_space, DIGEST, 'reader-pin', reader_receipt['owner'])]
            db.executemany('INSERT INTO resource_ref VALUES(?,?,?,?)', other)
        recovered = invoke(folder, 'recover-snapshot-readers', status='RECOVERED')
        assert recovered['released'] == 1 and recovered['pid'] != reader_receipt['pid']
        assert set(db.execute('SELECT * FROM resource_ref')) == set(other)
        assert invoke(folder, 'retire', status='PROTECTED')
        repeated = invoke(folder, 'recover-snapshot-readers', status='RECOVERED')
        assert repeated['released'] == 0
        with writer(db):
            for space, digest, kind, owner in other:
                if space != SPACE:
                    continue
                assert db.execute('DELETE FROM resource_ref WHERE space=? AND hash=? AND kind=? AND owner=?',
                                  (space, digest, kind, owner)).rowcount == 1
        retired = invoke(folder, 'retire', status='RETIRED')
        verify_state(folder, 'retired', False, False, original)
        assert db.execute('SELECT * FROM resource_ref').fetchall() == [other[-1]]
        assert snapshot_head(db) == ((2, after.canonical), [])
    return {'reader': reader_receipt, 'signal': 'SIGKILL', 'while_owner_alive': live, 'replacement_lock': replaced,
            'after_exit': recovered, 'repeat': repeated, 'unrelated_references_preserved': True, 'retirement': retired}


def check_snapshot_handoff():
    observations = {}
    for advance_first in (False, True):
        with fixture() as folder, closing(connect(folder)) as db, tempfile.TemporaryFile(dir=folder) as staged:
            before, after = snapshot_fixture(folder, db)
            original = file_identity(folder / SOURCE_NAME)
            publish_snapshot(db, before, with_resource=True)
            assert invoke(folder, 'retire', status='PROTECTED')
            prepared = stage_snapshot(folder, staged)
            assert prepared == ((1, before.canonical), [KEY])
            assert db.execute("SELECT count(*) FROM resource_ref WHERE kind='reader-pin'").fetchone() == (0,)
            owner = uuid.uuid4().hex

            if advance_first:
                publish_snapshot(db, after, with_resource=False)
                verify_state(folder, 'promoted', True, False, original)
                assert admit_snapshot(db, prepared, owner) == 'STALE_SNAPSHOT'
                assert invoke(folder, 'retire', status='RETIRED')
                assert admit_snapshot(db, prepared, owner) == 'STALE_SNAPSHOT'
                assert db.execute('SELECT count(*) FROM resource_ref').fetchone() == (0,)
                verify_state(folder, 'retired', False, False, original)
                staged.seek(0)
                staged.truncate()
                current = stage_snapshot(folder, staged)
                assert current == ((2, after.canonical), [])
                assert admit_snapshot(db, current, owner) == 'ADMITTED'
                staged.seek(0)
                assert staged.read() == after.path.read_bytes()
                observations['advance_before_admission'] = {
                    'staged_revision': 1, 'admission': 'STALE_SNAPSHOT', 'retry_revision': 2,
                    'released_resource_retired': True, 'stale_snapshot_published': False,
                }
                continue

            assert admit_snapshot(db, prepared, owner) == 'ADMITTED'
            publish_snapshot(db, after, with_resource=False)
            # A consumer can delay opening the original asset until after the old SQL snapshot is gone.
            assert db.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchone() == (0, 0, 0)
            wal_bytes = (folder / 'catalog.sqlite-wal').stat().st_size
            assert wal_bytes == 0
            protected = invoke(folder, 'retire', status='PROTECTED')
            assert db.execute('SELECT kind,owner FROM resource_ref').fetchall() == [('reader-pin', owner)]
            with writer(db):
                assert db.execute("DELETE FROM resource_ref WHERE space=? AND hash=? AND kind='reader-pin' AND owner=?",
                                  (*KEY, uuid.uuid4().hex)).rowcount == 0
            verify_state(folder, 'promoted', True, False, original)
            with (folder / SOURCE_NAME).open('rb') as payload:
                assert payload.read() == PAYLOAD
            staged.seek(0)
            assert staged.read() == before.path.read_bytes()
            with writer(db):
                assert db.execute("DELETE FROM resource_ref WHERE space=? AND hash=? AND kind='reader-pin' AND owner=?",
                                  (*KEY, owner)).rowcount == 1
            retired = invoke(folder, 'retire', status='RETIRED')
            verify_state(folder, 'retired', False, False, original)
            observations['admission_before_advance'] = {
                'staged_revision': 1, 'current_revision': 2, 'wal_bytes_after_truncate': wal_bytes,
                'late_resource_sha256': DIGEST, 'collector_while_pinned': protected, 'collector_after_release': retired,
            }
    size, _ = descriptor(before.canonical)
    return {'body_bytes': size, 'segment_bytes': CHUNK_BYTES, 'observations': observations}


def check_collisions():
    with fixture() as folder:
        original = file_identity(folder / SOURCE_NAME)
        invoke(folder, 'reserved', cut='reserved')
        old = folder / TOMBSTONE_NAME
        old.write_bytes(PAYLOAD)
        occupied = file_identity(old)
        assert occupied != original
        invoke(folder, 'retire', status='REPAIR_REQUIRED')
        assert file_identity(old) == occupied and file_identity(folder / SOURCE_NAME) == original
        old.unlink()
        hold = folder / 'repair-hold.bin'
        os.link(folder / SOURCE_NAME, hold)
        (folder / SOURCE_NAME).unlink()
        invoke(folder, 'retire', status='REPAIR_REQUIRED')
        verify_state(folder, 'retiring', False, False, original)
        old.write_bytes(PAYLOAD)
        replacement = file_identity(old)
        assert replacement != original
        invoke(folder, 'retire', status='REPAIR_REQUIRED')
        assert file_identity(old) == replacement
        old.unlink()
        os.link(hold, old)
        invoke(folder, 'delete-pending', cut='delete-pending')
        verify_state(folder, 'delete-pending', False, True, original)
        old.unlink()
        old.write_bytes(PAYLOAD)
        replacement = file_identity(old)
        assert replacement != original
        invoke(folder, 'retire', status='REPAIR_REQUIRED')
        assert file_identity(old) == replacement
        old.unlink()
        os.link(hold, old)
        hold.unlink()
        invoke(folder, 'retire', status='RETIRED')
        verify_state(folder, 'retired', False, False, original)
    return {'same_bytes_different_inode_preserved': True, 'moved_and_delete_pending_inode_rechecked': True,
            'unexpected_missing_paths_rejected': True}


def main():
    if len(sys.argv) == 3:
        worker(Path(sys.argv[1]).resolve(), sys.argv[2])
        return
    assert len(sys.argv) == 1
    report = {
        'status': 'passed', 'scope': 'Disposable host SQLite and filesystem with subprocess exits',
        'sqlite_version': sqlite3.sqlite_version, 'crash_and_recovery': check_crashes(),
        'reference_coordination': check_references(), 'occupied_and_missing_paths': check_collisions(),
        'snapshot_handoff': check_snapshot_handoff(),
        'power_loss_verified': False, 'source_sha256': {
            name: hashlib.sha256((ROOT / name).read_bytes()).hexdigest()
            for name in ('tools/verify_resource_retirement.py', 'tools/verify_resource_gc_rules.py', 'tools/sqlite_s2_segments.py')
        },
    }
    if os.name == 'posix':
        report['snapshot_owner_death'] = check_snapshot_owner_death()
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
