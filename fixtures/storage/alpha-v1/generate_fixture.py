#!/usr/bin/env python3
"""Logically rebuild alpha-v1 SQLite from schema.sql and seed.json only."""

import argparse
import json
import sqlite3
import sys
from pathlib import Path

from verify_alpha_v1 import (
    BACKUP_COLUMNS,
    DOCUMENT_COLUMNS,
    ROOT,
    sha256_file,
    validate_seed,
)


class GenerationError(Exception):
    pass


def _insert_rows(connection, table, columns, rows):
    placeholders = ", ".join("?" for _ in columns)
    selected = ", ".join(columns)
    statement = f"INSERT INTO {table} ({selected}) VALUES ({placeholders})"
    for row in rows:
        values = []
        for column in columns:
            if column == "checkpoint":
                values.append(row["checkpoint_utf8"].encode("utf-8"))
            else:
                values.append(row[column])
        connection.execute(statement, values)


def generate_database(schema_path, seed_path, output_path):
    schema_path = Path(schema_path)
    seed_path = Path(seed_path)
    output_path = Path(output_path)

    sidecars = [
        output_path.with_name(output_path.name + suffix)
        for suffix in ("-wal", "-shm", "-journal")
    ]
    if output_path.exists() or any(path.exists() for path in sidecars):
        raise GenerationError(
            "refusing to overwrite an existing database or use existing sidecars"
        )
    if not output_path.parent.is_dir():
        raise GenerationError("output parent directory does not exist")

    schema_text = schema_path.read_text(encoding="utf-8")
    with seed_path.open("r", encoding="utf-8") as source:
        seed = json.load(source)
    validate_seed(seed)

    connection = sqlite3.connect(str(output_path))
    try:
        connection.executescript(schema_text)
        with connection:
            _insert_rows(
                connection,
                "note_document",
                DOCUMENT_COLUMNS,
                seed["documents"],
            )
            _insert_rows(
                connection,
                "note_backup",
                BACKUP_COLUMNS,
                seed["backups"],
            )
        version = connection.execute("PRAGMA user_version").fetchone()[0]
        if version != 1:
            raise GenerationError("schema.sql did not set user_version=1")
        integrity = connection.execute("PRAGMA integrity_check").fetchone()[0]
        if integrity != "ok":
            raise GenerationError("generated database failed integrity_check")
    finally:
        connection.close()

    return {
        "status": "generated",
        "database_bytes": output_path.stat().st_size,
        "database_sha256": sha256_file(output_path),
        "document_rows": len(seed["documents"]),
        "backup_rows": len(seed["backups"]),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Generate a new alpha-v1 fixture DB; never overwrites an existing file."
    )
    parser.add_argument(
        "--output",
        required=True,
        help="path for the new SQLite database (must not exist)",
    )
    args = parser.parse_args(argv)
    try:
        summary = generate_database(
            ROOT / "schema.sql",
            ROOT / "seed.json",
            Path(args.output),
        )
    except GenerationError as error:
        print(json.dumps({"status": "rejected", "message": str(error)}, sort_keys=True))
        return 1
    print(json.dumps(summary, sort_keys=True, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
