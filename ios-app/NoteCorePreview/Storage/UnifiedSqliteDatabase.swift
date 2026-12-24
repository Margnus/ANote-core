import CryptoKit
import Foundation
import SQLite3

/// Minimal Swift C-API SQLite adapter aligned 1:1 with ADR-0026 schema v2 (13 tables, atomic v1 -> v2 upgrade).
enum UnifiedStorageSchemaV1 {
    static let schemaVersionV1: Int32 = 1
    static let schemaVersion: Int32 = 2
    static let databaseFileName = "notecore.sqlite"
    static let busyTimeoutMs: Int32 = 5_000
    static let chunkBytes = 256 * 1024
    static let maxBodyBytes = 40 * 1024 * 1024
    static let descriptorBytes = 48
    static let maxDocumentIdLength = 128
    static let maxReadingPositionLength = 2048
    static let emptySha256Hex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    static let descriptorMagic: [UInt8] = [0x53, 0x32, 0x43, 0x48, 0x55, 0x4E, 0x31, 0x00]

    static let v1RequiredTables: Set<String> = [
        "workspace", "folder", "document", "checkpoint_segment", "document_backup",
        "backup_segment", "resource", "resource_manifest", "operation",
        "storage_task", "reader_pin", "legacy_source_archive"
    ]

    static let requiredTables: Set<String> = v1RequiredTables.union(["reading_position"])

    static let v1DdlStatements: [String] = [
        """
        CREATE TABLE workspace (
            id TEXT PRIMARY KEY NOT NULL,
            owner_kind TEXT NOT NULL CHECK(owner_kind IN ('local', 'account')),
            account_id TEXT,
            created_at INTEGER NOT NULL CHECK(created_at >= 0)
        );
        """,
        """
        CREATE TABLE folder (
            id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            parent_id TEXT REFERENCES folder(id),
            name TEXT NOT NULL,
            depth INTEGER NOT NULL CHECK(depth BETWEEN 1 AND 5),
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            deleted_at INTEGER
        );
        """,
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
            head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = 48),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
            origin TEXT NOT NULL CHECK(origin IN ('app', 'legacy_ncp', 'alpha_v1', 'pdf_import', 'backup_import')),
            created_at INTEGER NOT NULL CHECK(created_at >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            deleted_at INTEGER,
            favorite INTEGER NOT NULL DEFAULT 0 CHECK(favorite IN (0, 1))
        );
        """,
        "CREATE INDEX idx_document_library ON document(workspace_id, deleted_at, modified_at DESC);",
        "CREATE INDEX idx_document_folder ON document(workspace_id, folder_id, deleted_at);",
        """
        CREATE TABLE checkpoint_segment (
            document_id TEXT NOT NULL REFERENCES document(id),
            ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
            payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= 262144),
            PRIMARY KEY(document_id, ordinal)
        );
        """,
        """
        CREATE TABLE document_backup (
            document_id TEXT NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            title TEXT NOT NULL,
            revision INTEGER NOT NULL CHECK(revision >= 0),
            modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
            head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = 48),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
            backed_up_at INTEGER NOT NULL CHECK(backed_up_at >= 0),
            origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
            PRIMARY KEY(document_id, origin)
        );
        """,
        """
        CREATE TABLE backup_segment (
            document_id TEXT NOT NULL,
            origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
            ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
            payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= 262144),
            PRIMARY KEY(document_id, origin, ordinal),
            FOREIGN KEY(document_id, origin) REFERENCES document_backup(document_id, origin)
        );
        """,
        """
        CREATE TABLE resource (
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            sha256 TEXT NOT NULL CHECK(length(sha256) = 64),
            size_bytes INTEGER NOT NULL CHECK(size_bytes > 0),
            mime TEXT NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('staging', 'promoted', 'retiring', 'delete_pending', 'retired', 'repair_required')),
            promoted_at INTEGER CHECK(promoted_at IS NULL OR promoted_at >= 0),
            updated_at INTEGER NOT NULL CHECK(updated_at >= 0),
            PRIMARY KEY(workspace_id, sha256)
        );
        """,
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
        """,
        "CREATE INDEX idx_manifest_resource ON resource_manifest(workspace_id, sha256);",
        """
        CREATE TABLE operation (
            op_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT NOT NULL,
            expected_revision INTEGER NOT NULL CHECK(expected_revision >= -1),
            target_revision INTEGER NOT NULL CHECK(target_revision >= 0),
            body_digest TEXT NOT NULL CHECK(length(body_digest) = 64),
            manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
            kind TEXT NOT NULL CHECK(kind IN ('save', 'import_pdf', 'migrate_legacy', 'restore_backup', 'trash', 'restore_trash')),
            status TEXT NOT NULL CHECK(status IN ('committed', 'conflict', 'repair_required')),
            receipt_json TEXT NOT NULL,
            committed_at INTEGER NOT NULL CHECK(committed_at >= 0)
        );
        """,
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
        """,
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
        """,
        "CREATE INDEX idx_reader_pin_resource ON reader_pin(workspace_id, sha256);",
        """
        CREATE TABLE legacy_source_archive (
            source_id TEXT PRIMARY KEY NOT NULL,
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT,
            source_kind TEXT NOT NULL CHECK(source_kind IN ('ncp_v1', 'ncp_v2', 'alpha_v1_current', 'alpha_v1_backup', 'pdf_json')),
            source_sha256 TEXT NOT NULL CHECK(length(source_sha256) = 64),
            size_bytes INTEGER NOT NULL CHECK(size_bytes >= 0),
            status TEXT NOT NULL CHECK(status IN ('migrated', 'skipped_existing', 'rejected', 'repair_required')),
            detail_json TEXT NOT NULL,
            recorded_at INTEGER NOT NULL CHECK(recorded_at >= 0)
        );
        """
    ]

    static let v2UpgradeDdlStatements: [String] = [
        """
        CREATE TABLE reading_position (
            workspace_id TEXT NOT NULL REFERENCES workspace(id),
            document_id TEXT NOT NULL CHECK(length(document_id) BETWEEN 1 AND \(maxDocumentIdLength)),
            record_text TEXT NOT NULL CHECK(typeof(record_text) = 'text' AND length(record_text) BETWEEN 1 AND \(maxReadingPositionLength)),
            updated_at INTEGER NOT NULL CHECK(updated_at >= 0),
            PRIMARY KEY(workspace_id, document_id)
        );
        """
    ]

    static let ddlStatements: [String] = v1DdlStatements + v2UpgradeDdlStatements
}

enum UnifiedStorageError: Error {
    case unsupportedSchema(Int32)
    case repairRequired(String)
    case segmentCapacity(Int)
    case operationConflict(String)
    case staleRevision(String)
    case sqliteFailure(Int32, String)
}

enum UnifiedSqlValue {
    case null
    case integer(Int64)
    case text(String)
    case blob(Data)
}

final class UnifiedSqliteDatabase {
    private var db: OpaquePointer?
    private let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    init(url: URL) throws {
        let dir = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var handle: OpaquePointer?
        let rc = sqlite3_open_v2(url.path, &handle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil)
        guard rc == SQLITE_OK, let handle else {
            let msg = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "open failed"
            if let handle { sqlite3_close_v2(handle) }
            throw UnifiedStorageError.sqliteFailure(rc, msg)
        }
        self.db = handle
    }

    deinit {
        close()
    }

    func close() {
        if let db {
            sqlite3_close_v2(db)
            self.db = nil
        }
    }

    func openAndInitialize(beforeUpgradeCommit: (() throws -> Void)? = nil) throws {
        try exec("PRAGMA busy_timeout = \(UnifiedStorageSchemaV1.busyTimeoutMs);")
        let initial = try userVersion()
        guard initial == 0 ||
            initial == UnifiedStorageSchemaV1.schemaVersionV1 ||
            initial == UnifiedStorageSchemaV1.schemaVersion else {
            throw UnifiedStorageError.unsupportedSchema(initial)
        }
        var wal = false
        try query("PRAGMA journal_mode = WAL;") { row in
            if let mode = sqlite3_column_text(row, 0) { wal = String(cString: mode).lowercased() == "wal" }
        }
        guard wal else { throw UnifiedStorageError.repairRequired("WAL unavailable") }
        try exec("PRAGMA synchronous = FULL;")
        try exec("PRAGMA foreign_keys = ON;")

        let version = try userVersion()
        if version == 0 {
            try inImmediateTransaction {
                let inner = try userVersion()
                if inner == 0 {
                    for ddl in UnifiedStorageSchemaV1.ddlStatements {
                        try exec(ddl)
                    }
                    try exec("PRAGMA user_version = \(UnifiedStorageSchemaV1.schemaVersion);")
                } else if inner == UnifiedStorageSchemaV1.schemaVersionV1 {
                    try upgradeV1ToV2(beforeUpgradeCommit: beforeUpgradeCommit)
                } else if inner == UnifiedStorageSchemaV1.schemaVersion {
                    try verifyRequiredTables(UnifiedStorageSchemaV1.requiredTables)
                } else {
                    throw UnifiedStorageError.unsupportedSchema(inner)
                }
            }
        } else if version == UnifiedStorageSchemaV1.schemaVersionV1 {
            try inImmediateTransaction {
                let inner = try userVersion()
                if inner == UnifiedStorageSchemaV1.schemaVersionV1 {
                    try upgradeV1ToV2(beforeUpgradeCommit: beforeUpgradeCommit)
                } else if inner == UnifiedStorageSchemaV1.schemaVersion {
                    try verifyRequiredTables(UnifiedStorageSchemaV1.requiredTables)
                } else {
                    throw UnifiedStorageError.unsupportedSchema(inner)
                }
            }
        } else if version == UnifiedStorageSchemaV1.schemaVersion {
            try verifyRequiredTables(UnifiedStorageSchemaV1.requiredTables)
        } else {
            throw UnifiedStorageError.unsupportedSchema(version)
        }
    }

    func userVersion() throws -> Int32 {
        let stmt = try prepare("PRAGMA user_version;")
        defer { sqlite3_finalize(stmt) }
        guard sqlite3_step(stmt) == SQLITE_ROW else {
            throw lastError(code: sqlite3_errcode(db))
        }
        return sqlite3_column_int(stmt, 0)
    }

    func exec(_ sql: String) throws {
        guard let db else { throw UnifiedStorageError.repairRequired("Database closed") }
        var errMsg: UnsafeMutablePointer<CChar>?
        let rc = sqlite3_exec(db, sql, nil, nil, &errMsg)
        if rc != SQLITE_OK {
            let msg = errMsg.map { String(cString: $0) } ?? String(cString: sqlite3_errmsg(db))
            sqlite3_free(errMsg)
            if rc == SQLITE_CORRUPT || rc == SQLITE_NOTADB {
                throw UnifiedStorageError.repairRequired(msg)
            }
            throw UnifiedStorageError.sqliteFailure(rc, msg)
        }
    }

    func executeUpdate(_ sql: String, args: [UnifiedSqlValue] = []) throws -> Int {
        guard let db else { throw UnifiedStorageError.repairRequired("Database closed") }
        let stmt = try prepare(sql)
        defer { sqlite3_finalize(stmt) }
        try bind(args, to: stmt)
        let rc = sqlite3_step(stmt)
        guard rc == SQLITE_DONE else {
            throw lastError(code: rc)
        }
        return Int(sqlite3_changes(db))
    }

    func inImmediateTransaction<T>(_ body: () throws -> T) throws -> T {
        try exec("BEGIN IMMEDIATE;")
        do {
            let value = try body()
            try exec("COMMIT;")
            return value
        } catch {
            try? exec("ROLLBACK;")
            throw error
        }
    }

    static func sha256Hex(_ data: Data) -> String {
        let digest = SHA256.hash(data: data)
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    static func encodeDescriptor(body: Data) throws -> (descriptor: Data, sha256Hex: String) {
        guard !body.isEmpty, body.count <= UnifiedStorageSchemaV1.maxBodyBytes else {
            throw UnifiedStorageError.segmentCapacity(body.count)
        }
        let digest = Data(SHA256.hash(data: body))
        var out = Data(capacity: UnifiedStorageSchemaV1.descriptorBytes)
        out.append(contentsOf: UnifiedStorageSchemaV1.descriptorMagic)
        var size = UInt64(body.count).bigEndian
        withUnsafeBytes(of: &size) { out.append(contentsOf: $0) }
        out.append(digest)
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        return (out, hex)
    }

    private func queryTableNames() throws -> Set<String> {
        let stmt = try prepare("SELECT name FROM sqlite_master WHERE type = 'table';")
        defer { sqlite3_finalize(stmt) }
        var present = Set<String>()
        while sqlite3_step(stmt) == SQLITE_ROW {
            if let cStr = sqlite3_column_text(stmt, 0) {
                present.insert(String(cString: cStr))
            }
        }
        return present
    }

    private func verifyRequiredTables(_ expected: Set<String>) throws {
        let present = try queryTableNames()
        let missing = expected.subtracting(present)
        if !missing.isEmpty {
            throw UnifiedStorageError.repairRequired("Missing tables: \(missing.sorted().joined(separator: ","))")
        }
    }

    private func upgradeV1ToV2(beforeUpgradeCommit: (() throws -> Void)?) throws {
        let present = try queryTableNames()
        let missingV1 = UnifiedStorageSchemaV1.v1RequiredTables.subtracting(present)
        if !missingV1.isEmpty {
            throw UnifiedStorageError.repairRequired(
                "Cannot upgrade incomplete v1 schema; missing tables: \(missingV1.sorted().joined(separator: ","))"
            )
        }
        if present.contains("reading_position") {
            throw UnifiedStorageError.repairRequired("Unexpected reading_position table in v1 schema")
        }
        for ddl in UnifiedStorageSchemaV1.v2UpgradeDdlStatements {
            try exec(ddl)
        }
        try exec("PRAGMA user_version = \(UnifiedStorageSchemaV1.schemaVersion);")
        try beforeUpgradeCommit?()
    }

    private func prepare(_ sql: String) throws -> OpaquePointer {
        guard let db else { throw UnifiedStorageError.repairRequired("Database closed") }
        var stmt: OpaquePointer?
        let rc = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
        guard rc == SQLITE_OK, let stmt else {
            throw lastError(code: rc)
        }
        return stmt
    }

    private func bind(_ args: [UnifiedSqlValue], to stmt: OpaquePointer) throws {
        for (idx, value) in args.enumerated() {
            let bindIdx = Int32(idx + 1)
            let rc: Int32
            switch value {
            case .null:
                rc = sqlite3_bind_null(stmt, bindIdx)
            case .integer(let v):
                rc = sqlite3_bind_int64(stmt, bindIdx, v)
            case .text(let s):
                rc = sqlite3_bind_text(stmt, bindIdx, s, Int32(s.utf8.count), sqliteTransient)
            case .blob(let data):
                rc = data.withUnsafeBytes { raw in
                    sqlite3_bind_blob(stmt, bindIdx, raw.baseAddress, Int32(raw.count), sqliteTransient)
                }
            }
            if rc != SQLITE_OK {
                throw lastError(code: rc)
            }
        }
    }

    private func lastError(code: Int32) -> UnifiedStorageError {
        let msg = db.map { String(cString: sqlite3_errmsg($0)) } ?? "SQLite error \(code)"
        if code == SQLITE_CORRUPT || code == SQLITE_NOTADB {
            return .repairRequired(msg)
        }
        return .sqliteFailure(code, msg)
    }
}

extension UnifiedSqliteDatabase {
    func query(_ sql: String, _ args: [UnifiedSqlValue] = [], row: (OpaquePointer) throws -> Void) throws {
        let stmt = try prepare(sql)
        defer { sqlite3_finalize(stmt) }
        try bind(args, to: stmt)
        while true {
            let rc = sqlite3_step(stmt)
            if rc == SQLITE_DONE { return }
            guard rc == SQLITE_ROW else { throw lastError(code: rc) }
            try row(stmt)
        }
    }
}
