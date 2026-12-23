package dev.notecore.app.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import dev.notecore.storage.SqlResultSet
import dev.notecore.storage.SqlRow
import dev.notecore.storage.SqlValue
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.UnifiedSqlConnection
import dev.notecore.storage.UnifiedStorageException
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.io.IOException

/**
 * Android `SQLiteDatabase` implementation of [UnifiedSqlConnection] (ADR-0026).
 *
 * Refuses Android's default destructive corruption handler so a damaged library is never
 * silently replaced with an empty database.
 */
internal class AndroidUnifiedSqlDatabase(private val file: File) : UnifiedSqlConnection {
    private var database: SQLiteDatabase? = null

    private fun open(): SQLiteDatabase {
        database?.takeIf { it.isOpen }?.let { return it }
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw UnifiedStorageException(
                StorageFailure.DISK_FULL,
                "Unable to create database directory: ${parent.path}"
            )
        }
        val opened = try {
            SQLiteDatabase.openOrCreateDatabase(file.path, null) {
                throw SQLiteDatabaseCorruptException("Refusing to recreate a damaged unified database")
            }
        } catch (error: SQLiteDatabaseCorruptException) {
            throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, error.message ?: "Database corrupt", error)
        } catch (error: SQLiteFullException) {
            throw UnifiedStorageException(StorageFailure.DISK_FULL, error.message ?: "Database storage full", error)
        } catch (error: SQLiteDatabaseLockedException) {
            throw UnifiedStorageException(StorageFailure.BUSY_TIMEOUT, error.message ?: "Database locked", error)
        } catch (error: SQLiteException) {
            throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, error.message ?: "SQLite open failed", error)
        }
        database = opened
        return opened
    }

    override fun configurePragmas() {
        val db = open()
        wrapSqlite {
            db.rawQuery("PRAGMA busy_timeout = ${UnifiedStorageSchema.BUSY_TIMEOUT_MS}", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA journal_mode = WAL", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA synchronous = FULL", null).use { it.moveToFirst() }
            db.execSQL("PRAGMA foreign_keys = ON")
        }
    }

    override fun userVersion(): Int = wrapSqlite { open().version }

    override fun setUserVersion(version: Int) = wrapSqlite {
        open().version = version
    }

    override fun exec(sql: String) = wrapSqlite {
        open().execSQL(sql)
    }

    override fun query(sql: String, args: List<SqlValue>): SqlResultSet = wrapSqlite {
        val db = open()
        // Android rawQuery accepts only String args; keep exact BLOB/Integer binding through a
        // safe conversion when only scalar text/integer/null args are present.
        val stringArgs = Array(args.size) { index ->
            when (val value = args[index]) {
                SqlValue.Null -> ""
                is SqlValue.Integer -> value.value.toString()
                is SqlValue.Text -> value.value
                is SqlValue.Blob -> throw IllegalArgumentException("BLOB arguments are not supported in Android rawQuery")
            }
        }
        if (args.any { it === SqlValue.Null }) {
            throw IllegalArgumentException("Null arguments in Android rawQuery must be expressed in SQL (IS NULL)")
        }
        val cursor = db.rawQuery(sql, stringArgs)
        CursorResultSet(cursor)
    }

    override fun executeUpdate(sql: String, args: List<SqlValue>): Int = wrapSqlite {
        val db = open()
        db.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                val bindIndex = index + 1
                when (value) {
                    SqlValue.Null -> statement.bindNull(bindIndex)
                    is SqlValue.Integer -> statement.bindLong(bindIndex, value.value)
                    is SqlValue.Text -> statement.bindString(bindIndex, value.value)
                    is SqlValue.Blob -> statement.bindBlob(bindIndex, value.value)
                }
            }
            statement.executeUpdateDelete()
        }
    }

    override fun <T> inImmediateTransaction(block: () -> T): T = wrapSqlite {
        val db = open()
        // Android beginTransactionNonExclusive() maps to BEGIN IMMEDIATE under WAL.
        db.beginTransactionNonExclusive()
        try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    override fun <T> inReadSnapshot(block: () -> T): T = wrapSqlite {
        val db = open()
        // API 26 lacks beginTransactionReadOnly(); use an immediate transaction on the serial
        // single-process worker so metadata, segment, and manifest reads share one exact snapshot.
        db.beginTransactionNonExclusive()
        try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        database?.close()
        database = null
    }

    private inline fun <T> wrapSqlite(block: () -> T): T = try {
        block()
    } catch (error: UnifiedStorageException) {
        throw error
    } catch (error: SQLiteDatabaseCorruptException) {
        throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, error.message ?: "SQLite corrupt", error)
    } catch (error: SQLiteFullException) {
        throw UnifiedStorageException(StorageFailure.DISK_FULL, error.message ?: "SQLite disk full", error)
    } catch (error: SQLiteDatabaseLockedException) {
        throw UnifiedStorageException(StorageFailure.BUSY_TIMEOUT, error.message ?: "SQLite busy timeout", error)
    } catch (error: SQLiteException) {
        throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, error.message ?: "SQLite error", error)
    } catch (error: IOException) {
        throw UnifiedStorageException(StorageFailure.OUTCOME_UNKNOWN, error.message ?: "Storage IO error", error)
    }

    private class CursorResultSet(private val cursor: Cursor) : SqlResultSet {
        override val row: SqlRow = object : SqlRow {
            override fun isNull(index: Int): Boolean = cursor.isNull(index)
            override fun getLong(index: Int): Long = cursor.getLong(index)
            override fun getString(index: Int): String = cursor.getString(index)
            override fun getBlob(index: Int): ByteArray = cursor.getBlob(index)
        }

        override fun next(): Boolean = cursor.moveToNext()

        override fun close() {
            cursor.close()
        }
    }
}
