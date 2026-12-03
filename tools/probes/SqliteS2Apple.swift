import CryptoKit
import Darwin
import Foundation
import SQLite3

private let doc = "s2-mixed-budget"
private let segment = 256 * 1024
private let maximum = 40 * 1024 * 1024
private let magic = Data([0x53, 0x32, 0x43, 0x48, 0x55, 0x4e, 0x31, 0x00])

private enum SegmentError: Error { case invalid(Int) }

private func hex<D: Sequence>(_ bytes: D) -> String where D.Element == UInt8 {
    bytes.map { String(format: "%02x", $0) }.joined()
}

private func digest(_ data: Data) -> String { hex(SHA256.hash(data: data)) }

private func boundedBlob(_ db: DB, _ sql: String) throws -> Data? {
    var raw: OpaquePointer?
    let prepared = sqlite3_prepare_v2(db.handle, sql, -1, &raw, nil)
    guard prepared == SQLITE_OK, let raw else { throw ProbeFailure.sqlite(prepared) }
    defer { sqlite3_finalize(raw) }
    let result = sqlite3_step(raw)
    if result == SQLITE_DONE { return nil }
    guard result == SQLITE_ROW else { throw ProbeFailure.sqlite(result) }
    guard sqlite3_column_type(raw, 0) == SQLITE_BLOB, let bytes = sqlite3_column_blob(raw, 0) else { return nil }
    let count = Int(sqlite3_column_bytes(raw, 0))
    try require(count <= segment)
    return Data(bytes: bytes, count: count)
}

private func originals(_ root: URL) throws -> [(String, Int)] {
    let folder = root.appendingPathComponent("resources")
    let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.fileSizeKey])
    try require(files.count == 16)
    return try files.map { file in
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        try require(size > 0 && size <= 1024 * 1024)
        let data = try Data(contentsOf: file)
        let key = file.lastPathComponent
        try require(data.count == size && digest(data) == key)
        return (key, size)
    }.sorted { $0.0 < $1.0 }
}

private func verifyHead(_ db: DB, _ revision: Int, _ originals: [(String, Int)],
                        afterFirstSegment: () throws -> Void = {}) throws -> String {
    try require(try db.number("SELECT revision FROM document WHERE id='\(doc)'") == revision)
    guard let descriptor = try boundedBlob(db, """
        SELECT CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)=48 THEN checkpoint END
        FROM document WHERE id='\(doc)'
        """) else { throw ProbeFailure.invariant }
    let base = revision == 1 ? "base_revision IS NULL" : "base_revision=\(revision - 1)"
    let receipt = try db.query("""
        SELECT hex(checkpoint_sha256) FROM operation
        WHERE id=? AND document_id=? AND revision=\(revision) AND \(base) AND source_sha256 IS NULL
        """, ["s2-\(revision)", doc])
    try require(receipt?.lowercased() == digest(descriptor))
    try require(descriptor.prefix(8) == magic)
    let size = descriptor[8..<16].reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    try require(size > 0 && size <= UInt64(maximum))
    let total = Int(size)
    let parts = (total + segment - 1) / segment
    try require(try db.number("SELECT count(*) FROM checkpoint_segment WHERE document_id='\(doc)'") == parts)
    var hash = SHA256()
    for ordinal in 0..<parts {
        guard let data = try boundedBlob(db, """
            SELECT CASE WHEN typeof(payload)='blob' AND length(payload)<=\(segment) THEN payload END
            FROM checkpoint_segment WHERE document_id='\(doc)' AND ordinal=\(ordinal)
            """), data.count == min(segment, total - ordinal * segment) else { throw SegmentError.invalid(ordinal) }
        hash.update(data: data)
        if ordinal == 0 { try afterFirstSegment() }
    }
    let checksum = hex(hash.finalize())
    try require(checksum == hex(descriptor.suffix(32)))
    let refs = try db.query("""
        SELECT group_concat(entry, ',') FROM (
            SELECT resource.sha256 || ':' || size AS entry FROM operation_resource
            JOIN resource ON resource.sha256=operation_resource.sha256
            WHERE operation_id=? ORDER BY resource.sha256
        )
        """, ["s2-\(revision)"])
    try require(refs == originals.map { "\($0.0):\($0.1)" }.joined(separator: ","))
    return checksum
}

private func cut(_ chosen: String, _ phase: String) {
    if chosen == phase {
        print("CUT \(phase)")
        fflush(stdout)
        kill(getpid(), SIGKILL)
        fatalError("Process termination returned")
    }
}

private func write(_ db: DB, _ root: URL, _ revision: Int, _ expected: String, _ phase: String,
                   _ baseDigest: String) throws {
    let refs = try originals(root)
    let payload = root.appendingPathComponent(revision == 1 ? "s2-before.bin" : "s2-after.bin")
    let size = try payload.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
    try require(size > 0 && size <= maximum)
    try db.exec("BEGIN IMMEDIATE")
    var finished = false
    defer { if !finished { try? db.exec("ROLLBACK") } }
    let operation = "s2-\(revision)"
    if try db.query("SELECT id FROM operation WHERE id=?", [operation]) != nil {
        try require(try verifyHead(db, revision, refs) == expected)
        print("REPLAYED")
        return
    }
    if revision == 1 {
        try require(try db.number("SELECT count(*) FROM document") == 0)
    } else {
        try require(try verifyHead(db, revision - 1, refs) == baseDigest)
    }
    var length = UInt64(size).bigEndian
    var descriptor = magic
    withUnsafeBytes(of: &length) { descriptor.append(contentsOf: $0) }
    var checksum = expected[...]
    try require(checksum.count == 64)
    for _ in 0..<32 {
        guard let value = UInt8(checksum.prefix(2), radix: 16) else { throw ProbeFailure.invariant }
        descriptor.append(value)
        checksum = checksum.dropFirst(2)
    }
    if revision == 1 {
        try db.exec("INSERT INTO document VALUES(?,?,?)", [doc, String(revision)], blobs: [descriptor])
    } else {
        try db.exec("UPDATE document SET revision=?1,checkpoint=?3 WHERE id=?2",
                    [String(revision), doc], blobs: [descriptor])
    }
    try db.exec("DELETE FROM checkpoint_segment WHERE document_id=?", [doc])
    let source = try FileHandle(forReadingFrom: payload)
    defer { try? source.close() }
    var hash = SHA256()
    for ordinal in 0..<((size + segment - 1) / segment) {
        let length = min(segment, size - ordinal * segment)
        guard let part = try source.read(upToCount: length), part.count == length else { throw ProbeFailure.invariant }
        hash.update(data: part)
        try db.exec("INSERT INTO checkpoint_segment VALUES(?,?,?)", [doc, String(ordinal)], blobs: [part])
        if ordinal == 0 { cut(phase, "first-segment") }
    }
    try require(try (source.read(upToCount: 1) ?? Data()).isEmpty && hex(hash.finalize()) == expected)
    let baseRevision = revision == 1 ? "NULL" : String(revision - 1)
    try db.exec("INSERT INTO operation VALUES(?,?,\(baseRevision),?,?,NULL)",
                [operation, doc, String(revision)], blobs: [Data(SHA256.hash(data: descriptor))])
    for (key, size) in refs {
        try db.exec("INSERT OR IGNORE INTO resource VALUES(?,?)", [key, String(size)])
        try require(try db.query("SELECT size FROM resource WHERE sha256=?", [key]) == String(size))
        try db.exec("INSERT INTO operation_resource VALUES(?,?)", [operation, key])
    }
    cut(phase, "before-commit")
    try db.exec("COMMIT")
    finished = true
    cut(phase, "after-commit")
    print("COMMITTED")
}

private func verifyOverlap(_ root: URL, schema: String, baseDigest: String, nextDigest: String) throws {
    let path = root.appendingPathComponent("s2-overlap.sqlite").path
    let writer = try DB(path)
    try writer.exec("PRAGMA foreign_keys=ON")
    try require(try writer.query("PRAGMA journal_mode") == "wal")
    try require(try writer.number("PRAGMA synchronous") == 2)
    for sql in schema.split(separator: ";") { try writer.exec(String(sql)) }
    try write(writer, root, 1, baseDigest, "none", baseDigest)

    let reader = try DB(path, readOnly: true)
    let refs = try originals(root)
    var freshDigest: String?
    var logPages: Int32 = -1, checkpointedPages: Int32 = -1
    try reader.exec("BEGIN")
    let heldDigest = try verifyHead(reader, 1, refs) {
        try write(writer, root, 2, nextDigest, "none", baseDigest)
        let fresh = try DB(path, readOnly: true)
        try fresh.exec("BEGIN")
        freshDigest = try verifyHead(fresh, 2, refs)
        try fresh.exec("COMMIT")
        let checkpoint = sqlite3_wal_checkpoint_v2(writer.handle, "main", SQLITE_CHECKPOINT_PASSIVE,
                                                  &logPages, &checkpointedPages)
        try require(checkpoint == SQLITE_OK && checkpointedPages >= 0 && checkpointedPages < logPages)
    }
    try require(heldDigest == baseDigest && freshDigest == nextDigest)
    try reader.exec("COMMIT")
    let truncated = sqlite3_wal_checkpoint_v2(writer.handle, "main", SQLITE_CHECKPOINT_TRUNCATE, nil, nil)
    let wal = URL(fileURLWithPath: path + "-wal")
    let walBytes = try wal.resourceValues(forKeys: [.fileSizeKey]).fileSize
    try require(truncated == SQLITE_OK && walBytes == 0)
    try emit(["old_sha256": heldDigest, "new_sha256": nextDigest, "log_pages": logPages,
              "checkpointed_pages": checkpointedPages, "wal_bytes_after_reader_closed": 0,
              "max_segment_bytes": segment, "resources": refs.count])
}

@main
enum SqliteS2Apple {
    static func main() throws {
        let args = CommandLine.arguments
        let root = URL(fileURLWithPath: args[1]).resolvingSymlinksInPath()
        try require(root.deletingLastPathComponent().lastPathComponent == "build")
        try require(root.lastPathComponent.hasPrefix("dev041-s2-apple-"))
        let db = try DB(root.appendingPathComponent("s2.sqlite").path)
        try db.exec("PRAGMA foreign_keys=ON")
        try require(try db.query("PRAGMA journal_mode") == "wal")
        try require(try db.number("PRAGMA synchronous") == 2)
        switch args[2] {
        case "verify-overlap":
            try verifyOverlap(root, schema: args[3], baseDigest: args[4], nextDigest: args[5])
        case "init":
            for sql in args[3].split(separator: ";") { try db.exec(String(sql)) }
            print("SQLITE \(String(cString: sqlite3_libversion()))")
        case "write":
            guard let revision = Int(args[3]), revision == 1 || revision == 2 else { throw ProbeFailure.invariant }
            try write(db, root, revision, args[4], args[5], args[6])
        case "verify":
            guard let revision = Int(args[3]) else { throw ProbeFailure.invariant }
            try db.exec("BEGIN")
            defer { try? db.exec("ROLLBACK") }
            try require(try db.number("SELECT count(*) FROM operation") == revision)
            try require(try db.number("SELECT count(*) FROM operation_resource") == 16 * revision)
            if revision == 0 {
                try require(try db.number("SELECT count(*) FROM document") == 0)
                try require(try db.number("SELECT count(*) FROM checkpoint_segment") == 0)
            } else {
                try require(try verifyHead(db, revision, originals(root)) == args[4])
            }
            print("VERIFIED \(revision)")
        case "oversize":
            try db.exec("UPDATE checkpoint_segment SET payload=zeroblob(3145728) WHERE ordinal=1")
        case "verify-oversize":
            try db.exec("BEGIN")
            defer { try? db.exec("ROLLBACK") }
            do {
                _ = try verifyHead(db, 2, originals(root))
            } catch SegmentError.invalid(1) {
                print("REJECTED oversized segment 1")
                return
            }
            throw ProbeFailure.invariant
        default:
            throw ProbeFailure.invariant
        }
    }
}
