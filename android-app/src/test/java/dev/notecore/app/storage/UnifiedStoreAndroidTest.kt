package dev.notecore.app.storage

import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.canvas.prototype.LayerId
import dev.notecore.canvas.prototype.SceneId
import dev.notecore.canvas.prototype.SceneSnapshot
import dev.notecore.document.DocumentRoot
import dev.notecore.document.PageDescriptor
import dev.notecore.document.PageId
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewReadingPosition
import dev.notecore.storage.BackupOrigin
import dev.notecore.storage.ReadingPositionReadResult
import dev.notecore.storage.ReadingPositionWriteOutcome
import dev.notecore.storage.ReadingPositionWriteResult
import dev.notecore.storage.SaveDocumentRequest
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.UnifiedStorageException
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android `SQLiteDatabase` adapter verification against real pinned `alpha-v1` fixture.
 * Executed when the Android SDK 36 platform is installed (CI / dev host).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnifiedStoreAndroidTest {
    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "fixtures/storage/alpha-v1/alpha-v1.sqlite").isFile) return dir
            dir = dir.parentFile
        }
        error("Repository root not found")
    }

    @Test
    fun androidSqliteRoundTripAndPinnedAlphaV1Migration() {
        val dir = Files.createTempDirectory("android-unified-store-").toFile()
        val alphaFile = File(repoRoot(), "fixtures/storage/alpha-v1/alpha-v1.sqlite")
        val alphaShaBefore = sha256(alphaFile)
        val conn = AndroidUnifiedSqlDatabase(File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME))
        try {
            val store = dev.notecore.storage.UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, { 1_700_000_000_000L })
            store.openAndInitialize()
            store.ensureWorkspace("local")

            val payload = ByteArray(UnifiedStorageSchema.CHUNK_BYTES + 2048) { (it and 0xFF).toByte() }
            val receipt = store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-android-1",
                    workspaceId = "local",
                    documentId = "doc-android",
                    title = "Android Multi-Segment",
                    expectedRevision = -1L,
                    targetRevision = 0L,
                    bodyBytes = payload
                )
            )
            assertFalse(receipt.replayed)
            assertContentEquals(payload, assertNotNull(store.loadDocument("local", "doc-android")).bodyBytes)

            val alpha = AndroidAlphaV1Reader.readAll(alphaFile)
            val report = store.migrateAlphaV1("local", alpha.currents, alpha.backups)
            assertEquals(5, report.migratedCurrentCount)
            assertEquals(5, report.migratedBackupCount)
            assertNull(store.loadDocument("local", "synthetic-backup-only-orphan", includeTrashed = true))
            assertEquals(
                9L,
                assertNotNull(store.loadBackup("local", "synthetic-backup-only-orphan", BackupOrigin.ALPHA_V1_BACKUP)).summary.revision
            )
            assertEquals(alphaShaBefore, sha256(alphaFile))
        } finally {
            conn.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidRefusesDamagedDatabaseWithoutRecreating() {
        val dir = Files.createTempDirectory("android-unified-corrupt-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        try {
            dbFile.writeBytes("not-a-sqlite-database".encodeToByteArray().copyOf(4096))
            val original = dbFile.readBytes()
            val conn = AndroidUnifiedSqlDatabase(dbFile)
            try {
                val store = dev.notecore.storage.UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, { 1_700_000_000_000L })
                val error = try {
                    store.openAndInitialize()
                    null
                } catch (e: UnifiedStorageException) {
                    e
                }
                assertNotNull(error)
                assertEquals(StorageFailure.REPAIR_REQUIRED, error.failure)
                assertContentEquals(original, dbFile.readBytes())
            } finally {
                conn.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidUpgradesV1DatabaseToV2AndPersistsReadingPositionWithoutTouchingDocumentGenerations() {
        val dir = Files.createTempDirectory("android-unified-v2-pos-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val rawV0 = ByteArray(1024) { (it and 0xFF).toByte() }
        val rawV1 = ByteArray(1024) { ((it + 37) and 0xFF).toByte() }
        val v0Sha = MessageDigest.getInstance("SHA-256").digest(rawV0).joinToString("") { "%02x".format(it) }
        val v1Sha = MessageDigest.getInstance("SHA-256").digest(rawV1).joinToString("") { "%02x".format(it) }
        val v0Desc = dev.notecore.storage.StorageDescriptor(rawV0.size.toLong(), v0Sha).encode()
        val v1Desc = dev.notecore.storage.StorageDescriptor(rawV1.size.toLong(), v1Sha).encode()
        val emptyManifest = UnifiedStorageSchema.EMPTY_SHA256_HEX

        val seedConn = AndroidUnifiedSqlDatabase(dbFile)
        try {
            seedConn.configurePragmas()
            for (ddl in UnifiedStorageSchema.V1_DDL_STATEMENTS) {
                seedConn.exec(ddl)
            }
            seedConn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION_V1)
            seedConn.exec("INSERT INTO workspace VALUES ('local', 'local', NULL, 100)")
            seedConn.executeUpdate(
                "INSERT INTO document VALUES ('doc-a', 'local', NULL, 'paged', 'Doc A', 1, 1, ?, ?, 'app', 100, 120, NULL, 0)",
                listOf(dev.notecore.storage.SqlValue.Blob(v1Desc), dev.notecore.storage.SqlValue.Text(emptyManifest))
            )
            seedConn.executeUpdate(
                "INSERT INTO checkpoint_segment VALUES ('doc-a', 0, ?)",
                listOf(dev.notecore.storage.SqlValue.Blob(rawV1))
            )
            seedConn.executeUpdate(
                "INSERT INTO document_backup VALUES ('doc-a', 'local', 'Doc A', 0, 100, ?, ?, 120, 'app')",
                listOf(dev.notecore.storage.SqlValue.Blob(v0Desc), dev.notecore.storage.SqlValue.Text(emptyManifest))
            )
            seedConn.executeUpdate(
                "INSERT INTO backup_segment VALUES ('doc-a', 'app', 0, ?)",
                listOf(dev.notecore.storage.SqlValue.Blob(rawV0))
            )
        } finally {
            seedConn.close()
        }

        val preview = UnifiedPreviewDatabase(dir)
        try {
            assertEquals(ReadingPositionReadResult.Missing, preview.loadReadingPosition("doc-a"))

            val page = PageDescriptor(PageId("p1"), LayerId("l1"), 1000.0, 1400.0)
            val note = PagedPreviewNotebook(DocumentRoot.compose("Doc A", SceneSnapshot.empty(SceneId("doc-a")), listOf(page)), "s-android")
            val view = PreviewViewport().apply { resize(1000.0, 1400.0) }
            val r1 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = null))
            view.gesture(500.0, 700.0, 250.0, 350.0, 2.0)
            val r2 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = r1))

            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, r1),
                preview.saveReadingPosition("doc-a", r1)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REPLAYED, r1),
                preview.saveReadingPosition("doc-a", r1)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, r2),
                preview.saveReadingPosition("doc-a", r2)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, r2),
                preview.saveReadingPosition("doc-a", r1)
            )
            assertEquals(ReadingPositionReadResult.Valid(r2), preview.loadReadingPosition("doc-a"))

            val loaded = assertNotNull(preview.load("doc-a"))
            assertEquals(1L, loaded.revision)
            assertEquals(120L, loaded.modifiedAt)
            assertContentEquals(rawV1, loaded.checkpoint)
            assertContentEquals(rawV0, assertNotNull(preview.loadPrevious("doc-a")).checkpoint)
        } finally {
            preview.close()
        }

        val checkConn = AndroidUnifiedSqlDatabase(dbFile)
        try {
            assertEquals(UnifiedStorageSchema.SCHEMA_VERSION, checkConn.userVersion())
            checkConn.executeUpdate(
                "UPDATE reading_position SET record_text = 'broken' WHERE workspace_id = 'local' AND document_id = 'doc-a'",
                emptyList()
            )
        } finally {
            checkConn.close()
        }

        val reopened = UnifiedPreviewDatabase(dir)
        try {
            assertEquals(ReadingPositionReadResult.Corrupt, reopened.loadReadingPosition("doc-a"))
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_CORRUPT_EXISTING, null),
                reopened.saveReadingPosition("doc-a", "invalid")
            )
            assertContentEquals(rawV1, assertNotNull(reopened.load("doc-a")).checkpoint)
        } finally {
            reopened.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidLibraryOrganizationPersistsFoldersFavoriteAndSortAcrossReopen() {
        val dir = Files.createTempDirectory("android-unified-org-").toFile()
        val body0 = ByteArray(1024) { ((it * 7) and 0xFF).toByte() }
        val body1 = ByteArray(1024) { ((it * 13 + 3) and 0xFF).toByte() }
        val body2 = ByteArray(1024) { ((it * 19 + 5) and 0xFF).toByte() }

        val preview = UnifiedPreviewDatabase(dir)
        try {
            val f1 = preview.createFolder("f-root", "学习") as dev.notecore.storage.FolderMutationResult.Committed
            assertEquals(1, f1.folder.depth)
            val f2 = preview.createFolder("f-sub", "数学", "f-root") as dev.notecore.storage.FolderMutationResult.Committed
            assertEquals(2, f2.folder.depth)
            assertEquals(
                dev.notecore.storage.FolderMutationResult.Rejected(dev.notecore.storage.LibraryOrgFailure.NOT_EMPTY),
                preview.deleteEmptyFolder("f-root")
            )

            assertTrue(preview.save("doc-b", "Beta", 0L, body0))
            assertTrue(preview.save("doc-b", "Beta", 1L, body1))
            assertTrue(preview.save("doc-a", "Alpha", 0L, body0))

            assertTrue(preview.moveDocumentToFolder("doc-b", "f-sub") is dev.notecore.storage.DocumentMetadataMutationResult.Committed)
            assertTrue(preview.setFavorite("doc-b", true) is dev.notecore.storage.DocumentMetadataMutationResult.Committed)
            assertEquals(
                dev.notecore.storage.FolderMutationResult.Rejected(dev.notecore.storage.LibraryOrgFailure.NOT_EMPTY),
                preview.deleteEmptyFolder("f-sub")
            )

            // Saving a new revision must preserve folderId and favorite.
            assertTrue(preview.save("doc-b", "Beta Rev2", 2L, body2))
        } finally {
            preview.close()
        }

        val reopened = UnifiedPreviewDatabase(dir)
        try {
            assertEquals(listOf("f-root"), reopened.listFolders(dev.notecore.storage.FolderFilter.RootOnly).map { it.id })
            assertEquals(listOf("f-sub"), reopened.listFolders(dev.notecore.storage.FolderFilter.InFolder("f-root")).map { it.id })

            val inSub = reopened.listDocuments(
                dev.notecore.app.NoteListScope.ACTIVE,
                folderFilter = dev.notecore.storage.FolderFilter.InFolder("f-sub")
            )
            assertEquals(listOf("doc-b"), inSub.map { it.id })
            assertEquals("f-sub", inSub.single().folderId)
            assertTrue(inSub.single().favorite)

            val favs = reopened.listDocuments(
                dev.notecore.app.NoteListScope.ACTIVE,
                favoritesOnly = true
            )
            assertEquals(listOf("doc-b"), favs.map { it.id })

            val byTitle = reopened.listDocuments(
                dev.notecore.app.NoteListScope.ACTIVE,
                sort = dev.notecore.storage.LibraryDocumentSort.TITLE_ASC
            )
            assertEquals(listOf("doc-a", "doc-b"), byTitle.map { it.id })

            assertContentEquals(body2, assertNotNull(reopened.load("doc-b")).checkpoint)
            assertContentEquals(body1, assertNotNull(reopened.loadPrevious("doc-b")).checkpoint)

            assertTrue(reopened.moveDocumentToFolder("doc-b", null) is dev.notecore.storage.DocumentMetadataMutationResult.Committed)
            assertEquals(dev.notecore.storage.FolderMutationResult.Deleted("f-sub"), reopened.deleteEmptyFolder("f-sub"))
            assertEquals(dev.notecore.storage.FolderMutationResult.Deleted("f-root"), reopened.deleteEmptyFolder("f-root"))
        } finally {
            reopened.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidFolderTreeTrashAndRestorePersistsAcrossReopen() {
        val dir = Files.createTempDirectory("android-unified-folder-trash-").toFile()
        val body = ByteArray(1024) { ((it * 11 + 2) and 0xFF).toByte() }
        val preview = UnifiedPreviewDatabase(dir)
        try {
            assertTrue(preview.createFolder("f-top", "工作") is dev.notecore.storage.FolderMutationResult.Committed)
            assertTrue(preview.createFolder("f-child", "合同", "f-top") is dev.notecore.storage.FolderMutationResult.Committed)
            assertTrue(preview.save("doc-contract", "合同草案", 0L, body))
            assertTrue(preview.moveDocumentToFolder("doc-contract", "f-child") is dev.notecore.storage.DocumentMetadataMutationResult.Committed)
            assertTrue(preview.setFavorite("doc-contract", true) is dev.notecore.storage.DocumentMetadataMutationResult.Committed)

            val trashed = preview.trashFolderTree("f-top") as dev.notecore.storage.FolderTreeTrashResult.Trashed
            assertEquals(listOf("f-top", "f-child"), trashed.group.folders.map { it.id })
            assertEquals(listOf("doc-contract"), trashed.group.documentIds)
            assertTrue(preview.listFolders().isEmpty())
            assertTrue(preview.listDocuments(dev.notecore.app.NoteListScope.ACTIVE).isEmpty())
        } finally {
            preview.close()
        }

        val reopened = UnifiedPreviewDatabase(dir)
        try {
            val groups = reopened.listTrashedFolderGroups()
            assertEquals(1, groups.size)
            assertEquals("f-top", groups.single().rootFolder.id)
            assertEquals(listOf("doc-contract"), groups.single().documentIds)

            val restored = reopened.restoreFolderTree("f-top") as dev.notecore.storage.FolderTreeTrashResult.Restored
            assertEquals(listOf("f-child", "f-top"), restored.restoredFolderIds)
            assertEquals(listOf("doc-contract"), restored.restoredDocumentIds)
            assertTrue(reopened.listTrashedFolderGroups().isEmpty())
            val activeDocs = reopened.listDocuments(dev.notecore.app.NoteListScope.ACTIVE)
            assertEquals(1, activeDocs.size)
            assertEquals("f-child", activeDocs.single().folderId)
            assertTrue(activeDocs.single().favorite)
            assertContentEquals(body, assertNotNull(reopened.load("doc-contract")).checkpoint)
        } finally {
            reopened.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidManualTrashPurgePersistsAcrossReopenAndPreservesActiveNotes() {
        val dir = Files.createTempDirectory("android-unified-trash-purge-").toFile()
        val body = ByteArray(512) { ((it * 7 + 3) and 0xFF).toByte() }
        val preview = UnifiedPreviewDatabase(dir)
        try {
            assertTrue(preview.save("doc-active", "保留笔记", 0L, body))
            assertTrue(preview.createFolder("f-trash", "待清目录") is dev.notecore.storage.FolderMutationResult.Committed)
            assertTrue(preview.save("doc-in-folder", "目录内笔记", 0L, body))
            assertTrue(preview.moveDocumentToFolder("doc-in-folder", "f-trash") is dev.notecore.storage.DocumentMetadataMutationResult.Committed)
            assertTrue(preview.trashFolderTree("f-trash") is dev.notecore.storage.FolderTreeTrashResult.Trashed)

            val snap = preview.inspectTrashPurge()
            assertFalse(snap.isEmpty)
            assertEquals(1, snap.folderCount)
            assertEquals(1, snap.folderGroupCount)
            assertEquals(1, snap.pagedNoteCount)

            // Drift check: trashing another note invalidates old token.
            assertTrue(preview.save("doc-extra", "新增待清", 0L, body))
            preview.setDeleted("doc-extra", deleted = true)
            assertEquals(
                dev.notecore.storage.TrashPurgeResult.Rejected(dev.notecore.storage.TrashPurgeFailure.STALE_SNAPSHOT),
                preview.purgeTrash(snap.snapshotToken)
            )

            val updatedSnap = preview.inspectTrashPurge()
            assertEquals(2, updatedSnap.pagedNoteCount)
            val purged = preview.purgeTrash(updatedSnap.snapshotToken) as dev.notecore.storage.TrashPurgeResult.Purged
            assertEquals(listOf("f-trash"), purged.purgedFolderIds)
            assertEquals(listOf("doc-extra", "doc-in-folder"), purged.purgedDocumentIds)
        } finally {
            preview.close()
        }

        val reopened = UnifiedPreviewDatabase(dir)
        try {
            assertTrue(reopened.inspectTrashPurge().isEmpty)
            assertTrue(reopened.listTrashedFolderGroups().isEmpty())
            assertTrue(reopened.listDocuments(dev.notecore.app.NoteListScope.TRASH).isEmpty())
            assertEquals(listOf("doc-active"), reopened.listDocuments(dev.notecore.app.NoteListScope.ACTIVE).map { it.id })
            assertContentEquals(body, assertNotNull(reopened.load("doc-active")).checkpoint)
        } finally {
            reopened.close()
            dir.deleteRecursively()
        }
    }
}
