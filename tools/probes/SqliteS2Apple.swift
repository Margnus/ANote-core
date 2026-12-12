import CryptoKit
import Darwin
import Foundation
import SQLite3

private let doc = "s2-mixed-budget"
private let segment = 256 * 1024
private let maximum = 40 * 1024 * 1024
private let maximumResource = 1024 * 1024
private let magic = Data([0x53, 0x32, 0x43, 0x48, 0x55, 0x4e, 0x31, 0x00])

private enum SegmentError: Error { case invalid(Int), checksumMismatch, interceptedWrite }
private enum ReplayError: Error { case operationConflict, repairRequired }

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
    let manifest = try files.map { file in
        (file.lastPathComponent, try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
    }.sorted { $0.0 < $1.0 }
    try verifyResourceFiles(root, manifest)
    return manifest
}

private func verifyResourceFiles(_ root: URL, _ manifest: [(String, Int)]) throws {
    let directory = root.appendingPathComponent("resources")
    for (key, size) in manifest {
        guard key.utf8.count == 64, key.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              size > 0, size <= maximumResource else { throw ReplayError.repairRequired }
        let file = directory.appendingPathComponent(key)
        do {
            let properties = try file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard properties.isRegularFile == true, properties.isSymbolicLink == false,
                  properties.fileSize == size else { throw ReplayError.repairRequired }
            let handle = try FileHandle(forReadingFrom: file)
            defer { try? handle.close() }
            guard let data = try handle.read(upToCount: size + 1),
                  data.count == size, digest(data) == key else { throw ReplayError.repairRequired }
        } catch {
            throw ReplayError.repairRequired
        }
    }
}

private func operationDigest(_ db: DB, revision: Int) throws -> String? {
    let base = revision == 1 ? "base_revision IS NULL" : "base_revision=\(revision - 1)"
    return try db.query("""
        SELECT lower(hex(checkpoint_sha256)) FROM operation
        WHERE id=? AND document_id=? AND revision=\(revision) AND \(base) AND source_sha256 IS NULL
        """, ["s2-\(revision)", doc])
}

private func manifestDigest(_ refs: [(String, Int)]) throws -> Data {
    let rows = try refs.sorted { $0.0 < $1.0 }.map { key, size in
        guard key.utf8.count == 64, key.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              size > 0, size <= maximumResource else { throw ReplayError.repairRequired }
        return "[\"\(key)\",\(size)]"
    }
    return Data(SHA256.hash(data: Data(("[" + rows.joined(separator: ",") + "]").utf8)))
}

private func recordedReferences(_ db: DB, revision: Int) throws -> [(String, Int)] {
    let rows = try db.query("""
        SELECT coalesce(group_concat(entry, ','), '') FROM (
            SELECT operation_resource.sha256 || ':' || coalesce(size, 0) AS entry FROM operation_resource
            LEFT JOIN resource ON resource.sha256=operation_resource.sha256
            WHERE operation_id=? ORDER BY operation_resource.sha256
        )
        """, ["s2-\(revision)"])
    let manifest = try (rows ?? "").split(separator: ",").map { entry in
        let fields = entry.split(separator: ":", omittingEmptySubsequences: false)
        guard fields.count == 2, let size = Int(fields[1]) else { throw ReplayError.repairRequired }
        return (String(fields[0]), size)
    }
    let stored = try db.query("SELECT lower(hex(sha256)) FROM operation_manifest WHERE operation_id=?", ["s2-\(revision)"])
    guard try stored == hex(manifestDigest(manifest)) else { throw ReplayError.repairRequired }
    return manifest
}

private func verifyRecordedHead(_ db: DB, _ root: URL, _ revision: Int) throws -> String {
    let checksum = try verifyHeadBody(db, revision)
    try verifyResourceFiles(root, recordedReferences(db, revision: revision))
    return checksum
}

private func verifyHead(_ db: DB, _ revision: Int, _ originals: [(String, Int)],
                        readSegment: (Int, Data) throws -> Void = { _, _ in }) throws -> String {
    let checksum = try verifyHeadBody(db, revision, readSegment: readSegment)
    try require(try recordedReferences(db, revision: revision).elementsEqual(originals, by: ==))
    return checksum
}

private func verifyHeadBody(_ db: DB, _ revision: Int,
                            readSegment: (Int, Data) throws -> Void = { _, _ in }) throws -> String {
    try require(try db.number("SELECT revision FROM document WHERE id='\(doc)'") == revision)
    guard let descriptor = try boundedBlob(db, """
        SELECT CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)=48 THEN checkpoint END
        FROM document WHERE id='\(doc)'
        """) else { throw ProbeFailure.invariant }
    try require(try operationDigest(db, revision: revision) == digest(descriptor))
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
        try readSegment(ordinal, data)
    }
    let checksum = hex(hash.finalize())
    guard checksum == hex(descriptor.suffix(32)) else { throw SegmentError.checksumMismatch }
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
                   _ baseDigest: String, manifest: [(String, Int)]? = nil,
                   lockWait: ((UInt64) -> Void)? = nil) throws {
    let refs = try manifest ?? originals(root)
    let payload = root.appendingPathComponent(revision == 1 ? "s2-before.bin" : "s2-after.bin")
    let size = try payload.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
    try require(size > 0 && size <= maximum)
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
    do {
        let start = DispatchTime.now().uptimeNanoseconds
        defer { lockWait?(DispatchTime.now().uptimeNanoseconds - start) }
        try db.exec("BEGIN IMMEDIATE")
    }
    var finished = false
    defer { if !finished { try? db.exec("ROLLBACK") } }
    let operation = "s2-\(revision)"
    if try db.query("SELECT id FROM operation WHERE id=?", [operation]) != nil {
        guard try operationDigest(db, revision: revision) == digest(descriptor) else {
            throw ReplayError.operationConflict
        }
        guard try recordedReferences(db, revision: revision).elementsEqual(refs, by: ==) else {
            throw ReplayError.operationConflict
        }
        try verifyResourceFiles(root, refs)
        let current = try db.number("SELECT revision FROM document WHERE id='\(doc)'")
        try require(current >= revision)
        if current == revision { _ = try verifyHeadBody(db, current) }
        else { _ = try verifyRecordedHead(db, root, current) }
        print("REPLAYED")
        return
    }
    if revision == 1 {
        try require(try db.number("SELECT count(*) FROM document") == 0)
    } else {
        try require(try verifyRecordedHead(db, root, revision - 1) == baseDigest)
    }
    try verifyResourceFiles(root, refs)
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
    try db.exec("INSERT INTO operation_manifest VALUES(?,?)", [operation], blobs: [manifestDigest(refs)])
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

private func cacheBytes(_ connections: [String: DB]) throws -> [String: Int32] {
    try connections.mapValues { db in
        var current: Int32 = 0, highWater: Int32 = 0
        let result = sqlite3_db_status(db.handle, SQLITE_DBSTATUS_CACHE_USED, &current, &highWater, 0)
        try require(result == SQLITE_OK && current > 0)
        return current
    }
}

private func verifyContendedWrite(_ writer: DB, path: String, root: URL,
                                  refs: [(String, Int)], baseDigest: String, nextDigest: String) throws -> [String: Any] {
    let blocker = try DB(path)
    try blocker.exec("BEGIN IMMEDIATE")
    try blocker.exec("UPDATE document SET revision=99 WHERE id=?", [doc])
    try require(sqlite3_busy_timeout(writer.handle, 150) == SQLITE_OK)
    defer { sqlite3_busy_timeout(writer.handle, 5000) }

    var waited: UInt64 = 0
    do {
        try write(writer, root, 2, nextDigest, "none", baseDigest) { waited = $0 }
        throw ProbeFailure.invariant
    } catch ProbeFailure.sqlite(let result) where result == SQLITE_BUSY {
        try require(sqlite3_get_autocommit(writer.handle) != 0)
    }

    let fresh = try DB(path, readOnly: true)
    try fresh.exec("BEGIN")
    try require(try verifyHead(fresh, 1, refs) == baseDigest)
    let operationRows = try fresh.number("SELECT count(*) FROM operation")
    let referenceRows = try fresh.number("SELECT count(*) FROM operation_resource")
    try require(operationRows == 1 && referenceRows == refs.count)
    try fresh.exec("COMMIT")
    try blocker.exec("ROLLBACK")
    return ["result": "SQLITE_BUSY", "configured_busy_timeout_ms": 150,
            "failed_begin_wait_ns": waited, "operation_rows_after_timeout": operationRows,
            "reference_rows_after_timeout": referenceRows, "visible_sha256_after_timeout": baseDigest]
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
    var contention: [String: Any] = [:]
    var cacheWhilePinned: [String: Int32] = [:]
    try reader.exec("BEGIN")
    let heldDigest = try verifyHead(reader, 1, refs) { ordinal, _ in
        guard ordinal == 0 else { return }
        contention = try verifyContendedWrite(writer, path: path, root: root, refs: refs,
                                              baseDigest: baseDigest, nextDigest: nextDigest)
        var retryWait: UInt64 = 0
        try write(writer, root, 2, nextDigest, "none", baseDigest) { retryWait = $0 }
        contention["retry_begin_wait_ns"] = retryWait
        let fresh = try DB(path, readOnly: true)
        try fresh.exec("BEGIN")
        freshDigest = try verifyHead(fresh, 2, refs)
        try require(try fresh.number("SELECT count(*) FROM operation") == 2)
        try require(try fresh.number("SELECT count(*) FROM operation_resource") == 2 * refs.count)
        cacheWhilePinned = try cacheBytes(["old_reader": reader, "writer": writer, "new_reader": fresh])
        try fresh.exec("COMMIT")
        let checkpoint = sqlite3_wal_checkpoint_v2(writer.handle, "main", SQLITE_CHECKPOINT_PASSIVE,
                                                  &logPages, &checkpointedPages)
        try require(checkpoint == SQLITE_OK && checkpointedPages >= 0 && checkpointedPages < logPages)
    }
    try require(heldDigest == baseDigest && freshDigest == nextDigest)
    try reader.exec("COMMIT")
    try write(writer, root, 2, nextDigest, "none", baseDigest)
    let operations = try writer.number("SELECT count(*) FROM operation")
    let references = try writer.number("SELECT count(*) FROM operation_resource")
    try require(operations == 2 && references == 2 * refs.count)
    contention["operation_rows_after_retry_and_replay"] = operations
    contention["reference_rows_after_retry_and_replay"] = references
    let truncated = sqlite3_wal_checkpoint_v2(writer.handle, "main", SQLITE_CHECKPOINT_TRUNCATE, nil, nil)
    let wal = URL(fileURLWithPath: path + "-wal")
    let walBytes = try wal.resourceValues(forKeys: [.fileSizeKey]).fileSize
    try require(truncated == SQLITE_OK && walBytes == 0)
    try emit(["old_sha256": heldDigest, "new_sha256": nextDigest, "log_pages": logPages,
              "checkpointed_pages": checkpointedPages, "wal_bytes_after_reader_closed": 0,
              "max_segment_bytes": segment, "resources": refs.count, "writer_contention": contention,
              "overlap_page_cache_bytes": cacheWhilePinned])
}

private func verifyHistoricalResources(_ folder: URL, schema: String) throws {
    let root = folder.appendingPathComponent("historical-resources")
    let directory = root.appendingPathComponent("resources")
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let oldBody = Data("checkpoint with first revision image".utf8)
    let newBody = Data("checkpoint with replacement image".utf8)
    let oldAsset = Data("first revision image".utf8)
    let newAsset = Data("replacement image in revision two".utf8)
    let oldHash = digest(oldBody)
    let newHash = digest(newBody)
    let oldKey = digest(oldAsset)
    let newKey = digest(newAsset)
    let currentResource = directory.appendingPathComponent(newKey)
    let oldRefs = [(oldKey, oldAsset.count)]
    let newRefs = [(newKey, newAsset.count)]
    try oldBody.write(to: root.appendingPathComponent("s2-before.bin"))
    try newBody.write(to: root.appendingPathComponent("s2-after.bin"))
    try oldAsset.write(to: directory.appendingPathComponent(oldKey))
    try newAsset.write(to: currentResource)

    let path = root.appendingPathComponent("s2.sqlite").path
    do {
        let writer = try DB(path)
        try writer.exec("PRAGMA foreign_keys=ON")
        for sql in schema.split(separator: ";") { try writer.exec(String(sql)) }
        try write(writer, root, 1, oldHash, "none", oldHash, manifest: oldRefs)
        try write(writer, root, 2, newHash, "none", oldHash, manifest: newRefs)
    }
    let reopened = try DB(path)
    try reopened.exec("PRAGMA foreign_keys=ON")
    try write(reopened, root, 1, oldHash, "none", oldHash, manifest: oldRefs)
    do {
        try write(reopened, root, 1, oldHash, "none", oldHash, manifest: newRefs)
        throw ProbeFailure.invariant
    } catch ReplayError.operationConflict {
        // The new resource is valid, so this is an identity conflict.
    }
    let damaged = Data(count: newAsset.count)
    try damaged.write(to: currentResource)
    do {
        try write(reopened, root, 1, oldHash, "none", oldHash, manifest: oldRefs)
        throw ProbeFailure.invariant
    } catch ReplayError.repairRequired {
        try require(try Data(contentsOf: currentResource) == damaged)
    }
    try require(try verifyHead(reopened, 2, newRefs) == newHash)
    try require(try recordedReferences(reopened, revision: 1).elementsEqual(oldRefs, by: ==))
    try require(try reopened.number("SELECT count(*) FROM operation") == 2)
    try require(try reopened.number("SELECT count(*) FROM operation_resource") == 2)
    try newAsset.write(to: currentResource)
    for substitute in [false, true] {
        try reopened.exec("DELETE FROM operation_resource WHERE operation_id='s2-2'")
        if substitute { try reopened.exec("INSERT INTO operation_resource VALUES('s2-2',?)", [oldKey]) }
        do {
            try write(reopened, root, 1, oldHash, "none", oldHash, manifest: oldRefs)
            throw ProbeFailure.invariant
        } catch ReplayError.repairRequired {
            try require(try reopened.number("SELECT count(*) FROM operation_resource WHERE operation_id='s2-2'") ==
                        (substitute ? 1 : 0))
            try require(try verifyHeadBody(reopened, 2) == newHash)
        }
    }
    try reopened.exec("UPDATE operation_resource SET sha256=? WHERE operation_id='s2-2'", [newKey])
    try write(reopened, root, 1, oldHash, "none", oldHash, manifest: oldRefs)
    try require(try verifyRecordedHead(reopened, root, 2) == newHash)
    let manifest = try hex(manifestDigest(newRefs))
    print("HISTORICAL_RESOURCES REPLAYED OPERATION_CONFLICT REPAIR_REQUIRED REPAIR_REQUIRED REPAIR_REQUIRED REPLAYED 2 2 2 \(newHash) \(manifest)")
}

private func stageSnapshot(_ reader: DB, directory: URL, revision: Int, refs: [(String, Int)],
                           afterWrite: (Int, Int) throws -> Void = { _, _ in }) throws -> URL {
    try require(sqlite3_get_autocommit(reader.handle) != 0)
    var name = directory.appendingPathComponent("snapshot-XXXXXX").path.utf8CString
    let fd = name.withUnsafeMutableBufferPointer { mkstemp($0.baseAddress!) }
    guard fd >= 0 else { throw POSIXError(.EIO) }
    let path = name.withUnsafeBufferPointer { String(cString: $0.baseAddress!) }
    let file = URL(fileURLWithPath: path)
    let output = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    do {
        try reader.exec("BEGIN")
        _ = try verifyHead(reader, revision, refs) { ordinal, bytes in
            try output.write(contentsOf: bytes)
            try afterWrite(ordinal, bytes.count)
        }
        try output.close()
        try reader.exec("COMMIT")
        return file
    } catch {
        if sqlite3_get_autocommit(reader.handle) == 0 { try? reader.exec("ROLLBACK") }
        try? output.close()
        try FileManager.default.removeItem(at: file)
        throw error
    }
}

private func stagedFingerprint(_ file: URL, expected: String) throws -> Int {
    let handle = try FileHandle(forReadingFrom: file)
    defer { try? handle.close() }
    var hash = SHA256()
    var count = 0
    while let block = try handle.read(upToCount: segment), !block.isEmpty {
        hash.update(data: block)
        count += block.count
    }
    try require(hex(hash.finalize()) == expected)
    return count
}

private func verifyStaging(_ root: URL, schema: String, baseDigest: String, nextDigest: String) throws {
    let path = root.appendingPathComponent("s2-stage.sqlite").path
    let writer = try DB(path)
    try writer.exec("PRAGMA foreign_keys=ON")
    for sql in schema.split(separator: ";") { try writer.exec(String(sql)) }
    try write(writer, root, 1, baseDigest, "none", baseDigest)
    let files = FileManager.default
    let directory = root.appendingPathComponent("verified-staging", isDirectory: true)
    try files.createDirectory(at: directory, withIntermediateDirectories: false,
                              attributes: [.posixPermissions: 0o700])
    let reader = try DB(path, readOnly: true)
    let refs = try originals(root)

    do {
        _ = try stageSnapshot(reader, directory: directory, revision: 1, refs: refs) { ordinal, count in
            try require(ordinal == 0 && count == segment)
            throw SegmentError.interceptedWrite
        }
        throw ProbeFailure.invariant
    } catch SegmentError.interceptedWrite {
        try require(try files.contentsOfDirectory(atPath: directory.path).isEmpty)
        try require(sqlite3_get_autocommit(reader.handle) != 0)
    }

    let old = try stageSnapshot(reader, directory: directory, revision: 1, refs: refs)
    try require(sqlite3_get_autocommit(reader.handle) != 0)
    let fileMode = try files.attributesOfItem(atPath: old.path)[.posixPermissions] as? Int
    let directoryMode = try files.attributesOfItem(atPath: directory.path)[.posixPermissions] as? Int
    try require(fileMode == 0o600 && directoryMode == 0o700)
    try write(writer, root, 2, nextDigest, "none", baseDigest)
    try require(sqlite3_wal_checkpoint_v2(writer.handle, "main", SQLITE_CHECKPOINT_TRUNCATE, nil, nil) == SQLITE_OK)
    let firstBytes = try stagedFingerprint(old, expected: baseDigest)
    let current = try stageSnapshot(reader, directory: directory, revision: 2, refs: refs)
    let nextBytes = try stagedFingerprint(current, expected: nextDigest)
    try files.removeItem(at: old)
    try files.removeItem(at: current)

    try writer.exec("""
        UPDATE checkpoint_segment SET payload=zeroblob(length(payload))
        WHERE ordinal=(SELECT max(ordinal) FROM checkpoint_segment)
        """)
    do {
        _ = try stageSnapshot(reader, directory: directory, revision: 2, refs: refs)
        throw ProbeFailure.invariant
    } catch SegmentError.checksumMismatch {
        try require(try files.contentsOfDirectory(atPath: directory.path).isEmpty)
        try require(sqlite3_get_autocommit(reader.handle) != 0)
        try require(try writer.number("SELECT count(*) FROM operation") == 2)
        try require(try writer.number("SELECT count(*) FROM operation_resource") == 32)
        try require(try writer.number("""
            SELECT count(*) FROM checkpoint_segment
            WHERE ordinal=(SELECT max(ordinal) FROM checkpoint_segment) AND payload=zeroblob(length(payload))
            """) == 1)
    }
    try emit(["old_bytes": firstBytes, "new_bytes": nextBytes, "old_sha256": baseDigest, "new_sha256": nextDigest,
              "directory_mode": "0700", "file_mode": "0600", "failed_stages_remaining": 0,
              "wal_truncated_before_consume": true, "intercepted_write_reclaimed": true,
              "corrupt_stage_reclaimed": true, "operation_resource_rows": 32])
}

private func prepareStagingRecovery(_ root: URL, schema: String, expected: String) throws {
    let files = FileManager.default
    let directory = root.appendingPathComponent("crash-staging", isDirectory: true)
    try files.createDirectory(at: directory, withIntermediateDirectories: false,
                              attributes: [.posixPermissions: 0o700])
    try Data([42]).write(to: directory.appendingPathComponent("keep.bin"))
    try files.createSymbolicLink(at: directory.appendingPathComponent("snapshot-abcdef"),
                                 withDestinationURL: root.appendingPathComponent("s2-before.bin"))
    let writer = try DB(root.appendingPathComponent("s2-stage-recovery.sqlite").path)
    try writer.exec("PRAGMA foreign_keys=ON")
    for sql in schema.split(separator: ";") { try writer.exec(String(sql)) }
    try write(writer, root, 1, expected, "none", expected)
    print("STAGING_READY")
}

private func reclaimStaging(_ directory: URL) throws -> Int {
    let files = FileManager.default
    let keys: Set<URLResourceKey> = [.isRegularFileKey, .isSymbolicLinkKey]
    var removed = 0
    for entry in try files.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(keys)) {
        guard entry.lastPathComponent.range(of: "^snapshot-[A-Za-z0-9]{6}$", options: .regularExpression) != nil else {
            continue
        }
        let info = try entry.resourceValues(forKeys: keys)
        guard info.isRegularFile == true && info.isSymbolicLink == false else { continue }
        try files.removeItem(at: entry)
        removed += 1
    }
    return removed
}

private func verifyStagingRecovery(_ root: URL, action: String, expected: String) throws {
    let files = FileManager.default
    let directory = root.appendingPathComponent("crash-staging", isDirectory: true)
    // The lock inode is stable, including when reclaim finds no temporary files.
    let fd = open(directory.appendingPathComponent("owner.lock").path, O_RDWR | O_CREAT | O_NOFOLLOW, 0o600)
    guard fd >= 0 else { throw POSIXError(.EIO) }
    defer { close(fd) }
    if flock(fd, LOCK_EX | LOCK_NB) != 0 {
        try require(errno == EWOULDBLOCK && action == "staging-recover")
        print("OWNER_BUSY")
        return
    }

    let reader = try DB(root.appendingPathComponent("s2-stage-recovery.sqlite").path, readOnly: true)
    let refs = try originals(root)
    if action == "staging-recover" {
        let removed = try reclaimStaging(directory)
        let link = directory.appendingPathComponent("snapshot-abcdef")
        try require(try link.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink == true)
        try require(try Data(contentsOf: directory.appendingPathComponent("keep.bin")) == Data([42]))
        try require(try reader.number("SELECT count(*) FROM operation") == 1)
        try require(try reader.number("SELECT count(*) FROM operation_resource") == 16)
        let new = try stageSnapshot(reader, directory: directory, revision: 1, refs: refs)
        let length = try stagedFingerprint(new, expected: expected)
        try files.removeItem(at: new)
        try require(try reclaimStaging(directory) == 0)
        print("STAGING_RECOVERED \(removed) \(length) \(expected)")
        return
    }

    try require(action == "staging-cut-first" || action == "staging-cut-delivered")
    let stage = try stageSnapshot(reader, directory: directory, revision: 1, refs: refs) { ordinal, _ in
        if ordinal == 0 { cut(action, "staging-cut-first") }
    }
    try require(sqlite3_get_autocommit(reader.handle) != 0 && files.fileExists(atPath: stage.path))
    let ready = root.appendingPathComponent("staging-owner-ready")
    let proceed = root.appendingPathComponent("staging-owner-proceed")
    try Data(stage.lastPathComponent.utf8).write(to: ready, options: .atomic)
    let deadline = ProcessInfo.processInfo.systemUptime + 30
    while !files.fileExists(atPath: proceed.path) && ProcessInfo.processInfo.systemUptime < deadline {
        usleep(25_000)
    }
    try require(files.fileExists(atPath: proceed.path) && files.fileExists(atPath: stage.path))
    cut(action, "staging-cut-delivered")
    throw ProbeFailure.invariant
}

@main
enum SqliteS2Apple {
    static func main() throws {
        let args = CommandLine.arguments
        let root = URL(fileURLWithPath: args[1]).resolvingSymlinksInPath()
        try require(root.deletingLastPathComponent().lastPathComponent == "build")
        try require(root.lastPathComponent.hasPrefix("dev041-s2-apple-"))
        if args[2] == "ready" {
            print("READY SQLITE \(String(cString: sqlite3_libversion()))")
            return
        }
        let db = try DB(root.appendingPathComponent("s2.sqlite").path)
        try db.exec("PRAGMA foreign_keys=ON")
        try require(try db.query("PRAGMA journal_mode") == "wal")
        try require(try db.number("PRAGMA synchronous") == 2)
        switch args[2] {
        case "staging-prepare":
            try prepareStagingRecovery(root, schema: args[3], expected: args[4])
        case "staging-recover", "staging-cut-first", "staging-cut-delivered":
            try verifyStagingRecovery(root, action: args[2], expected: args[3])
        case "verify-staging":
            try verifyStaging(root, schema: args[3], baseDigest: args[4], nextDigest: args[5])
        case "verify-overlap":
            try verifyOverlap(root, schema: args[3], baseDigest: args[4], nextDigest: args[5])
        case "verify-historical-resources":
            try verifyHistoricalResources(root, schema: args[3])
        case "init":
            for sql in args[3].split(separator: ";") { try db.exec(String(sql)) }
            print("SQLITE \(String(cString: sqlite3_libversion()))")
        case "write":
            guard let revision = Int(args[3]), revision == 1 || revision == 2 else { throw ProbeFailure.invariant }
            do {
                try write(db, root, revision, args[4], args[5], args[6])
            } catch ReplayError.operationConflict {
                print("REJECTED operation conflict")
            } catch ReplayError.repairRequired {
                print("REPAIR_REQUIRED")
            }
        case "verify":
            guard let revision = Int(args[3]) else { throw ProbeFailure.invariant }
            try db.exec("BEGIN")
            defer { try? db.exec("ROLLBACK") }
            try require(try db.number("SELECT count(*) FROM operation") == revision)
            try require(try db.number("SELECT count(*) FROM operation_manifest") == revision)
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
