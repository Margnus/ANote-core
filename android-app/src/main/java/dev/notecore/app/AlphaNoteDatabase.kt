package dev.notecore.app

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import dev.notecore.document.PagedPreviewCodec
import java.io.File
import java.io.IOException

internal data class RestoreVersion(val revision: Long, val modifiedAt: Long)

internal enum class NoteListScope { ACTIVE, TRASH }

internal class AlphaStoredNote(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val checkpoint: ByteArray,
    val deletedAt: Long?,
    val hasPrevious: Boolean,
)

internal class AlphaStoredRow(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val deletedAt: Long?,
    val hasPrevious: Boolean,
)

internal class AlphaBackupNote(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val checkpoint: ByteArray,
)

/**
 * Serial-worker-owned SQLite capability. One internal-alpha checkpoint per document plus one
 * previous saved generation; this is not the DEV-041 operation/resource schema.
 */
internal class AlphaNoteDatabase(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private var database: SQLiteDatabase? = null

    private fun open(): SQLiteDatabase {
        database?.takeIf { it.isOpen }?.let { return it }
        file.parentFile?.let { parent -> if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Database directory unavailable") }
        // The platform default handler can delete the entire library and retry with an
        // empty database. A missing row could then resurrect an older legacy NCP.
        val opened = SQLiteDatabase.openOrCreateDatabase(file.path, null) {
            throw SQLiteDatabaseCorruptException("Refusing to recreate a damaged note library")
        }
        try {
            opened.rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
            opened.rawQuery("PRAGMA synchronous=FULL", null).use { it.moveToFirst() }
            if (opened.version > SCHEMA_VERSION) throw IOException("Newer NoteCore database is not supported")
            opened.beginTransaction()
            try {
                if (opened.version < SCHEMA_VERSION) {
                    opened.execSQL("""
                        CREATE TABLE IF NOT EXISTS note_document (
                            id TEXT PRIMARY KEY NOT NULL,
                            title TEXT NOT NULL,
                            revision INTEGER NOT NULL CHECK(revision >= 0),
                            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
                            checkpoint BLOB NOT NULL,
                            deleted_at INTEGER,
                            origin TEXT NOT NULL CHECK(origin IN ('app', 'legacy-ncp'))
                        )
                    """.trimIndent())
                    opened.execSQL("""
                        CREATE TABLE IF NOT EXISTS note_backup (
                            id TEXT PRIMARY KEY NOT NULL,
                            title TEXT NOT NULL,
                            revision INTEGER NOT NULL CHECK(revision >= 0),
                            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
                            checkpoint BLOB NOT NULL,
                            backed_up_at INTEGER NOT NULL
                        )
                    """.trimIndent())
                    opened.execSQL("CREATE INDEX IF NOT EXISTS note_document_library ON note_document(deleted_at, modified_at DESC)")
                    opened.version = SCHEMA_VERSION
                }
                opened.setTransactionSuccessful()
            } finally {
                opened.endTransaction()
            }
            database = opened
            return opened
        } catch (error: Throwable) {
            opened.close()
            throw error
        }
    }

    private class StoredMetadata(
        val id: String,
        val title: String,
        val revision: Long,
        val modifiedAt: Long,
        val deletedAt: Long?,
        val hasPrevious: Boolean,
    )

    // Never project a whole checkpoint into CursorWindow: supported documents can exceed 16 MiB,
    // while Android's window is much smaller. Only metadata travels through this query.
    private fun query(db: SQLiteDatabase, id: String): StoredMetadata? {
        db.rawQuery("""
            SELECT d.id, d.title, d.revision, d.modified_at, d.deleted_at,
                   EXISTS(SELECT 1 FROM note_backup b WHERE b.id = d.id) AS has_previous
            FROM note_document d WHERE d.id = ?
        """.trimIndent(), arrayOf(id)).use { cursor ->
            return if (cursor.moveToFirst()) StoredMetadata(
                id = cursor.getString(0), title = cursor.getString(1), revision = cursor.getLong(2),
                modifiedAt = cursor.getLong(3),
                deletedAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                hasPrevious = cursor.getInt(5) != 0,
            ) else null
        }
    }

    fun contains(id: String): Boolean {
        val db = open()
        db.rawQuery("SELECT 1 FROM note_document WHERE id = ? LIMIT 1", arrayOf(id)).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    fun load(id: String): AlphaStoredNote? {
        val db = open()
        val current = query(db, id) ?: return null
        return AlphaStoredNote(
            current.id, current.title, current.revision, current.modifiedAt,
            readCheckpoint(db, DOCUMENT_TABLE, id), current.deletedAt, current.hasPrevious,
        )
    }

    fun loadPrevious(id: String): AlphaBackupNote? {
        val db = open()
        db.rawQuery("SELECT id, title, revision, modified_at FROM note_backup WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val note = AlphaBackupNote(
                cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3),
                readCheckpoint(db, BACKUP_TABLE, id),
            )
            return note
        }
    }

    fun rows(scope: NoteListScope, limit: Int): List<AlphaStoredRow> {
        require(limit > 0)
        val db = open()
        val selection = if (scope == NoteListScope.ACTIVE) "d.deleted_at IS NULL" else "d.deleted_at IS NOT NULL"
        val order = if (scope == NoteListScope.ACTIVE) "d.modified_at DESC" else "d.deleted_at DESC"
        db.rawQuery("""
            SELECT d.id, d.title, d.revision, d.modified_at, d.deleted_at,
                   EXISTS(SELECT 1 FROM note_backup b WHERE b.id = d.id) AS has_previous
            FROM note_document d WHERE $selection ORDER BY $order LIMIT ?
        """.trimIndent(), arrayOf(limit.toString())).use { cursor ->
            val rows = ArrayList<AlphaStoredRow>(minOf(limit, 64))
            while (cursor.moveToNext()) rows.add(readRow(cursor))
            return rows
        }
    }

    private fun readRow(cursor: Cursor): AlphaStoredRow = AlphaStoredRow(
        id = cursor.getString(0), title = cursor.getString(1), revision = cursor.getLong(2),
        modifiedAt = cursor.getLong(3),
        deletedAt = if (cursor.isNull(4)) null else cursor.getLong(4), hasPrevious = cursor.getInt(5) != 0,
    )

    private fun readCheckpoint(db: SQLiteDatabase, table: String, id: String): ByteArray {
        require(table == DOCUMENT_TABLE || table == BACKUP_TABLE)
        val size = db.rawQuery("SELECT length(checkpoint) FROM $table WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) throw NoSuchElementException("Checkpoint not found: $id")
            val length = cursor.getLong(0)
            if (length > PagedPreviewCodec.MAX_UTF8_BYTES) throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
            length.toInt()
        }
        val bytes = ByteArray(size)
        var offset = 1 // SQLite substr() is one-based.
        while (offset <= size) {
            val expected = minOf(CHECKPOINT_CHUNK_BYTES, size - offset + 1)
            val chunk = db.rawQuery(
                "SELECT substr(checkpoint, ?, ?) FROM $table WHERE id = ?",
                arrayOf(offset.toString(), CHECKPOINT_CHUNK_BYTES.toString(), id),
            ).use { cursor ->
                if (!cursor.moveToFirst()) throw IOException("Checkpoint disappeared while reading: $id")
                cursor.getBlob(0)
            }
            if (chunk.size != expected) throw IOException("Short checkpoint chunk for $id: ${chunk.size} != $expected")
            System.arraycopy(chunk, 0, bytes, offset - 1, chunk.size)
            offset += chunk.size
        }
        return bytes
    }

    private fun documentValues(title: String, revision: Long, modifiedAt: Long, checkpoint: ByteArray): ContentValues =
        ContentValues().apply {
            put("title", title); put("revision", revision); put("modified_at", modifiedAt)
            put("checkpoint", checkpoint)
        }

    private fun sameCheckpoint(db: SQLiteDatabase, id: String, checkpoint: ByteArray): Boolean {
        db.compileStatement("SELECT checkpoint = ? FROM note_document WHERE id = ?").use { statement ->
            statement.bindBlob(1, checkpoint)
            statement.bindString(2, id)
            return statement.simpleQueryForLong() != 0L
        }
    }

    /** Copies the current BLOB without projecting it through a CursorWindow. */
    private fun copyCurrentToBackup(db: SQLiteDatabase, id: String, backedUpAt: Long) {
        db.compileStatement("""
            INSERT OR REPLACE INTO note_backup
                (id, title, revision, modified_at, checkpoint, backed_up_at)
            SELECT id, title, revision, modified_at, checkpoint, ?
            FROM note_document WHERE id = ?
        """.trimIndent()).use { statement ->
            statement.bindLong(1, backedUpAt)
            statement.bindString(2, id)
            check(statement.executeUpdateDelete() == 1) { "Document disappeared before backup: $id" }
        }
    }

    // A restore can reuse a content revision. Keep the v1 list timestamp strictly
    // increasing per document even across clock rollback and immediate edits.
    private fun nextModifiedAt(current: StoredMetadata, now: Long): Long {
        check(current.modifiedAt < Long.MAX_VALUE) { "Document modification clock exhausted" }
        return maxOf(now, current.modifiedAt + 1)
    }

    /** Returns false for an identical retry; that retry must not replace the previous generation. */
    fun save(id: String, title: String, revision: Long, checkpoint: ByteArray): Boolean {
        val db = open()
        val now = clock()
        db.beginTransaction()
        try {
            val current = query(db, id)
            var changed = true
            if (current == null) {
                val values = documentValues(title, revision, now, checkpoint).apply {
                    put("id", id); put("origin", ORIGIN_APP)
                }
                check(db.insertOrThrow(DOCUMENT_TABLE, null, values) != -1L)
            } else {
                if (current.deletedAt != null) throw IllegalStateException("Restore $id from trash before saving")
                if (current.revision > revision) throw IllegalStateException("Refusing stale checkpoint for $id")
                if (sameCheckpoint(db, id, checkpoint)) {
                    changed = false
                } else {
                    copyCurrentToBackup(db, id, now)
                    val values = documentValues(title, revision, nextModifiedAt(current, now), checkpoint)
                    check(db.update(DOCUMENT_TABLE, values, "id = ?", arrayOf(id)) == 1)
                }
            }
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    fun insertLegacyIfAbsent(id: String, title: String, revision: Long, modifiedAt: Long, checkpoint: ByteArray): Boolean {
        val db = open()
        db.beginTransaction()
        try {
            if (query(db, id) != null) {
                db.setTransactionSuccessful()
                return false
            }
            val values = documentValues(title, revision, modifiedAt, checkpoint).apply {
                put("id", id); put("origin", ORIGIN_LEGACY); putNull("deleted_at")
            }
            val inserted = db.insertWithOnConflict(DOCUMENT_TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    fun setDeleted(id: String, deleted: Boolean) {
        val db = open()
        val values = ContentValues().apply {
            if (deleted) put("deleted_at", clock()) else putNull("deleted_at")
        }
        db.beginTransaction()
        try {
            check(db.update("note_document", values, "id = ?", arrayOf(id)) == 1) { "Document not found: $id" }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Returns false when [expected] no longer matches; the transaction is rolled back. */
    fun restorePrevious(id: String, expected: RestoreVersion? = null): Boolean {
        val db = open()
        val now = clock()
        db.execSQL("""
            CREATE TEMP TABLE IF NOT EXISTS note_restore_swap (
                id TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                revision INTEGER NOT NULL,
                modified_at INTEGER NOT NULL,
                checkpoint BLOB NOT NULL
            )
        """.trimIndent())
        db.beginTransaction()
        try {
            val current = query(db, id) ?: throw NoSuchElementException("Document not found: $id")
            if (current.deletedAt != null) throw IllegalStateException("Restore the note from trash before restoring content")
            if (expected != null && (current.revision != expected.revision || current.modifiedAt != expected.modifiedAt)) return false
            db.execSQL("DELETE FROM temp.note_restore_swap")
            db.compileStatement("""
                INSERT INTO temp.note_restore_swap(id, title, revision, modified_at, checkpoint)
                SELECT id, title, revision, modified_at, checkpoint FROM note_backup WHERE id = ?
            """.trimIndent()).use { held ->
                held.bindString(1, id)
                if (held.executeUpdateDelete() != 1) throw NoSuchElementException("No previous saved version: $id")
            }
            // Hold the previous generation in the temp table before replacing the backup with current.
            copyCurrentToBackup(db, id, now)
            db.compileStatement("""
                UPDATE note_document SET
                    title = (SELECT title FROM temp.note_restore_swap WHERE id = ?),
                    revision = (SELECT revision FROM temp.note_restore_swap WHERE id = ?),
                    modified_at = ?,
                    checkpoint = (SELECT checkpoint FROM temp.note_restore_swap WHERE id = ?)
                WHERE id = ?
            """.trimIndent()).use { update ->
                update.bindString(1, id)
                update.bindString(2, id)
                update.bindLong(3, nextModifiedAt(current, now))
                update.bindString(4, id)
                update.bindString(5, id)
                check(update.executeUpdateDelete() == 1) { "Document disappeared during restore: $id" }
            }
            db.execSQL("DELETE FROM temp.note_restore_swap")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    fun close() {
        database?.close()
        database = null
    }

    private companion object {
        const val SCHEMA_VERSION = 1
        const val DOCUMENT_TABLE = "note_document"
        const val BACKUP_TABLE = "note_backup"
        const val CHECKPOINT_CHUNK_BYTES = 64 * 1024
        const val ORIGIN_APP = "app"
        const val ORIGIN_LEGACY = "legacy-ncp"
    }
}
