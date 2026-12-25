package dev.notecore.app.storage

import android.app.AlertDialog
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import dev.notecore.app.MainActivity
import dev.notecore.app.NoteLibraryFilter
import dev.notecore.app.NoteListAdapter
import dev.notecore.app.NoteListScope
import dev.notecore.app.NoteStore
import dev.notecore.app.NoteSummary
import dev.notecore.app.OpenedDocument
import dev.notecore.app.StoreOwnerPhase
import dev.notecore.app.StoreRetirementRequest
import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.canvas.prototype.BoundedOwnerExecutor
import dev.notecore.canvas.prototype.PointerPhase
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewEdit
import dev.notecore.storage.FolderFilter
import dev.notecore.storage.FolderRowSummary
import dev.notecore.storage.LibraryDocumentSort
import dev.notecore.storage.TrashedFolderGroupSummary
import dev.notecore.storage.UnifiedStorageSchema
import org.robolectric.Shadows
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryOrganizationWiringTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    private fun executor(store: NoteStore): BoundedOwnerExecutor {
        @Suppress("UNCHECKED_CAST")
        return NoteStore::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(store) as BoundedOwnerExecutor
    }

    private fun requestsInFlight(store: NoteStore): Int =
        NoteStore::class.java.getDeclaredField("requestsInFlight").apply { isAccessible = true }
            .getInt(store)

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate(), "Timed out waiting for storage owner / UI delivery")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitIdle(store: NoteStore) {
        val deadline = System.nanoTime() + 10_000_000_000L
        var stable = 0
        while (stable < 3 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (requestsInFlight(store) == 0 && executor(store).status().entries.isEmpty()) {
                stable++
            } else {
                stable = 0
            }
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            requestsInFlight(store) == 0 && executor(store).status().entries.isEmpty(),
            "Timed out waiting for storage owner / UI delivery",
        )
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

    private fun rootView(activity: MainActivity): ViewGroup =
        MainActivity::class.java.getDeclaredField("root").apply { isAccessible = true }.get(activity) as ViewGroup

    private fun findButtonOrNull(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findButtonOrNull(root.getChildAt(i), label)?.let { return it }
        }
        return null
    }

    private fun findButton(activity: MainActivity, label: String): Button =
        assertNotNull(findButtonOrNull(rootView(activity), label), "Button not found: $label")

    private fun findListView(activity: MainActivity): ListView {
        fun search(view: View): ListView? {
            if (view is ListView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return assertNotNull(search(rootView(activity)), "ListView not found")
    }

    private fun findTextContaining(activity: MainActivity, substring: String): TextView? {
        fun search(view: View): TextView? {
            if (view is TextView && view !is Button && view.text.toString().contains(substring)) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return search(rootView(activity))
    }

    private fun adapterNotes(activity: MainActivity): List<NoteSummary> {
        val adapter = findListView(activity).adapter as NoteListAdapter
        return (0 until adapter.count).map { adapter.getItem(it) }
    }

    private fun adapterRowText(activity: MainActivity, position: Int): String {
        val list = findListView(activity)
        val row = list.adapter.getView(position, null, list) as Button
        return row.text.toString()
    }

    private fun status(activity: MainActivity): TextView =
        MainActivity::class.java.getDeclaredField("status").apply { isAccessible = true }.get(activity) as TextView

    private fun generation(activity: MainActivity): Long =
        MainActivity::class.java.getDeclaredField("viewGeneration").apply { isAccessible = true }.getLong(activity)

    private fun advanceGeneration(activity: MainActivity) {
        MainActivity::class.java.getDeclaredField("viewGeneration").apply { isAccessible = true }
            .setLong(activity, generation(activity) + 1)
    }

    private fun showNoteActions(activity: MainActivity, note: NoteSummary) {
        MainActivity::class.java.getDeclaredMethod("showNoteActions", NoteSummary::class.java)
            .apply { isAccessible = true }.invoke(activity, note)
    }

    private fun latestDialog(): AlertDialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())

    private fun clickDialogItemByLabel(dialog: AlertDialog, label: String) {
        val list = dialog.listView
        val adapter = assertNotNull(list?.adapter)
        for (i in 0 until adapter.count) {
            if (adapter.getItem(i)?.toString() == label) {
                shadowOf(dialog).clickOnItem(i)
                return
            }
        }
        error("Dialog item not found: $label (available=${(0 until adapter.count).map { adapter.getItem(it)?.toString() }})")
    }

    private fun dialogItemLabels(dialog: AlertDialog): List<String> {
        val adapter = assertNotNull(dialog.listView?.adapter)
        return (0 until adapter.count).map { adapter.getItem(it).toString() }
    }

    private fun findDialogEditText(dialog: AlertDialog): EditText {
        fun search(view: View): EditText? {
            if (view is EditText) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return assertNotNull(search(assertNotNull(dialog.window?.decorView)), "Dialog EditText not found")
    }

    private fun saveNotebook(store: NoteStore, note: PagedPreviewNotebook) {
        var done = false
        assertTrue(store.save(note.captureRecovery()) { _, failure ->
            assertNull(failure)
            done = true
        })
        await { done && store.ownerRetirementStatus().pendingWrites == 0 }
    }

    private fun createSavedNote(store: NoteStore, title: String): String {
        val note = store.create()
        assertTrue(note.rename(title))
        saveNotebook(store, note)
        assertTrue(store.releaseActive(note))
        return note.documentId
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
        val positionRecord: String?,
        val positionUpdatedAt: Long?,
    )

    private fun readCoreSnapshot(dbFile: File, docId: String): CoreDbSnapshot {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun readSegments(sql: String): String {
                val out = ByteArrayOutputStream()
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
            var posRecord: String? = null
            var posUpdated: Long? = null
            db.rawQuery(
                "SELECT record_text, updated_at FROM reading_position WHERE workspace_id = 'local' AND document_id = ?",
                arrayOf(docId)
            ).use { c ->
                if (c.moveToFirst()) {
                    posRecord = c.getString(0)
                    posUpdated = c.getLong(1)
                }
            }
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
                positionRecord = posRecord,
                positionUpdatedAt = posUpdated,
            )
        }
    }

    @Test
    fun uiFolderLifecycleFiltersSortAndPersistenceAcrossReopen() {
        val dir = Files.createTempDirectory("org-ui-lifecycle-").toFile()
        val firstStore = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        val alphaId: String
        val betaId: String
        val gammaId: String
        val workId: String
        val subId: String
        try {
            alphaId = createSavedNote(firstStore, "Alpha")
            Thread.sleep(5)
            betaId = createSavedNote(firstStore, "Beta")
            Thread.sleep(5)
            gammaId = createSavedNote(firstStore, "Gamma")

            // Enforce equal modified_at on Alpha and Beta? Set distinct timestamps via SQLite or check title sort.
            setSingleton(firstStore)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val activity = controller.get()
            awaitIdle(firstStore)

            // Cold-start focus guard: search EditText must not steal focus on unified library either.
            assertEquals("NoteCore", (rootView(activity).findFocus() as TextView).text.toString())

            // Create root folder "学习".
            findButton(activity, "新建目录").performClick()
            val createRootDialog = latestDialog()
            findDialogEditText(createRootDialog).setText("学习")
            createRootDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)
            assertNotNull(findButtonOrNull(rootView(activity), "学习"), "status='${status(activity).text}' toast='${ShadowToast.getTextOfLatestToast()}'")

            // Create another root folder "工作" for move target testing.
            findButton(activity, "新建目录").performClick()
            val createWorkDialog = latestDialog()
            findDialogEditText(createWorkDialog).setText("工作")
            createWorkDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)

            var folders: List<FolderRowSummary>? = null
            firstStore.listFolders { rows, err -> assertNull(err); folders = rows }
            await { folders != null }
            workId = folders!!.single { it.name == "工作" }.id

            // Enter "学习" and create subfolder "数学".
            findButton(activity, "学习").performClick()
            awaitIdle(firstStore)
            assertNotNull(findTextContaining(activity, "目录：学习"))
            assertTrue(adapterNotes(activity).isEmpty())

            findButton(activity, "新建目录").performClick()
            val createSubDialog = latestDialog()
            findDialogEditText(createSubDialog).setText("数学")
            createSubDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)
            assertNotNull(findButtonOrNull(rootView(activity), "数学"))

            // Rename "学习" -> "课程".
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "重命名目录")
            val renameDialog = latestDialog()
            findDialogEditText(renameDialog).setText("课程")
            renameDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)
            assertNotNull(findTextContaining(activity, "目录：课程"))

            // Attempt to delete non-empty "课程" (contains subfolder "数学") -> rejected.
            ShadowToast.reset()
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "删除空目录")
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)
            assertTrue(status(activity).text.toString().contains("非空"))

            // Move dialog for "课程" must exclude self and descendant "数学".
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "移动目录")
            awaitIdle(firstStore)
            val moveLabels = dialogItemLabels(latestDialog())
            assertTrue(moveLabels.any { it.startsWith("根目录") })
            assertTrue(moveLabels.any { it == "工作" })
            assertFalse(moveLabels.any { it.contains("课程") })
            assertFalse(moveLabels.any { it.contains("数学") })
            // Move "课程" under "工作".
            clickDialogItemByLabel(latestDialog(), "工作")
            awaitIdle(firstStore)
            assertNotNull(findTextContaining(activity, "目录：工作 / 课程"))

            // Return to root and list all notes.
            findButton(activity, "全部").performClick()
            awaitIdle(firstStore)
            assertEquals(listOf(gammaId, betaId, alphaId), adapterNotes(activity).map { it.id })

            // Sort by title ascending.
            findButton(activity, "排序：最新").performClick()
            awaitIdle(firstStore)
            assertNotNull(findButtonOrNull(rootView(activity), "排序：标题↑"))
            assertEquals(listOf(alphaId, betaId, gammaId), adapterNotes(activity).map { it.id })

            // Favorite Beta and move Beta into "工作 / 课程 / 数学".
            val betaRow = adapterNotes(activity).single { it.id == betaId }
            showNoteActions(activity, betaRow)
            clickDialogItemByLabel(latestDialog(), "收藏")
            awaitIdle(firstStore)

            val betaAfterFav = adapterNotes(activity).single { it.id == betaId }
            assertTrue(betaAfterFav.favorite)
            showNoteActions(activity, betaAfterFav)
            clickDialogItemByLabel(latestDialog(), "移动到目录")
            awaitIdle(firstStore)
            clickDialogItemByLabel(latestDialog(), "工作 / 课程 / 数学")
            awaitIdle(firstStore)

            folders = null
            firstStore.listFolders { rows, err -> assertNull(err); folders = rows }
            await { folders != null }
            subId = folders!!.single { it.name == "数学" }.id

            // Verify row badge in "全部" shows star and folder name.
            val betaIdx = adapterNotes(activity).indexOfFirst { it.id == betaId }
            val betaText = adapterRowText(activity, betaIdx)
            assertTrue(betaText.contains("★ Beta"), betaText)
            assertTrue(betaText.contains("目录：数学"), betaText)

            // RootOnly excludes Beta.
            findButton(activity, "未归档").performClick()
            awaitIdle(firstStore)
            assertEquals(listOf(alphaId, gammaId), adapterNotes(activity).map { it.id })

            // Favorites filter inside RootOnly is empty, under All shows Beta.
            findButton(activity, "收藏").performClick()
            awaitIdle(firstStore)
            assertTrue(adapterNotes(activity).isEmpty())
            findButton(activity, "全部").performClick()
            awaitIdle(firstStore)
            assertEquals(listOf(alphaId, betaId, gammaId), adapterNotes(activity).map { it.id })
            findButton(activity, "收藏").performClick()
            awaitIdle(firstStore)
            assertEquals(listOf(betaId), adapterNotes(activity).map { it.id })

            // Trash Gamma after moving it into "工作" -> deleting "工作" must still reject non-empty.
            findButton(activity, "全部").performClick()
            awaitIdle(firstStore)
            val gammaRow = adapterNotes(activity).single { it.id == gammaId }
            showNoteActions(activity, gammaRow)
            clickDialogItemByLabel(latestDialog(), "移动到目录")
            awaitIdle(firstStore)
            clickDialogItemByLabel(latestDialog(), "工作")
            awaitIdle(firstStore)

            val gammaInWork = adapterNotes(activity).single { it.id == gammaId }
            showNoteActions(activity, gammaInWork)
            clickDialogItemByLabel(latestDialog(), "移到回收站")
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(firstStore)

            var deleteErr: String? = null
            var deleteDone = false
            firstStore.deleteEmptyFolder(workId) { err -> deleteErr = err; deleteDone = true }
            await { deleteDone }
            assertTrue(assertNotNull(deleteErr).contains("非空"))

            // Cycle & depth limit rejections via NoteStore.
            var moveErr: String? = null
            var moveDone = false
            firstStore.moveFolder(workId, subId) { err -> moveErr = err; moveDone = true }
            await { moveDone }
            assertTrue(assertNotNull(moveErr).contains("自身或其子目录"))

            // Create depth 4 and depth 5 under subId (currently depth 3); depth 6 must fail.
            var f4Id: String? = null
            var f5Id: String? = null
            var createErr: String? = "pending"
            var done = false
            firstStore.createFolder("L4", subId) { f, e -> f4Id = f?.id; createErr = e; done = true }
            await { done }
            assertNull(createErr)
            done = false; createErr = "pending"
            firstStore.createFolder("L5", assertNotNull(f4Id)) { f, e -> f5Id = f?.id; createErr = e; done = true }
            await { done }
            assertNull(createErr)
            done = false; createErr = null
            firstStore.createFolder("L6", assertNotNull(f5Id)) { _, e -> createErr = e; done = true }
            await { done }
            assertTrue(assertNotNull(createErr).contains("5 级"))

            // Navigate via breadcrumb "上级" from 数学 -> 课程 -> 工作.
            findButton(activity, "工作").performClick()
            awaitIdle(firstStore)
            findButton(activity, "课程").performClick()
            awaitIdle(firstStore)
            findButton(activity, "数学").performClick()
            awaitIdle(firstStore)
            assertEquals(listOf(betaId), adapterNotes(activity).map { it.id })
            findButton(activity, "上级").performClick()
            awaitIdle(firstStore)
            assertNotNull(findTextContaining(activity, "目录：工作 / 课程"))

            controller.pause().stop().destroy()
            closeCleanly(firstStore)
        } finally {
            setSingleton(null)
            cleanupStore(firstStore)
        }

        // Reopen with a brand new NoteStore and Activity to verify persistence.
        val secondStore = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            var rows: List<NoteSummary>? = null
            secondStore.list(
                NoteLibraryFilter(
                    scope = NoteListScope.ACTIVE,
                    folderFilter = FolderFilter.InFolder(subId),
                    favoritesOnly = true,
                    sort = LibraryDocumentSort.TITLE_ASC,
                )
            ) { list, err -> assertNull(err); rows = list }
            await { rows != null }
            assertEquals(listOf(betaId), rows!!.map { it.id })
            assertEquals(subId, rows!!.single().folderId)
            assertTrue(rows!!.single().favorite)

            // Restore Gamma from trash and move it back to root, then confirm tie-break ordering by id ASC.
            var restored = false
            secondStore.setTrashed(gammaId, false) { err -> assertNull(err); restored = true }
            await { restored }
            var moved = false
            secondStore.moveDocumentToFolder(gammaId, null) { err -> assertNull(err); moved = true }
            await { moved }
            // Set identical title on Alpha and Gamma to verify deterministic id ASC tie-break.
            var r1 = false; var r2 = false
            secondStore.renameStored(alphaId, "Same") { err -> assertNull(err); r1 = true }
            await { r1 }
            secondStore.renameStored(gammaId, "Same") { err -> assertNull(err); r2 = true }
            await { r2 }
            rows = null
            secondStore.list(
                NoteLibraryFilter(sort = LibraryDocumentSort.TITLE_ASC)
            ) { list, err -> assertNull(err); rows = list }
            await { rows != null }
            val sameIds = rows!!.filter { it.title == "Same" }.map { it.id }
            assertEquals(sameIds.sorted(), sameIds)

            // Also verify empty folder deletion removes sub/L4/L5 cleanly once emptied.
            var folders: List<FolderRowSummary>? = null
            secondStore.listFolders { list, err -> assertNull(err); folders = list }
            await { folders != null }
            val l5 = folders!!.single { it.name == "L5" }.id
            val l4 = folders!!.single { it.name == "L4" }.id
            var d1 = false; var d2 = false
            secondStore.deleteEmptyFolder(l5) { err -> assertNull(err); d1 = true }
            await { d1 }
            secondStore.deleteEmptyFolder(l4) { err -> assertNull(err); d2 = true }
            await { d2 }

            // Non-empty "数学" still holds Beta; moving Beta back to root lets us delete "数学".
            var betaRoot = false
            secondStore.moveDocumentToFolder(betaId, null) { err -> assertNull(err); betaRoot = true }
            await { betaRoot }
            var dSub = false
            secondStore.deleteEmptyFolder(subId) { err -> assertNull(err); dSub = true }
            await { dSub }
            closeCleanly(secondStore)
        } finally {
            cleanupStore(secondStore)
            dir.deleteRecursively()
        }
    }

    @Test
    fun moveAndFavoriteDoNotTouchCoreGenerationsOrReadingPositionAndSavePreservesMetadata() {
        val dir = Files.createTempDirectory("org-isolation-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val note = store.create()
            val docId = note.documentId
            assertTrue(note.rename("Gen One"))
            assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(10.0), doubleArrayOf(10.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
            assertTrue(note.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(30.0), doubleArrayOf(30.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
            saveNotebook(store, note)

            assertTrue(note.rename("Gen Two"))
            assertTrue(note.edit(PreviewEdit.InsertPage).accepted)
            saveNotebook(store, note)

            val viewport = PreviewViewport().apply {
                configurePage(note.currentPage.width, note.currentPage.height)
                resize(800.0, 1200.0)
                gesture(400.0, 600.0, 400.0, 600.0, 1.5)
            }
            assertTrue(store.captureAndSaveReadingPosition(note, viewport))
            await { !store.hasInFlightReadingPositionWork(docId) }
            assertTrue(store.releaseActive(note))

            val before = readCoreSnapshot(dbFile, docId)
            assertNotNull(before.positionRecord)

            var folderId: String? = null
            var created = false
            store.createFolder("归档") { f, err -> assertNull(err); folderId = f?.id; created = true }
            await { created }
            assertNotNull(folderId)

            var moved = false
            store.moveDocumentToFolder(docId, folderId) { err -> assertNull(err); moved = true }
            await { moved }

            var favorited = false
            store.setFavorite(docId, true) { err -> assertNull(err); favorited = true }
            await { favorited }

            val afterOrg = readCoreSnapshot(dbFile, docId)
            assertEquals(before.revision, afterOrg.revision)
            assertEquals(before.modifiedAt, afterOrg.modifiedAt)
            assertContentEquals(before.headDescriptor, afterOrg.headDescriptor)
            assertEquals(before.bodySha, afterOrg.bodySha)
            assertEquals(before.backupRevision, afterOrg.backupRevision)
            assertEquals(before.backupModifiedAt, afterOrg.backupModifiedAt)
            assertContentEquals(before.backupDescriptor, afterOrg.backupDescriptor)
            assertEquals(before.backupSha, afterOrg.backupSha)
            assertEquals(before.operationCount, afterOrg.operationCount)
            assertEquals(before.taskCount, afterOrg.taskCount)
            assertEquals(before.positionRecord, afterOrg.positionRecord)
            assertEquals(before.positionUpdatedAt, afterOrg.positionUpdatedAt)

            // Reopen, edit (rename + insert page), save -> must preserve folder_id and favorite.
            var opened: OpenedDocument? = null
            store.open(docId) { doc, err -> assertNull(err); opened = doc }
            await { opened != null }
            val reopened = store.adopt(assertNotNull(opened))
            assertTrue(reopened.rename("Gen Three"))
            assertTrue(reopened.edit(PreviewEdit.InsertPage).accepted)
            saveNotebook(store, reopened)
            assertTrue(store.releaseActive(reopened))

            var filtered: List<NoteSummary>? = null
            store.list(
                NoteLibraryFilter(
                    folderFilter = FolderFilter.InFolder(assertNotNull(folderId)),
                    favoritesOnly = true,
                )
            ) { list, err -> assertNull(err); filtered = list }
            await { filtered != null }
            assertEquals(listOf(docId), filtered!!.map { it.id })
            assertEquals("Gen Three", filtered!!.single().title)
            assertEquals(folderId, filtered!!.single().folderId)
            assertTrue(filtered!!.single().favorite)

            // Even while a save is retained in the ledger (not yet persisted), list keeps folderId & favorite.
            val dir2 = Files.createTempDirectory("org-retained-meta-").toFile()
            val db2 = File(dir2, UnifiedStorageSchema.DATABASE_FILE_NAME)
            val s2 = NoteStore.isolated(context, dir2, useUnifiedSqlite = true)
            try {
                val n2 = s2.create()
                assertTrue(n2.rename("Pinned"))
                saveNotebook(s2, n2)
                assertTrue(s2.releaseActive(n2))
                var f2Id: String? = null
                var f2Done = false
                s2.createFolder("项目") { f, e -> assertNull(e); f2Id = f?.id; f2Done = true }
                await { f2Done }
                var orgDone = false
                s2.moveDocumentToFolder(n2.documentId, f2Id) { e -> assertNull(e); orgDone = true }
                await { orgDone }
                orgDone = false
                s2.setFavorite(n2.documentId, true) { e -> assertNull(e); orgDone = true }
                await { orgDone }

                var initialRows: List<NoteSummary>? = null
                s2.list(NoteLibraryFilter(folderFilter = FolderFilter.InFolder(assertNotNull(f2Id)), favoritesOnly = true)) { rows, err ->
                    assertNull(err); initialRows = rows
                }
                await { initialRows != null }
                assertEquals(listOf(n2.documentId), initialRows!!.map { it.id })

                // Reopen and edit without letting the write succeed by renaming the DB table temporarily.
                var opened2: OpenedDocument? = null
                s2.open(n2.documentId) { doc, err -> assertNull(err); opened2 = doc }
                await { opened2 != null }
                val adopted2 = s2.adopt(assertNotNull(opened2))
                assertTrue(adopted2.rename("Pinned Unsaved"))
                SQLiteDatabase.openDatabase(db2.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    db.execSQL("CREATE TRIGGER block_doc_update BEFORE UPDATE ON document BEGIN SELECT RAISE(ABORT, 'blocked'); END")
                }
                var saveFinished = false
                assertTrue(s2.save(adopted2.captureRecovery()) { _, err ->
                    assertNotNull(err); saveFinished = true
                })
                await { saveFinished }
                assertEquals(1, s2.ownerRetirementStatus().retryRequired)

                // Even with catalog read succeeding against old DB row, retained summary preserves folder/favorite.
                var duringSave: List<NoteSummary>? = null
                s2.list(NoteLibraryFilter(folderFilter = FolderFilter.InFolder(assertNotNull(f2Id)), favoritesOnly = true)) { rows, err ->
                    assertNull(err); duringSave = rows
                }
                await { duringSave != null }
                assertEquals(listOf(n2.documentId), duringSave!!.map { it.id })
                assertEquals("Pinned Unsaved", duringSave!!.single().title)
                assertTrue(duringSave!!.single().unsavedRecovery)
                assertEquals(f2Id, duringSave!!.single().folderId)
                assertTrue(duringSave!!.single().favorite)
            } finally {
                cleanupStore(s2)
                dir2.deleteRecursively()
            }
            closeCleanly(store)
        } finally {
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyNcpCanBeMovedAndFavoritedWithoutModifyingOriginalFile() {
        val dir = Files.createTempDirectory("org-legacy-ncp-").toFile()
        val legacyId = "legacy-org-note"
        val legacyFile = File(dir, "$legacyId.ncp")
        val legacyBytes = PagedPreviewNotebook.create(legacyId, "Legacy Org", "s-leg")
            .capture().encode().toByteArray(Charsets.UTF_8)
        legacyFile.writeBytes(legacyBytes)
        val shaBefore = sha256(legacyFile.readBytes())

        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            var folderId: String? = null
            var fDone = false
            store.createFolder("旧笔记") { f, e -> assertNull(e); folderId = f?.id; fDone = true }
            await { fDone }

            // Visible under RootOnly before migration, invisible under InFolder.
            var rootRows: List<NoteSummary>? = null
            store.list(NoteLibraryFilter(folderFilter = FolderFilter.RootOnly)) { rows, err -> assertNull(err); rootRows = rows }
            await { rootRows != null }
            assertEquals(listOf(legacyId), rootRows!!.map { it.id })

            var moveDone = false
            store.moveDocumentToFolder(legacyId, assertNotNull(folderId)) { err -> assertNull(err); moveDone = true }
            await { moveDone }
            var favDone = false
            store.setFavorite(legacyId, true) { err -> assertNull(err); favDone = true }
            await { favDone }

            var inFolderRows: List<NoteSummary>? = null
            store.list(NoteLibraryFilter(folderFilter = FolderFilter.InFolder(assertNotNull(folderId)), favoritesOnly = true)) { rows, err ->
                assertNull(err); inFolderRows = rows
            }
            await { inFolderRows != null }
            assertEquals(listOf(legacyId), inFolderRows!!.map { it.id })
            assertEquals("Legacy Org", inFolderRows!!.single().title)
            assertEquals(shaBefore, sha256(legacyFile.readBytes()))
            closeCleanly(store)
        } finally {
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleFolderDialogAndInFlightOrgResultRespectViewGeneration() {
        val dir = Files.createTempDirectory("org-generation-").toFile()
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val docId = createSavedNote(store, "Gen Guard")
            var folderId: String? = null
            var fDone = false
            store.createFolder("原目录") { f, e -> assertNull(e); folderId = f?.id; fDone = true }
            await { fDone }

            setSingleton(store)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val activity = controller.get()
            awaitIdle(store)
            ShadowToast.reset()

            // Open delete-folder confirmation, advance generation, click delete -> must not submit write.
            findButton(activity, "原目录").performClick()
            awaitIdle(store)
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "删除空目录")
            val confirmDelete = latestDialog()
            advanceGeneration(activity)
            confirmDelete.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).runOneTask()
            assertEquals(0, requestsInFlight(store))

            // In-flight favorite failure result delivered after generation advance must not disturb UI or show toast.
            val missingNoteRow = NoteSummary("missing-org-note", "Missing", modified = 1L)
            val gate = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                executor(store).submit(Unit, 1024L, {
                    gate.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }) { _, _ -> dev.notecore.canvas.prototype.ResultDisposition.ACKNOWLEDGED }
                assertTrue(gate.await(5, TimeUnit.SECONDS))

                showNoteActions(activity, missingNoteRow)
                clickDialogItemByLabel(latestDialog(), "收藏")
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, requestsInFlight(store))
                advanceGeneration(activity)
            } finally {
                release.countDown()
            }
            awaitIdle(store)

            assertEquals("", status(activity).text.toString())
            assertEquals(0, ShadowToast.shownToastCount())
            assertNotNull(docId)

            // Folder still exists because stale delete confirmation was blocked.
            var remainingFolders: List<FolderRowSummary>? = null
            store.listFolders { rows, err -> assertNull(err); remainingFolders = rows }
            await { remainingFolders != null }
            assertEquals(listOf(folderId), remainingFolders!!.map { it.id })

            controller.pause().stop().destroy()
            closeCleanly(store)
        } finally {
            setSingleton(null)
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun folderTreeTrashAndRestoreUiEnforcesGroupedNoteGuardAndEmptyTreeDisplay() {
        val dir = Files.createTempDirectory("org-folder-trash-ui-").toFile()
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val docId = createSavedNote(store, "归档方案")
            var parentId: String? = null
            var childId: String? = null
            var emptyId: String? = null
            var stepDone = false
            store.createFolder("产品") { f, e -> assertNull(e); parentId = f?.id; stepDone = true }
            await { stepDone }
            stepDone = false
            store.createFolder("规划", parentId) { f, e -> assertNull(e); childId = f?.id; stepDone = true }
            await { stepDone }
            stepDone = false
            store.createFolder("空目录组") { f, e -> assertNull(e); emptyId = f?.id; stepDone = true }
            await { stepDone }
            stepDone = false
            store.moveDocumentToFolder(docId, childId) { e -> assertNull(e); stepDone = true }
            await { stepDone }
            stepDone = false
            store.setFavorite(docId, true) { e -> assertNull(e); stepDone = true }
            await { stepDone }

            setSingleton(store)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val activity = controller.get()
            awaitIdle(store)

            // Enter "产品" and trash whole tree via 管理目录 -> 移入回收站（含子目录与笔记）.
            findButton(activity, "产品").performClick()
            awaitIdle(store)
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "移入回收站（含子目录与笔记）")
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(store)
            assertTrue(adapterNotes(activity).isEmpty())
            assertNull(findButtonOrNull(rootView(activity), "产品"))

            // Also trash empty folder "空目录组".
            findButton(activity, "空目录组").performClick()
            awaitIdle(store)
            findButton(activity, "管理目录").performClick()
            clickDialogItemByLabel(latestDialog(), "移入回收站（含子目录与笔记）")
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(store)

            // Switch to 回收站: both folder groups appear.
            findButton(activity, "回收站").performClick()
            awaitIdle(store)
            val prodGroupBtn = findButton(activity, "恢复目录：产品（2 目录 · 1 笔记）")
            assertNotNull(findButton(activity, "恢复目录：空目录组（1 目录 · 0 笔记）"))

            // Attempting single-note restore on grouped note is blocked with GROUPED_NOTE message.
            val trashedNote = adapterNotes(activity).single { it.id == docId }
            showNoteActions(activity, trashedNote)
            clickDialogItemByLabel(latestDialog(), "恢复到笔记列表")
            awaitIdle(store)
            assertTrue(status(activity).text.toString().contains("请整体恢复目录"))

            // Whole-tree restore of "产品" brings back both folders and note (with folderId & favorite intact).
            prodGroupBtn.performClick()
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitIdle(store)
            // Only empty folder group remains in trash -> empty message must NOT claim trash is empty!
            assertTrue(adapterNotes(activity).isEmpty())
            assertNotNull(findTextContaining(activity, "回收站中仅有已回收目录"))

            // Return to active library: "产品" -> "规划" contains "归档方案" with favorite=true.
            findButton(activity, "返回笔记").performClick()
            awaitIdle(store)
            findButton(activity, "产品").performClick()
            awaitIdle(store)
            findButton(activity, "规划").performClick()
            awaitIdle(store)
            val restored = adapterNotes(activity).single()
            assertEquals(docId, restored.id)
            assertEquals(childId, restored.folderId)
            assertTrue(restored.favorite)
            assertNotNull(emptyId)

            controller.pause().stop().destroy()
            closeCleanly(store)
        } finally {
            setSingleton(null)
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun folderSearchHitsOrderScopeTrashExclusionAndOpenNavigation() {
        val dir = Files.createTempDirectory("org-folder-search-ui-").toFile()
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val docId = createSavedNote(store, "无关标题")
            var faId: String? = null
            var subId: String? = null
            var trashedId: String? = null
            var done = false
            store.createFolder("Math 课程") { f, e -> assertNull(e); faId = f?.id; done = true }
            await { done }; done = false
            store.createFolder("math 习题", faId) { f, e -> assertNull(e); subId = f?.id; done = true }
            await { done }; done = false
            store.createFolder("Math 已回收") { f, e -> assertNull(e); trashedId = f?.id; done = true }
            await { done }; done = false
            store.trashFolderTree(trashedId!!) { _, e -> assertNull(e); done = true }
            await { done }; done = false
            store.moveDocumentToFolder(docId, subId) { e -> assertNull(e); done = true }
            await { done }

            setSingleton(store)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val activity = controller.get()
            awaitIdle(store)

            // Search "  mAtH  ": hits active folders, excludes trashed folder, shows empty-note hint with folder count.
            fun findSearchEditText(): EditText {
                fun search(view: View): EditText? {
                    if (view is EditText) return view
                    if (view is ViewGroup) {
                        for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
                    }
                    return null
                }
                return assertNotNull(search(rootView(activity)), "Search EditText not found")
            }
            findSearchEditText().setText("  mAtH  ")
            findButton(activity, "搜索").performClick()
            awaitIdle(store)

            assertNotNull(findButton(activity, "目录命中：Math 课程"))
            val subHit = findButton(activity, "目录命中：Math 课程 / math 习题")
            assertNull(findButtonOrNull(rootView(activity), "目录命中：Math 已回收"))
            assertNotNull(findTextContaining(activity, "已命中 2 个目录"))

            // RootOnly hides folder hits.
            findButton(activity, "未归档").performClick()
            awaitIdle(store)
            assertNull(findButtonOrNull(rootView(activity), "目录命中：Math 课程"))

            // Back to 全部 keeps search and restores folder hits; tapping nested folder hit opens it and clears search!
            findButton(activity, "全部").performClick()
            awaitIdle(store)
            findButton(activity, "目录命中：Math 课程 / math 习题").performClick()
            awaitIdle(store)
            assertNotNull(findTextContaining(activity, "目录：Math 课程 / math 习题"))
            assertEquals(listOf(docId), adapterNotes(activity).map { it.id })
            assertEquals("", findSearchEditText().text.toString())
            assertNotNull(subHit)

            controller.pause().stop().destroy()
            closeCleanly(store)
        } finally {
            setSingleton(null)
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun libraryViewModePreferenceTogglesPersistsAcrossRecreateAndFallsBackOnInvalidPref() {
        val dir = Files.createTempDirectory("org-view-mode-ui-").toFile()
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        val prefs = context.getSharedPreferences("notecore-preview-library", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val docId = createSavedNote(store, "视图偏好笔记")
            setSingleton(store)

            fun findGridView(activity: MainActivity): android.widget.GridView? {
                fun search(view: View): android.widget.GridView? {
                    if (view is android.widget.GridView) return view
                    if (view is ViewGroup) {
                        for (i in 0 until view.childCount) search(view.getChildAt(i))?.let { return it }
                    }
                    return null
                }
                return search(rootView(activity))
            }

            // Default starts in ListView.
            val c1 = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val a1 = c1.get()
            awaitIdle(store)
            assertNull(findGridView(a1))
            assertEquals(listOf(docId), adapterNotes(a1).map { it.id })

            // Toggle to GridView (2 columns) and persist preference.
            findButton(a1, "视图：列表").performClick()
            awaitIdle(store)
            val grid1 = assertNotNull(findGridView(a1))
            assertEquals(2, grid1.numColumns)
            assertEquals(1, grid1.adapter.count)
            assertNotNull(findButton(a1, "视图：网格"))
            c1.pause().stop().destroy()

            // Recreate MainActivity -> restores GridView preference.
            val c2 = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val a2 = c2.get()
            awaitIdle(store)
            val grid2 = assertNotNull(findGridView(a2))
            assertEquals(2, grid2.numColumns)
            assertEquals(1, grid2.adapter.count)
            c2.pause().stop().destroy()

            // Corrupt preference value safely falls back to ListView.
            prefs.edit().putString("view_mode_v1", "corrupt_mode").commit()
            val c3 = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val a3 = c3.get()
            awaitIdle(store)
            assertNull(findGridView(a3))
            assertNotNull(findButton(a3, "视图：列表"))
            assertEquals(listOf(docId), adapterNotes(a3).map { it.id })
            c3.pause().stop().destroy()

            closeCleanly(store)
        } finally {
            prefs.edit().clear().commit()
            setSingleton(null)
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }

    @Test
    fun trashPurgeShowsScopeAndImpactCancelsSafelyRejectsDriftAndPurgesConfirmed() {
        val dir = Files.createTempDirectory("org-trash-purge-ui-").toFile()
        val store = NoteStore.isolated(context, dir, useUnifiedSqlite = true)
        try {
            val activeId = createSavedNote(store, "保留活动笔记")
            val soloTrashId = createSavedNote(store, "独立回收笔记")
            val groupedNoteId = createSavedNote(store, "目录内回收笔记")
            val driftNoteId = createSavedNote(store, "漂移测试笔记")

            var emptyGroupId: String? = null
            var treeRootId: String? = null
            var done = false
            store.createFolder("空目录组") { f, err -> assertNull(err); emptyGroupId = f?.id; done = true }
            await { done }
            done = false
            store.createFolder("项目目录") { f, err -> assertNull(err); treeRootId = f?.id; done = true }
            await { done }

            done = false
            store.moveDocumentToFolder(groupedNoteId, assertNotNull(treeRootId)) { err -> assertNull(err); done = true }
            await { done }
            done = false
            store.trashFolderTree(assertNotNull(emptyGroupId)) { _, err -> assertNull(err); done = true }
            await { done }
            done = false
            store.trashFolderTree(assertNotNull(treeRootId)) { _, err -> assertNull(err); done = true }
            await { done }
            done = false
            store.setTrashed(soloTrashId, true) { err -> assertNull(err); done = true }
            await { done }

            setSingleton(store)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
            val activity = controller.get()
            awaitIdle(store)

            // Switch to Trash scope.
            findButton(activity, "回收站").performClick()
            awaitIdle(store)
            assertNotNull(findButton(activity, "清空回收站"))

            // Step 1: Open confirmation dialog, verify scope & impact details, and cancel safely.
            findButton(activity, "清空回收站").performClick()
            awaitIdle(store)
            val cancelDialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
            val cancelMsg = Shadows.shadowOf(cancelDialog).message.toString()
            assertTrue(cancelMsg.contains("2 个（2 个回收目录组，含 1 个空目录组）"), cancelMsg)
            assertTrue(cancelMsg.contains("2 份（手写笔记 2 份、PDF 0 份）"), cancelMsg)
            assertTrue(cancelMsg.contains("永久清空后无法从回收站恢复"), cancelMsg)
            cancelDialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            awaitIdle(store)
            assertEquals(2, adapterNotes(activity).size)

            // Step 2: Open dialog, then mutate trash before confirming -> must reject stale snapshot with zero purge.
            findButton(activity, "清空回收站").performClick()
            awaitIdle(store)
            val driftDialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
            done = false
            store.setTrashed(driftNoteId, true) { err -> assertNull(err); done = true }
            await { done }
            driftDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            awaitIdle(store)
            var groupsAfterDrift: List<TrashedFolderGroupSummary>? = null
            store.listTrashedFolderGroups { g, err -> assertNull(err); groupsAfterDrift = g }
            await { groupsAfterDrift != null }
            assertEquals(2, groupsAfterDrift!!.size)
            assertEquals(3, adapterNotes(activity).size)

            // Step 3: Re-inspect fresh snapshot (now 3 docs, 2 folder groups) and confirm purge.
            findButton(activity, "清空回收站").performClick()
            awaitIdle(store)
            val confirmDialog = assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
            val confirmMsg = Shadows.shadowOf(confirmDialog).message.toString()
            assertTrue(confirmMsg.contains("3 份（手写笔记 3 份、PDF 0 份）"), confirmMsg)
            confirmDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            awaitIdle(store)

            assertTrue(adapterNotes(activity).isEmpty())
            var groupsAfterPurge: List<TrashedFolderGroupSummary>? = null
            store.listTrashedFolderGroups { g, err -> assertNull(err); groupsAfterPurge = g }
            await { groupsAfterPurge != null }
            assertTrue(groupsAfterPurge!!.isEmpty())

            // Active note remains intact.
            findButton(activity, "返回笔记").performClick()
            awaitIdle(store)
            assertEquals(listOf(activeId), adapterNotes(activity).map { it.id })

            controller.pause().stop().destroy()
            closeCleanly(store)
        } finally {
            setSingleton(null)
            cleanupStore(store)
            dir.deleteRecursively()
        }
    }
}
