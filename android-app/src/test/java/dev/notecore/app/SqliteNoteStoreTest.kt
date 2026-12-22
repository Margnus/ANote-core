package dev.notecore.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import dev.notecore.document.PagedPreviewNotebook
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SqliteNoteStoreTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(done(), "Storage owner did not finish the requested operation")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun stop(store: NoteStore) {
        // Worker stopping alone leaves the long-lived SQLite connection open. Only a quiescent ACTIVE
        // owner can request retirement without triggering a capture or getting stuck on retry ledger
        // entries. Wait for RETIRED in that case; failed assertions that retain work use the previous
        // worker-only cleanup and are not claimed to have closed the database.
        val status = store.ownerRetirementStatus()
        val retirementRequested = status.phase == StoreOwnerPhase.ACTIVE &&
            store.activeDocumentId == null && status.pendingWrites == 0 &&
            store.beginOwnerRetirement() == StoreRetirementRequest.STARTED
        store.stopTestBackend()
        until {
            val current = store.ownerRetirementStatus()
            if (retirementRequested) current.phase == StoreOwnerPhase.RETIRED else current.workerStopped
        }
    }

    private fun closeCleanly(store: NoteStore) {
        assertEquals(StoreRetirementRequest.STARTED, store.beginOwnerRetirement())
        until { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
    }

    private fun savedReleasedNote(store: NoteStore, title: String): PagedPreviewNotebook {
        val note = store.create()
        assertTrue(note.rename(title))
        var saved = false
        assertTrue(store.save(note.captureRecovery()) { _, failure ->
            assertNull(failure); saved = true
        })
        until { saved && store.ownerRetirementStatus().pendingWrites == 0 }
        assertTrue(store.releaseActive(note))
        return note
    }

    private fun checkpointBytes(databaseFile: File, table: String, id: String): ByteArray {
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT checkpoint FROM $table WHERE id = ?", arrayOf(id)).use { cursor ->
                assertTrue(cursor.moveToFirst(), "Missing checkpoint in $table")
                return cursor.getBlob(0)
            }
        }
    }

    private fun revision(databaseFile: File, id: String): Long {
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT revision FROM note_document WHERE id = ?", arrayOf(id)).use { cursor ->
                assertTrue(cursor.moveToFirst(), "Missing document row")
                return cursor.getLong(0)
            }
        }
    }

    @Test fun saveAckLibraryRenameSearchTrashAndNewOwnerReopenUseSqlite() {
        val directory = Files.createTempDirectory("sqlite-store-").toFile()
        val first = NoteStore.isolated(context, directory, useSqlite = true)
        var firstStopped = false
        var second: NoteStore? = null
        try {
            val note = first.create()
            assertTrue(note.rename("Original title"))
            var saved = false
            var saveError: String? = "pending"
            assertTrue(first.save(note.captureRecovery()) { _, failure -> saved = true; saveError = failure })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }
            assertNull(saveError)
            assertTrue(first.releaseActive(note))
            assertTrue(File(directory, "alpha-library.sqlite").isFile)

            var listed: List<NoteSummary>? = null
            first.list(NoteLibraryFilter(query = "original")) { rows, failure ->
                assertNull(failure); listed = rows
            }
            until { listed != null }
            assertEquals(listOf(note.documentId), listed.orEmpty().map { it.id })

            var renamed = false
            var renameError: String? = "pending"
            first.renameStored(note.documentId, "Renamed title") { failure -> renamed = true; renameError = failure }
            until { renamed }
            assertNull(renameError)

            var opened: OpenedDocument? = null
            var openDone = false
            var openError: String? = "pending"
            first.open(note.documentId) { document, failure -> opened = document; openError = failure; openDone = true }
            until { openDone }
            assertNull(openError)
            assertEquals("Renamed title", opened?.root?.title)

            var trashed = false
            var trashError: String? = "pending"
            first.setTrashed(note.documentId, true) { failure -> trashed = true; trashError = failure }
            until { trashed }
            assertNull(trashError)
            var active: List<NoteSummary>? = null
            first.list { rows, failure -> assertNull(failure); active = rows }
            until { active != null }
            assertTrue(active.orEmpty().isEmpty())

            var restored = false
            first.setTrashed(note.documentId, false) { failure -> restored = true; assertNull(failure) }
            until { restored }

            stop(first)
            firstStopped = true
            second = NoteStore.isolated(context, directory, useSqlite = true)
            var reopened: OpenedDocument? = null
            second.open(note.documentId) { document, failure -> reopened = document; assertNull(failure) }
            until { reopened != null }
            assertEquals("Renamed title", reopened?.root?.title)
            assertEquals(note.documentId, reopened?.root?.id?.value)
        } finally {
            if (!firstStopped) stop(first)
            second?.let { stop(it) }
            directory.deleteRecursively()
        }
    }

    @Test fun persistedPendingRecoveryBlocksPreviousRestoreAfterReleaseAndRestart() {
        val directory = Files.createTempDirectory("sqlite-pending-restore-").toFile()
        val first = NoteStore.isolated(context, directory, useSqlite = true)
        var firstStopped = false
        var second: NoteStore? = null
        try {
            val id = "pending-restore"
            val seed = PagedPreviewNotebook.create(id, "Pending base", "pending-seed")
            val root = seed.snapshot()
            assertTrue(seed.retire())
            var armed = false
            var probing = false
            lateinit var note: PagedPreviewNotebook
            note = PagedPreviewNotebook(root, "pending-session") {
                if (armed && !probing) {
                    probing = true
                    val hasPending = try { note.hasPendingStroke } finally { probing = false }
                    if (hasPending) {
                        armed = false
                        throw IllegalStateException("Synthetic unavailable commit owner")
                    }
                }
            }
            first.attachActive(note)

            var saved = false
            assertTrue(first.save(note.captureRecovery()) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(note.rename("Pending second"))
            saved = false
            assertTrue(first.save(note.captureRecovery()) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }

            assertTrue(note.beginStroke(10.0, 10.0, .5f, 10))
            armed = true
            assertFailsWith<IllegalStateException> { note.endStroke(20.0, 20.0, .5f, 20) }
            assertTrue(note.hasPendingStroke)
            val recovery = note.captureRecovery()
            saved = false
            assertTrue(first.save(recovery) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(first.releaseActive(note))

            val databaseFile = File(directory, "alpha-library.sqlite")
            val pendingBefore = checkpointBytes(databaseFile, "note_document", id)
            val previousBefore = checkpointBytes(databaseFile, "note_backup", id)
            var restoreDone = false
            var restoreError: String? = null
            first.restorePrevious(id) { failure -> restoreDone = true; restoreError = failure }
            until { restoreDone }
            assertTrue(restoreError.orEmpty().contains("尚未提交"))
            assertContentEquals(pendingBefore, checkpointBytes(databaseFile, "note_document", id))
            assertContentEquals(previousBefore, checkpointBytes(databaseFile, "note_backup", id))

            stop(first)
            firstStopped = true
            second = NoteStore.isolated(context, directory, useSqlite = true)
            var restartDone = false
            var restartError: String? = null
            second.restorePrevious(id) { failure -> restartDone = true; restartError = failure }
            until { restartDone }
            assertTrue(restartError.orEmpty().contains("尚未提交"))
            assertContentEquals(pendingBefore, checkpointBytes(databaseFile, "note_document", id))
            assertContentEquals(previousBefore, checkpointBytes(databaseFile, "note_backup", id))

            var opened: OpenedDocument? = null
            var openDone = false
            second.open(id) { document, failure ->
                assertNull(failure); opened = document; openDone = true
            }
            until { openDone }
            val adopted = assertNotNull(opened)
            assertNotNull(adopted.recovery.pending)
            val recovered = assertNotNull(PagedPreviewNotebook.openRecovery(adopted.recovery, "pending-resume").notebook)
            assertTrue(recovered.retryPendingStroke())
            assertEquals(1, recovered.totalStrokeCount)
            second.attachActive(recovered)
            saved = false
            assertTrue(second.save(recovered.capture()) { _, failure -> assertNull(failure); saved = true })
            until { saved && second.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(second.releaseActive(recovered))

            var committed: OpenedDocument? = null
            var committedOpenDone = false
            second.open(id) { document, failure ->
                assertNull(failure); committed = document; committedOpenDone = true
            }
            until { committedOpenDone }
            assertEquals(1, assertNotNull(committed).root.scene.objectCount)
            assertNull(committed?.recovery?.pending)
        } finally {
            if (!firstStopped) stop(first)
            second?.let { stop(it) }
            directory.deleteRecursively()
        }
    }

    @Test fun restorePreviousUsesListedRevisionForRepeatedOldRequest() {
        val directory = Files.createTempDirectory("sqlite-restore-revision-store-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = store.create()
            assertTrue(note.rename("First"))
            var saved = false
            assertTrue(store.save(note.captureRecovery()) { _, failure ->
                assertNull(failure); saved = true
            })
            until { saved && store.ownerRetirementStatus().pendingWrites == 0 }

            assertTrue(note.rename("Second"))
            saved = false
            assertTrue(store.save(note.captureRecovery()) { _, failure ->
                assertNull(failure); saved = true
            })
            until { saved && store.ownerRetirementStatus().pendingWrites == 0 }
            val late = note.captureRecovery()
            assertTrue(store.releaseActive(note))

            var listed: List<NoteSummary>? = null
            store.list(NoteLibraryFilter()) { rows, failure ->
                assertNull(failure); listed = rows
            }
            until { listed != null }
            val oldRow = assertNotNull(listed).single()

            var firstDone = false
            var firstError: String? = "pending"
            store.restorePrevious(oldRow) { failure ->
                firstDone = true; firstError = failure
            }
            until { firstDone }
            assertNull(firstError)

            var refused = false
            assertTrue(!store.save(late) { _, failure -> refused = failure != null })
            until { refused }
            assertTrue(store.saveStates().isEmpty())

            var repeatedDone = false
            var repeatedError: String? = null
            store.restorePrevious(oldRow) { failure ->
                repeatedDone = true; repeatedError = failure
            }
            until { repeatedDone }
            assertTrue(repeatedError.orEmpty().contains("保存版本已变化"))
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun invalidRenameIsKnownPreWriteRefusalAndKeepsListedRevision() {
        val directory = Files.createTempDirectory("sqlite-invalid-rename-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "Original title")

            var listed: List<NoteSummary>? = null
            store.list { rows, failure -> assertNull(failure); listed = rows }
            until { listed != null }
            val before = assertNotNull(assertNotNull(listed).single())

            var renameDone = false
            var renameError: String? = null
            store.renameStored(note.documentId, "\uD800") { failure ->
                renameDone = true; renameError = failure
            }
            until { renameDone }
            assertEquals("操作参数无效，请检查后重试", renameError)

            listed = null
            store.list { rows, failure -> assertNull(failure); listed = rows }
            until { listed != null }
            val after = assertNotNull(assertNotNull(listed).single())
            assertEquals(before.title, after.title)
            assertEquals(before.revision, after.revision)
            closeCleanly(store)
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun renameFailureDuringWriteRemainsOutcomeUnknownWithoutAutomaticRetry() {
        val directory = Files.createTempDirectory("sqlite-rename-write-failure-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "Original title")
            SQLiteDatabase.openDatabase(File(directory, "alpha-library.sqlite").path, null,
                SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("""
                    CREATE TRIGGER synthetic_rename_write_failure
                    BEFORE UPDATE ON note_document
                    BEGIN
                        SELECT RAISE(ABORT, 'synthetic rename write failure');
                    END
                """.trimIndent())
            }

            var callbacks = 0
            var renameError: String? = null
            store.renameStored(note.documentId, "Committed title") { failure ->
                callbacks++; renameError = failure
            }
            until { callbacks == 1 }
            assertTrue(renameError.orEmpty().contains("无法确认重命名是否已提交"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, callbacks)
            closeCleanly(store)
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun restoreWithoutPreviousGenerationIsKnownPreWriteRefusal() {
        val directory = Files.createTempDirectory("sqlite-restore-missing-previous-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "Only generation")
            val databaseFile = File(directory, "alpha-library.sqlite")
            val currentBefore = checkpointBytes(databaseFile, "note_document", note.documentId)
            val revisionBefore = revision(databaseFile, note.documentId)

            var restoreDone = false
            var restoreError: String? = null
            store.restorePrevious(note.documentId) { failure ->
                restoreDone = true; restoreError = failure
            }
            until { restoreDone }
            assertTrue(restoreError.orEmpty().contains("没有可恢复的上一版本"), restoreError)
            assertTrue(restoreError.orEmpty().contains("未交换"), restoreError)
            assertContentEquals(currentBefore, checkpointBytes(databaseFile, "note_document", note.documentId))
            assertEquals(revisionBefore, revision(databaseFile, note.documentId))
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun corruptPreviousGenerationIsKnownPreWriteRefusalAndCannotSwap() {
        val directory = Files.createTempDirectory("sqlite-restore-corrupt-previous-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "First generation")
            var renameDone = false
            var renameError: String? = "pending"
            store.renameStored(note.documentId, "Second generation") { failure ->
                renameDone = true; renameError = failure
            }
            until { renameDone }
            assertNull(renameError)

            val databaseFile = File(directory, "alpha-library.sqlite")
            SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("UPDATE note_backup SET checkpoint = X'00010203' WHERE id = ?",
                    arrayOf(note.documentId))
            }
            val currentBefore = checkpointBytes(databaseFile, "note_document", note.documentId)
            val previousBefore = checkpointBytes(databaseFile, "note_backup", note.documentId)
            val revisionBefore = revision(databaseFile, note.documentId)

            var restoreDone = false
            var restoreError: String? = null
            store.restorePrevious(note.documentId) { failure ->
                restoreDone = true; restoreError = failure
            }
            until { restoreDone }
            assertTrue(restoreError.orEmpty().contains("上一版本无法读取"), restoreError)
            assertTrue(restoreError.orEmpty().contains("未交换"), restoreError)
            assertContentEquals(currentBefore, checkpointBytes(databaseFile, "note_document", note.documentId))
            assertContentEquals(previousBefore, checkpointBytes(databaseFile, "note_backup", note.documentId))
            assertEquals(revisionBefore, revision(databaseFile, note.documentId))
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun corruptCurrentGenerationIsKnownPreWriteRefusalAndCannotSwap() {
        val directory = Files.createTempDirectory("sqlite-restore-corrupt-current-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "First generation")
            var renameDone = false
            var renameError: String? = "pending"
            store.renameStored(note.documentId, "Second generation") { failure ->
                renameDone = true; renameError = failure
            }
            until { renameDone }
            assertNull(renameError)

            val databaseFile = File(directory, "alpha-library.sqlite")
            SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("UPDATE note_document SET checkpoint = X'00010203' WHERE id = ?",
                    arrayOf(note.documentId))
            }
            val currentBefore = checkpointBytes(databaseFile, "note_document", note.documentId)
            val previousBefore = checkpointBytes(databaseFile, "note_backup", note.documentId)
            val revisionBefore = revision(databaseFile, note.documentId)

            var restoreDone = false
            var restoreError: String? = null
            store.restorePrevious(note.documentId) { failure ->
                restoreDone = true; restoreError = failure
            }
            until { restoreDone }
            assertTrue(restoreError.orEmpty().contains("当前笔记无法读取"), restoreError)
            assertTrue(restoreError.orEmpty().contains("未交换"), restoreError)
            assertContentEquals(currentBefore, checkpointBytes(databaseFile, "note_document", note.documentId))
            assertContentEquals(previousBefore, checkpointBytes(databaseFile, "note_backup", note.documentId))
            assertEquals(revisionBefore, revision(databaseFile, note.documentId))
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun restoreFailureDuringSwapRemainsOutcomeUnknownWithoutAutomaticRetry() {
        val directory = Files.createTempDirectory("sqlite-restore-swap-failure-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = savedReleasedNote(store, "First generation")
            var renameDone = false
            var renameError: String? = "pending"
            store.renameStored(note.documentId, "Second generation") { failure ->
                renameDone = true; renameError = failure
            }
            until { renameDone }
            assertNull(renameError)

            val databaseFile = File(directory, "alpha-library.sqlite")
            SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("""
                    CREATE TRIGGER synthetic_restore_swap_failure
                    BEFORE UPDATE ON note_document
                    BEGIN
                        SELECT RAISE(ABORT, 'synthetic restore swap failure');
                    END
                """.trimIndent())
            }

            var callbacks = 0
            var restoreError: String? = null
            store.restorePrevious(note.documentId) { failure ->
                callbacks++; restoreError = failure
            }
            until { callbacks == 1 }
            assertTrue(restoreError.orEmpty().contains("无法确认版本恢复是否已提交"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, callbacks)
        } finally {
            stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun failedCatalogRefreshAfterAckKeepsRowButClearsStaleUnsavedMarker() {
        val directory = Files.createTempDirectory("sqlite-stale-catalog-").toFile()
        val databasePath = File(directory, "alpha-library.sqlite")
        assertTrue(databasePath.mkdirs())
        val catalogFailures = AtomicInteger(0)
        val store = NoteStore.isolated(context, directory, beforeCatalogRead = {
            if (catalogFailures.get() > 0) {
                catalogFailures.decrementAndGet()
                throw IllegalStateException("Synthetic catalog read failure")
            }
        }, useSqlite = true)
        try {
            val note = store.create()
            assertTrue(note.rename("Stale title"))
            var saved = false
            assertTrue(store.save(note.captureRecovery()) { _, _ -> saved = true })
            until { saved && store.ownerRetirementStatus().retryRequired == 1 }

            var calls = 0
            var rows: List<NoteSummary>? = null
            var failure: String? = null
            store.list { value, error -> calls++; rows = value; failure = error }
            until { calls == 1 }
            assertTrue(failure != null)
            assertEquals("Stale title", rows.orEmpty().single().title)
            assertTrue(rows.orEmpty().single().unsavedRecovery)

            assertTrue(databasePath.deleteRecursively())
            catalogFailures.set(2)
            assertTrue(store.retryRetainedWrites())
            // Submit before main-looper delivery: the save result is ACKed first, while this list
            // captured the old pending snapshot at admission and then fails on the worker.
            store.list { value, error -> calls++; rows = value; failure = error }
            until { calls == 2 }
            assertTrue(failure != null)
            assertEquals(0, store.ownerRetirementStatus().pendingWrites)
            assertTrue(store.saveStates().isEmpty())
            val interleaved = rows.orEmpty().single()
            assertEquals(note.documentId, interleaved.id)
            assertEquals("Stale title", interleaved.title)
            assertTrue(!interleaved.unsavedRecovery)

            assertTrue(store.releaseActive(note))
            failure = null
            store.list { value, error -> calls++; rows = value; failure = error }
            until { calls == 3 }
            assertTrue(failure != null)
            val row = rows.orEmpty().single()
            assertEquals(note.documentId, row.id)
            assertEquals("Stale title", row.title)
            assertTrue(!row.unsavedRecovery)
        } finally {
            if (!store.ownerRetirementStatus().workerStopped) stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun trashCatalogFailureRetainsPreviousRowsInsteadOfClearingTheList() {
        val directory = Files.createTempDirectory("sqlite-trash-catalog-failure-").toFile()
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = store.create()
            assertTrue(note.rename("Original title"))
            var saved = false
            assertTrue(store.save(note.captureRecovery()) { _, failure -> assertNull(failure); saved = true })
            until { saved && store.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(store.releaseActive(note))
            var trashed = false
            store.setTrashed(note.documentId, true) { failure -> assertNull(failure); trashed = true }
            until { trashed }

            var calls = 0
            var rows: List<NoteSummary>? = null
            var failure: String? = null
            store.list(NoteLibraryFilter(scope = NoteListScope.TRASH)) { value, error ->
                calls++; rows = value; failure = error
            }
            until { calls == 1 }
            assertNull(failure)
            assertEquals(listOf(note.documentId), rows.orEmpty().map { it.id })

            val databaseFile = File(directory, "alpha-library.sqlite")
            SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("ALTER TABLE note_document RENAME TO unavailable_note_document")
            }
            store.list(NoteLibraryFilter(scope = NoteListScope.TRASH, query = "Original")) { value, error ->
                calls++; rows = value; failure = error
            }
            until { calls == 2 }
            assertTrue(failure != null)
            assertEquals(listOf(note.documentId), rows.orEmpty().map { it.id })
            stop(store)
        } finally {
            if (!store.ownerRetirementStatus().workerStopped) stop(store)
            directory.deleteRecursively()
        }
    }

    @Test fun databaseFailureRetainsAcceptedSnapshotAndExplicitRetryCommits() {
        val directory = Files.createTempDirectory("sqlite-store-failure-").toFile()
        val databasePath = File(directory, "alpha-library.sqlite")
        assertTrue(databasePath.mkdirs())
        val store = NoteStore.isolated(context, directory, useSqlite = true)
        try {
            val note = store.create()
            var saveAcknowledged = false
            var saveError: String? = "pending"
            assertTrue(store.save(note.captureRecovery()) { _, failure ->
                saveAcknowledged = true; saveError = failure
            })
            until { saveAcknowledged && store.ownerRetirementStatus().retryRequired == 1 }
            assertTrue(saveError != null)
            val retained = store.saveStates().single()
            assertTrue(retained.retryRequired && !retained.inFlight)
            assertTrue(retained.snapshot.sameContent(note.captureRecovery()))

            assertTrue(databasePath.deleteRecursively())
            assertTrue(store.retryRetainedWrites())
            until { store.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(store.saveStates().isEmpty())
            assertTrue(store.releaseActive(note))
            assertTrue(File(directory, "alpha-library.sqlite").isFile)

            var opened: OpenedDocument? = null
            var openDone = false
            store.open(note.documentId) { document, failure ->
                assertNull(failure); opened = document; openDone = true
            }
            until { openDone }
            assertEquals(note.documentId, opened?.root?.id?.value)
            stop(store)
        } finally {
            if (store.ownerRetirementStatus().workerStopped.not()) stop(store)
            directory.deleteRecursively()
        }
    }
}
