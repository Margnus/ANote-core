"""Binary checkpoint transfer for the isolated S2 store. No application entry points."""
from dataclasses import dataclass
import hashlib
from pathlib import Path
import struct

CHUNK_BYTES = 256 * 1024
MAX_BODY_BYTES = 40 * 1024 * 1024
DESCRIPTOR = struct.Struct('>8sQ32s')
MAGIC = b'S2CHUN1\x00'
SCHEMA = """CREATE TABLE checkpoint_segment (
    document_id TEXT NOT NULL REFERENCES document(id),
    ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
    payload BLOB NOT NULL,
    PRIMARY KEY(document_id, ordinal)
)"""


class InvalidSegments(ValueError):
    pass


@dataclass(frozen=True)
class SegmentedCheckpoint:
    document_id: str
    revision: int
    canonical: bytes
    path: Path

    @classmethod
    def from_file(cls, document_id, revision, path):
        size, checksum = fingerprint(path)
        return cls(document_id, revision, DESCRIPTOR.pack(MAGIC, size, checksum), path)


def fingerprint(path):
    size = 0
    sha = hashlib.sha256()
    with path.open('rb') as source:
        while True:
            payload = source.read(CHUNK_BYTES)
            if not payload:
                break
            size += len(payload)
            if size > MAX_BODY_BYTES:
                raise InvalidSegments('SEGMENT_CAPACITY')
            sha.update(payload)
    if not size:
        raise InvalidSegments('INVALID_SEGMENT_LENGTH')
    return size, sha.digest()


def descriptor(data):
    if data is None or len(data) != DESCRIPTOR.size:
        raise InvalidSegments('REPAIR_REQUIRED')
    magic, size, sha = DESCRIPTOR.unpack(data)
    if magic != MAGIC or not 0 < size <= MAX_BODY_BYTES:
        raise InvalidSegments('REPAIR_REQUIRED')
    return size, sha


def write_segments(db, checkpoint, phase):
    size, expected = descriptor(checkpoint.canonical)
    db.execute('DELETE FROM checkpoint_segment WHERE document_id=?', (checkpoint.document_id,))
    sha = hashlib.sha256()
    with checkpoint.path.open('rb') as source:
        for ordinal, offset in enumerate(range(0, size, CHUNK_BYTES)):
            length = min(CHUNK_BYTES, size - offset)
            payload = source.read(length)
            if len(payload) != length:
                raise InvalidSegments('CHECKPOINT_SOURCE_CHANGED')
            sha.update(payload)
            db.execute('INSERT INTO checkpoint_segment VALUES(?,?,?)',
                       (checkpoint.document_id, ordinal, payload))
            if ordinal == 0:
                phase('first-segment')
        if source.read(1) or sha.digest() != expected:
            raise InvalidSegments('CHECKPOINT_SOURCE_CHANGED')


def verify_segments(db, document_id, data, *, output=None):
    """Read under the caller's SQL snapshot into caller-owned private staging.

    The sink must return the number of bytes written. A failed stage must be discarded.
    """
    size, expected = descriptor(data)
    rows = db.execute('''SELECT ordinal, CASE WHEN typeof(payload)='blob' AND length(payload)<=? THEN payload ELSE NULL END
                         FROM checkpoint_segment WHERE document_id=? ORDER BY ordinal''',
                      (CHUNK_BYTES, document_id))
    sha = hashlib.sha256()
    try:
        for ordinal, offset in enumerate(range(0, size, CHUNK_BYTES)):
            length = min(CHUNK_BYTES, size - offset)
            row = rows.fetchone()
            if row is None or row[0] != ordinal or row[1] is None or len(row[1]) != length:
                raise InvalidSegments('REPAIR_REQUIRED')
            sha.update(row[1])
            if output is not None and output.write(row[1]) != length:
                raise InvalidSegments('STAGING_WRITE_INCOMPLETE')
        if rows.fetchone() is not None or sha.digest() != expected:
            raise InvalidSegments('REPAIR_REQUIRED')
    finally:
        rows.close()
    return size
