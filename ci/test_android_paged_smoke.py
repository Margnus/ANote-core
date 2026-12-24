import hashlib
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))

from android_paged_smoke import SqliteLibrary, one_new_id


class AndroidPagedSmokeTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='notecore-paged-smoke-test-')
        self.directory = Path(self.temporary.name)
        self.database = self.directory / 'notecore.sqlite'
        connection = sqlite3.connect(self.database)
        connection.executescript('''
            CREATE TABLE document(id TEXT PRIMARY KEY, workspace_id TEXT, kind TEXT, head_descriptor BLOB);
            CREATE TABLE checkpoint_segment(document_id TEXT, ordinal INTEGER, payload BLOB);
            CREATE TABLE document_backup(document_id TEXT, workspace_id TEXT, origin TEXT, head_descriptor BLOB);
            CREATE TABLE backup_segment(document_id TEXT, origin TEXT, ordinal INTEGER, payload BLOB);
        ''')
        connection.commit()
        connection.close()

    def tearDown(self):
        self.temporary.cleanup()

    @staticmethod
    def descriptor(data):
        return b'S2CHUN1\0' + len(data).to_bytes(8, 'big') + hashlib.sha256(data).digest()

    def add_row(self, document_id, checkpoint):
        data = checkpoint.encode()
        with sqlite3.connect(self.database) as db:
            db.execute("INSERT INTO document VALUES (?, 'local', 'paged', ?)", (document_id, self.descriptor(data)))
            chunk = 256 * 1024
            for i in reversed(range(0, len(data), chunk)):
                db.execute("INSERT INTO checkpoint_segment VALUES (?, ?, ?)", (document_id, i//chunk, data[i:i+chunk]))
        db.close()

    def library(self):
        def fetch(suffix):
            path = self.database.with_name(self.database.name + suffix)
            return path.read_bytes() if path.is_file() else None
        return SqliteLibrary(fetch)

    def test_reads_ids_and_utf8_checkpoint_from_sqlite(self):
        first = '19efdae2-e14b-44a7-a024-ecd87bf11476'
        second = 'local-note-2'
        checkpoint = 'H\t2\nD\t标题\nG\tpage\nS\tstroke\t😀\n'
        self.add_row(first, checkpoint)
        self.add_row(second, 'second checkpoint')

        library = self.library()
        self.assertEqual(library.ids(), {first, second})
        self.assertEqual(library.checkpoint(first), checkpoint)

    def test_generations_require_matching_id_and_preserve_order(self):
        self.add_row('target', 'current')
        library = self.library()
        with sqlite3.connect(self.database) as db:
            db.execute("INSERT INTO document_backup VALUES ('other','local','app',?)", (self.descriptor(b'wrong'),))
        with self.assertRaises(AssertionError):
            library.generations('target')
        for origin, data in [('alpha_v1_backup', b'old'), ('app', b'previous')]:
            with db:
                db.execute("INSERT INTO document_backup VALUES ('target','local',?,?)", (origin, self.descriptor(data)))
                db.execute("INSERT INTO backup_segment VALUES ('target',?,0,?)", (origin, data))
            self.assertEqual(library.generations('target'), (b'current', data))
        with db:
            db.execute("UPDATE backup_segment SET payload=NULL WHERE origin='app'")
        db.close()
        with self.assertRaises(AssertionError):
            library.generations('target')

    def test_segments_require_contiguous_ordinals_size_and_digest(self):
        text = 'a' * (256 * 1024 - 1) + '标题'
        self.add_row('seg', text)
        self.assertEqual(self.library().checkpoint('seg'), text)
        db = sqlite3.connect(self.database)
        for sql in ["UPDATE checkpoint_segment SET ordinal=2 WHERE ordinal=1",
                    "DELETE FROM checkpoint_segment WHERE ordinal=1",
                    "UPDATE checkpoint_segment SET payload=zeroblob(length(payload))",
                    "UPDATE document SET head_descriptor=zeroblob(48)"]:
            with self.subTest(sql=sql), db:
                db.execute(sql)
            with self.assertRaises(AssertionError):
                self.library().checkpoint('seg')
            with db:
                db.execute("DELETE FROM checkpoint_segment")
                db.execute("DELETE FROM document")
            self.add_row('seg', text)
        db.close()

    def test_reads_updated_checkpoint_from_wal_over_stale_main_database(self):
        self.add_row('wal-note', 'old')
        connection = sqlite3.connect(self.database)
        try:
            self.assertEqual(connection.execute('PRAGMA journal_mode=WAL').fetchone()[0], 'wal')
            data = b'wal checkpoint'
            connection.execute('UPDATE document SET head_descriptor=?', (self.descriptor(data),))
            connection.execute('UPDATE checkpoint_segment SET payload=?', (data,))
            connection.commit()
            self.assertTrue(Path(str(self.database) + '-wal').stat().st_size > 0)
            self.assertEqual(self.library().checkpoint('wal-note'), 'wal checkpoint')
        finally:
            connection.close()

    def test_rejects_unexpected_document_identity(self):
        self.add_row('../escape', 'checkpoint')
        with self.assertRaises(AssertionError):
            self.library().ids()

    def test_missing_database_is_distinct_from_empty_library(self):
        self.database.unlink()
        with self.assertRaises(FileNotFoundError):
            self.library().ids()

    def test_exactly_one_new_id_rejects_zero_multiple_or_removal(self):
        before = {'a', 'b'}
        self.assertEqual(one_new_id(before, {'a', 'b', 'c'}), 'c')
        for after in ({'a', 'b'}, {'a', 'b', 'c', 'd'}, {'a'}):
            with self.subTest(after=after), self.assertRaises(AssertionError):
                one_new_id(before, after)


if __name__ == '__main__':
    unittest.main()
