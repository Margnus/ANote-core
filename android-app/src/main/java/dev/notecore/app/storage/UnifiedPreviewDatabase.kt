package dev.notecore.app.storage

import dev.notecore.app.AlphaBackupNote
import dev.notecore.app.AlphaStoredNote
import dev.notecore.app.AlphaStoredRow
import dev.notecore.app.NoteListScope
import dev.notecore.app.RestoreVersion
import dev.notecore.storage.BackupOrigin
import dev.notecore.storage.DocumentKind
import dev.notecore.storage.DocumentMetadataMutationResult
import dev.notecore.storage.DocumentRowSummary
import dev.notecore.storage.FolderFilter
import dev.notecore.storage.FolderMutationResult
import dev.notecore.storage.FolderRowSummary
import dev.notecore.storage.LegacyArchiveStatus
import dev.notecore.storage.LegacyNcpMigrationRequest
import dev.notecore.storage.LegacySourceKind
import dev.notecore.storage.LibraryDocumentSort
import dev.notecore.storage.ReadingPositionReadResult
import dev.notecore.storage.ReadingPositionWriteResult
import dev.notecore.storage.SaveDocumentRequest
import dev.notecore.storage.SqlValue
import dev.notecore.storage.StorageClock
import dev.notecore.storage.UnifiedStoreCoordinator
import dev.notecore.storage.UnifiedStorageSchema
import dev.notecore.storage.use
import java.io.File

/**
 * Serial-worker-owned adapter exposing the preview library contract over ADR-0026 unified SQLite
 * (`notecore.sqlite`). Does not modify `AlphaNoteDatabase`; if a legacy `alpha-library.sqlite`
 * exists in the same directory, it is migrated strictly read-only on first open while keeping the
 * original database untouched as a rollback window.
 */
internal class UnifiedPreviewDatabase(
    private val directory: File,
    private val clock: StorageClock = StorageClock(System::currentTimeMillis),
    private val fileName: String = UnifiedStorageSchema.DATABASE_FILE_NAME,
    private val alphaFileName: String = "alpha-library.sqlite",
) {
    private var connection: AndroidUnifiedSqlDatabase? = null
    private var coordinator: UnifiedStoreCoordinator? = null

    private fun ensureOpen(): UnifiedStoreCoordinator {
        coordinator?.let { return it }
        val dbFile = File(directory, fileName)
        val conn = AndroidUnifiedSqlDatabase(dbFile)
        val store = UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, clock)
        try {
            store.openAndInitialize()
            store.ensureWorkspace(WORKSPACE_ID)
            // Only a published coordinator means migration succeeded. A failed open must
            // retry before legacy NCP import or writes can claim an alpha document ID.
            val alphaFile = File(directory, alphaFileName)
            if (alphaFile.exists()) {
                val snapshot = AndroidAlphaV1Reader.readAll(alphaFile)
                store.migrateAlphaV1(WORKSPACE_ID, snapshot.currents, snapshot.backups)
            }
            connection = conn
            coordinator = store
            return store
        } catch (error: Throwable) {
            conn.close()
            throw error
        }
    }

    fun contains(id: String): Boolean {
        ensureOpen()
        val conn = checkNotNull(connection)
        return conn.query(
            "SELECT 1 FROM ${UnifiedStorageSchema.Tables.DOCUMENT} WHERE workspace_id = ? AND id = ? LIMIT 1",
            listOf(SqlValue.Text(WORKSPACE_ID), SqlValue.Text(id))
        ).use { rs -> rs.next() }
    }

    fun load(id: String): AlphaStoredNote? {
        val store = ensureOpen()
        val loaded = store.loadDocument(WORKSPACE_ID, id, includeTrashed = true) ?: return null
        val s = loaded.summary
        return AlphaStoredNote(
            id = s.id,
            title = s.title,
            revision = s.revision,
            modifiedAt = s.modifiedAt,
            checkpoint = loaded.bodyBytes,
            deletedAt = s.deletedAt,
            hasPrevious = s.hasAppBackup || s.hasAlphaV1Backup,
        )
    }

    fun loadPrevious(id: String): AlphaBackupNote? {
        val store = ensureOpen()
        val loaded = store.loadBackup(WORKSPACE_ID, id, BackupOrigin.APP)
            ?: store.loadBackup(WORKSPACE_ID, id, BackupOrigin.ALPHA_V1_BACKUP)
            ?: return null
        val s = loaded.summary
        return AlphaBackupNote(
            id = s.documentId,
            title = s.title,
            revision = s.revision,
            modifiedAt = s.modifiedAt,
            checkpoint = loaded.bodyBytes,
        )
    }

    fun rows(scope: NoteListScope, limit: Int): List<AlphaStoredRow> {
        val store = ensureOpen()
        return store.listDocuments(WORKSPACE_ID, trashed = scope == NoteListScope.TRASH, limit = limit, kind = dev.notecore.storage.DocumentKind.PAGED).map { s ->
            AlphaStoredRow(
                id = s.id,
                title = s.title,
                revision = s.revision,
                modifiedAt = s.modifiedAt,
                deletedAt = s.deletedAt,
                hasPrevious = s.hasAppBackup || s.hasAlphaV1Backup,
            )
        }
    }

    /** Returns false for an identical retry; never replaces the previous generation on retry. */
    fun save(id: String, title: String, revision: Long, checkpoint: ByteArray): Boolean {
        val store = ensureOpen()
        val bodySha = AndroidUnifiedStoreFactory.sha256.sha256Hex(checkpoint)
        val current = store.loadDocument(WORKSPACE_ID, id, includeTrashed = true)
        val expectedRevision: Long
        val targetRevision: Long
        if (current == null) {
            expectedRevision = -1L
            targetRevision = revision.coerceAtLeast(0L)
        } else {
            if (current.summary.deletedAt != null) {
                throw IllegalStateException("Restore $id from trash before saving")
            }
            if (current.descriptor.sha256Hex == bodySha && current.summary.title == title) {
                return false
            }
            expectedRevision = current.summary.revision
            targetRevision = maxOf(revision, current.summary.revision + 1L)
        }
        val opId = "save:$id:$expectedRevision:$targetRevision:$bodySha"
        val receipt = store.saveDocument(
            SaveDocumentRequest(
                opId = opId,
                workspaceId = WORKSPACE_ID,
                documentId = id,
                title = title,
                expectedRevision = expectedRevision,
                targetRevision = targetRevision,
                bodyBytes = checkpoint,
                backupPrevious = current != null,
            )
        )
        return !receipt.replayed
    }

    fun insertLegacyIfAbsent(
        id: String,
        title: String,
        revision: Long,
        modifiedAt: Long,
        checkpoint: ByteArray,
    ): Boolean {
        val store = ensureOpen()
        val result = store.migrateLegacyNcp(
            LegacyNcpMigrationRequest(
                workspaceId = WORKSPACE_ID,
                documentId = id,
                title = title,
                revision = revision.coerceAtLeast(0L),
                modifiedAt = modifiedAt.coerceAtLeast(0L),
                sourceKind = LegacySourceKind.NCP_V2,
                rawBytes = checkpoint,
            )
        )
        return result.status == LegacyArchiveStatus.MIGRATED && !result.replayed
    }

    fun setDeleted(id: String, deleted: Boolean) {
        val store = ensureOpen()
        val current = store.loadDocument(WORKSPACE_ID, id, includeTrashed = true)
            ?: throw NoSuchElementException("Document not found: $id")
        if ((current.summary.deletedAt != null) == deleted) return
        val opId = "trash:$id:$deleted:${current.summary.revision}:${current.summary.modifiedAt}"
        store.setTrashed(opId, WORKSPACE_ID, id, deleted)
    }

    fun restorePrevious(id: String, expected: RestoreVersion? = null): Boolean {
        val store = ensureOpen()
        val current = store.loadDocument(WORKSPACE_ID, id, includeTrashed = true)
            ?: throw NoSuchElementException("Document not found: $id")
        if (current.summary.deletedAt != null) {
            throw IllegalStateException("Restore the note from trash before restoring content")
        }
        if (expected != null && (current.summary.revision != expected.revision || current.summary.modifiedAt != expected.modifiedAt)) {
            return false
        }
        val origin = when {
            current.summary.hasAppBackup -> BackupOrigin.APP
            current.summary.hasAlphaV1Backup -> BackupOrigin.ALPHA_V1_BACKUP
            else -> throw NoSuchElementException("No previous saved version: $id")
        }
        val opId = "restore:$id:${current.summary.revision}:${current.summary.modifiedAt}:${origin.sqlValue}"
        store.restoreBackup(
            opId = opId,
            workspaceId = WORKSPACE_ID,
            documentId = id,
            expectedRevision = expected?.revision,
            expectedModifiedAt = expected?.modifiedAt,
            backupOrigin = origin,
        )
        return true
    }

    fun loadReadingPosition(id: String): ReadingPositionReadResult =
        ensureOpen().loadReadingPosition(WORKSPACE_ID, id)

    fun saveReadingPosition(id: String, recordText: String): ReadingPositionWriteResult =
        ensureOpen().saveReadingPosition(WORKSPACE_ID, id, recordText)

    fun listFolders(
        parentFilter: FolderFilter = FolderFilter.Any,
        limit: Int = 200
    ): List<FolderRowSummary> =
        ensureOpen().listFolders(WORKSPACE_ID, parentFilter = parentFilter, limit = limit)

    fun createFolder(id: String, name: String, parentId: String? = null): FolderMutationResult =
        ensureOpen().createFolder(WORKSPACE_ID, id, name, parentId)

    fun renameFolder(id: String, name: String): FolderMutationResult =
        ensureOpen().renameFolder(WORKSPACE_ID, id, name)

    fun moveFolder(id: String, parentId: String?): FolderMutationResult =
        ensureOpen().moveFolder(WORKSPACE_ID, id, parentId)

    fun deleteEmptyFolder(id: String): FolderMutationResult =
        ensureOpen().deleteEmptyFolder(WORKSPACE_ID, id)

    fun trashFolderTree(id: String): dev.notecore.storage.FolderTreeTrashResult =
        ensureOpen().trashFolderTree(WORKSPACE_ID, id)

    fun restoreFolderTree(rootFolderId: String): dev.notecore.storage.FolderTreeTrashResult =
        ensureOpen().restoreFolderTree(WORKSPACE_ID, rootFolderId)

    fun listTrashedFolderGroups(limit: Int = 200): List<dev.notecore.storage.TrashedFolderGroupSummary> =
        ensureOpen().listTrashedFolderGroups(WORKSPACE_ID, limit)

    fun inspectTrashPurge(): dev.notecore.storage.TrashPurgeSnapshot =
        ensureOpen().inspectTrashPurge(WORKSPACE_ID)

    fun purgeTrash(expectedSnapshotToken: String): dev.notecore.storage.TrashPurgeResult =
        ensureOpen().purgeTrash(WORKSPACE_ID, expectedSnapshotToken)

    fun moveDocumentToFolder(id: String, folderId: String?): DocumentMetadataMutationResult =
        ensureOpen().moveDocumentToFolder(WORKSPACE_ID, id, folderId)

    fun setFavorite(id: String, favorite: Boolean): DocumentMetadataMutationResult =
        ensureOpen().setDocumentFavorite(WORKSPACE_ID, id, favorite)

    fun listDocuments(
        scope: NoteListScope,
        folderFilter: FolderFilter = FolderFilter.Any,
        favoritesOnly: Boolean = false,
        sort: LibraryDocumentSort = LibraryDocumentSort.UPDATED_DESC,
        limit: Int = 200
    ): List<DocumentRowSummary> =
        ensureOpen().listDocuments(
            workspaceId = WORKSPACE_ID,
            trashed = scope == NoteListScope.TRASH,
            limit = limit,
            kind = DocumentKind.PAGED,
            folderFilter = folderFilter,
            favoritesOnly = favoritesOnly,
            sort = sort
        )

    fun close() {
        connection?.close()
        connection = null
        coordinator = null
    }

    internal companion object {
        const val WORKSPACE_ID = "local"
    }
}
