package dev.notecore.storage

/**
 * Canonical unified production SQLite schema v1 definitions (ADR-0026).
 *
 * Lives in appIntegration so it stays out of the reviewed C1-3 SDK candidate surface
 * while remaining shared across Android and iOS hosts.
 */
object UnifiedStorageSchema {
    const val SCHEMA_VERSION_V1: Int = 1
    const val SCHEMA_VERSION: Int = 2
    const val DATABASE_FILE_NAME: String = "notecore.sqlite"
    const val BUSY_TIMEOUT_MS: Int = 5_000
    const val CHUNK_BYTES: Int = 256 * 1024
    const val MAX_BODY_BYTES: Long = 40L * 1024L * 1024L
    const val DESCRIPTOR_BYTES: Int = 48
    const val SHA256_HEX_LENGTH: Int = 64
    const val MAX_FOLDER_DEPTH: Int = 5
    const val MAX_DOCUMENT_ID_LENGTH: Int = 128
    const val MAX_READING_POSITION_LENGTH: Int = 2048
    const val EMPTY_SHA256_HEX: String =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    val DESCRIPTOR_MAGIC: ByteArray = byteArrayOf(
        'S'.code.toByte(), '2'.code.toByte(), 'C'.code.toByte(), 'H'.code.toByte(),
        'U'.code.toByte(), 'N'.code.toByte(), '1'.code.toByte(), 0
    )

    val PRAGMAS: List<String> = listOf(
        "PRAGMA journal_mode = WAL;",
        "PRAGMA synchronous = FULL;",
        "PRAGMA foreign_keys = ON;",
        "PRAGMA busy_timeout = $BUSY_TIMEOUT_MS;"
    )

    object Tables {
        const val WORKSPACE = "workspace"
        const val FOLDER = "folder"
        const val DOCUMENT = "document"
        const val CHECKPOINT_SEGMENT = "checkpoint_segment"
        const val DOCUMENT_BACKUP = "document_backup"
        const val BACKUP_SEGMENT = "backup_segment"
        const val RESOURCE = "resource"
        const val RESOURCE_MANIFEST = "resource_manifest"
        const val OPERATION = "operation"
        const val STORAGE_TASK = "storage_task"
        const val READER_PIN = "reader_pin"
        const val LEGACY_SOURCE_ARCHIVE = "legacy_source_archive"
        const val READING_POSITION = "reading_position"

        val V1: Set<String> = setOf(
            WORKSPACE,
            FOLDER,
            DOCUMENT,
            CHECKPOINT_SEGMENT,
            DOCUMENT_BACKUP,
            BACKUP_SEGMENT,
            RESOURCE,
            RESOURCE_MANIFEST,
            OPERATION,
            STORAGE_TASK,
            READER_PIN,
            LEGACY_SOURCE_ARCHIVE
        )

        val ALL: Set<String> = V1 + READING_POSITION
    }

    val V1_DDL_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE workspace (
            id TEXT PRIMARY KEY NOT NULL,
            owner_kind TEXT NOT NULL CHECK(owner_kind IN ('local', 'account')),
            account_id TEXT,
            created_at INTEGER NOT NULL CHECK(created_at >= 0)
        );
        """.trimIndent(),
        """
        CREATE TABLE folder (
            id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            parent_id TEXT REFERENCES folder(id),
            name TEXT NOT NULL,
            depth INTEGER NOT NULL CHECK(depth BETWEEN 1 AND $MAX_FOLDER_DEPTH),
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            deleted_at INTEGER
        );
        """.trimIndent(),
        "CREATE INDEX idx_folder_workspace_parent ON folder(workspace_id, deleted_at, parent_id);",
        """
        CREATE TABLE document (
            id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            folder_id TEXT REFERENCES folder(id),
            kind TEXT NOT NULL CHECK(kind IN ('paged', 'pdf')),
            title TEXT NOT NULL,
            revision INTEGER NOT NULL CHECK(revision >= 0),
            format_version INTEGER NOT NULL CHECK(format_version >= 1),
            head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = $DESCRIPTOR_BYTES),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = $SHA256_HEX_LENGTH),
            origin TEXT NOT NULL CHECK(origin IN ('app', 'legacy_ncp', 'alpha_v1', 'pdf_import', 'backup_import')),
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            deleted_at INTEGER,
            favorite INTEGER NOT NULL DEFAULT 0 CHECK(favorite IN (0, 1))
        );
        """.trimIndent(),
        "CREATE INDEX idx_document_library ON document(workspace_id, deleted_at, modified_at DESC);",
        "CREATE INDEX idx_document_folder ON document(workspace_id, folder_id, deleted_at);",
        """
        CREATE TABLE checkpoint_segment (
            document_id TEXT NOT NULL REFERENCES document(id),
            ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
            payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= $CHUNK_BYTES),
            PRIMARY KEY(document_id, ordinal)
        );
        """.trimIndent(),
        """
        CREATE TABLE document_backup (
            document_id TEXT NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            title TEXT NOT NULL,
            revision INTEGER NOT NULL CHECK(revision >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = $DESCRIPTOR_BYTES),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = $SHA256_HEX_LENGTH),
            backed_up_at INTEGER NOT NULL CHECK(backed_up_at >= 0),
            origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
            PRIMARY KEY(document_id, origin)
        );
        """.trimIndent(),
        """
        CREATE TABLE backup_segment (
            document_id TEXT NOT NULL,
            origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
            ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
            payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= $CHUNK_BYTES),
            PRIMARY KEY(document_id, origin, ordinal),
            FOREIGN KEY(document_id, origin) REFERENCES document_backup(document_id, origin)
        );
        """.trimIndent(),
        """
        CREATE TABLE resource (
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            sha256 TEXT NOT NULL CHECK(length(sha256) = $SHA256_HEX_LENGTH),
            size_bytes INTEGER NOT NULL CHECK(size_bytes > 0),
            mime TEXT NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('staging', 'promoted', 'retiring', 'delete_pending', 'retired', 'repair_required')),
            promoted_at INTEGER CHECK(promoted_at IS NULL OR promoted_at >= 0),
            updated_at INTEGER NOT NULL CHECK(updated_at >= 0),
            PRIMARY KEY(workspace_id, sha256)
        );
        """.trimIndent(),
        "CREATE INDEX idx_resource_state ON resource(workspace_id, state, promoted_at);",
        """
        CREATE TABLE resource_manifest (
            document_id TEXT NOT NULL REFERENCES document(id),
            revision INTEGER NOT NULL CHECK(revision >= 0),
            ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
            workspace_id TEXT NOT NULL,
            sha256 TEXT NOT NULL,
            size_bytes INTEGER NOT NULL CHECK(size_bytes > 0),
            role TEXT NOT NULL CHECK(role IN ('pdf_source', 'image', 'font', 'opaque_attachment')),
            PRIMARY KEY(document_id, revision, ordinal),
            FOREIGN KEY(workspace_id, sha256) REFERENCES resource(workspace_id, sha256)
        );
        """.trimIndent(),
        "CREATE INDEX idx_manifest_resource ON resource_manifest(workspace_id, sha256);",
        """
        CREATE TABLE operation (
            op_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT NOT NULL,
            expected_revision INTEGER NOT NULL CHECK(expected_revision >= -1),
            target_revision INTEGER NOT NULL CHECK(target_revision >= 0),
            body_digest TEXT NOT NULL CHECK(length(body_digest) = $SHA256_HEX_LENGTH),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = $SHA256_HEX_LENGTH),
            kind TEXT NOT NULL CHECK(kind IN ('save', 'import_pdf', 'migrate_legacy', 'restore_backup', 'trash', 'restore_trash')),
            status TEXT NOT NULL CHECK(status IN ('committed', 'conflict', 'repair_required')),
            receipt_json TEXT NOT NULL,
            committed_at INTEGER NOT NULL CHECK(committed_at >= 0)
        );
        """.trimIndent(),
        "CREATE INDEX idx_operation_doc ON operation(document_id, target_revision DESC);",
        """
        CREATE TABLE storage_task (
            task_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            kind TEXT NOT NULL CHECK(kind IN ('import_resource', 'import_pdf', 'migrate_legacy', 'export_backup', 'export_pdf')),
            attempt_id TEXT NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('running', 'cancel_requested', 'cancelled', 'completed')),
            held_resources_json TEXT NOT NULL,
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            updated_at INTEGER NOT NULL CHECK(updated_at >= 0)
        );
        """.trimIndent(),
        "CREATE INDEX idx_task_active ON storage_task(workspace_id, state);",
        """
        CREATE TABLE reader_pin (
            pin_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL,
            sha256 TEXT NOT NULL,
            owner_kind TEXT NOT NULL CHECK(owner_kind IN ('editor_snapshot', 'pdf_renderer', 'exporter', 'backup_reader', 'sync_outbox', 'unknown_future')),
            owner_id TEXT NOT NULL,
            coord_domain TEXT NOT NULL,
            lock_inode TEXT,
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            FOREIGN KEY(workspace_id, sha256) REFERENCES resource(workspace_id, sha256)
        );
        """.trimIndent(),
        "CREATE INDEX idx_reader_pin_resource ON reader_pin(workspace_id, sha256);",
        """
        CREATE TABLE legacy_source_archive (
            source_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT,
            source_kind TEXT NOT NULL CHECK(source_kind IN ('ncp_v1', 'ncp_v2', 'alpha_v1_current', 'alpha_v1_backup', 'pdf_json')),
            source_sha256 TEXT NOT NULL CHECK(length(source_sha256) = $SHA256_HEX_LENGTH),
            size_bytes INTEGER NOT NULL CHECK(size_bytes >= 0),
            status TEXT NOT NULL CHECK(status IN ('migrated', 'skipped_existing', 'rejected', 'repair_required')),
            detail_json TEXT NOT NULL,
            recorded_at INTEGER NOT NULL CHECK(recorded_at >= 0)
        );
        """.trimIndent()
    )

    val V2_UPGRADE_DDL_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE reading_position (
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT NOT NULL CHECK(length(document_id) BETWEEN 1 AND $MAX_DOCUMENT_ID_LENGTH),
            record_text TEXT NOT NULL CHECK(typeof(record_text) = 'text' AND length(record_text) BETWEEN 1 AND $MAX_READING_POSITION_LENGTH),
            updated_at INTEGER NOT NULL CHECK(updated_at >= 0),
            PRIMARY KEY(workspace_id, document_id)
        );
        """.trimIndent()
    )

    val DDL_STATEMENTS: List<String> = V1_DDL_STATEMENTS + V2_UPGRADE_DDL_STATEMENTS
}

enum class StorageDurability {
    MEMORY_ONLY,
    RECOVERY_CHECKPOINT_DURABLE,
    DURABLE_COMMITTED,
    OUTCOME_UNKNOWN
}

enum class ResourceState(val sqlValue: String) {
    STAGING("staging"),
    PROMOTED("promoted"),
    RETIRING("retiring"),
    DELETE_PENDING("delete_pending"),
    RETIRED("retired"),
    REPAIR_REQUIRED("repair_required");

    fun acceptsNewReference(): Boolean = this == PROMOTED
}

enum class ResourceRole(val sqlValue: String) {
    PDF_SOURCE("pdf_source"),
    IMAGE("image"),
    FONT("font"),
    OPAQUE_ATTACHMENT("opaque_attachment")
}

enum class OperationKind(val sqlValue: String) {
    SAVE("save"),
    IMPORT_PDF("import_pdf"),
    MIGRATE_LEGACY("migrate_legacy"),
    RESTORE_BACKUP("restore_backup"),
    TRASH("trash"),
    RESTORE_TRASH("restore_trash")
}

enum class TaskState(val sqlValue: String) {
    RUNNING("running"),
    CANCEL_REQUESTED("cancel_requested"),
    CANCELLED("cancelled"),
    COMPLETED("completed");

    fun holdsResources(): Boolean = this == RUNNING || this == CANCEL_REQUESTED
}

enum class ReaderOwnerKind(val sqlValue: String) {
    EDITOR_SNAPSHOT("editor_snapshot"),
    PDF_RENDERER("pdf_renderer"),
    EXPORTER("exporter"),
    BACKUP_READER("backup_reader"),
    SYNC_OUTBOX("sync_outbox"),
    UNKNOWN_FUTURE("unknown_future")
}

enum class LegacySourceKind(val sqlValue: String) {
    NCP_V1("ncp_v1"),
    NCP_V2("ncp_v2"),
    ALPHA_V1_CURRENT("alpha_v1_current"),
    ALPHA_V1_BACKUP("alpha_v1_backup"),
    PDF_JSON("pdf_json")
}

enum class StorageFailure {
    UNSUPPORTED_SCHEMA,
    REPAIR_REQUIRED,
    SEGMENT_CAPACITY,
    INVALID_DESCRIPTOR,
    OPERATION_CONFLICT,
    STALE_REVISION,
    STAGING_FAILED,
    RESOURCE_MISSING,
    RESOURCE_RETIRING,
    BUSY_TIMEOUT,
    DISK_FULL,
    OUTCOME_UNKNOWN
}
