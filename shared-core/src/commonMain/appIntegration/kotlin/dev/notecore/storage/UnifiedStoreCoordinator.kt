package dev.notecore.storage

import dev.notecore.document.PreviewReadingPosition
import dev.notecore.document.hasValidUnicode
import dev.notecore.library.LibraryFolderRules

/**
 * Serial single-process coordinator implementing ADR-0026 unified SQLite storage:
 * - schema v2 initialization & atomic v1->v2 upgrade with strict `user_version` guard (never wipes/downgrades)
 * - 256 KiB segmented checkpoint & backup writes/reads with 48-byte descriptor verification
 * - single-transaction document + segment + manifest + operation commit & idempotent replay
 * - fail-closed resource manifest, reader pin, and GC eligibility checks
 * - monotonic device-local reading position persistence (`reading_position`, fail-closed on corrupt rows)
 * - read-only `alpha-v1` (UNION of current/backup incl. orphans) and legacy `.ncp` migration
 */
enum class DocumentKind(val sqlValue: String) {
    PAGED("paged"),
    PDF("pdf");

    companion object {
        fun fromSql(value: String): DocumentKind =
            entries.firstOrNull { it.sqlValue == value }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown document kind: $value")
    }
}

enum class DocumentOrigin(val sqlValue: String) {
    APP("app"),
    LEGACY_NCP("legacy_ncp"),
    ALPHA_V1("alpha_v1"),
    PDF_IMPORT("pdf_import"),
    BACKUP_IMPORT("backup_import");

    companion object {
        fun fromSql(value: String): DocumentOrigin =
            entries.firstOrNull { it.sqlValue == value }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown document origin: $value")
    }
}

enum class BackupOrigin(val sqlValue: String) {
    APP("app"),
    ALPHA_V1_BACKUP("alpha_v1_backup");

    companion object {
        fun fromSql(value: String): BackupOrigin =
            entries.firstOrNull { it.sqlValue == value }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown backup origin: $value")
    }
}

enum class LegacyArchiveStatus(val sqlValue: String) {
    MIGRATED("migrated"),
    SKIPPED_EXISTING("skipped_existing"),
    REJECTED("rejected"),
    REPAIR_REQUIRED("repair_required");

    companion object {
        fun fromSql(value: String): LegacyArchiveStatus =
            entries.firstOrNull { it.sqlValue == value }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown archive status: $value")
    }
}

enum class SavePhase {
    FIRST_SEGMENT,
    BEFORE_MANIFEST,
    BEFORE_OPERATION,
    BEFORE_COMMIT,
    BEFORE_UPGRADE_COMMIT,
    BEFORE_POSITION_COMMIT
}

sealed interface ReadingPositionReadResult {
    data object Missing : ReadingPositionReadResult
    data class Valid(val recordText: String) : ReadingPositionReadResult
    data object Corrupt : ReadingPositionReadResult
}

enum class ReadingPositionWriteOutcome {
    SAVED,
    REPLAYED,
    REJECTED_INVALID_OR_STALE,
    REJECTED_CORRUPT_EXISTING
}

data class ReadingPositionWriteResult(
    val outcome: ReadingPositionWriteOutcome,
    val storedRecord: String?
)

data class FolderRowSummary(
    val id: String,
    val workspaceId: String,
    val parentId: String?,
    val name: String,
    val depth: Int,
    val createdAt: Long,
    val modifiedAt: Long,
    val deletedAt: Long?
)

enum class LibraryDocumentSort {
    UPDATED_DESC,
    TITLE_ASC
}

sealed interface FolderFilter {
    data object Any : FolderFilter
    data object RootOnly : FolderFilter
    data class InFolder(val folderId: String) : FolderFilter
}

enum class LibraryOrgFailure {
    INVALID_ID,
    INVALID_NAME,
    ID_EXISTS,
    NOT_FOUND,
    WORKSPACE_MISMATCH,
    PARENT_NOT_FOUND,
    CYCLE,
    DEPTH_LIMIT,
    NOT_EMPTY,
    TRASHED_TARGET,
    NOT_TRASHED,
    NOT_GROUP_ROOT,
    GROUPED_NOTE,
    CAPACITY,
    CORRUPT_GRAPH
}

data class TrashedFolderGroupSummary(
    val rootFolder: FolderRowSummary,
    val folders: List<FolderRowSummary>,
    val documentIds: List<String>,
    val deletedAt: Long
)

sealed interface FolderTreeTrashResult {
    data class Trashed(val group: TrashedFolderGroupSummary) : FolderTreeTrashResult
    data class Restored(
        val rootFolder: FolderRowSummary,
        val restoredFolderIds: List<String>,
        val restoredDocumentIds: List<String>,
        val fellBackToRoot: Boolean
    ) : FolderTreeTrashResult
    data class Rejected(val reason: LibraryOrgFailure) : FolderTreeTrashResult
}

data class TrashPurgeDocumentItem(
    val id: String,
    val title: String,
    val kind: DocumentKind,
    val folderId: String?,
    val revision: Long,
    val deletedAt: Long
)

data class TrashPurgeSnapshot(
    val workspaceId: String,
    val snapshotToken: String,
    val folderGroups: List<TrashedFolderGroupSummary>,
    val trashedFolders: List<FolderRowSummary>,
    val trashedDocuments: List<TrashPurgeDocumentItem>,
    val pagedNoteCount: Int,
    val pdfDocumentCount: Int,
    val emptyFolderGroupCount: Int
) {
    val folderCount: Int get() = trashedFolders.size
    val folderGroupCount: Int get() = folderGroups.size
    val documentCount: Int get() = trashedDocuments.size
    val isEmpty: Boolean get() = trashedFolders.isEmpty() && trashedDocuments.isEmpty()
}

enum class TrashPurgeFailure {
    INVALID_ID,
    EMPTY_TRASH,
    STALE_SNAPSHOT,
    BLOCKED_BY_ACTIVE_READER
}

sealed interface TrashPurgeResult {
    data class Purged(
        val snapshotToken: String,
        val purgedFolderIds: List<String>,
        val purgedDocumentIds: List<String>,
        val purgedFolderGroupCount: Int,
        val purgedPagedNoteCount: Int,
        val purgedPdfDocumentCount: Int
    ) : TrashPurgeResult
    data class Rejected(val reason: TrashPurgeFailure) : TrashPurgeResult
}

sealed interface FolderMutationResult {
    data class Committed(val folder: FolderRowSummary) : FolderMutationResult
    data class Deleted(val folderId: String) : FolderMutationResult
    data class Rejected(val reason: LibraryOrgFailure) : FolderMutationResult
}

sealed interface DocumentMetadataMutationResult {
    data class Committed(val summary: DocumentRowSummary) : DocumentMetadataMutationResult
    data class Rejected(val reason: LibraryOrgFailure) : DocumentMetadataMutationResult
}

data class SaveDocumentRequest(
    val opId: String,
    val workspaceId: String,
    val documentId: String,
    val folderId: String? = null,
    val documentKind: DocumentKind = DocumentKind.PAGED,
    val title: String,
    val expectedRevision: Long,
    val targetRevision: Long,
    val formatVersion: Int = 1,
    val bodyBytes: ByteArray,
    val manifest: List<ManifestEntry> = emptyList(),
    val origin: DocumentOrigin = DocumentOrigin.APP,
    val favorite: Boolean = false,
    val backupPrevious: Boolean = true
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SaveDocumentRequest &&
            opId == other.opId && workspaceId == other.workspaceId && documentId == other.documentId &&
            folderId == other.folderId && documentKind == other.documentKind && title == other.title &&
            expectedRevision == other.expectedRevision && targetRevision == other.targetRevision &&
            formatVersion == other.formatVersion && bodyBytes.contentEquals(other.bodyBytes) &&
            manifest == other.manifest && origin == other.origin && favorite == other.favorite &&
            backupPrevious == other.backupPrevious)

    override fun hashCode(): Int {
        var result = opId.hashCode()
        result = 31 * result + workspaceId.hashCode()
        result = 31 * result + documentId.hashCode()
        result = 31 * result + targetRevision.hashCode()
        result = 31 * result + bodyBytes.contentHashCode()
        return result
    }
}

data class SaveReceipt(
    val opId: String,
    val workspaceId: String,
    val documentId: String,
    val revision: Long,
    val modifiedAt: Long,
    val bodyDigestHex: String,
    val manifestDigestHex: String,
    val replayed: Boolean,
    val durability: StorageDurability = StorageDurability.DURABLE_COMMITTED
)

data class DocumentRowSummary(
    val id: String,
    val workspaceId: String,
    val folderId: String?,
    val kind: DocumentKind,
    val title: String,
    val revision: Long,
    val formatVersion: Int,
    val manifestDigestHex: String,
    val origin: DocumentOrigin,
    val createdAt: Long,
    val modifiedAt: Long,
    val deletedAt: Long?,
    val favorite: Boolean,
    val hasAppBackup: Boolean,
    val hasAlphaV1Backup: Boolean
)

data class BackupRowSummary(
    val documentId: String,
    val workspaceId: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val manifestDigestHex: String,
    val backedUpAt: Long,
    val origin: BackupOrigin
)

data class LoadedDocument(
    val summary: DocumentRowSummary,
    val descriptor: StorageDescriptor,
    val bodyBytes: ByteArray,
    val manifest: List<ManifestEntry>
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is LoadedDocument &&
            summary == other.summary && descriptor == other.descriptor &&
            bodyBytes.contentEquals(other.bodyBytes) && manifest == other.manifest)

    override fun hashCode(): Int = 31 * summary.hashCode() + bodyBytes.contentHashCode()
}

data class LoadedBackup(
    val summary: BackupRowSummary,
    val descriptor: StorageDescriptor,
    val bodyBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is LoadedBackup &&
            summary == other.summary && descriptor == other.descriptor &&
            bodyBytes.contentEquals(other.bodyBytes))

    override fun hashCode(): Int = 31 * summary.hashCode() + bodyBytes.contentHashCode()
}

data class AlphaV1RawCurrentRow(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val checkpointBytes: ByteArray,
    val deletedAt: Long?,
    val alphaOrigin: String
)

data class AlphaV1RawBackupRow(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val checkpointBytes: ByteArray,
    val backedUpAt: Long
)

data class AlphaV1MigrationItemResult(
    val documentId: String,
    val currentStatus: LegacyArchiveStatus?,
    val backupStatus: LegacyArchiveStatus?
)

data class AlphaV1MigrationReport(
    val items: List<AlphaV1MigrationItemResult>,
    val migratedCurrentCount: Int,
    val migratedBackupCount: Int,
    val skippedExistingCount: Int
)

data class LegacyNcpMigrationRequest(
    val workspaceId: String,
    val documentId: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val sourceKind: LegacySourceKind,
    val rawBytes: ByteArray
)

data class LegacyNcpMigrationResult(
    val documentId: String,
    val status: LegacyArchiveStatus,
    val sourceSha256Hex: String,
    val replayed: Boolean
)

/** Snapshot evidence only. Never authorizes retiring or unlinking a resource. */
data class ResourceReferenceAudit(
    val decision: ResourceGcDecision,
    val manifestRows: Int,
    val activeTasks: Int,
    val readerPins: Int,
    val manifestsVerified: Boolean,
    val externalSourcesComplete: Boolean
)

class UnifiedStoreCoordinator(
    private val connection: UnifiedSqlConnection,
    private val hasher: Sha256Digest,
    private val clock: StorageClock,
    private val faultHook: (SavePhase) -> Unit = {}
) {
    private var initialized = false

    fun openAndInitialize() {
        val initial = connection.userVersion()
        if (initial != 0 &&
            initial != UnifiedStorageSchema.SCHEMA_VERSION_V1 &&
            initial != UnifiedStorageSchema.SCHEMA_VERSION
        ) {
            throw UnifiedStorageException(
                StorageFailure.UNSUPPORTED_SCHEMA,
                "Unsupported unified schema version: $initial (expected ${UnifiedStorageSchema.SCHEMA_VERSION_V1} or ${UnifiedStorageSchema.SCHEMA_VERSION})"
            )
        }
        connection.configurePragmas()
        val version = connection.userVersion()
        when (version) {
            0 -> {
                connection.inImmediateTransaction {
                    when (val innerVersion = connection.userVersion()) {
                        0 -> {
                            for (ddl in UnifiedStorageSchema.DDL_STATEMENTS) {
                                connection.exec(ddl)
                            }
                            connection.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION)
                        }
                        UnifiedStorageSchema.SCHEMA_VERSION_V1 -> {
                            upgradeV1ToV2InTransaction()
                        }
                        UnifiedStorageSchema.SCHEMA_VERSION -> {
                            verifySchemaTablesPresent(UnifiedStorageSchema.Tables.ALL)
                        }
                        else -> {
                            throw UnifiedStorageException(
                                StorageFailure.UNSUPPORTED_SCHEMA,
                                "Unsupported unified schema version: $innerVersion"
                            )
                        }
                    }
                }
            }
            UnifiedStorageSchema.SCHEMA_VERSION_V1 -> {
                connection.inImmediateTransaction {
                    when (val innerVersion = connection.userVersion()) {
                        UnifiedStorageSchema.SCHEMA_VERSION_V1 -> {
                            upgradeV1ToV2InTransaction()
                        }
                        UnifiedStorageSchema.SCHEMA_VERSION -> {
                            verifySchemaTablesPresent(UnifiedStorageSchema.Tables.ALL)
                        }
                        else -> {
                            throw UnifiedStorageException(
                                StorageFailure.UNSUPPORTED_SCHEMA,
                                "Unsupported unified schema version: $innerVersion"
                            )
                        }
                    }
                }
            }
            UnifiedStorageSchema.SCHEMA_VERSION -> {
                verifySchemaTablesPresent(UnifiedStorageSchema.Tables.ALL)
            }
            else -> {
                throw UnifiedStorageException(
                    StorageFailure.UNSUPPORTED_SCHEMA,
                    "Unsupported unified schema version: $version (expected ${UnifiedStorageSchema.SCHEMA_VERSION})"
                )
            }
        }
        initialized = true
    }

    private fun queryTableNames(): Set<String> {
        val found = mutableSetOf<String>()
        connection.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
            while (rs.next()) {
                found.add(rs.row.getString(0))
            }
        }
        return found
    }

    private fun verifySchemaTablesPresent(expected: Set<String>) {
        val missing = expected - queryTableNames()
        if (missing.isNotEmpty()) {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Missing unified storage tables: ${missing.sorted().joinToString()}"
            )
        }
    }

    private fun upgradeV1ToV2InTransaction() {
        val found = queryTableNames()
        val missingV1 = UnifiedStorageSchema.Tables.V1 - found
        if (missingV1.isNotEmpty()) {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Cannot upgrade incomplete v1 schema; missing tables: ${missingV1.sorted().joinToString()}"
            )
        }
        if (UnifiedStorageSchema.Tables.READING_POSITION in found) {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Unexpected ${UnifiedStorageSchema.Tables.READING_POSITION} table in v1 schema"
            )
        }
        for (ddl in UnifiedStorageSchema.V2_UPGRADE_DDL_STATEMENTS) {
            connection.exec(ddl)
        }
        connection.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION)
        faultHook(SavePhase.BEFORE_UPGRADE_COMMIT)
    }

    fun loadReadingPosition(
        workspaceId: String,
        documentId: String
    ): ReadingPositionReadResult {
        requireInitialized()
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(documentId.isNotBlank() && documentId.length <= UnifiedStorageSchema.MAX_DOCUMENT_ID_LENGTH) {
            "Invalid documentId length: ${documentId.length}"
        }
        return connection.inReadSnapshot {
            val raw = queryReadingPositionRecord(workspaceId, documentId)
                ?: return@inReadSnapshot ReadingPositionReadResult.Missing
            if (PreviewReadingPosition.accepts(workspaceId, documentId, raw, raw)) {
                ReadingPositionReadResult.Valid(raw)
            } else {
                ReadingPositionReadResult.Corrupt
            }
        }
    }

    fun saveReadingPosition(
        workspaceId: String,
        documentId: String,
        proposedRecord: String
    ): ReadingPositionWriteResult {
        requireInitialized()
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(documentId.isNotBlank() && documentId.length <= UnifiedStorageSchema.MAX_DOCUMENT_ID_LENGTH) {
            "Invalid documentId length: ${documentId.length}"
        }
        return connection.inImmediateTransaction {
            val current = queryReadingPositionRecord(workspaceId, documentId)
            if (current != null && !PreviewReadingPosition.accepts(workspaceId, documentId, current, current)) {
                return@inImmediateTransaction ReadingPositionWriteResult(
                    ReadingPositionWriteOutcome.REJECTED_CORRUPT_EXISTING,
                    null
                )
            }
            if (!PreviewReadingPosition.accepts(workspaceId, documentId, current, proposedRecord)) {
                return@inImmediateTransaction ReadingPositionWriteResult(
                    ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE,
                    current
                )
            }
            if (current == proposedRecord) {
                return@inImmediateTransaction ReadingPositionWriteResult(
                    ReadingPositionWriteOutcome.REPLAYED,
                    current
                )
            }
            val now = nonNegativeNow()
            if (current == null) {
                connection.executeUpdate(
                    """
                    INSERT INTO ${UnifiedStorageSchema.Tables.READING_POSITION}
                        (workspace_id, document_id, record_text, updated_at)
                    VALUES (?, ?, ?, ?)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(workspaceId),
                        SqlValue.Text(documentId),
                        SqlValue.Text(proposedRecord),
                        SqlValue.Integer(now)
                    )
                )
            } else {
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.READING_POSITION}
                    SET record_text = ?, updated_at = ?
                    WHERE workspace_id = ? AND document_id = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(proposedRecord),
                        SqlValue.Integer(now),
                        SqlValue.Text(workspaceId),
                        SqlValue.Text(documentId)
                    )
                )
            }
            faultHook(SavePhase.BEFORE_POSITION_COMMIT)
            ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, proposedRecord)
        }
    }

    private fun queryReadingPositionRecord(workspaceId: String, documentId: String): String? =
        connection.query(
            "SELECT record_text FROM ${UnifiedStorageSchema.Tables.READING_POSITION} WHERE workspace_id = ? AND document_id = ?",
            listOf(SqlValue.Text(workspaceId), SqlValue.Text(documentId))
        ).use { rs ->
            if (!rs.next()) null else rs.row.getString(0)
        }

    private fun requireInitialized() {
        if (!initialized) {
            throw IllegalStateException("UnifiedStoreCoordinator.openAndInitialize() must be called first")
        }
    }

    fun ensureWorkspace(
        workspaceId: String,
        ownerKind: String = "local",
        accountId: String? = null
    ) {
        requireInitialized()
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(ownerKind == "local" || ownerKind == "account") { "Invalid ownerKind: $ownerKind" }
        connection.inImmediateTransaction {
            connection.executeUpdate(
                "INSERT OR IGNORE INTO ${UnifiedStorageSchema.Tables.WORKSPACE} (id, owner_kind, account_id, created_at) VALUES (?, ?, ?, ?)",
                listOf(
                    SqlValue.Text(workspaceId),
                    SqlValue.Text(ownerKind),
                    accountId?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Integer(nonNegativeNow())
                )
            )
        }
    }

    fun registerResource(
        workspaceId: String,
        sha256Hex: String,
        sizeBytes: Long,
        mime: String,
        state: ResourceState = ResourceState.PROMOTED
    ) {
        requireInitialized()
        require(isValidSha256Hex(sha256Hex)) { "Invalid sha256Hex" }
        require(sizeBytes > 0L) { "sizeBytes must be > 0" }
        require(mime.isNotBlank()) { "mime must not be blank" }
        val now = nonNegativeNow()
        val promotedAt = if (state == ResourceState.PROMOTED) SqlValue.Integer(now) else SqlValue.Null
        connection.inImmediateTransaction {
            connection.executeUpdate(
                """
                INSERT INTO ${UnifiedStorageSchema.Tables.RESOURCE}
                    (workspace_id, sha256, size_bytes, mime, state, promoted_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(workspace_id, sha256) DO UPDATE SET
                    size_bytes = excluded.size_bytes,
                    mime = excluded.mime,
                    state = excluded.state,
                    promoted_at = COALESCE(${UnifiedStorageSchema.Tables.RESOURCE}.promoted_at, excluded.promoted_at),
                    updated_at = excluded.updated_at
                """.trimIndent(),
                listOf(
                    SqlValue.Text(workspaceId),
                    SqlValue.Text(sha256Hex),
                    SqlValue.Integer(sizeBytes),
                    SqlValue.Text(mime),
                    SqlValue.Text(state.sqlValue),
                    promotedAt,
                    SqlValue.Integer(now)
                )
            )
        }
    }

    fun acquireReaderPin(
        pinId: String,
        workspaceId: String,
        sha256Hex: String,
        ownerKind: ReaderOwnerKind,
        ownerId: String,
        coordDomain: String,
        lockInode: String? = null
    ) {
        requireInitialized()
        require(pinId.isNotBlank() && ownerId.isNotBlank() && coordDomain.isNotBlank())
        require(isValidSha256Hex(sha256Hex))
        connection.inImmediateTransaction {
            val state = queryResourceState(workspaceId, sha256Hex)
                ?: throw UnifiedStorageException(StorageFailure.RESOURCE_MISSING, "Resource missing: $sha256Hex")
            if (!state.acceptsNewReference()) {
                throw UnifiedStorageException(
                    StorageFailure.RESOURCE_RETIRING,
                    "Resource state ${state.sqlValue} does not accept reader pins"
                )
            }
            connection.executeUpdate(
                """
                INSERT INTO ${UnifiedStorageSchema.Tables.READER_PIN}
                    (pin_id, workspace_id, sha256, owner_kind, owner_id, coord_domain, lock_inode, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(pinId),
                    SqlValue.Text(workspaceId),
                    SqlValue.Text(sha256Hex),
                    SqlValue.Text(ownerKind.sqlValue),
                    SqlValue.Text(ownerId),
                    SqlValue.Text(coordDomain),
                    lockInode?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Integer(nonNegativeNow())
                )
            )
        }
    }

    fun releaseReaderPin(
        pinId: String,
        workspaceId: String,
        sha256Hex: String,
        ownerKind: ReaderOwnerKind,
        ownerId: String
    ): Boolean {
        requireInitialized()
        return connection.inImmediateTransaction {
            connection.executeUpdate(
                """
                DELETE FROM ${UnifiedStorageSchema.Tables.READER_PIN}
                WHERE pin_id = ? AND workspace_id = ? AND sha256 = ? AND owner_kind = ? AND owner_id = ?
                """.trimIndent(),
                listOf(
                    SqlValue.Text(pinId),
                    SqlValue.Text(workspaceId),
                    SqlValue.Text(sha256Hex),
                    SqlValue.Text(ownerKind.sqlValue),
                    SqlValue.Text(ownerId)
                )
            ) == 1
        }
    }

    fun evaluateResourceGc(
        targetWorkspaceId: String,
        resourceWorkspaceId: String,
        sha256Hex: String,
        retentionCutoffMillis: Long?,
        enumerationComplete: Boolean,
        catalogVersionSupported: Boolean = true
    ): ResourceGcDecision = auditResourceReferences(
        targetWorkspaceId, resourceWorkspaceId, sha256Hex, retentionCutoffMillis,
        pdfStoreMigrated = enumerationComplete, outboxScanned = enumerationComplete,
        catalogVersionSupported = catalogVersionSupported
    ).decision

    fun auditResourceReferences(
        targetWorkspaceId: String,
        resourceWorkspaceId: String,
        sha256Hex: String,
        retentionCutoffMillis: Long?,
        pdfStoreMigrated: Boolean = false,
        outboxScanned: Boolean = false,
        catalogVersionSupported: Boolean = true
    ): ResourceReferenceAudit {
        requireInitialized()
        require(isValidSha256Hex(sha256Hex))
        return connection.inReadSnapshot {
            val externalComplete = pdfStoreMigrated && outboxScanned
            val unsupported = ResourceReferenceAudit(
                ResourceGcDecision.REJECT_UNSUPPORTED_CATALOG, 0, 0, 0, false, externalComplete
            )
            if (!catalogVersionSupported || connection.userVersion() != UnifiedStorageSchema.SCHEMA_VERSION) {
                return@inReadSnapshot unsupported
            }
            val (state, promotedAt) = connection.query(
                "SELECT state, promoted_at FROM ${UnifiedStorageSchema.Tables.RESOURCE} WHERE workspace_id = ? AND sha256 = ?",
                listOf(SqlValue.Text(resourceWorkspaceId), SqlValue.Text(sha256Hex))
            ).use { rs ->
                if (!rs.next()) {
                    throw UnifiedStorageException(StorageFailure.RESOURCE_MISSING, "Resource missing: $sha256Hex")
                }
                val s = ResourceState.entries.firstOrNull { it.sqlValue == rs.row.getString(0) }
                    ?: return@inReadSnapshot unsupported
                val p = if (rs.row.isNull(1)) null else rs.row.getLong(1)
                s to p
            }
            val manifestRefs = countScalar(
                "SELECT COUNT(*) FROM ${UnifiedStorageSchema.Tables.RESOURCE_MANIFEST} WHERE workspace_id = ? AND sha256 = ?",
                listOf(SqlValue.Text(resourceWorkspaceId), SqlValue.Text(sha256Hex))
            )
            val pinRefs = countScalar(
                "SELECT COUNT(*) FROM ${UnifiedStorageSchema.Tables.READER_PIN} WHERE workspace_id = ? AND sha256 = ?",
                listOf(SqlValue.Text(resourceWorkspaceId), SqlValue.Text(sha256Hex))
            )
            val activeTaskRefs = countActiveTaskReferences(resourceWorkspaceId, sha256Hex)
            val verified = manifestsIntact(resourceWorkspaceId)
            val decision = ResourceGcRules.evaluate(
                ResourceGcInput(
                    targetWorkspaceId = targetWorkspaceId,
                    resourceWorkspaceId = resourceWorkspaceId,
                    state = state,
                    promotedAtMillis = promotedAt,
                    retentionCutoffMillis = retentionCutoffMillis,
                    catalogVersionSupported = catalogVersionSupported,
                    enumerationComplete = externalComplete && verified,
                    manifestRefCount = manifestRefs,
                    activeTaskRefCount = activeTaskRefs,
                    readerPinCount = pinRefs
                )
            )
            ResourceReferenceAudit(decision, manifestRefs, activeTaskRefs, pinRefs, verified, externalComplete)
        }
    }

    fun saveDocument(request: SaveDocumentRequest): SaveReceipt = commit(request, null, null)

    fun savePdf(
        workspaceId: String, expectedRevision: Long, checkpoint: PdfCheckpoint,
        inspection: PdfInspection, validator: PdfAnnotationValidator, legacyMetadata: ByteArray? = null
    ): SaveReceipt {
        val meta = checkpoint.metadata
        meta.verify(inspection)
        validator.validate(meta, checkpoint.annotations)
        require(legacyMetadata == null || (expectedRevision == -1L && legacyMetadata.isNotEmpty()))
        val body = checkpoint.encode()
        val digest = validateAndHashBody(body)
        val archive = legacyMetadata?.let { hasher.sha256Hex(it) }
        val request = SaveDocumentRequest(
            opId = "pdf:$workspaceId:${meta.id}:$expectedRevision:$digest:${archive.orEmpty()}",
            workspaceId = workspaceId, documentId = meta.id, documentKind = DocumentKind.PDF,
            title = meta.title, expectedRevision = expectedRevision, targetRevision = expectedRevision + 1,
            bodyBytes = body, manifest = listOf(meta.entry(workspaceId)), origin = DocumentOrigin.PDF_IMPORT
        )
        return commit(request, meta, archive?.let { it to requireNotNull(legacyMetadata).size.toLong() })
    }

    /** Catalog only. Rendering, editing and export require a fresh source inspection via loadPdf. */
    fun pdfMetadata(workspaceId: String, id: String): PdfMetadata {
        val loaded = requireNotNull(loadDocument(workspaceId, id))
        return checkedPdf(loaded).metadata
    }

    private fun checkedPdf(loaded: LoadedDocument): PdfCheckpoint {
        val row = loaded.summary
        require(row.kind == DocumentKind.PDF && row.deletedAt == null && row.formatVersion == 1)
        val checkpoint = PdfCheckpoint.decode(loaded.bodyBytes)
        val meta = checkpoint.metadata
        require(meta.id == row.id && meta.title == row.title && loaded.manifest == listOf(meta.entry(row.workspaceId)))
        return checkpoint
    }

    fun loadPdf(workspaceId: String, id: String, inspection: PdfInspection, validator: PdfAnnotationValidator): StoredPdf? {
        val loaded = loadDocument(workspaceId, id, includeTrashed = true) ?: return null
        val row = loaded.summary
        val checkpoint = checkedPdf(loaded)
        val meta = checkpoint.metadata
        meta.verify(inspection)
        validator.validate(meta, checkpoint.annotations)
        return StoredPdf(checkpoint, row.revision)
    }

    private fun commit(request: SaveDocumentRequest, pdf: PdfMetadata?, archive: Pair<String, Long>?): SaveReceipt {
        requireInitialized()
        require(request.targetRevision >= 0L) { "targetRevision must be >= 0" }
        require(request.formatVersion >= 1) { "formatVersion must be >= 1" }
        val bodyDigest = validateAndHashBody(request.bodyBytes)
        val descriptor = StorageDescriptor(request.bodyBytes.size.toLong(), bodyDigest)
        val manifestDigest = computeManifestDigest(request.workspaceId, request.manifest)
        val incomingBinding = OperationBinding(
            opId = request.opId,
            workspaceId = request.workspaceId,
            documentId = request.documentId,
            expectedRevision = request.expectedRevision,
            targetRevision = request.targetRevision,
            bodyDigestHex = bodyDigest,
            manifestDigestHex = manifestDigest,
            kind = if (pdf != null && request.expectedRevision == -1L) OperationKind.IMPORT_PDF else OperationKind.SAVE
        )
        return connection.inImmediateTransaction {
            val replay = checkOperationReplay(incomingBinding)
            if (replay != null) {
                verifyCommittedDocumentIntegrity(request.workspaceId, request.documentId)
                if (pdf != null) {
                    val head = requireNotNull(queryDocumentMeta(pdf.id))
                    require(head.revision == request.targetRevision && head.deletedAt == null &&
                        head.kind == DocumentKind.PDF && head.title == pdf.title &&
                        head.manifestDigest == manifestDigest && decodeDescriptor(head.headDescriptor) == descriptor)
                    verifyManifestResourcesUsable(request.workspaceId, request.manifest)
                }
                return@inImmediateTransaction replay
            }

            val current = queryDocumentMeta(request.documentId)
            if (current != null && current.workspaceId != request.workspaceId) {
                throw UnifiedStorageException(
                    StorageFailure.OPERATION_CONFLICT,
                    "Document ${request.documentId} belongs to another workspace"
                )
            }
            if (current != null && current.deletedAt != null) {
                throw UnifiedStorageException(
                    StorageFailure.STALE_REVISION,
                    "Restore ${request.documentId} from trash before saving"
                )
            }
            if (request.expectedRevision == -1L) {
                if (current != null) {
                    throw UnifiedStorageException(
                        StorageFailure.STALE_REVISION,
                        "Document ${request.documentId} already exists at revision ${current.revision}"
                    )
                }
            } else if (current == null || current.revision != request.expectedRevision) {
                throw UnifiedStorageException(
                    StorageFailure.STALE_REVISION,
                    "Expected revision ${request.expectedRevision} but found ${current?.revision}"
                )
            }
            if (current != null && request.targetRevision <= current.revision) {
                throw UnifiedStorageException(
                    StorageFailure.STALE_REVISION,
                    "Target revision ${request.targetRevision} must exceed current revision ${current.revision}"
                )
            }

            if (current != null) require(current.kind == request.documentKind)
            if (pdf != null) {
                if (current == null) {
                    val time = SqlValue.Integer(nonNegativeNow())
                    connection.executeUpdate(
                        """INSERT OR IGNORE INTO resource(workspace_id,sha256,size_bytes,mime,state,promoted_at,updated_at)
                           VALUES(?,?,?,'application/pdf','promoted',?,?)""",
                        listOf(SqlValue.Text(request.workspaceId), SqlValue.Text(pdf.sha256),
                            SqlValue.Integer(pdf.bytes), time, time)
                    )
                } else {
                    val previous = readCheckpointSegments(pdf.id, decodeDescriptor(current.headDescriptor))
                    require(PdfCheckpoint.decode(previous).metadata == pdf && current.title == pdf.title &&
                        current.formatVersion == 1 && current.manifestDigest == manifestDigest &&
                        readManifest(pdf.id, current.revision) == request.manifest)
                }
            }
            verifyManifestResourcesUsable(request.workspaceId, request.manifest)

            val now = nonNegativeNow()
            val modifiedAt = if (current == null) now else nextMonotonicTimestamp(current.modifiedAt, now)
            val createdAt = current?.createdAt ?: now
            val descriptorBytes = descriptor.encode()

            if (current != null && request.backupPrevious) {
                copyCurrentToAppBackup(current, now)
            }

            if (current == null) {
                val targetFolderId = request.folderId
                if (targetFolderId != null) {
                    val folder = queryFolderById(targetFolderId)
                    if (folder == null || folder.deletedAt != null) {
                        throw UnifiedStorageException(
                            StorageFailure.RESOURCE_MISSING,
                            "Folder missing or trashed: $targetFolderId"
                        )
                    }
                    if (folder.workspaceId != request.workspaceId) {
                        throw UnifiedStorageException(
                            StorageFailure.OPERATION_CONFLICT,
                            "Folder $targetFolderId belongs to another workspace"
                        )
                    }
                }
                connection.executeUpdate(
                    """
                    INSERT INTO ${UnifiedStorageSchema.Tables.DOCUMENT}
                        (id, workspace_id, folder_id, kind, title, revision, format_version,
                         head_descriptor, manifest_digest, origin, created_at, modified_at, deleted_at, favorite)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(request.documentId),
                        SqlValue.Text(request.workspaceId),
                        targetFolderId?.let(SqlValue::Text) ?: SqlValue.Null,
                        SqlValue.Text(request.documentKind.sqlValue),
                        SqlValue.Text(request.title),
                        SqlValue.Integer(request.targetRevision),
                        SqlValue.Integer(request.formatVersion.toLong()),
                        SqlValue.Blob(descriptorBytes),
                        SqlValue.Text(manifestDigest),
                        SqlValue.Text(request.origin.sqlValue),
                        SqlValue.Integer(createdAt),
                        SqlValue.Integer(modifiedAt),
                        SqlValue.Integer(if (request.favorite) 1L else 0L)
                    )
                )
            } else {
                val updated = connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                    SET kind = ?, title = ?, revision = ?, format_version = ?,
                        head_descriptor = ?, manifest_digest = ?, modified_at = ?
                    WHERE id = ? AND workspace_id = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(request.documentKind.sqlValue),
                        SqlValue.Text(request.title),
                        SqlValue.Integer(request.targetRevision),
                        SqlValue.Integer(request.formatVersion.toLong()),
                        SqlValue.Blob(descriptorBytes),
                        SqlValue.Text(manifestDigest),
                        SqlValue.Integer(modifiedAt),
                        SqlValue.Text(request.documentId),
                        SqlValue.Text(request.workspaceId)
                    )
                )
                if (updated != 1) {
                    throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Document row vanished during update")
                }
            }

            writeCheckpointSegments(request.documentId, request.bodyBytes, invokeFault = true)

            faultHook(SavePhase.BEFORE_MANIFEST)
            writeManifest(request.documentId, request.targetRevision, request.manifest)
            if (archive != null) {
                insertArchive("pdf:${request.workspaceId}:${request.documentId}", request.workspaceId,
                    request.documentId, LegacySourceKind.PDF_JSON, archive.first, archive.second,
                    LegacyArchiveStatus.MIGRATED, "{}", now)
            }

            val receipt = SaveReceipt(
                opId = request.opId,
                workspaceId = request.workspaceId,
                documentId = request.documentId,
                revision = request.targetRevision,
                modifiedAt = modifiedAt,
                bodyDigestHex = bodyDigest,
                manifestDigestHex = manifestDigest,
                replayed = false
            )
            faultHook(SavePhase.BEFORE_OPERATION)
            insertOperation(incomingBinding, receipt, now)
            faultHook(SavePhase.BEFORE_COMMIT)
            receipt
        }
    }

    fun loadDocument(
        workspaceId: String,
        documentId: String,
        includeTrashed: Boolean = false
    ): LoadedDocument? {
        requireInitialized()
        return connection.inReadSnapshot {
            val meta = queryDocumentMeta(documentId) ?: return@inReadSnapshot null
            if (meta.workspaceId != workspaceId) return@inReadSnapshot null
            if (!includeTrashed && meta.deletedAt != null) return@inReadSnapshot null
            val descriptor = decodeDescriptor(meta.headDescriptor)
            val bodyBytes = readCheckpointSegments(documentId, descriptor)
            val manifest = readManifest(documentId, meta.revision)
            val actualManifestDigest = computeManifestDigest(workspaceId, manifest)
            if (actualManifestDigest != meta.manifestDigest) {
                throw UnifiedStorageException(
                    StorageFailure.REPAIR_REQUIRED,
                    "Manifest digest mismatch for $documentId rev ${meta.revision}"
                )
            }
            if (meta.kind == DocumentKind.PDF) verifyManifestResourcesUsable(workspaceId, manifest)
            val (hasAppBackup, hasAlphaBackup) = queryBackupPresence(documentId)
            LoadedDocument(
                summary = meta.toSummary(hasAppBackup, hasAlphaBackup),
                descriptor = descriptor,
                bodyBytes = bodyBytes,
                manifest = manifest
            )
        }
    }

    fun loadBackup(
        workspaceId: String,
        documentId: String,
        origin: BackupOrigin = BackupOrigin.APP
    ): LoadedBackup? {
        requireInitialized()
        return connection.inReadSnapshot {
            val meta = queryBackupMeta(documentId, origin) ?: return@inReadSnapshot null
            if (meta.workspaceId != workspaceId) return@inReadSnapshot null
            val descriptor = decodeDescriptor(meta.headDescriptor)
            val bodyBytes = readBackupSegments(documentId, origin, descriptor)
            LoadedBackup(
                summary = BackupRowSummary(
                    documentId = meta.documentId,
                    workspaceId = meta.workspaceId,
                    title = meta.title,
                    revision = meta.revision,
                    modifiedAt = meta.modifiedAt,
                    manifestDigestHex = meta.manifestDigest,
                    backedUpAt = meta.backedUpAt,
                    origin = meta.origin
                ),
                descriptor = descriptor,
                bodyBytes = bodyBytes
            )
        }
    }

    fun listFolders(
        workspaceId: String,
        parentFilter: FolderFilter = FolderFilter.Any,
        trashed: Boolean = false,
        limit: Int = 200
    ): List<FolderRowSummary> {
        requireInitialized()
        require(limit > 0)
        val deletedFilter = if (trashed) "deleted_at IS NOT NULL" else "deleted_at IS NULL"
        val args = ArrayList<SqlValue>(3)
        args.add(SqlValue.Text(workspaceId))
        val parentClause = when (parentFilter) {
            FolderFilter.Any -> ""
            FolderFilter.RootOnly -> "AND parent_id IS NULL"
            is FolderFilter.InFolder -> {
                args.add(SqlValue.Text(parentFilter.folderId))
                "AND parent_id = ?"
            }
        }
        args.add(SqlValue.Integer(limit.toLong()))
        return connection.inReadSnapshot {
            connection.query(
                """
                SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
                FROM ${UnifiedStorageSchema.Tables.FOLDER}
                WHERE workspace_id = ? AND $deletedFilter $parentClause
                ORDER BY depth ASC, name ASC, id ASC
                LIMIT ?
                """.trimIndent(),
                args
            ).use { rs ->
                val out = ArrayList<FolderRowSummary>()
                while (rs.next()) {
                    out.add(readFolderRow(rs.row))
                }
                out
            }
        }
    }

    fun createFolder(
        workspaceId: String,
        folderId: String,
        name: String,
        parentId: String? = null
    ): FolderMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(folderId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        if (!isValidFolderName(name)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_NAME)
        }
        if (parentId != null && !isValidOrgId(parentId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            if (queryFolderById(folderId) != null) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.ID_EXISTS)
            }
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            if (active.size >= LibraryFolderRules.MAX_FOLDERS) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CAPACITY)
            }
            val depth = if (parentId == null) {
                1
            } else {
                val parent = queryFolderById(parentId)
                    ?: return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.PARENT_NOT_FOUND)
                if (parent.workspaceId != workspaceId) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
                }
                if (parent.deletedAt != null) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
                }
                val nextDepth = parent.depth + 1
                if (nextDepth > UnifiedStorageSchema.MAX_FOLDER_DEPTH) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT)
                }
                nextDepth
            }
            val now = nonNegativeNow()
            connection.executeUpdate(
                """
                INSERT INTO ${UnifiedStorageSchema.Tables.FOLDER}
                    (id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, NULL)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(folderId),
                    SqlValue.Text(workspaceId),
                    parentId?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Text(name),
                    SqlValue.Integer(depth.toLong()),
                    SqlValue.Integer(now),
                    SqlValue.Integer(now)
                )
            )
            faultHook(SavePhase.BEFORE_COMMIT)
            FolderMutationResult.Committed(
                FolderRowSummary(
                    id = folderId,
                    workspaceId = workspaceId,
                    parentId = parentId,
                    name = name,
                    depth = depth,
                    createdAt = now,
                    modifiedAt = now,
                    deletedAt = null
                )
            )
        }
    }

    fun renameFolder(
        workspaceId: String,
        folderId: String,
        newName: String
    ): FolderMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(folderId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        if (!isValidFolderName(newName)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_NAME)
        }
        return connection.inImmediateTransaction {
            val current = queryFolderById(folderId)
                ?: return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            if (current.name == newName) {
                return@inImmediateTransaction FolderMutationResult.Committed(current)
            }
            val modifiedAt = nextMonotonicTimestamp(current.modifiedAt, nonNegativeNow())
            connection.executeUpdate(
                """
                UPDATE ${UnifiedStorageSchema.Tables.FOLDER}
                SET name = ?, modified_at = ?
                WHERE id = ? AND workspace_id = ?
                """.trimIndent(),
                listOf(
                    SqlValue.Text(newName),
                    SqlValue.Integer(modifiedAt),
                    SqlValue.Text(folderId),
                    SqlValue.Text(workspaceId)
                )
            )
            faultHook(SavePhase.BEFORE_COMMIT)
            FolderMutationResult.Committed(current.copy(name = newName, modifiedAt = modifiedAt))
        }
    }

    fun moveFolder(
        workspaceId: String,
        folderId: String,
        newParentId: String?
    ): FolderMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(folderId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        if (newParentId != null && !isValidOrgId(newParentId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = queryFolderById(folderId)
                ?: return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            if (newParentId != null) {
                if (newParentId == folderId) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CYCLE)
                }
                val newParent = queryFolderById(newParentId)
                    ?: return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.PARENT_NOT_FOUND)
                if (newParent.workspaceId != workspaceId) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
                }
                if (newParent.deletedAt != null) {
                    return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
                }
                var ancestor: String? = newParentId
                while (ancestor != null) {
                    if (ancestor == folderId) {
                        return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.CYCLE)
                    }
                    ancestor = active[ancestor]?.parentId
                }
            }
            if (current.parentId == newParentId) {
                return@inImmediateTransaction FolderMutationResult.Committed(current)
            }
            val newRootDepth = if (newParentId == null) 1 else active.getValue(newParentId).depth + 1
            val childrenByParent = active.values.groupBy { it.parentId }
            val descendants = ArrayList<Pair<String, Int>>()
            val queue = ArrayDeque<Pair<String, Int>>()
            queue.addLast(folderId to 0)
            var maxRelativeDepth = 0
            while (queue.isNotEmpty()) {
                val (nodeId, relDepth) = queue.removeFirst()
                val children = childrenByParent[nodeId].orEmpty()
                for (child in children) {
                    val childRel = relDepth + 1
                    if (childRel > maxRelativeDepth) maxRelativeDepth = childRel
                    descendants.add(child.id to childRel)
                    queue.addLast(child.id to childRel)
                }
            }
            if (newRootDepth + maxRelativeDepth > UnifiedStorageSchema.MAX_FOLDER_DEPTH) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT)
            }
            val modifiedAt = nextMonotonicTimestamp(current.modifiedAt, nonNegativeNow())
            connection.executeUpdate(
                """
                UPDATE ${UnifiedStorageSchema.Tables.FOLDER}
                SET parent_id = ?, depth = ?, modified_at = ?
                WHERE id = ? AND workspace_id = ?
                """.trimIndent(),
                listOf(
                    newParentId?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Integer(newRootDepth.toLong()),
                    SqlValue.Integer(modifiedAt),
                    SqlValue.Text(folderId),
                    SqlValue.Text(workspaceId)
                )
            )
            for ((descendantId, relDepth) in descendants) {
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.FOLDER}
                    SET depth = ?
                    WHERE id = ? AND workspace_id = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer((newRootDepth + relDepth).toLong()),
                        SqlValue.Text(descendantId),
                        SqlValue.Text(workspaceId)
                    )
                )
            }
            faultHook(SavePhase.BEFORE_COMMIT)
            FolderMutationResult.Committed(
                current.copy(parentId = newParentId, depth = newRootDepth, modifiedAt = modifiedAt)
            )
        }
    }

    fun deleteEmptyFolder(
        workspaceId: String,
        folderId: String
    ): FolderMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(folderId)) {
            return FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = queryFolderById(folderId)
                ?: return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            val hasChildFolder = connection.query(
                "SELECT 1 FROM ${UnifiedStorageSchema.Tables.FOLDER} WHERE parent_id = ? LIMIT 1",
                listOf(SqlValue.Text(folderId))
            ).use { rs -> rs.next() }
            if (hasChildFolder) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.NOT_EMPTY)
            }
            val hasDocument = connection.query(
                "SELECT 1 FROM ${UnifiedStorageSchema.Tables.DOCUMENT} WHERE folder_id = ? LIMIT 1",
                listOf(SqlValue.Text(folderId))
            ).use { rs -> rs.next() }
            if (hasDocument) {
                return@inImmediateTransaction FolderMutationResult.Rejected(LibraryOrgFailure.NOT_EMPTY)
            }
            connection.executeUpdate(
                "DELETE FROM ${UnifiedStorageSchema.Tables.FOLDER} WHERE id = ? AND workspace_id = ?",
                listOf(SqlValue.Text(folderId), SqlValue.Text(workspaceId))
            )
            faultHook(SavePhase.BEFORE_COMMIT)
            FolderMutationResult.Deleted(folderId)
        }
    }

    private fun nextUniqueTrashTimestamp(workspaceId: String): Long {
        var maxExisting = 0L
        connection.query(
            """
            SELECT MAX(ts) FROM (
                SELECT MAX(deleted_at) AS ts FROM ${UnifiedStorageSchema.Tables.FOLDER} WHERE workspace_id = ?
                UNION ALL
                SELECT MAX(deleted_at) AS ts FROM ${UnifiedStorageSchema.Tables.DOCUMENT} WHERE workspace_id = ?
            )
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId), SqlValue.Text(workspaceId))
        ).use { rs ->
            if (rs.next() && !rs.row.isNull(0)) {
                maxExisting = rs.row.getLong(0)
            }
        }
        val candidate = nonNegativeNow()
        return if (candidate > maxExisting) candidate else if (maxExisting < Long.MAX_VALUE) maxExisting + 1L else maxExisting
    }

    private fun queryWorkspaceFoldersByDeletedAt(workspaceId: String, deletedAt: Long): Map<String, FolderRowSummary> {
        val out = LinkedHashMap<String, FolderRowSummary>()
        connection.query(
            """
            SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
            FROM ${UnifiedStorageSchema.Tables.FOLDER}
            WHERE workspace_id = ? AND deleted_at = ?
            ORDER BY depth ASC, name ASC, id ASC
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId), SqlValue.Integer(deletedAt))
        ).use { rs ->
            while (rs.next()) {
                val r = rs.row
                val row = FolderRowSummary(
                    id = r.getString(0),
                    workspaceId = r.getString(1),
                    parentId = if (r.isNull(2)) null else r.getString(2),
                    name = r.getString(3),
                    depth = r.getLong(4).toInt(),
                    createdAt = r.getLong(5),
                    modifiedAt = r.getLong(6),
                    deletedAt = if (r.isNull(7)) null else r.getLong(7)
                )
                out[row.id] = row
            }
        }
        return out
    }

    fun listTrashedFolderGroups(
        workspaceId: String,
        limit: Int = 200
    ): List<TrashedFolderGroupSummary> {
        requireInitialized()
        require(limit > 0)
        return connection.inReadSnapshot {
            val allTrashed = ArrayList<FolderRowSummary>()
            connection.query(
                """
                SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
                FROM ${UnifiedStorageSchema.Tables.FOLDER}
                WHERE workspace_id = ? AND deleted_at IS NOT NULL
                ORDER BY deleted_at DESC, depth ASC, name ASC, id ASC
                """.trimIndent(),
                listOf(SqlValue.Text(workspaceId))
            ).use { rs ->
                while (rs.next()) {
                    val r = rs.row
                    allTrashed.add(
                        FolderRowSummary(
                            id = r.getString(0),
                            workspaceId = r.getString(1),
                            parentId = if (r.isNull(2)) null else r.getString(2),
                            name = r.getString(3),
                            depth = r.getLong(4).toInt(),
                            createdAt = r.getLong(5),
                            modifiedAt = r.getLong(6),
                            deletedAt = r.getLong(7)
                        )
                    )
                }
            }
            if (allTrashed.isEmpty()) return@inReadSnapshot emptyList()
            val byDeletedAt = allTrashed.groupBy { it.deletedAt!! }
            val groups = ArrayList<TrashedFolderGroupSummary>()
            for ((deletedAt, bucketList) in byDeletedAt) {
                val bucketMap = bucketList.associateBy { it.id }
                val childrenByParent = bucketList.groupBy { it.parentId }
                val roots = bucketList.filter { it.parentId == null || !bucketMap.containsKey(it.parentId) }
                for (root in roots) {
                    val subtree = ArrayList<FolderRowSummary>()
                    val visited = HashSet<String>()
                    val queue = ArrayDeque<FolderRowSummary>()
                    queue.addLast(root)
                    visited.add(root.id)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        subtree.add(node)
                        for (child in childrenByParent[node.id].orEmpty()) {
                            if (visited.add(child.id)) queue.addLast(child)
                        }
                    }
                    subtree.sortWith(compareBy<FolderRowSummary>({ it.depth }, { it.name }, { it.id }))
                    val folderIds = subtree.map { it.id }.toSet()
                    val docIds = ArrayList<String>()
                    connection.query(
                        """
                        SELECT id, folder_id FROM ${UnifiedStorageSchema.Tables.DOCUMENT}
                        WHERE workspace_id = ? AND deleted_at = ? AND folder_id IS NOT NULL
                        ORDER BY id ASC
                        """.trimIndent(),
                        listOf(SqlValue.Text(workspaceId), SqlValue.Integer(deletedAt))
                    ).use { rs ->
                        while (rs.next()) {
                            val fid = rs.row.getString(1)
                            if (fid in folderIds) docIds.add(rs.row.getString(0))
                        }
                    }
                    groups.add(TrashedFolderGroupSummary(root, subtree, docIds, deletedAt))
                }
            }
            groups.sortWith(compareByDescending<TrashedFolderGroupSummary> { it.deletedAt }.thenBy { it.rootFolder.id })
            if (groups.size > limit) groups.subList(0, limit) else groups
        }
    }

    /**
     * Atomically moves [folderId], all active descendant folders, and all active documents inside
     * them into trash under one shared unique [deleted_at] timestamp (zero DDL changes).
     * Previously individually-trashed documents retain their own deleted_at and are not regrouped.
     */
    fun trashFolderTree(
        workspaceId: String,
        folderId: String
    ): FolderTreeTrashResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(folderId)) {
            return FolderTreeTrashResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = queryFolderById(folderId)
                ?: return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            val childrenByParent = active.values.groupBy { it.parentId }
            val subtree = ArrayList<FolderRowSummary>()
            val queue = ArrayDeque<FolderRowSummary>()
            queue.addLast(current)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                subtree.add(node)
                for (child in childrenByParent[node.id].orEmpty()) {
                    queue.addLast(child)
                }
            }
            subtree.sortWith(compareBy<FolderRowSummary>({ it.depth }, { it.name }, { it.id }))
            val subtreeIds = subtree.map { it.id }.toSet()
            val trashTimestamp = nextUniqueTrashTimestamp(workspaceId)
            val activeDocIds = ArrayList<String>()
            connection.query(
                """
                SELECT id, folder_id FROM ${UnifiedStorageSchema.Tables.DOCUMENT}
                WHERE workspace_id = ? AND deleted_at IS NULL AND folder_id IS NOT NULL
                ORDER BY id ASC
                """.trimIndent(),
                listOf(SqlValue.Text(workspaceId))
            ).use { rs ->
                while (rs.next()) {
                    if (rs.row.getString(1) in subtreeIds) {
                        activeDocIds.add(rs.row.getString(0))
                    }
                }
            }
            val updatedFolders = ArrayList<FolderRowSummary>(subtree.size)
            for (folder in subtree) {
                val modAt = nextMonotonicTimestamp(folder.modifiedAt, trashTimestamp)
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.FOLDER}
                    SET deleted_at = ?, modified_at = ?
                    WHERE id = ? AND workspace_id = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(trashTimestamp),
                        SqlValue.Integer(modAt),
                        SqlValue.Text(folder.id),
                        SqlValue.Text(workspaceId)
                    )
                )
                updatedFolders.add(folder.copy(modifiedAt = modAt, deletedAt = trashTimestamp))
            }
            for (docId in activeDocIds) {
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                    SET deleted_at = ?
                    WHERE id = ? AND workspace_id = ? AND deleted_at IS NULL
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(trashTimestamp),
                        SqlValue.Text(docId),
                        SqlValue.Text(workspaceId)
                    )
                )
            }
            faultHook(SavePhase.BEFORE_COMMIT)
            val updatedRoot = updatedFolders.first { it.id == folderId }
            FolderTreeTrashResult.Trashed(
                TrashedFolderGroupSummary(
                    rootFolder = updatedRoot,
                    folders = updatedFolders,
                    documentIds = activeDocIds,
                    deletedAt = trashTimestamp
                )
            )
        }
    }

    /**
     * Atomically restores a trashed folder group (root folder + all descendants + grouped documents).
     * Falls back to root when the original parent is missing or trashed; rejects the whole group on
     * 5-level depth overflow or capacity overflow without partial restoration.
     */
    fun restoreFolderTree(
        workspaceId: String,
        rootFolderId: String
    ): FolderTreeTrashResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(rootFolderId)) {
            return FolderTreeTrashResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val root = queryFolderById(rootFolderId)
                ?: return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (root.workspaceId != workspaceId) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            val groupDeletedAt = root.deletedAt
                ?: return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.NOT_TRASHED)
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            val sameGroup = queryWorkspaceFoldersByDeletedAt(workspaceId, groupDeletedAt)
            if (root.parentId != null && sameGroup.containsKey(root.parentId)) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.NOT_GROUP_ROOT)
            }
            val childrenByParent = sameGroup.values.groupBy { it.parentId }
            val subtree = ArrayList<Pair<FolderRowSummary, Int>>()
            val visited = HashSet<String>()
            val queue = ArrayDeque<Pair<FolderRowSummary, Int>>()
            queue.addLast(root to 0)
            visited.add(root.id)
            var maxRelDepth = 0
            while (queue.isNotEmpty()) {
                val (node, relDepth) = queue.removeFirst()
                if (relDepth > maxRelDepth) maxRelDepth = relDepth
                subtree.add(node to relDepth)
                for (child in childrenByParent[node.id].orEmpty()) {
                    if (!visited.add(child.id)) {
                        return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
                    }
                    queue.addLast(child to (relDepth + 1))
                }
            }
            if (active.size + subtree.size > LibraryFolderRules.MAX_FOLDERS) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.CAPACITY)
            }
            val activeParent = root.parentId?.let { active[it] }
            val restoredParentId = activeParent?.id
            val fellBackToRoot = root.parentId != null && activeParent == null
            val newRootDepth = if (activeParent != null) activeParent.depth + 1 else 1
            if (newRootDepth + maxRelDepth > UnifiedStorageSchema.MAX_FOLDER_DEPTH) {
                return@inImmediateTransaction FolderTreeTrashResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT)
            }
            val subtreeIds = subtree.map { it.first.id }.toSet()
            val groupedDocIds = ArrayList<String>()
            connection.query(
                """
                SELECT id, folder_id FROM ${UnifiedStorageSchema.Tables.DOCUMENT}
                WHERE workspace_id = ? AND deleted_at = ? AND folder_id IS NOT NULL
                ORDER BY id ASC
                """.trimIndent(),
                listOf(SqlValue.Text(workspaceId), SqlValue.Integer(groupDeletedAt))
            ).use { rs ->
                while (rs.next()) {
                    if (rs.row.getString(1) in subtreeIds) {
                        groupedDocIds.add(rs.row.getString(0))
                    }
                }
            }
            val now = nonNegativeNow()
            var restoredRoot: FolderRowSummary? = null
            for ((folder, relDepth) in subtree) {
                val modAt = nextMonotonicTimestamp(folder.modifiedAt, now)
                val targetParent = if (folder.id == root.id) restoredParentId else folder.parentId
                val targetDepth = newRootDepth + relDepth
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.FOLDER}
                    SET parent_id = ?, depth = ?, deleted_at = NULL, modified_at = ?
                    WHERE id = ? AND workspace_id = ?
                    """.trimIndent(),
                    listOf(
                        targetParent?.let(SqlValue::Text) ?: SqlValue.Null,
                        SqlValue.Integer(targetDepth.toLong()),
                        SqlValue.Integer(modAt),
                        SqlValue.Text(folder.id),
                        SqlValue.Text(workspaceId)
                    )
                )
                if (folder.id == root.id) {
                    restoredRoot = folder.copy(
                        parentId = targetParent,
                        depth = targetDepth,
                        modifiedAt = modAt,
                        deletedAt = null
                    )
                }
            }
            for (docId in groupedDocIds) {
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                    SET deleted_at = NULL
                    WHERE id = ? AND workspace_id = ? AND deleted_at = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(docId),
                        SqlValue.Text(workspaceId),
                        SqlValue.Integer(groupDeletedAt)
                    )
                )
            }
            faultHook(SavePhase.BEFORE_COMMIT)
            FolderTreeTrashResult.Restored(
                rootFolder = restoredRoot!!,
                restoredFolderIds = subtree.map { it.first.id }.sorted(),
                restoredDocumentIds = groupedDocIds,
                fellBackToRoot = fellBackToRoot
            )
        }
    }

    /**
     * Step 1 of two-step manual trash purge (LIB-08): inspects all trashed folder groups
     * (including empty folder groups) and trashed documents (paged notes + PDFs) in [workspaceId],
     * returning a deterministic [TrashPurgeSnapshot.snapshotToken] bound to every trashed row.
     */
    fun inspectTrashPurge(workspaceId: String): TrashPurgeSnapshot {
        requireInitialized()
        require(isValidOrgId(workspaceId)) { "Invalid workspaceId: $workspaceId" }
        return connection.inReadSnapshot {
            computeTrashPurgeSnapshot(workspaceId)
        }
    }

    /**
     * Step 2 of two-step manual trash purge (LIB-08): atomically purges all trashed folders and
     * documents in [workspaceId] ONLY when [expectedSnapshotToken] still matches the current
     * trash state and no trashed document's referenced resource is pinned by an active reader or
     * held by an active storage task.
     *
     * Never deletes `resource` rows/files, `document_backup`, `backup_segment`, `operation`, or
     * `legacy_source_archive`, preserving fail-closed GC and audit boundaries.
     */
    fun purgeTrash(
        workspaceId: String,
        expectedSnapshotToken: String
    ): TrashPurgeResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidSha256Hex(expectedSnapshotToken)) {
            return TrashPurgeResult.Rejected(TrashPurgeFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = computeTrashPurgeSnapshot(workspaceId)
            if (current.isEmpty) {
                return@inImmediateTransaction TrashPurgeResult.Rejected(TrashPurgeFailure.EMPTY_TRASH)
            }
            if (current.snapshotToken != expectedSnapshotToken) {
                return@inImmediateTransaction TrashPurgeResult.Rejected(TrashPurgeFailure.STALE_SNAPSHOT)
            }
            val referencedResources = LinkedHashSet<String>()
            for (doc in current.trashedDocuments) {
                connection.query(
                    """
                    SELECT DISTINCT sha256 FROM ${UnifiedStorageSchema.Tables.RESOURCE_MANIFEST}
                    WHERE workspace_id = ? AND document_id = ?
                    ORDER BY sha256 ASC
                    """.trimIndent(),
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(doc.id))
                ).use { rs ->
                    while (rs.next()) {
                        referencedResources.add(rs.row.getString(0))
                    }
                }
            }
            for (sha256 in referencedResources) {
                val pinCount = countScalar(
                    "SELECT COUNT(*) FROM ${UnifiedStorageSchema.Tables.READER_PIN} WHERE workspace_id = ? AND sha256 = ?",
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(sha256))
                )
                if (pinCount > 0 || countActiveTaskReferences(workspaceId, sha256) > 0) {
                    return@inImmediateTransaction TrashPurgeResult.Rejected(TrashPurgeFailure.BLOCKED_BY_ACTIVE_READER)
                }
            }
            for (doc in current.trashedDocuments) {
                connection.executeUpdate(
                    "DELETE FROM ${UnifiedStorageSchema.Tables.READING_POSITION} WHERE workspace_id = ? AND document_id = ?",
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(doc.id))
                )
                connection.executeUpdate(
                    "DELETE FROM ${UnifiedStorageSchema.Tables.RESOURCE_MANIFEST} WHERE workspace_id = ? AND document_id = ?",
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(doc.id))
                )
                connection.executeUpdate(
                    "DELETE FROM ${UnifiedStorageSchema.Tables.CHECKPOINT_SEGMENT} WHERE document_id = ?",
                    listOf(SqlValue.Text(doc.id))
                )
                connection.executeUpdate(
                    "DELETE FROM ${UnifiedStorageSchema.Tables.DOCUMENT} WHERE workspace_id = ? AND id = ? AND deleted_at IS NOT NULL",
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(doc.id))
                )
            }
            val foldersBottomUp = current.trashedFolders.sortedWith(
                compareByDescending<FolderRowSummary> { it.depth }.thenByDescending { it.id }
            )
            for (folder in foldersBottomUp) {
                connection.executeUpdate(
                    "DELETE FROM ${UnifiedStorageSchema.Tables.FOLDER} WHERE workspace_id = ? AND id = ? AND deleted_at IS NOT NULL",
                    listOf(SqlValue.Text(workspaceId), SqlValue.Text(folder.id))
                )
            }
            faultHook(SavePhase.BEFORE_COMMIT)
            TrashPurgeResult.Purged(
                snapshotToken = current.snapshotToken,
                purgedFolderIds = current.trashedFolders.map { it.id }.sorted(),
                purgedDocumentIds = current.trashedDocuments.map { it.id }.sorted(),
                purgedFolderGroupCount = current.folderGroupCount,
                purgedPagedNoteCount = current.pagedNoteCount,
                purgedPdfDocumentCount = current.pdfDocumentCount
            )
        }
    }

    private fun computeTrashPurgeSnapshot(workspaceId: String): TrashPurgeSnapshot {
        val trashedFolders = ArrayList<FolderRowSummary>()
        connection.query(
            """
            SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
            FROM ${UnifiedStorageSchema.Tables.FOLDER}
            WHERE workspace_id = ? AND deleted_at IS NOT NULL
            ORDER BY deleted_at ASC, depth ASC, id ASC
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId))
        ).use { rs ->
            while (rs.next()) {
                val r = rs.row
                trashedFolders.add(
                    FolderRowSummary(
                        id = r.getString(0),
                        workspaceId = r.getString(1),
                        parentId = if (r.isNull(2)) null else r.getString(2),
                        name = r.getString(3),
                        depth = r.getLong(4).toInt(),
                        createdAt = r.getLong(5),
                        modifiedAt = r.getLong(6),
                        deletedAt = r.getLong(7)
                    )
                )
            }
        }
        val trashedDocs = ArrayList<TrashPurgeDocumentItem>()
        val docModifiedById = HashMap<String, Long>()
        connection.query(
            """
            SELECT id, title, kind, folder_id, revision, deleted_at, modified_at
            FROM ${UnifiedStorageSchema.Tables.DOCUMENT}
            WHERE workspace_id = ? AND deleted_at IS NOT NULL
            ORDER BY id ASC
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId))
        ).use { rs ->
            while (rs.next()) {
                val r = rs.row
                val id = r.getString(0)
                trashedDocs.add(
                    TrashPurgeDocumentItem(
                        id = id,
                        title = r.getString(1),
                        kind = DocumentKind.fromSql(r.getString(2)),
                        folderId = if (r.isNull(3)) null else r.getString(3),
                        revision = r.getLong(4),
                        deletedAt = r.getLong(5)
                    )
                )
                docModifiedById[id] = r.getLong(6)
            }
        }
        val groups = ArrayList<TrashedFolderGroupSummary>()
        val docsByDeletedAt = trashedDocs.groupBy { it.deletedAt }
        for ((deletedAt, bucketList) in trashedFolders.groupBy { it.deletedAt!! }) {
            val bucketMap = bucketList.associateBy { it.id }
            val childrenByParent = bucketList.groupBy { it.parentId }
            val roots = bucketList.filter { it.parentId == null || !bucketMap.containsKey(it.parentId) }
            val bucketDocs = docsByDeletedAt[deletedAt].orEmpty()
            for (root in roots) {
                val subtree = ArrayList<FolderRowSummary>()
                val visited = HashSet<String>()
                val queue = ArrayDeque<FolderRowSummary>()
                queue.addLast(root)
                visited.add(root.id)
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    subtree.add(node)
                    for (child in childrenByParent[node.id].orEmpty()) {
                        if (visited.add(child.id)) queue.addLast(child)
                    }
                }
                subtree.sortWith(compareBy<FolderRowSummary>({ it.depth }, { it.name }, { it.id }))
                val folderIds = subtree.map { it.id }.toSet()
                val docIds = bucketDocs.filter { it.folderId != null && it.folderId in folderIds }
                    .map { it.id }
                    .sorted()
                groups.add(TrashedFolderGroupSummary(root, subtree, docIds, deletedAt))
            }
        }
        groups.sortWith(compareByDescending<TrashedFolderGroupSummary> { it.deletedAt }.thenBy { it.rootFolder.id })
        val pagedCount = trashedDocs.count { it.kind == DocumentKind.PAGED }
        val pdfCount = trashedDocs.count { it.kind == DocumentKind.PDF }
        val emptyGroupCount = groups.count { it.documentIds.isEmpty() }

        val canonical = buildString {
            append("trash-purge-v1|ws=").append(workspaceId.length).append(':').append(workspaceId)
            append("|folders=").append(trashedFolders.size)
            append("|docs=").append(trashedDocs.size).append('\n')
            for (f in trashedFolders) {
                val pid = f.parentId.orEmpty()
                append("F|").append(f.id.length).append(':').append(f.id)
                append('|').append(pid.length).append(':').append(pid)
                append('|').append(f.depth)
                append('|').append(f.deletedAt)
                append('|').append(f.modifiedAt)
                append('|').append(f.name.length).append(':').append(f.name).append('\n')
            }
            for (d in trashedDocs) {
                val fid = d.folderId.orEmpty()
                append("D|").append(d.id.length).append(':').append(d.id)
                append('|').append(d.kind.sqlValue)
                append('|').append(fid.length).append(':').append(fid)
                append('|').append(d.revision)
                append('|').append(d.deletedAt)
                append('|').append(docModifiedById[d.id] ?: 0L)
                append('|').append(d.title.length).append(':').append(d.title).append('\n')
            }
        }
        val token = hasher.sha256Hex(canonical.encodeToByteArray())
        return TrashPurgeSnapshot(
            workspaceId = workspaceId,
            snapshotToken = token,
            folderGroups = groups,
            trashedFolders = trashedFolders,
            trashedDocuments = trashedDocs,
            pagedNoteCount = pagedCount,
            pdfDocumentCount = pdfCount,
            emptyFolderGroupCount = emptyGroupCount
        )
    }

    fun moveDocumentToFolder(
        workspaceId: String,
        documentId: String,
        folderId: String?
    ): DocumentMetadataMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(documentId)) {
            return DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        if (folderId != null && !isValidOrgId(folderId)) {
            return DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = queryDocumentMeta(documentId)
                ?: return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            val active = queryActiveWorkspaceFolders(workspaceId)
            if (!validateActiveFolderGraph(workspaceId, active)) {
                return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH)
            }
            if (folderId != null) {
                val target = queryFolderById(folderId)
                    ?: return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.PARENT_NOT_FOUND)
                if (target.workspaceId != workspaceId) {
                    return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
                }
                if (target.deletedAt != null) {
                    return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
                }
            }
            if (current.folderId == folderId) {
                val (hasApp, hasAlpha) = queryBackupPresence(documentId)
                return@inImmediateTransaction DocumentMetadataMutationResult.Committed(current.toSummary(hasApp, hasAlpha))
            }
            connection.executeUpdate(
                """
                UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                SET folder_id = ?
                WHERE id = ? AND workspace_id = ?
                """.trimIndent(),
                listOf(
                    folderId?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Text(documentId),
                    SqlValue.Text(workspaceId)
                )
            )
            faultHook(SavePhase.BEFORE_COMMIT)
            val updated = queryDocumentMeta(documentId)
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Document row vanished during move")
            val (hasApp, hasAlpha) = queryBackupPresence(documentId)
            DocumentMetadataMutationResult.Committed(updated.toSummary(hasApp, hasAlpha))
        }
    }

    fun setDocumentFavorite(
        workspaceId: String,
        documentId: String,
        favorite: Boolean
    ): DocumentMetadataMutationResult {
        requireInitialized()
        if (!isValidOrgId(workspaceId) || !isValidOrgId(documentId)) {
            return DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.INVALID_ID)
        }
        return connection.inImmediateTransaction {
            val current = queryDocumentMeta(documentId)
                ?: return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            if (current.workspaceId != workspaceId) {
                return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH)
            }
            if (current.deletedAt != null) {
                return@inImmediateTransaction DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET)
            }
            if (current.favorite == favorite) {
                val (hasApp, hasAlpha) = queryBackupPresence(documentId)
                return@inImmediateTransaction DocumentMetadataMutationResult.Committed(current.toSummary(hasApp, hasAlpha))
            }
            connection.executeUpdate(
                """
                UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                SET favorite = ?
                WHERE id = ? AND workspace_id = ?
                """.trimIndent(),
                listOf(
                    SqlValue.Integer(if (favorite) 1L else 0L),
                    SqlValue.Text(documentId),
                    SqlValue.Text(workspaceId)
                )
            )
            faultHook(SavePhase.BEFORE_COMMIT)
            val updated = queryDocumentMeta(documentId)
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Document row vanished during favorite update")
            val (hasApp, hasAlpha) = queryBackupPresence(documentId)
            DocumentMetadataMutationResult.Committed(updated.toSummary(hasApp, hasAlpha))
        }
    }

    fun listDocuments(
        workspaceId: String,
        trashed: Boolean = false,
        limit: Int = 200,
        kind: DocumentKind? = null,
        folderFilter: FolderFilter = FolderFilter.Any,
        favoritesOnly: Boolean = false,
        sort: LibraryDocumentSort = LibraryDocumentSort.UPDATED_DESC
    ): List<DocumentRowSummary> {
        requireInitialized()
        require(limit > 0)
        val filter = if (trashed) "d.deleted_at IS NOT NULL" else "d.deleted_at IS NULL"
        val kindFilter = kind?.let { "AND d.kind = '${it.sqlValue}'" }.orEmpty()
        val args = ArrayList<SqlValue>(3)
        args.add(SqlValue.Text(workspaceId))
        val folderClause = when (folderFilter) {
            FolderFilter.Any -> ""
            FolderFilter.RootOnly -> "AND d.folder_id IS NULL"
            is FolderFilter.InFolder -> {
                args.add(SqlValue.Text(folderFilter.folderId))
                "AND d.folder_id = ?"
            }
        }
        val favoriteClause = if (favoritesOnly) "AND d.favorite = 1" else ""
        val order = when (sort) {
            LibraryDocumentSort.UPDATED_DESC -> if (trashed) "d.deleted_at DESC, d.id ASC" else "d.modified_at DESC, d.id ASC"
            LibraryDocumentSort.TITLE_ASC -> "d.title ASC, d.id ASC"
        }
        args.add(SqlValue.Integer(limit.toLong()))
        return connection.inReadSnapshot {
            connection.query(
                """
                SELECT d.id, d.workspace_id, d.folder_id, d.kind, d.title, d.revision, d.format_version,
                       d.manifest_digest, d.origin, d.created_at, d.modified_at, d.deleted_at, d.favorite,
                       EXISTS(SELECT 1 FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP} b WHERE b.document_id = d.id AND b.origin = 'app'),
                       EXISTS(SELECT 1 FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP} b WHERE b.document_id = d.id AND b.origin = 'alpha_v1_backup')
                FROM ${UnifiedStorageSchema.Tables.DOCUMENT} d
                WHERE d.workspace_id = ? AND $filter $kindFilter $folderClause $favoriteClause
                ORDER BY $order
                LIMIT ?
                """.trimIndent(),
                args
            ).use { rs ->
                val out = ArrayList<DocumentRowSummary>()
                while (rs.next()) {
                    val r = rs.row
                    out.add(
                        DocumentRowSummary(
                            id = r.getString(0),
                            workspaceId = r.getString(1),
                            folderId = if (r.isNull(2)) null else r.getString(2),
                            kind = DocumentKind.fromSql(r.getString(3)),
                            title = r.getString(4),
                            revision = r.getLong(5),
                            formatVersion = r.getLong(6).toInt(),
                            manifestDigestHex = r.getString(7),
                            origin = DocumentOrigin.fromSql(r.getString(8)),
                            createdAt = r.getLong(9),
                            modifiedAt = r.getLong(10),
                            deletedAt = if (r.isNull(11)) null else r.getLong(11),
                            favorite = r.getLong(12) != 0L,
                            hasAppBackup = r.getLong(13) != 0L,
                            hasAlphaV1Backup = r.getLong(14) != 0L
                        )
                    )
                }
                out
            }
        }
    }

    fun listBackups(
        workspaceId: String,
        origin: BackupOrigin? = null,
        limit: Int = 200
    ): List<BackupRowSummary> {
        requireInitialized()
        require(limit > 0)
        val sql = if (origin == null) {
            """
            SELECT document_id, workspace_id, title, revision, modified_at, manifest_digest, backed_up_at, origin
            FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP}
            WHERE workspace_id = ?
            ORDER BY document_id ASC, origin ASC
            LIMIT ?
            """.trimIndent()
        } else {
            """
            SELECT document_id, workspace_id, title, revision, modified_at, manifest_digest, backed_up_at, origin
            FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP}
            WHERE workspace_id = ? AND origin = ?
            ORDER BY document_id ASC
            LIMIT ?
            """.trimIndent()
        }
        val args = if (origin == null) {
            listOf(SqlValue.Text(workspaceId), SqlValue.Integer(limit.toLong()))
        } else {
            listOf(SqlValue.Text(workspaceId), SqlValue.Text(origin.sqlValue), SqlValue.Integer(limit.toLong()))
        }
        return connection.inReadSnapshot {
            connection.query(sql, args).use { rs ->
                val out = ArrayList<BackupRowSummary>()
                while (rs.next()) {
                    val r = rs.row
                    out.add(
                        BackupRowSummary(
                            documentId = r.getString(0),
                            workspaceId = r.getString(1),
                            title = r.getString(2),
                            revision = r.getLong(3),
                            modifiedAt = r.getLong(4),
                            manifestDigestHex = r.getString(5),
                            backedUpAt = r.getLong(6),
                            origin = BackupOrigin.fromSql(r.getString(7))
                        )
                    )
                }
                out
            }
        }
    }

    fun setTrashed(
        opId: String,
        workspaceId: String,
        documentId: String,
        trashed: Boolean
    ): SaveReceipt {
        requireInitialized()
        val opKind = if (trashed) OperationKind.TRASH else OperationKind.RESTORE_TRASH
        return connection.inImmediateTransaction {
            val existingOp = queryOperation(opId)
            val current = queryDocumentMeta(documentId)
            if (existingOp != null) {
                if (existingOp.binding.workspaceId != workspaceId ||
                    existingOp.binding.documentId != documentId ||
                    existingOp.binding.kind != opKind
                ) {
                    throw UnifiedStorageException(
                        StorageFailure.OPERATION_CONFLICT,
                        "Operation $opId bound to a different target"
                    )
                }
                return@inImmediateTransaction existingOp.toReplayedReceipt()
            }
            if (current == null || current.workspaceId != workspaceId) {
                throw UnifiedStorageException(StorageFailure.STALE_REVISION, "Document not found: $documentId")
            }
            var detachDeletedFolder = false
            if (!trashed && current.folderId != null) {
                val parentFolder = queryFolderById(current.folderId)
                if (parentFolder != null && parentFolder.deletedAt != null) {
                    if (current.deletedAt != null && current.deletedAt == parentFolder.deletedAt) {
                        throw UnifiedStorageException(
                            StorageFailure.OPERATION_CONFLICT,
                            "GROUPED_NOTE: document $documentId belongs to trashed folder ${parentFolder.id}"
                        )
                    }
                    // Individually trashed earlier before its folder was trashed: restore to root.
                    detachDeletedFolder = true
                }
            }
            val now = nonNegativeNow()
            val descriptor = decodeDescriptor(current.headDescriptor)
            val binding = OperationBinding(
                opId = opId,
                workspaceId = workspaceId,
                documentId = documentId,
                expectedRevision = current.revision,
                targetRevision = current.revision,
                bodyDigestHex = descriptor.sha256Hex,
                manifestDigestHex = current.manifestDigest,
                kind = opKind
            )
            val deletedAt = if (trashed) SqlValue.Integer(now) else SqlValue.Null
            val modifiedAt = nextMonotonicTimestamp(current.modifiedAt, now)
            if (detachDeletedFolder) {
                connection.executeUpdate(
                    "UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT} SET deleted_at = NULL, folder_id = NULL, modified_at = ? WHERE id = ? AND workspace_id = ?",
                    listOf(SqlValue.Integer(modifiedAt), SqlValue.Text(documentId), SqlValue.Text(workspaceId))
                )
            } else {
                connection.executeUpdate(
                    "UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT} SET deleted_at = ?, modified_at = ? WHERE id = ? AND workspace_id = ?",
                    listOf(deletedAt, SqlValue.Integer(modifiedAt), SqlValue.Text(documentId), SqlValue.Text(workspaceId))
                )
            }
            val receipt = SaveReceipt(
                opId = opId,
                workspaceId = workspaceId,
                documentId = documentId,
                revision = current.revision,
                modifiedAt = modifiedAt,
                bodyDigestHex = descriptor.sha256Hex,
                manifestDigestHex = current.manifestDigest,
                replayed = false
            )
            insertOperation(binding, receipt, now)
            receipt
        }
    }

    fun restoreBackup(
        opId: String,
        workspaceId: String,
        documentId: String,
        expectedRevision: Long? = null,
        expectedModifiedAt: Long? = null,
        backupOrigin: BackupOrigin = BackupOrigin.APP
    ): SaveReceipt {
        requireInitialized()
        return connection.inImmediateTransaction {
            val existingOp = queryOperation(opId)
            if (existingOp != null) {
                if (existingOp.binding.workspaceId != workspaceId ||
                    existingOp.binding.documentId != documentId ||
                    existingOp.binding.kind != OperationKind.RESTORE_BACKUP
                ) {
                    throw UnifiedStorageException(
                        StorageFailure.OPERATION_CONFLICT,
                        "Operation $opId bound to a different restore target"
                    )
                }
                verifyCommittedDocumentIntegrity(workspaceId, documentId)
                return@inImmediateTransaction existingOp.toReplayedReceipt()
            }
            val current = queryDocumentMeta(documentId)
            if (current != null && current.workspaceId != workspaceId) {
                throw UnifiedStorageException(StorageFailure.OPERATION_CONFLICT, "Workspace mismatch")
            }
            if (current != null && current.deletedAt != null) {
                throw UnifiedStorageException(
                    StorageFailure.STALE_REVISION,
                    "Restore $documentId from trash before restoring backup"
                )
            }
            if (current != null && expectedRevision != null && current.revision != expectedRevision) {
                throw UnifiedStorageException(StorageFailure.STALE_REVISION, "Revision changed before restore")
            }
            if (current != null && expectedModifiedAt != null && current.modifiedAt != expectedModifiedAt) {
                throw UnifiedStorageException(StorageFailure.STALE_REVISION, "Modified timestamp changed before restore")
            }
            val backup = queryBackupMeta(documentId, backupOrigin)
                ?: throw UnifiedStorageException(StorageFailure.RESOURCE_MISSING, "Backup missing for $documentId ($backupOrigin)")
            if (backup.workspaceId != workspaceId) {
                throw UnifiedStorageException(StorageFailure.OPERATION_CONFLICT, "Backup workspace mismatch")
            }
            val backupDescriptor = decodeDescriptor(backup.headDescriptor)
            val backupBytes = readBackupSegments(documentId, backupOrigin, backupDescriptor)
            val now = nonNegativeNow()
            val modifiedAt = if (current == null) now else nextMonotonicTimestamp(current.modifiedAt, now)

            if (current != null) {
                copyCurrentToAppBackup(current, now)
            }

            if (current == null) {
                connection.executeUpdate(
                    """
                    INSERT INTO ${UnifiedStorageSchema.Tables.DOCUMENT}
                        (id, workspace_id, folder_id, kind, title, revision, format_version,
                         head_descriptor, manifest_digest, origin, created_at, modified_at, deleted_at, favorite)
                    VALUES (?, ?, NULL, 'paged', ?, ?, 1, ?, ?, 'backup_import', ?, ?, NULL, 0)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(documentId),
                        SqlValue.Text(workspaceId),
                        SqlValue.Text(backup.title),
                        SqlValue.Integer(backup.revision),
                        SqlValue.Blob(backup.headDescriptor),
                        SqlValue.Text(backup.manifestDigest),
                        SqlValue.Integer(now),
                        SqlValue.Integer(modifiedAt)
                    )
                )
            } else {
                connection.executeUpdate(
                    """
                    UPDATE ${UnifiedStorageSchema.Tables.DOCUMENT}
                    SET title = ?, revision = ?, head_descriptor = ?, manifest_digest = ?, modified_at = ?
                    WHERE id = ? AND workspace_id = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(backup.title),
                        SqlValue.Integer(backup.revision),
                        SqlValue.Blob(backup.headDescriptor),
                        SqlValue.Text(backup.manifestDigest),
                        SqlValue.Integer(modifiedAt),
                        SqlValue.Text(documentId),
                        SqlValue.Text(workspaceId)
                    )
                )
            }
            writeCheckpointSegments(documentId, backupBytes, invokeFault = false)

            val binding = OperationBinding(
                opId = opId,
                workspaceId = workspaceId,
                documentId = documentId,
                expectedRevision = current?.revision ?: -1L,
                targetRevision = backup.revision,
                bodyDigestHex = backupDescriptor.sha256Hex,
                manifestDigestHex = backup.manifestDigest,
                kind = OperationKind.RESTORE_BACKUP
            )
            val receipt = SaveReceipt(
                opId = opId,
                workspaceId = workspaceId,
                documentId = documentId,
                revision = backup.revision,
                modifiedAt = modifiedAt,
                bodyDigestHex = backupDescriptor.sha256Hex,
                manifestDigestHex = backup.manifestDigest,
                replayed = false
            )
            insertOperation(binding, receipt, now)
            receipt
        }
    }

    /**
     * Read-only migration from `alpha-v1` snapshots. Takes the UNION of IDs across `note_document`
     * and `note_backup` so backup-only orphan rows are preserved without fabricating `document` rows.
     */
    fun migrateAlphaV1(
        workspaceId: String,
        currents: List<AlphaV1RawCurrentRow>,
        backups: List<AlphaV1RawBackupRow>
    ): AlphaV1MigrationReport {
        requireInitialized()
        val currentMap = currents.associateBy { it.id }
        val backupMap = backups.associateBy { it.id }
        val plans = AlphaV1MigrationRules.plan(
            currents = currents.map {
                AlphaV1GenerationRow(
                    id = it.id,
                    title = it.title,
                    revision = it.revision,
                    modifiedAt = it.modifiedAt,
                    checkpointSha256 = validateAndHashBody(it.checkpointBytes),
                    deletedAt = it.deletedAt
                )
            },
            backups = backups.map {
                AlphaV1GenerationRow(
                    id = it.id,
                    title = it.title,
                    revision = it.revision,
                    modifiedAt = it.modifiedAt,
                    checkpointSha256 = validateAndHashBody(it.checkpointBytes),
                    backedUpAt = it.backedUpAt
                )
            }
        )

        var migratedCurrent = 0
        var migratedBackup = 0
        var skipped = 0
        val results = ArrayList<AlphaV1MigrationItemResult>(plans.size)

        for (plan in plans) {
            val currentRow = currentMap[plan.documentId]
            val backupRow = backupMap[plan.documentId]
            val itemResult = connection.inImmediateTransaction {
                val now = nonNegativeNow()
                var curStatus: LegacyArchiveStatus? = null
                var bakStatus: LegacyArchiveStatus? = null

                if (currentRow != null) {
                    val sourceId = "alpha-v1:current:$workspaceId:${currentRow.id}"
                    val sha = validateAndHashBody(currentRow.checkpointBytes)
                    val archived = queryArchive(sourceId)
                    if (archived != null) {
                        if (archived.sourceSha256 != sha) {
                            throw UnifiedStorageException(
                                StorageFailure.OPERATION_CONFLICT,
                                "alpha-v1 current source changed for ${currentRow.id}"
                            )
                        }
                        curStatus = archived.status
                        if (archived.status == LegacyArchiveStatus.SKIPPED_EXISTING) skipped++
                    } else {
                        val existingDoc = queryDocumentMeta(currentRow.id)
                        if (existingDoc != null) {
                            insertArchive(
                                sourceId = sourceId,
                                workspaceId = workspaceId,
                                documentId = currentRow.id,
                                sourceKind = LegacySourceKind.ALPHA_V1_CURRENT,
                                sourceSha256 = sha,
                                sizeBytes = currentRow.checkpointBytes.size.toLong(),
                                status = LegacyArchiveStatus.SKIPPED_EXISTING,
                                detailJson = """{"reason":"document_already_exists","alpha_origin":"${escapeJson(currentRow.alphaOrigin)}"}""",
                                recordedAt = now
                            )
                            curStatus = LegacyArchiveStatus.SKIPPED_EXISTING
                            skipped++
                        } else {
                            val descriptor = StorageDescriptor(currentRow.checkpointBytes.size.toLong(), sha)
                            val emptyManifest = UnifiedStorageSchema.EMPTY_SHA256_HEX
                            connection.executeUpdate(
                                """
                                INSERT INTO ${UnifiedStorageSchema.Tables.DOCUMENT}
                                    (id, workspace_id, folder_id, kind, title, revision, format_version,
                                     head_descriptor, manifest_digest, origin, created_at, modified_at, deleted_at, favorite)
                                VALUES (?, ?, NULL, 'paged', ?, ?, 1, ?, ?, 'alpha_v1', ?, ?, ?, 0)
                                """.trimIndent(),
                                listOf(
                                    SqlValue.Text(currentRow.id),
                                    SqlValue.Text(workspaceId),
                                    SqlValue.Text(currentRow.title),
                                    SqlValue.Integer(currentRow.revision),
                                    SqlValue.Blob(descriptor.encode()),
                                    SqlValue.Text(emptyManifest),
                                    SqlValue.Integer(currentRow.modifiedAt),
                                    SqlValue.Integer(currentRow.modifiedAt),
                                    currentRow.deletedAt?.let(SqlValue::Integer) ?: SqlValue.Null
                                )
                            )
                            writeCheckpointSegments(currentRow.id, currentRow.checkpointBytes, invokeFault = true)
                            val binding = OperationBinding(
                                opId = "migrate:$sourceId",
                                workspaceId = workspaceId,
                                documentId = currentRow.id,
                                expectedRevision = -1L,
                                targetRevision = currentRow.revision,
                                bodyDigestHex = sha,
                                manifestDigestHex = emptyManifest,
                                kind = OperationKind.MIGRATE_LEGACY
                            )
                            val receipt = SaveReceipt(
                                opId = binding.opId,
                                workspaceId = workspaceId,
                                documentId = currentRow.id,
                                revision = currentRow.revision,
                                modifiedAt = currentRow.modifiedAt,
                                bodyDigestHex = sha,
                                manifestDigestHex = emptyManifest,
                                replayed = false
                            )
                            insertOperation(binding, receipt, now)
                            insertArchive(
                                sourceId = sourceId,
                                workspaceId = workspaceId,
                                documentId = currentRow.id,
                                sourceKind = LegacySourceKind.ALPHA_V1_CURRENT,
                                sourceSha256 = sha,
                                sizeBytes = currentRow.checkpointBytes.size.toLong(),
                                status = LegacyArchiveStatus.MIGRATED,
                                detailJson = """{"alpha_origin":"${escapeJson(currentRow.alphaOrigin)}"}""",
                                recordedAt = now
                            )
                            curStatus = LegacyArchiveStatus.MIGRATED
                            migratedCurrent++
                        }
                    }
                }

                if (backupRow != null) {
                    val sourceId = "alpha-v1:backup:$workspaceId:${backupRow.id}"
                    val sha = validateAndHashBody(backupRow.checkpointBytes)
                    val archived = queryArchive(sourceId)
                    if (archived != null) {
                        if (archived.sourceSha256 != sha) {
                            throw UnifiedStorageException(
                                StorageFailure.OPERATION_CONFLICT,
                                "alpha-v1 backup source changed for ${backupRow.id}"
                            )
                        }
                        bakStatus = archived.status
                        if (archived.status == LegacyArchiveStatus.SKIPPED_EXISTING) skipped++
                    } else {
                        val existingBackup = queryBackupMeta(backupRow.id, BackupOrigin.ALPHA_V1_BACKUP)
                        if (existingBackup != null) {
                            insertArchive(
                                sourceId = sourceId,
                                workspaceId = workspaceId,
                                documentId = backupRow.id,
                                sourceKind = LegacySourceKind.ALPHA_V1_BACKUP,
                                sourceSha256 = sha,
                                sizeBytes = backupRow.checkpointBytes.size.toLong(),
                                status = LegacyArchiveStatus.SKIPPED_EXISTING,
                                detailJson = """{"reason":"backup_already_exists"}""",
                                recordedAt = now
                            )
                            bakStatus = LegacyArchiveStatus.SKIPPED_EXISTING
                            skipped++
                        } else {
                            val descriptor = StorageDescriptor(backupRow.checkpointBytes.size.toLong(), sha)
                            val emptyManifest = UnifiedStorageSchema.EMPTY_SHA256_HEX
                            connection.executeUpdate(
                                """
                                INSERT INTO ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP}
                                    (document_id, workspace_id, title, revision, modified_at,
                                     head_descriptor, manifest_digest, backed_up_at, origin)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'alpha_v1_backup')
                                """.trimIndent(),
                                listOf(
                                    SqlValue.Text(backupRow.id),
                                    SqlValue.Text(workspaceId),
                                    SqlValue.Text(backupRow.title),
                                    SqlValue.Integer(backupRow.revision),
                                    SqlValue.Integer(backupRow.modifiedAt),
                                    SqlValue.Blob(descriptor.encode()),
                                    SqlValue.Text(emptyManifest),
                                    SqlValue.Integer(backupRow.backedUpAt)
                                )
                            )
                            writeBackupSegments(backupRow.id, BackupOrigin.ALPHA_V1_BACKUP, backupRow.checkpointBytes)
                            insertArchive(
                                sourceId = sourceId,
                                workspaceId = workspaceId,
                                documentId = backupRow.id,
                                sourceKind = LegacySourceKind.ALPHA_V1_BACKUP,
                                sourceSha256 = sha,
                                sizeBytes = backupRow.checkpointBytes.size.toLong(),
                                status = LegacyArchiveStatus.MIGRATED,
                                detailJson = """{"orphan":${currentRow == null}}""",
                                recordedAt = now
                            )
                            bakStatus = LegacyArchiveStatus.MIGRATED
                            migratedBackup++
                        }
                    }
                }

                AlphaV1MigrationItemResult(plan.documentId, curStatus, bakStatus)
            }
            results.add(itemResult)
        }

        return AlphaV1MigrationReport(
            items = results,
            migratedCurrentCount = migratedCurrent,
            migratedBackupCount = migratedBackup,
            skippedExistingCount = skipped
        )
    }

    /**
     * Read-only migration for legacy `.ncp` files. Never overwrites an existing DB document
     * (e.g., rows migrated from `alpha-v1` or newer app saves).
     */
    fun migrateLegacyNcp(request: LegacyNcpMigrationRequest): LegacyNcpMigrationResult {
        requireInitialized()
        require(request.sourceKind == LegacySourceKind.NCP_V1 || request.sourceKind == LegacySourceKind.NCP_V2) {
            "Expected NCP_V1 or NCP_V2 sourceKind"
        }
        val sha = validateAndHashBody(request.rawBytes)
        val sourceId = "${request.sourceKind.sqlValue}:${request.workspaceId}:${request.documentId}"
        return connection.inImmediateTransaction {
            val now = nonNegativeNow()
            val archived = queryArchive(sourceId)
            if (archived != null) {
                if (archived.sourceSha256 != sha) {
                    throw UnifiedStorageException(
                        StorageFailure.OPERATION_CONFLICT,
                        "Legacy NCP source bytes changed for ${request.documentId}"
                    )
                }
                if (archived.status == LegacyArchiveStatus.MIGRATED) {
                    verifyCommittedDocumentIntegrity(request.workspaceId, request.documentId)
                }
                return@inImmediateTransaction LegacyNcpMigrationResult(
                    documentId = request.documentId,
                    status = archived.status,
                    sourceSha256Hex = sha,
                    replayed = true
                )
            }
            val existing = queryDocumentMeta(request.documentId)
            if (existing != null) {
                insertArchive(
                    sourceId = sourceId,
                    workspaceId = request.workspaceId,
                    documentId = request.documentId,
                    sourceKind = request.sourceKind,
                    sourceSha256 = sha,
                    sizeBytes = request.rawBytes.size.toLong(),
                    status = LegacyArchiveStatus.SKIPPED_EXISTING,
                    detailJson = """{"reason":"document_already_exists","existing_origin":"${escapeJson(existing.origin.sqlValue)}"}""",
                    recordedAt = now
                )
                return@inImmediateTransaction LegacyNcpMigrationResult(
                    documentId = request.documentId,
                    status = LegacyArchiveStatus.SKIPPED_EXISTING,
                    sourceSha256Hex = sha,
                    replayed = false
                )
            }
            val descriptor = StorageDescriptor(request.rawBytes.size.toLong(), sha)
            val emptyManifest = UnifiedStorageSchema.EMPTY_SHA256_HEX
            connection.executeUpdate(
                """
                INSERT INTO ${UnifiedStorageSchema.Tables.DOCUMENT}
                    (id, workspace_id, folder_id, kind, title, revision, format_version,
                     head_descriptor, manifest_digest, origin, created_at, modified_at, deleted_at, favorite)
                VALUES (?, ?, NULL, 'paged', ?, ?, 1, ?, ?, 'legacy_ncp', ?, ?, NULL, 0)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(request.documentId),
                    SqlValue.Text(request.workspaceId),
                    SqlValue.Text(request.title),
                    SqlValue.Integer(request.revision),
                    SqlValue.Blob(descriptor.encode()),
                    SqlValue.Text(emptyManifest),
                    SqlValue.Integer(request.modifiedAt),
                    SqlValue.Integer(request.modifiedAt)
                )
            )
            writeCheckpointSegments(request.documentId, request.rawBytes, invokeFault = true)
            val binding = OperationBinding(
                opId = "migrate:$sourceId",
                workspaceId = request.workspaceId,
                documentId = request.documentId,
                expectedRevision = -1L,
                targetRevision = request.revision,
                bodyDigestHex = sha,
                manifestDigestHex = emptyManifest,
                kind = OperationKind.MIGRATE_LEGACY
            )
            val receipt = SaveReceipt(
                opId = binding.opId,
                workspaceId = request.workspaceId,
                documentId = request.documentId,
                revision = request.revision,
                modifiedAt = request.modifiedAt,
                bodyDigestHex = sha,
                manifestDigestHex = emptyManifest,
                replayed = false
            )
            insertOperation(binding, receipt, now)
            insertArchive(
                sourceId = sourceId,
                workspaceId = request.workspaceId,
                documentId = request.documentId,
                sourceKind = request.sourceKind,
                sourceSha256 = sha,
                sizeBytes = request.rawBytes.size.toLong(),
                status = LegacyArchiveStatus.MIGRATED,
                detailJson = "{}",
                recordedAt = now
            )
            LegacyNcpMigrationResult(
                documentId = request.documentId,
                status = LegacyArchiveStatus.MIGRATED,
                sourceSha256Hex = sha,
                replayed = false
            )
        }
    }

    fun readArchiveStatus(sourceId: String): LegacyArchiveStatus? {
        requireInitialized()
        return connection.inReadSnapshot { queryArchive(sourceId)?.status }
    }

    // ---- Internal helpers ----

    private class DocumentMetaRow(
        val id: String,
        val workspaceId: String,
        val folderId: String?,
        val kind: DocumentKind,
        val title: String,
        val revision: Long,
        val formatVersion: Int,
        val headDescriptor: ByteArray,
        val manifestDigest: String,
        val origin: DocumentOrigin,
        val createdAt: Long,
        val modifiedAt: Long,
        val deletedAt: Long?,
        val favorite: Boolean
    ) {
        fun toSummary(hasAppBackup: Boolean, hasAlphaV1Backup: Boolean) = DocumentRowSummary(
            id, workspaceId, folderId, kind, title, revision, formatVersion, manifestDigest,
            origin, createdAt, modifiedAt, deletedAt, favorite, hasAppBackup, hasAlphaV1Backup
        )
    }

    private class BackupMetaRow(
        val documentId: String,
        val workspaceId: String,
        val title: String,
        val revision: Long,
        val modifiedAt: Long,
        val headDescriptor: ByteArray,
        val manifestDigest: String,
        val backedUpAt: Long,
        val origin: BackupOrigin
    )

    private class StoredOperationRow(
        val binding: OperationBinding,
        val committedAt: Long,
        val status: String
    ) {
        fun toReplayedReceipt() = SaveReceipt(
            opId = binding.opId,
            workspaceId = binding.workspaceId,
            documentId = binding.documentId,
            revision = binding.targetRevision,
            modifiedAt = committedAt,
            bodyDigestHex = binding.bodyDigestHex,
            manifestDigestHex = binding.manifestDigestHex,
            replayed = true
        )
    }

    private class ArchiveRow(val sourceSha256: String, val status: LegacyArchiveStatus)

    private fun nonNegativeNow(): Long {
        val now = clock.nowMillis()
        require(now >= 0L) { "clock returned negative timestamp: $now" }
        return now
    }

    private fun nextMonotonicTimestamp(previous: Long, now: Long): Long {
        if (previous == Long.MAX_VALUE) {
            throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Document modification clock exhausted")
        }
        return maxOf(now, previous + 1L)
    }

    private fun validateAndHashBody(body: ByteArray): String {
        if (body.isEmpty() || body.size.toLong() > UnifiedStorageSchema.MAX_BODY_BYTES) {
            throw UnifiedStorageException(
                StorageFailure.SEGMENT_CAPACITY,
                "Body size out of range: ${body.size}"
            )
        }
        val hex = hasher.sha256Hex(body)
        if (!isValidSha256Hex(hex)) {
            throw IllegalStateException("Sha256Digest returned invalid hex: $hex")
        }
        return hex
    }

    private fun computeManifestDigest(workspaceId: String, entries: List<ManifestEntry>): String {
        val payload = ManifestEncoding.canonicalPayload(workspaceId, entries)
        if (payload.isEmpty()) return UnifiedStorageSchema.EMPTY_SHA256_HEX
        return hasher.sha256Hex(payload.encodeToByteArray())
    }

    private fun decodeDescriptor(bytes: ByteArray): StorageDescriptor =
        StorageDescriptor.decode(bytes).getOrElse {
            throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Invalid head_descriptor: ${it.message}", it)
        }

    private fun queryResourceState(workspaceId: String, sha256Hex: String): ResourceState? =
        connection.query(
            "SELECT state FROM ${UnifiedStorageSchema.Tables.RESOURCE} WHERE workspace_id = ? AND sha256 = ?",
            listOf(SqlValue.Text(workspaceId), SqlValue.Text(sha256Hex))
        ).use { rs ->
            if (!rs.next()) return null
            val sql = rs.row.getString(0)
            ResourceState.entries.firstOrNull { it.sqlValue == sql }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown resource state: $sql")
        }

    private fun verifyManifestResourcesUsable(workspaceId: String, manifest: List<ManifestEntry>) {
        for (entry in manifest) {
            if (entry.workspaceId != workspaceId) {
                throw UnifiedStorageException(StorageFailure.OPERATION_CONFLICT, "Manifest workspace mismatch")
            }
            connection.query(
                "SELECT size_bytes, state, mime FROM ${UnifiedStorageSchema.Tables.RESOURCE} WHERE workspace_id = ? AND sha256 = ?",
                listOf(SqlValue.Text(workspaceId), SqlValue.Text(entry.sha256Hex))
            ).use { rs ->
                if (!rs.next()) {
                    throw UnifiedStorageException(StorageFailure.RESOURCE_MISSING, "Missing resource ${entry.sha256Hex}")
                }
                val size = rs.row.getLong(0)
                val stateSql = rs.row.getString(1)
                val state = ResourceState.entries.firstOrNull { it.sqlValue == stateSql }
                    ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown resource state: $stateSql")
                if (!state.acceptsNewReference()) {
                    throw UnifiedStorageException(
                        StorageFailure.RESOURCE_RETIRING,
                        "Resource ${entry.sha256Hex} in state $stateSql cannot be referenced"
                    )
                }
                if (entry.role == ResourceRole.PDF_SOURCE && rs.row.getString(2) != "application/pdf") {
                    throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Invalid PDF resource type")
                }
                if (size != entry.sizeBytes) {
                    throw UnifiedStorageException(
                        StorageFailure.REPAIR_REQUIRED,
                        "Resource size mismatch for ${entry.sha256Hex}: $size != ${entry.sizeBytes}"
                    )
                }
            }
        }
    }

    private fun isValidOrgId(id: String): Boolean =
        id.isNotBlank() && id.length <= UnifiedStorageSchema.MAX_DOCUMENT_ID_LENGTH && id.hasValidUnicode()

    private fun isValidFolderName(name: String): Boolean =
        name.isNotBlank() && name.length <= 120 && name.hasValidUnicode()

    private fun readFolderRow(r: SqlRow): FolderRowSummary = FolderRowSummary(
        id = r.getString(0),
        workspaceId = r.getString(1),
        parentId = if (r.isNull(2)) null else r.getString(2),
        name = r.getString(3),
        depth = r.getLong(4).toInt(),
        createdAt = r.getLong(5),
        modifiedAt = r.getLong(6),
        deletedAt = if (r.isNull(7)) null else r.getLong(7)
    )

    private fun queryFolderById(folderId: String): FolderRowSummary? =
        connection.query(
            """
            SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
            FROM ${UnifiedStorageSchema.Tables.FOLDER}
            WHERE id = ?
            """.trimIndent(),
            listOf(SqlValue.Text(folderId))
        ).use { rs ->
            if (!rs.next()) null else readFolderRow(rs.row)
        }

    private fun queryActiveWorkspaceFolders(workspaceId: String): Map<String, FolderRowSummary> =
        connection.query(
            """
            SELECT id, workspace_id, parent_id, name, depth, created_at, modified_at, deleted_at
            FROM ${UnifiedStorageSchema.Tables.FOLDER}
            WHERE workspace_id = ? AND deleted_at IS NULL
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId))
        ).use { rs ->
            val out = LinkedHashMap<String, FolderRowSummary>()
            while (rs.next()) {
                val row = readFolderRow(rs.row)
                out[row.id] = row
            }
            out
        }

    private fun validateActiveFolderGraph(
        workspaceId: String,
        activeFolders: Map<String, FolderRowSummary>
    ): Boolean {
        for (folder in activeFolders.values) {
            if (folder.workspaceId != workspaceId || folder.deletedAt != null) return false
            if (folder.depth !in 1..UnifiedStorageSchema.MAX_FOLDER_DEPTH) return false
            val visited = HashSet<String>()
            var current: FolderRowSummary = folder
            var walkedDepth = 1
            visited.add(current.id)
            while (current.parentId != null) {
                val parentId = current.parentId!!
                if (parentId in visited) return false
                val parent = activeFolders[parentId] ?: return false
                if (parent.workspaceId != workspaceId || parent.deletedAt != null) return false
                walkedDepth++
                if (walkedDepth > UnifiedStorageSchema.MAX_FOLDER_DEPTH) return false
                visited.add(parentId)
                current = parent
            }
            if (walkedDepth != folder.depth) return false
        }
        return true
    }

    private fun queryDocumentMeta(documentId: String): DocumentMetaRow? =
        connection.query(
            """
            SELECT id, workspace_id, folder_id, kind, title, revision, format_version,
                   head_descriptor, manifest_digest, origin, created_at, modified_at, deleted_at, favorite
            FROM ${UnifiedStorageSchema.Tables.DOCUMENT}
            WHERE id = ?
            """.trimIndent(),
            listOf(SqlValue.Text(documentId))
        ).use { rs ->
            if (!rs.next()) return null
            val r = rs.row
            DocumentMetaRow(
                id = r.getString(0),
                workspaceId = r.getString(1),
                folderId = if (r.isNull(2)) null else r.getString(2),
                kind = DocumentKind.fromSql(r.getString(3)),
                title = r.getString(4),
                revision = r.getLong(5),
                formatVersion = r.getLong(6).toInt(),
                headDescriptor = r.getBlob(7),
                manifestDigest = r.getString(8),
                origin = DocumentOrigin.fromSql(r.getString(9)),
                createdAt = r.getLong(10),
                modifiedAt = r.getLong(11),
                deletedAt = if (r.isNull(12)) null else r.getLong(12),
                favorite = r.getLong(13) != 0L
            )
        }

    private fun queryBackupMeta(documentId: String, origin: BackupOrigin): BackupMetaRow? =
        connection.query(
            """
            SELECT document_id, workspace_id, title, revision, modified_at,
                   head_descriptor, manifest_digest, backed_up_at, origin
            FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP}
            WHERE document_id = ? AND origin = ?
            """.trimIndent(),
            listOf(SqlValue.Text(documentId), SqlValue.Text(origin.sqlValue))
        ).use { rs ->
            if (!rs.next()) return null
            val r = rs.row
            BackupMetaRow(
                documentId = r.getString(0),
                workspaceId = r.getString(1),
                title = r.getString(2),
                revision = r.getLong(3),
                modifiedAt = r.getLong(4),
                headDescriptor = r.getBlob(5),
                manifestDigest = r.getString(6),
                backedUpAt = r.getLong(7),
                origin = BackupOrigin.fromSql(r.getString(8))
            )
        }

    private fun queryBackupPresence(documentId: String): Pair<Boolean, Boolean> {
        var hasApp = false
        var hasAlpha = false
        connection.query(
            "SELECT origin FROM ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP} WHERE document_id = ?",
            listOf(SqlValue.Text(documentId))
        ).use { rs ->
            while (rs.next()) {
                when (rs.row.getString(0)) {
                    BackupOrigin.APP.sqlValue -> hasApp = true
                    BackupOrigin.ALPHA_V1_BACKUP.sqlValue -> hasAlpha = true
                }
            }
        }
        return hasApp to hasAlpha
    }

    private fun queryOperation(opId: String): StoredOperationRow? =
        connection.query(
            """
            SELECT op_id, workspace_id, document_id, expected_revision, target_revision,
                   body_digest, manifest_digest, kind, status, committed_at
            FROM ${UnifiedStorageSchema.Tables.OPERATION}
            WHERE op_id = ?
            """.trimIndent(),
            listOf(SqlValue.Text(opId))
        ).use { rs ->
            if (!rs.next()) return null
            val r = rs.row
            val kindSql = r.getString(7)
            val kind = OperationKind.entries.firstOrNull { it.sqlValue == kindSql }
                ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown operation kind: $kindSql")
            StoredOperationRow(
                binding = OperationBinding(
                    opId = r.getString(0),
                    workspaceId = r.getString(1),
                    documentId = r.getString(2),
                    expectedRevision = r.getLong(3),
                    targetRevision = r.getLong(4),
                    bodyDigestHex = r.getString(5),
                    manifestDigestHex = r.getString(6),
                    kind = kind
                ),
                status = r.getString(8),
                committedAt = r.getLong(9)
            )
        }

    private fun checkOperationReplay(incoming: OperationBinding): SaveReceipt? {
        val existing = queryOperation(incoming.opId) ?: return null
        if (OperationReplayRules.evaluate(existing.binding, incoming) == ReplayDecision.CONFLICT) {
            throw UnifiedStorageException(
                StorageFailure.OPERATION_CONFLICT,
                "Operation ${incoming.opId} conflicts with existing binding"
            )
        }
        if (existing.status != "committed") {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Operation ${incoming.opId} is in non-committed state ${existing.status}"
            )
        }
        return existing.toReplayedReceipt()
    }

    private fun insertOperation(binding: OperationBinding, receipt: SaveReceipt, committedAt: Long) {
        val receiptJson = """{"op_id":"${escapeJson(receipt.opId)}","document_id":"${escapeJson(receipt.documentId)}","revision":${receipt.revision},"modified_at":${receipt.modifiedAt},"body_digest":"${receipt.bodyDigestHex}","manifest_digest":"${receipt.manifestDigestHex}"}"""
        connection.executeUpdate(
            """
            INSERT INTO ${UnifiedStorageSchema.Tables.OPERATION}
                (op_id, workspace_id, document_id, expected_revision, target_revision,
                 body_digest, manifest_digest, kind, status, receipt_json, committed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'committed', ?, ?)
            """.trimIndent(),
            listOf(
                SqlValue.Text(binding.opId),
                SqlValue.Text(binding.workspaceId),
                SqlValue.Text(binding.documentId),
                SqlValue.Integer(binding.expectedRevision),
                SqlValue.Integer(binding.targetRevision),
                SqlValue.Text(binding.bodyDigestHex),
                SqlValue.Text(binding.manifestDigestHex),
                SqlValue.Text(binding.kind.sqlValue),
                SqlValue.Text(receiptJson),
                SqlValue.Integer(committedAt)
            )
        )
    }

    private fun queryArchive(sourceId: String): ArchiveRow? =
        connection.query(
            "SELECT source_sha256, status FROM ${UnifiedStorageSchema.Tables.LEGACY_SOURCE_ARCHIVE} WHERE source_id = ?",
            listOf(SqlValue.Text(sourceId))
        ).use { rs ->
            if (!rs.next()) return null
            ArchiveRow(rs.row.getString(0), LegacyArchiveStatus.fromSql(rs.row.getString(1)))
        }

    private fun insertArchive(
        sourceId: String,
        workspaceId: String,
        documentId: String?,
        sourceKind: LegacySourceKind,
        sourceSha256: String,
        sizeBytes: Long,
        status: LegacyArchiveStatus,
        detailJson: String,
        recordedAt: Long
    ) {
        connection.executeUpdate(
            """
            INSERT INTO ${UnifiedStorageSchema.Tables.LEGACY_SOURCE_ARCHIVE}
                (source_id, workspace_id, document_id, source_kind, source_sha256, size_bytes, status, detail_json, recorded_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(
                SqlValue.Text(sourceId),
                SqlValue.Text(workspaceId),
                documentId?.let(SqlValue::Text) ?: SqlValue.Null,
                SqlValue.Text(sourceKind.sqlValue),
                SqlValue.Text(sourceSha256),
                SqlValue.Integer(sizeBytes),
                SqlValue.Text(status.sqlValue),
                SqlValue.Text(detailJson),
                SqlValue.Integer(recordedAt)
            )
        )
    }

    private fun copyCurrentToAppBackup(current: DocumentMetaRow, backedUpAt: Long) {
        connection.executeUpdate(
            "DELETE FROM ${UnifiedStorageSchema.Tables.BACKUP_SEGMENT} WHERE document_id = ? AND origin = 'app'",
            listOf(SqlValue.Text(current.id))
        )
        connection.executeUpdate(
            """
            INSERT OR REPLACE INTO ${UnifiedStorageSchema.Tables.DOCUMENT_BACKUP}
                (document_id, workspace_id, title, revision, modified_at,
                 head_descriptor, manifest_digest, backed_up_at, origin)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'app')
            """.trimIndent(),
            listOf(
                SqlValue.Text(current.id),
                SqlValue.Text(current.workspaceId),
                SqlValue.Text(current.title),
                SqlValue.Integer(current.revision),
                SqlValue.Integer(current.modifiedAt),
                SqlValue.Blob(current.headDescriptor),
                SqlValue.Text(current.manifestDigest),
                SqlValue.Integer(backedUpAt)
            )
        )
        connection.executeUpdate(
            """
            INSERT INTO ${UnifiedStorageSchema.Tables.BACKUP_SEGMENT} (document_id, origin, ordinal, payload)
            SELECT document_id, 'app', ordinal, payload
            FROM ${UnifiedStorageSchema.Tables.CHECKPOINT_SEGMENT}
            WHERE document_id = ?
            ORDER BY ordinal
            """.trimIndent(),
            listOf(SqlValue.Text(current.id))
        )
    }

    private fun writeCheckpointSegments(documentId: String, body: ByteArray, invokeFault: Boolean) {
        connection.executeUpdate(
            "DELETE FROM ${UnifiedStorageSchema.Tables.CHECKPOINT_SEGMENT} WHERE document_id = ?",
            listOf(SqlValue.Text(documentId))
        )
        var offset = 0
        var ordinal = 0
        while (offset < body.size) {
            val end = minOf(offset + UnifiedStorageSchema.CHUNK_BYTES, body.size)
            val chunk = body.copyOfRange(offset, end)
            connection.executeUpdate(
                "INSERT INTO ${UnifiedStorageSchema.Tables.CHECKPOINT_SEGMENT} (document_id, ordinal, payload) VALUES (?, ?, ?)",
                listOf(SqlValue.Text(documentId), SqlValue.Integer(ordinal.toLong()), SqlValue.Blob(chunk))
            )
            if (invokeFault && ordinal == 0) {
                faultHook(SavePhase.FIRST_SEGMENT)
            }
            offset = end
            ordinal++
        }
    }

    private fun writeBackupSegments(documentId: String, origin: BackupOrigin, body: ByteArray) {
        connection.executeUpdate(
            "DELETE FROM ${UnifiedStorageSchema.Tables.BACKUP_SEGMENT} WHERE document_id = ? AND origin = ?",
            listOf(SqlValue.Text(documentId), SqlValue.Text(origin.sqlValue))
        )
        var offset = 0
        var ordinal = 0
        while (offset < body.size) {
            val end = minOf(offset + UnifiedStorageSchema.CHUNK_BYTES, body.size)
            val chunk = body.copyOfRange(offset, end)
            connection.executeUpdate(
                "INSERT INTO ${UnifiedStorageSchema.Tables.BACKUP_SEGMENT} (document_id, origin, ordinal, payload) VALUES (?, ?, ?, ?)",
                listOf(
                    SqlValue.Text(documentId),
                    SqlValue.Text(origin.sqlValue),
                    SqlValue.Integer(ordinal.toLong()),
                    SqlValue.Blob(chunk)
                )
            )
            offset = end
            ordinal++
        }
    }

    private fun readCheckpointSegments(documentId: String, descriptor: StorageDescriptor): ByteArray =
        readSegments(
            sql = """
                SELECT ordinal, CASE WHEN typeof(payload) = 'blob' AND length(payload) <= ${UnifiedStorageSchema.CHUNK_BYTES}
                                     THEN payload ELSE NULL END
                FROM ${UnifiedStorageSchema.Tables.CHECKPOINT_SEGMENT}
                WHERE document_id = ?
                ORDER BY ordinal
            """.trimIndent(),
            args = listOf(SqlValue.Text(documentId)),
            descriptor = descriptor,
            label = "document:$documentId"
        )

    private fun readBackupSegments(documentId: String, origin: BackupOrigin, descriptor: StorageDescriptor): ByteArray =
        readSegments(
            sql = """
                SELECT ordinal, CASE WHEN typeof(payload) = 'blob' AND length(payload) <= ${UnifiedStorageSchema.CHUNK_BYTES}
                                     THEN payload ELSE NULL END
                FROM ${UnifiedStorageSchema.Tables.BACKUP_SEGMENT}
                WHERE document_id = ? AND origin = ?
                ORDER BY ordinal
            """.trimIndent(),
            args = listOf(SqlValue.Text(documentId), SqlValue.Text(origin.sqlValue)),
            descriptor = descriptor,
            label = "backup:$documentId:${origin.sqlValue}"
        )

    private fun readSegments(
        sql: String,
        args: List<SqlValue>,
        descriptor: StorageDescriptor,
        label: String
    ): ByteArray {
        val totalSize = descriptor.bodySizeBytes.toInt()
        val out = ByteArray(totalSize)
        var offset = 0
        val expectedSegments = descriptor.segmentCount()
        connection.query(sql, args).use { rs ->
            for (ordinal in 0 until expectedSegments) {
                val expectedLen = minOf(UnifiedStorageSchema.CHUNK_BYTES, totalSize - offset)
                if (!rs.next()) {
                    throw UnifiedStorageException(
                        StorageFailure.REPAIR_REQUIRED,
                        "Missing segment $ordinal for $label"
                    )
                }
                val r = rs.row
                if (r.isNull(1) || r.getLong(0) != ordinal.toLong()) {
                    throw UnifiedStorageException(
                        StorageFailure.REPAIR_REQUIRED,
                        "Invalid segment metadata/type at ordinal $ordinal for $label"
                    )
                }
                val chunk = r.getBlob(1)
                if (chunk.size != expectedLen) {
                    throw UnifiedStorageException(
                        StorageFailure.REPAIR_REQUIRED,
                        "Segment length mismatch at ordinal $ordinal for $label: ${chunk.size} != $expectedLen"
                    )
                }
                chunk.copyInto(out, destinationOffset = offset)
                offset += chunk.size
            }
            if (rs.next()) {
                throw UnifiedStorageException(
                    StorageFailure.REPAIR_REQUIRED,
                    "Unexpected trailing segment for $label"
                )
            }
        }
        val actualSha = hasher.sha256Hex(out)
        if (actualSha != descriptor.sha256Hex) {
            throw UnifiedStorageException(
                StorageFailure.REPAIR_REQUIRED,
                "Digest mismatch for $label: $actualSha != ${descriptor.sha256Hex}"
            )
        }
        return out
    }

    private fun verifyCommittedDocumentIntegrity(workspaceId: String, documentId: String) {
        val meta = queryDocumentMeta(documentId)
            ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Missing document $documentId on replay")
        if (meta.workspaceId != workspaceId) {
            throw UnifiedStorageException(StorageFailure.OPERATION_CONFLICT, "Workspace mismatch on replay")
        }
        val descriptor = decodeDescriptor(meta.headDescriptor)
        readCheckpointSegments(documentId, descriptor)
        val manifest = readManifest(documentId, meta.revision)
        if (computeManifestDigest(workspaceId, manifest) != meta.manifestDigest) {
            throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Manifest corruption on replay for $documentId")
        }
    }

    private fun writeManifest(documentId: String, revision: Long, entries: List<ManifestEntry>) {
        if (entries.isEmpty()) return
        for (entry in entries.sortedBy { it.ordinal }) {
            connection.executeUpdate(
                """
                INSERT INTO ${UnifiedStorageSchema.Tables.RESOURCE_MANIFEST}
                    (document_id, revision, ordinal, workspace_id, sha256, size_bytes, role)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(documentId),
                    SqlValue.Integer(revision),
                    SqlValue.Integer(entry.ordinal.toLong()),
                    SqlValue.Text(entry.workspaceId),
                    SqlValue.Text(entry.sha256Hex),
                    SqlValue.Integer(entry.sizeBytes),
                    SqlValue.Text(entry.role.sqlValue)
                )
            )
        }
    }

    private fun readManifest(documentId: String, revision: Long): List<ManifestEntry> =
        connection.query(
            """
            SELECT ordinal, workspace_id, sha256, size_bytes, role
            FROM ${UnifiedStorageSchema.Tables.RESOURCE_MANIFEST}
            WHERE document_id = ? AND revision = ?
            ORDER BY ordinal
            """.trimIndent(),
            listOf(SqlValue.Text(documentId), SqlValue.Integer(revision))
        ).use { rs ->
            val out = ArrayList<ManifestEntry>()
            while (rs.next()) {
                val r = rs.row
                val roleSql = r.getString(4)
                val role = ResourceRole.entries.firstOrNull { it.sqlValue == roleSql }
                    ?: throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Unknown resource role: $roleSql")
                out.add(
                    ManifestEntry(
                        ordinal = r.getLong(0).also { require(it in 0L..Int.MAX_VALUE.toLong()) }.toInt(),
                        workspaceId = r.getString(1),
                        sha256Hex = r.getString(2),
                        sizeBytes = r.getLong(3),
                        role = role
                    )
                )
            }
            out
        }

    // Counting surviving rows alone would treat a missing manifest as proof of no references.
    // Historical receipts also bind revisions that have rotated out of both generations.
    private fun manifestsIntact(workspaceId: String): Boolean {
        val args = List(3) { SqlValue.Text(workspaceId) } + SqlValue.Text(UnifiedStorageSchema.EMPTY_SHA256_HEX)
        return try {
            connection.query(
                """
                WITH owners AS (
                    SELECT id, revision, manifest_digest, kind FROM document WHERE workspace_id=?
                    UNION
                    SELECT document_id, revision, manifest_digest, NULL FROM document_backup WHERE workspace_id=?
                    UNION
                    SELECT document_id, target_revision, manifest_digest, NULL FROM operation
                    WHERE workspace_id=? AND status='committed'
                )
                SELECT id, revision, manifest_digest, kind FROM owners o
                WHERE kind='pdf' OR manifest_digest<>? OR EXISTS (
                    SELECT 1 FROM resource_manifest m WHERE m.document_id=o.id AND m.revision=o.revision
                )
                """.trimIndent(), args
            ).use { rows ->
                while (rows.next()) {
                    val row = rows.row
                    val digest = row.getString(2)
                    val pdf = !row.isNull(3) && row.getString(3) == DocumentKind.PDF.sqlValue
                    val entries = readManifest(row.getString(0), row.getLong(1))
                    if (pdf && entries.count { it.role == ResourceRole.PDF_SOURCE } != 1) return@use false
                    if (computeManifestDigest(workspaceId, entries) != digest) return@use false
                    verifyManifestResourcesUsable(workspaceId, entries)
                }
                true
            }
        } catch (_: IllegalArgumentException) {
            false // Invalid ordinal, hash, size or workspace.
        } catch (_: UnifiedStorageException) {
            false // Unavailable resource or unsupported role.
        }
    }

    private fun countScalar(sql: String, args: List<SqlValue>): Int =
        connection.query(sql, args).use { rs ->
            if (!rs.next()) throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, "Missing count")
            rs.row.getLong(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

    private fun countActiveTaskReferences(workspaceId: String, sha256Hex: String): Int {
        var count = 0
        connection.query(
            """
            SELECT state, held_resources_json
            FROM ${UnifiedStorageSchema.Tables.STORAGE_TASK}
            WHERE workspace_id = ? AND state NOT IN ('completed', 'cancelled')
            """.trimIndent(),
            listOf(SqlValue.Text(workspaceId))
        ).use { rs ->
            while (rs.next()) {
                val state = rs.row.getString(0)
                val parsed = parseSha256JsonArray(rs.row.getString(1))
                // Unknown ownership protects all resources until the catalog is understood.
                if ((state != "running" && state != "cancel_requested") || parsed == null || sha256Hex in parsed) {
                    if (count == Int.MAX_VALUE) return@use
                    count++
                }
            }
        }
        return count
    }

    private fun parseSha256JsonArray(json: String): Set<String>? {
        val trimmed = json.trim()
        if (!trimmed.startsWith('[') || !trimmed.endsWith(']')) return null
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return emptySet()
        val result = mutableSetOf<String>()
        for (part in inner.split(',')) {
            val token = part.trim()
            if (token.length != UnifiedStorageSchema.SHA256_HEX_LENGTH + 2 ||
                !token.startsWith('"') || !token.endsWith('"')
            ) return null
            val hex = token.substring(1, token.length - 1)
            if (!isValidSha256Hex(hex)) return null
            result.add(hex)
        }
        return result
    }

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u00").append(ch.code.toString(16).padStart(2, '0')) else append(ch)
            }
        }
    }
}
