package dev.notecore.app.storage

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.notecore.app.InkCanvasView
import dev.notecore.app.MainActivity
import dev.notecore.app.NoteStore
import dev.notecore.app.NoteSummary
import dev.notecore.app.OpenedDocument
import dev.notecore.app.ReadingPositionStatus
import dev.notecore.app.ReadingPositionWriteBoundary
import dev.notecore.app.StoreOwnerPhase
import dev.notecore.app.StoreRetirementRequest
import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.canvas.prototype.PointerPhase
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewEdit
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ReadingPositionWiringTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate(), "Timed out waiting for storage owner")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun closeCleanly(store: NoteStore) {
        await { store.ownerRetirementStatus().pendingWrites == 0 }
        assertEquals(StoreRetirementRequest.STARTED, store.beginOwnerRetirement())
        await { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
    }

    private fun cleanupStore(store: NoteStore) {
        val status = store.ownerRetirementStatus()
        if (status.phase == StoreOwnerPhase.RETIRED) return
        if (status.phase == StoreOwnerPhase.ACTIVE && store.activeDocumentId == null &&
            store.editorCount == 0 && status.pendingWrites == 0 &&
            store.beginOwnerRetirement() == StoreRetirementRequest.STARTED
        ) {
            await { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            return
        }
        store.stopTestBackend()
        await { store.ownerRetirementStatus().workerStopped }
    }

    private fun setSingleton(store: NoteStore?) {
        NoteStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, store)
    }

    private fun findButton(activity: MainActivity, label: String): Button {
        val root = MainActivity::class.java.getDeclaredField("root").apply { isAccessible = true }.get(activity) as View
        fun search(view: View): Button? {
            if (view is Button && view.text.toString() == label) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return assertNotNull(search(root), "Button not found: $label")
    }

    private fun activityCanvas(activity: MainActivity): InkCanvasView =
        assertNotNull(
            MainActivity::class.java.getDeclaredField("canvas").apply { isAccessible = true }.get(activity) as? InkCanvasView,
            "Editor canvas missing"
        )

    private fun activityNotebookOrNull(activity: MainActivity): PagedPreviewNotebook? =
        MainActivity::class.java.getDeclaredField("notebook").apply { isAccessible = true }.get(activity) as? PagedPreviewNotebook

    private fun activityNotebook(activity: MainActivity): PagedPreviewNotebook =
        assertNotNull(activityNotebookOrNull(activity), "Editor notebook missing")

    private fun saveNotebook(store: NoteStore, note: PagedPreviewNotebook) {
        var done = false
        assertTrue(store.save(note.captureRecovery()) { _, failure ->
            assertNull(failure)
            done = true
        })
        await { done && store.ownerRetirementStatus().pendingWrites == 0 }
    }

    private fun sequenceOf(record: String): Long = record.split('|')[1].toLong()

    private fun pageIdOf(record: String): String =
        java.util.Base64.getDecoder().decode(record.split('|')[4]).decodeToString()

    private fun zoomOf(record: String): Double =
        Double.fromBits(record.split('|')[7].toLong())

    private fun queryRawPosition(dbFile: File, docId: String): String? {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(
                "SELECT record_text FROM reading_position WHERE workspace_id = 'local' AND document_id = ?",
                arrayOf(docId)
            ).use { c -> return if (c.moveToFirst()) c.getString(0) else null }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class CoreDbSnapshot(
        val revision: Long,
        val modifiedAt: Long,
        val headDescriptor: ByteArray,
        val bodySha: String,
        val backupRevision: Long,
        val backupModifiedAt: Long,
        val backupDescriptor: ByteArray,
        val backupSha: String,
        val operationCount: Long,
        val taskCount: Long,
    )

    private fun readCoreSnapshot(dbFile: File, docId: String): CoreDbSnapshot {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun readSegments(sql: String): String {
                val out = java.io.ByteArrayOutputStream()
                db.rawQuery(sql, arrayOf(docId)).use { c ->
                    while (c.moveToNext()) out.write(c.getBlob(0))
                }
                return sha256(out.toByteArray())
            }
            var rev = 0L; var mod = 0L; var desc = byteArrayOf()
            db.rawQuery("SELECT revision, modified_at, head_descriptor FROM document WHERE id = ?", arrayOf(docId)).use { c ->
                assertTrue(c.moveToFirst())
                rev = c.getLong(0); mod = c.getLong(1); desc = c.getBlob(2)
            }
            var bRev = 0L; var bMod = 0L; var bDesc = byteArrayOf()
            db.rawQuery("SELECT revision, modified_at, head_descriptor FROM document_backup WHERE document_id = ? AND origin = 'app'", arrayOf(docId)).use { c ->
                assertTrue(c.moveToFirst())
                bRev = c.getLong(0); bMod = c.getLong(1); bDesc = c.getBlob(2)
            }
            val opCount = db.rawQuery("SELECT COUNT(*) FROM operation", null).use { c -> c.moveToFirst(); c.getLong(0) }
            val taskCount = db.rawQuery("SELECT COUNT(*) FROM storage_task", null).use { c -> c.moveToFirst(); c.getLong(0) }
            return CoreDbSnapshot(
                revision = rev,
                modifiedAt = mod,
                headDescriptor = desc,
                bodySha = readSegments("SELECT payload FROM checkpoint_segment WHERE document_id = ? ORDER BY ordinal"),
                backupRevision = bRev,
                backupModifiedAt = bMod,
                backupDescriptor = bDesc,
                backupSha = readSegments("SELECT payload FROM backup_segment WHERE document_id = ? AND origin = 'app' ORDER BY ordinal"),
                operationCount = opCount,
                taskCount = taskCount,
            )
        }
    }

    @Test
    fun singleInFlightCoalescesChangesAndRebasesOnConfirmedRecord() {
        val dir = Files.createTempDirectory("pos-coalesce-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val beforeWrites = AtomicInteger(0)
        val store = NoteStore.isolated(
            context, dir, useUnifiedSqlite = true,
            observeReadingPositionWrite = { boundary ->
                if (boundary == ReadingPositionWriteBoundary.BEFORE_SAVE) {
                    if (beforeWrites.incrementAndGet() == 1) {
                        firstEntered.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    }
                }
            },
        )
        try {
            val note = store.create()
            val p1 = note.page(0).id.value
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            val p2 = note.currentPageId.value
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            val p3 = note.currentPageId.value
            saveNotebook(store, note)

            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            store.bindReadingPositionProvider("editor-1", note, viewport)

            assertTrue(note.edit(PreviewEdit.SelectPage(p1)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            assertTrue(store.hasInFlightReadingPositionWork(note.documentId))

            // While write #1 is in flight, jump through page 2 and zoom on page 3.
            assertTrue(note.edit(PreviewEdit.SelectPage(p2)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            viewport.gesture(400.0, 600.0, 400.0, 600.0, 1.5)
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))

            assertTrue(note.edit(PreviewEdit.SelectPage(p3)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            viewport.gesture(400.0, 600.0, 260.0, 380.0, 2.25)
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            assertEquals(1, beforeWrites.get(), "Must allow at most one in-flight write per document")

            releaseFirst.countDown()
            await { !store.hasInFlightReadingPositionWork(note.documentId) }

            assertEquals(2, beforeWrites.get(), "Intermediate changes must coalesce into a single follow-up write")
            val stored = assertNotNull(queryRawPosition(dbFile, note.documentId))
            assertEquals(2L, sequenceOf(stored))
            assertEquals(p3, pageIdOf(stored))
            assertEquals(2.25, zoomOf(stored), 1e-9)
            assertEquals(stored, store.confirmedReadingPosition(note.documentId))
            assertTrue(store.releaseActive(note))
        } finally {
            releaseFirst.countDown()
            closeCleanly(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeFailureRetainsOldValueAndRetriesAfterReload() {
        val dir = Files.createTempDirectory("pos-fail-retry-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val failBeforeSave = AtomicBoolean(false)
        val store = NoteStore.isolated(
            context, dir, useUnifiedSqlite = true,
            observeReadingPositionWrite = { boundary ->
                if (boundary == ReadingPositionWriteBoundary.BEFORE_SAVE && failBeforeSave.get()) {
                    throw RuntimeException("simulated disk full")
                }
            },
        )
        try {
            val note = store.create()
            val p1 = note.page(0).id.value
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            val p2 = note.currentPageId.value
            saveNotebook(store, note)

            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            store.bindReadingPositionProvider("editor-1", note, viewport)

            assertTrue(note.edit(PreviewEdit.SelectPage(p1)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }
            val r1 = assertNotNull(store.confirmedReadingPosition(note.documentId))
            assertEquals(r1, queryRawPosition(dbFile, note.documentId))

            failBeforeSave.set(true)
            assertTrue(note.edit(PreviewEdit.SelectPage(p2)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            viewport.gesture(400.0, 600.0, 400.0, 600.0, 2.0)
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }

            assertEquals(r1, store.confirmedReadingPosition(note.documentId))
            assertEquals(r1, queryRawPosition(dbFile, note.documentId))
            assertTrue(store.hasPendingReadingPositionRetry(note.documentId))

            failBeforeSave.set(false)
            assertTrue(store.retryReadingPosition(note.documentId))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }

            val r2 = assertNotNull(store.confirmedReadingPosition(note.documentId))
            assertEquals(r2, queryRawPosition(dbFile, note.documentId))
            assertEquals(2L, sequenceOf(r2))
            assertEquals(p2, pageIdOf(r2))
            assertEquals(2.0, zoomOf(r2), 1e-9)
            assertFalse(store.hasPendingReadingPositionRetry(note.documentId))
            assertTrue(store.releaseActive(note))
        } finally {
            closeCleanly(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun outcomeUnknownAfterCommitReloadsWithoutAdvancingSequence() {
        val dir = Files.createTempDirectory("pos-after-save-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val failAfterSave = AtomicBoolean(false)
        val beforeWrites = AtomicInteger(0)
        val store = NoteStore.isolated(
            context, dir, useUnifiedSqlite = true,
            observeReadingPositionWrite = { boundary ->
                if (boundary == ReadingPositionWriteBoundary.BEFORE_SAVE) beforeWrites.incrementAndGet()
                if (boundary == ReadingPositionWriteBoundary.AFTER_SAVE && failAfterSave.compareAndSet(true, false)) {
                    throw RuntimeException("simulated lost commit ack")
                }
            },
        )
        try {
            val note = store.create()
            val p1 = note.page(0).id.value
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            val p2 = note.currentPageId.value
            saveNotebook(store, note)

            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            store.bindReadingPositionProvider("editor-1", note, viewport)

            assertTrue(note.edit(PreviewEdit.SelectPage(p1)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }
            val r1 = assertNotNull(store.confirmedReadingPosition(note.documentId))
            assertEquals(1, beforeWrites.get())

            failAfterSave.set(true)
            assertTrue(note.edit(PreviewEdit.SelectPage(p2)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            viewport.gesture(400.0, 600.0, 400.0, 600.0, 1.75)
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }

            val committed = assertNotNull(queryRawPosition(dbFile, note.documentId))
            assertEquals(2L, sequenceOf(committed))
            assertEquals(r1, store.confirmedReadingPosition(note.documentId))
            assertTrue(store.hasPendingReadingPositionRetry(note.documentId))
            assertEquals(2, beforeWrites.get())

            assertTrue(store.retryReadingPosition(note.documentId))
            await { !store.hasInFlightReadingPositionWork(note.documentId) }

            assertEquals(2, beforeWrites.get(), "Reloading matching committed position must not write again")
            assertEquals(committed, store.confirmedReadingPosition(note.documentId))
            assertFalse(store.hasPendingReadingPositionRetry(note.documentId))
            assertTrue(store.releaseActive(note))
        } finally {
            closeCleanly(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun debounceCoalescesAndPauseCapturesImmediatelyThenRestartRestores() {
        val dir = Files.createTempDirectory("pos-lifecycle-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val beforeWrites = AtomicInteger(0)
        val firstStore = NoteStore.isolated(
            context, dir, useUnifiedSqlite = true,
            observeReadingPositionWrite = { boundary ->
                if (boundary == ReadingPositionWriteBoundary.BEFORE_SAVE) beforeWrites.incrementAndGet()
            },
        )
        val docId: String
        val p2Id: String
        val expectedZoom: Double
        val expectedCenterX: Double
        val expectedCenterY: Double
        try {
            val seed = firstStore.create()
            docId = seed.documentId
            assertTrue(seed.edit(PreviewEdit.InsertPage).accepted)
            p2Id = seed.currentPageId.value
            assertTrue(seed.edit(PreviewEdit.SelectPage(seed.page(0).id.value)).accepted)
            saveNotebook(firstStore, seed)
            assertTrue(firstStore.releaseActive(seed))

            setSingleton(firstStore)
            val savedState = Bundle().apply { putString("document", docId) }
            val controller = Robolectric.buildActivity(MainActivity::class.java).create(savedState).start().resume()
            val activity = controller.get()
            await { activityNotebookOrNull(activity)?.documentId == docId }
            val canvas = activityCanvas(activity)
            canvas.layout(0, 0, 800, 1200)
            shadowOf(Looper.getMainLooper()).idle()

            // Rapidly flip page and zoom: debounced so no immediate disk write occurs.
            findButton(activity, "下一页").performClick()
            findButton(activity, "放大").performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertEquals(0, beforeWrites.get())
            assertNull(queryRawPosition(dbFile, docId))

            // Advancing past debounce coalesces into one write.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            await { !firstStore.hasInFlightReadingPositionWork(docId) && beforeWrites.get() == 1 }
            val debounced = assertNotNull(queryRawPosition(dbFile, docId))
            assertEquals(p2Id, pageIdOf(debounced))

            // Zoom again and immediately pause (before 350ms debounce): onPause must flush immediately.
            findButton(activity, "放大").performClick()
            assertEquals(1, beforeWrites.get())
            val center = canvas.viewport.toScene(canvas.viewport.width / 2.0, canvas.viewport.height / 2.0)
            expectedCenterX = center.x
            expectedCenterY = center.y
            expectedZoom = canvas.viewport.zoom

            controller.pause()
            await { !firstStore.hasInFlightReadingPositionWork(docId) && beforeWrites.get() == 2 }
            val afterPause = assertNotNull(queryRawPosition(dbFile, docId))
            assertEquals(2L, sequenceOf(afterPause))
            assertEquals(p2Id, pageIdOf(afterPause))
            assertEquals(expectedZoom, zoomOf(afterPause), 1e-9)

            controller.stop().destroy()
            assertTrue(firstStore.releaseActive(activityNotebook(activity)))
            closeCleanly(firstStore)
        } finally {
            setSingleton(null)
            cleanupStore(firstStore)
        }

        // Simulate process restart with a brand new NoteStore and Activity.
        val secondStore = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            setSingleton(secondStore)
            val controller = Robolectric.buildActivity(MainActivity::class.java)
                .create(Bundle().apply { putString("document", docId) }).start().resume()
            val activity = controller.get()
            await { activityNotebookOrNull(activity)?.documentId == docId }
            val canvas = activityCanvas(activity)
            val note = activityNotebook(activity)

            // Before layout has size, position must not be prematurely restored or overwritten.
            assertNull(secondStore.tryRestoreReadingPosition(note, canvas.viewport))
            assertEquals(0, note.currentPageIndex)

            // Layout completes -> restores page 2 and viewport zoom/center.
            canvas.layout(0, 0, 800, 1200)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(p2Id, note.currentPageId.value)
            assertEquals(expectedZoom, canvas.viewport.zoom, 1e-6)
            val restoredCenter = canvas.viewport.toScene(canvas.viewport.width / 2.0, canvas.viewport.height / 2.0)
            assertEquals(expectedCenterX, restoredCenter.x, 1e-4)
            assertEquals(expectedCenterY, restoredCenter.y, 1e-4)

            // Window resize updates viewport via resize() without re-running restore().
            assertTrue(note.edit(PreviewEdit.SelectPage(note.page(0).id.value)).accepted)
            canvas.refreshPage()
            canvas.viewport.gesture(400.0, 600.0, 400.0, 600.0, 1.5)
            val zoomBeforeResize = canvas.viewport.zoom
            canvas.layout(0, 0, 1200, 800)
            assertEquals(0, note.currentPageIndex, "Window resize must not re-run restore() back to page 2")
            assertEquals(zoomBeforeResize, canvas.viewport.zoom, 1e-6)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            await { !secondStore.hasInFlightReadingPositionWork(docId) }
            val afterResize = assertNotNull(queryRawPosition(dbFile, docId))
            assertEquals(3L, sequenceOf(afterResize))
            assertEquals(note.page(0).id.value, pageIdOf(afterResize))
            assertEquals(zoomBeforeResize, zoomOf(afterResize), 1e-6)

            controller.pause().stop().destroy()
            assertTrue(secondStore.releaseActive(note))
            closeCleanly(secondStore)
        } finally {
            setSingleton(null)
            cleanupStore(secondStore)
            dir.deleteRecursively()
        }
    }

    @Test
    fun deletedPageAndRestoredBackupDoNotFallbackToSameIndexAndKeepPreviousBaseline() {
        val dir = Files.createTempDirectory("pos-missing-page-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)

        // Subcase A: deleted page.
        val deletedDocId: String
        val deletedPosRecord: String
        val storeA1 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val note = storeA1.create()
            deletedDocId = note.documentId
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            saveNotebook(storeA1, note)
            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
                gesture(400.0, 600.0, 400.0, 600.0, 2.0)
            }
            assertTrue(storeA1.captureAndSaveReadingPosition(note, viewport))
            await { !storeA1.hasInFlightReadingPositionWork(deletedDocId) }
            deletedPosRecord = assertNotNull(storeA1.confirmedReadingPosition(deletedDocId))

            // Delete the recorded 3rd page and save.
            assertTrue(note.edit(PreviewEdit.DeletePage).accepted)
            saveNotebook(storeA1, note)
            assertTrue(storeA1.releaseActive(note))
        } finally {
            closeCleanly(storeA1)
        }

        val storeA2 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            var opened: OpenedDocument? = null
            storeA2.open(deletedDocId) { doc, err -> assertNull(err); opened = doc }
            await { opened != null }
            val note = storeA2.adopt(assertNotNull(opened))
            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            val beforeOffset = viewport.offsetX to viewport.offsetY
            assertEquals(false, storeA2.tryRestoreReadingPosition(note, viewport))
            assertEquals(0, note.currentPageIndex, "Must not fall back to the same page index after deletion")
            assertEquals(1.0, viewport.zoom)
            assertEquals(beforeOffset, viewport.offsetX to viewport.offsetY)
            assertEquals(deletedPosRecord, storeA2.confirmedReadingPosition(deletedDocId))

            val p2 = note.page(1).id.value
            assertTrue(note.edit(PreviewEdit.SelectPage(p2)).accepted)
            viewport.configurePage(note.currentPage.width, note.currentPage.height)
            viewport.reset()
            assertTrue(storeA2.captureAndSaveReadingPosition(note, viewport))
            await { !storeA2.hasInFlightReadingPositionWork(deletedDocId) }
            val updated = assertNotNull(queryRawPosition(dbFile, deletedDocId))
            assertEquals(sequenceOf(deletedPosRecord) + 1L, sequenceOf(updated))
            assertEquals(p2, pageIdOf(updated))
            assertTrue(storeA2.releaseActive(note))
        } finally {
            closeCleanly(storeA2)
        }

        // Subcase B: backup restore removes page added in generation 2.
        val backupDocId: String
        val backupPosRecord: String
        val storeB1 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val note = storeB1.create()
            backupDocId = note.documentId
            saveNotebook(storeB1, note)
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            saveNotebook(storeB1, note)

            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
                gesture(400.0, 600.0, 400.0, 600.0, 1.5)
            }
            assertTrue(storeB1.captureAndSaveReadingPosition(note, viewport))
            await { !storeB1.hasInFlightReadingPositionWork(backupDocId) }
            backupPosRecord = assertNotNull(storeB1.confirmedReadingPosition(backupDocId))
            assertTrue(storeB1.releaseActive(note))

            var rows: List<NoteSummary>? = null
            storeB1.list { list, err -> assertNull(err); rows = list }
            await { rows != null }
            val summary = rows!!.first { it.id == backupDocId }
            var restoreDone = false
            storeB1.restorePrevious(summary) { err -> assertNull(err); restoreDone = true }
            await { restoreDone }
        } finally {
            closeCleanly(storeB1)
        }

        val storeB2 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            var opened: OpenedDocument? = null
            storeB2.open(backupDocId) { doc, err -> assertNull(err); opened = doc }
            await { opened != null }
            val note = storeB2.adopt(assertNotNull(opened))
            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            assertEquals(false, storeB2.tryRestoreReadingPosition(note, viewport))
            assertEquals(0, note.currentPageIndex)
            assertEquals(1.0, viewport.zoom)
            assertEquals(backupPosRecord, storeB2.confirmedReadingPosition(backupDocId))

            viewport.gesture(400.0, 600.0, 400.0, 600.0, 2.0)
            assertTrue(storeB2.captureAndSaveReadingPosition(note, viewport))
            await { !storeB2.hasInFlightReadingPositionWork(backupDocId) }
            val next = assertNotNull(queryRawPosition(dbFile, backupDocId))
            assertEquals(sequenceOf(backupPosRecord) + 1L, sequenceOf(next))
            assertTrue(storeB2.releaseActive(note))
        } finally {
            closeCleanly(storeB2)
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptRowIsFailClosedAndCoreGenerationsRemainUntouched() {
        val dir = Files.createTempDirectory("pos-corrupt-core-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val docId: String
        val beforeCore: CoreDbSnapshot
        val store1 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val note = store1.create()
            docId = note.documentId
            assertTrue(note.rename("Gen One"))
            assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(10.0), doubleArrayOf(10.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
            assertTrue(note.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(30.0), doubleArrayOf(30.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
            saveNotebook(store1, note)

            assertTrue(note.rename("Gen Two"))
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            saveNotebook(store1, note)

            beforeCore = readCoreSnapshot(dbFile, docId)
            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            assertTrue(store1.captureAndSaveReadingPosition(note, viewport))
            await { !store1.hasInFlightReadingPositionWork(docId) }
            viewport.gesture(400.0, 600.0, 400.0, 600.0, 2.0)
            assertTrue(store1.captureAndSaveReadingPosition(note, viewport))
            await { !store1.hasInFlightReadingPositionWork(docId) }

            val afterPosCore = readCoreSnapshot(dbFile, docId)
            assertEquals(beforeCore.revision, afterPosCore.revision)
            assertEquals(beforeCore.modifiedAt, afterPosCore.modifiedAt)
            assertContentEquals(beforeCore.headDescriptor, afterPosCore.headDescriptor)
            assertEquals(beforeCore.bodySha, afterPosCore.bodySha)
            assertEquals(beforeCore.backupRevision, afterPosCore.backupRevision)
            assertEquals(beforeCore.backupModifiedAt, afterPosCore.backupModifiedAt)
            assertContentEquals(beforeCore.backupDescriptor, afterPosCore.backupDescriptor)
            assertEquals(beforeCore.backupSha, afterPosCore.backupSha)
            assertEquals(beforeCore.operationCount, afterPosCore.operationCount)
            assertEquals(beforeCore.taskCount, afterPosCore.taskCount)
            assertTrue(store1.releaseActive(note))
        } finally {
            closeCleanly(store1)
        }

        // Corrupt the reading_position row directly in SQLite.
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(
                "UPDATE reading_position SET record_text = 'corrupt-row' WHERE workspace_id = 'local' AND document_id = ?",
                arrayOf(docId)
            )
        }

        val store2 = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            var opened: OpenedDocument? = null
            store2.open(docId) { doc, err -> assertNull(err); opened = doc }
            await { opened != null }
            assertEquals(ReadingPositionStatus.CORRUPT, store2.readingPositionStatus(docId))

            val note = store2.adopt(assertNotNull(opened))
            assertEquals("Gen Two", note.title)
            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
            }
            assertEquals(false, store2.tryRestoreReadingPosition(note, viewport))
            assertFalse(store2.captureAndSaveReadingPosition(note, viewport))
            assertFalse(store2.retryReadingPosition(docId))
            assertEquals("corrupt-row", queryRawPosition(dbFile, docId))

            // Editing, saving, and restoring backup still work seamlessly while position stays fail-closed.
            assertTrue(note.rename("Gen Three"))
            saveNotebook(store2, note)
            assertEquals("corrupt-row", queryRawPosition(dbFile, docId))
            val afterEdit = readCoreSnapshot(dbFile, docId)
            assertNotEquals(beforeCore.bodySha, afterEdit.bodySha)
            assertEquals(beforeCore.bodySha, afterEdit.backupSha)
            assertTrue(store2.releaseActive(note))

            var rows: List<NoteSummary>? = null
            store2.list { list, err -> assertNull(err); rows = list }
            await { rows != null }
            val summary = rows!!.first { it.id == docId }
            var restored = false
            store2.restorePrevious(summary) { err -> assertNull(err); restored = true }
            await { restored }
            assertEquals("corrupt-row", queryRawPosition(dbFile, docId))
            var reopened: OpenedDocument? = null
            store2.open(docId) { doc, err -> assertNull(err); reopened = doc }
            await { reopened != null }
            assertEquals("Gen Two", reopened!!.root.title)
            assertEquals(ReadingPositionStatus.CORRUPT, store2.readingPositionStatus(docId))
        } finally {
            closeCleanly(store2)
            dir.deleteRecursively()
        }
    }
}
