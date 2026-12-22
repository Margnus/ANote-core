PRAGMA user_version = 1;

CREATE TABLE note_document (
    id TEXT PRIMARY KEY NOT NULL,
    title TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision >= 0),
    modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
    checkpoint BLOB NOT NULL,
    deleted_at INTEGER,
    origin TEXT NOT NULL CHECK(origin IN ('app', 'legacy-ncp'))
);

CREATE TABLE note_backup (
    id TEXT PRIMARY KEY NOT NULL,
    title TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision >= 0),
    modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
    checkpoint BLOB NOT NULL,
    backed_up_at INTEGER NOT NULL
);

CREATE INDEX note_document_library ON note_document(deleted_at, modified_at DESC);
