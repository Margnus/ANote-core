package dev.notecore.app

import java.io.File
import java.util.UUID
import org.json.JSONObject

/** Device evidence for SQLite rows larger than an Android CursorWindow. No-backup fixture. */
internal class SqliteLargeBlobHostChecks(private val context: android.content.Context) {
    // Never keep expected payloads live while allocating another 17 MiB read.
    // Both versions differ only at the last byte, so a prefix-only check cannot pass.
    private val size = 17 * 1024 * 1024
    private val id = "large-checkpoint"

    private fun writeVersion(database: AlphaNoteDatabase, second: Boolean, retry: Boolean = false) {
        val payload = ByteArray(size) { index -> (index * 31 + 7).toByte() }
        if (second) payload[payload.lastIndex] = 0x51
        val changed = database.save(id, if (second) "Large renamed" else "Large",
            if (second) 2L else 1L, payload)
        check(changed != retry)
    }

    private fun verifyVersion(database: AlphaNoteDatabase, second: Boolean, backup: Boolean = false) {
        val revision = if (second) 2L else 1L
        val bytes = if (backup) {
            checkNotNull(database.loadPrevious(id)).also { check(it.revision == revision) }.checkpoint
        } else {
            checkNotNull(database.load(id)).also { check(it.revision == revision) }.checkpoint
        }
        check(bytes.size == size)
        for (i in bytes.indices) {
            val expected = if (second && i == bytes.lastIndex) 0x51 else (i * 31 + 7) and 0xff
            check(bytes[i] == expected.toByte()) { "Checkpoint mismatch at $i" }
        }
    }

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
            writeVersion(database, second = false); mark("first_save")
            database.close()
            verifyVersion(database, second = false); mark("first_load")
            writeVersion(database, second = true); mark("second_save")
            writeVersion(database, second = true, retry = true); mark("identical_retry")
            database.close()
            verifyVersion(database, second = true); mark("second_load")
            verifyVersion(database, second = false, backup = true); mark("previous_load")
            check(database.restorePrevious(id)); mark("restore")
            database.close()
            verifyVersion(database, second = false); mark("restored_load")
            verifyVersion(database, second = true, backup = true); mark("swapped_backup_load")
            return JSONObject()
                .put("bytes", size)
                .put("max_heap_bytes", Runtime.getRuntime().maxMemory())
                .put("swapped_backup_verified", true)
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
