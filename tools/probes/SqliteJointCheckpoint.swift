import CryptoKit
import Darwin
import Foundation
import NoteCanvasPrototype
import SQLite3

// Simulator executable for the fixed DEV-041 synthetic migration workload.
private enum Admission: Error {
    case conflict, repairRequired
    case directorySyncFailed(Int32)
    case fileStageSyncFailed(Int32?)
}

private func syncDirectory(_ directory: URL) throws {
    let descriptor = open(directory.path, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
    guard descriptor >= 0 else { throw Admission.directorySyncFailed(errno) }
    if fsync(descriptor) != 0 {
        let code = errno
        _ = close(descriptor)
        throw Admission.directorySyncFailed(code)
    }
    guard close(descriptor) == 0 else { throw Admission.directorySyncFailed(errno) }
}

private func hash(_ bytes: Data) -> String {
    SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
}

private func immediate<T>(_ db: DB, _ write: () throws -> T) throws -> T {
    try db.exec("BEGIN IMMEDIATE")
    do {
        let result = try write()
        try db.exec("COMMIT")
        return result
    } catch {
        if sqlite3_get_autocommit(db.handle) == 0 { try db.exec("ROLLBACK") }
        throw error
    }
}

private struct Resource {
    let target: URL
    let payload: Data
    let sha: String

    init(folder: URL, source: URL) throws {
        payload = try Data(contentsOf: source)
        try require(!payload.isEmpty && payload.count <= 1024 * 1024)
        sha = hash(payload)
        target = folder.appendingPathComponent(sha)
    }

    func validate() throws {
        let attributes = try? FileManager.default.attributesOfItem(atPath: target.path)
        guard attributes?[.type] as? FileAttributeType == .typeRegular,
              (attributes?[.size] as? NSNumber)?.intValue == payload.count,
              let bytes = try? Data(contentsOf: target), hash(bytes) == sha
        else { throw Admission.repairRequired }
    }

    func publish(in folder: URL, failSync: Bool) throws {
        let files = FileManager.default
        if (try? files.attributesOfItem(atPath: target.path)) != nil {
            try validate()
            return
        }
        let stage = folder.appendingPathComponent("stage-" + UUID().uuidString)
        try require(files.createFile(atPath: stage.path, contents: nil))
        do {
            let handle = try FileHandle(forWritingTo: stage)
            do {
                try handle.write(contentsOf: payload)
                if failSync {
                    let status = fsync(-1)
                    let code = errno
                    try require(status == -1)
                    throw Admission.fileStageSyncFailed(code)
                }
                do { try handle.synchronize() }
                catch { throw Admission.fileStageSyncFailed(nil) }
            } catch {
                try? handle.close()
                throw error
            }
            try handle.close()
            try require(Data(contentsOf: stage) == payload)
            do { try files.linkItem(at: stage, to: target) }
            catch let error as NSError where error.domain == NSCocoaErrorDomain
                && error.code == NSFileWriteFileExistsError {
                // A concurrent publisher may already own the target. Verify it below.
            }
            try validate()
            try files.removeItem(at: stage)
        } catch {
            try? files.removeItem(at: stage)
            throw error
        }
    }
}

private let checkpointSegmentBytes = 256 * 1024

private struct Checkpoint {
    let id: String
    let revision: Int64
    let source: Data
    let canonical: Data
    let sourceHash: String
    let segmented: Bool
    let storedBody: Data
    let storedHash: String

    init(_ file: URL, segmented: Bool) throws {
        if segmented {
            let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
            try require(size > 0 && size <= 4 * 1024 * 1024)
        }
        let bytes = try Data(contentsOf: file)
        guard let text = String(data: bytes, encoding: .utf8)
        else { throw ProbeFailure.invariant }
        source = bytes
        let codec = PagedPreviewCodec.shared
        let root = try codec.decode(text: text)
        id = root.id.value
        revision = root.revision
        canonical = try Data(codec.encode(root: root).utf8)
        sourceHash = hash(bytes)
        self.segmented = segmented
        if segmented {
            var descriptor = Data([0x53, 0x32, 0x43, 0x48, 0x55, 0x4e, 0x31, 0])
            var size = UInt64(canonical.count).bigEndian
            withUnsafeBytes(of: &size) { descriptor.append(contentsOf: $0) }
            descriptor.append(contentsOf: SHA256.hash(data: canonical))
            storedBody = descriptor
        } else {
            storedBody = canonical
        }
        storedHash = hash(storedBody)
    }

    func taskIdentity() throws -> String {
        // Use the same array order and separators as the fixed host probe.
        let idJSON = try String(decoding: JSONEncoder().encode(id), as: UTF8.self)
        return "[\(idJSON), null, \(revision), \"\(storedHash)\", \"\(sourceHash)\"]"
    }
}

private func emitJoint(_ event: [String: Any], folder: URL) throws {
#if DEV041_APP
    var receipt = event
    receipt["bundle"] = Bundle.main.bundleIdentifier
    receipt["sandbox_home"] = NSHomeDirectory()
    let data = try JSONSerialization.data(withJSONObject: receipt, options: [.sortedKeys])
    // A closed, atomic marker lets the driver correlate an intentional kill to this launch.
    try data.write(to: folder.appendingPathComponent("result.json"), options: .atomic)
#else
    try emit(event)
#endif
}

private func stop(at stage: String, folder: URL, evidence: [String: Any] = [:]) throws -> Never {
    var event = evidence
    event["cut"] = stage
    event["pid"] = getpid()
    try emitJoint(event, folder: folder)
    kill(getpid(), SIGKILL)
    throw ProbeFailure.invariant
}

private func record(_ db: DB, _ operation: String, _ checkpoint: Checkpoint, folder: URL,
                    stage: String) throws {
    try db.exec("INSERT INTO document VALUES(?,?,?)", [checkpoint.id, String(checkpoint.revision)],
                blobs: [checkpoint.storedBody])
    if checkpoint.segmented {
        for (ordinal, offset) in stride(from: 0, to: checkpoint.canonical.count, by: checkpointSegmentBytes).enumerated() {
            let bytes = checkpoint.canonical.subdata(in: offset..<min(offset + checkpointSegmentBytes, checkpoint.canonical.count))
            try db.exec("INSERT INTO checkpoint_segment VALUES(?,?,?)", [checkpoint.id, String(ordinal)], blobs: [bytes])
            if ordinal == 0 && stage == "first-segment" { try stop(at: stage, folder: folder) }
        }
    }
    try db.exec("INSERT INTO legacy_source VALUES(?,?)", [checkpoint.id], blobs: [checkpoint.source])
    try db.exec("INSERT INTO operation VALUES(?,?,NULL,?,?,?)", [operation, checkpoint.id, String(checkpoint.revision)],
                blobs: [Data(SHA256.hash(data: checkpoint.storedBody)), Data(SHA256.hash(data: checkpoint.source))])
}

private func verifySegmentedBody(_ db: DB, _ checkpoint: Checkpoint) throws {
    let descriptor = try db.boundedBlob("""
        SELECT CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)=48 THEN checkpoint END
        FROM document WHERE id=?
        """, [checkpoint.id], limit: 48)
    guard descriptor == checkpoint.storedBody else { throw Admission.repairRequired }

    var canonical = SHA256()
    var count = 0
    for (ordinal, offset) in stride(from: 0, to: checkpoint.canonical.count, by: checkpointSegmentBytes).enumerated() {
        let length = min(checkpointSegmentBytes, checkpoint.canonical.count - offset)
        guard let part = try db.boundedBlob("""
            SELECT CASE WHEN typeof(payload)='blob' AND length(payload)=\(length) THEN payload END
            FROM checkpoint_segment WHERE document_id=? AND ordinal=\(ordinal)
            """, [checkpoint.id], limit: checkpointSegmentBytes), part.count == length else { throw Admission.repairRequired }
        canonical.update(data: part)
        count += 1
    }
    guard try db.query("SELECT count(*) FROM checkpoint_segment WHERE document_id=?", [checkpoint.id]) == String(count),
          Data(canonical.finalize()) == Data(SHA256.hash(data: checkpoint.canonical)) else { throw Admission.repairRequired }

    guard try db.query("SELECT length(original) FROM legacy_source WHERE document_id=? AND typeof(original)='blob'",
                       [checkpoint.id]) == String(checkpoint.source.count) else { throw Admission.repairRequired }
    var source = SHA256()
    for offset in stride(from: 0, to: checkpoint.source.count, by: checkpointSegmentBytes) {
        let length = min(checkpointSegmentBytes, checkpoint.source.count - offset)
        guard let part = try db.boundedBlob("SELECT substr(original,\(offset + 1),\(length)) FROM legacy_source WHERE document_id=?",
                                            [checkpoint.id], limit: checkpointSegmentBytes),
              part.count == length else { throw Admission.repairRequired }
        source.update(data: part)
    }
    guard Data(source.finalize()) == Data(SHA256.hash(data: checkpoint.source)) else { throw Admission.repairRequired }
}

private func openWriter(_ database: URL) throws -> DB {
    let db = try DB(database.path)
    try db.exec("PRAGMA foreign_keys=ON")
    try require(db.query("PRAGMA journal_mode") == "wal" && db.number("PRAGMA synchronous") == 2
                && db.number("PRAGMA foreign_keys") == 1)
    return db
}

private func importCheckpoint(_ db: DB, _ folder: URL, _ checkpoint: Checkpoint, _ resources: [Resource],
                              stage: String) throws -> String {
    let operation = "attach-legacy"
    let manifest = resources.map(\.sha).sorted().joined(separator: ",")
    let taskIdentity = try checkpoint.taskIdentity()
    func replay(_ db: DB) throws -> Bool {
        if let document = try db.query("SELECT document_id FROM operation WHERE id=?", [operation]) {
            let saved = try db.query("""
                SELECT coalesce(group_concat(sha256, ','), '') FROM
                    (SELECT sha256 FROM operation_resource WHERE operation_id=? ORDER BY sha256)
                """, [operation])
            guard document == checkpoint.id, saved == manifest,
                  try db.query("SELECT revision FROM operation WHERE id=?", [operation]) == String(checkpoint.revision),
                  try db.query("SELECT lower(hex(checkpoint_sha256)) FROM operation WHERE id=?", [operation]) == checkpoint.storedHash,
                  try db.query("SELECT lower(hex(source_sha256)) FROM operation WHERE id=?", [operation]) == checkpoint.sourceHash
            else { throw Admission.conflict }
            if checkpoint.segmented {
                try verifySegmentedBody(db, checkpoint)
            } else {
                let savedCheckpoint = try db.query("SELECT CAST(checkpoint AS TEXT) FROM document WHERE id=?", [checkpoint.id])
                let savedSource = try db.query("SELECT CAST(original AS TEXT) FROM legacy_source WHERE document_id=?", [checkpoint.id])
                guard savedCheckpoint.map({ Data($0.utf8) }) == checkpoint.canonical,
                      savedSource.map({ Data($0.utf8) }) == checkpoint.source
                else { throw Admission.repairRequired }
            }
            for resource in resources {
                guard try db.query("SELECT size FROM resource WHERE sha256=?", [resource.sha]) == String(resource.payload.count)
                else { throw Admission.repairRequired }
                try resource.validate()
            }
            return true
        }
        return false
    }
    func verifyPending(_ connection: DB) throws {
        let identity = try connection.query("SELECT identity FROM import_task WHERE operation_id=?", [operation])
        let pinned = try connection.query("""
            SELECT coalesce(group_concat(sha256 || ':' || size, ','), '') FROM
                (SELECT sha256,size FROM import_task_resource WHERE operation_id=? ORDER BY sha256)
            """, [operation])
        let expected = resources.map { "\($0.sha):\($0.payload.count)" }.joined(separator: ",")
        guard identity == taskIdentity, pinned == expected else { throw Admission.conflict }
    }

    func requestCancellation(_ connection: DB, attempt: String) throws -> String {
        try immediate(connection) {
            if try replay(connection) { return "ALREADY_COMMITTED" }
            try verifyPending(connection)
            guard try connection.query("SELECT active_attempt FROM import_task WHERE operation_id=?", [operation]) == attempt
            else { return "STALE_ATTEMPT" }
            if try connection.query("SELECT cancel_state FROM import_task WHERE operation_id=?", [operation]) == "cancelled" {
                return "CANCELLED"
            }
            try connection.exec("UPDATE import_task SET cancel_state='requested' WHERE operation_id=?", [operation])
            return "CANCEL_REQUESTED"
        }
    }

    func acknowledgeCancellation() throws -> Bool {
        let state = try db.query("SELECT cancel_state FROM import_task WHERE operation_id=?", [operation])
        if state == "requested" {
            try db.exec("UPDATE import_task SET cancel_state='cancelled' WHERE operation_id=?", [operation])
            return true
        }
        return state == "cancelled"
    }

    if stage == "cancel-request" || stage == "cancel-stale" {
        return try requestCancellation(db, attempt: stage == "cancel-stale" ? "stale" : "first")
    }
    let initialStatus: String? = try immediate(db) {
        if try replay(db) { return "REPLAYED" }
        if try db.query("SELECT identity FROM import_task WHERE operation_id=?", [operation]) != nil {
            try verifyPending(db)
        } else {
            try require(db.query("SELECT id FROM document WHERE id=?", [checkpoint.id]) == nil)
            try db.exec("INSERT INTO import_task(operation_id,document_id,identity) VALUES(?,?,?)", [operation, checkpoint.id, taskIdentity])
            for resource in resources {
                try db.exec("INSERT INTO import_task_resource VALUES(?,?,?)",
                            [operation, resource.sha, String(resource.payload.count)])
            }
        }
        return try acknowledgeCancellation() ? "CANCELLED" : nil
    }
    if let initialStatus { return initialStatus }
    for resource in resources {
        try resource.publish(in: folder, failSync: stage == "resource-file-sync-failure")
        // An earlier process may have published the file without synchronizing its directory.
        try syncDirectory(resource.target.deletingLastPathComponent())
        try syncDirectory(folder)
        if stage == "resource-published" { try stop(at: stage, folder: folder) }
        if stage == "cancel-live" {
            // A separate SQLite connection records intent while this producer still owns its task.
            let client = try openWriter(folder.appendingPathComponent("checkpoint.sqlite"))
            defer { client.close() }
            try require(requestCancellation(client, attempt: "first") == "CANCEL_REQUESTED")
            try require(client.query("SELECT cancel_state FROM import_task WHERE operation_id=?", [operation]) == "requested")
            try verifyPending(client)
            break
        }
    }
    let finalStatus = try immediate(db) {
        if try replay(db) { return "REPLAYED" }
        try verifyPending(db)
        if try acknowledgeCancellation() { return "CANCELLED" }
        try record(db, operation, checkpoint, folder: folder, stage: stage)
        for resource in resources {
            try resource.validate()
            let size = String(resource.payload.count)
            try db.exec("INSERT INTO resource VALUES(?,?) ON CONFLICT(sha256) DO NOTHING", [resource.sha, size])
            try require(db.query("SELECT size FROM resource WHERE sha256=?", [resource.sha]) == size)
            try db.exec("INSERT INTO operation_resource VALUES(?,?)", [operation, resource.sha])
        }
        try db.exec("DELETE FROM import_task WHERE operation_id=?", [operation])
        if stage == "before-commit" { try stop(at: stage, folder: folder) }
        return "COMMITTED"
    }
    if finalStatus == "COMMITTED" && stage == "after-commit" { try stop(at: stage, folder: folder) }
    return finalStatus
}

private func attachmentIdentity(_ file: URL, _ resource: Resource) throws -> String? {
    var info = stat()
    if lstat(file.path, &info) != 0 {
        if errno == ENOENT { return nil }
        throw Admission.repairRequired
    }
    guard info.st_mode & mode_t(S_IFMT) == mode_t(S_IFREG),
          info.st_size == resource.payload.count, try Data(contentsOf: file) == resource.payload
    else { throw Admission.repairRequired }
    return "\(info.st_dev):\(info.st_ino)"
}

private func retirementStep(_ db: DB, _ folder: URL, _ resource: Resource, stage: String) throws -> String {
    let source = resource.target
    let tombstone = folder.appendingPathComponent("retire-tombstone")
    let key = [resource.sha]
    func state(_ connection: DB) throws -> String? {
        try connection.query("SELECT state FROM retirement WHERE sha256=?", key)
    }
    func reservedIdentity(_ connection: DB) throws -> String {
        guard let identity = try connection.query("SELECT identity FROM retirement WHERE sha256=?", key)
        else { throw ProbeFailure.invariant }
        return identity
    }
    func retire(_ connection: DB) throws -> String {
        let reserved = try immediate(connection) {
            if try state(connection) != nil { return true }
            let guardQuery = """
                SELECT EXISTS(SELECT 1 FROM resource WHERE sha256=?)
                    OR EXISTS(SELECT 1 FROM retirement_reader WHERE sha256=?)
                    OR EXISTS(SELECT 1 FROM import_task_resource r JOIN import_task t USING (operation_id)
                              WHERE r.sha256=? AND t.cancel_state<>'cancelled')
                """
            if try connection.query(guardQuery, [resource.sha, resource.sha, resource.sha]) == "1" { return false }
            guard let identity = try attachmentIdentity(source, resource),
                  try attachmentIdentity(tombstone, resource) == nil else { throw Admission.repairRequired }
            try connection.exec("INSERT INTO retirement VALUES(?,'retiring',?)", [resource.sha, identity])
            return true
        }
        if !reserved { return "PROTECTED" }
        if stage == "retire-reserved" { try stop(at: stage, folder: folder) }
        try immediate(connection) {
            guard try state(connection) == "retiring" else { return }
            let expected = try reservedIdentity(connection)
            if try attachmentIdentity(source, resource) == expected,
               try attachmentIdentity(tombstone, resource) == nil {
                guard renamex_np(source.path, tombstone.path, UInt32(RENAME_EXCL)) == 0
                else { throw Admission.repairRequired }
                if stage == "retire-moved" { try stop(at: stage, folder: folder) }
            }
            guard try attachmentIdentity(source, resource) == nil,
                  try attachmentIdentity(tombstone, resource) == expected else { throw Admission.repairRequired }
            try syncDirectory(source.deletingLastPathComponent())
            try syncDirectory(stage == "retire-move-sync-failure" ? tombstone : folder)
            try connection.exec("UPDATE retirement SET state='delete-pending' WHERE sha256=?", key)
        }
        if stage == "retire-delete-pending" { try stop(at: stage, folder: folder) }
        return try immediate(connection) {
            guard try attachmentIdentity(source, resource) == nil else { throw Admission.repairRequired }
            let moved = try attachmentIdentity(tombstone, resource)
            if try state(connection) == "retired" {
                guard moved == nil else { throw Admission.repairRequired }
                return "RETIRED"
            }
            try require(state(connection) == "delete-pending")
            if let moved {
                guard moved == (try reservedIdentity(connection)) else { throw Admission.repairRequired }
                try FileManager.default.removeItem(at: tombstone)
                if stage == "retire-unlinked" { try stop(at: stage, folder: folder) }
            }
            // An absent tombstone still requires synchronizing its directory before the receipt.
            let directory = stage == "retire-unlink-sync-failure" ? folder.appendingPathComponent("legacy.ncp") : folder
            try syncDirectory(directory)
            try connection.exec("UPDATE retirement SET state='retired' WHERE sha256=?", key)
            return "RETIRED"
        }
    }

    switch stage {
    case "retire-pin":
        let pinned = try immediate(db) {
            if try state(db) != nil { return false }
            guard try attachmentIdentity(source, resource) != nil else { throw Admission.repairRequired }
            try db.exec("INSERT INTO retirement_reader VALUES(?,'reader-new')", key)
            return true
        }
        if !pinned { return "RESOURCE_NOT_AVAILABLE" }
        let reader = try FileHandle(forReadingFrom: source)
        defer { try? reader.close() }
        let collector = try openWriter(folder.appendingPathComponent("checkpoint.sqlite"))
        defer { collector.close() }
        try require(retire(collector) == "PROTECTED" && reader.readToEnd() == resource.payload)
        return "PINNED"
    case "retire-release", "retire-stale-release":
        return try immediate(db) {
            let owner = stage == "retire-release" ? "reader-new" : "reader-old"
            try db.exec("DELETE FROM retirement_reader WHERE sha256=? AND owner=?", [resource.sha, owner])
            return sqlite3_changes(db.handle) == 1 ? "RELEASED" : "STALE_READER"
        }
    default:
        return try retire(db)
    }
}

private let readerLockName = "snapshot-owner.lock"
private let readerOwnerPrefix = "snapshot-reader/"

private enum ReaderLockUnavailable: String, Error {
    case identityUnknown = "LOCK_IDENTITY_UNKNOWN"
    case busy = "OWNER_BUSY"
}

private func lockIdentity(_ metadata: stat) -> String {
    "\(metadata.st_dev):\(metadata.st_ino)"
}

private func withReaderLock<T>(_ db: DB, folder: URL, _ body: () throws -> T) throws -> T {
    let path = folder.appendingPathComponent(readerLockName).path
    let fd = open(path, O_RDWR | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK)
    guard fd >= 0 else { throw ReaderLockUnavailable.identityUnknown }
    defer { close(fd) }
    var opened = stat()
    guard fstat(fd, &opened) == 0, opened.st_mode & mode_t(S_IFMT) == mode_t(S_IFREG),
          try db.query("SELECT identity FROM retirement_reader_scope") == lockIdentity(opened)
    else { throw ReaderLockUnavailable.identityUnknown }
    if flock(fd, LOCK_EX | LOCK_NB) != 0 {
        guard errno == EWOULDBLOCK else { throw ReaderLockUnavailable.identityUnknown }
        throw ReaderLockUnavailable.busy
    }
    var named = stat()
    guard lstat(path, &named) == 0, lockIdentity(named) == lockIdentity(opened)
    else { throw ReaderLockUnavailable.identityUnknown }
    return try body()
}

private func recoverPins(_ db: DB, folder: URL) throws -> String {
    do {
        return try withReaderLock(db, folder: folder) {
            try immediate(db) {
                try db.exec("DELETE FROM retirement_reader WHERE substr(owner,1,?)=?",
                            [String(readerOwnerPrefix.utf8.count), readerOwnerPrefix])
                return "RECOVERED_\(sqlite3_changes(db.handle))"
            }
        }
    } catch let error as ReaderLockUnavailable {
        return error.rawValue
    }
}

private func stopPinnedReader(_ db: DB, folder: URL, resource: Resource) throws -> Never {
    try withReaderLock(db, folder: folder) {
        let owner = readerOwnerPrefix + UUID().uuidString.lowercased()
        try immediate(db) {
            try require(db.query("SELECT 1 FROM retirement WHERE sha256=?", [resource.sha]) == nil)
            try resource.validate()
            try db.exec("INSERT INTO retirement_reader VALUES(?,?)", [resource.sha, owner])
        }
        let asset = try FileHandle(forReadingFrom: resource.target)
        defer { try? asset.close() }
        try require(asset.readToEnd() == resource.payload)
        let evidence: [String: Any] = ["pid": getpid(), "owner": owner, "resource_sha256": resource.sha]
        let ready = try JSONSerialization.data(withJSONObject: evidence, options: [.sortedKeys])
        try ready.write(to: folder.appendingPathComponent("reader-ready.json"), options: .atomic)
        let proceed = folder.appendingPathComponent("reader-proceed")
        let deadline = ProcessInfo.processInfo.systemUptime + 30
        while !FileManager.default.fileExists(atPath: proceed.path) && ProcessInfo.processInfo.systemUptime < deadline {
            usleep(25_000)
        }
        try require(FileManager.default.fileExists(atPath: proceed.path))
        try stop(at: "reader-cut", folder: folder, evidence: evidence)
    }
}

#if !DEV041_APP
@main
#endif
struct SqliteJointCheckpoint {
#if !DEV041_APP
    static func main() {
        do { try runCLI() }
        catch { fputs("Synthetic joint checkpoint failed: \(error)\n", stderr); exit(2) }
    }

    private static func runCLI() throws {
        let args = CommandLine.arguments
        try require(args.count == 3)
        let stage = args[2]
        let folder = URL(fileURLWithPath: args[1]).standardizedFileURL
        let parent = folder.deletingLastPathComponent()
        if stage == "reader-recover" {
            try require(parent.lastPathComponent == "Caches"
                        && parent.deletingLastPathComponent().lastPathComponent == "Library"
                        && folder.lastPathComponent == "dev041-apple-reader-recovery")
        } else {
            try require(parent.lastPathComponent == "build" && folder.lastPathComponent.hasPrefix("dev041-apple-"))
        }
        try emitJoint(run(folder: folder, stage: stage), folder: folder)
    }
#endif

#if DEV041_APP
    static func runApp() throws {
        let args = CommandLine.arguments
        try require(args.count == 4 && args[1] == "--dev041-stage")
        guard let bundle = Bundle.main.bundleIdentifier,
              bundle.hasPrefix("dev.notecore.probes.sqlitejointapple.") else { throw ProbeFailure.invariant }
        let home = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
        let fixture = args[3]
        try require(["dev041-apple-joint", "dev041-apple-cancel-stopped", "dev041-apple-cancel-live",
                     "dev041-apple-reader-recovery"].contains(fixture))
        let folder = home.appendingPathComponent("Library/Caches", isDirectory: true)
            .appendingPathComponent(fixture, isDirectory: true)
        try emitJoint(run(folder: folder, stage: args[2]), folder: folder)
    }
#endif

    private static func run(folder: URL, stage: String) throws -> [String: Any] {
        try require(["init", "first-segment", "archive-alias", "archive-corrupt", "resource-published", "resource-file-sync-failure", "before-commit", "after-commit", "replay", "conflict",
                     "cancel-request", "cancel-stale", "cancel-live", "retire", "retire-pin", "retire-release",
                     "retire-stale-release", "retire-reserved", "retire-moved", "retire-delete-pending",
                     "retire-unlinked", "retire-move-sync-failure", "retire-unlink-sync-failure",
                     "reader-cut", "reader-recover"].contains(stage))
        try require(String(contentsOf: folder.appendingPathComponent(".fixture-scope"), encoding: .utf8) == "dev041-apple")
        let segmented = FileManager.default.fileExists(atPath: folder.appendingPathComponent(".segmented").path)
        let database = folder.appendingPathComponent("checkpoint.sqlite")
        try require(FileManager.default.fileExists(atPath: database.path) == (stage != "init"))
        let db = try openWriter(database)
        defer { db.close() }
        var result: [String: Any] = ["stage": stage, "pid": getpid(), "sqlite": String(cString: sqlite3_libversion())]
        if stage == "init" {
            let lock = folder.appendingPathComponent(readerLockName)
            let fd = open(lock.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, mode_t(0o600))
            try require(fd >= 0)
            var metadata = stat()
            let measured = fstat(fd, &metadata)
            try require(close(fd) == 0 && measured == 0)
            let statements = try JSONDecoder().decode([String].self, from: Data(contentsOf: folder.appendingPathComponent("schema.json")))
            let checkpoint = try Checkpoint(folder.appendingPathComponent("existing.ncp"), segmented: segmented)
            try immediate(db) {
                for statement in statements { try db.exec(statement) }
                try db.exec("ALTER TABLE import_task ADD COLUMN active_attempt TEXT NOT NULL DEFAULT 'first'")
                try db.exec("ALTER TABLE import_task ADD COLUMN cancel_state TEXT NOT NULL DEFAULT 'active'")
                try db.exec("CREATE TABLE retirement(sha256 TEXT PRIMARY KEY, state TEXT NOT NULL, identity TEXT NOT NULL)")
                try db.exec("CREATE TABLE retirement_reader(sha256 TEXT, owner TEXT, PRIMARY KEY(sha256,owner))")
                try db.exec("CREATE TABLE retirement_reader_scope(identity TEXT NOT NULL)")
                try db.exec("INSERT INTO retirement_reader_scope VALUES(?)", [lockIdentity(metadata)])
                try db.exec(segmented ? "PRAGMA user_version=3" : "PRAGMA user_version=2")
                try record(db, "existing", checkpoint, folder: folder, stage: stage)
            }
            result["status"] = "SEEDED"
        } else {
            try require(db.number("PRAGMA user_version") == (segmented ? 3 : 2))
            let input = stage == "archive-alias" ? "legacy-alias.ncp" : "legacy.ncp"
            let checkpoint = try Checkpoint(folder.appendingPathComponent(input), segmented: segmented)
            let targets = folder.appendingPathComponent("resources")
            try FileManager.default.createDirectory(at: targets, withIntermediateDirectories: true)
            let files = stage == "conflict" ? ["resource-a.bin"] : ["resource-a.bin", "resource-b.bin"]
            let resources = try files.map { try Resource(folder: targets, source: folder.appendingPathComponent($0)) }
                .sorted { $0.sha < $1.sha }
            do {
                if stage == "archive-corrupt" {
                    try require(segmented)
                    try db.exec("UPDATE legacy_source SET original=zeroblob(length(original)) WHERE document_id=?", [checkpoint.id])
                    result["status"] = "ARCHIVE_DAMAGED"
                } else if stage == "reader-cut" {
                    try stopPinnedReader(db, folder: folder, resource: resources[0])
                } else if stage == "reader-recover" {
                    result["status"] = try recoverPins(db, folder: folder)
                } else if stage.hasPrefix("retire") {
                    result["status"] = try retirementStep(db, folder, resources[0], stage: stage)
                } else {
                    result["status"] = try importCheckpoint(db, folder, checkpoint, resources, stage: stage)
                }
            } catch Admission.conflict { result["status"] = "OPERATION_CONFLICT" }
            catch Admission.repairRequired { result["status"] = "REPAIR_REQUIRED" }
            catch Admission.directorySyncFailed(let code) {
                result["status"] = "DIRECTORY_SYNC_FAILED"
                result["directory_sync_errno"] = code
            }
            catch Admission.fileStageSyncFailed(let code) {
                result["status"] = "STAGING_FAILED"
                if let code { result["stage_sync_errno"] = code }
            }
        }
        return result
    }
}
