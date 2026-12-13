import CryptoKit
import Foundation
import SQLite3

/// The wrapper owns only test copies. PreviewModel consumes the staged root through its existing test seam.
struct MixedS2SnapshotHandoff {
    private let document = "s2-mixed-budget"
    private let chunkBytes = 256 * 1024
    private let folder: URL
    private let owner = UUID().uuidString
    private let expectedSha: String

    init(folder: URL, sha: String) {
        self.folder = folder
        expectedSha = sha
    }

    private var database: URL { folder.appendingPathComponent("checkpoint.sqlite") }
    private enum HandoffFailure: Error { case manifestMismatch, originalMismatch, stagedBodyMismatch }

    private struct Head: Equatable {
        let revision: Int
        let descriptor: Data
        let manifest: [String: Int]
    }

    private func connect<T>(_ read: (DB) throws -> T) throws -> T {
        try require(FileManager.default.fileExists(atPath: database.path))
        let db = try DB(database.path)
        defer { db.close() }
        try db.exec("PRAGMA foreign_keys=ON")
        try require(db.number("PRAGMA foreign_keys") == 1 && db.number("PRAGMA synchronous") == 2
                    && db.query("PRAGMA journal_mode") == "wal")
        return try read(db)
    }

    private func write<T>(_ db: DB, _ action: () throws -> T) throws -> T {
        try db.exec("BEGIN IMMEDIATE")
        do {
            let value = try action()
            try db.exec("COMMIT")
            return value
        } catch {
            if sqlite3_get_autocommit(db.handle) == 0 { try db.exec("ROLLBACK") }
            throw error
        }
    }

    private func sha(_ bytes: Data) -> String {
        SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
    }

    private func head(_ db: DB) throws -> Head {
        let revision = try db.number("SELECT revision FROM document")
        let keys = [document, String(revision)]
        guard let body = try db.boundedBlob("SELECT checkpoint FROM document WHERE id=? AND revision=?", keys, limit: 48),
              body.count == 48,
              try db.query("SELECT lower(hex(checkpoint_sha256)) FROM operation WHERE document_id=? AND revision=?", keys) == sha(body),
              let entries = try db.query("""
                  SELECT group_concat(entry,',') FROM (
                      SELECT r.sha256 || ':' || r.size AS entry FROM operation o
                      JOIN operation_resource x ON x.operation_id=o.id JOIN resource r ON r.sha256=x.sha256
                      WHERE o.document_id=? AND o.revision=? ORDER BY r.sha256)
                  """, keys)?.components(separatedBy: ","),
              entries.count == 16
        else { throw ProbeFailure.invariant }
        let refs = try entries.map { entry -> (String, Int) in
            let fields = entry.components(separatedBy: ":")
            guard fields.count == 2, fields[0].range(of: "^[0-9a-f]{64}$", options: .regularExpression) != nil,
                  let size = Int(fields[1]), (1...1024 * 1024).contains(size)
            else { throw ProbeFailure.invariant }
            return (fields[0], size)
        }
        let encoded = "[" + refs.map { "[\"\($0.0)\",\($0.1)]" }.joined(separator: ",") + "]"
        let committed = try db.query("""
            SELECT lower(hex(m.sha256)) FROM operation o JOIN operation_manifest m ON m.operation_id=o.id
            WHERE o.document_id=? AND o.revision=?
            """, keys)
        guard committed == sha(Data(encoded.utf8)) else { throw HandoffFailure.manifestMismatch }
        return Head(revision: revision, descriptor: body, manifest: Dictionary(uniqueKeysWithValues: refs))
    }

    private func stage(_ body: URL) throws -> Head {
        try connect { db in
            try db.exec("BEGIN")
            let pinned = try head(db)
            let size = pinned.descriptor[8..<16].reduce(0) { ($0 << 8) | Int($1) }
            let expected = pinned.descriptor.suffix(32)
            try require(pinned.revision == 1 && pinned.descriptor.prefix(8) == Data("S2CHUN1\0".utf8)
                        && size == 29_086_022 && db.number("SELECT count(*) FROM checkpoint_segment") == 111)
            try require(FileManager.default.createFile(atPath: body.path, contents: nil,
                                                     attributes: [.posixPermissions: 0o600]))
            let output = try FileHandle(forWritingTo: body)
            defer { try? output.close() }
            for (ordinal, offset) in stride(from: 0, to: size, by: chunkBytes).enumerated() {
                let count = min(size - offset, chunkBytes)
                guard let part = try db.boundedBlob("""
                    SELECT payload FROM checkpoint_segment WHERE document_id=? AND ordinal=?
                      AND typeof(payload)='blob' AND length(payload)=CAST(? AS INTEGER)
                    """, [document, String(ordinal), String(count)], limit: count), part.count == count
                else { throw ProbeFailure.invariant }
                try output.write(contentsOf: part)
            }
            try output.close()
            try require(expected.map { String(format: "%02x", $0) }.joined() == expectedSha)
            try db.exec("COMMIT")
            return pinned
        }
    }

    private func verifyStagedBody(_ body: URL, head: Head) throws {
        let input = try FileHandle(forReadingFrom: body)
        defer { try? input.close() }
        let size = head.descriptor[8..<16].reduce(0) { ($0 << 8) | Int($1) }
        var digest = SHA256()
        for offset in stride(from: 0, to: size, by: chunkBytes) {
            let count = min(size - offset, chunkBytes)
            guard let part = try input.read(upToCount: count), part.count == count else {
                throw HandoffFailure.stagedBodyMismatch
            }
            digest.update(data: part)
        }
        guard try (input.read(upToCount: 1)?.isEmpty ?? true),
              Data(digest.finalize()) == head.descriptor.suffix(32) else {
            throw HandoffFailure.stagedBodyMismatch
        }
    }

    private func eligible(_ db: DB) throws -> Int {
        try db.number("""
            SELECT count(*) FROM resource r
            WHERE NOT EXISTS(SELECT 1 FROM operation_resource o WHERE o.sha256=r.sha256)
              AND NOT EXISTS(SELECT 1 FROM import_task_resource t WHERE t.sha256=r.sha256)
              AND NOT EXISTS(SELECT 1 FROM fixture_reader p WHERE p.sha256=r.sha256)
            """)
    }

    func verifyPinned() throws {
        try connect { db in
            try require(db.number("SELECT count(*) FROM document") == 0 && eligible(db) == 0
                        && db.number("SELECT count(*) FROM fixture_reader") == 16)
        }
    }

    private func original(_ digest: String) -> URL {
        folder.appendingPathComponent("resources").appendingPathComponent(digest)
    }

    private func verifyOriginals(_ manifest: [String: Int]) throws {
        for (digest, size) in manifest {
            let url = original(digest)
            let metadata = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard metadata.isRegularFile == true, metadata.isSymbolicLink == false, metadata.fileSize == size else {
                throw HandoffFailure.originalMismatch
            }
            let input = try FileHandle(forReadingFrom: url)
            defer { try? input.close() }
            guard let bytes = try input.read(upToCount: size + 1), bytes.count == size, sha(bytes) == digest else {
                throw HandoffFailure.originalMismatch
            }
        }
    }

    func verifyRefusesDamagedOriginal() throws {
        let initial = try connect(head)
        guard let key = initial.manifest.keys.sorted().first else { throw ProbeFailure.invariant }
        let path = original(key)
        let bytes = try Data(contentsOf: path)
        let damaged = Data(repeating: 0, count: bytes.count)
        try require(damaged != bytes)
        try damaged.write(to: path)
        do {
            do {
                _ = try open()
                throw ProbeFailure.invariant
            } catch HandoffFailure.originalMismatch {
                try connect { db in
                    try require(head(db) == initial && db.number("SELECT count(*) FROM checkpoint_segment") == 111
                        && db.number("SELECT count(*) FROM sqlite_master WHERE name='fixture_reader'") == 0)
                }
                try require(Data(contentsOf: path) == damaged
                    && !FileManager.default.fileExists(atPath: folder.appendingPathComponent("verified-s2.part").path))
            }
        } catch {
            try bytes.write(to: path)
            throw error
        }
        try bytes.write(to: path)
    }

    func verifyRefusesDamagedStage() throws {
        let initial = try connect(head)
        do {
            _ = try open { body in
                let file = try FileHandle(forWritingTo: body)
                defer { try? file.close() }
                try file.write(contentsOf: Data([0]))
                try file.close()
                try require(body.resourceValues(forKeys: [.fileSizeKey]).fileSize == 29_086_022)
            }
            throw ProbeFailure.invariant
        } catch HandoffFailure.stagedBodyMismatch {
            try connect { db in
                try require(head(db) == initial && db.number("SELECT count(*) FROM checkpoint_segment") == 111
                    && db.number("SELECT count(*) FROM sqlite_master WHERE name='fixture_reader'") == 0)
            }
            try verifyOriginals(initial.manifest)
            try require(!FileManager.default.fileExists(atPath: folder.appendingPathComponent("verified-s2.part").path))
        }
    }

    func open() throws -> (URL, [String: URL]) { try open(afterStage: { _ in }) }

    private func open(afterStage: (URL) throws -> Void) throws -> (URL, [String: URL]) {
        let body = folder.appendingPathComponent("verified-s2.part")
        var delivered = false
        defer { if !delivered { try? FileManager.default.removeItem(at: body) } }
        let prepared = try stage(body)
        try afterStage(body)
        try verifyStagedBody(body, head: prepared)
        try verifyOriginals(prepared.manifest)
        try connect { db in
            try write(db) {
                // Keep the count fixed so only the committed manifest can detect this replacement.
                let original = prepared.manifest.keys.sorted()[0]
                let replacement = sha(Data("unrelated S2 attachment".utf8))
                try db.exec("INSERT INTO resource VALUES(?,1)", [replacement])
                try db.exec("UPDATE operation_resource SET sha256=? WHERE sha256=?", [replacement, original])
                do {
                    _ = try head(db)
                    throw ProbeFailure.invariant
                } catch HandoffFailure.manifestMismatch {
                    try db.exec("UPDATE operation_resource SET sha256=? WHERE sha256=?", [original, replacement])
                    try db.exec("DELETE FROM resource WHERE sha256=?", [replacement])
                }
                try require(head(db) == prepared)
                try db.exec("CREATE TABLE fixture_reader(owner TEXT, sha256 TEXT REFERENCES resource(sha256), PRIMARY KEY(owner,sha256))")
                for digest in prepared.manifest.keys {
                    try db.exec("INSERT INTO fixture_reader VALUES(?,?)", [owner, digest])
                }
            }
        }
        // The disposable catalog has one document and no history retention.
        try connect { db in
            try write(db) {
                try db.exec("DELETE FROM operation_resource")
                try db.exec("DELETE FROM operation_manifest")
                try db.exec("DELETE FROM operation")
                try db.exec("DELETE FROM checkpoint_segment")
                try db.exec("DELETE FROM document")
                try require(eligible(db) == 0)
            }
            try db.exec("PRAGMA wal_checkpoint(TRUNCATE)")
            let wal = database.path + "-wal"
            try require((FileManager.default.attributesOfItem(atPath: wal)[.size] as? NSNumber)?.intValue == 0)
        }
        delivered = true
        return (body, Dictionary(uniqueKeysWithValues: prepared.manifest.keys.map { ($0, original($0)) }))
    }

    func release(_ originals: [String: URL]) throws {
        try connect { db in
            try write(db) {
                try require(eligible(db) == 0)
                try db.exec("DELETE FROM fixture_reader WHERE owner=?", [owner])
                try require(sqlite3_changes(db.handle) == 16 && eligible(db) == 16)
                for (digest, url) in originals { try require(sha(Data(contentsOf: url)) == digest) }
            }
        }
    }
}
