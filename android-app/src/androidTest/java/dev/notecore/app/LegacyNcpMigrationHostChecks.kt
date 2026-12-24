package dev.notecore.app

import android.app.Instrumentation
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Real Store/SQLite open of a seeded NCP in a fresh private alpha library. */
internal class LegacyNcpMigrationHostChecks(
    private val test: Instrumentation,
    private val context: Context,
) {
    private fun main(action: () -> Unit) = test.runOnMainSync(action)

    private fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        var done = false
        while (!done && SystemClock.uptimeMillis() < deadline) {
            main { done = predicate() }
            if (!done) SystemClock.sleep(20)
        }
        check(done) { "Legacy NCP store callback or owner retirement did not finish" }
    }

    fun verify(id: String, expectedSha256: String): String {
        check(isLocalPreviewDocumentId(id))
        val seeded = File(File(context.filesDir, "preview-notes"), "$id.ncp")
        val original = seeded.readBytes()
        val actualSha = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { byte ->
            Integer.toHexString(byte.toInt() and 0xff).padStart(2, '0')
        }
        check(actualSha == expectedSha256) { "Seeded NCP does not match the pinned fixture" }

        val directory = File(context.cacheDir, "legacy-ncp-${java.util.UUID.randomUUID()}")
        check(directory.mkdirs())
        val copied = File(directory, "$id.ncp")
        copied.writeBytes(original)
        val owners = mutableListOf<NoteStore>()
        try {
            lateinit var first: NoteStore
            main {
                first = NoteStore.isolated(context, directory, useSqlite = true)
                owners.add(first)
            }

            var listCalls = 0
            var rows: List<NoteSummary>? = null
            var listError: String? = null
            main {
                first.list { result, error ->
                    rows = result
                    listError = error
                    listCalls++
                }
            }
            await { listCalls == 1 }
            check(listError == null) { "Legacy catalog failed: $listError" }
            val listed = checkNotNull(rows).singleOrNull { it.id == id }
            check(listed != null && rows?.size == 1) { "Legacy NCP was not the sole catalog entry" }

            var openCalls = 0
            var opened: OpenedDocument? = null
            var openError: String? = null
            main {
                first.open(id) { result, error ->
                    opened = result
                    openError = error
                    openCalls++
                }
            }
            await { openCalls == 1 }
            check(openError == null && opened != null) { "Legacy NCP open failed: $openError" }
            val firstSnapshot = checkNotNull(opened).recovery
            check(opened?.persisted == true && firstSnapshot.pending == null)
            check(firstSnapshot.documentId == id && firstSnapshot.version == 11L)
            check(firstSnapshot.root.pageCount == 3)
            val strokeCount = firstSnapshot.root.pages().sumOf { page ->
                firstSnapshot.root.pageObjects(page.id).size
            }
            check(strokeCount == 3)
            check(listed?.title == firstSnapshot.title)

            main { check(first.beginOwnerRetirement() == StoreRetirementRequest.STARTED) }
            await { first.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            check(copied.readBytes().contentEquals(original))
            check(seeded.readBytes().contentEquals(original))

            // Once the source disappears, a new owner must read the migrated SQLite checkpoint.
            check(copied.renameTo(File(directory, "$id.ncp.source-preserved")))
            fun verifyReopen(unified: Boolean) {
                lateinit var reader: NoteStore
                main {
                    reader = NoteStore.isolated(context, directory, useSqlite = !unified, useUnifiedSqlite = unified)
                    owners.add(reader)
                }
                var reopenCalls = 0
                var reopened: OpenedDocument? = null
                var reopenError: String? = null
                main {
                    reader.open(id) { result, error ->
                        reopened = result
                        reopenError = error
                        reopenCalls++
                    }
                }
                await { reopenCalls == 1 }
                check(reopenError == null && reopened != null) { "Migrated SQLite reopen failed: $reopenError" }
                check(firstSnapshot.sameContent(checkNotNull(reopened).recovery))
                main { check(reader.beginOwnerRetirement() == StoreRetirementRequest.STARTED) }
                await { reader.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            }
            verifyReopen(unified = false)

            val databaseFile = File(directory, "alpha-library.sqlite")
            val database = SQLiteDatabase.openDatabase(
                databaseFile.path, null, SQLiteDatabase.OPEN_READONLY)
            var checkpointExact = false
            var originLegacy = false
            var revision = -1L
            var deletedAtNull = false
            var backupRows = -1
            var integrityOk = false
            database.use { db ->
                db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                    check(cursor.moveToFirst())
                    integrityOk = cursor.getString(0) == "ok"
                }
                db.rawQuery(
                    "SELECT checkpoint, origin, revision, deleted_at FROM note_document WHERE id = ?",
                    arrayOf(id),
                ).use { cursor ->
                    check(cursor.moveToFirst() && cursor.count == 1)
                    checkpointExact = cursor.getBlob(0).contentEquals(original)
                    originLegacy = cursor.getString(1) == "legacy-ncp"
                    revision = cursor.getLong(2)
                    deletedAtNull = cursor.isNull(3)
                }
                db.rawQuery("SELECT COUNT(*) FROM note_backup WHERE id = ?", arrayOf(id)).use { cursor ->
                    check(cursor.moveToFirst())
                    backupRows = cursor.getInt(0)
                }
            }
            check(integrityOk && checkpointExact && originLegacy && revision == 11L)
            check(deletedAtNull && backupRows == 0)
            check(seeded.readBytes().contentEquals(original))

            // Exercise the production adapter with the real alpha file, then with neither source.
            val journal = File(directory, "alpha-library.sqlite-journal")
            val journalBytes = if (journal.exists()) journal.readBytes() else null
            check(journalBytes == null || journalBytes.isEmpty()) { "Unexpected journal size: ${journalBytes?.size}" }
            val alphaBytes = databaseFile.readBytes()
            verifyReopen(unified = true)
            check(databaseFile.readBytes().contentEquals(alphaBytes))
            if (journalBytes != null) check(journal.readBytes().contentEquals(journalBytes))
            check(databaseFile.renameTo(File(directory, "alpha-library.sqlite.source-preserved")))
            verifyReopen(unified = true)
            check(seeded.readBytes().contentEquals(original))

            return JSONObject()
                .put("unified_reopened_without_sources", true)
                .put("alpha_journal_bytes", journalBytes?.size ?: -1)
                .put("api", android.os.Build.VERSION.SDK_INT)
                .put("revision", revision)
                .put("pages", firstSnapshot.root.pageCount)
                .put("strokes", strokeCount)
                .put("catalog_before_migration", true)
                .put("source_bytes_preserved", true)
                .put("checkpoint_bytes_exact", checkpointExact)
                .put("origin_legacy_ncp", originLegacy)
                .put("reopened_without_ncp", true)
                .put("deleted_at_null", deletedAtNull)
                .put("backup_rows", backupRows)
                .put("database_integrity_ok", integrityOk)
                .toString()
        } finally {
            owners.forEach { owner ->
                val request = runCatching {
                    var result: StoreRetirementRequest? = null
                    main {
                        if (owner.ownerRetirementStatus().phase != StoreOwnerPhase.RETIRED) {
                            result = owner.beginOwnerRetirement()
                        }
                    }
                    result
                }.getOrNull()
                if (request == StoreRetirementRequest.STARTED || request == StoreRetirementRequest.ALREADY_RETIRING) {
                    runCatching { await { owner.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED } }
                }
                runCatching { main { owner.stopTestBackend() } }
            }
            // On an injected/stalled read the worker may still own SQLite. Preserve that evidence
            // and avoid deleting under it; the cache-private directory is uniquely named.
            val allRetired = owners.all { owner ->
                runCatching {
                    var retired = false
                    main { retired = owner.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
                    retired
                }.getOrDefault(false)
            }
            if (allRetired) check(directory.deleteRecursively()) { "Legacy NCP test directory was not removed" }
        }
    }
}
