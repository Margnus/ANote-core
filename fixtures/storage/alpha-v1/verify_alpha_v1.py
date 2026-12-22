#!/usr/bin/env python3
"""Read-only verifier for the synthetic NoteCore alpha SQLite v1 fixture."""

import hashlib
import json
import re
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DATABASE_FILENAME = "alpha-v1.sqlite"
SCHEMA_FILENAME = "schema.sql"
SEED_FILENAME = "seed.json"
MANIFEST_FILENAME = "manifest.json"
SOURCE_FILENAMES = (
    DATABASE_FILENAME,
    SCHEMA_FILENAME,
    SEED_FILENAME,
    MANIFEST_FILENAME,
)
DATABASE_SIDECAR_SUFFIXES = ("-wal", "-shm", "-journal")

DOCUMENT_TABLE = "note_document"
BACKUP_TABLE = "note_backup"
DOCUMENT_COLUMNS = (
    "id",
    "title",
    "revision",
    "modified_at",
    "checkpoint",
    "deleted_at",
    "origin",
)
BACKUP_COLUMNS = (
    "id",
    "title",
    "revision",
    "modified_at",
    "checkpoint",
    "backed_up_at",
)

# cid, name, type, notnull, default, primary-key position
EXPECTED_TABLE_COLUMNS = {
    DOCUMENT_TABLE: [
        (0, "id", "TEXT", 1, None, 1),
        (1, "title", "TEXT", 1, None, 0),
        (2, "revision", "INTEGER", 1, None, 0),
        (3, "modified_at", "INTEGER", 1, None, 0),
        (4, "checkpoint", "BLOB", 1, None, 0),
        (5, "deleted_at", "INTEGER", 0, None, 0),
        (6, "origin", "TEXT", 1, None, 0),
    ],
    BACKUP_TABLE: [
        (0, "id", "TEXT", 1, None, 1),
        (1, "title", "TEXT", 1, None, 0),
        (2, "revision", "INTEGER", 1, None, 0),
        (3, "modified_at", "INTEGER", 1, None, 0),
        (4, "checkpoint", "BLOB", 1, None, 0),
        (5, "backed_up_at", "INTEGER", 1, None, 0),
    ],
}


class VerificationError(Exception):
    def __init__(self, code, message, **details):
        super().__init__(message)
        self.code = code
        self.message = message
        self.details = details


def _require(condition, code, message, **details):
    if not condition:
        raise VerificationError(code, message, **details)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def source_hashes(root):
    return {name: sha256_file(root / name) for name in SOURCE_FILENAMES}


def require_no_database_sidecars(root):
    present = [
        DATABASE_FILENAME + suffix
        for suffix in DATABASE_SIDECAR_SUFFIXES
        if (root / (DATABASE_FILENAME + suffix)).exists()
    ]
    _require(
        not present,
        "unexpected_sqlite_sidecar",
        "the fixed database must be verified without pre-existing or new SQLite sidecars",
        files=present,
    )


def _read_json(path, label):
    try:
        with path.open("r", encoding="utf-8") as source:
            return json.load(source)
    except json.JSONDecodeError as error:
        raise VerificationError(
            "invalid_json",
            f"{label} is not valid JSON",
            file=path.name,
            line=error.lineno,
            column=error.colno,
        ) from None


def validate_seed(seed):
    _require(isinstance(seed, dict), "invalid_seed", "seed root must be an object")
    _require(
        seed.get("format") == "notecore-alpha-v1-seed-v1",
        "invalid_seed_format",
        "unexpected seed format",
    )
    _require(
        seed.get("source") == "synthetic",
        "non_synthetic_seed",
        "this fixture accepts only synthetic source rows",
    )
    _require(
        seed.get("time_unit") == "epoch_ms",
        "invalid_time_unit",
        "seed times must use epoch_ms",
    )
    _require(
        seed.get("checkpoint_encoding") == "utf-8",
        "invalid_checkpoint_encoding",
        "seed checkpoints must be explicit UTF-8 strings",
    )

    for table, rows_key, columns_key, columns in (
        (DOCUMENT_TABLE, "documents", "document_columns", DOCUMENT_COLUMNS),
        (BACKUP_TABLE, "backups", "backup_columns", BACKUP_COLUMNS),
    ):
        _require(
            seed.get(columns_key) == list(columns),
            "seed_column_order_mismatch",
            "seed column order does not match the alpha v1 schema",
            table=table,
        )
        rows = seed.get(rows_key)
        _require(
            isinstance(rows, list),
            "invalid_seed_rows",
            "seed table rows must be a list",
            table=table,
        )
        metadata_columns = tuple(column for column in columns if column != "checkpoint")
        allowed_keys = set(metadata_columns) | {"case", "checkpoint_utf8"}
        seen_ids = set()
        for row in rows:
            _require(
                isinstance(row, dict),
                "invalid_seed_row",
                "seed row must be an object",
                table=table,
            )
            _require(
                set(row) == allowed_keys,
                "seed_row_keys_mismatch",
                "seed row has missing or unknown fields",
                table=table,
                id=str(row.get("id")),
            )
            note_id = row.get("id")
            _require(
                isinstance(note_id, str)
                and note_id.startswith("synthetic-")
                and note_id not in seen_ids,
                "invalid_synthetic_id",
                "each seed ID must be unique and explicitly synthetic",
                table=table,
            )
            seen_ids.add(note_id)
            _require(
                isinstance(row.get("case"), str) and row["case"],
                "missing_case_annotation",
                "seed row needs a nonempty case annotation",
                table=table,
                id=note_id,
            )
            title = row.get("title")
            _require(
                isinstance(title, str) and title.startswith("SYNTHETIC"),
                "non_synthetic_title",
                "seed title must be explicitly synthetic",
                table=table,
                id=note_id,
            )
            checkpoint = row.get("checkpoint_utf8")
            _require(
                isinstance(checkpoint, str)
                and checkpoint.startswith("SYNTHETIC opaque UTF-8 checkpoint;")
                and "not-NCP" in checkpoint,
                "non_synthetic_checkpoint",
                "checkpoint must be marked opaque synthetic and not-NCP",
                table=table,
                id=note_id,
            )
            for column in ("revision", "modified_at"):
                value = row.get(column)
                _require(
                    type(value) is int and value >= 0,
                    "invalid_seed_integer",
                    "revision and modified_at must be nonnegative integers",
                    table=table,
                    id=note_id,
                    column=column,
                )
            if table == DOCUMENT_TABLE:
                deleted_at = row.get("deleted_at")
                _require(
                    deleted_at is None or type(deleted_at) is int,
                    "invalid_deleted_at",
                    "deleted_at must be null or an epoch-ms integer",
                    id=note_id,
                )
                _require(
                    row.get("origin") in ("app", "legacy-ncp"),
                    "invalid_origin",
                    "origin is outside the confirmed alpha v1 values",
                    id=note_id,
                )
            else:
                # The real v1 schema has no CHECK on backed_up_at. Validate the
                # JSON type only; do not invent a nonnegative SQL constraint.
                _require(
                    type(row.get("backed_up_at")) is int,
                    "invalid_backed_up_at",
                    "backed_up_at must be an integer",
                    id=note_id,
                )


def open_read_only(database_path):
    """Open by absolute file URI and disable all writes at the connection level."""
    uri = database_path.resolve().as_uri() + "?mode=ro"
    connection = sqlite3.connect(uri, uri=True)
    connection.row_factory = sqlite3.Row
    try:
        connection.execute("PRAGMA query_only = ON")
    except Exception:
        connection.close()
        raise
    return connection


def _schema_statements(schema_text):
    statements = [part.strip() for part in schema_text.split(";") if part.strip()]
    pragmas = [statement for statement in statements if statement.upper().startswith("PRAGMA")]
    _require(
        len(pragmas) == 1
        and re.fullmatch(
            r"PRAGMA\s+user_version\s*=\s*1", pragmas[0], re.IGNORECASE
        )
        is not None,
        "schema_pragma_mismatch",
        "schema.sql must set only PRAGMA user_version = 1",
    )
    ddl = [statement for statement in statements if statement not in pragmas]
    _require(
        len(ddl) == 3,
        "schema_statement_count_mismatch",
        "schema.sql must contain exactly two tables and one index",
    )
    return ddl


def _verify_schema(connection, schema_text):
    version = connection.execute("PRAGMA user_version").fetchone()[0]
    _require(
        version == 1,
        "user_version_mismatch",
        "alpha v1 requires PRAGMA user_version = 1",
        expected=1,
        actual=version,
    )
    _require(
        connection.execute("PRAGMA query_only").fetchone()[0] == 1,
        "query_only_not_enabled",
        "read-only verification requires query_only=ON",
    )

    ddl = _schema_statements(schema_text)
    expected_objects = {
        ("table", DOCUMENT_TABLE),
        ("table", BACKUP_TABLE),
        ("index", "note_document_library"),
    }
    actual_objects = {
        (row["type"], row["name"])
        for row in connection.execute(
            "SELECT type, name FROM sqlite_master "
            "WHERE name NOT LIKE 'sqlite_%'"
        )
    }
    _require(
        actual_objects == expected_objects,
        "schema_object_set_mismatch",
        "unexpected user tables, indexes, views, or triggers",
        expected=sorted(f"{kind}:{name}" for kind, name in expected_objects),
        actual=sorted(f"{kind}:{name}" for kind, name in actual_objects),
    )

    for statement in ddl:
        match = re.match(
            r"CREATE\s+(TABLE|INDEX)\s+([A-Za-z_][A-Za-z0-9_]*)",
            statement,
            re.IGNORECASE,
        )
        _require(
            match is not None,
            "schema_statement_invalid",
            "could not identify a schema.sql DDL statement",
        )
        object_type = match.group(1).lower()
        object_name = match.group(2)
        row = connection.execute(
            "SELECT sql FROM sqlite_master WHERE type = ? AND name = ?",
            (object_type, object_name),
        ).fetchone()
        _require(
            row is not None and row["sql"] == statement,
            "schema_sql_mismatch",
            "stored SQLite DDL does not exactly match schema.sql",
            object=object_name,
        )

    for table, expected_columns in EXPECTED_TABLE_COLUMNS.items():
        actual_columns = [
            tuple(row) for row in connection.execute(f"PRAGMA table_info({table})")
        ]
        _require(
            actual_columns == expected_columns,
            "table_columns_mismatch",
            "table columns, types, nullability, defaults, or PK differ from alpha v1",
            table=table,
        )

    index_rows = list(connection.execute(f"PRAGMA index_list({DOCUMENT_TABLE})"))
    explicit_indexes = [row for row in index_rows if row[3] != "pk"]
    _require(
        len(explicit_indexes) == 1
        and explicit_indexes[0][1] == "note_document_library"
        and explicit_indexes[0][2] == 0
        and explicit_indexes[0][3] == "c"
        and explicit_indexes[0][4] == 0,
        "library_index_mismatch",
        "note_document_library must be the sole explicit non-unique index",
    )
    index_columns = [
        row[2]
        for row in connection.execute(
            "PRAGMA index_info(note_document_library)"
        )
    ]
    _require(
        index_columns == ["deleted_at", "modified_at"],
        "library_index_columns_mismatch",
        "library index columns must be deleted_at, modified_at; exact DDL checks DESC",
        actual=index_columns,
    )


def _fetch_rows(connection, table, columns):
    selected = ", ".join(columns)
    # No JOIN is used: current-only and backup-only IDs must both survive.
    rows = connection.execute(f"SELECT {selected} FROM {table}").fetchall()
    return {row["id"]: dict(row) for row in rows}


def _sorted_id_diagnostics(values):
    # SQLite values may have unexpected storage types in a corrupted DB.
    # Convert before sorting so rejection reporting cannot raise TypeError.
    return sorted(str(value) for value in values)


def _verify_table_rows(actual_rows, expected_rows, table, columns):
    expected_by_id = {row["id"]: row for row in expected_rows}
    actual_ids = set(actual_rows)
    expected_ids = set(expected_by_id)
    _require(
        actual_ids == expected_ids,
        "row_id_set_mismatch",
        "database IDs do not match seed.json",
        table=table,
        missing=_sorted_id_diagnostics(expected_ids - actual_ids),
        unexpected=_sorted_id_diagnostics(actual_ids - expected_ids),
    )

    generation = "current" if table == DOCUMENT_TABLE else "backup"
    for note_id in sorted(expected_ids):
        expected = expected_by_id[note_id]
        actual = actual_rows[note_id]
        expected_checkpoint = expected["checkpoint_utf8"].encode("utf-8")
        actual_checkpoint = actual["checkpoint"]
        _require(
            isinstance(actual_checkpoint, bytes),
            "checkpoint_type_mismatch",
            f"{generation} checkpoint must be a SQLite BLOB",
            table=table,
            generation=generation,
            id=note_id,
            actual_type=type(actual_checkpoint).__name__,
        )
        expected_hash = sha256_bytes(expected_checkpoint)
        actual_hash = sha256_bytes(actual_checkpoint)
        if actual_checkpoint != expected_checkpoint:
            raise VerificationError(
                "checkpoint_mismatch",
                f"{generation} checkpoint bytes differ from seed; no other generation may substitute",
                table=table,
                generation=generation,
                id=note_id,
                expected_sha256=expected_hash,
                actual_sha256=actual_hash,
                expected_bytes=len(expected_checkpoint),
                actual_bytes=len(actual_checkpoint),
            )

        for column in columns:
            if column == "checkpoint":
                continue
            expected_value = expected[column]
            actual_value = actual[column]
            if type(actual_value) is not type(expected_value) or actual_value != expected_value:
                raise VerificationError(
                    "row_metadata_mismatch",
                    f"{generation} metadata does not exactly match seed.json",
                    table=table,
                    generation=generation,
                    id=note_id,
                    column=column,
                    expected=expected_value,
                    actual=actual_value,
                )


def _public_generation(row, columns):
    checkpoint = row["checkpoint"]
    result = {
        column: row[column] for column in columns if column != "checkpoint"
    }
    result["checkpoint_bytes"] = len(checkpoint)
    result["checkpoint_sha256"] = sha256_bytes(checkpoint)
    return result


def _build_generation_map(document_rows, backup_rows, seed):
    cases = {}
    for rows in (seed["documents"], seed["backups"]):
        for row in rows:
            cases.setdefault(row["id"], row["case"])

    mappings = []
    for note_id in sorted(set(document_rows) | set(backup_rows)):
        current = document_rows.get(note_id)
        backup = backup_rows.get(note_id)
        if current is not None and backup is not None:
            state = "paired"
        elif current is not None:
            state = "current-only"
        else:
            state = "backup-only"
        mappings.append(
            {
                "id": note_id,
                "case": cases[note_id],
                "state": state,
                "current": (
                    None
                    if current is None
                    else _public_generation(current, DOCUMENT_COLUMNS)
                ),
                "backup": (
                    None
                    if backup is None
                    else _public_generation(backup, BACKUP_COLUMNS)
                ),
            }
        )
    return mappings


def verify_fixture(root=ROOT):
    root = Path(root)
    require_no_database_sidecars(root)
    before = source_hashes(root)
    manifest = _read_json(root / MANIFEST_FILENAME, "manifest.json")
    _require(
        manifest.get("format") == "notecore-alpha-v1-manifest-v1",
        "invalid_manifest_format",
        "unexpected manifest format",
    )
    _require(
        manifest.get("source") == "synthetic",
        "non_synthetic_manifest",
        "manifest source must be synthetic",
    )
    _require(
        manifest.get("user_version") == 1,
        "manifest_user_version_mismatch",
        "manifest must pin user_version=1",
    )
    boundaries = manifest.get("boundaries")
    _require(
        isinstance(boundaries, dict)
        and boundaries.get("canonical_codec_verified") is False
        and boundaries.get("migration_executed") is False,
        "manifest_boundary_mismatch",
        "manifest must not claim canonical codec verification or migration execution",
    )

    file_pins = {}
    for key, filename in (
        ("database", DATABASE_FILENAME),
        ("schema", SCHEMA_FILENAME),
        ("seed", SEED_FILENAME),
    ):
        pin = manifest.get("files", {}).get(key)
        _require(
            isinstance(pin, dict) and pin.get("path") == filename,
            "manifest_path_mismatch",
            "manifest file pin has an unexpected fixed path",
            file=filename,
        )
        expected_hash = pin.get("sha256")
        _require(
            isinstance(expected_hash, str),
            "manifest_hash_missing",
            "manifest file pin needs sha256",
            file=filename,
        )
        actual_hash = before[filename]
        _require(
            actual_hash == expected_hash,
            "source_hash_mismatch",
            "fixed source SHA256 does not match manifest",
            file=filename,
            expected_sha256=expected_hash,
            actual_sha256=actual_hash,
        )
        file_pins[key] = pin

    database_bytes = (root / DATABASE_FILENAME).stat().st_size
    _require(
        file_pins["database"].get("bytes") == database_bytes,
        "database_size_mismatch",
        "fixed database byte count does not match manifest",
        expected=file_pins["database"].get("bytes"),
        actual=database_bytes,
    )

    schema_text = (root / SCHEMA_FILENAME).read_text(encoding="utf-8")
    seed = _read_json(root / SEED_FILENAME, "seed.json")
    validate_seed(seed)

    try:
        connection = open_read_only(root / DATABASE_FILENAME)
        try:
            _verify_schema(connection, schema_text)
            document_rows = _fetch_rows(
                connection, DOCUMENT_TABLE, DOCUMENT_COLUMNS
            )
            backup_rows = _fetch_rows(connection, BACKUP_TABLE, BACKUP_COLUMNS)
        finally:
            connection.close()
    except sqlite3.Error as error:
        raise VerificationError(
            "sqlite_read_only_failure",
            "SQLite refused the read-only verification or reported an error",
            sqlite_error=type(error).__name__,
        ) from None

    _verify_table_rows(
        document_rows, seed["documents"], DOCUMENT_TABLE, DOCUMENT_COLUMNS
    )
    _verify_table_rows(backup_rows, seed["backups"], BACKUP_TABLE, BACKUP_COLUMNS)
    mappings = _build_generation_map(document_rows, backup_rows, seed)
    counts = {
        "document_rows": len(document_rows),
        "backup_rows": len(backup_rows),
        "unique_ids": len(mappings),
        "paired": sum(row["state"] == "paired" for row in mappings),
        "current_only": sum(row["state"] == "current-only" for row in mappings),
        "backup_only": sum(row["state"] == "backup-only" for row in mappings),
    }

    after = source_hashes(root)
    _require(
        after == before,
        "source_changed_during_verification",
        "a fixture source hash changed while verification ran",
    )
    require_no_database_sidecars(root)

    return {
        "status": "ok",
        "fixture": "alpha-v1",
        "source": "synthetic",
        "source_unchanged": True,
        "user_version": 1,
        "database": {
            "bytes": database_bytes,
            "sha256": before[DATABASE_FILENAME],
        },
        "schema_sha256": before[SCHEMA_FILENAME],
        "seed_sha256": before[SEED_FILENAME],
        "counts": counts,
        "generations": mappings,
        "canonical_codec_verified": False,
        "migration_executed": False,
    }


def _json_default(value):
    if isinstance(value, (bytes, bytearray, memoryview)):
        raw = bytes(value)
        return {
            "type": type(value).__name__,
            "bytes": len(raw),
            "sha256": sha256_bytes(raw),
        }
    if isinstance(value, (set, frozenset)):
        return sorted(str(item) for item in value)
    # Error details must never make the structured rejection path raise a
    # second serialization error or leak an unexpected object's repr.
    return f"<non-JSON {type(value).__name__}>"


def _print_json(value):
    print(
        json.dumps(
            value,
            sort_keys=True,
            indent=2,
            ensure_ascii=False,
            default=_json_default,
        )
    )


def main():
    try:
        report = verify_fixture()
    except VerificationError as error:
        _print_json(
            {
                "status": "rejected",
                "source_unchanged": None,
                "canonical_codec_verified": False,
                "migration_executed": False,
                "error": {
                    "code": error.code,
                    "message": error.message,
                    "details": error.details,
                },
            }
        )
        return 1
    except OSError:
        _print_json(
            {
                "status": "rejected",
                "source_unchanged": None,
                "canonical_codec_verified": False,
                "migration_executed": False,
                "error": {
                    "code": "source_io_error",
                    "message": "a fixture source file could not be read",
                },
            }
        )
        return 1
    _print_json(report)
    return 0


if __name__ == "__main__":
    sys.exit(main())
