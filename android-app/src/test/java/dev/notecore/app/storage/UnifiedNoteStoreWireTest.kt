package dev.notecore.app.storage

import android.app.Application
import android.os.Looper
import dev.notecore.app.AlphaNoteDatabase
import dev.notecore.app.EditorSavePhase
import dev.notecore.app.NoteLibraryFilter
import dev.notecore.app.NoteListScope
import dev.notecore.app.NoteStore
import dev.notecore.app.NoteSummary
import dev.notecore.app.OpenedDocument
import dev.notecore.app.PreviewWriteBoundary
import dev.notecore.app.StoreOwnerPhase
import dev.notecore.app.StoreRetirementRequest
import dev.notecore.canvas.prototype.PointerPhase
import dev.notecore.document.ImageFormatKind
import dev.notecore.document.ImageOrderSessionFacade
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.TextBoxSessionFacade
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.UnifiedStorageException
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class UnifiedNoteStoreWireTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(done(), "Timed out waiting for NoteStore")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun closeCleanly(store: NoteStore) {
        assertEquals(StoreRetirementRequest.STARTED, store.beginOwnerRetirement())
        until { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    @Test
    fun unifiedStorePersistsMixedNoteAndIdempotentRetryPreservesBackup() {
        val dir = Files.createTempDirectory("d03-unified-mixed-").toFile()
        val first = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val note = first.create()
            assertTrue(note.rename("Gen One"))
            assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(10.0), doubleArrayOf(10.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
            assertTrue(note.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(40.0), doubleArrayOf(40.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
            val textId = assertNotNull(TextBoxSessionFacade.createTextBox(note, 20.0, 20.0, text = "统一库中文"))
            val imgId = assertNotNull(
                ImageOrderSessionFacade.insertImage(note, "a".repeat(64), 1024L, ImageFormatKind.PNG, 80, 60, 1, 50.0, 50.0)
            )
            assertEquals(EditorSavePhase.UNSAVED, first.editorPresentation(note).phase)

            var saved = false
            assertTrue(first.save(note.captureRecovery()) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }
            assertEquals(EditorSavePhase.SAVED, first.editorPresentation(note).phase)
            assertTrue(File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME).isFile)
            assertFalse(File(dir, "${note.documentId}.ncp").exists())

            // Second generation + idempotent retry preserves Gen One as previous backup.
            assertTrue(note.rename("Gen Two"))
            val genTwoSnapshot = note.captureRecovery()
            saved = false
            assertTrue(first.save(genTwoSnapshot) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }
            saved = false
            assertTrue(first.save(genTwoSnapshot) { _, failure -> assertNull(failure); saved = true })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }

            assertTrue(first.releaseActive(note))
            var listRows: List<NoteSummary>? = null
            first.list { rows, failure -> assertNull(failure); listRows = rows }
            until { listRows != null }
            val summary = listRows!!.single()
            assertEquals("Gen Two", summary.title)
            assertTrue(summary.hasPrevious)
            closeCleanly(first)

            val second = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
            try {
                var reopened: OpenedDocument? = null
                second.open(note.documentId) { doc, failure -> assertNull(failure); reopened = doc }
                until { reopened != null }
                val adopted = second.adopt(assertNotNull(reopened))
                assertEquals("Gen Two", adopted.title)
                assertEquals(1, adopted.totalStrokeCount)
                assertEquals("统一库中文", assertNotNull(TextBoxSessionFacade.findTextBox(adopted, textId)).text)
                assertNotNull(ImageOrderSessionFacade.findImage(adopted, imgId))
                assertTrue(second.releaseActive(adopted))

                var restoreError: String? = "pending"
                var restored = false
                second.restorePrevious(summary) { err -> restoreError = err; restored = true }
                until { restored }
                assertNull(restoreError)

                reopened = null
                second.open(note.documentId) { doc, failure -> assertNull(failure); reopened = doc }
                until { reopened != null }
                val prev = second.adopt(assertNotNull(reopened))
                assertEquals("Gen One", prev.title)
                assertTrue(second.releaseActive(prev))
            } finally {
                closeCleanly(second)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun outcomeUnknownIsExposedDistinctlyAndClearsOnRetrySuccess() {
        val dir = Files.createTempDirectory("d03-outcome-unknown-").toFile()
        var failWrite = true
        val store = NoteStore.isolated(
            context, dir,
            observeWriteBoundary = { boundary ->
                if (failWrite && boundary == PreviewWriteBoundary.VERIFIED_BEFORE_RETURN) {
                    throw RuntimeException("simulated post-write outcome unknown")
                }
            },
            useUnifiedSqlite = true,
        )
        try {
            val note = store.create()
            assertTrue(note.rename("Unknown Test"))
            var message: String? = null
            var finished = false
            assertTrue(store.save(note.captureRecovery()) { _, failure ->
                message = failure; finished = true
            })
            until { finished }
            assertNotNull(message)
            assertTrue(message!!.contains("无法确认"))
            assertEquals(EditorSavePhase.OUTCOME_UNKNOWN, store.editorPresentation(note).phase)

            // Retry succeeds via idempotent replay and clears OUTCOME_UNKNOWN -> SAVED.
            failWrite = false
            assertTrue(store.retryRetainedWrites())
            until { store.ownerRetirementStatus().pendingWrites == 0 }
            assertEquals(EditorSavePhase.SAVED, store.editorPresentation(note).phase)
            assertTrue(store.releaseActive(note))
        } finally {
            closeCleanly(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedAlphaMigrationBlocksRetriesUntilSourceIsReady() {
        val dir = Files.createTempDirectory("d03-retry-").toFile()
        val source = File(dir, "alpha-library.sqlite")
        val unified = UnifiedPreviewDatabase(dir)
        val id = "retry-alpha"
        val previous = PagedPreviewNotebook.create(id, "Previous", "s1").capture()
        val current = PagedPreviewNotebook.create(id, "Current", "s2").capture()
        val stale = PagedPreviewNotebook.create(id, "Stale", "s0").capture()
        try {
            val alpha = AlphaNoteDatabase(source)
            try {
                for (note in listOf(previous, current)) {
                    alpha.save(id, note.title, note.version, note.encode().toByteArray())
                }
            } finally {
                alpha.close()
            }
            val original = source.readBytes()
            val journal = File(dir, "alpha-library.sqlite-journal")
            journal.writeText("synthetic")
            fun blocked(action: () -> Unit) {
                val error = assertFailsWith<UnifiedStorageException> { action() }
                assertEquals(StorageFailure.REPAIR_REQUIRED, error.failure)
            }
            blocked { unified.load(id) }
            blocked { unified.insertLegacyIfAbsent(id, stale.title, stale.version, 1L, stale.encode().toByteArray()) }
            blocked { unified.save(id, stale.title, stale.version, stale.encode().toByteArray()) }
            blocked { unified.contains(id) }
            assertEquals("synthetic", journal.readText())
            journal.writeBytes(byteArrayOf())
            for (suffix in listOf("-wal", "-shm")) {
                val sidecar = File(dir, source.name + suffix)
                assertTrue(sidecar.createNewFile())
                blocked { unified.load(id) }
                assertTrue(sidecar.delete())
            }
            assertEquals(current.encode(), assertNotNull(unified.load(id)).checkpoint.decodeToString())
            assertEquals(previous.encode(), assertNotNull(unified.loadPrevious(id)).checkpoint.decodeToString())
            assertTrue(original.contentEquals(source.readBytes()))
            assertTrue(journal.isFile && journal.length() == 0L)
        } finally {
            unified.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun migratesAlphaV1AndLegacyNcpReadOnlyWithoutModifyingOriginals() {
        val dir = Files.createTempDirectory("d03-migrate-ro-").toFile()
        val alphaFile = File(dir, "alpha-library.sqlite")
        val alphaDb = AlphaNoteDatabase(alphaFile)
        val activeId = "alpha-active"
        val legacyOnlyId = "legacy-only"
        try {
            val gen1 = PagedPreviewNotebook.create(activeId, "Alpha Gen1", "s1").capture()
            val gen2 = PagedPreviewNotebook.create(activeId, "Alpha Gen2", "s2").capture()
            val trashed = PagedPreviewNotebook.create("alpha-trashed", "Alpha Trashed", "s3").capture()
            alphaDb.save(activeId, gen1.title, gen1.version, gen1.encode().toByteArray(Charsets.UTF_8))
            alphaDb.save(activeId, gen2.title, gen2.version, gen2.encode().toByteArray(Charsets.UTF_8))
            alphaDb.save("alpha-trashed", trashed.title, trashed.version, trashed.encode().toByteArray(Charsets.UTF_8))
            alphaDb.setDeleted("alpha-trashed", true)
            alphaDb.close()

            // Older conflicting NCP for activeId MUST NOT overwrite alpha-v1 DB row.
            val conflictingNcp = File(dir, "$activeId.ncp")
            conflictingNcp.writeBytes(PagedPreviewNotebook.create(activeId, "Stale NCP", "s-stale").capture().encode().toByteArray(Charsets.UTF_8))
            val legacyOnlyNcp = File(dir, "$legacyOnlyId.ncp")
            legacyOnlyNcp.writeBytes(PagedPreviewNotebook.create(legacyOnlyId, "Legacy Only", "s-legacy").capture().encode().toByteArray(Charsets.UTF_8))

            val alphaShaBefore = sha256(alphaFile)
            val conflictShaBefore = sha256(conflictingNcp)
            val legacyShaBefore = sha256(legacyOnlyNcp)

            val unified = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
            try {
                var activeRows: List<NoteSummary>? = null
                unified.list(NoteLibraryFilter(NoteListScope.ACTIVE)) { rows, failure -> assertNull(failure); activeRows = rows }
                until { activeRows != null }
                val byId = activeRows!!.associateBy { it.id }
                assertEquals("Alpha Gen2", byId.getValue(activeId).title)
                assertTrue(byId.getValue(activeId).hasPrevious)
                assertEquals("Legacy Only", byId.getValue(legacyOnlyId).title)

                var trashRows: List<NoteSummary>? = null
                unified.list(NoteLibraryFilter(NoteListScope.TRASH)) { rows, failure -> assertNull(failure); trashRows = rows }
                until { trashRows != null }
                assertEquals(listOf("alpha-trashed"), trashRows!!.map { it.id })

                // Opening legacy-only migrates it into notecore.sqlite without touching the original file.
                var openedLegacy: OpenedDocument? = null
                unified.open(legacyOnlyId) { doc, failure -> assertNull(failure); openedLegacy = doc }
                until { openedLegacy != null }
                assertEquals("Legacy Only", openedLegacy!!.root.title)
            } finally {
                closeCleanly(unified)
            }

            assertEquals(alphaShaBefore, sha256(alphaFile))
            assertEquals(conflictShaBefore, sha256(conflictingNcp))
            assertEquals(legacyShaBefore, sha256(legacyOnlyNcp))
        } finally {
            alphaDb.close()
            dir.deleteRecursively()
        }
    }
}
