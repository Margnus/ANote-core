"""Exercise concurrent creation of a disposable DEV-041 store using two SQLite processes."""
from contextlib import contextmanager
import json
import multiprocessing as mp
from pathlib import Path
import sqlite3
import tempfile

import sqlite_checkpoint_fixture as fixture


def open_worker(folder, segmented, barrier, outcomes):
    immediate = fixture.immediate

    @contextmanager
    def synchronized(db):
        # Let both callers reach their first writer acquisition. A schema read
        # before this boundary would allow both to observe user_version=0.
        barrier.wait(10)
        with immediate(db):
            yield

    fixture.immediate = synchronized
    try:
        with fixture.open_store(folder, initialize=True, segmented=segmented) as db:
            version, = db.execute('PRAGMA user_version').fetchone()
            outcomes.put(('opened', version))
    except (sqlite3.Error, fixture.Rejected) as error:
        outcomes.put((type(error).__name__, str(error)))


def race(folder, requests, *, existing_wal=False):
    if existing_wal:
        with sqlite3.connect(folder / 'checkpoint.sqlite') as db:
            assert db.execute('PRAGMA journal_mode=WAL').fetchone() == ('wal',)
    ctx = mp.get_context('spawn')
    barrier, outcomes = ctx.Barrier(2), ctx.Queue()
    workers = [ctx.Process(target=open_worker, args=(folder, segmented, barrier, outcomes))
               for segmented in requests]
    for worker in workers:
        worker.start()
    try:
        results = sorted(outcomes.get(timeout=20) for _ in workers)
        for worker in workers:
            worker.join(timeout=5)
            assert worker.exitcode == 0
    finally:
        for worker in workers:
            if worker.is_alive():
                worker.terminate()
                worker.join(timeout=5)
        outcomes.close()
    return results


def read_schema(folder, version):
    with fixture.open_store(folder, segmented=version == fixture.HOST_SEGMENTED_SCHEMA_VERSION) as db:
        assert db.execute('PRAGMA integrity_check').fetchone() == ('ok',)
        assert db.execute('PRAGMA foreign_key_check').fetchall() == []
        assert db.execute('PRAGMA journal_mode').fetchone() == ('wal',)
        assert db.execute('PRAGMA synchronous').fetchone() == (2,)
        assert db.execute('SELECT count(*) FROM document').fetchone() == (0,)
        return {name for name, in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}


def verify():
    segmented = fixture.HOST_SEGMENTED_SCHEMA_VERSION
    results = {}
    for name, requests, existing_wal in (
        ('segmented_wal_before_schema', (True, True), True),
        ('segmented_fresh_file', (True, True), False),
        ('legacy_fresh_file', (False, False), False),
        ('mixed_schema_requests', (True, False), False),
    ):
        with tempfile.TemporaryDirectory(prefix='notecore-sqlite-init-') as directory:
            folder = Path(directory)
            rows = race(folder, requests, existing_wal=existing_wal)
            if requests == (True, False):
                rejected, accepted = rows
                assert rejected == ('Rejected', 'UNSUPPORTED_SCHEMA'), rows
                assert accepted[0] == 'opened' and accepted[1] in (2, segmented), rows
                version = accepted[1]
            else:
                version = segmented if requests[0] else 2
                assert rows == [('opened', version), ('opened', version)], rows
            tables = read_schema(folder, version)
            required = {'document', 'legacy_source', 'operation', 'resource', 'operation_resource',
                        'import_task', 'import_task_resource'}
            if version == segmented:
                required.update(('checkpoint_segment', 'operation_manifest'))
            assert tables == required, (name, tables)
            results[name] = {'outcomes': rows, 'version': version}
    return {'status': 'passed', 'sqlite_version': sqlite3.sqlite_version,
            'scope': 'Two host processes, synthetic empty stores', 'cases': results,
            'physical_device_verified': False, 'production_connected': False}


if __name__ == '__main__':
    print(json.dumps(verify(), indent=2))
