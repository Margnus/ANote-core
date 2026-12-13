"""Isolated DEV-041 checkpoint store. Only the synthetic verifier imports this module."""
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import time

import sqlite_s2_segments as segments

# Matches the isolated JVM legacy fixture adapter, not the App's input allowance.
MAX_SEGMENTED_ARCHIVE_BYTES = 4 * 1024 * 1024
MAX_RESOURCE_BYTES = 1024 * 1024
SQLITE_LOCK_WAIT_SECONDS = 5
HOST_SEGMENTED_SCHEMA_VERSION = 4
OPERATION_MANIFEST_SCHEMA = """CREATE TABLE operation_manifest (
    operation_id TEXT PRIMARY KEY NOT NULL REFERENCES operation(id),
    sha256 BLOB NOT NULL CHECK(typeof(sha256)='blob' AND length(sha256)=32)
)"""

SCHEMA = (
    """CREATE TABLE document (
           id TEXT PRIMARY KEY NOT NULL,
           revision INTEGER NOT NULL CHECK(revision >= 0),
           checkpoint BLOB NOT NULL
       )""",
    """CREATE TABLE legacy_source (
           document_id TEXT PRIMARY KEY NOT NULL REFERENCES document(id),
           original BLOB NOT NULL
       )""",
    """CREATE TABLE operation (
           id TEXT PRIMARY KEY NOT NULL,
           document_id TEXT NOT NULL REFERENCES document(id),
           base_revision INTEGER,
           revision INTEGER NOT NULL,
           checkpoint_sha256 BLOB NOT NULL,
           source_sha256 BLOB,
           UNIQUE(document_id, revision)
       )""",
    """CREATE TABLE resource (
           sha256 TEXT PRIMARY KEY NOT NULL,
           size INTEGER NOT NULL CHECK(size > 0)
       )""",
    """CREATE TABLE operation_resource (
           operation_id TEXT NOT NULL REFERENCES operation(id),
           sha256 TEXT NOT NULL REFERENCES resource(sha256),
           PRIMARY KEY(operation_id, sha256)
       )""",
    """CREATE TABLE import_task (
           operation_id TEXT PRIMARY KEY NOT NULL,
           document_id TEXT UNIQUE NOT NULL,
           identity TEXT NOT NULL
       )""",
    """CREATE TABLE import_task_resource (
           operation_id TEXT NOT NULL REFERENCES import_task(operation_id) ON DELETE CASCADE,
           sha256 TEXT NOT NULL,
           size INTEGER NOT NULL CHECK(size > 0),
           PRIMARY KEY(operation_id, sha256)
       )""",
)


@dataclass(frozen=True)
class Checkpoint:
    document_id: str
    revision: int
    canonical: bytes


@dataclass(frozen=True)
class Receipt:
    status: str
    revision: int


class Rejected(ValueError):
    pass


def digest(data):
    return hashlib.sha256(data).digest()


@contextmanager
def immediate(db):
    db.execute('BEGIN IMMEDIATE')
    try:
        yield
        db.execute('COMMIT')
    except BaseException:
        # SQLITE_FULL and some fatal write errors can roll back the transaction themselves.
        if db.in_transaction:
            db.execute('ROLLBACK')
        raise


def enable_wal(db):
    deadline = time.monotonic() + SQLITE_LOCK_WAIT_SECONDS
    while True:
        try:
            mode = db.execute('PRAGMA journal_mode=WAL').fetchone()
        except sqlite3.OperationalError as error:
            # SQLite may refuse a concurrent journal-mode transition without
            # invoking the connection's busy handler.
            if str(error) != 'database is locked' or time.monotonic() >= deadline:
                raise
            time.sleep(0.025)
        else:
            if mode != ('wal',):
                raise Rejected('WAL_REQUIRED')
            return


@contextmanager
def open_store(folder, *, initialize=False, segmented=False):
    path = folder / 'checkpoint.sqlite'
    mode = 'rwc' if initialize else 'rw'
    db = sqlite3.connect(f'{path.as_uri()}?mode={mode}', timeout=SQLITE_LOCK_WAIT_SECONDS, isolation_level=None, uri=True)
    try:
        db.execute('PRAGMA foreign_keys=ON')
        required = HOST_SEGMENTED_SCHEMA_VERSION if segmented else 2
        if initialize:
            with immediate(db):
                version, = db.execute('PRAGMA user_version').fetchone()
                if version == 0:
                    for statement in SCHEMA:
                        db.execute(statement)
                    if segmented:
                        db.execute(segments.SCHEMA)
                        db.execute(OPERATION_MANIFEST_SCHEMA)
                    db.execute(f'PRAGMA user_version={required}')
                elif version != required:
                    raise Rejected('UNSUPPORTED_SCHEMA')
        elif db.execute('PRAGMA user_version').fetchone() != (required,):
            raise Rejected('UNSUPPORTED_SCHEMA')
        enable_wal(db)
        db.execute('PRAGMA synchronous=FULL')
        if db.execute('PRAGMA synchronous').fetchone() != (2,):
            raise Rejected('FULL_REQUIRED')
        yield db
    finally:
        db.close()


def matches_resource(target, sha, size):
    try:
        if target.is_symlink() or not target.is_file() or target.stat().st_size != size:
            return False
        with target.open('rb') as stream:
            return digest(stream.read(size + 1)).hex() == sha
    except FileNotFoundError:
        return False


def verify_resources(folder, manifest):
    for sha, size in manifest:
        if folder is None or not matches_resource(folder / 'resources' / sha, sha, size):
            raise Rejected('REPAIR_REQUIRED')


def publish_resource(folder, sha, payload):
    """Validate a closed stage, then use the host fixture's atomic no-clobber link."""
    target = folder / 'resources' / sha
    if target.exists() or target.is_symlink():
        if matches_resource(target, sha, len(payload)):
            return
        raise Rejected('REPAIR_REQUIRED')
    target.parent.mkdir(exist_ok=True)
    staging = folder / 'staging'
    staging.mkdir(exist_ok=True)
    stage = None
    try:
        with tempfile.NamedTemporaryFile(dir=staging, delete=False) as output:
            stage = Path(output.name)
            output.write(payload)
            output.flush()
            os.fsync(output.fileno())
        if not matches_resource(stage, sha, len(payload)):
            raise Rejected('STAGING_FAILED')
        try:
            os.link(stage, target)
        except FileExistsError:
            pass  # Another writer can only have published through the same no-clobber boundary.
        if not matches_resource(target, sha, len(payload)):
            raise Rejected('REPAIR_REQUIRED')
    except OSError as error:
        raise Rejected('STAGING_FAILED') from error
    finally:
        if stage is not None:
            stage.unlink(missing_ok=True)


def sync_published_resource_directory(folder):
    # Windows retains the process-recovery fixture; POSIX can also validate
    # directory synchronization before SQLite makes the attachments visible.
    if os.name != 'posix':
        return
    try:
        for path in (folder / 'resources', folder):
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
    except OSError as error:
        raise Rejected('RESOURCE_DIRECTORY_SYNC_FAILED') from error


def read_head(db, document_id, *, segmented=False):
    checkpoint = ("CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)<=? THEN checkpoint ELSE NULL END"
                  if segmented else 'checkpoint')
    params = (segments.DESCRIPTOR.size, document_id) if segmented else (document_id,)
    return db.execute(
        f"""SELECT document.revision,{checkpoint},checkpoint_sha256
           FROM document LEFT JOIN operation
           ON operation.document_id=document.id AND operation.revision=document.revision
           WHERE document.id=?""", params,
    ).fetchone()


def manifest_digest(manifest):
    return digest(json.dumps(manifest, separators=(',', ':')).encode('ascii'))


def recorded_manifest(db, operation_id, *, segmented):
    manifest = db.execute(
        """SELECT operation_resource.sha256,resource.size FROM operation_resource
           LEFT JOIN resource USING (sha256)
           WHERE operation_id=? ORDER BY operation_resource.sha256""", (operation_id,),
    ).fetchall()
    for sha, size in manifest:
        if (not isinstance(sha, str) or len(sha) != 64
                or any(char not in '0123456789abcdef' for char in sha)
                or not isinstance(size, int) or not 0 < size <= MAX_RESOURCE_BYTES):
            raise Rejected('REPAIR_REQUIRED')
    if segmented:
        expected = db.execute('SELECT sha256 FROM operation_manifest WHERE operation_id=?',
                              (operation_id,)).fetchone()
        if expected != (manifest_digest(manifest),):
            raise Rejected('REPAIR_REQUIRED')
    return manifest


def verify_head(db, document_id, head, *, segmented):
    if head[1] is None or digest(head[1]) != head[2]:
        raise Rejected('REPAIR_REQUIRED')
    if segmented:
        try:
            segments.verify_segments(db, document_id, head[1])
        except segments.InvalidSegments as error:
            raise Rejected(str(error)) from error
    operation, = db.execute('SELECT id FROM operation WHERE document_id=? AND revision=?',
                            (document_id, head[0])).fetchone()
    return recorded_manifest(db, operation, segmented=segmented)


def archived_source_matches(db, document_id, expected, *, segmented):
    if not segmented:
        archived = db.execute('SELECT original FROM legacy_source WHERE document_id=?',
                              (document_id,)).fetchone()
        return archived is not None and digest(archived[0]) == expected
    row = db.execute("SELECT length(original) FROM legacy_source "
                     "WHERE document_id=? AND typeof(original)='blob'", (document_id,)).fetchone()
    if row is None or not 0 < row[0] <= MAX_SEGMENTED_ARCHIVE_BYTES:
        return False
    size, = row
    checksum = hashlib.sha256()
    for offset in range(0, size, segments.CHUNK_BYTES):
        length = min(segments.CHUNK_BYTES, size - offset)
        payload, = db.execute('SELECT substr(original,?,?) FROM legacy_source WHERE document_id=?',
                              (offset + 1, length, document_id)).fetchone()
        if len(payload) != length:
            return False
        checksum.update(payload)
    return checksum.digest() == expected


def check_operation(db, operation_id, identity, manifest, folder, *, reserve=False, segmented=False):
    document_id, base_revision, revision, _, source_sha = identity
    prior = db.execute(
        'SELECT document_id,base_revision,revision,checkpoint_sha256,source_sha256 FROM operation WHERE id=?',
        (operation_id,),
    ).fetchone()
    if prior is not None:
        if prior != identity:
            raise Rejected('OPERATION_CONFLICT')
        if recorded_manifest(db, operation_id, segmented=segmented) != manifest:
            raise Rejected('OPERATION_CONFLICT')
        head = read_head(db, document_id, segmented=segmented)
        if head is None or head[0] < revision:
            raise Rejected('REPAIR_REQUIRED')
        head_manifest = verify_head(db, document_id, head, segmented=segmented)
        if source_sha is not None and not archived_source_matches(db, document_id, source_sha, segmented=segmented):
            raise Rejected('REPAIR_REQUIRED')
        replay_resources = set(manifest)
        if head[0] != revision:
            # A historical receipt and the current head may reference different originals.
            replay_resources.update(head_manifest)
        verify_resources(folder, replay_resources)
        return Receipt('REPLAYED', revision)

    task_identity = json.dumps([*identity[:3], identity[3].hex(), source_sha.hex() if source_sha else None])
    task = db.execute('SELECT identity FROM import_task WHERE operation_id=?', (operation_id,)).fetchone()
    if task is not None:
        pending_manifest = db.execute(
            'SELECT sha256,size FROM import_task_resource WHERE operation_id=? ORDER BY sha256',
            (operation_id,),
        ).fetchall()
        if task != (task_identity,) or pending_manifest != manifest:
            raise Rejected('OPERATION_CONFLICT')
    elif db.execute('SELECT 1 FROM import_task WHERE document_id=?', (document_id,)).fetchone():
        raise Rejected('DOCUMENT_RESERVED')
    head = read_head(db, document_id, segmented=segmented)
    if (head is None and base_revision is not None) or (head is not None and head[0] != base_revision):
        raise Rejected('STALE_BASE')
    if head is not None:
        base_manifest = verify_head(db, document_id, head, segmented=segmented)
        verify_resources(folder, base_manifest)
    if task is None and manifest:
        if not reserve:
            raise Rejected('REPAIR_REQUIRED')
        db.execute('INSERT INTO import_task VALUES(?,?,?)', (operation_id, document_id, task_identity))
        db.executemany('INSERT INTO import_task_resource VALUES(?,?,?)',
                       [(operation_id, *resource) for resource in manifest])
    return None


def commit(db, operation_id, base_revision, checkpoint, *, original=None, resources=(), folder=None,
           phase=lambda _phase: None):
    """Publish checkpoint, exact operation identity and optional archived source and attachments."""
    segmented = isinstance(checkpoint, segments.SegmentedCheckpoint)
    if not operation_id or not checkpoint.document_id or checkpoint.revision < 0:
        raise Rejected('INVALID_IDENTITY')
    if original is not None and base_revision is not None:
        raise Rejected('IMPORT_REQUIRES_NEW_DOCUMENT')
    if segmented and original is not None and not 0 < len(original) <= MAX_SEGMENTED_ARCHIVE_BYTES:
        raise Rejected('SOURCE_CAPACITY')
    if original is None and (base_revision is not None or not segmented):
        if checkpoint.revision != (0 if base_revision is None else base_revision + 1):
            raise Rejected('INVALID_REVISION')
    if resources and (folder is None or (not segmented and original is None)):
        raise Rejected('RESOURCES_REQUIRE_IMPORT')
    if any(not 0 < len(payload) <= MAX_RESOURCE_BYTES for payload in resources):
        raise Rejected('INVALID_RESOURCE_SIZE')

    checkpoint_sha = digest(checkpoint.canonical)
    source_sha = digest(original) if original is not None else None
    identity = (checkpoint.document_id, base_revision, checkpoint.revision, checkpoint_sha, source_sha)
    payloads = {digest(payload).hex(): payload for payload in resources}
    manifest = sorted((sha, len(payload)) for sha, payload in payloads.items())
    if manifest:
        with immediate(db):
            replay = check_operation(db, operation_id, identity, manifest, folder, reserve=True, segmented=segmented)
        if replay is not None:
            return replay
        for sha, _ in manifest:
            publish_resource(folder, sha, payloads[sha])
            phase('resource-published')
        sync_published_resource_directory(folder)

    with immediate(db):
        replay = check_operation(db, operation_id, identity, manifest, folder, segmented=segmented)
        if replay is not None:
            return replay
        if base_revision is None:
            db.execute('INSERT INTO document VALUES(?,?,?)',
                       (checkpoint.document_id, checkpoint.revision, checkpoint.canonical))
        else:
            db.execute('UPDATE document SET revision=?,checkpoint=? WHERE id=?',
                       (checkpoint.revision, checkpoint.canonical, checkpoint.document_id))
        if segmented:
            try:
                segments.write_segments(db, checkpoint, phase)
            except segments.InvalidSegments as error:
                raise Rejected(str(error)) from error
        if original is not None:
            db.execute('INSERT INTO legacy_source VALUES(?,?)', (checkpoint.document_id, original))
        db.execute('INSERT INTO operation VALUES(?,?,?,?,?,?)', (operation_id, *identity))
        if segmented:
            db.execute('INSERT INTO operation_manifest VALUES(?,?)', (operation_id, manifest_digest(manifest)))
        for sha, size in manifest:
            if not matches_resource(folder / 'resources' / sha, sha, size):
                raise Rejected('REPAIR_REQUIRED')
            db.execute('INSERT INTO resource VALUES(?,?) ON CONFLICT(sha256) DO NOTHING', (sha, size))
            if db.execute('SELECT size FROM resource WHERE sha256=?', (sha,)).fetchone() != (size,):
                raise Rejected('REPAIR_REQUIRED')
            db.execute('INSERT INTO operation_resource VALUES(?,?)', (operation_id, sha))
        if manifest:
            db.execute('DELETE FROM import_task WHERE operation_id=?', (operation_id,))
        phase('before-commit')
    phase('after-commit')
    return Receipt('COMMITTED', checkpoint.revision)
