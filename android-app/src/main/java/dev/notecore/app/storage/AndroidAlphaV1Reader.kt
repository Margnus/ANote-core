package dev.notecore.app.storage

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import dev.notecore.storage.AlphaV1RawBackupRow
import dev.notecore.storage.AlphaV1RawCurrentRow
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.UnifiedStorageException
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class AlphaV1ReadSnapshot(
    val currents: List<AlphaV1RawCurrentRow>,
    val backups: List<AlphaV1RawBackupRow>
)

/**
 * Strictly read-only reader for legacy Android `alpha-library.sqlite` v1 databases.
 *
 * Refuses WAL/SHM and nonempty rollback journals before opening, enables `PRAGMA query_only = ON`, and reads
 * BLOB checkpoints in 64 KiB `substr()` slices to stay safely under Android's CursorWindow limit.
 */
internal object AndroidAlphaV1Reader {
    private const val EXPECTED_SCHEMA_VERSION = 1
    private const val BLOB_SLICE_BYTES = 64 * 1024

    fun readAll(file: File): AlphaV1ReadSnapshot {
        requireNoSidecars(file)
        val db = try {
            SQLiteDatabase.openDatabase(
                file.path,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) {
                throw SQLiteDatabaseCorruptException("Refusing to repair alpha-v1 source database")
            }
        } catch (error: Exception) {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Failed to open alpha-v1 database read-only: ${file.name}",
                error
            )
        }
        try {
            db.rawQuery("PRAGMA query_only = ON", null).use { it.moveToFirst() }
            if (db.version != EXPECTED_SCHEMA_VERSION) {
                throw UnifiedStorageException(
                    StorageFailure.UNSUPPORTED_SCHEMA,
                    "Unsupported alpha-v1 user_version: ${db.version}"
                )
            }
            val currents = ArrayList<AlphaV1RawCurrentRow>()
            db.rawQuery(
                "SELECT id, title, revision, modified_at, deleted_at, origin FROM note_document ORDER BY id ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    currents.add(
                        AlphaV1RawCurrentRow(
                            id = id,
                            title = cursor.getString(1),
                            revision = cursor.getLong(2),
                            modifiedAt = cursor.getLong(3),
                            checkpointBytes = readBlobChunked(db, "note_document", id),
                            deletedAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                            alphaOrigin = cursor.getString(5)
                        )
                    )
                }
            }
            val backups = ArrayList<AlphaV1RawBackupRow>()
            db.rawQuery(
                "SELECT id, title, revision, modified_at, backed_up_at FROM note_backup ORDER BY id ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    backups.add(
                        AlphaV1RawBackupRow(
                            id = id,
                            title = cursor.getString(1),
                            revision = cursor.getLong(2),
                            modifiedAt = cursor.getLong(3),
                            checkpointBytes = readBlobChunked(db, "note_backup", id),
                            backedUpAt = cursor.getLong(4)
                        )
                    )
                }
            }
            return AlphaV1ReadSnapshot(currents, backups)
        } finally {
            db.close()
            requireNoSidecars(file)
        }
    }

    private fun requireNoSidecars(file: File) {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val sidecar = File(file.path + suffix)
            val path = sidecar.toPath()
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue
            // API 26 TRUNCATE leaves an empty journal after a clean commit. Never remove it.
            if (suffix == "-journal" && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.size(path) == 0L) continue
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Unexpected SQLite sidecar alongside alpha-v1 source: ${sidecar.name}"
            )
        }
    }

    private fun readBlobChunked(db: SQLiteDatabase, table: String, id: String): ByteArray {
        val total = db.rawQuery("SELECT length(checkpoint) FROM $table WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("Missing checkpoint row in $table for $id")
            val len = cursor.getLong(0)
            if (len <= 0L || len > UnifiedStorageSchema.MAX_BODY_BYTES) {
                throw UnifiedStorageException(StorageFailure.SEGMENT_CAPACITY, "Invalid checkpoint size: $len")
            }
            len.toInt()
        }
        val out = ByteArray(total)
        var offset = 1 // SQLite substr() is 1-based.
        while (offset <= total) {
            val expected = minOf(BLOB_SLICE_BYTES, total - offset + 1)
            val chunk = db.rawQuery(
                "SELECT substr(checkpoint, ?, ?) FROM $table WHERE id = ?",
                arrayOf(offset.toString(), expected.toString(), id)
            ).use { cursor ->
                if (!cursor.moveToFirst()) throw IOException("Checkpoint disappeared while reading $table/$id")
                cursor.getBlob(0)
            }
            if (chunk.size != expected) {
                throw IOException("Short BLOB slice for $table/$id: ${chunk.size} != $expected")
            }
            System.arraycopy(chunk, 0, out, offset - 1, chunk.size)
            offset += chunk.size
        }
        return out
    }
}
