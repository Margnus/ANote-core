import SQLite3
import Foundation
import NoteCanvasPrototype

enum LocalReadFailure: Error {
    case invalidFormat, unsupportedContent, characterCapacity, byteCapacity, invalidUTF8, wrongDocument, invalidLocalIdentity, ioFailure
    init(_ reason: PreviewReadFailure) {
        switch reason {
        case .characterCapacity: self = .characterCapacity
        case .unsupportedPreviewContent: self = .unsupportedContent
        case .invalidOrUnsupportedFormat: self = .invalidFormat
        default: preconditionFailure("Unknown content refusal")
        }
    }
    var message: String {
        switch self {
        case .invalidFormat: return "笔记格式无效或版本不支持，原文件已保留"
        case .unsupportedContent: return "当前预览不支持此笔记内容，原文件已保留"
        case .characterCapacity: return "笔记内容超过预览容量，原文件已保留"
        case .byteCapacity: return "笔记文件超过预览读取容量，原文件已保留"
        case .invalidUTF8: return "笔记文本编码无效，原文件已保留"
        case .wrongDocument: return "笔记身份与文件不一致，原文件已保留"
        case .invalidLocalIdentity: return "笔记身份不适用于本机文件，原文件已保留"
        case .ioFailure: return "笔记文件读取失败，请检查文件后重试"
        }
    }
}
enum LocalRecoveryRead { case opened(PagedPreviewSnapshot), refused(LocalReadFailure) }

enum CatalogCapacityRefusal: Error { case tooManyRows }

private enum TextReadRefusal: Error { case byteCapacity, invalidUTF8 }

private struct BoundedUTF8Input {
    private static let chunkByteLimit = 8192
    private let handle: FileHandle
    private var remaining: Int
    private var carry = Data()
    private var first = true

    init(handle: FileHandle, maxBytes: Int) throws {
        guard maxBytes >= 0, try handle.seekToEnd() <= UInt64(maxBytes) else { throw TextReadRefusal.byteCapacity }
        try handle.seek(toOffset: 0)
        self.handle = handle
        remaining = maxBytes
    }

    private mutating func readBytes() throws -> Data? {
        // Read one extra byte at the limit to distinguish true EOF from a growing file.
        let limit = min(Self.chunkByteLimit - carry.count - 1, remaining) + 1
        guard let bytes = try handle.read(upToCount: limit), !bytes.isEmpty else { return nil }
        guard bytes.count <= remaining else { throw TextReadRefusal.byteCapacity }
        remaining -= bytes.count
        return bytes
    }

    private func completePrefixLength(_ bytes: Data) -> Int {
        var last = bytes.count - 1
        // A valid scalar can leave at most three bytes at the end of this chunk.
        while last >= max(0, bytes.count - 3), bytes[last] & 0xc0 == 0x80 { last -= 1 }
        guard last >= max(0, bytes.count - 3) else { return bytes.count }
        let width: Int
        switch bytes[last] {
        case 0xc2...0xdf: width = 2
        case 0xe0...0xef: width = 3
        case 0xf0...0xf4: width = 4
        default: return bytes.count
        }
        return bytes.count - last < width ? last : bytes.count
    }

    mutating func next() throws -> String? {
        while let chunk = try readBytes() {
            let bytes: Data
            if carry.isEmpty { bytes = chunk }
            else { carry.append(chunk); bytes = carry }
            let end = completePrefixLength(bytes)
            carry = Data(bytes.suffix(from: end))
            guard end > 0 else { continue }
            let prefix = bytes.prefix(end)
            // Decode with the deployment-compatible stdlib API, then reject any repair.
            // A malformed byte sequence cannot round-trip through replacement scalars.
            var text = String(decoding: prefix, as: UTF8.self)
            guard text.utf8.elementsEqual(prefix) else {
                // Before streaming, byte capacity and filesystem failures took precedence over malformed UTF-8.
                while try readBytes() != nil {}
                throw TextReadRefusal.invalidUTF8
            }
            defer { first = false }
            // Only one BOM at the beginning of the file is a transport signature.
            // Interior/chunk-leading BOMs are canonical content, preserved exactly once.
            if first, text.hasPrefix("\u{feff}") { text.removeFirst() }
            if !text.isEmpty { return text }
        }
        guard carry.isEmpty else { throw TextReadRefusal.invalidUTF8 }
        return nil
    }
}

// Preview text IO only. No UIKit, mutable owner collections or production storage schema.
enum PreviewWriteBoundary: String { case beforeEncoding, afterEncoding, beforeAtomicWrite, afterAtomicWrite }

enum PreviewFileIO {
    // Local filename policy only; canonical document IDs may contain other Unicode scalars.
    // Check every byte explicitly: regex end-anchor behaviour differs across Foundation targets.
    static func isLocalDocumentId(_ id: String) -> Bool {
        (1...128).contains(id.utf16.count) && id.utf8.allSatisfy {
            $0 == 45 || (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
        }
    }
    static let maxReadBytes = Int(PagedPreviewCodec.shared.maximumUtf8ByteCount())
    static func readUTF8(_ url: URL, maxBytes: Int = maxReadBytes) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var input = try BoundedUTF8Input(handle: handle, maxBytes: maxBytes)
        var text = ""
        while let chunk = try input.next() { text.append(chunk) }
        return text
    }
    private static func readPreview(_ url: URL, allowRecovery: Bool) throws -> PreviewRecoveryRead {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var input = try BoundedUTF8Input(handle: handle, maxBytes: maxReadBytes)
        var transportError: Error?
        // The parser invokes this synchronously. Return transport errors outside its format result.
        let result = ApplePreviewTextCodec.shared.read(allowRecovery: allowRecovery) {
            do { return try input.next() }
            catch { transportError = error; return nil }
        }
        if let transportError { throw transportError }
        return result
    }
    static func acceptRecovery(_ snapshot: PagedPreviewSnapshot, documentId: String) -> LocalRecoveryRead {
        let content = PreviewDocumentReader.shared.accept(root: snapshot.root)
        if let reason = content.failure {
            return .refused(LocalReadFailure(reason))
        }
        guard snapshot.documentId == documentId else { return .refused(.wrongDocument) }
        return .opened(snapshot)
    }
    static func readRecovery(_ url: URL, documentId: String, beforeRead: () throws -> Void) throws -> LocalRecoveryRead {
        do {
            try beforeRead()
            let reading = try readPreview(url, allowRecovery: true)
            guard let snapshot = reading.snapshot else {
                guard let reason = reading.failure else { preconditionFailure("Reader returned neither snapshot nor failure") }
                return .refused(LocalReadFailure(reason))
            }
            guard snapshot.documentId == documentId else { return .refused(.wrongDocument) }
            return .opened(snapshot)
        } catch TextReadRefusal.byteCapacity { return .refused(.byteCapacity) }
          catch TextReadRefusal.invalidUTF8 { return .refused(.invalidUTF8) }
          catch let error as NSError where error.domain == NSCocoaErrorDomain || error.domain == NSPOSIXErrorDomain {
            return .refused(.ioFailure)
        }
    }
    static func readImport(_ url: URL) throws -> Result<DocumentRoot, LocalReadFailure> {
        do {
            let reading = try readPreview(url, allowRecovery: false)
            if let root = reading.snapshot?.root { return .success(root) }
            guard let reason = reading.failure else { preconditionFailure("Reader returned neither root nor failure") }
            return .failure(LocalReadFailure(reason))
        } catch TextReadRefusal.byteCapacity { return .failure(.byteCapacity) }
          catch TextReadRefusal.invalidUTF8 { return .failure(.invalidUTF8) }
          catch let error as NSError where error.domain == NSCocoaErrorDomain || error.domain == NSPOSIXErrorDomain {
            return .failure(.ioFailure)
        }
    }
    static func readHeaderUTF8(_ url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var data = Data(), newlines = 0
        while let chunk = try handle.read(upToCount: 256), !chunk.isEmpty {
            for byte in chunk {
                guard data.count < 4096 else { throw CocoaError(.fileReadTooLarge) }
                data.append(byte)
                if byte == 10 { newlines += 1 }
                if newlines == 2 {
                    guard let text = String(data: data, encoding: .utf8) else { throw CocoaError(.fileReadCorruptFile) }
                    return text
                }
            }
        }
        throw CocoaError(.fileReadCorruptFile)
    }
    static func writeSnapshot(_ snapshot: any PreviewSaveSnapshot, to url: URL,
                              observeBoundary: (PreviewWriteBoundary) -> Void) throws {
        observeBoundary(.beforeEncoding)
        let text = try snapshot.encode()
        observeBoundary(.afterEncoding)
        try writeUTF8(text, to: url, observeBoundary: observeBoundary)
    }

    static func writeUTF8(_ text: String, to url: URL, observeBoundary: (PreviewWriteBoundary) -> Void = { _ in }) throws {
        guard text.utf16.count <= Int(PagedPreviewCodec.shared.maximumCharacterCount()) else { throw CocoaError(.fileWriteOutOfSpace) }
        let bytes = Data(text.utf8)
        guard bytes.count <= maxReadBytes else { throw CocoaError(.fileWriteOutOfSpace) }
        observeBoundary(.beforeAtomicWrite)
        try bytes.write(to: url, options: .atomic)
        observeBoundary(.afterAtomicWrite)
    }
    static func catalog(_ directory: URL) throws -> [URL] {
        var enumerationError: Error?
        guard let iterator = FileManager.default.enumerator(at: directory, includingPropertiesForKeys: [.contentModificationDateKey, .isRegularFileKey],
            options: [.skipsSubdirectoryDescendants], errorHandler: { _, error in enumerationError = error; return false }) else { throw CocoaError(.fileReadUnknown) }
        var urls: [URL] = []
        // Enumerator errors must surface rather than falsely report an empty catalog.
        guard try directory.resourceValues(forKeys: [.isDirectoryKey]).isDirectory == true else { throw CocoaError(.fileReadNoSuchFile) }
        for case let url as URL in iterator where url.pathExtension == "ncp" {
            let id = url.deletingPathExtension().lastPathComponent
            guard isLocalDocumentId(id),
                  try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else { continue }
            guard urls.count < Int(PreviewCatalogBudget.shared.maxDiskRows) else { throw CatalogCapacityRefusal.tooManyRows }
            urls.append(url)
        }
        if let error = enumerationError { throw error }
        return urls
    }
}

// Confined to the model's serial storage worker. A failed open never marks a
// directory migrated. Every retry rechecks both generations inside the lock.
final class PreviewStore {
    typealias Schema = UnifiedStorageSchemaV1
    let db: UnifiedSqliteDatabase
    private let directory: URL
    private var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    private let invalid = CocoaError(.fileReadCorruptFile)

    init(_ directory: URL) throws {
        self.directory = directory
        db = try UnifiedSqliteDatabase(url: directory.appendingPathComponent(Schema.databaseFileName))
        try db.openAndInitialize()
        try db.exec("INSERT OR IGNORE INTO workspace VALUES('local','local',NULL,0)")
    }

    private func text(_ row: OpaquePointer, _ column: Int32) throws -> String {
        guard let bytes = sqlite3_column_text(row, column),
              let value = String(bytes: UnsafeBufferPointer(start: bytes, count: Int(sqlite3_column_bytes(row, column))), encoding: .utf8)
        else { throw invalid }
        return value
    }

    func catalog() throws -> [LocalNote] {
        var rows: [LocalNote] = []
        var ids = Set<String>()
        let limit = Int(PreviewCatalogBudget.shared.maxDiskRows)
        try db.query("""
            SELECT id,title,modified_at,deleted_at,revision FROM document
            WHERE workspace_id='local' AND kind='paged' LIMIT \(limit + 1)
            """) { row in
            guard rows.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
            let id = try text(row, 0)
            guard PreviewFileIO.isLocalDocumentId(id) else { throw invalid }
            ids.insert(id)
            rows.append(LocalNote(id: id, title: try text(row, 1),
                date: Date(timeIntervalSince1970: Double(sqlite3_column_int64(row, 2)) / 1000),
                trashed: sqlite3_column_type(row, 3) != SQLITE_NULL, version: sqlite3_column_int64(row, 4)))
        }
        for url in try PreviewFileIO.catalog(directory) {
            let id = url.deletingPathExtension().lastPathComponent
            guard !ids.contains(id) else { continue }
            guard rows.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
            let header = try? PreviewRecoveryCodec.shared.header(text: PreviewFileIO.readHeaderUTF8(url))
            let title = header.flatMap { $0.documentId == id ? $0.title : nil } ?? "待恢复的笔记"
            let date = try url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
            rows.append(LocalNote(id: id, title: title, date: date ?? .distantPast))
        }
        return rows
    }

    struct Generation {
        let data: Data
        let revision: Int64
        let deleted: Bool
    }

    // Caller holds a transaction covering the descriptor and all segments.
    func generation(_ id: String, backup: Bool = false, pdfManifest: String? = nil) throws -> Generation? {
        let kind = pdfManifest == nil ? "paged" : "pdf"
        let head = backup
            ? "SELECT head_descriptor,revision,NULL,manifest_digest FROM document_backup WHERE document_id=? AND origin='app'"
            : "SELECT head_descriptor,revision,deleted_at,manifest_digest FROM document WHERE id=? AND kind='\(kind)' AND format_version=1"
        var result: Generation?
        try db.query(head + " AND workspace_id='local'", [.text(id)]) { row in
            guard sqlite3_column_bytes(row, 0) == 48, let pointer = sqlite3_column_blob(row, 0),
                  try text(row, 3) == (pdfManifest ?? Schema.emptySha256Hex) else { throw invalid }
            let descriptor = Data(bytes: pointer, count: 48)
            var data = Data()
            let table = backup ? "backup_segment WHERE origin='app' AND" : "checkpoint_segment WHERE"
            try db.query("SELECT ordinal,payload FROM \(table) document_id=? ORDER BY ordinal", [.text(id)]) { part in
                let count = Int(sqlite3_column_bytes(part, 1))
                guard data.count % Schema.chunkBytes == 0,
                      sqlite3_column_int64(part, 0) == Int64(data.count / Schema.chunkBytes),
                      (1...Schema.chunkBytes).contains(count), data.count + count <= Schema.maxBodyBytes,
                      let bytes = sqlite3_column_blob(part, 1) else { throw invalid }
                data.append(bytes.assumingMemoryBound(to: UInt8.self), count: count)
            }
            guard try UnifiedSqliteDatabase.encodeDescriptor(body: data).descriptor == descriptor else { throw invalid }
            result = Generation(data: data, revision: sqlite3_column_int64(row, 1), deleted: sqlite3_column_type(row, 2) != SQLITE_NULL)
        }
        return result
    }

    private func decode(_ data: Data, id: String) throws -> LocalRecoveryRead {
        guard let string = String(data: data, encoding: .utf8) else { return .refused(.invalidUTF8) }
        let read = PreviewRecoveryCodec.shared.read(text: string)
        guard let snapshot = read.snapshot else { return .refused(read.failure.map(LocalReadFailure.init) ?? .invalidFormat) }
        return PreviewFileIO.acceptRecovery(snapshot, documentId: id)
    }

    private func record(_ id: String, _ revision: Int64, _ digest: String, _ kind: String,
                        manifest: String = Schema.emptySha256Hex, opID: String = UUID().uuidString) throws {
        _ = try db.executeUpdate("""
            INSERT INTO operation VALUES(?,'local',?,?,?,?,?,?,'committed','{}',?)
            """, args: [.text(opID), .text(id), .integer(revision - 1), .integer(revision),
                        .text(digest), .text(manifest), .text(kind), .integer(now)])
    }

    func put(_ id: String, title: String, body: Data, old: Generation?, origin: String, kind: String,
             pdfManifest: String? = nil, opID: String = UUID().uuidString) throws {
        let manifest = pdfManifest ?? Schema.emptySha256Hex
        let encoded = try UnifiedSqliteDatabase.encodeDescriptor(body: body)
        let key = [UnifiedSqlValue.text(id)]
        let revision: Int64
        if let old {
            guard !old.deleted, old.revision < Int64.max else { throw invalid }
            // Never rotate a damaged previous generation out of the repair window.
            if kind == "save" { _ = try generation(id, backup: true, pdfManifest: pdfManifest) }
            if old.data == body && kind == "save" { return }
            revision = old.revision + 1
            _ = try db.executeUpdate("DELETE FROM backup_segment WHERE document_id=? AND origin='app'", args: key)
            _ = try db.executeUpdate("""
                INSERT OR REPLACE INTO document_backup
                SELECT id,workspace_id,title,revision,modified_at,head_descriptor,manifest_digest,?,'app' FROM document WHERE id=?
                """, args: [.integer(now)] + key)
            _ = try db.executeUpdate("""
                INSERT INTO backup_segment SELECT document_id,'app',ordinal,payload FROM checkpoint_segment WHERE document_id=?
                """, args: key)
            _ = try db.executeUpdate("DELETE FROM checkpoint_segment WHERE document_id=?", args: key)
            _ = try db.executeUpdate("UPDATE document SET title=?,revision=?,modified_at=?,head_descriptor=? WHERE id=?",
                args: [.text(title), .integer(revision), .integer(now), .blob(encoded.descriptor)] + key)
        } else {
            revision = 0
            _ = try db.executeUpdate("""
                INSERT INTO document(id,workspace_id,kind,title,revision,format_version,head_descriptor,manifest_digest,origin,created_at,modified_at)
                VALUES(?,'local',?,?,0,1,?,?,?,?,?)
                """, args: [.text(id), .text(pdfManifest == nil ? "paged" : "pdf"), .text(title), .blob(encoded.descriptor), .text(manifest), .text(origin), .integer(now), .integer(now)])
        }
        for offset in stride(from: 0, to: body.count, by: Schema.chunkBytes) {
            let chunk = body.subdata(in: offset..<min(body.count, offset + Schema.chunkBytes))
            _ = try db.executeUpdate("INSERT INTO checkpoint_segment VALUES(?,?,?)",
                args: [.text(id), .integer(Int64(offset / Schema.chunkBytes)), .blob(chunk)])
        }
        try record(id, revision, encoded.sha256Hex, kind, manifest: manifest, opID: opID)
    }

    // fileExists also returns false for access failures. Only ENOENT means absent.
    private func exists(_ url: URL) throws -> Bool {
        do { _ = try FileManager.default.attributesOfItem(atPath: url.path); return true }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return false }
    }

    private func migrate(_ id: String) throws -> LocalRecoveryRead {
        let file = directory.appendingPathComponent(id + ".ncp")
        let backup = file.appendingPathExtension("bak")
        for url in [backup, file] {
            if url == backup, try !exists(url) { continue }
            let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true else { throw invalid }
            guard let size = values.fileSize, size <= PreviewFileIO.maxReadBytes else { return .refused(.byteCapacity) }
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            var source = Data()
            while let part = try handle.read(upToCount: min(Schema.chunkBytes, size - source.count + 1)), !part.isEmpty {
                guard source.count + part.count <= size else { throw invalid }
                source.append(part)
            }
            guard source.count == size else { throw invalid }
            let body = source.starts(with: [0xef,0xbb,0xbf]) ? Data(source.dropFirst(3)) : source
            let reading = try decode(body, id: id)
            guard case .opened(let snapshot) = reading else {
                if url == backup { throw invalid }
                return reading
            }
            let digest = UnifiedSqliteDatabase.sha256Hex(source)
            let version = body.starts(with: "NCPREVIEW\t1".utf8) ? "ncp_v1" : "ncp_v2"
            try put(id, title: snapshot.title, body: body, old: try generation(id), origin: "legacy_ncp", kind: "migrate_legacy")
            _ = try db.executeUpdate("""
                INSERT INTO legacy_source_archive VALUES(?,'local',?,?,?,?,'migrated','{}',?)
                """, args: [.text(url.lastPathComponent), .text(id), .text(version), .text(digest), .integer(Int64(size)), .integer(now)])
            if url == file { return reading }
        }
        throw invalid
    }

    func open(_ id: String) throws -> LocalRecoveryRead {
        do {
            return try db.inImmediateTransaction {
                if let current = try generation(id) {
                    guard !current.deleted else { throw invalid }
                    return try decode(current.data, id: id)
                }
                let read = try migrate(id)
                if case .refused(let failure) = read { throw failure }
                return read
            }
        } catch let failure as LocalReadFailure { return .refused(failure) }
    }

    func save(_ id: String, title: String, body: Data, importing: Bool = false) throws {
        try db.inImmediateTransaction {
            var current = try generation(id)
            guard PreviewFileIO.isLocalDocumentId(id), !importing || current == nil else { throw invalid }
            let legacy = directory.appendingPathComponent(id + ".ncp")
            if current == nil, try exists(legacy) || exists(legacy.appendingPathExtension("bak")) {
                guard !importing, case .opened = try migrate(id) else { throw invalid }
                current = try generation(id)
            }
            try put(id, title: title, body: body, old: current, origin: importing ? "backup_import" : "app", kind: "save")
        }
    }

    enum Action { case trash, recover, previous }
    func perform(_ action: Action, note: LocalNote) throws {
        try db.inImmediateTransaction {
            let id = note.id
            guard let current = try generation(id), current.revision == note.version,
                  current.deleted == (action == .recover), current.revision < Int64.max else { throw invalid }
            if action == .previous {
                guard let older = try generation(id, backup: true),
                      case .opened(let snapshot) = try decode(older.data, id: id) else { throw invalid }
                try put(id, title: snapshot.title, body: older.data, old: current, origin: "app", kind: "restore_backup")
            } else {
                _ = try db.executeUpdate("UPDATE document SET deleted_at=?,revision=revision+1,modified_at=? WHERE id=?",
                    args: [action == .trash ? .integer(now) : .null, .integer(now), .text(id)])
                try record(id, current.revision + 1, UnifiedSqliteDatabase.sha256Hex(current.data), action == .trash ? "trash" : "restore_trash")
            }
        }
    }

    enum ReadingPositionReadResult: Equatable {
        case missing
        case valid(String)
        case corrupt
    }

    enum ReadingPositionWriteOutcome: Equatable {
        case saved
        case replayed
        case rejectedInvalidOrStale
        case rejectedCorruptExisting
    }

    struct ReadingPositionWriteResult: Equatable {
        let outcome: ReadingPositionWriteOutcome
        let storedRecord: String?
    }

    private func queryReadingPositionRecord(workspaceId: String, documentId: String) throws -> String? {
        var found: String?
        var invalidRow = false
        try db.query(
            "SELECT record_text FROM reading_position WHERE workspace_id = ? AND document_id = ?",
            [.text(workspaceId), .text(documentId)]
        ) { row in
            guard sqlite3_column_type(row, 0) == SQLITE_TEXT,
                  let bytes = sqlite3_column_text(row, 0),
                  let value = String(bytes: UnsafeBufferPointer(start: bytes, count: Int(sqlite3_column_bytes(row, 0))), encoding: .utf8)
            else {
                invalidRow = true
                return
            }
            found = value
        }
        if invalidRow { throw invalid }
        return found
    }

    func loadReadingPosition(_ id: String, workspaceId: String = "local") throws -> ReadingPositionReadResult {
        precondition(!workspaceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        precondition(!id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && id.count <= Schema.maxDocumentIdLength)
        return try db.inImmediateTransaction {
            guard let raw = try queryReadingPositionRecord(workspaceId: workspaceId, documentId: id) else {
                return .missing
            }
            if PreviewReadingPosition.shared.accepts(space: workspaceId, document: id, current: raw, proposed: raw) {
                return .valid(raw)
            }
            return .corrupt
        }
    }

    func saveReadingPosition(
        _ id: String,
        proposedRecord: String,
        workspaceId: String = "local",
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> ReadingPositionWriteResult {
        precondition(!workspaceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        precondition(!id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && id.count <= Schema.maxDocumentIdLength)
        return try db.inImmediateTransaction {
            let current = try queryReadingPositionRecord(workspaceId: workspaceId, documentId: id)
            if let current,
               !PreviewReadingPosition.shared.accepts(space: workspaceId, document: id, current: current, proposed: current) {
                return ReadingPositionWriteResult(outcome: .rejectedCorruptExisting, storedRecord: nil)
            }
            guard PreviewReadingPosition.shared.accepts(space: workspaceId, document: id, current: current, proposed: proposedRecord) else {
                return ReadingPositionWriteResult(outcome: .rejectedInvalidOrStale, storedRecord: current)
            }
            if current == proposedRecord {
                return ReadingPositionWriteResult(outcome: .replayed, storedRecord: current)
            }
            let timestamp = max(Int64(0), now)
            if current == nil {
                _ = try db.executeUpdate(
                    "INSERT INTO reading_position (workspace_id, document_id, record_text, updated_at) VALUES (?, ?, ?, ?)",
                    args: [.text(workspaceId), .text(id), .text(proposedRecord), .integer(timestamp)]
                )
            } else {
                _ = try db.executeUpdate(
                    "UPDATE reading_position SET record_text = ?, updated_at = ? WHERE workspace_id = ? AND document_id = ?",
                    args: [.text(proposedRecord), .integer(timestamp), .text(workspaceId), .text(id)]
                )
            }
            try beforeCommit?()
            return ReadingPositionWriteResult(outcome: .saved, storedRecord: proposedRecord)
        }
    }
}
