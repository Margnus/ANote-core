package dev.notecore.app

import java.io.File
import java.util.UUID
import org.json.JSONObject

/** Device evidence for SQLite rows larger than an Android CursorWindow. No-backup fixture. */
internal class SqliteLargeBlobHostChecks(private val context: android.content.Context) {
    fun verify(): String {
        // cacheDir may be purged by installd under storage pressure while the connection is open.
        val directory = File(context.noBackupFilesDir, "sqlite-large-blob-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val database = AlphaNoteDatabase(File(directory, "library.sqlite")) { 1_700_000_000_000L }
        val phases = JSONObject()
        var started = android.os.SystemClock.uptimeMillis()
        fun mark(name: String) {
            val now = android.os.SystemClock.uptimeMillis()
            phases.put(name, now - started)
            started = now
        }
        try {
            val id = "large-checkpoint"
            val first = ByteArray(17 * 1024 * 1024) { index -> (index * 31 + 7).toByte() }
            val second = first.copyOf().also { it[it.size - 1] = 0x51 }
            mark("fixture")
            check(database.save(id, "Large", 1, first)); mark("first_save")
            val loaded = checkNotNull(database.load(id))
            check(loaded.checkpoint.contentEquals(first)) { "First large checkpoint changed" }
            mark("first_load")
            check(database.save(id, "Large renamed", 2, second)); mark("second_save")
            check(!database.save(id, "Large renamed", 2, second)); mark("identical_retry")
            val reopened = checkNotNull(database.load(id))
            check(reopened.revision == 2L && reopened.checkpoint.contentEquals(second))
            mark("second_load")
            check(database.loadPrevious(id)?.checkpoint?.contentEquals(first) == true); mark("previous_load")
            database.restorePrevious(id); mark("restore")
            val restored = checkNotNull(database.load(id))
            check(restored.revision == 1L && restored.checkpoint.contentEquals(first))
            mark("restored_load")
            return JSONObject()
                .put("bytes", first.size)
                .put("first_reopen", true)
                .put("second_save_reopen", true)
                .put("previous_restore", true)
                .put("api", android.os.Build.VERSION.SDK_INT)
                .put("phases_ms", phases)
                .toString()
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }
}
