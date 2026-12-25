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

enum CatalogQueryRefusal: Error, Equatable { case invalidQuery }

struct LocalFolder: Identifiable, Equatable {
    let id: String
    let workspaceId: String
    let parentId: String?
    let name: String
    let depth: Int
    let createdAt: Int64
    let modifiedAt: Int64
    let deletedAt: Int64?
}

enum LibrarySortOrder: Equatable {
    case updatedDesc
    case titleAsc
}

enum LibraryFolderFilter: Equatable {
    case any
    case rootOnly
    case inFolder(String)

    var folderId: String? {
        if case .inFolder(let id) = self { return id }
        return nil
    }
}

enum LocalLibraryOrgFailure: Equatable, Error {
    case invalidId
    case invalidName
    case idExists
    case notFound
    case workspaceMismatch
    case parentNotFound
    case cycle
    case depthLimit
    case notEmpty
    case trashedTarget
    case notTrashed
    case notGroupRoot
    case groupedNote
    case capacity
    case corruptGraph

    var message: String {
        switch self {
        case .invalidId: return "标识无效，请重试"
        case .invalidName: return "目录名称不能为空且不能超过 120 个字符"
        case .idExists: return "目录标识已存在，请重试"
        case .notFound: return "目标目录或笔记不存在"
        case .workspaceMismatch: return "无法跨工作区操作"
        case .parentNotFound: return "目标上级目录不存在"
        case .cycle: return "不能将目录移动到自身或其子目录内"
        case .depthLimit: return "目录层级最多支持 5 级"
        case .notEmpty: return "仅支持删除空目录（请先移出子目录与全部笔记，含回收站）"
        case .trashedTarget: return "目标已移入回收站，请先恢复后再操作"
        case .notTrashed: return "目标目录不在回收站中"
        case .notGroupRoot: return "请从最外层已回收目录整体恢复"
        case .groupedNote: return "该笔记随所属目录一起在回收站中，请整体恢复目录"
        case .capacity: return "目录数量已达上限"
        case .corruptGraph: return "目录结构异常，已拒绝写入以保护数据"
        }
    }
}

struct LocalTrashedFolderGroup: Identifiable, Equatable {
    var id: String { rootFolder.id }
    let rootFolder: LocalFolder
    let folders: [LocalFolder]
    let documentIds: [String]
    let deletedAt: Int64
}

enum LocalFolderTreeTrashResult: Equatable {
    case trashed(LocalTrashedFolderGroup)
    case restored(rootFolder: LocalFolder, restoredFolderIds: [String], restoredDocumentIds: [String], fellBackToRoot: Bool)
    case rejected(LocalLibraryOrgFailure)
}

struct LocalTrashPurgeDocumentItem: Identifiable, Equatable {
    let id: String
    let title: String
    let kind: String
    let folderId: String?
    let revision: Int64
    let deletedAt: Int64
}

struct LocalTrashPurgeSnapshot: Equatable {
    let workspaceId: String
    let snapshotToken: String
    let folderGroups: [LocalTrashedFolderGroup]
    let trashedFolders: [LocalFolder]
    let trashedDocuments: [LocalTrashPurgeDocumentItem]
    let pagedNoteCount: Int
    let pdfDocumentCount: Int
    let emptyFolderGroupCount: Int

    var folderCount: Int { trashedFolders.count }
    var folderGroupCount: Int { folderGroups.count }
    var documentCount: Int { trashedDocuments.count }
    var isEmpty: Bool { trashedFolders.isEmpty && trashedDocuments.isEmpty }
}

enum LocalTrashPurgeFailure: Equatable {
    case invalidId
    case emptyTrash
    case staleSnapshot
    case blockedByActiveReader

    var message: String {
        switch self {
        case .invalidId: return "清空请求校验无效，请刷新后重试"
        case .emptyTrash: return "回收站已为空，无需清空"
        case .staleSnapshot: return "回收站内容已变化，请重新查看影响范围后再确认清空"
        case .blockedByActiveReader: return "有回收资源正在被读取或任务占用，暂不能清空，请稍后重试"
        }
    }
}

enum LocalTrashPurgeResult: Equatable {
    case purged(
        snapshotToken: String,
        purgedFolderIds: [String],
        purgedDocumentIds: [String],
        purgedFolderGroupCount: Int,
        purgedPagedNoteCount: Int,
        purgedPdfDocumentCount: Int
    )
    case rejected(LocalTrashPurgeFailure)
}

enum LocalTrashActionFailure: Error, Equatable {
    case groupedNote
}

enum LocalFolderMutationResult: Equatable {
    case committed(LocalFolder)
    case deleted(String)
    case rejected(LocalLibraryOrgFailure)
}

enum LocalDocumentMetadataMutationResult: Equatable {
    case committed(LocalNote)
    case rejected(LocalLibraryOrgFailure)
}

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

    static let maxFolderDepth = 5
    static let maxFolders = 10_000
    static let maxFolderNameLength = 120
    static let maxSearchQueryLength = 120
    static let invalidSearchQueryMessage = "搜索词无效或过长（最多 120 个字符）"
    static let defaultWorkspaceId = "local"

    static func isValidSearchQuery(_ raw: String) -> Bool {
        raw.utf16.count <= maxSearchQueryLength
    }

    // Locale-independent ASCII case folding; Chinese and all other Unicode scalars stay exact.
    static func foldAsciiLowercase(_ value: String) -> String {
        var bytes: [UInt8] = []
        bytes.reserveCapacity(value.utf8.count)
        for byte in value.utf8 {
            if byte >= 65 && byte <= 90 {
                bytes.append(byte + 32)
            } else {
                bytes.append(byte)
            }
        }
        return String(decoding: bytes, as: UTF8.self)
    }

    static func normalizedSearchNeedle(_ rawQuery: String) -> String? {
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return foldAsciiLowercase(trimmed)
    }

    static func matchesTitleQuery(_ title: String, needle: String?) -> Bool {
        guard let needle else { return true }
        return foldAsciiLowercase(title).contains(needle)
    }

    private func text(_ row: OpaquePointer, _ column: Int32) throws -> String {
        guard let bytes = sqlite3_column_text(row, column),
              let value = String(bytes: UnsafeBufferPointer(start: bytes, count: Int(sqlite3_column_bytes(row, column))), encoding: .utf8)
        else { throw invalid }
        return value
    }

    private func optionalText(_ row: OpaquePointer, _ column: Int32) throws -> String? {
        if sqlite3_column_type(row, column) == SQLITE_NULL { return nil }
        return try text(row, column)
    }

    private func isValidOrgId(_ id: String) -> Bool {
        !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            id.utf16.count <= Schema.maxDocumentIdLength
    }

    private func isValidFolderName(_ name: String) -> Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            name.utf16.count <= Self.maxFolderNameLength
    }

    private func nextMonotonicTimestamp(previous: Int64) -> Int64 {
        let candidate = max(Int64(0), now)
        if candidate > previous { return candidate }
        return previous < Int64.max ? previous + 1 : previous
    }

    private func readFolderRow(_ row: OpaquePointer) throws -> LocalFolder {
        LocalFolder(
            id: try text(row, 0),
            workspaceId: try text(row, 1),
            parentId: try optionalText(row, 2),
            name: try text(row, 3),
            depth: Int(sqlite3_column_int64(row, 4)),
            createdAt: sqlite3_column_int64(row, 5),
            modifiedAt: sqlite3_column_int64(row, 6),
            deletedAt: sqlite3_column_type(row, 7) == SQLITE_NULL ? nil : sqlite3_column_int64(row, 7)
        )
    }

    private func queryFolderById(_ folderId: String) throws -> LocalFolder? {
        var found: LocalFolder?
        try db.query(
            "SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at FROM folder WHERE id=?",
            [.text(folderId)]
        ) { row in
            found = try readFolderRow(row)
        }
        return found
    }

    private func queryActiveWorkspaceFolders(workspaceId: String) throws -> [String: LocalFolder] {
        var out: [String: LocalFolder] = [:]
        try db.query(
            "SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at FROM folder WHERE workspace_id=? AND deleted_at IS NULL",
            [.text(workspaceId)]
        ) { row in
            let item = try readFolderRow(row)
            out[item.id] = item
        }
        return out
    }

    private func validateActiveFolderGraph(workspaceId: String, activeFolders: [String: LocalFolder]) -> Bool {
        for folder in activeFolders.values {
            if folder.workspaceId != workspaceId || folder.deletedAt != nil { return false }
            if !(1...Self.maxFolderDepth).contains(folder.depth) { return false }
            var visited: Set<String> = [folder.id]
            var current = folder
            var walkedDepth = 1
            while let parentId = current.parentId {
                if visited.contains(parentId) { return false }
                guard let parent = activeFolders[parentId] else { return false }
                if parent.workspaceId != workspaceId || parent.deletedAt != nil { return false }
                walkedDepth += 1
                if walkedDepth > Self.maxFolderDepth { return false }
                visited.insert(parentId)
                current = parent
            }
            if walkedDepth != folder.depth { return false }
        }
        return true
    }

    private struct DocumentMetaRow {
        let id: String
        let workspaceId: String
        let folderId: String?
        let title: String
        let revision: Int64
        let modifiedAt: Int64
        let deletedAt: Int64?
        let favorite: Bool

        func toLocalNote() -> LocalNote {
            LocalNote(
                id: id,
                title: title,
                date: Date(timeIntervalSince1970: Double(modifiedAt) / 1000.0),
                trashed: deletedAt != nil,
                version: revision,
                deletedAt: deletedAt.map { Date(timeIntervalSince1970: Double($0) / 1000.0) },
                folderId: folderId,
                favorite: favorite
            )
        }
    }

    private func queryDocumentMeta(_ documentId: String) throws -> DocumentMetaRow? {
        var found: DocumentMetaRow?
        try db.query(
            "SELECT id,workspace_id,folder_id,title,revision,modified_at,deleted_at,favorite FROM document WHERE id=?",
            [.text(documentId)]
        ) { row in
            found = DocumentMetaRow(
                id: try text(row, 0),
                workspaceId: try text(row, 1),
                folderId: try optionalText(row, 2),
                title: try text(row, 3),
                revision: sqlite3_column_int64(row, 4),
                modifiedAt: sqlite3_column_int64(row, 5),
                deletedAt: sqlite3_column_type(row, 6) == SQLITE_NULL ? nil : sqlite3_column_int64(row, 6),
                favorite: sqlite3_column_int64(row, 7) != 0
            )
        }
        return found
    }

    static func sortNotes(_ notes: [LocalNote], trashed: Bool, sort: LibrarySortOrder) -> [LocalNote] {
        notes.sorted { lhs, rhs in
            switch sort {
            case .updatedDesc:
                let lhsDate = trashed ? (lhs.deletedAt ?? lhs.date) : lhs.date
                let rhsDate = trashed ? (rhs.deletedAt ?? rhs.date) : rhs.date
                if lhsDate != rhsDate { return lhsDate > rhsDate }
                return lhs.id < rhs.id
            case .titleAsc:
                if lhs.title != rhs.title { return lhs.title < rhs.title }
                return lhs.id < rhs.id
            }
        }
    }

    func catalog(
        folderFilter: LibraryFolderFilter = .any,
        favoritesOnly: Bool = false,
        sort: LibrarySortOrder = .updatedDesc,
        query: String = ""
    ) throws -> [LocalNote] {
        guard Self.isValidSearchQuery(query) else { throw CatalogQueryRefusal.invalidQuery }
        let needle = Self.normalizedSearchNeedle(query)
        var activeRows: [LocalNote] = []
        var trashedRows: [LocalNote] = []
        var allStoredIds = Set<String>()
        let limit = Int(PreviewCatalogBudget.shared.maxDiskRows)

        try db.query("SELECT id FROM document WHERE workspace_id='local' AND kind='paged' LIMIT \(limit + 1)") { row in
            guard allStoredIds.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
            let id = try text(row, 0)
            guard PreviewFileIO.isLocalDocumentId(id) else { throw invalid }
            allStoredIds.insert(id)
        }

        var activeArgs: [UnifiedSqlValue] = [.text(Self.defaultWorkspaceId)]
        let folderClause: String
        switch folderFilter {
        case .any:
            folderClause = ""
        case .rootOnly:
            folderClause = "AND folder_id IS NULL"
        case .inFolder(let folderId):
            activeArgs.append(.text(folderId))
            folderClause = "AND folder_id = ?"
        }
        let favoriteClause = favoritesOnly ? "AND favorite = 1" : ""
        let activeOrder = sort == .titleAsc ? "title ASC, id ASC" : "modified_at DESC, id ASC"
        activeArgs.append(.integer(Int64(limit + 1)))

        try db.query("""
            SELECT id,title,modified_at,deleted_at,revision,folder_id,favorite FROM document
            WHERE workspace_id=? AND kind='paged' AND deleted_at IS NULL \(folderClause) \(favoriteClause)
            ORDER BY \(activeOrder) LIMIT ?
            """, activeArgs) { row in
            let id = try text(row, 0)
            guard PreviewFileIO.isLocalDocumentId(id) else { throw invalid }
            let title = try text(row, 1)
            guard Self.matchesTitleQuery(title, needle: needle) else { return }
            guard activeRows.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
            activeRows.append(LocalNote(
                id: id,
                title: title,
                date: Date(timeIntervalSince1970: Double(sqlite3_column_int64(row, 2)) / 1000),
                trashed: false,
                version: sqlite3_column_int64(row, 4),
                deletedAt: nil,
                folderId: try optionalText(row, 5),
                favorite: sqlite3_column_int64(row, 6) != 0
            ))
        }

        // Active title search excludes trashed notes by default.
        if needle == nil {
            let trashOrder = sort == .titleAsc ? "title ASC, id ASC" : "deleted_at DESC, id ASC"
            try db.query("""
                SELECT id,title,modified_at,deleted_at,revision,folder_id,favorite FROM document
                WHERE workspace_id=? AND kind='paged' AND deleted_at IS NOT NULL
                ORDER BY \(trashOrder) LIMIT ?
                """, [.text(Self.defaultWorkspaceId), .integer(Int64(limit + 1))]) { row in
                guard activeRows.count + trashedRows.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
                let id = try text(row, 0)
                guard PreviewFileIO.isLocalDocumentId(id) else { throw invalid }
                let deletedMs = sqlite3_column_int64(row, 3)
                trashedRows.append(LocalNote(
                    id: id,
                    title: try text(row, 1),
                    date: Date(timeIntervalSince1970: Double(sqlite3_column_int64(row, 2)) / 1000),
                    trashed: true,
                    version: sqlite3_column_int64(row, 4),
                    deletedAt: Date(timeIntervalSince1970: Double(deletedMs) / 1000),
                    folderId: try optionalText(row, 5),
                    favorite: sqlite3_column_int64(row, 6) != 0
                ))
            }
        }

        let includeLegacy: Bool
        switch folderFilter {
        case .inFolder: includeLegacy = false
        case .any, .rootOnly: includeLegacy = !favoritesOnly
        }
        if includeLegacy {
            for url in try PreviewFileIO.catalog(directory) {
                let id = url.deletingPathExtension().lastPathComponent
                guard !allStoredIds.contains(id) else { continue }
                let header = try? PreviewRecoveryCodec.shared.header(text: PreviewFileIO.readHeaderUTF8(url))
                let title = header.flatMap { $0.documentId == id ? $0.title : nil } ?? "待恢复的笔记"
                guard Self.matchesTitleQuery(title, needle: needle) else { continue }
                guard activeRows.count + trashedRows.count < limit else { throw CatalogCapacityRefusal.tooManyRows }
                let date = try url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
                activeRows.append(LocalNote(id: id, title: title, date: date ?? .distantPast))
            }
        }
        return Self.sortNotes(activeRows, trashed: false, sort: sort) + Self.sortNotes(trashedRows, trashed: true, sort: sort)
    }

    func listFolders(
        workspaceId: String = defaultWorkspaceId,
        parentFilter: LibraryFolderFilter = .any,
        trashed: Bool = false,
        limit: Int = 200
    ) throws -> [LocalFolder] {
        precondition(limit > 0)
        let deletedFilter = trashed ? "deleted_at IS NOT NULL" : "deleted_at IS NULL"
        var args: [UnifiedSqlValue] = [.text(workspaceId)]
        let parentClause: String
        switch parentFilter {
        case .any:
            parentClause = ""
        case .rootOnly:
            parentClause = "AND parent_id IS NULL"
        case .inFolder(let folderId):
            args.append(.text(folderId))
            parentClause = "AND parent_id = ?"
        }
        args.append(.integer(Int64(limit)))
        var out: [LocalFolder] = []
        try db.query("""
            SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at
            FROM folder
            WHERE workspace_id=? AND \(deletedFilter) \(parentClause)
            ORDER BY depth ASC, name ASC, id ASC
            LIMIT ?
            """, args) { row in
            out.append(try readFolderRow(row))
        }
        return out
    }

    func createFolder(
        id: String,
        name: String,
        parentId: String? = nil,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        guard isValidFolderName(name) else { return .rejected(.invalidName) }
        if let parentId, !isValidOrgId(parentId) { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            if try queryFolderById(id) != nil {
                return .rejected(.idExists)
            }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            if active.count >= Self.maxFolders {
                return .rejected(.capacity)
            }
            let depth: Int
            if let parentId {
                guard let parent = try queryFolderById(parentId) else {
                    return .rejected(.parentNotFound)
                }
                if parent.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
                if parent.deletedAt != nil { return .rejected(.trashedTarget) }
                let nextDepth = parent.depth + 1
                if nextDepth > Self.maxFolderDepth { return .rejected(.depthLimit) }
                depth = nextDepth
            } else {
                depth = 1
            }
            let timestamp = max(Int64(0), now)
            _ = try db.executeUpdate("""
                INSERT INTO folder (id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at)
                VALUES (?,?,?,?,?,?,?,NULL)
                """, args: [
                    .text(id), .text(workspaceId), parentId.map(UnifiedSqlValue.text) ?? .null,
                    .text(name), .integer(Int64(depth)), .integer(timestamp), .integer(timestamp)
                ])
            try beforeCommit?()
            return .committed(LocalFolder(
                id: id, workspaceId: workspaceId, parentId: parentId, name: name,
                depth: depth, createdAt: timestamp, modifiedAt: timestamp, deletedAt: nil
            ))
        }
    }

    func renameFolder(
        id: String,
        name: String,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        guard isValidFolderName(name) else { return .rejected(.invalidName) }
        return try db.inImmediateTransaction {
            guard let current = try queryFolderById(id) else { return .rejected(.notFound) }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            if current.name == name { return .committed(current) }
            let modifiedAt = nextMonotonicTimestamp(previous: current.modifiedAt)
            _ = try db.executeUpdate(
                "UPDATE folder SET name=?, modified_at=? WHERE id=? AND workspace_id=?",
                args: [.text(name), .integer(modifiedAt), .text(id), .text(workspaceId)]
            )
            try beforeCommit?()
            return .committed(LocalFolder(
                id: current.id, workspaceId: current.workspaceId, parentId: current.parentId, name: name,
                depth: current.depth, createdAt: current.createdAt, modifiedAt: modifiedAt, deletedAt: nil
            ))
        }
    }

    func moveFolder(
        id: String,
        parentId newParentId: String?,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        if let newParentId, !isValidOrgId(newParentId) { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let current = try queryFolderById(id) else { return .rejected(.notFound) }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            if let newParentId {
                if newParentId == id { return .rejected(.cycle) }
                guard let newParent = try queryFolderById(newParentId) else { return .rejected(.parentNotFound) }
                if newParent.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
                if newParent.deletedAt != nil { return .rejected(.trashedTarget) }
                var ancestor: String? = newParentId
                while let currentAncestor = ancestor {
                    if currentAncestor == id { return .rejected(.cycle) }
                    ancestor = active[currentAncestor]?.parentId
                }
            }
            if current.parentId == newParentId { return .committed(current) }
            let newRootDepth: Int
            if let newParentId, let parent = active[newParentId] {
                newRootDepth = parent.depth + 1
            } else {
                newRootDepth = 1
            }
            var childrenByParent: [String?: [LocalFolder]] = [:]
            for folder in active.values {
                childrenByParent[folder.parentId, default: []].append(folder)
            }
            var descendants: [(String, Int)] = []
            var queue: [(String, Int)] = [(id, 0)]
            var head = 0
            var maxRelativeDepth = 0
            while head < queue.count {
                let (nodeId, relDepth) = queue[head]
                head += 1
                for child in childrenByParent[nodeId] ?? [] {
                    let childRel = relDepth + 1
                    if childRel > maxRelativeDepth { maxRelativeDepth = childRel }
                    descendants.append((child.id, childRel))
                    queue.append((child.id, childRel))
                }
            }
            if newRootDepth + maxRelativeDepth > Self.maxFolderDepth {
                return .rejected(.depthLimit)
            }
            let modifiedAt = nextMonotonicTimestamp(previous: current.modifiedAt)
            _ = try db.executeUpdate(
                "UPDATE folder SET parent_id=?, depth=?, modified_at=? WHERE id=? AND workspace_id=?",
                args: [
                    newParentId.map(UnifiedSqlValue.text) ?? .null,
                    .integer(Int64(newRootDepth)),
                    .integer(modifiedAt),
                    .text(id),
                    .text(workspaceId)
                ]
            )
            for (descendantId, relDepth) in descendants {
                _ = try db.executeUpdate(
                    "UPDATE folder SET depth=? WHERE id=? AND workspace_id=?",
                    args: [.integer(Int64(newRootDepth + relDepth)), .text(descendantId), .text(workspaceId)]
                )
            }
            try beforeCommit?()
            return .committed(LocalFolder(
                id: current.id, workspaceId: current.workspaceId, parentId: newParentId, name: current.name,
                depth: newRootDepth, createdAt: current.createdAt, modifiedAt: modifiedAt, deletedAt: nil
            ))
        }
    }

    func deleteEmptyFolder(
        id: String,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let current = try queryFolderById(id) else { return .rejected(.notFound) }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            var hasChildFolder = false
            try db.query("SELECT 1 FROM folder WHERE parent_id=? LIMIT 1", [.text(id)]) { _ in hasChildFolder = true }
            if hasChildFolder { return .rejected(.notEmpty) }
            var hasDocument = false
            try db.query("SELECT 1 FROM document WHERE folder_id=? LIMIT 1", [.text(id)]) { _ in hasDocument = true }
            if hasDocument { return .rejected(.notEmpty) }
            _ = try db.executeUpdate("DELETE FROM folder WHERE id=? AND workspace_id=?", args: [.text(id), .text(workspaceId)])
            try beforeCommit?()
            return .deleted(id)
        }
    }

    private func nextUniqueTrashTimestamp(workspaceId: String) throws -> Int64 {
        var maxExisting: Int64 = 0
        try db.query("""
            SELECT MAX(ts) FROM (
                SELECT MAX(deleted_at) AS ts FROM folder WHERE workspace_id=?
                UNION ALL
                SELECT MAX(deleted_at) AS ts FROM document WHERE workspace_id=?
            )
            """, [.text(workspaceId), .text(workspaceId)]) { row in
            if sqlite3_column_type(row, 0) != SQLITE_NULL {
                maxExisting = sqlite3_column_int64(row, 0)
            }
        }
        let candidate = max(Int64(0), now)
        if candidate > maxExisting { return candidate }
        return maxExisting < Int64.max ? maxExisting + 1 : maxExisting
    }

    private func queryWorkspaceFoldersByDeletedAt(workspaceId: String, deletedAt: Int64) throws -> [String: LocalFolder] {
        var out: [String: LocalFolder] = [:]
        try db.query("""
            SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at
            FROM folder
            WHERE workspace_id=? AND deleted_at=?
            ORDER BY depth ASC, name ASC, id ASC
            """, [.text(workspaceId), .integer(deletedAt)]) { row in
            let folder = try readFolderRow(row)
            out[folder.id] = folder
        }
        return out
    }

    func listTrashedFolderGroups(
        workspaceId: String = defaultWorkspaceId,
        limit: Int = 200
    ) throws -> [LocalTrashedFolderGroup] {
        precondition(limit > 0)
        var allTrashed: [LocalFolder] = []
        try db.query("""
            SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at
            FROM folder
            WHERE workspace_id=? AND deleted_at IS NOT NULL
            ORDER BY deleted_at DESC, depth ASC, name ASC, id ASC
            """, [.text(workspaceId)]) { row in
            allTrashed.append(try readFolderRow(row))
        }
        if allTrashed.isEmpty { return [] }
        let byDeletedAt = Dictionary(grouping: allTrashed) { $0.deletedAt ?? 0 }
        var groups: [LocalTrashedFolderGroup] = []
        for (deletedAt, bucketList) in byDeletedAt {
            let bucketMap = Dictionary(uniqueKeysWithValues: bucketList.map { ($0.id, $0) })
            let childrenByParent = Dictionary(grouping: bucketList, by: \.parentId)
            let roots = bucketList.filter { $0.parentId == nil || bucketMap[$0.parentId!] == nil }
            for root in roots {
                var subtree: [LocalFolder] = []
                var visited: Set<String> = [root.id]
                var queue: [LocalFolder] = [root]
                var head = 0
                while head < queue.count {
                    let node = queue[head]; head += 1
                    subtree.append(node)
                    for child in childrenByParent[node.id] ?? [] where visited.insert(child.id).inserted {
                        queue.append(child)
                    }
                }
                subtree.sort { lhs, rhs in
                    if lhs.depth != rhs.depth { return lhs.depth < rhs.depth }
                    if lhs.name != rhs.name { return lhs.name < rhs.name }
                    return lhs.id < rhs.id
                }
                let folderIds = Set(subtree.map(\.id))
                var docIds: [String] = []
                try db.query("""
                    SELECT id,folder_id FROM document
                    WHERE workspace_id=? AND deleted_at=? AND folder_id IS NOT NULL
                    ORDER BY id ASC
                    """, [.text(workspaceId), .integer(deletedAt)]) { row in
                    let fid = try text(row, 1)
                    if folderIds.contains(fid) {
                        docIds.append(try text(row, 0))
                    }
                }
                groups.append(LocalTrashedFolderGroup(rootFolder: root, folders: subtree, documentIds: docIds, deletedAt: deletedAt))
            }
        }
        groups.sort { lhs, rhs in
            if lhs.deletedAt != rhs.deletedAt { return lhs.deletedAt > rhs.deletedAt }
            return lhs.rootFolder.id < rhs.rootFolder.id
        }
        return groups.count > limit ? Array(groups.prefix(limit)) : groups
    }

    func trashFolderTree(
        id: String,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderTreeTrashResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let current = try queryFolderById(id) else { return .rejected(.notFound) }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            let childrenByParent = Dictionary(grouping: Array(active.values), by: \.parentId)
            var subtree: [LocalFolder] = []
            var queue: [LocalFolder] = [current]
            var head = 0
            while head < queue.count {
                let node = queue[head]; head += 1
                subtree.append(node)
                for child in childrenByParent[node.id] ?? [] {
                    queue.append(child)
                }
            }
            subtree.sort { lhs, rhs in
                if lhs.depth != rhs.depth { return lhs.depth < rhs.depth }
                if lhs.name != rhs.name { return lhs.name < rhs.name }
                return lhs.id < rhs.id
            }
            let subtreeIds = Set(subtree.map(\.id))
            let trashTimestamp = try nextUniqueTrashTimestamp(workspaceId: workspaceId)
            var activeDocIds: [String] = []
            try db.query("""
                SELECT id,folder_id FROM document
                WHERE workspace_id=? AND deleted_at IS NULL AND folder_id IS NOT NULL
                ORDER BY id ASC
                """, [.text(workspaceId)]) { row in
                if subtreeIds.contains(try text(row, 1)) {
                    activeDocIds.append(try text(row, 0))
                }
            }
            var updatedFolders: [LocalFolder] = []
            for folder in subtree {
                let modAt = nextMonotonicTimestamp(previous: max(folder.modifiedAt, trashTimestamp - 1))
                _ = try db.executeUpdate(
                    "UPDATE folder SET deleted_at=?, modified_at=? WHERE id=? AND workspace_id=?",
                    args: [.integer(trashTimestamp), .integer(modAt), .text(folder.id), .text(workspaceId)]
                )
                updatedFolders.append(LocalFolder(
                    id: folder.id, workspaceId: folder.workspaceId, parentId: folder.parentId, name: folder.name,
                    depth: folder.depth, createdAt: folder.createdAt, modifiedAt: modAt, deletedAt: trashTimestamp
                ))
            }
            for docId in activeDocIds {
                _ = try db.executeUpdate(
                    "UPDATE document SET deleted_at=? WHERE id=? AND workspace_id=? AND deleted_at IS NULL",
                    args: [.integer(trashTimestamp), .text(docId), .text(workspaceId)]
                )
            }
            try beforeCommit?()
            let updatedRoot = updatedFolders.first { $0.id == id }!
            return .trashed(LocalTrashedFolderGroup(
                rootFolder: updatedRoot, folders: updatedFolders, documentIds: activeDocIds, deletedAt: trashTimestamp
            ))
        }
    }

    func restoreFolderTree(
        rootFolderId: String,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalFolderTreeTrashResult {
        guard isValidOrgId(workspaceId), isValidOrgId(rootFolderId) else { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let root = try queryFolderById(rootFolderId) else { return .rejected(.notFound) }
            if root.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            guard let groupDeletedAt = root.deletedAt else { return .rejected(.notTrashed) }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            let sameGroup = try queryWorkspaceFoldersByDeletedAt(workspaceId: workspaceId, deletedAt: groupDeletedAt)
            if let pid = root.parentId, sameGroup[pid] != nil {
                return .rejected(.notGroupRoot)
            }
            let childrenByParent = Dictionary(grouping: Array(sameGroup.values), by: \.parentId)
            var subtree: [(LocalFolder, Int)] = []
            var visited: Set<String> = [root.id]
            var queue: [(LocalFolder, Int)] = [(root, 0)]
            var head = 0
            var maxRelDepth = 0
            while head < queue.count {
                let (node, relDepth) = queue[head]; head += 1
                if relDepth > maxRelDepth { maxRelDepth = relDepth }
                subtree.append((node, relDepth))
                for child in childrenByParent[node.id] ?? [] {
                    guard visited.insert(child.id).inserted else { return .rejected(.corruptGraph) }
                    queue.append((child, relDepth + 1))
                }
            }
            if active.count + subtree.count > Self.maxFolders { return .rejected(.capacity) }
            let activeParent = root.parentId.flatMap { active[$0] }
            let restoredParentId = activeParent?.id
            let fellBackToRoot = root.parentId != nil && activeParent == nil
            let newRootDepth = activeParent.map { $0.depth + 1 } ?? 1
            if newRootDepth + maxRelDepth > Self.maxFolderDepth { return .rejected(.depthLimit) }
            let subtreeIds = Set(subtree.map(\.0.id))
            var groupedDocIds: [String] = []
            try db.query("""
                SELECT id,folder_id FROM document
                WHERE workspace_id=? AND deleted_at=? AND folder_id IS NOT NULL
                ORDER BY id ASC
                """, [.text(workspaceId), .integer(groupDeletedAt)]) { row in
                if subtreeIds.contains(try text(row, 1)) {
                    groupedDocIds.append(try text(row, 0))
                }
            }
            var restoredRoot: LocalFolder?
            for (folder, relDepth) in subtree {
                let modAt = nextMonotonicTimestamp(previous: folder.modifiedAt)
                let targetParent = folder.id == root.id ? restoredParentId : folder.parentId
                let targetDepth = newRootDepth + relDepth
                _ = try db.executeUpdate(
                    "UPDATE folder SET parent_id=?, depth=?, deleted_at=NULL, modified_at=? WHERE id=? AND workspace_id=?",
                    args: [
                        targetParent.map(UnifiedSqlValue.text) ?? .null,
                        .integer(Int64(targetDepth)),
                        .integer(modAt),
                        .text(folder.id),
                        .text(workspaceId)
                    ]
                )
                if folder.id == root.id {
                    restoredRoot = LocalFolder(
                        id: folder.id, workspaceId: folder.workspaceId, parentId: targetParent, name: folder.name,
                        depth: targetDepth, createdAt: folder.createdAt, modifiedAt: modAt, deletedAt: nil
                    )
                }
            }
            for docId in groupedDocIds {
                _ = try db.executeUpdate(
                    "UPDATE document SET deleted_at=NULL WHERE id=? AND workspace_id=? AND deleted_at=?",
                    args: [.text(docId), .text(workspaceId), .integer(groupDeletedAt)]
                )
            }
            try beforeCommit?()
            return .restored(
                rootFolder: restoredRoot!,
                restoredFolderIds: subtree.map(\.0.id).sorted(),
                restoredDocumentIds: groupedDocIds,
                fellBackToRoot: fellBackToRoot
            )
        }
    }

    private func isValidSha256Hex(_ value: String) -> Bool {
        guard value.count == 64 else { return false }
        for scalar in value.unicodeScalars {
            let v = scalar.value
            let isHex = (v >= 0x30 && v <= 0x39) || (v >= 0x61 && v <= 0x66) || (v >= 0x41 && v <= 0x46)
            if !isHex { return false }
        }
        return true
    }

    private func computeTrashPurgeSnapshot(workspaceId: String) throws -> LocalTrashPurgeSnapshot {
        var trashedFolders: [LocalFolder] = []
        try db.query("""
            SELECT id,workspace_id,parent_id,name,depth,created_at,modified_at,deleted_at
            FROM folder
            WHERE workspace_id=? AND deleted_at IS NOT NULL
            ORDER BY deleted_at ASC, depth ASC, id ASC
            """, [.text(workspaceId)]) { row in
            trashedFolders.append(try readFolderRow(row))
        }
        var trashedDocs: [LocalTrashPurgeDocumentItem] = []
        var docModifiedById: [String: Int64] = [:]
        try db.query("""
            SELECT id,title,kind,folder_id,revision,deleted_at,modified_at
            FROM document
            WHERE workspace_id=? AND deleted_at IS NOT NULL
            ORDER BY id ASC
            """, [.text(workspaceId)]) { row in
            let id = try text(row, 0)
            trashedDocs.append(LocalTrashPurgeDocumentItem(
                id: id,
                title: try text(row, 1),
                kind: try text(row, 2),
                folderId: sqlite3_column_type(row, 3) == SQLITE_NULL ? nil : try text(row, 3),
                revision: sqlite3_column_int64(row, 4),
                deletedAt: sqlite3_column_int64(row, 5)
            ))
            docModifiedById[id] = sqlite3_column_int64(row, 6)
        }
        let foldersByDeletedAt = Dictionary(grouping: trashedFolders, by: { $0.deletedAt! })
        let docsByDeletedAt = Dictionary(grouping: trashedDocs, by: \.deletedAt)
        var groups: [LocalTrashedFolderGroup] = []
        for (deletedAt, bucketList) in foldersByDeletedAt {
            let bucketMap = Dictionary(uniqueKeysWithValues: bucketList.map { ($0.id, $0) })
            let childrenByParent = Dictionary(grouping: bucketList, by: \.parentId)
            let roots = bucketList.filter { $0.parentId == nil || bucketMap[$0.parentId!] == nil }
            let bucketDocs = docsByDeletedAt[deletedAt] ?? []
            for root in roots {
                var subtree: [LocalFolder] = []
                var visited: Set<String> = [root.id]
                var queue: [LocalFolder] = [root]
                var head = 0
                while head < queue.count {
                    let node = queue[head]; head += 1
                    subtree.append(node)
                    for child in childrenByParent[node.id] ?? [] {
                        if visited.insert(child.id).inserted { queue.append(child) }
                    }
                }
                subtree.sort {
                    if $0.depth != $1.depth { return $0.depth < $1.depth }
                    if $0.name != $1.name { return $0.name < $1.name }
                    return $0.id < $1.id
                }
                let folderIds = Set(subtree.map(\.id))
                let docIds = bucketDocs.filter { doc in
                    guard let fid = doc.folderId else { return false }
                    return folderIds.contains(fid)
                }.map(\.id).sorted()
                groups.append(LocalTrashedFolderGroup(rootFolder: root, folders: subtree, documentIds: docIds, deletedAt: deletedAt))
            }
        }
        groups.sort {
            if $0.deletedAt != $1.deletedAt { return $0.deletedAt > $1.deletedAt }
            return $0.rootFolder.id < $1.rootFolder.id
        }
        let pagedCount = trashedDocs.filter { $0.kind == "paged" }.count
        let pdfCount = trashedDocs.filter { $0.kind == "pdf" }.count
        let emptyGroupCount = groups.filter { $0.documentIds.isEmpty }.count

        var canonical = "trash-purge-v1|ws=\(workspaceId.count):\(workspaceId)|folders=\(trashedFolders.count)|docs=\(trashedDocs.count)\n"
        for f in trashedFolders {
            let pid = f.parentId ?? ""
            canonical += "F|\(f.id.count):\(f.id)|\(pid.count):\(pid)|\(f.depth)|\(f.deletedAt!)|\(f.modifiedAt)|\(f.name.count):\(f.name)\n"
        }
        for d in trashedDocs {
            let fid = d.folderId ?? ""
            let mod = docModifiedById[d.id] ?? 0
            canonical += "D|\(d.id.count):\(d.id)|\(d.kind)|\(fid.count):\(fid)|\(d.revision)|\(d.deletedAt)|\(mod)|\(d.title.count):\(d.title)\n"
        }
        let token = UnifiedSqliteDatabase.sha256Hex(Data(canonical.utf8))
        return LocalTrashPurgeSnapshot(
            workspaceId: workspaceId,
            snapshotToken: token,
            folderGroups: groups,
            trashedFolders: trashedFolders,
            trashedDocuments: trashedDocs,
            pagedNoteCount: pagedCount,
            pdfDocumentCount: pdfCount,
            emptyFolderGroupCount: emptyGroupCount
        )
    }

    private func hasActiveTaskHoldingResource(workspaceId: String, sha256: String) throws -> Bool {
        var held = false
        try db.query("""
            SELECT held_resources_json FROM storage_task
            WHERE workspace_id=? AND state IN ('running', 'cancel_requested')
            """, [.text(workspaceId)]) { row in
            guard !held else { return }
            let raw = try text(row, 0)
            guard let data = raw.data(using: .utf8),
                  let list = try? JSONSerialization.jsonObject(with: data) as? [String] else {
                // Fail closed on malformed active storage_task payload.
                held = true
                return
            }
            if list.contains(sha256) {
                held = true
            }
        }
        return held
    }

    func inspectTrashPurge(workspaceId: String = defaultWorkspaceId) throws -> LocalTrashPurgeSnapshot {
        precondition(isValidOrgId(workspaceId), "Invalid workspaceId: \(workspaceId)")
        return try computeTrashPurgeSnapshot(workspaceId: workspaceId)
    }

    func purgeTrash(
        expectedSnapshotToken: String,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalTrashPurgeResult {
        guard isValidOrgId(workspaceId), isValidSha256Hex(expectedSnapshotToken) else {
            return .rejected(.invalidId)
        }
        return try db.inImmediateTransaction {
            let current = try computeTrashPurgeSnapshot(workspaceId: workspaceId)
            if current.isEmpty {
                return .rejected(.emptyTrash)
            }
            if current.snapshotToken != expectedSnapshotToken {
                return .rejected(.staleSnapshot)
            }
            var referencedResources: [String] = []
            var seenResources: Set<String> = []
            for doc in current.trashedDocuments {
                try db.query("""
                    SELECT DISTINCT sha256 FROM resource_manifest
                    WHERE workspace_id=? AND document_id=?
                    ORDER BY sha256 ASC
                    """, [.text(workspaceId), .text(doc.id)]) { row in
                    let sha = try text(row, 0)
                    if seenResources.insert(sha).inserted {
                        referencedResources.append(sha)
                    }
                }
            }
            for sha in referencedResources {
                var pinCount: Int64 = 0
                try db.query(
                    "SELECT COUNT(*) FROM reader_pin WHERE workspace_id=? AND sha256=?",
                    [.text(workspaceId), .text(sha)]
                ) { row in
                    pinCount = sqlite3_column_int64(row, 0)
                }
                let heldByTask = try hasActiveTaskHoldingResource(workspaceId: workspaceId, sha256: sha)
                if pinCount > 0 || heldByTask {
                    return .rejected(.blockedByActiveReader)
                }
            }
            for doc in current.trashedDocuments {
                _ = try db.executeUpdate(
                    "DELETE FROM reading_position WHERE workspace_id=? AND document_id=?",
                    args: [.text(workspaceId), .text(doc.id)]
                )
                _ = try db.executeUpdate(
                    "DELETE FROM resource_manifest WHERE workspace_id=? AND document_id=?",
                    args: [.text(workspaceId), .text(doc.id)]
                )
                _ = try db.executeUpdate(
                    "DELETE FROM checkpoint_segment WHERE document_id=?",
                    args: [.text(doc.id)]
                )
                _ = try db.executeUpdate(
                    "DELETE FROM document WHERE workspace_id=? AND id=? AND deleted_at IS NOT NULL",
                    args: [.text(workspaceId), .text(doc.id)]
                )
            }
            let foldersBottomUp = current.trashedFolders.sorted {
                if $0.depth != $1.depth { return $0.depth > $1.depth }
                return $0.id > $1.id
            }
            for folder in foldersBottomUp {
                _ = try db.executeUpdate(
                    "DELETE FROM folder WHERE workspace_id=? AND id=? AND deleted_at IS NOT NULL",
                    args: [.text(workspaceId), .text(folder.id)]
                )
            }
            try beforeCommit?()
            return .purged(
                snapshotToken: current.snapshotToken,
                purgedFolderIds: current.trashedFolders.map(\.id).sorted(),
                purgedDocumentIds: current.trashedDocuments.map(\.id).sorted(),
                purgedFolderGroupCount: current.folderGroupCount,
                purgedPagedNoteCount: current.pagedNoteCount,
                purgedPdfDocumentCount: current.pdfDocumentCount
            )
        }
    }

    private func ensureLocalDocumentPresentInTransaction(_ id: String, workspaceId: String) throws -> DocumentMetaRow? {
        if let existing = try queryDocumentMeta(id) {
            return existing
        }
        guard workspaceId == Self.defaultWorkspaceId, PreviewFileIO.isLocalDocumentId(id) else {
            return nil
        }
        let legacy = directory.appendingPathComponent(id + ".ncp")
        guard try exists(legacy) || exists(legacy.appendingPathExtension("bak")) else {
            return nil
        }
        guard case .opened = try migrate(id) else {
            throw invalid
        }
        return try queryDocumentMeta(id)
    }

    func moveDocumentToFolder(
        id: String,
        folderId: String?,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalDocumentMetadataMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        if let folderId, !isValidOrgId(folderId) { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let current = try ensureLocalDocumentPresentInTransaction(id, workspaceId: workspaceId) else {
                return .rejected(.notFound)
            }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            let active = try queryActiveWorkspaceFolders(workspaceId: workspaceId)
            guard validateActiveFolderGraph(workspaceId: workspaceId, activeFolders: active) else {
                return .rejected(.corruptGraph)
            }
            if let folderId {
                guard let target = try queryFolderById(folderId) else { return .rejected(.parentNotFound) }
                if target.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
                if target.deletedAt != nil { return .rejected(.trashedTarget) }
            }
            if current.folderId == folderId {
                return .committed(current.toLocalNote())
            }
            _ = try db.executeUpdate(
                "UPDATE document SET folder_id=? WHERE id=? AND workspace_id=?",
                args: [folderId.map(UnifiedSqlValue.text) ?? .null, .text(id), .text(workspaceId)]
            )
            try beforeCommit?()
            guard let updated = try queryDocumentMeta(id) else { throw invalid }
            return .committed(updated.toLocalNote())
        }
    }

    func setFavorite(
        id: String,
        favorite: Bool,
        workspaceId: String = defaultWorkspaceId,
        beforeCommit: (() throws -> Void)? = nil
    ) throws -> LocalDocumentMetadataMutationResult {
        guard isValidOrgId(workspaceId), isValidOrgId(id) else { return .rejected(.invalidId) }
        return try db.inImmediateTransaction {
            guard let current = try ensureLocalDocumentPresentInTransaction(id, workspaceId: workspaceId) else {
                return .rejected(.notFound)
            }
            if current.workspaceId != workspaceId { return .rejected(.workspaceMismatch) }
            if current.deletedAt != nil { return .rejected(.trashedTarget) }
            if current.favorite == favorite {
                return .committed(current.toLocalNote())
            }
            _ = try db.executeUpdate(
                "UPDATE document SET favorite=? WHERE id=? AND workspace_id=?",
                args: [.integer(favorite ? 1 : 0), .text(id), .text(workspaceId)]
            )
            try beforeCommit?()
            guard let updated = try queryDocumentMeta(id) else { throw invalid }
            return .committed(updated.toLocalNote())
        }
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
             pdfManifest: String? = nil, opID: String = UUID().uuidString, folderId: String? = nil) throws {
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
            if let folderId {
                guard let folder = try queryFolderById(folderId),
                      folder.workspaceId == Self.defaultWorkspaceId,
                      folder.deletedAt == nil else { throw invalid }
            }
            revision = 0
            _ = try db.executeUpdate("""
                INSERT INTO document(id,workspace_id,folder_id,kind,title,revision,format_version,head_descriptor,manifest_digest,origin,created_at,modified_at)
                VALUES(?,'local',?,?,?,0,1,?,?,?,?,?)
                """, args: [.text(id), folderId.map(UnifiedSqlValue.text) ?? .null, .text(pdfManifest == nil ? "paged" : "pdf"), .text(title), .blob(encoded.descriptor), .text(manifest), .text(origin), .integer(now), .integer(now)])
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

    func save(_ id: String, title: String, body: Data, importing: Bool = false, folderId: String? = nil) throws {
        try db.inImmediateTransaction {
            var current = try generation(id)
            guard PreviewFileIO.isLocalDocumentId(id), !importing || current == nil else { throw invalid }
            let legacy = directory.appendingPathComponent(id + ".ncp")
            if current == nil, try exists(legacy) || exists(legacy.appendingPathExtension("bak")) {
                guard !importing, case .opened = try migrate(id) else { throw invalid }
                current = try generation(id)
            }
            try put(id, title: title, body: body, old: current, origin: importing ? "backup_import" : "app", kind: "save", folderId: folderId)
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
                var detachDeletedFolder = false
                if action == .recover, let meta = try queryDocumentMeta(id), let fid = meta.folderId,
                   let parentFolder = try queryFolderById(fid), let folderDeletedAt = parentFolder.deletedAt {
                    if let docDeletedAt = meta.deletedAt, docDeletedAt == folderDeletedAt {
                        throw LocalTrashActionFailure.groupedNote
                    }
                    detachDeletedFolder = true
                }
                if detachDeletedFolder {
                    _ = try db.executeUpdate("UPDATE document SET deleted_at=NULL,folder_id=NULL,revision=revision+1,modified_at=? WHERE id=?",
                        args: [.integer(now), .text(id)])
                } else {
                    _ = try db.executeUpdate("UPDATE document SET deleted_at=?,revision=revision+1,modified_at=? WHERE id=?",
                        args: [action == .trash ? .integer(now) : .null, .integer(now), .text(id)])
                }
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
