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
        self.database = self.directory / 'alpha-library.sqlite'
        connection = sqlite3.connect(self.database)
        connection.execute('CREATE TABLE note_document (id TEXT PRIMARY KEY, checkpoint BLOB NOT NULL)')
        connection.commit()
        connection.close()

    def tearDown(self):
        self.temporary.cleanup()

    def add_row(self, document_id, checkpoint):
        connection = sqlite3.connect(self.database)
        connection.execute('INSERT INTO note_document VALUES (?, ?)', (document_id, checkpoint.encode('utf-8')))
        connection.commit()
        connection.close()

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
            db.execute('CREATE TABLE note_backup (id TEXT PRIMARY KEY, checkpoint BLOB)')
            db.execute("INSERT INTO note_backup VALUES ('other', ?)", (b'wrong',))
        with self.assertRaises(AssertionError):
            library.generations('target')
        with db:
            db.execute("INSERT INTO note_backup VALUES ('target', ?)", (b'previous',))
        self.assertEqual(library.generations('target'), (b'current', b'previous'))
        with db:
            db.execute("UPDATE note_backup SET checkpoint = NULL WHERE id = 'target'")
        db.close()
        with self.assertRaises(AssertionError):
            library.generations('target')

    def test_reads_updated_checkpoint_from_wal_over_stale_main_database(self):
        connection = sqlite3.connect(self.database)
        try:
            connection.execute('INSERT INTO note_document VALUES (?, ?)', ('wal-note', b'old main checkpoint'))
            connection.commit()
            self.assertEqual(connection.execute('PRAGMA journal_mode=WAL').fetchone()[0], 'wal')
            connection.execute('UPDATE note_document SET checkpoint = ? WHERE id = ?',
                               ('wal checkpoint'.encode(), 'wal-note'))
            connection.commit()
            wal = self.database.with_name(self.database.name + '-wal')
            self.assertTrue(wal.is_file() and wal.stat().st_size > 0)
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
