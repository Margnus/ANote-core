package dev.notecore.storage

/**
 * Pure Kotlin synchronous SQLite port for the unified production store (ADR-0026).
 *
 * Platform adapters implement this over native SQLite (Android `SQLiteDatabase`,
 * Apple C `sqlite3`, or host test engines) without leaking platform types into `commonMain`.
 */
sealed interface SqlValue {
    data object Null : SqlValue
    data class Integer(val value: Long) : SqlValue
    data class Text(val value: String) : SqlValue
    data class Blob(val value: ByteArray) : SqlValue {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Blob && value.contentEquals(other.value))

        override fun hashCode(): Int = value.contentHashCode()
    }
}

interface SqlRow {
    fun isNull(index: Int): Boolean
    fun getLong(index: Int): Long
    fun getString(index: Int): String
    fun getBlob(index: Int): ByteArray
}

interface SqlResultSet {
    fun next(): Boolean
    val row: SqlRow
    fun close()
}

inline fun <T> SqlResultSet.use(block: (SqlResultSet) -> T): T {
    var primary: Throwable? = null
    try {
        return block(this)
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        if (primary == null) {
            close()
        } else {
            try {
                close()
            } catch (closeError: Throwable) {
                primary.addSuppressed(closeError)
            }
        }
    }
}

interface UnifiedSqlConnection {
    /** Apply WAL, synchronous=FULL, foreign_keys=ON, busy_timeout=5000 before transactions. */
    fun configurePragmas()
    fun userVersion(): Int
    fun setUserVersion(version: Int)
    fun exec(sql: String)
    fun query(sql: String, args: List<SqlValue> = emptyList()): SqlResultSet
    fun executeUpdate(sql: String, args: List<SqlValue> = emptyList()): Int
    fun <T> inImmediateTransaction(block: () -> T): T
    fun <T> inReadSnapshot(block: () -> T): T
    fun close()
}

class UnifiedStorageException(
    val failure: StorageFailure,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

fun interface StorageClock {
    fun nowMillis(): Long
}

fun interface Sha256Digest {
    /** Must return 64 lowercase hex characters. */
    fun sha256Hex(bytes: ByteArray): String
}
