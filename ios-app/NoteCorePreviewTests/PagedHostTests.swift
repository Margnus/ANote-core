import CryptoKit
import ImageIO
import PDFKit
import PhotosUI
import SQLite3
import UniformTypeIdentifiers
import XCTest
import UIKit
import SwiftUI
import NoteCanvasPrototype
@testable import NoteCorePreview

/// Runs in the real iOS app host. API/file/render tests, not UI taps or real Pencil evidence.
final class PagedHostTests: XCTestCase {
    @MainActor func testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let originalColor: Int32 = 0x7f123456
        XCTAssertTrue(note.selectPen(argb: originalColor, width: 6, kind: .highlighter))
        XCTAssertTrue(note.beginStroke(x: 1.25, y: 2.5, pressure: 0.25, timeMicros: 1))
        XCTAssertTrue(note.endStroke(x: 3.5, y: 4.75, pressure: 0.75, timeMicros: 2))
        let expected = try note.capture().encode()
        model.changed(); model.close()
        try await eventually("original highlighter write is acknowledged") {
            model.current == nil && model.ownerRetirementStatus.pendingWrites == 0
        }
        let file = dir.appendingPathComponent(note.documentId + ".ncp")
        XCTAssertEqual(try storedText(file), expected)
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("original highlighter owner retires") { model.ownerRetirementStatus.phase == .retired }
        let fresh = PreviewModel(directory: dir)
        fresh.open(note.documentId)
        try await eventually("fresh model reads highlighter from disk") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        XCTAssertEqual(try reopened.capture().encode(), expected)
        XCTAssertEqual(reopened.totalStrokeCount, 1)
        let stroke = reopened.stroke(index: 0)
        XCTAssertEqual(stroke.brush.kind, .highlighter)
        XCTAssertEqual(stroke.brush.argb, originalColor)
        XCTAssertEqual(stroke.brush.width, 6)
        XCTAssertEqual(stroke.samples.size, 2)
        fresh.close()
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh highlighter owner retires") { fresh.ownerRetirementStatus.phase == .retired }
        XCTAssertEqual(try storedBytes(file), Data(expected.utf8))
    }

    @MainActor func testOriginalModelSourceCheckpointSurvivesSqliteRollback() async throws {
        let (pendingBytes, canonicalBytes) = try androidViewWorkerFiles()
        let checkpoint = try PreviewRecoveryCodec.shared.decode(text: String(decoding: pendingBytes, as: UTF8.self))
        let folder = directory()
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = folder.appendingPathComponent(checkpoint.documentId + ".ncp")
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        defer { release.signal() }
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
            historyEntries: 128, historyBytes: 0, inputBytes: 2248)
        let model = PreviewModel(directory: folder, documentBudget: budget, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite {
                entered.signal()
                release.wait()
            }
        })
        try model.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
        let source = try XCTUnwrap(model.current)
        XCTAssertTrue(model.save())
        var writing = false
        try await eventually("source worker reaches atomic write") {
            if !writing { writing = entered.wait(timeout: .now()) == .success }
            return writing
        }
        model.close()
        XCTAssertTrue(model.current === source)
        XCTAssertTrue(source.captureRecovery().sameContent(other: checkpoint))
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        release.signal()
        try await eventually("source file receipt drains ledger") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try storedBytes(file), pendingBytes)
        model.close()
        XCTAssertNil(model.current)
        XCTAssertFalse(source.retryPendingStroke())
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("source owner retires before SQLite recovery") { model.ownerRetirementStatus.phase == .retired }

        func recoveredCanonical(_ nonce: String) throws -> Data {
            let decoded = try PreviewRecoveryCodec.shared.decode(text: storedText(file))
            let result = PagedPreviewNotebook.companion.openRecovery(snapshot: decoded, sessionNonce: nonce,
                budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
                    journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
                    historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2248),
                ownerCheck: { precondition(Thread.isMainThread) })
            let recovered = try XCTUnwrap(result.notebook)
            XCTAssertTrue(recovered.retryPendingStroke())
            XCTAssertTrue(recovered.retryPendingStroke())
            XCTAssertEqual(recovered.totalStrokeCount, 1)
            XCTAssertEqual(recovered.changeVersion, checkpoint.version + 1)
            let canonical = Data(try recovered.capture().encode().utf8)
            XCTAssertTrue(recovered.retire())
            return canonical
        }
        XCTAssertEqual(try recoveredCanonical("first-sqlite-attempt"), canonicalBytes)
        let database = folder.appendingPathComponent("isolated.sqlite")
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(database.path, &db), SQLITE_OK)
        defer { if let db { sqlite3_close_v2(db) } }
        func execute(_ sql: String) throws {
            guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else {
                throw NSError(domain: "SQLiteSourceHandoffTest", code: Int(sqlite3_errcode(db)))
            }
        }
        func scalar(_ sql: String) throws -> String {
            var statement: OpaquePointer?
            XCTAssertEqual(sqlite3_prepare_v2(db, sql, -1, &statement, nil), SQLITE_OK)
            defer { sqlite3_finalize(statement) }
            guard sqlite3_step(statement) == SQLITE_ROW, let value = sqlite3_column_text(statement, 0) else {
                throw NSError(domain: "SQLiteSourceHandoffTest", code: Int(sqlite3_errcode(db)))
            }
            return String(cString: value)
        }
        try execute("PRAGMA journal_mode=WAL")
        try execute("PRAGMA synchronous=FULL")
        XCTAssertEqual(try scalar("PRAGMA journal_mode"), "wal")
        XCTAssertEqual(try scalar("PRAGMA synchronous"), "2")
        try execute("CREATE TABLE migration(op TEXT PRIMARY KEY NOT NULL, original BLOB NOT NULL, canonical BLOB NOT NULL)")
        func insertMigration() throws {
            var statement: OpaquePointer?
            XCTAssertEqual(sqlite3_prepare_v2(db, "INSERT INTO migration VALUES('source-import',?,?)", -1, &statement, nil), SQLITE_OK)
            defer { sqlite3_finalize(statement) }
            let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
            for (index, bytes) in [pendingBytes, canonicalBytes].enumerated() {
                let bound = bytes.withUnsafeBytes {
                    sqlite3_bind_blob(statement, Int32(index + 1), $0.baseAddress, Int32($0.count), transient)
                }
                XCTAssertEqual(bound, SQLITE_OK)
            }
            XCTAssertEqual(sqlite3_step(statement), SQLITE_DONE)
        }
        try execute("BEGIN IMMEDIATE")
        try insertMigration()
        try execute("ROLLBACK")
        XCTAssertEqual(try scalar("SELECT count(*) FROM migration"), "0")
        XCTAssertEqual(try storedBytes(file), pendingBytes)
        XCTAssertEqual(try recoveredCanonical("retry-after-sqlite-rollback"), canonicalBytes)
        try execute("BEGIN IMMEDIATE")
        try insertMigration()
        try execute("COMMIT")
        XCTAssertEqual(sqlite3_close_v2(db), SQLITE_OK)
        db = nil
        XCTAssertEqual(sqlite3_open_v2(database.path, &db, SQLITE_OPEN_READONLY, nil), SQLITE_OK)
        XCTAssertEqual(try scalar("SELECT lower(hex(original)) FROM migration WHERE op='source-import'"),
                       pendingBytes.map { String(format: "%02x", $0) }.joined())
        XCTAssertEqual(try scalar("SELECT lower(hex(canonical)) FROM migration WHERE op='source-import'"),
                       canonicalBytes.map { String(format: "%02x", $0) }.joined())
        XCTAssertEqual(try scalar("PRAGMA quick_check"), "ok")
        XCTAssertEqual(try storedBytes(file), pendingBytes)
    }

    @MainActor func testInvalidLocalFileIdentityRefusesBeforeIOAndPreservesCurrentInput() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let invalid = ["../outside", "a/b", "", "local\n", "local\r", "local\r\n", "local\u{2028}", "中文😀", String(repeating: "x", count: 129)]
        let valid = ["A0-z", String(repeating: "x", count: 128)]
        for id in invalid { XCTAssertFalse(PreviewFileIO.isLocalDocumentId(id)) }
        for id in valid {
            XCTAssertTrue(PreviewFileIO.isLocalDocumentId(id))
            let encoded = "NCPREVIEW\t2\nD\t\(id)\tlocal\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
            try Data(encoded.utf8).write(to: dir.appendingPathComponent(id + ".ncp"))
        }
        let ignored = dir.appendingPathComponent("ignored\n.ncp"), original = Data("keep ignored original".utf8)
        try original.write(to: ignored)
        XCTAssertEqual(Set(try PreviewFileIO.catalog(dir).map { $0.deletingPathExtension().lastPathComponent }), Set(valid))
        let readLock = NSLock(); var reads = 0, called = false
        let model = PreviewModel(directory: dir, beforeOpenRead: { readLock.withLock { reads += 1 } })
        for id in invalid {
            model.open(id)
            XCTAssertNil(model.current); XCTAssertEqual(model.status, "笔记身份不适用于本机文件，原文件已保留")
        }
        model.create()
        let note = try XCTUnwrap(model.current)
        try await eventually("original creation saves") { model.ownerRetirementStatus.pendingWrites == 0 }
        let root = note.snapshot()
        XCTAssertTrue(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        XCTAssertTrue(note.appendStroke(x: 3, y: 4, pressure: 0.5, timeMicros: 2))
        let operation = note.activeInputOperationId, bytes = note.inputReservedByteCharge
        for id in invalid {
            model.openForEditor(id) { _ in called = true }
            XCTAssertTrue(model.current === note); XCTAssertTrue(note.snapshot() === root)
            XCTAssertEqual(model.status, "笔记身份不适用于本机文件，原文件已保留")
            XCTAssertEqual(note.activeInputOperationId, operation); XCTAssertEqual(note.inputReservedByteCharge, bytes)
            XCTAssertTrue(note.hasActiveStroke); XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 0)
        }
        XCTAssertFalse(called); XCTAssertEqual(readLock.withLock { reads }, 0)
        XCTAssertTrue(note.endStroke(x: 5, y: 6, pressure: 0.5, timeMicros: 3))
        XCTAssertEqual(note.pointCount(index: 0), 3); model.changed()
        try await eventually("original owner still saves accepted input") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.close()
        model.open(valid[1]); try await eventually("valid maximum-length identity opens") { model.current?.documentId == valid[1] }
        XCTAssertEqual(readLock.withLock { reads }, 1); model.close()
        XCTAssertEqual(try Data(contentsOf: ignored), original)
        let unicode = PagedPreviewNotebook.companion.createValidated(documentId: "中文😀", title: "canonical", sessionNonce: "unicode",
            width: 595, height: 842, paper: .blank, budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024,
                journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024,
                historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNotNil(unicode.notebook); XCTAssertTrue(unicode.notebook?.retire() == true)
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("same original model retires") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testAtomicWriteProcessBoundary() async throws {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        let control = caches.appendingPathComponent("NoteCoreAtomicCutControl", isDirectory: true)
        let request = control.appendingPathComponent("request.json")
        guard FileManager.default.fileExists(atPath: request.path) else {
            let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let file = dir.appendingPathComponent("normal.ncp")
            try PreviewFileIO.writeUTF8("old", to: file)
            let replacement = "页🚀\u{0}" + String(repeating: "é", count: 8192)
            var reached = [PreviewWriteBoundary]()
            try PreviewFileIO.writeUTF8(replacement, to: file) { boundary in
                reached.append(boundary)
                XCTAssertEqual(try? Data(contentsOf: file), Data((boundary == .beforeAtomicWrite ? "old" : replacement).utf8))
            }
            XCTAssertEqual(reached, [.beforeAtomicWrite, .afterAtomicWrite])
            try PreviewFileIO.writeUTF8("", to: file)
            XCTAssertEqual(try Data(contentsOf: file), Data())
            return
        }
        let data = try Data(contentsOf: request)
        guard data.count <= 4096,
              let config = try JSONSerialization.jsonObject(with: data) as? [String: String],
              let identity = config["identity"], UUID(uuidString: identity) != nil,
              let name = config["boundary"], let boundary = PreviewWriteBoundary(rawValue: name),
              boundary == .beforeAtomicWrite || boundary == .afterAtomicWrite,
              let action = config["action"], ["prepare", "reopen"].contains(action) else { throw CocoaError(.fileReadCorruptFile) }
        let dir = caches.appendingPathComponent("atomic-cut-" + identity, isDirectory: true)
        let checkpoint = try windowCheckpoint(), file = dir.appendingPathComponent("pending-window.ncp")
        let old = try PagedPreviewSnapshot.companion.fromRoot(root: checkpoint.root).encode()
        let pending = try checkpoint.encode()
        if action == "prepare" {
            guard !FileManager.default.fileExists(atPath: dir.path) else { throw CocoaError(.fileWriteFileExists) }
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try PreviewFileIO.writeUTF8(old, to: file)
            try Data(old.utf8).write(to: dir.appendingPathComponent("expected-old.txt"))
            try Data(pending.utf8).write(to: dir.appendingPathComponent("expected-pending.txt"))
            let hold = DispatchSemaphore(value: 0)
            // Prevent the original save() retry from committing the synthetic pending in this owner.
            let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024,
                journalEntries: 4096, journalBytes: 32*1024*1024, identityBytes: 4*1024*1024,
                historyEntries: 128, historyBytes: 0, inputBytes: 2*1024*1024)
            var model: PreviewModel!
            model = PreviewModel(directory: dir, documentBudget: budget, observeWriteBoundary: { reached in
                guard reached == boundary else { return }
                DispatchQueue.main.async {
                    precondition(model.current?.hasPendingStroke == true && model.ownerRetirementStatus.pendingWrites == 1)
                    precondition(model.status.hasPrefix("正在保存") && model.current!.captureRecovery().sameContent(other: checkpoint))
                    let marker: [String: Any] = ["pid": ProcessInfo.processInfo.processIdentifier, "boundary": name,
                        "pending_writes": 1, "status": model.status, "has_pending": true, "worker_returned": false]
                    try! JSONSerialization.data(withJSONObject: marker).write(to: dir.appendingPathComponent("ready.json"), options: .atomic)
                }
                hold.wait() // No timeout or synthetic ACK; only external process termination ends this wait.
            })
            try model.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
            XCTAssertTrue(model.save())
            while true { try await Task.sleep(nanoseconds: 100_000_000) }
        }
        let ready = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("ready.json"))) as? [String: Any])
        let previous = try XCTUnwrap(ready["pid"] as? Int)
        XCTAssertNotEqual(previous, Int(ProcessInfo.processInfo.processIdentifier))
        let model = PreviewModel(directory: dir)
        model.open("pending-window")
        try await eventually("fresh process original Model opens actual file") { model.current != nil }
        let note = try XCTUnwrap(model.current), recover = boundary == .afterAtomicWrite
        XCTAssertEqual(note.hasPendingStroke, recover); XCTAssertEqual(note.totalStrokeCount, 0)
        let expected = try recover ? checkpoint : PagedPreviewSnapshot.companion.fromRoot(root: checkpoint.root)
        XCTAssertTrue(note.captureRecovery().sameContent(other: expected))
        if recover {
            XCTAssertTrue(note.retryPendingStroke()); XCTAssertEqual(note.changeVersion, 1); XCTAssertEqual(note.totalStrokeCount, 1)
            XCTAssertTrue(note.retryPendingStroke()); XCTAssertEqual(note.changeVersion, 1); XCTAssertEqual(note.totalStrokeCount, 1)
        }
        let content = note.captureRecovery()
        XCTAssertTrue(model.save())
        try await eventually("fresh original owner confirms completed content") { model.ownerRetirementStatus.pendingWrites == 0 }
        guard case .opened(let actual) = try PreviewStore(dir).open(note.documentId) else { throw CocoaError(.fileReadCorruptFile) }
        XCTAssertNil(actual.pending); XCTAssertTrue(actual.sameContent(other: content))
        XCTAssertEqual(actual.root.scene.objectCount, recover ? 1 : 0)
        model.close(); XCTAssertNil(model.current); XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("fresh original worker and owner retire") { model.ownerRetirementStatus.phase == .retired }
        let result: [String: Any] = ["previous_pid": previous, "pid": ProcessInfo.processInfo.processIdentifier,
            "boundary": name, "recovered_pending": recover, "revision": actual.version,
            "committed_strokes": actual.root.scene.objectCount, "same_content_after_save": true, "owner_retired": true]
        try JSONSerialization.data(withJSONObject: result).write(to: control.appendingPathComponent("result.json"), options: .atomic)
        // Only successful original retirement permits fixture removal. Failures remain available for diagnosis.
        if model.ownerRetirementStatus.phase == .retired && testRun?.failureCount == 0 { try FileManager.default.removeItem(at: dir) }
    }
    @MainActor func testCapturedStrokeTraversalRemainsImmutableAfterPageUndoAndRetirement() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.beginStroke(x: 10, y: 20, pressure: 0.25, timeMicros: 1))
        let active = note.activeInputOperationId, charge = note.inputReservedByteCharge
        for index in [Int32.min, -1, 1, Int32.max] {
            XCTAssertNil(note.pageAt(index: index))
            XCTAssertNil(note.snapshot().pageAt(index: index))
            XCTAssertNil(note.strokeAt(index: index))
        }
        XCTAssertNil(note.strokeAt(index: 0))
        XCTAssertEqual(note.activeInputOperationId, active)
        XCTAssertEqual(note.inputReservedByteCharge, charge)
        XCTAssertNil(note.lastFailure)
        XCTAssertTrue(note.endStroke(x: 30, y: 40, pressure: 0.75, timeMicros: 2))
        let page = note.currentPageId, stroke = try XCTUnwrap(note.strokeAt(index: 0)), samples = stroke.samples
        let snapshot = note.capture(), encoded = try snapshot.encode()
        XCTAssertTrue(note.pageAt(index: 0) === snapshot.root.pageAt(index: 0))
        XCTAssertTrue(note.insertPage()); XCTAssertEqual(note.strokeCount, 0)
        XCTAssertNil(note.strokeAt(index: 0))
        XCTAssertTrue(note.selectPage(id: page)); XCTAssertTrue(note.stroke(index: 0) === stroke)
        XCTAssertTrue(note.undo()); XCTAssertEqual(note.strokeCount, 1)
        XCTAssertTrue(note.undo()); XCTAssertEqual(note.strokeCount, 0)
        model.close(); XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("read traversal owner retires through original writes") { model.ownerRetirementStatus.phase == .retired }
        XCTAssertEqual(try snapshot.encode(), encoded)
        var points = [(Double, Double, Float, Int64)]()
        for index in 0..<samples.size {
            let point = try XCTUnwrap(samples.sampleAt(index: index))
            points.append((point.x, point.y, point.pressure, point.timeMicros))
        }
        for index in [Int32.min, -1, samples.size, Int32.max] { XCTAssertNil(samples.sampleAt(index: index)) }
        XCTAssertEqual(points.count, 2); XCTAssertEqual(points[0].0, 10); XCTAssertEqual(points[1].1, 40)
        XCTAssertEqual(points[0].2, 0.25); XCTAssertEqual(points[1].3, 2)
    }
    @MainActor func testRawBudgetFailuresDoNotTrapAndPreviewStillChecksPolicy() async throws {
        XCTAssertThrowsError(try DocumentBudget(maxPages: 0, maxObjects: 10, liveBytes: 1024,
            journalEntries: 1, journalBytes: 1024, identityBytes: 1024,
            historyEntries: 1, historyBytes: 1024, inputBytes: 1024))
        func validate(pages: Int32 = 128, objects: Int32 = 5000, live: Int64 = 8*1024*1024,
                      journal: Int32 = 128, journalBytes: Int64 = 8*1024*1024, identity: Int64 = 2*1024*1024,
                      history: Int32 = 128, historyBytes: Int64 = 8*1024*1024, input: Int64 = 2*1024*1024) -> DocumentBudgetCreation {
            DocumentBudget.companion.validated(maxPages: pages, maxObjects: objects, liveBytes: live,
                journalEntries: journal, journalBytes: journalBytes, identityBytes: identity,
                historyEntries: history, historyBytes: historyBytes, inputBytes: input)
        }
        let failures: [(DocumentBudgetCreation, DocumentBudgetFailure)] = [
            (validate(pages: 0), .maxPages), (validate(pages: 4097), .maxPages),
            (validate(objects: Int32.max), .maxObjects), (validate(live: Int64.min), .liveBytes),
            (validate(journal: 0), .journalEntries), (validate(journalBytes: -1), .journalBytes),
            (validate(identity: -1), .identityBytes), (validate(history: 16385), .historyEntries),
            (validate(historyBytes: -1), .historyBytes), (validate(input: -1), .inputBytes)]
        for (result, reason) in failures { XCTAssertNil(result.budget); XCTAssertEqual(result.failure, reason) }
        let zero = try XCTUnwrap(validate(live: 0, journalBytes: 0, identity: 0, historyBytes: 0, input: 0).budget)
        XCTAssertEqual(zero.inputBytes, 0); XCTAssertEqual(zero.liveBytes, 0)
        XCTAssertThrowsError(try zero.doCopy(maxPages: zero.maxPages, maxObjects: zero.maxObjects,
            liveBytes: zero.liveBytes, journalEntries: zero.journalEntries, journalBytes: zero.journalBytes,
            identityBytes: zero.identityBytes, historyEntries: zero.historyEntries, historyBytes: zero.historyBytes,
            inputBytes: -1))
        let copied = try zero.doCopy(maxPages: zero.maxPages, maxObjects: zero.maxObjects,
            liveBytes: zero.liveBytes, journalEntries: zero.journalEntries, journalBytes: zero.journalBytes,
            identityBytes: zero.identityBytes, historyEntries: zero.historyEntries, historyBytes: zero.historyBytes,
            inputBytes: 2248)
        XCTAssertEqual(copied.inputBytes, 2248)
        XCTAssertEqual(zero.inputBytes, 0)
        let huge = try XCTUnwrap(validate(live: Int64.max, input: Int64.max).budget)
        XCTAssertEqual(huge.liveBytes, Int64.max); XCTAssertEqual(huge.inputBytes, Int64.max)
        let unsupported = PagedPreviewNotebook.companion.createValidated(documentId: "budget", title: "budget", sessionNonce: "budget",
            width: 595, height: 842, paper: .blank, budget: huge, ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(unsupported.notebook); XCTAssertEqual(unsupported.failure, .unsupportedBudget)
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        XCTAssertNotNil(model.current); model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("budget consumer drains original writes and owner") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testWindowDeparturePreservesAuthorityAndBoundsPresentationIdentities() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current), id = note.documentId
        let a = PreviewWindowState(model: model), b = PreviewWindowState(model: model)
        a.appear(); b.appear()
        XCTAssertTrue(a.current === note && b.current === note); XCTAssertEqual(model.editorCount, 2)
        XCTAssertEqual(model.beginOwnerRetirement(), .windowPending)
        model.close(); XCTAssertTrue(model.current === note)
        XCTAssertTrue(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        let input = note.activeInputOperationId
        a.cancelInput(); a.prepareExport()
        XCTAssertEqual(note.activeInputOperationId, input); XCTAssertTrue(note.hasActiveStroke)
        XCTAssertFalse(model.transferBusy); XCTAssertNil(model.exportDocument)
        XCTAssertEqual(a.leave(), .detached); XCTAssertTrue(note.hasActiveStroke)
        XCTAssertNil(a.current); XCTAssertTrue(b.current === note); XCTAssertEqual(a.leave(), .stale)
        a.create(); XCTAssertNil(a.current); XCTAssertTrue(model.current === note)
        a.open(id); XCTAssertTrue(a.current === note); XCTAssertEqual(model.editorCount, 2)
        XCTAssertEqual(a.leave(), .detached)
        XCTAssertTrue(note.endStroke(x: 3, y: 4, pressure: 0.5, timeMicros: 2)); model.changed()
        let expected = try note.capture().encode()
        XCTAssertEqual(b.leave(), .documentClosed); XCTAssertNil(model.current)
        try await eventually("last window writes through original worker") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try storedText(dir.appendingPathComponent(id + ".ncp")), expected)
        a.open(id); try await eventually("requesting library window rejoins") { a.current != nil }
        let reopened = try XCTUnwrap(a.current)
        var inputView: InkUIView? = InkUIView(note: reopened)
        inputView?.inputWindow = a; a.bindInput(try XCTUnwrap(inputView))
        inputView?.frame = CGRect(x: 0, y: 0, width: 300, height: 400); inputView?.layoutIfNeeded()
        inputView?.touchesBegan([SyntheticInkTouch(80, 3)], with: nil)
        XCTAssertTrue(reopened.hasActiveStroke)
        weak var goneInput = inputView
        inputView = nil; XCTAssertNil(goneInput)
        a.cancelInput() // Explicit cancellation uses its original operation, never ARC as a receipt.
        XCTAssertFalse(reopened.hasActiveStroke); XCTAssertEqual(reopened.inputReservedByteCharge, 0)
        XCTAssertEqual(reopened.totalStrokeCount, 1)
        var windows = [a]
        for _ in 0..<7 { let next = PreviewWindowState(model: model); next.appear(); windows.append(next) }
        XCTAssertEqual(model.editorCount, 8)
        a.appear(); XCTAssertEqual(model.editorCount, 8)
        let refused = PreviewWindowState(model: model); refused.appear()
        XCTAssertNil(refused.current); XCTAssertEqual(model.editorCount, 8)
        for window in windows { window.disappear() }
        XCTAssertEqual(model.editorCount, 0); XCTAssertTrue(model.current === reopened)
        b.appear() // B explicitly returned earlier, so appearance must stay in its library.
        XCTAssertNil(b.current); XCTAssertEqual(model.editorCount, 0)
        XCTAssertNotNil(model.createForEditor()); XCTAssertFalse(model.current === reopened)
        a.disappear(); b.disappear(); refused.disappear()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("window service retires") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testWindowPendingRecoveryRequiresOriginalWriteBeforeLastDeparture() async throws {
        let dir = directory(); try Data("blocked".utf8).write(to: dir)
        defer { try? FileManager.default.removeItem(at: dir) }
        let checkpoint = try windowCheckpoint()
        let limited = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024,
            journalEntries: 4096, journalBytes: 32*1024*1024, identityBytes: 4*1024*1024,
            historyEntries: 128, historyBytes: 0, inputBytes: 2*1024*1024)
        let model = PreviewModel(directory: dir, documentBudget: limited)
        try model.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
        let note = try XCTUnwrap(model.current)
        let a = PreviewWindowState(model: model), b = PreviewWindowState(model: model)
        a.appear(); b.appear()
        XCTAssertEqual(a.leave(), .detached); XCTAssertEqual(b.leave(), .retryRequired)
        XCTAssertTrue(note.hasPendingStroke); XCTAssertTrue(b.current === note); XCTAssertEqual(model.editorCount, 1)
        XCTAssertTrue(note.captureRecovery().sameContent(other: checkpoint))
        try await eventually("failed pending remains in original ledger") { model.ownerRetirementStatus.retryRequired == 1 }
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("original pending write confirms") { model.ownerRetirementStatus.pendingWrites == 0 }
        let file = dir.appendingPathComponent(checkpoint.documentId + ".ncp")
        XCTAssertEqual(try storedText(file), try checkpoint.encode())
        XCTAssertEqual(b.leave(), .documentClosed); XCTAssertNil(model.current)
        let restored = PreviewModel(directory: dir), window = PreviewWindowState(model: restored)
        window.appear(); window.open(checkpoint.documentId)
        try await eventually("new window session reads full checkpoint") { window.current != nil }
        let resumed = try XCTUnwrap(window.current)
        XCTAssertTrue(resumed.hasPendingStroke); XCTAssertTrue(resumed.captureRecovery().sameContent(other: checkpoint))
        XCTAssertTrue(resumed.retryPendingStroke()); XCTAssertTrue(resumed.retryPendingStroke())
        XCTAssertEqual(resumed.totalStrokeCount, 1); XCTAssertEqual(resumed.pointCount(index: 0), 3)
        XCTAssertEqual(window.leave(), .documentClosed)
        try await eventually("committed replacement writes") { restored.ownerRetirementStatus.pendingWrites == 0 }
        let canonical = try PreviewRecoveryCodec.shared.decode(text: storedText(file))
        XCTAssertNil(canonical.pending); XCTAssertEqual(canonical.root.scene.objectCount, 1)
        a.disappear(); b.disappear(); window.disappear()
        for owner in [model, restored] {
            XCTAssertEqual(owner.beginOwnerRetirement(), .started)
            try await eventually("pending window owner retires") { owner.ownerRetirementStatus.phase == .retired }
        }
    }
    @MainActor func testHostingWindowsKeepLocalNavigationThroughHierarchyReplacement() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current)
        let a = PreviewWindowState(model: model), b = PreviewWindowState(model: model)
        let wa = UIWindow(frame: CGRect(x: 0, y: 0, width: 600, height: 800))
        let wb = UIWindow(frame: CGRect(x: 0, y: 0, width: 600, height: 800))
        wa.rootViewController = UIHostingController(rootView: PreviewRoot(model: model, window: a))
        wb.rootViewController = UIHostingController(rootView: PreviewRoot(model: model, window: b))
        wa.makeKeyAndVisible(); wb.makeKeyAndVisible()
        defer { wa.isHidden = true; wb.isHidden = true; wa.rootViewController = nil; wb.rootViewController = nil }
        try await eventually("both actual hosting roots appear") { model.editorCount == 2 }
        XCTAssertTrue(a.current === note && b.current === note)
        XCTAssertEqual(a.leave(), .detached)
        try await eventually("one window stays in library") { a.current == nil && b.current === note && model.editorCount == 1 }
        draw(note); model.changed(); let root = note.snapshot()
        wb.isHidden = true; wb.rootViewController = nil
        try await eventually("removed hosting root forgets presentation only") { model.editorCount == 0 }
        XCTAssertTrue(model.current === note); XCTAssertTrue(note.snapshot() === root)
        wb.rootViewController = UIHostingController(rootView: PreviewRoot(model: model, window: b))
        wb.makeKeyAndVisible()
        try await eventually("replacement hosting root resumes same session") { b.current === note && model.editorCount == 1 }
        XCTAssertNil(a.current); XCTAssertTrue(note.snapshot() === root)
        XCTAssertEqual(b.leave(), .documentClosed)
        try await eventually("hosting window command saves") { model.ownerRetirementStatus.pendingWrites == 0 }
        a.disappear(); b.disappear()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("hosting owner stops") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testExportResultRoutesOnlyToRequestWindowAndCancelsOnDisappearance() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current); draw(note); model.changed()
        let root = note.snapshot(), expected = try note.capture().encode()
        let a = PreviewWindowState(model: model), b = PreviewWindowState(model: model)
        a.appear(); b.appear(); a.prepareExport()
        try await eventually("request window receives backup") { model.exportDocument != nil }
        XCTAssertTrue(a.ownsExport); XCTAssertFalse(b.ownsExport)
        let backup = try XCTUnwrap(model.exportDocument)
        let preparingStatus = model.status
        b.finishExport(); XCTAssertEqual(model.exportDocument?.data, backup.data)
        XCTAssertEqual(model.status, preparingStatus) // A foreign window cannot publish cancellation.
        XCTAssertEqual(a.leave(), .detached)
        XCTAssertEqual(b.leave(), .retryRequired)
        a.disappear() // Explicitly cancels this window's derived result, not content.
        XCTAssertNil(model.exportDocument); XCTAssertEqual(model.exportRetainedByteCharge, 0)
        XCTAssertEqual(model.status, "导出已取消，原笔记仍保留")
        XCTAssertTrue(model.current === note); XCTAssertTrue(note.snapshot() === root)
        b.prepareExport(); let cancelledRequest = try XCTUnwrap(b.exportRequest)
        b.disappear() // Cancel while accepted compute is still pending.
        try await eventually("cancelled export ACKs without publishing orphan data") { !model.transferBusy }
        XCTAssertNil(model.exportDocument); XCTAssertNil(model.exportEditor)
        XCTAssertEqual(try note.capture().encode(), expected)
        b.appear(); b.prepareExport()
        try await eventually("same surviving window can export again") { model.exportDocument != nil }
        XCTAssertTrue(b.ownsExport); XCTAssertFalse(a.ownsExport)
        XCTAssertNotEqual(b.exportRequest, cancelledRequest)
        b.finishExport(request: cancelledRequest) // A late callback cannot release a newer export.
        XCTAssertNotNil(model.exportDocument)
        XCTAssertEqual(model.status, "正在准备备份…")
        XCTAssertEqual(String(data: model.exportDocument!.data, encoding: .utf8), expected)
        b.finishExport(); XCTAssertEqual(model.status, "导出已取消，原笔记仍保留")
        model.status = "后续操作反馈"
        model.finishExport() // An already completed cancellation cannot overwrite later feedback.
        XCTAssertEqual(model.status, "后续操作反馈")
        XCTAssertEqual(b.leave(), .documentClosed); b.disappear()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("export owner stops") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testLateWindowOpenCannotReplaceEditorOrAttachAfterDisappearance() async throws {
        let dir = directory(); try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let base = "NCPREVIEW\t2\nD\tlate\tlate\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
        try PreviewFileIO.writeUTF8(base, to: dir.appendingPathComponent("late.ncp"))
        try Data("broken".utf8).write(to: dir.appendingPathComponent("bad.ncp"))
        let started = DispatchSemaphore(value: 0), gate = DispatchSemaphore(value: 0)
        defer { gate.signal() }
        var calls = 0
        let model = PreviewModel(directory: dir, beforeOpenRead: {
            calls += 1
            if calls == 1 { started.signal(); if gate.wait(timeout: .now()+8) != .success { throw CocoaError(.fileReadUnknown) } }
        })
        let a = PreviewWindowState(model: model); a.appear(); a.open("late")
        var observedStart = false
        try await eventually("actual read starts") {
            if !observedStart { observedStart = started.wait(timeout: .now()) == .success }
            return observedStart
        }
        a.disappear()
        let b = PreviewWindowState(model: model); b.appear(); b.create()
        let note = try XCTUnwrap(b.current), root = note.snapshot()
        gate.signal()
        try await eventually("later original write completes after read ACK") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertNil(a.current); XCTAssertTrue(b.current === note); XCTAssertTrue(note.snapshot() === root)
        a.appear(); a.open("late"); XCTAssertNil(a.current); XCTAssertTrue(b.current === note)
        b.disappear()
        a.open("bad")
        try await eventually("invalid target read preserves idle original owner") { model.status == LocalReadFailure.invalidFormat.message }
        XCTAssertTrue(model.current === note); XCTAssertTrue(note.snapshot() === root); XCTAssertNil(a.current)
        a.open("late")
        try await eventually("valid target switches idle owner and joins requester") { a.current?.documentId == "late" }
        XCTAssertEqual(model.editorCount, 1); XCTAssertNil(b.current)
        XCTAssertEqual(a.leave(), .documentClosed); a.disappear()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("late-read owner stops") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testCancelledWindowOpenPreservesIdlePendingRecovery() async throws {
        let dir = directory()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let checkpoint = try windowCheckpoint()
        let originalFile = dir.appendingPathComponent(checkpoint.documentId + ".ncp")
        let originalBytes = try checkpoint.encode()
        try PreviewFileIO.writeUTF8(originalBytes, to: originalFile)
        let target = try PagedPreviewNotebook.companion.create(documentId: "window-target", title: "Target", sessionNonce: "fixture")
        let targetFile = dir.appendingPathComponent("window-target.ncp")
        let targetBytes = try target.capture().encode()
        try PreviewFileIO.writeUTF8(targetBytes, to: targetFile)
        XCTAssertTrue(target.retire())
        let started = DispatchSemaphore(value: 0), gate = DispatchSemaphore(value: 0)
        defer { gate.signal() }
        var firstRead = true
        let model = PreviewModel(directory: dir, beforeOpenRead: {
            guard firstRead else { return }
            firstRead = false
            started.signal()
            if gate.wait(timeout: .now() + 5) != .success { throw CocoaError(.fileReadUnknown) }
        })
        let window = PreviewWindowState(model: model)
        window.appear()
        try model.adopt(checkpoint.root, persisted: true, recovery: checkpoint)
        let original = try XCTUnwrap(model.current)
        let worker = try XCTUnwrap(Mirror(reflecting: model).descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
        window.open("window-target")
        var readStarted = false
        try await eventually("target read starts") {
            if !readStarted { readStarted = started.wait(timeout: .now()) == .success }
            return readStarted
        }
        window.disappear()
        gate.signal()
        try await eventually("cancelled read releases its work") { (try? worker.status().entries.isEmpty) == true }
        XCTAssertNil(window.current)
        XCTAssertTrue(model.current === original)
        XCTAssertTrue(original.pendingStroke() === checkpoint.pending)
        XCTAssertEqual(try String(contentsOf: originalFile, encoding: .utf8), originalBytes)
        XCTAssertEqual(try String(contentsOf: targetFile, encoding: .utf8), targetBytes)

        window.appear()
        window.open("window-target")
        try await eventually("visible window can open the same target") { window.current?.documentId == "window-target" }
        XCTAssertEqual(window.leave(), .documentClosed)
        window.disappear()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("owner retires") { model.ownerRetirementStatus.phase == .retired }
    }
    private func windowCheckpoint() throws -> PagedPreviewSnapshot {
        let base = "NCPREVIEW\t2\nD\tpending-window\tpending\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
        let ink = "NCPREVIEW\t2\nD\tpending-window\t\t1\t1\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nS\treused-ink-2\tlayer\t1\tMONOLINE\t1\t-14339513\t2.5\t3\t1.0\t0.0\t0.0\t1.0\t0.0\t0.0\nP\t1.25\t2.5\t0.125\t7\nP\t3.0\t4.0\t0.625\t9\nP\t8.0\t6.0\t1.0\t10\nEND\n"
        let operation = "reused-op-1".utf16.map { String(format: "%04x", $0) }.joined()
        return try PreviewRecoveryCodec.shared.decode(text: "NCRECOVERY\t1\nD\tpending-window\tpending\t1\t0\t0\n\(base.utf16.count)\t\(ink.utf16.count)\t\(operation)\n" + base + ink + "RECOVERY-END\n")
    }
    @MainActor func testPublicReadingModeBlocksDirectEditsAndKeepsActivePrefix() throws {
        let opening = PagedPreviewNotebook.companion.createValidated(documentId: "swift-reading", title: "reading",
            sessionNonce: "swift-reading-owner", width: 595, height: 842, paper: .blank,
            budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024, journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024, historyEntries: 128, historyBytes: 16 * 1024 * 1024, inputBytes: 2 * 1024 * 1024), ownerCheck: { precondition(Thread.isMainThread) })
        let note = try XCTUnwrap(opening.notebook)
        let root = note.snapshot()
        XCTAssertTrue(note.setReadOnly(value: true)); XCTAssertTrue(note.isReadOnly)
        let refused = note.edit(request: PreviewEditRename(title: "bypass"))
        XCTAssertFalse(refused.accepted); XCTAssertEqual(refused.failure?.kind, .readOnly)
        XCTAssertFalse(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        XCTAssertTrue(note.snapshot() === root); XCTAssertFalse(note.hasActiveStroke)
        XCTAssertTrue(note.setReadOnly(value: false))
        XCTAssertTrue(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        let reserved = note.inputReservedByteCharge
        XCTAssertFalse(note.setReadOnly(value: true)); XCTAssertFalse(note.isReadOnly)
        XCTAssertEqual(note.lastFailure?.kind, .activeStroke); XCTAssertTrue(note.hasActiveStroke)
        XCTAssertEqual(note.inputReservedByteCharge, reserved)
        XCTAssertTrue(note.endStroke(x: 3, y: 4, pressure: 0.7, timeMicros: 2))
        XCTAssertEqual(note.pointCount(index: 0), 2); XCTAssertTrue(note.setReadOnly(value: true))
        XCTAssertTrue(note.retire()); XCTAssertFalse(note.setReadOnly(value: false))
        XCTAssertEqual(note.lastFailure?.kind, .closed)
    }

    @MainActor func testPendingRecoveryOriginalModelFailureRetryNewOwnerAndCanonicalReopen() async throws {
        let dir = directory(), moved = directory()
        defer { try? FileManager.default.removeItem(at: dir); try? FileManager.default.removeItem(at: moved) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let base = "NCPREVIEW\t2\nD\tpending-swift\tpending\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
        let ink = "NCPREVIEW\t2\nD\tpending-swift\t\t1\t1\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nS\treused-ink-2\tlayer\t1\tMONOLINE\t1\t-14339513\t2.5\t3\t1.0\t0.0\t0.0\t1.0\t0.0\t0.0\nP\t1.25\t2.5\t0.125\t7\nP\t3.0\t4.0\t0.625\t9\nP\t8.0\t6.0\t1.0\t10\nEND\n"
        let operation = "reused-op-1".utf16.map { String(format: "%04x", $0) }.joined()
        let encoded = "NCRECOVERY\t1\nD\tpending-swift\tpending\t1\t0\t0\n\(base.utf16.count)\t\(ink.utf16.count)\t\(operation)\n" + base + ink + "RECOVERY-END\n"
        let checkpoint = try PreviewRecoveryCodec.shared.decode(text: encoded)
        let reading = PreviewRecoveryCodec.shared.read(text: encoded)
        XCTAssertNil(reading.failure); XCTAssertTrue(reading.snapshot!.sameContent(other: checkpoint))
        XCTAssertNotNil(reading.snapshot?.pending)
        // Exact original command metadata plus three real samples: 2048 + 2*(11+4+12+5) + 3*28.
        let inputCharge: Int64 = 2196
        for bytes in [Int64(0), inputCharge - 1, inputCharge] {
            let inputBudget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024,
                journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024,
                historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: bytes)
            let result = PagedPreviewNotebook.companion.openRecovery(snapshot: checkpoint, sessionNonce: "consumer",
                budget: inputBudget, ownerCheck: { precondition(Thread.isMainThread) })
            if bytes < inputCharge {
                XCTAssertNil(result.notebook); XCTAssertEqual(result.failure, .inputCapacity)
            } else {
                let note = try XCTUnwrap(result.notebook)
                XCTAssertEqual(note.inputReservedByteCharge, inputCharge)
                XCTAssertTrue(note.pendingStroke()!.isEqual(checkpoint.pending))
                XCTAssertTrue(note.retryPendingStroke()); XCTAssertTrue(note.retryPendingStroke())
                XCTAssertEqual(note.totalStrokeCount, 1); XCTAssertEqual(note.inputReservedByteCharge, 0)
            }
            XCTAssertEqual(try checkpoint.encode(), encoded)
        }
        let file = dir.appendingPathComponent("pending-swift.ncp")
        try PreviewFileIO.writeUTF8(encoded, to: file)
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
            historyEntries: 128, historyBytes: 0, inputBytes: 2 * 1024 * 1024)
        try FileManager.default.removeItem(at: dir); try Data("blocked".utf8).write(to: dir)
        let model = PreviewModel(directory: dir, documentBudget: budget)
        // Same adoption boundary used by open, with a validated but not-yet-persisted checkpoint.
        try model.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
        let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.captureRecovery().sameContent(other: checkpoint)); XCTAssertEqual(note.totalStrokeCount, 0)
        XCTAssertTrue(model.save()); model.close(); XCTAssertTrue(model.current === note)
        try await eventually("pending checkpoint failed IO retains full content") { model.ownerRetirementStatus.retryRequired == 1 }
        XCTAssertTrue(note.hasPendingStroke); XCTAssertTrue(note.captureRecovery().sameContent(other: checkpoint))
        try FileManager.default.removeItem(at: dir); try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("pending checkpoint writes through original worker") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try storedText(file), try checkpoint.encode())
        model.close(); XCTAssertNil(model.current); XCTAssertFalse(note.retryPendingStroke())
        let reopened = PreviewModel(directory: dir); reopened.open("pending-swift")
        try await eventually("fresh default owner retains pending without automatic commit") { reopened.current?.hasPendingStroke == true }
        let restored = try XCTUnwrap(reopened.current)
        XCTAssertTrue(restored.pendingStroke()!.isEqual(checkpoint.pending)); XCTAssertTrue(restored.retryPendingStroke())
        XCTAssertTrue(restored.retryPendingStroke()); XCTAssertEqual(restored.totalStrokeCount, 1); XCTAssertEqual(restored.changeVersion, 1)
        let held = directory()
        defer { try? FileManager.default.removeItem(at: held) }
        try FileManager.default.moveItem(at: dir, to: held); try Data("blocked".utf8).write(to: dir)
        XCTAssertTrue(reopened.save())
        try await eventually("actual failed IO remains in original ledger") { reopened.ownerRetirementStatus.retryRequired == 1 }
        XCTAssertEqual(try storedText(held.appendingPathComponent("pending-swift.ncp")), try checkpoint.encode())
        XCTAssertTrue(restored.totalStrokeCount == 1 && !restored.hasPendingStroke)
        try FileManager.default.removeItem(at: dir); try FileManager.default.moveItem(at: held, to: dir)
        XCTAssertTrue(reopened.retryRetainedWrites())
        try await eventually("repair writes canonical replacement") { reopened.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertTrue(try storedText(file).hasPrefix("NCPREVIEW\t2\n"))
        reopened.close(); XCTAssertNil(reopened.current)
        let final = PreviewModel(directory: dir); final.open("pending-swift")
        try await eventually("normal new owner reopens one committed stroke") { final.current?.totalStrokeCount == 1 }
        XCTAssertFalse(final.current!.hasPendingStroke)
        final.close()
        let signedOperation = encoded.replacingOccurrences(of: "\t\(operation)\n", with: "\t-001\(operation.dropFirst(4))\n")
        let signedLength = encoded.replacingOccurrences(of: "\n\(base.utf16.count)\t", with: "\n+\(base.utf16.count)\t")
        let corruptDir = directory()
        defer { try? FileManager.default.removeItem(at: corruptDir) }
        try FileManager.default.createDirectory(at: corruptDir, withIntermediateDirectories: true)
        let corruptFile = corruptDir.appendingPathComponent("pending-swift.ncp")
        let refused = PreviewModel(directory: corruptDir)
        let refusedInputs: [(String, PreviewReadFailure)] = [
            (String(encoded.dropLast()), .invalidOrUnsupportedFormat), (signedOperation, .invalidOrUnsupportedFormat),
            (signedLength, .invalidOrUnsupportedFormat), (encoded.replacingOccurrences(of: "MONOLINE", with: "PRESSURE"), .unsupportedPreviewContent)]
        for (corrupt, reason) in refusedInputs {
            let reading = PreviewRecoveryCodec.shared.read(text: corrupt)
            XCTAssertNil(reading.snapshot); XCTAssertEqual(reading.failure, reason)
            XCTAssertThrowsError(try PreviewRecoveryCodec.shared.decode(text: corrupt))
            try PreviewFileIO.writeUTF8(corrupt, to: corruptFile)
            refused.open("pending-swift")
            try await eventually("malformed recovery refuses entire opening") { refused.status == (reason == .unsupportedPreviewContent ? LocalReadFailure.unsupportedContent.message : LocalReadFailure.invalidFormat.message) }
            XCTAssertNil(refused.current); XCTAssertEqual(try PreviewFileIO.readUTF8(corruptFile), corrupt)
        }
    }
    private func androidViewWorkerFiles() throws -> (pending: Data, canonical: Data) {
        // Byte-for-byte artifacts from the Android View -> NoteStore -> process recovery run.
        let pendingBytes = try XCTUnwrap(Data(base64Encoded: "TkNSRUNPVkVSWQkxCkQJcHJvY2Vzcy1yZWNvdmVyeQlwcm9jZXNzIGNoZWNrcG9pbnQJMQkwCTEKOTMJMjY0CTAwNzAwMDcyMDA2ZjAwNjMwMDY1MDA3MzAwNzMwMDJkMDA3MzAwNjUwMDY1MDA2NDAwMmQwMDZmMDA3MDAwMmQwMDMyCk5DUFJFVklFVwkyCkQJcHJvY2Vzcy1yZWNvdmVyeQlwcm9jZXNzIGNoZWNrcG9pbnQJMQkwCTEKRwlwYWdlCWxheWVyCTU5NS4wCTg0Mi4wCUJMQU5LCTAKRU5ECk5DUFJFVklFVwkyCkQJcHJvY2Vzcy1yZWNvdmVyeQkJMQkxCTAKRwlwYWdlCWxheWVyCTU5NS4wCTg0Mi4wCUJMQU5LCTAKUwlwcm9jZXNzLXNlZWQtaW5rLTMJbGF5ZXIJMQlNT05PTElORQkxCS0xNDMzOTUxMwkyLjUJNAkxLjAJMC4wCTAuMAkxLjAJMC4wCTAuMApQCTEwMC4wCTIwMC4wCTAuMTI1CTEwMDAwMDAKUAkxMTAuMAkyMDUuMAkwLjI1CTEwMDEwMDAKUAkxMjAuMAkyMTAuMAkwLjM3NQkxMDAyMDAwClAJMTMwLjAJMjE1LjAJMC41CTEwMDMwMDAKRU5EClJFQ09WRVJZLUVORAo="))
        let canonicalBytes = try XCTUnwrap(Data(base64Encoded: "TkNQUkVWSUVXCTIKRAlwcm9jZXNzLXJlY292ZXJ5CXByb2Nlc3MgY2hlY2twb2ludAkxCTEJMgpHCXBhZ2UJbGF5ZXIJNTk1LjAJODQyLjAJQkxBTksJMgpTCXByb2Nlc3Mtc2VlZC1pbmstMwlsYXllcgkxCU1PTk9MSU5FCTEJLTE0MzM5NTEzCTIuNQk0CTEuMAkwLjAJMC4wCTEuMAkwLjAJMC4wClAJMTAwLjAJMjAwLjAJMC4xMjUJMTAwMDAwMApQCTExMC4wCTIwNS4wCTAuMjUJMTAwMTAwMApQCTEyMC4wCTIxMC4wCTAuMzc1CTEwMDIwMDAKUAkxMzAuMAkyMTUuMAkwLjUJMTAwMzAwMApFTkQK"))
        return (pendingBytes, canonicalBytes)
    }

    @MainActor func testReopenRetainedSnapshotUsesPrecedingWriteAcknowledgement() async throws {
        let dir = directory()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        defer { release.signal(); try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite { entered.signal(); release.wait() }
        })
        model.create()
        let note = try XCTUnwrap(model.current)
        let snapshot = note.captureRecovery()
        var writeEntered = false
        try await eventually("original write is blocked before replacement") {
            if !writeEntered { writeEntered = entered.wait(timeout: .now()) == .success }
            return writeEntered
        }
        model.close()
        XCTAssertNil(model.current)
        XCTAssertEqual(model.ownerRetirementStatus.inFlightWrites, 1)
        model.open(note.documentId)
        release.signal()
        try await eventually("retained snapshot reopens") { model.current != nil }
        let restored = try XCTUnwrap(model.current)
        XCTAssertTrue(restored.captureRecovery().sameContent(other: snapshot))
        XCTAssertTrue(model.status.hasPrefix("已打开"))
        XCTAssertTrue(model.save())
        XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 0)
        XCTAssertTrue(model.status.hasPrefix("已保存"))
        model.close()
    }

    @MainActor func testRetainedOpenUsesItsOwnWorkerByteBoundary() async throws {
        let original = try windowCheckpoint()
        let snapshot = try PagedPreviewSnapshot.companion.fromRoot(root: original.root)
        let needed = snapshot.retainedByteCharge + 4096
        print("NOTECORE_RETAINED_OPEN charge=\(needed) disk=\(PagedPreviewCodec.shared.maximumDecodingWorkByteCharge())")
        for shortfall in [Int64(1), 0] {
            let dir = directory()
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
            defer { release.signal(); try? FileManager.default.removeItem(at: dir) }
            let model = PreviewModel(directory: dir, storageWorkBytes: snapshot.encodingWorkByteCharge + needed - shortfall,
                beforeOpenRead: { throw CocoaError(.fileReadUnknown) }, observeWriteBoundary: { boundary in
                    if boundary == .beforeAtomicWrite { entered.signal(); release.wait() }
                })
            try model.adopt(snapshot.root, persisted: false)
            XCTAssertTrue(model.save())
            var writing = false
            try await eventually("original write holds the worker reservation") {
                if !writing { writing = entered.wait(timeout: .now()) == .success }
                return writing
            }
            model.close()
            XCTAssertNil(model.current)
            let worker = try XCTUnwrap(Mirror(reflecting: model).descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
            XCTAssertEqual(try worker.status().availableBytes, needed - shortfall)
            model.open(snapshot.documentId)
            if shortfall == 1 {
                XCTAssertEqual(model.status, "后台队列繁忙，请重新打开笔记")
                XCTAssertEqual(try worker.status().entries.count, 1)
            } else {
                XCTAssertEqual(try worker.status().entries.map(\.chargedBytes), [snapshot.encodingWorkByteCharge, needed])
            }
            XCTAssertEqual(model.ownerRetirementStatus.inFlightWrites, 1)
            release.signal()
            try await eventually("retained capture and original write settle") { (try? worker.status().entries.isEmpty) == true }
            if shortfall == 1 { XCTAssertNil(model.current) }
            else {
                XCTAssertTrue(model.current?.snapshot() === snapshot.root)
                XCTAssertTrue(model.status.hasPrefix("已打开"))
            }
            let file = dir.appendingPathComponent(snapshot.documentId + ".ncp")
            XCTAssertEqual(try storedBytes(file), Data(try snapshot.encode().utf8))
            XCTAssertEqual(model.beginOwnerRetirement(), .started)
            try await eventually("isolated owner retires") { model.ownerRetirementStatus.phase == .retired }
        }
    }

    @MainActor func testRefusedRecoveryOpenPreservesUnsavedOriginalPending() async throws {
        let (pending, _) = try androidViewWorkerFiles()
        let dir = directory()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let target = dir.appendingPathComponent("process-recovery.ncp")
        try pending.write(to: target)
        let budget = try XCTUnwrap(DocumentBudget.companion.validated(maxPages: 128, maxObjects: 5000,
            liveBytes: 8 * 1024 * 1024, journalEntries: 4096, journalBytes: 32 * 1024 * 1024,
            identityBytes: 4 * 1024 * 1024, historyEntries: 128, historyBytes: 8 * 1024 * 1024,
            inputBytes: 2247).budget)
        let original = try windowCheckpoint()
        let originalFile = dir.appendingPathComponent(original.documentId + ".ncp")
        let writeStarted = DispatchSemaphore(value: 0)
        let model = PreviewModel(directory: dir, documentBudget: budget, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite { writeStarted.signal() }
        })
        try model.adopt(original.root, persisted: false, recovery: original)
        let note = try XCTUnwrap(model.current)
        let charge = note.inputReservedByteCharge
        XCTAssertGreaterThan(charge, 0)
        var opened = false
        model.openForEditor("process-recovery") { _ in opened = true }
        try await eventually("oversized target refused") {
            model.status == "未提交笔迹超过当前恢复容量，原文件仍保留"
        }
        XCTAssertFalse(opened)
        XCTAssertTrue(model.current === note)
        XCTAssertTrue(note.snapshot() === original.root, "Rejected open changed the original root")
        XCTAssertTrue(note.pendingStroke() === original.pending, "Rejected open consumed original pending")
        XCTAssertEqual(note.inputReservedByteCharge, charge)
        XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 0)
        XCTAssertEqual(writeStarted.wait(timeout: .now()), .timedOut, "Rejected open started original IO")
        XCTAssertFalse(FileManager.default.fileExists(atPath: originalFile.path))
        XCTAssertEqual(try Data(contentsOf: target), pending)
        // A subsequent explicit save still commits the original stroke once.
        XCTAssertTrue(model.save())
        try await eventually("original explicit save confirms") {
            model.ownerRetirementStatus.pendingWrites == 0 && model.status.hasPrefix("已保存")
        }
        XCTAssertEqual(note.totalStrokeCount, 1)
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("original owner retires after explicit save") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testAndroidViewWorkerCheckpointBudgetAndOriginalAppleSave() async throws {
        let (pendingBytes, canonicalBytes) = try androidViewWorkerFiles()
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let id = "process-recovery", file = dir.appendingPathComponent(id + ".ncp")
        try pendingBytes.write(to: file)
        // Original retained command: 2048 metadata bytes, 44 UTF-16 units and 4*28 sample bytes.
        let charge: Int64 = 2248
        func budget(_ input: Int64) throws -> DocumentBudget {
            let creation = DocumentBudget.companion.validated(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
                journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
                historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: input)
            XCTAssertNil(creation.failure)
            return try XCTUnwrap(creation.budget)
        }
        let refused = PreviewModel(directory: dir, documentBudget: try budget(charge - 1))
        refused.create()
        let original = try XCTUnwrap(refused.current), root = original.snapshot()
        try await eventually("original empty note is confirmed") { refused.status.hasPrefix("已保存") }
        var accepted = false
        refused.openForEditor(id) { _ in accepted = true }
        try await eventually("pending input budget refusal reaches the owner") {
            refused.status == "未提交笔迹超过当前恢复容量，原文件仍保留"
        }
        XCTAssertFalse(accepted)
        XCTAssertTrue(refused.current === original); XCTAssertTrue(original.snapshot() === root)
        XCTAssertEqual(refused.ownerRetirementStatus.pendingWrites, 0)
        XCTAssertEqual(try Data(contentsOf: file), pendingBytes)
        refused.close(); XCTAssertNil(refused.current)
        XCTAssertEqual(refused.beginOwnerRetirement(), .started)
        try await eventually("refused reader drains") { refused.ownerRetirementStatus.phase == .retired }

        let exact = PreviewModel(directory: dir, documentBudget: try budget(charge))
        exact.open(id)
        try await eventually("exact budget admits the complete checkpoint") { exact.current?.hasPendingStroke == true }
        let note = try XCTUnwrap(exact.current), captured = note.captureRecovery()
        XCTAssertEqual(note.inputReservedByteCharge, charge); XCTAssertEqual(note.changeVersion, 1)
        XCTAssertEqual(note.totalStrokeCount, 0)
        XCTAssertEqual(Data(try captured.encode().utf8), pendingBytes)
        let samples = try XCTUnwrap(note.pendingInk()).samples
        XCTAssertEqual(samples.size, 4)
        for i in Int32(0)..<4 {
            XCTAssertEqual(samples.x(index: i), 100 + Double(i) * 10)
            XCTAssertEqual(samples.y(index: i), 200 + Double(i) * 5)
            XCTAssertEqual(samples.pressure(index: i), (Float(i) + 1) * 0.125)
            XCTAssertEqual(samples.timeMicros(index: i), (1000 + Int64(i)) * 1000)
        }
        XCTAssertEqual(try Data(contentsOf: file), pendingBytes)
        XCTAssertTrue(exact.save())
        try await eventually("Apple confirms original worker canonical bytes") {
            exact.status.hasPrefix("已保存") && exact.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(try storedBytes(file), canonicalBytes)
        XCTAssertTrue(note.retryPendingStroke()); XCTAssertTrue(exact.save())
        XCTAssertFalse(note.hasPendingStroke); XCTAssertEqual(note.inputReservedByteCharge, 0)
        XCTAssertEqual(note.totalStrokeCount, 1); XCTAssertEqual(note.changeVersion, 2)
        XCTAssertTrue(note.stroke(index: 0).samples === samples)
        XCTAssertEqual(try storedBytes(file), canonicalBytes)
        exact.close(); XCTAssertNil(exact.current)
        XCTAssertEqual(exact.beginOwnerRetirement(), .started)
        try await eventually("writer drains") { exact.ownerRetirementStatus.phase == .retired }

        let reopened = PreviewModel(directory: dir)
        reopened.open(id)
        try await eventually("new Apple owner opens canonical bytes") { reopened.current != nil }
        let committed = try XCTUnwrap(reopened.current)
        XCTAssertFalse(committed.hasPendingStroke)
        XCTAssertEqual(committed.totalStrokeCount, 1); XCTAssertEqual(committed.pointCount(index: 0), 4)
        XCTAssertEqual(Data(try committed.capture().encode().utf8), canonicalBytes)
        reopened.close(); XCTAssertNil(reopened.current)
        XCTAssertEqual(reopened.beginOwnerRetirement(), .started)
        try await eventually("new reader drains") { reopened.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testAndroidViewCheckpointWaitsForExactAppleWorkerBudgetBeforeWrite() async throws {
        let (pendingBytes, canonicalBytes) = try androidViewWorkerFiles()
        let checkpoint = try XCTUnwrap(PreviewRecoveryCodec.shared.read(text: String(decoding: pendingBytes, as: UTF8.self)).snapshot)
        XCTAssertEqual(checkpoint.retainedByteCharge, 3038)
        XCTAssertEqual(checkpoint.encodingWorkByteCharge, 64990)
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let id = checkpoint.documentId, file = dir.appendingPathComponent(id + ".ncp")
        let base = try PagedPreviewSnapshot.companion.fromRoot(root: checkpoint.root)
        let baseBytes = Data(try base.encode().utf8)
        try baseBytes.write(to: file)

        let releaseOccupancy = DispatchSemaphore(value: 0), occupancyEntered = DispatchSemaphore(value: 0)
        let releaseWrite = DispatchSemaphore(value: 0), writeEntered = DispatchSemaphore(value: 0)
        defer { releaseOccupancy.signal(); releaseWrite.signal() }
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
            historyEntries: 128, historyBytes: 0, inputBytes: 2248)
        let model = PreviewModel(directory: dir, documentBudget: budget, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite {
                writeEntered.signal()
                releaseWrite.wait()
            }
        })
        try model.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
        let note = try XCTUnwrap(model.current)
        let fields = Mirror(reflecting: model)
        let ledger = try XCTUnwrap(fields.descendant("ledger") as? PreviewSaveLedger)
        let worker = try XCTUnwrap(fields.descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
        let limit = try XCTUnwrap(fields.descendant("storageWorkBytes") as? Int64)
        try await eventually("initial catalog leaves the original worker empty") { (try? worker.status().entries.isEmpty) == true }

        // Reserve declared bytes in the actual worker. This probe does not allocate an equivalent payload.
        let reservation = limit - checkpoint.encodingWorkByteCharge + 1
        let admitted = try worker.submit(input: (), chargedBytes: reservation, compute: { _ in
            occupancyEntered.signal()
            releaseOccupancy.wait()
            return true
        }, receive: { _, result in
            if case .succeeded(true) = result { return .acknowledged }
            XCTFail("Occupancy probe did not complete"); return .acknowledged
        })
        guard case .accepted(let occupancy) = admitted else { return XCTFail("Expected occupancy reservation") }
        var holding = false
        try await eventually("original worker holds one test reservation") {
            if !holding { holding = occupancyEntered.wait(timeout: .now()) == .success }
            return holding
        }
        XCTAssertEqual(try worker.status().chargedBytes, reservation)
        XCTAssertEqual(limit - (try worker.status().chargedBytes), checkpoint.encodingWorkByteCharge - 1)
        XCTAssertTrue(model.save())
        let waiting = try XCTUnwrap(ledger.states().first)
        XCTAssertEqual(ledger.states().count, 1); XCTAssertEqual(ledger.chargedBytes, 3038)
        XCTAssertFalse(waiting.inFlight); XCTAssertFalse(waiting.retryRequired)
        XCTAssertTrue(waiting.snapshot.sameContent(other: checkpoint))
        XCTAssertTrue(note.snapshot() === checkpoint.root); XCTAssertTrue(note.pendingStroke() === checkpoint.pending)
        XCTAssertEqual(try worker.status().entries.count, 1)
        XCTAssertTrue(try worker.status().entries[0].ticket === occupancy)
        XCTAssertEqual(writeEntered.wait(timeout: .now()), .timedOut)
        XCTAssertEqual(try Data(contentsOf: file), baseBytes)
        model.close()
        XCTAssertTrue(model.current === note)
        XCTAssertTrue(ledger.latest(documentId: id) === waiting.snapshot)

        releaseOccupancy.signal() // Actual ACK invokes the Model pump without a second save request.
        var writing = false
        try await eventually("exact retained write starts after worker ACK") {
            if !writing { writing = writeEntered.wait(timeout: .now()) == .success }
            return writing
        }
        let running = try XCTUnwrap(ledger.states().first)
        XCTAssertTrue(running.inFlight); XCTAssertTrue(running.snapshot === waiting.snapshot)
        XCTAssertEqual(try worker.status().chargedBytes, checkpoint.encodingWorkByteCharge)
        XCTAssertEqual(try worker.status().entries.count, 1)
        XCTAssertEqual(try Data(contentsOf: file), baseBytes)
        releaseWrite.signal()
        try await eventually("original write confirms recovery before retirement") {
            model.status == "未提交笔迹已保存为恢复记录，请重试提交" &&
                ledger.states().isEmpty && (try? worker.status().chargedBytes) == 0
        }
        XCTAssertEqual(try storedBytes(file), pendingBytes)
        XCTAssertTrue(note.pendingStroke() === checkpoint.pending)
        model.close(); XCTAssertNil(model.current)
        XCTAssertFalse(note.retryPendingStroke())
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("original worker drains") { model.ownerRetirementStatus.phase == .retired }

        let reopened = PreviewModel(directory: dir)
        reopened.open(id)
        try await eventually("new owner opens worker checkpoint") { reopened.current?.hasPendingStroke == true }
        let restored = try XCTUnwrap(reopened.current)
        XCTAssertTrue(reopened.save())
        try await eventually("new owner confirms canonical save") {
            reopened.status.hasPrefix("已保存") && reopened.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertTrue(restored.retryPendingStroke()); XCTAssertEqual(restored.changeVersion, 2)
        XCTAssertEqual(restored.totalStrokeCount, 1); XCTAssertEqual(restored.pointCount(index: 0), 4)
        XCTAssertEqual(try storedBytes(file), canonicalBytes)
        reopened.close(); XCTAssertNil(reopened.current)
        XCTAssertEqual(reopened.beginOwnerRetirement(), .started)
        try await eventually("replacement worker drains") { reopened.ownerRetirementStatus.phase == .retired }
    }

    // Reconstruct the two file bodies from the Android fixture recipe and authenticate the exact Android bytes.
    private func androidLongCheckpoint() throws -> PagedPreviewSnapshot {
        func header(_ title: String, _ count: Int, _ revision: Int, _ pageRevision: Int) -> String {
            "NCPREVIEW\t2\nD\tlong-capacity\t\(title)\t1\t\(count)\t\(revision)\nG\tpage\tink\t595.0\t842.0\tBLANK\t\(pageRevision)\n"
        }
        let rows = String(repeating: "P\t-1.2345678901234567E-100\t-1.2345678901234567E-100\t1.2345679E-20\t9223372036854775807\n",
                          count: 20_000)
        func stroke(_ id: String, color: Int32 = -1, width: String = "2.0") -> String {
            "S\t\(id)\tink\t1\tMONOLINE\t1\t\(color)\t\(width)\t20000\t1.0\t0.0\t0.0\t1.0\t0.0\t0.0\n" + rows
        }
        let base = header("long digits", 9, 1, 1) + (0..<9).map { stroke("old-\($0)") }.joined() + "END\n"
        let ink = header("", 1, 0, 0) + stroke("producer-ink-2", color: Int32(bitPattern: 0xff253247), width: "2.5") + "END\n"
        let operation = "producer-op-1".utf16.map { String(format: "%04x", $0) }.joined()
        let text = "NCRECOVERY\t1\nD\tlong-capacity\tlong digits\t1\t9\t1\n\(base.utf16.count)\t\(ink.utf16.count)\t\(operation)\n"
            + base + ink + "RECOVERY-END\n"
        XCTAssertEqual(text.utf8.count, 17_200_917)
        XCTAssertEqual(SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined(),
                       "92460fcaad0900fbb494a3fdc1be2aec8cb2c31ec592a02272d889b8131089ce")
        return try XCTUnwrap(PreviewRecoveryCodec.shared.read(text: text).snapshot)
    }

    private func longFileIdentity(_ url: URL) throws -> (bytes: Int, sha256: String) {
        let body = try storedBytes(url)
        return (body.count, UnifiedSqliteDatabase.sha256Hex(body))
    }

    @MainActor func testLongAndroidCheckpointThroughOriginalAppleWorkerAndBudget() async throws {
        let checkpoint = try androidLongCheckpoint()
        let base = try PagedPreviewSnapshot.companion.fromRoot(root: checkpoint.root)
        let inputCharge = checkpoint.retainedByteCharge - base.retainedByteCharge
        let expectedSamples = try XCTUnwrap(checkpoint.root.scene.objects().first).samples
        let directory = directory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let id = checkpoint.documentId, file = directory.appendingPathComponent(id + ".ncp")
        let limit: Int64 = 256 * 1024 * 1024
        func budget(input: Int64, history: Int64) throws -> DocumentBudget {
            try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
                journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
                historyEntries: 128, historyBytes: history, inputBytes: input)
        }
        func waitFor(_ message: String, _ predicate: () -> Bool) async throws {
            // This is a completion deadline for the large debug fixture. Device latency has a separate gate.
            let deadline = ContinuousClock.now + .seconds(60)
            while !predicate() && ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(20)) }
            _ = try XCTUnwrap(predicate() ? true : nil, message)
        }
        func retire(_ model: PreviewModel) async throws {
            model.close()
            XCTAssertNil(model.current)
            XCTAssertEqual(model.beginOwnerRetirement(), .started)
            try await waitFor("original model and worker retire") { model.ownerRetirementStatus.phase == .retired }
        }

        let phaseLock = NSLock()
        var phases: [(PreviewWriteBoundary, ContinuousClock.Instant)] = []
        let writer = PreviewModel(directory: directory, documentBudget: try budget(input: inputCharge, history: 0),
            observeWriteBoundary: { boundary in
                phaseLock.withLock { phases.append((boundary, .now)) }
            })
        try writer.adopt(checkpoint.root, persisted: false, recovery: checkpoint)
        let active = try XCTUnwrap(writer.current)
        XCTAssertEqual(active.inputReservedByteCharge, inputCharge)
        let fields = Mirror(reflecting: writer)
        let ledger = try XCTUnwrap(fields.descendant("ledger") as? PreviewSaveLedger)
        let worker = try XCTUnwrap(fields.descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
        try await waitFor("initial catalog has acknowledged its work") { (try? worker.status().entries.isEmpty) == true }
        let releaseOneByte = DispatchSemaphore(value: 0)
        let releaseRemaining = DispatchSemaphore(value: 0)
        defer { releaseOneByte.signal(); releaseRemaining.signal() }
        let occupied = limit - checkpoint.encodingWorkByteCharge
        XCTAssertGreaterThan(occupied, 0)
        let first = try worker.submit(input: (), chargedBytes: 1, compute: { _ in
            releaseOneByte.wait()
            return true
        }, receive: { _, _ in .acknowledged })
        let second = try worker.submit(input: (), chargedBytes: occupied, compute: { _ in
            releaseRemaining.wait()
            return true
        }, receive: { _, _ in .acknowledged })
        guard case .accepted = first, case .accepted = second else {
            return XCTFail("Expected both reservations on the original worker")
        }
        XCTAssertEqual(try worker.status().chargedBytes, occupied + 1)
        XCTAssertTrue(writer.save())
        let waiting = try XCTUnwrap(ledger.states().first)
        XCTAssertFalse(waiting.inFlight)
        XCTAssertFalse(waiting.retryRequired)
        XCTAssertTrue(waiting.snapshot.sameContent(other: checkpoint))
        XCTAssertEqual(try worker.status().availableBytes, checkpoint.encodingWorkByteCharge - 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        releaseOneByte.signal()
        try await waitFor("the one-byte acknowledgment admits the exact remaining work charge") {
            ledger.states().first?.inFlight == true
        }
        XCTAssertTrue(ledger.latest(documentId: id) === waiting.snapshot)
        XCTAssertEqual(try worker.status().chargedBytes, limit)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        let writingStarted = ContinuousClock.now
        releaseRemaining.signal()
        try await waitFor("original worker confirms the retained long write") {
            writer.status == "未提交笔迹已保存为恢复记录，请重试提交"
                && ledger.states().isEmpty && (try? worker.status().chargedBytes) == 0
        }
        let confirmed = ContinuousClock.now
        let observed = phaseLock.withLock { phases }
        XCTAssertEqual(observed.map(\.0), [.beforeEncoding, .afterEncoding, .beforeAtomicWrite, .afterAtomicWrite])
        if observed.count == 4 {
            let points = [writingStarted] + observed.map(\.1) + [confirmed]
            XCTAssertEqual(points, points.sorted())
            let milliseconds = zip(points, points.dropFirst()).map { start, end in
                let duration = start.duration(to: end).components
                return Double(duration.seconds) * 1000 + Double(duration.attoseconds) / 1e15
            }
            print("NOTECORE_LONG_PHASE_MS queue=\(milliseconds[0]) encode_and_bridge=\(milliseconds[1]) utf8=\(milliseconds[2]) atomic_write=\(milliseconds[3]) ack_observed=\(milliseconds[4])")
        }
        let pending = try longFileIdentity(file)
        print("NOTECORE_LONG_PENDING bytes=\(pending.bytes) sha256=\(pending.sha256) charge=\(inputCharge) work=\(checkpoint.encodingWorkByteCharge) elapsed=\(writingStarted.duration(to: confirmed))")
        XCTAssertEqual(pending.bytes, 17_200_917)
        XCTAssertEqual(pending.sha256, "92460fcaad0900fbb494a3fdc1be2aec8cb2c31ec592a02272d889b8131089ce")
        try await retire(writer)

        let refused = PreviewModel(directory: directory, documentBudget: try budget(input: inputCharge - 1, history: 8 * 1024 * 1024))
        refused.open(id)
        try await waitFor("one byte below the pending capacity is refused") {
            refused.status == "未提交笔迹超过当前恢复容量，原文件仍保留"
        }
        XCTAssertNil(refused.current)
        XCTAssertEqual(try longFileIdentity(file).sha256, pending.sha256)
        try await retire(refused)

        let recovered = PreviewModel(directory: directory, documentBudget: try budget(input: inputCharge, history: 8 * 1024 * 1024))
        let readingStarted = ContinuousClock.now
        recovered.open(id)
        try await waitFor("exact input budget reopens the full original worker file") { recovered.current?.hasPendingStroke == true }
        print("NOTECORE_LONG_REOPEN elapsed=\(readingStarted.duration(to: .now))")
        let note = try XCTUnwrap(recovered.current)
        XCTAssertTrue(note.captureRecovery().sameContent(other: checkpoint))
        XCTAssertEqual(note.totalStrokeCount, 9)
        XCTAssertTrue(note.retryPendingStroke())
        let committed = note.snapshot()
        XCTAssertTrue(note.retryPendingStroke())
        XCTAssertTrue(note.snapshot() === committed)
        XCTAssertEqual(note.changeVersion, 2)
        XCTAssertEqual(note.totalStrokeCount, 10)
        XCTAssertTrue(note.rename(value: "saved long digits"))
        XCTAssertTrue(recovered.save())
        try await waitFor("original worker confirms the canonical replacement") {
            recovered.status.hasPrefix("已保存") && recovered.ownerRetirementStatus.pendingWrites == 0
        }
        let canonical = try longFileIdentity(file)
        print("NOTECORE_LONG_CANONICAL bytes=\(canonical.bytes) sha256=\(canonical.sha256)")
        XCTAssertEqual(canonical.bytes, 17_200_724)
        XCTAssertEqual(canonical.sha256, "3be49cb9e505c658a3545af912f0924f1a68b699bd5b8f48390000194e3fad51")
        let expected = note.captureRecovery()
        try await retire(recovered)

        let final = PreviewModel(directory: directory)
        final.open(id)
        try await waitFor("final original owner reopens without replaying the stroke") { final.current?.totalStrokeCount == 10 }
        let reopened = try XCTUnwrap(final.current)
        XCTAssertFalse(reopened.hasPendingStroke)
        XCTAssertEqual(reopened.changeVersion, 3)
        XCTAssertTrue(reopened.captureRecovery().sameContent(other: expected))
        for index in Int32(0)..<10 {
            let samples = try XCTUnwrap(reopened.strokeAt(index: index)).samples
            XCTAssertEqual(samples.size, 20_000)
            XCTAssertTrue(samples.isEqual(expectedSamples))
        }
        try await retire(final)
    }

    @MainActor func testKnownReadRefusalsReachOwnerSeparatelyFromIOAndUnknown() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let id = "read-failures", file = dir.appendingPathComponent("read-failures.ncp")
        let boundaryText = String(repeating: "a", count: 8191) + "笔"
        let boundaryBytes = Data(boundaryText.utf8)
        try boundaryBytes.write(to: file)
        XCTAssertEqual(try PreviewFileIO.readUTF8(file, maxBytes: boundaryBytes.count), boundaryText)
        XCTAssertThrowsError(try PreviewFileIO.readUTF8(file, maxBytes: boundaryBytes.count - 1))
        XCTAssertThrowsError(try PreviewFileIO.readUTF8(file, maxBytes: -1))
        XCTAssertEqual(try Data(contentsOf: file), boundaryBytes)
        for prefixCount in 8189...8192 {
            let split = String(repeating: "a", count: prefixCount) + "🚀\u{feff}末"
            try Data(split.utf8).write(to: file)
            XCTAssertEqual(try PreviewFileIO.readUTF8(file), split)
        }
        let interiorBOM = String(repeating: "b", count: 8192) + "\u{feff}末"
        try Data(interiorBOM.utf8).write(to: file)
        XCTAssertEqual(try PreviewFileIO.readUTF8(file), interiorBOM)
          let repeatedBOM = String(repeating: "b", count: 8192) + "\u{feff}\u{feff}末"
          try Data(repeatedBOM.utf8).write(to: file)
          XCTAssertEqual(try PreviewFileIO.readUTF8(file), repeatedBOM)
          try Data("\u{feff}\u{feff}末".utf8).write(to: file)
          XCTAssertEqual(try PreviewFileIO.readUTF8(file), "\u{feff}末")
        let valid = "NCPREVIEW\t2\nD\tread-failures\ttitle\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
        let snapshot = try XCTUnwrap(PreviewRecoveryCodec.shared.read(text: valid).snapshot)
        try Data(("\u{feff}" + valid).utf8).write(to: file)
        if case .opened(let fromDisk) = try PreviewFileIO.readRecovery(file, documentId: id, beforeRead: {}) {
            XCTAssertTrue(fromDisk.sameContent(other: snapshot))
        } else { XCTFail("Compatible UTF-8 signature was rejected") }
        if case .opened(let same) = PreviewFileIO.acceptRecovery(snapshot, documentId: id) { XCTAssertTrue(same === snapshot) }
        else { XCTFail("Retained snapshot rejected") }
        let unsupported = valid.replacingOccurrences(of: "\t0\t0\nG", with: "\t1\t0\nG").replacingOccurrences(of: "END\n", with:
            "S\tink\tlayer\t1\tPRESSURE\t1\t-1\t2.5\t1\t1.0\t0.0\t0.0\t1.0\t0.0\t0.0\nP\t1.0\t2.0\t0.5\t1\nEND\n")
        let unsupportedSnapshot = try PagedPreviewSnapshot.companion.fromRoot(root: PagedPreviewCodec.shared.decode(text: unsupported))
        if case .refused(let reason) = PreviewFileIO.acceptRecovery(unsupportedSnapshot, documentId: id) { XCTAssertEqual(reason.message, LocalReadFailure.unsupportedContent.message) }
        else { XCTFail("Unsupported retained content accepted") }
        let model = PreviewModel(directory: dir)
        for (bytes, reason) in [(Data("bad format".utf8), LocalReadFailure.invalidFormat),
            (Data(valid.replacingOccurrences(of: id, with: "other-note").utf8), .wrongDocument),
            (Data([0xc3, 0x28]), .invalidUTF8), (Data(valid.utf8) + Data([0xf0, 0x9f]), .invalidUTF8),
            (Data(repeating: 120, count: Int(PagedPreviewCodec.shared.maximumCharacterCount()) + 1), .characterCapacity)] {
            try bytes.write(to: file); model.open(id)
            try await eventually("known read refusal reaches owner") { model.status == reason.message }
            XCTAssertNil(model.current); XCTAssertEqual(try Data(contentsOf: file), bytes)
        }
        let handle = try FileHandle(forWritingTo: file)
        try handle.truncate(atOffset: UInt64(PreviewFileIO.maxReadBytes + 1)); try handle.close()
        let large = try Data(contentsOf: file)
        model.open(id); try await eventually("byte capacity reaches owner") { model.status == LocalReadFailure.byteCapacity.message }
        XCTAssertNil(model.current); XCTAssertEqual(try Data(contentsOf: file), large)
        try FileManager.default.removeItem(at: file)
        model.open(id); try await eventually("known file IO reaches owner") { model.status == LocalReadFailure.ioFailure.message }
        XCTAssertNil(model.current)
        // A system Cocoa corruption error is IO, not proof that our UTF-8 decoding failed.
        try PreviewFileIO.writeUTF8(valid, to: file)
        let systemIO = PreviewModel(directory: dir, beforeOpenRead: { throw CocoaError(.fileReadCorruptFile) })
        systemIO.open(id); try await eventually("system IO is not mislabeled as UTF8") { systemIO.status == LocalReadFailure.ioFailure.message }
        XCTAssertNil(systemIO.current); XCTAssertEqual(try PreviewFileIO.readUTF8(file), valid)
        enum Probe: Error { case injected }
        let unknown = PreviewModel(directory: dir, beforeOpenRead: { throw Probe.injected })
        try PreviewFileIO.writeUTF8(valid, to: file)
        unknown.open(id); try await eventually("unrecognized error remains unknown") { unknown.status == "读取结果暂无法确认，请稍后重试" }
        XCTAssertNil(unknown.current); XCTAssertEqual(try PreviewFileIO.readUTF8(file), valid)
        model.open(id); try await eventually("later valid read recovers") { model.current != nil }
        XCTAssertEqual(model.current?.documentId, id); model.close()
    }
    @MainActor func testCatalogRetryKeepsUnreadableNoteAndClearsFailure() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        try Data("blocked directory".utf8).write(to: dir)
        let model = PreviewModel(directory: dir)
        try await eventually("catalog failure is visible") { model.catalogError }
        XCTAssertEqual(model.status, "列表读取失败，原文件与未保存内容仍保留")
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let valid = dir.appendingPathComponent("valid-note.ncp")
        let damaged = dir.appendingPathComponent("damaged-note.ncp")
        let validBytes = Data("NCPREVIEW\t2\nD\tvalid-note\tValid note\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n".utf8)
        let damagedBytes = Data(("NCPREVIEW\t2\n" + String(repeating: "x", count: 4096) + "\n").utf8)
        try validBytes.write(to: valid)
        try damagedBytes.write(to: damaged)
        model.refresh()
        try await eventually("catalog lists both notes after repair") { !model.catalogError && model.notes.count == 2 }
        XCTAssertTrue(model.status.isEmpty)
        XCTAssertEqual(model.notes.first { $0.id == "valid-note" }?.title, "Valid note")
        XCTAssertEqual(model.notes.first { $0.id == "damaged-note" }?.title, "待恢复的笔记")
        XCTAssertEqual(try Data(contentsOf: valid), validBytes)
        XCTAssertEqual(try Data(contentsOf: damaged), damagedBytes)
    }
    @MainActor func testValidatedCreationRejectsRawParametersAndModelUsesFactoryNotebook() async throws {
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024)
        let invalid = PagedPreviewNotebook.companion.createValidated(documentId: "invalid", title: "title", sessionNonce: "swift",
            width: .nan, height: 842, paper: .blank, budget: budget, ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(invalid.notebook); XCTAssertEqual(invalid.failure, .invalidPage)
        let badId = PagedPreviewNotebook.companion.createValidated(documentId: String(repeating: "a", count: 129), title: "title", sessionNonce: "swift",
            width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(badId.notebook); XCTAssertEqual(badId.failure, .invalidDocumentId)
        let longTitle = PagedPreviewNotebook.companion.createValidated(documentId: "valid", title: String(repeating: "a", count: 121), sessionNonce: "swift",
            width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(longTitle.notebook); XCTAssertEqual(longTitle.failure, .invalidTitle)
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create(); let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.currentPageId.value.hasSuffix("-page-0"))
        draw(note); model.changed(); let expected = try note.capture().encode()
        model.close(); try await eventually("created notebook persisted before reopen") { model.current == nil && model.ownerRetirementStatus.pendingWrites == 0 }
        model.open(note.documentId)
        try await eventually("factory notebook reopens through original model") { model.current?.totalStrokeCount == 1 }
        XCTAssertEqual(try model.current!.capture().encode(), expected); model.close()
    }
    @MainActor func testValidatedOpeningReturnsTypedFailureAndUsesOriginalNotebook() throws {
        let root = DocumentRoot.companion.empty(id: SceneId(value: "validated-swift"), title: "unchanged",
            firstPage: PageDescriptor(id: PageId(value: "page"), layerId: LayerId(value: "layer"),
                width: 595, height: 842, paper: .blank, contentRevision: 0))
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024)
        let refused = PagedPreviewNotebook.companion.open(initial: root, sessionNonce: "bad nonce", budget: budget,
            ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(refused.notebook); XCTAssertEqual(refused.failure, .invalidSessionNonce)
        let opening = PagedPreviewNotebook.companion.open(initial: root, sessionNonce: "swift-valid", budget: budget,
            ownerCheck: { precondition(Thread.isMainThread) })
        XCTAssertNil(opening.failure)
        let note = try XCTUnwrap(opening.notebook)
        XCTAssertTrue(note.snapshot() === root)
        draw(note); XCTAssertEqual(note.totalStrokeCount, 1)
        XCTAssertEqual(root.scene.objectCount, 0); XCTAssertTrue(note.retire())
    }
    @MainActor func testFullSaveLedgerRejectsRetirementUntilRetainedWritesAreExplicitlyRetried() async throws {
        let dir = directory(); try Data("blocked".utf8).write(to: dir)
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        var accepted: [String: String] = [:]
        for _ in 0..<8 {
            model.create(); let note = try XCTUnwrap(model.current)
            accepted[note.documentId] = try note.capture().encode()
            model.close(); XCTAssertNil(model.current)
        }
        model.create(); let blocked = try XCTUnwrap(model.current)
        accepted[blocked.documentId] = try blocked.capture().encode()
        XCTAssertEqual(model.beginOwnerRetirement(), .saveRejected)
        XCTAssertTrue(model.current === blocked); XCTAssertEqual(model.ownerRetirementStatus.phase, .active)
        XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 8)
        try await eventually("all accepted failed snapshots remain retryable") { model.ownerRetirementStatus.retryRequired == 8 }
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("explicit retry frees old document slots") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertTrue(model.current === blocked)
        var finished = false
        XCTAssertEqual(model.beginOwnerRetirement { state in
            XCTAssertTrue(state.workerStopped); XCTAssertEqual(state.pendingWrites, 0); finished = true
        }, .started)
        try await eventually("ninth document saves before owner retirement") { finished }
        for (id, expected) in accepted {
            XCTAssertEqual(try storedText(dir.appendingPathComponent(id + ".ncp")), expected)
        }
    }
    @MainActor func testOwnerRetirementWritesAcceptedRootThenStopsAndReleasesOwner() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        var model: PreviewModel? = PreviewModel(directory: dir)
        model?.create()
        let note = try XCTUnwrap(model?.current); draw(note); model?.changed()
        let expected = try note.capture().encode(), file = dir.appendingPathComponent(note.documentId + ".ncp")
        weak var observer = model
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertEqual(status.phase, .retired); XCTAssertTrue(status.workerStopped)
            XCTAssertEqual(status.pendingWrites, 0); XCTAssertEqual(status.renderBytes, 0)
            finished = true
        }, .started)
        XCTAssertNil(model?.current)
        model?.create(); model?.open(note.documentId); model?.prepareExport()
        XCTAssertNil(model?.current); XCTAssertFalse(model?.transferBusy ?? true)
        XCTAssertEqual(model?.beginOwnerRetirement(), .alreadyRetiring)
        model = nil
        try await eventually("owner retirement completed") { finished && observer == nil }
        XCTAssertEqual(try storedText(file), expected)
    }
    @MainActor func testOwnerReferenceDropKeepsFailedWriteUntilOriginalRetirement() async throws {
        let dir = directory(); try Data("blocked".utf8).write(to: dir)
        defer { try? FileManager.default.removeItem(at: dir) }
        var model: PreviewModel? = PreviewModel(directory: dir); model?.create()
        let note = try XCTUnwrap(model?.current); draw(note); model?.changed()
        let identity = ObjectIdentifier(try XCTUnwrap(model))
        let expected = try note.capture().encode(), file = dir.appendingPathComponent(note.documentId + ".ncp")
        weak var observer = model
        model = nil
        try await eventually("original owner retains failed accepted write before retirement") {
            observer?.ownerRetirementStatus.retryRequired == 1
        }
        model = try XCTUnwrap(observer)
        XCTAssertEqual(ObjectIdentifier(model!), identity); XCTAssertTrue(model?.current === note)
        XCTAssertEqual(model?.ownerRetirementStatus.phase, .active)
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertEqual(model?.retryRetainedWrites(), true)
        try await eventually("original owner writes repaired file") { model?.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try storedText(file), expected)
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertTrue(status.workerStopped); XCTAssertEqual(status.pendingWrites, 0); finished = true
        }, .started)
        model = nil
        try await eventually("explicit retirement releases original owner") { finished && observer == nil }
    }
    @MainActor func testOwnerRetirementRetainsFailedWritesUntilExplicitRepairAndRetry() async throws {
        let dir = directory(); try Data("blocked".utf8).write(to: dir)
        defer { try? FileManager.default.removeItem(at: dir) }
        var model: PreviewModel? = PreviewModel(directory: dir); model?.create()
        let note = try XCTUnwrap(model?.current); draw(note); model?.changed()
        let expected = try note.capture().encode(), file = dir.appendingPathComponent(note.documentId + ".ncp")
        weak var observer = model
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertTrue(status.workerStopped); XCTAssertEqual(status.pendingWrites, 0); finished = true
        }, .started)
        model = nil
        try await eventually("failed retirement still holds original write") { observer?.ownerRetirementStatus.retryRequired == 1 }
        XCTAssertFalse(finished); XCTAssertNotNil(observer)
        XCTAssertEqual(observer?.ownerRetirementStatus.phase, .retiring)
        XCTAssertFalse(observer?.ownerRetirementStatus.workerStopped ?? true)
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertEqual(observer?.retryRetainedWrites(), true)
        try await eventually("repair releases the original owner") { finished && observer == nil }
        XCTAssertEqual(try storedText(file), expected)
    }
    @MainActor func testOwnerRetirementRefusesActiveInputAndOutstandingExportWithoutCancellingThem() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        XCTAssertEqual(model.beginOwnerRetirement(), .inputPending)
        XCTAssertTrue(note.hasActiveStroke); XCTAssertEqual(model.ownerRetirementStatus.phase, .active)
        note.cancelStroke() // Explicit caller cancellation, not a side effect of retirement refusal.
        model.prepareExport()
        XCTAssertEqual(model.beginOwnerRetirement(), .transferPending)
        try await eventually("export is held by original consumer") { !model.transferBusy && model.exportDocument != nil }
        let bytes = model.exportDocument?.data
        XCTAssertEqual(model.beginOwnerRetirement(), .transferPending)
        XCTAssertEqual(model.exportDocument?.data, bytes)
        model.finishExport()
        var finished = false
        XCTAssertEqual(model.beginOwnerRetirement { _ in finished = true }, .started)
        try await eventually("idle terminal owner stops") { finished }
        XCTAssertEqual(model.beginOwnerRetirement(), .retired)
        XCTAssertFalse(model.retryRetainedWrites())
    }
    @MainActor func testSavedIdentitySkipsUnchangedIOButChangedFailureRemainsRetryable() async throws {
        let dir = directory(), moved = directory()
        defer { try? FileManager.default.removeItem(at: dir); try? FileManager.default.removeItem(at: moved) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current)
        draw(note); model.changed()
        let file = dir.appendingPathComponent(note.documentId + ".ncp")
        let original = try note.capture().encode()
        let savedIdentity = note.snapshot()
        defer { withExtendedLifetime(savedIdentity) {} }
        try await eventually("initial saved marker") { model.status.hasPrefix("已保存") && (try? storedText(file)) == original }
        try FileManager.default.moveItem(at: dir, to: moved)
        try Data("blocked directory".utf8).write(to: dir)
        XCTAssertTrue(model.save()); XCTAssertTrue(model.status.hasPrefix("已保存"))
        XCTAssertTrue(note.rename(value: "Changed while storage unavailable")); model.changed()
        try await eventually("changed root did not inherit saved marker") { model.status.contains("保存失败") }
        let changed = try note.capture().encode()
        XCTAssertNotEqual(changed, original)
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.moveItem(at: moved, to: dir)
        XCTAssertTrue(model.save())
        try await eventually("repair saves retained current root") { model.status.hasPrefix("已保存") && (try? storedText(file)) == changed }
        model.close(); XCTAssertNil(model.current)
        let reopened = PreviewModel(directory: dir); reopened.open(note.documentId)
        try await eventually("reopen adopts saved revision") { reopened.current != nil }
        XCTAssertTrue(reopened.save())
        try await eventually("reopened save completes even if weak identity expires") { reopened.status.hasPrefix("已保存") }
        reopened.close()
    }
    @MainActor func testPendingExportKeepsFirstCapturedContentUntilConsumerClearsIt() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current); draw(note)
        let original = try note.capture().encode()
        model.prepareExport()
        XCTAssertTrue(note.rename(value: "Later export"))
        model.prepareExport() // A second request cannot replace the accepted capture.
        try await eventually("first export ready") { !model.transferBusy && model.exportDocument != nil }
        let first = try XCTUnwrap(model.exportDocument?.data)
        XCTAssertEqual(model.exportRetainedByteCharge, 512 + first.count)
        XCTAssertEqual(String(data: first, encoding: .utf8), original)
        model.prepareExport(); XCTAssertEqual(model.exportDocument?.data, first)
        model.importCopy(try androidFixture())
        XCTAssertFalse(model.transferBusy)
        XCTAssertEqual(model.exportDocument?.data, first)
        XCTAssertTrue(model.current === note)
        model.finishExport() // Same ownership release as exporter cancellation/completion.
        XCTAssertEqual(model.exportRetainedByteCharge, 0)
        model.prepareExport()
        let later = try note.capture().encode()
        try await eventually("next export admitted after clear") { !model.transferBusy && model.exportDocument != nil }
        XCTAssertEqual(String(data: try XCTUnwrap(model.exportDocument?.data), encoding: .utf8), later)
        model.finishExport(); XCTAssertTrue(model.save())
        try await eventually("post-export root saved") { model.status.hasPrefix("已保存") }
        model.close()
    }
    @MainActor func testExportResultCapacityRefusalKeepsSourceAndExactChargeUntilConsumerRelease() async throws {
        let fixture = try PagedPreviewNotebook.companion.create(documentId: "export-budget", title: "中文😀", sessionNonce: "export-budget")
        draw(fixture)
        let root = fixture.snapshot(), encoded = try fixture.capture().encode()
        let bytes = Data(encoded.utf8), charge = 512 + bytes.count
        XCTAssertNotEqual(bytes.count, encoded.utf16.count)
        for limit in [0, charge - 1, charge] {
            let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
            let model = PreviewModel(directory: dir, exportResultByteLimit: limit)
            try model.adopt(root, persisted: false)
            XCTAssertTrue(model.save())
            try await eventually("source written before export capacity check") { model.status.hasPrefix("已保存") }
            let file = dir.appendingPathComponent("export-budget.ncp")
            let original = try storedBytes(file)
            model.prepareExport()
            try await eventually("original worker export completes") { !model.transferBusy }
            XCTAssertTrue(model.current?.snapshot() === root)
            XCTAssertEqual(try storedBytes(file), original)
            if limit < charge {
                XCTAssertNil(model.exportDocument); XCTAssertEqual(model.exportRetainedByteCharge, 0)
                XCTAssertEqual(model.status, "备份超过预览导出容量，原笔记仍保留")
                if limit == charge - 1 {
                    XCTAssertTrue(model.current!.rename(value: "a"))
                    let smaller = try model.current!.capture().encode()
                    model.prepareExport()
                    try await eventually("same owner retries smaller result at unchanged capacity") { !model.transferBusy && model.exportDocument != nil }
                    XCTAssertEqual(model.exportDocument?.data, Data(smaller.utf8))
                    XCTAssertEqual(model.exportRetainedByteCharge, 512 + smaller.utf8.count)
                    model.finishExport(); XCTAssertEqual(model.exportRetainedByteCharge, 0)
                }
            } else {
                XCTAssertEqual(model.exportDocument?.data, bytes)
                XCTAssertEqual(model.exportRetainedByteCharge, charge)
                XCTAssertEqual(model.beginOwnerRetirement(), .transferPending)
                model.prepareExport(); XCTAssertEqual(model.exportDocument?.data, bytes)
                XCTAssertEqual(model.exportRetainedByteCharge, charge)
                model.finishExport(); model.finishExport()
                XCTAssertNil(model.exportDocument); XCTAssertEqual(model.exportRetainedByteCharge, 0)
                model.prepareExport()
                try await eventually("same result accepted after consumer releases prior one") { !model.transferBusy && model.exportDocument != nil }
                XCTAssertEqual(model.exportDocument?.data, bytes)
                XCTAssertEqual(model.exportRetainedByteCharge, charge)
                model.finishExport(); XCTAssertEqual(model.exportRetainedByteCharge, 0)
            }
            XCTAssertEqual(model.beginOwnerRetirement(), .started)
            try await eventually("export owner drains after release or refusal") { model.ownerRetirementStatus.phase == .retired }
        }
    }
    @MainActor func testCatalogCapacityPreservesCompleteOldRowsAndChargesRetainedOverlay() async throws {
        let dir = directory(), held = directory()
        defer { try? FileManager.default.removeItem(at: dir); try? FileManager.default.removeItem(at: held) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        func fixture(_ id: String, title: String = "中文😀") -> String {
            "NCPREVIEW\t2\nD\t\(id)\t\(title)\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n"
        }
        for id in ["catalog-a", "catalog-b"] { try Data(fixture(id).utf8).write(to: dir.appendingPathComponent(id + ".ncp")) }
        for limit in [Int64(0), 1587, 1588] {
            let model = PreviewModel(directory: dir, catalogResultByteLimit: limit)
            if limit < 1588 {
                try await eventually("catalog quota refuses whole result") { model.catalogError }
                XCTAssertTrue(model.notes.isEmpty); XCTAssertEqual(model.catalogRetainedByteCharge, 0)
                XCTAssertEqual(model.status, "列表超过预览元数据容量，原列表与文件仍保留")
            } else {
                try await eventually("exact metadata bytes accepted") { model.notes.count == 2 }
                XCTAssertFalse(model.catalogError); XCTAssertEqual(model.catalogRetainedByteCharge, 1588)
                let extra = dir.appendingPathComponent("extra.ncp")
                try Data(fixture("extra").utf8).write(to: extra)
                model.refresh(); try await eventually("larger metadata result refuses without replacing prior rows") { model.catalogError }
                XCTAssertEqual(model.notes.count, 2); XCTAssertEqual(model.catalogRetainedByteCharge, 1588)
                XCTAssertEqual(model.status, "列表超过预览元数据容量，原列表与文件仍保留")
                try FileManager.default.removeItem(at: extra)
                model.refresh(); try await eventually("same catalog owner repairs capacity refusal") { !model.catalogError }
            }
            XCTAssertEqual(model.beginOwnerRetirement(), .started)
            try await eventually("catalog owner retires") { model.ownerRetirementStatus.phase == .retired }
            XCTAssertEqual(model.catalogRetainedByteCharge, 0)
        }
        let model = PreviewModel(directory: dir)
        try await eventually("two initial disk notes") { model.notes.count == 2 }
        try FileManager.default.moveItem(at: dir, to: held); try Data("blocked".utf8).write(to: dir)
        model.refresh()
        try await eventually("IO failure reaches existing list owner") { model.catalogError }
        XCTAssertEqual(Set(model.notes.map { $0.id }), Set(["catalog-a", "catalog-b"]))
        try FileManager.default.removeItem(at: dir); try FileManager.default.moveItem(at: held, to: dir)
        model.refresh(); try await eventually("catalog IO repair") { !model.catalogError }
        let title = String(repeating: "中", count: 118) + "😀"
        for index in 2..<2000 {
            let number = String(index), id = "n" + String(repeating: "0", count: 127 - number.count) + number
            try Data(fixture(id, title: title).utf8).write(to: dir.appendingPathComponent(id + ".ncp"))
        }
        model.refresh(); try await eventually("all 2000 notes without truncation") { model.notes.count == 2000 && !model.catalogError }
        XCTAssertEqual(model.notes.filter { $0.id.utf16.count == 128 && $0.title == title }.count, 1998)
        let ids = Set(model.notes.map { $0.id })
        let overflow = dir.appendingPathComponent("overflow.ncp")
        try Data(fixture("overflow").utf8).write(to: overflow)
        model.refresh(); try await eventually("2001 explicitly refused") { model.catalogError }
        XCTAssertEqual(Set(model.notes.map { $0.id }), ids)
        XCTAssertEqual(try String(contentsOf: overflow, encoding: .utf8), fixture("overflow"))
        try FileManager.default.removeItem(at: overflow)
        model.refresh(); try await eventually("full catalog recovers after capacity repair") { !model.catalogError }
        try FileManager.default.moveItem(at: dir, to: held); try Data("blocked".utf8).write(to: dir)
        for _ in 0..<8 {
            model.create(); XCTAssertNotNil(model.current)
            XCTAssertTrue(model.current!.rename(value: String(repeating: "中", count: 120)))
            XCTAssertTrue(model.save()); model.close(); XCTAssertNil(model.current)
        }
        try await eventually("eight accepted writes retained after IO failure") { model.ownerRetirementStatus.retryRequired == 8 }
        model.refresh(); try await eventually("ledger overlays complete old disk list") { model.notes.count == 2008 && model.catalogError }
        XCTAssertEqual(model.notes.filter { $0.title.hasSuffix("（未保存）") }.count, 8)
        XCTAssertLessThanOrEqual(model.catalogRetainedByteCharge, 2 * 1024 * 1024)
        try FileManager.default.removeItem(at: dir); try FileManager.default.moveItem(at: held, to: dir)
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("original ledger writes complete after repair") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("catalog owner releases snapshot on retirement") { model.ownerRetirementStatus.phase == .retired }
        XCTAssertEqual(model.catalogRetainedByteCharge, 0)
    }
    @MainActor func testReleasingExportBudgetResumesWaitingSave() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let note = try PagedPreviewNotebook.companion.create(documentId: "export-save", title: "Before", sessionNonce: "export-save")
        let originalRoot = note.snapshot()
        let original = Data(try note.capture().encode().utf8)
        let exportCharge = Int64(512 + original.count)
        XCTAssertTrue(note.rename(value: "Waiting for export budget"))
        let edited = try note.capture().encode()
        let limit = note.capture().encodingWorkByteCharge
        let model = PreviewModel(directory: dir, storageWorkBytes: limit)
        try model.adopt(originalRoot, persisted: false)
        let current = try XCTUnwrap(model.current)
        let file = dir.appendingPathComponent(current.documentId + ".ncp")
        XCTAssertTrue(model.save())
        try await eventually("initial note saved") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.prepareExport()
        try await eventually("real backup occupies storage budget") { model.exportDocument != nil }
        XCTAssertEqual(Int64(model.exportRetainedByteCharge), exportCharge)
        let worker = try XCTUnwrap(Mirror(reflecting: model).descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
        // Rendering submits directly to this worker, without going through request or pumpWrites.
        let directJob = try worker.submit(input: (), chargedBytes: limit, compute: { _ in () },
                                          receive: { _, _ in .acknowledged })
        guard case .rejected(.byteCapacity) = directJob else {
            XCTFail("Direct worker submission bypassed the retained export charge")
            return
        }
        XCTAssertTrue(current.rename(value: "Waiting for export budget"))
        XCTAssertEqual(current.capture().encodingWorkByteCharge, limit)
        XCTAssertTrue(model.save())
        XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 1)
        XCTAssertEqual(model.ownerRetirementStatus.inFlightWrites, 0)
        XCTAssertEqual(model.ownerRetirementStatus.retryRequired, 0)
        XCTAssertEqual(try storedBytes(file), original)
        model.finishExport()
        try await eventually("export release redispatches the save") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try storedText(file), edited)
        XCTAssertTrue(model.status.hasPrefix("已保存"))
        model.close()
    }
    @MainActor func testLateExportCannotPresentBackupAfterLeavingItsNote() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let original = try XCTUnwrap(model.current)
        let originalId = original.documentId
        draw(original)
        let originalBytes = try original.capture().encode()
        model.prepareExport()
        XCTAssertTrue(model.transferBusy)
        model.close()
        XCTAssertNil(model.current)
        model.create()
        let next = try XCTUnwrap(model.current)
        XCTAssertNotEqual(next.documentId, originalId)
        try await eventually("old export completes without presenting") { !model.transferBusy }
        XCTAssertNil(model.exportDocument)
        XCTAssertTrue(model.current === next)
        model.prepareExport()
        try await eventually("current note can export") { model.exportDocument != nil }
        XCTAssertEqual(String(data: try XCTUnwrap(model.exportDocument?.data), encoding: .utf8),
                       try next.capture().encode())
        model.close()
        XCTAssertNil(model.exportDocument)
        let originalURL = dir.appendingPathComponent(originalId + ".ncp")
        XCTAssertEqual(try storedText(originalURL), originalBytes)
    }
    @MainActor func testNativeScalarBatchBridgeValidatesLengthsAndCopiesAcceptedData() throws {
        func data<T>(_ values: [T]) -> NSData {
            values.withUnsafeBufferPointer { NSData(bytes: $0.baseAddress, length: $0.count * MemoryLayout<T>.stride) }
        }
        let note = try PagedPreviewNotebook.companion.create(documentId: "native-batch", title: "batch", sessionNonce: "native-batch")
        func offer(_ phase: PointerPhase, _ time: Int64, _ x: NSData, _ y: NSData, _ p: NSData, _ t: NSData) -> PreviewInputResult {
            ApplePreviewInput.shared.offer(notebook: note, phase: phase, eventTimeMicros: time, xs: x as Data, ys: y as Data, pressures: p as Data, times: t as Data)
        }
        let empty = NSData()
        let oversized = offer(.down, 0, Data(count: (Int(note.inputBatchLimit) + 1) * 8) as NSData, empty, empty, empty)
        XCTAssertFalse(oversized.admitted); XCTAssertEqual(oversized.failure?.kind, .inputBatchCapacity)
        let badLength = offer(.down, 1, Data([0xff]) as NSData, empty, empty, empty)
        XCTAssertFalse(badLength.admitted); XCTAssertEqual(badLength.acceptedSamples, 0)
        let mutableX = data([1.0, 2.0]).mutableCopy() as! NSMutableData
        let down = offer(.down, 2, mutableX, data([3.0, 4.0]), data([Float(0.2), Float(0.3)]), data([Int64(1), Int64(2)]))
        XCTAssertEqual(down.disposition, .accepted); XCTAssertEqual(down.acceptedSamples, 2)
        mutableX.resetBytes(in: NSRange(location: 0, length: mutableX.length))
        let badTail = offer(.move, 4, data([3.0, Double.nan]), data([5.0, 6.0]), data([Float(0.4), Float(0.5)]), data([Int64(3), Int64(4)]))
        XCTAssertFalse(badTail.admitted); XCTAssertEqual(badTail.activeSamples, 2); XCTAssertEqual(badTail.acceptedSamples, 0)
        let good = offer(.move, 4, data([3.0, 4.0]), data([5.0, 6.0]), data([Float(0.4), Float(0.5)]), data([Int64(3), Int64(4)]))
        XCTAssertTrue(good.admitted)
        let up = offer(.up, 4, empty, empty, empty, empty)
        XCTAssertEqual(up.disposition, .committed); XCTAssertEqual(up.acceptedSamples, 0)
        XCTAssertEqual(note.pointCount(index: 0), 4); XCTAssertEqual(note.pointX(index: 0, point: 0), 1)
        XCTAssertEqual(note.pointY(index: 0, point: 0), 3); XCTAssertEqual(note.pointPressure(index: 0, point: 0), Float(0.2))
        XCTAssertEqual(note.stroke(index: 0).samples.timeMicros(index: 3), 4)
    }
    @MainActor func testTypedEditModelRejectsInvalidParametersWithoutLosingActiveInk() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current), before = note.snapshot()
        XCTAssertTrue(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 1))
        model.applyEdit(PreviewEditSetPaper(width: .nan, height: 500, paper: .grid))
        XCTAssertEqual(note.lastFailure?.kind, PreviewFailureKind.invalidArgument)
        XCTAssertEqual(model.status, "操作参数无效，请检查后重试")
        XCTAssertTrue(note.hasActiveStroke); XCTAssertTrue(note.snapshot() === before)
        model.applyEdit(PreviewEditUndo.shared)
        XCTAssertEqual(note.lastFailure?.kind, PreviewFailureKind.historyEmpty); XCTAssertTrue(note.hasActiveStroke)
        XCTAssertEqual(model.status, "没有可撤销或重做的操作")
        let invalidId = note.edit(request: PreviewEditSelectPage(pageId: ""))
        XCTAssertFalse(invalidId.accepted); XCTAssertEqual(invalidId.failure?.kind, PreviewFailureKind.invalidArgument)
        XCTAssertTrue(note.endStroke(x: 3, y: 4, pressure: 0.6, timeMicros: 2)); XCTAssertEqual(note.pointCount(index: 0), 2)
        model.applyEdit(PreviewEditRename(title: "合法😀")); model.applyEdit(PreviewEditInsertPage.shared)
        XCTAssertEqual(note.pageCount, 2); XCTAssertNil(note.lastFailure)
        let file = dir.appendingPathComponent(note.documentId + ".ncp"), expected = try note.capture().encode()
        try await eventually("typed edits save through original ledger") { model.ownerRetirementStatus.pendingWrites == 0 && (try? storedText(file)) == expected }
        model.close(); XCTAssertNil(model.current)
        let reopened = try PagedPreviewCodec.shared.decode(text: storedText(file))
        XCTAssertEqual(reopened.title, "合法😀"); XCTAssertEqual(reopened.pageCount, 2); XCTAssertEqual(reopened.scene.objectCount, 1)
    }
    @MainActor func testAuthorityConstructionFailureIsRecoverableInSwift() throws {
        // Swift strings cannot inject malformed UTF-16. Exercise the same annotated
        // constructor's IllegalArgumentException using a representable over-budget root.
        let text = "NCPREVIEW\t2\nD\ttitle-host\t合法😀\t2\t0\t0\nG\tfirst\tlayer-a\t400\t400\tBLANK\t0\nG\tsecond\tlayer-b\t400\t400\tBLANK\t0\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let budget = try DocumentBudget(maxPages: 1, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128,
            journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024)
        XCTAssertThrowsError(try MemoryDocumentAuthority(initial: root, budget: budget, ownerCheck: {}))
        let valid = try MemoryDocumentAuthority(initial: root, budget: DocumentBudget(maxPages: 128, maxObjects: 5000,
            liveBytes: 8*1024*1024, journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024,
            historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: {})
        XCTAssertEqual(valid.snapshot().title, "合法😀")
    }
    func testSharedBrushContoursMatchAnalyticCoverageOffscreen() throws {
        struct Fixture: Decodable {
            struct Case: Decodable { let name: String; let alpha: Double; let contours: [[[Double]]]; let oracle_mask: [String] }
            let width: Int; let height: Int; let fill_rule: String; let cases: [Case]
        }
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "brush-paths", withExtension: "json"))
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        XCTAssertEqual(fixture.fill_rule, "nonzero-once"); XCTAssertEqual(fixture.cases.count, 6)
        var testedPixels = 0
        for c in fixture.cases {
            let path = CGMutablePath()
            for contour in c.contours {
                for (index, point) in contour.enumerated() {
                    let p = CGPoint(x: point[0], y: point[1])
                    if index == 0 { path.move(to: p) } else { path.addLine(to: p) }
                }
                path.closeSubpath()
            }
            for antialias in [false, true] {
                var pixels = [UInt8](repeating: 0, count: fixture.width * fixture.height * 4)
                try pixels.withUnsafeMutableBytes { bytes in
                    let context = try XCTUnwrap(CGContext(data: bytes.baseAddress, width: fixture.width, height: fixture.height,
                        bitsPerComponent: 8, bytesPerRow: fixture.width * 4, space: CGColorSpaceCreateDeviceRGB(),
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
                    context.setAllowsAntialiasing(antialias); context.setShouldAntialias(antialias)
                    // Fixture uses top-down scene pixels; raw CGBitmapContext rows
                    // are vertically reversed relative to its default user space.
                    context.translateBy(x: 0, y: CGFloat(fixture.height))
                    context.scaleBy(x: 1, y: -1)
                    context.setFillColor(red: 1, green: 1, blue: 1, alpha: c.alpha)
                    context.addPath(path); context.fillPath(using: .winding) // ONE compound fill.
                }
                for y in 0..<fixture.height {
                    let row = Array(c.oracle_mask[y])
                    for x in 0..<fixture.width where row[x] != "?" {
                        let actual = Int(pixels[(y * fixture.width + x) * 4 + 3])
                        let expected = row[x] == "#" ? Int((c.alpha * 255).rounded()) : 0
                        XCTAssertLessThanOrEqual(abs(actual - expected), 1, "\(c.name) AA=\(antialias) x=\(x) y=\(y) expected=\(expected) actual=\(actual)")
                        testedPixels += 1
                    }
                }
            }
        }
        XCTAssertGreaterThan(testedPixels, 20000)
    }
    private func directory() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("NoteCoreHostTests-" + UUID().uuidString, isDirectory: true)
    }
    @MainActor private func eventually(_ message: String, _ predicate: () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(8)
        while !predicate() && Date() < deadline { try await Task.sleep(nanoseconds: 20_000_000) }
        XCTAssertTrue(predicate(), message)
    }
    private func draw(_ note: PagedPreviewNotebook, x: Double = 100) {
        XCTAssertTrue(note.beginStroke(x: x, y: 200, pressure: 0.3, timeMicros: 1))
        XCTAssertTrue(note.endStroke(x: x + 50, y: 250, pressure: 0.8, timeMicros: 2))
    }
    private func androidFixture() throws -> URL {
        try XCTUnwrap(Bundle(for: Self.self).url(forResource: "android-paged-v2", withExtension: "ncp"))
    }
    @MainActor func testActualAndroidFileImportsFreshIdsAndExportsAllPages() async throws {
        let sourceURL = try androidFixture(), original = try Data(contentsOf: sourceURL)
        let source = try PagedPreviewCodec.shared.decode(text: String(decoding: original, as: UTF8.self))
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let exports = directory(); defer { try? FileManager.default.removeItem(at: exports) }
        try FileManager.default.createDirectory(at: exports, withIntermediateDirectories: true)
        let model = PreviewModel(directory: dir); model.importCopy(sourceURL)
        try await eventually("Android root imported") { !model.transferBusy }
        let note = try XCTUnwrap(model.current), copy = note.snapshot()
        XCTAssertEqual(copy.pageCount, 3); XCTAssertEqual(copy.scene.objectCount, 3)
        func assertRemapped(_ from: DocumentRoot, _ to: DocumentRoot) {
            XCTAssertNotEqual(from.id.value, to.id.value)
            XCTAssertEqual(from.title, to.title)
            XCTAssertEqual(from.pageCount, to.pageCount)
            XCTAssertEqual(from.scene.objectCount, to.scene.objectCount)
            XCTAssertTrue(Set(from.pages().map { $0.id.value }).isDisjoint(with: to.pages().map { $0.id.value }))
            XCTAssertTrue(Set(from.pages().map { $0.layerId.value }).isDisjoint(with: to.pages().map { $0.layerId.value }))
            XCTAssertTrue(Set(from.scene.objects().map { $0.id.value }).isDisjoint(with: to.scene.objects().map { $0.id.value }))
            for (a, b) in zip(from.pages(), to.pages()) {
                XCTAssertEqual(a.width, b.width); XCTAssertEqual(a.height, b.height); XCTAssertEqual(a.paper, b.paper)
                let old = from.pageObjects(id: a.id), new = to.pageObjects(id: b.id)
                XCTAssertEqual(old.count, new.count)
                for (before, after) in zip(old, new) {
                    XCTAssertEqual(before.brush, after.brush); XCTAssertEqual(before.transform, after.transform)
                    XCTAssertEqual(before.samples, after.samples)
                }
            }
        }
        assertRemapped(source, copy)
        model.applyEdit(PreviewEditSelectPage(pageId: note.page(index: 2).id.value), content: false)
        model.prepareExport(); try await eventually("whole root export ready") { !model.transferBusy }
        let exported = try XCTUnwrap(model.exportDocument)
        XCTAssertEqual(String(decoding: exported.data, as: UTF8.self), try note.capture().encode())
        let backup = exports.appendingPathComponent("round-trip.ncp")
        try exported.data.write(to: backup)
        model.close()
        XCTAssertNil(model.current)
        model.importCopy(backup)
        try await eventually("exported copy imported") { !model.transferBusy }
        let restored = try XCTUnwrap(model.current).snapshot()
        assertRemapped(copy, restored)
        XCTAssertEqual(try storedBytes(dir.appendingPathComponent(copy.id.value + ".ncp")), exported.data)
        XCTAssertEqual(try storedText(dir.appendingPathComponent(restored.id.value + ".ncp")),
                       try PagedPreviewCodec.shared.encode(root: restored))
        XCTAssertEqual(try Data(contentsOf: backup), exported.data)
        XCTAssertEqual(try Data(contentsOf: sourceURL), original)
        model.close()
        let returned = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "android-return-from-apple", withExtension: "ncp"))
        let returnedBytes = try Data(contentsOf: returned)
        let returnedRoot = try PagedPreviewCodec.shared.decode(text: String(decoding: returnedBytes, as: UTF8.self))
        XCTAssertEqual(returnedRoot.pageCount, 2)
        XCTAssertEqual(returnedRoot.scene.objectCount, 3)
        model.importCopy(returned)
        try await eventually("actual Android return imported") { !model.transferBusy }
        let roundTrip = try XCTUnwrap(model.current).snapshot()
        assertRemapped(returnedRoot, roundTrip)
        XCTAssertEqual(try storedText(dir.appendingPathComponent(roundTrip.id.value + ".ncp")),
                       try PagedPreviewCodec.shared.encode(root: roundTrip))
        XCTAssertEqual(try Data(contentsOf: returned), returnedBytes)
        model.close()
    }
    @MainActor func testUnsupportedBrushAndCorruptUTF8DoNotCreateCopyOrChangeSource() async throws {
        let dir = directory(), inputs = directory()
        try FileManager.default.createDirectory(at: inputs, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir); try? FileManager.default.removeItem(at: inputs) }
        let supported = try String(contentsOf: androidFixture(), encoding: .utf8)
        let unsupported = supported.replacingOccurrences(of: "MONOLINE", with: "PRESSURE")
        let url = inputs.appendingPathComponent("unsupported.ncp"); try Data(unsupported.utf8).write(to: url)
        let model = PreviewModel(directory: dir); model.importCopy(url)
        try await eventually("unsupported brush returns failure") { !model.transferBusy }
        XCTAssertNil(model.current); XCTAssertEqual(model.status, "导入失败：当前预览不支持此笔记内容，原文件已保留")
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), unsupported)
        XCTAssertTrue(try PreviewFileIO.catalog(dir).isEmpty)
        let corrupt = inputs.appendingPathComponent("bad-utf.ncp"); try Data([0xff]).write(to: corrupt)
        model.importCopy(corrupt); try await eventually("bad UTF returns failure") { !model.transferBusy }
        XCTAssertNil(model.current); XCTAssertEqual(try Data(contentsOf: corrupt), Data([0xff]))
        XCTAssertEqual(model.status, "导入失败：笔记文本编码无效，原文件已保留")
        let invalid = inputs.appendingPathComponent("invalid.ncp")
        let invalidBytes = Data("NCPREVIEW\t999\n".utf8)
        try invalidBytes.write(to: invalid)
        model.importCopy(invalid); try await eventually("unknown version returns failure") { !model.transferBusy }
        XCTAssertEqual(model.status, "导入失败：笔记格式无效或版本不支持，原文件已保留")
        XCTAssertEqual(try Data(contentsOf: invalid), invalidBytes)
        let oversized = inputs.appendingPathComponent("oversized.ncp")
        try Data().write(to: oversized)
        let size = PreviewFileIO.maxReadBytes + 1
        let handle = try FileHandle(forWritingTo: oversized)
        try handle.truncate(atOffset: UInt64(size))
        try handle.close()
        model.importCopy(oversized); try await eventually("byte limit returns failure") { !model.transferBusy }
        XCTAssertEqual(model.status, "导入失败：笔记文件超过预览读取容量，原文件已保留")
        XCTAssertEqual(try oversized.resourceValues(forKeys: [.fileSizeKey]).fileSize, size)
        let missing = inputs.appendingPathComponent("missing.ncp")
        model.importCopy(missing); try await eventually("missing source returns failure") { !model.transferBusy }
        XCTAssertEqual(model.status, "导入失败：笔记文件读取失败，请检查文件后重试")
        XCTAssertNil(model.current)
        XCTAssertTrue(try PreviewFileIO.catalog(dir).isEmpty)
    }
    @MainActor func testImportFromDepartedWindowSavesCopyForLibraryReopen() async throws {
        let sourceURL = try androidFixture()
        let sourceBytes = try Data(contentsOf: sourceURL)
        let source = try PagedPreviewCodec.shared.decode(text: String(decoding: sourceBytes, as: UTF8.self))
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        let window = PreviewWindowState(model: model)
        window.appear()
        window.importCopy(sourceURL)
        XCTAssertTrue(model.transferBusy)
        // Invalidate before the main-thread executor can deliver the worker result.
        window.disappear()
        try await eventually("saved copy appears in the original catalog") {
            !model.transferBusy && model.notes.count == 1
        }
        XCTAssertNil(model.current)
        XCTAssertNil(window.current)
        XCTAssertEqual(model.editorCount, 0)
        let record = try XCTUnwrap(model.notes.first)
        let file = dir.appendingPathComponent(record.id + ".ncp")
        XCTAssertTrue(try PreviewFileIO.catalog(dir).isEmpty)
        XCTAssertEqual(try PreviewStore(dir).catalog().map { $0.id }, [record.id])
        let bytes = try storedBytes(file)
        let copy = try PagedPreviewCodec.shared.decode(text: String(decoding: bytes, as: UTF8.self))
        XCTAssertEqual(copy.id.value, record.id)
        XCTAssertNotEqual(copy.id.value, source.id.value)
        XCTAssertEqual(copy.title, source.title)
        XCTAssertEqual(copy.pageCount, source.pageCount)
        XCTAssertEqual(copy.scene.objectCount, source.scene.objectCount)
        XCTAssertEqual(try Data(contentsOf: sourceURL), sourceBytes)

        window.appear()
        window.open(record.id)
        try await eventually("visible library window reopens the saved copy") { window.current?.documentId == record.id }
        let reopened = try XCTUnwrap(window.current)
        XCTAssertEqual(Data(try reopened.capture().encode().utf8), bytes)
        XCTAssertEqual(window.leave(), .documentClosed)
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("import owner retires") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testLateImportCannotReplaceNewActiveOwner() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.importCopy(try androidFixture()); model.create()
        let active = try XCTUnwrap(model.current)
        try await eventually("import finishes alongside new note") { !model.transferBusy }
        XCTAssertTrue(model.current === active); XCTAssertEqual(active.pageCount, 1)
        try await eventually("both documents saved") { model.ownerRetirementStatus.pendingWrites == 0 && (try? PreviewStore(dir).catalog().count) == 2 }
        model.close()
    }
    @MainActor func testLateOpenCannotReplaceNewActiveOwner() async throws {
        let dir = directory(); try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let root = try PagedPreviewCodec.shared.decode(text: String(contentsOf: androidFixture(), encoding: .utf8))
        try PreviewFileIO.writeUTF8(PagedPreviewCodec.shared.encode(root: root), to: dir.appendingPathComponent(root.id.value + ".ncp"))
        let model = PreviewModel(directory: dir); model.open(root.id.value); model.create()
        let active = try XCTUnwrap(model.current)
        try await eventually("new active note saved after old read result") { model.status.hasPrefix("已保存") }
        XCTAssertTrue(model.current === active); XCTAssertNotEqual(active.documentId, root.id.value)
        model.close()
    }
    @MainActor func testUnrelatedSaveDoesNotRetryCurrentOpen() async throws {
        let dir = directory()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        for id in ["older", "newer"] {
            let fixture = try PagedPreviewNotebook.companion.create(documentId: id, title: id, sessionNonce: id)
            try PreviewFileIO.writeUTF8(fixture.capture().encode(), to: dir.appendingPathComponent(id + ".ncp"))
            XCTAssertTrue(fixture.retire())
        }
        let resultReady = DispatchSemaphore(value: 0), releaseRead = DispatchSemaphore(value: 0)
        let releaseNewerRead = DispatchSemaphore(value: 0)
        defer { releaseRead.signal(); releaseNewerRead.signal() }
        let lock = NSLock(); var reads = 0
        let readCharge = PagedPreviewCodec.shared.maximumDecodingWorkByteCharge()
        let model = PreviewModel(directory: dir, storageWorkBytes: 3 * readCharge, beforeOpenRead: {
            let read = lock.withLock { reads += 1; return reads }
            let gate = read == 1 ? releaseRead : releaseNewerRead
            if read <= 2 && gate.wait(timeout: .now() + 5) != .success {
                throw CocoaError(.fileReadUnknown)
            }
        })
        model.create()
        let original = try XCTUnwrap(model.current)
        let worker = try XCTUnwrap(Mirror(reflecting: model).descendant("$__lazy_storage_$_executor") as? AppleBoundedOwnerExecutor)
        try await eventually("initial owner work drains") { (try? worker.status().entries.isEmpty) == true }

        var opened = [String]()
        model.openForEditor("older") { opened.append($0.documentId) }
        // Deliver the first read while the unrelated save still awaits its owner ACK.
        let ready = try worker.submit(input: (), chargedBytes: 1, compute: { _ in resultReady.signal() },
                                      receive: { _, _ in .acknowledged })
        guard case .accepted = ready else { XCTFail("read sentinel was refused"); return }
        XCTAssertTrue(original.rename(value: "Saved while opening"))
        model.changed()
        releaseRead.signal()
        XCTAssertEqual(resultReady.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(try worker.drainResults(limit: 1).acknowledged, 1)
        XCTAssertEqual(opened, ["older"])
        XCTAssertEqual(model.current?.documentId, "older")
        model.openForEditor("newer") { opened.append($0.documentId) }

        await withCheckedContinuation { continuation in
            DispatchQueue.main.async { releaseNewerRead.signal(); continuation.resume() }
        }
        try await eventually("both open requests settle") { (try? worker.status().entries.isEmpty) == true }
        XCTAssertEqual(opened, ["older", "newer"])
        XCTAssertEqual(model.current?.documentId, "newer")
        XCTAssertEqual(lock.withLock { reads }, 2)
        let file = dir.appendingPathComponent(original.documentId + ".ncp")
        XCTAssertEqual(try PreviewRecoveryCodec.shared.header(text: storedText(file)).title,
                       "Saved while opening")
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retires") { model.ownerRetirementStatus.phase == .retired }
    }
    @MainActor func testPagedSaveCloseAndNewOwnerReadAllPages() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current), id = note.documentId
        draw(note); model.changed(); let first = note.currentPageId
        model.applyEdit(PreviewEditInsertPage.shared); XCTAssertEqual(note.pageCount, 2)
        XCTAssertTrue(note.selectPen(argb: Int32(bitPattern: 0xff3568be), width: 5, kind: .highlighter))
        draw(note, x: 200); model.changed()
        let beforeSelection = note.snapshot()
        model.applyEdit(PreviewEditSelectPage(pageId: first.value), content: false)
        XCTAssertTrue(note.snapshot() === beforeSelection)
        model.applyEdit(PreviewEditCopyPage.shared); XCTAssertEqual(note.totalStrokeCount, 3)
        model.applyEdit(PreviewEditDeletePage.shared); XCTAssertEqual(note.totalStrokeCount, 2)
        model.applyEdit(PreviewEditUndo.shared); XCTAssertEqual(note.totalStrokeCount, 3)
        let encoded = try note.capture().encode(), file = dir.appendingPathComponent(id + ".ncp")
        try await eventually("full root written") { model.ownerRetirementStatus.pendingWrites == 0 && (try? storedText(file)) == encoded && model.status.hasPrefix("已保存") }
        model.close(); XCTAssertNil(model.current)
        XCTAssertFalse(note.beginStroke(x: 1, y: 2, pressure: 0.5, timeMicros: 3))
        let reopened = PreviewModel(directory: dir); reopened.open(id)
        try await eventually("new owner receives disk root") { reopened.current != nil }
        let restored = try XCTUnwrap(reopened.current)
        XCTAssertEqual(try restored.capture().encode(), encoded)
        XCTAssertEqual(restored.pageCount, 3); XCTAssertEqual(restored.totalStrokeCount, 3)
        XCTAssertFalse(restored.canUndo)
        for index in 0..<restored.pageCount {
            reopened.applyEdit(PreviewEditSelectPage(pageId: restored.page(index: index).id.value), content: false)
            XCTAssertEqual(restored.strokeCount, 1)
        }
        XCTAssertTrue(encoded.contains("\tHIGHLIGHTER\t1\t"))
        reopened.close()
    }
    @MainActor func testLegacyNoEditPreservesBytesThenEditMigratesOriginalExtent() async throws {
        let dir = directory(); try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = "NCPREVIEW\t1\nD\tlegacy-corner\tcorner\t2\t1\t1\nS\tink-1\t-1\t2.5\t2\nP\t900\t1300\t0.3\t1\nP\t999\t1399\t0.8\t2\nEND\n"
        let file = dir.appendingPathComponent("legacy-corner.ncp")
        try PreviewFileIO.writeUTF8(original, to: file)
        let model = PreviewModel(directory: dir); model.open("legacy-corner")
        try await eventually("v1 opens") { model.current != nil }
        XCTAssertEqual(model.current?.currentPage.width, 1000)
        XCTAssertEqual(model.current?.currentPage.height, 1400)
        XCTAssertTrue(model.save()); model.flushForBackground(); model.close()
        XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), original)
        model.open("legacy-corner"); try await eventually("v1 reopens") { model.current != nil }
        model.applyEdit(PreviewEditInsertPage.shared)
        let expected = try XCTUnwrap(model.current).capture().encode()
        try await eventually("first edit writes v2") { model.ownerRetirementStatus.pendingWrites == 0 && (try? storedText(file)) == expected }
        XCTAssertEqual(try PreviewFileIO.readUTF8(file), original)
        let root = try PagedPreviewCodec.shared.decode(text: expected)
        XCTAssertEqual(root.pageCount, 2)
        XCTAssertEqual(root.scene.objects().first?.samples.y(index: 1), 1399)
        model.close()
    }
    @MainActor func testFailedSaveRetainsRootAcrossCloseAndRepair() async throws {
        let dir = directory(); try Data("blocked directory".utf8).write(to: dir)
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current); draw(note); model.changed()
        let expected = try note.capture().encode(), id = note.documentId
        try await eventually("write failure visible") { model.status.contains("保存失败") }
        model.close(); XCTAssertNil(model.current)
        try await eventually("failure still retained") { model.notes.contains { $0.id == id && $0.title.contains("未保存") } }
        model.open(id); try await eventually("latest retained root reopens") { model.current != nil }
        XCTAssertEqual(try model.current?.capture().encode(), expected)
        try FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertTrue(model.save())
        let file = dir.appendingPathComponent(id + ".ncp")
        try await eventually("repaired retry writes exact root") { model.ownerRetirementStatus.pendingWrites == 0 && (try? storedText(file)) == expected && model.status.hasPrefix("已保存") }
        model.close()
    }
    @MainActor func testNativeRendererChangesPageCacheAndAppliesFullAffineDotWidth() throws {
        let text = "NCPREVIEW\t2\nD\trender\tRender\t2\t1\t1\nG\tfirst\tlayer-a\t400\t400\tBLANK\t1\nG\tsecond\tlayer-b\t400\t400\tBLANK\t0\nS\tdot\tlayer-a\t1\tMONOLINE\t1\t-65536\t10\t1\t4\t0\t0\t2\t0\t0\nP\t50\t100\t0.5\t1\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128,
            journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024)
        let note = try PagedPreviewNotebook(initial: root, sessionNonce: "render-session", budget: budget, ownerCheck: { precondition(Thread.isMainThread) })
        let view = InkUIView(note: note); view.frame = CGRect(x: 0, y: 0, width: 400, height: 400); view.layoutIfNeeded()
        func image() -> CGImage {
            let format = UIGraphicsImageRendererFormat(); format.scale = 1
            return UIGraphicsImageRenderer(size: view.bounds.size, format: format).image { _ in view.draw(view.bounds) }.cgImage!
        }
        func pixel(_ image: CGImage, _ x: Int, _ y: Int) -> [UInt8] {
            var bytes = [UInt8](repeating: 0, count: 400*400*4)
            bytes.withUnsafeMutableBytes { data in
                let context = CGContext(data: data.baseAddress, width: 400, height: 400, bitsPerComponent: 8, bytesPerRow: 1600,
                    space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
                context.draw(image, in: CGRect(x: 0, y: 0, width: 400, height: 400))
            }
            return Array(bytes[(y*400+x)*4..<(y*400+x)*4+4])
        }
        let first = image()
        let red = pixel(first, 215, 200); XCTAssertGreaterThan(red[0], 240); XCTAssertLessThan(red[1], 20)
        let white = pixel(first, 200, 215); XCTAssertGreaterThan(white[1], 240) // Ellipse is only 20 high, 40 wide.
        XCTAssertTrue(note.selectPage(id: note.page(index: 1).id)); view.refreshPage()
        let empty = pixel(image(), 200, 200); XCTAssertGreaterThan(empty[1], 240)
        XCTAssertEqual(view.accessibilityValue, "0笔")
        XCTAssertEqual(note.changeVersion, 1) // Same root revision, different page projection.
    }

    private func candidateBrushPlan(kind: BrushKind = .highlighter, width: Double = 2,
                                    transform: Affine2D? = nil) throws -> BrushPathPlan {
        let text = "NCPREVIEW\t2\nD\tbrush\tBrush\t1\t1\t1\nG\tp\tl\t128\t128\tBLANK\t1\nS\ts\tl\t1\tMONOLINE\t1\t-256\t2\t3\t1\t0\t0\t1\t0\t0\nP\t0\t0\t0\t1\nP\t4\t0\t1\t2\nP\t0\t0\t0\t3\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let samples = try XCTUnwrap(root.scene.objects().first).samples
        let geometryResult = BrushGeometryBuilder.shared.build(samples: samples,
            brush: BrushSpec(kind: kind, algorithmVersion: 2, width: width, argb: Int32(bitPattern: 0xffffff00)),
            budget: BrushGeometryBudget(maxSamples: 20000, maxVertices: 400000, logicalBytes: 8*1024*1024))
        let geometry = try XCTUnwrap(geometryResult as? BrushGeometryResultReady).geometry
        let m = transform ?? Affine2D(a: 16, b: 0, c: 0, d: 16, tx: 24, ty: 64)
        let result = BrushPathPlanner.shared.prepare(geometry: geometry, sceneToTarget: m, precision: .float32, maxVertices: 400000)
        return try XCTUnwrap(result as? BrushPathPlanResultReady).plan
    }
    private func candidateBrushPixels(plan: BrushPathPlan, times: Int = 1) -> [UInt8] {
        var bytes = [UInt8](repeating: 0, count: 128*128*4)
        bytes.withUnsafeMutableBytes { data in
            let context = CGContext(data: data.baseAddress, width: 128, height: 128, bitsPerComponent: 8, bytesPerRow: 512,
                space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
            let renderer = NativeBrushRenderer(plan: plan)
            for _ in 0..<times { renderer.draw(in: context) }
        }
        return bytes
    }
    @MainActor func testCandidateHighlighterSingleFillAndSeparateStrokeAlpha() throws {
        let plan = try candidateBrushPlan()
        let once = candidateBrushPixels(plan: plan), twice = candidateBrushPixels(plan: plan, times: 2)
        XCTAssertEqual(once[(64*128+56)*4+3], 96)
        XCTAssertEqual(twice[(64*128+56)*4+3], 156)
        XCTAssertEqual(once[(100*128+56)*4+3], 0)
    }
    @MainActor func testCandidatePressureEndpointWidthsUseCommonGeometry() throws {
        let plan = try candidateBrushPlan(kind: .pressure, width: 8,
            transform: Affine2D(a: 8, b: 0, c: 0, d: 8, tx: 24, ty: 64))
        let pixels = candidateBrushPixels(plan: plan)
        XCTAssertEqual(pixels[(75*128+24)*4+3], 0)
        XCTAssertEqual(pixels[(88*128+56)*4+3], 255)
    }
    @MainActor func testCandidateReflectedAffineRemainsFilled() throws {
        let plan = try candidateBrushPlan(transform: Affine2D(a: -16, b: 4, c: 2, d: 16, tx: 88, ty: 56))
        let pixels = candidateBrushPixels(plan: plan)
        XCTAssertEqual(pixels[(64*128+56)*4+3], 96)
        XCTAssertEqual(pixels[(100*128+56)*4+3], 0)
    }
    @MainActor func testCandidateRendererPreservesCallerCurrentPath() throws {
        let renderer = NativeBrushRenderer(plan: try candidateBrushPlan())
        let context = try XCTUnwrap(CGContext(data: nil, width: 128, height: 128, bitsPerComponent: 8, bytesPerRow: 512,
            space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.move(to: CGPoint(x: 1, y: 2)); context.addLine(to: CGPoint(x: 3, y: 4))
        let before = context.path?.boundingBoxOfPath
        renderer.draw(in: context)
        XCTAssertEqual(context.path?.boundingBoxOfPath, before)
    }
    @MainActor private func inputView() throws -> InkUIView {
        let note = try PagedPreviewNotebook.companion.create(documentId: "input-" + UUID().uuidString,
            title: "Synthetic callbacks", sessionNonce: UUID().uuidString)
        XCTAssertTrue(note.setPaper(width: 200, height: 200, paper: .blank))
        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 200, height: 200); view.layoutIfNeeded()
        return view
    }
    @MainActor func testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit() throws {
        let view = try inputView(), note = view.note
        var messages: [String] = []
        var changes = 0
        view.failed = { messages.append($0) }
        view.changed = { changes += 1 }
        let touch = SyntheticInkTouch(50, 1)
        view.touchesBegan([touch], with: nil)
        touch.position.x = 150
        touch.seconds = 2
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.strokeCount, 1)
        XCTAssertEqual(changes, 1)
        let revision = note.changeVersion
        view.tool = .eraser
        touch.position.x = 100
        let event = SyntheticInkEvent()
        let batch = (0..<4097).map { SyntheticInkTouch(100, 3 + Double($0) / 10_000) }

        event.real = batch
        view.touchesBegan([touch], with: event)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 1)
        XCTAssertTrue(messages.last?.contains("4096") == true)
        XCTAssertTrue(batch.allSatisfy { $0.locationReads == 0 })

        view.touchesBegan([touch], with: nil)
        view.touchesMoved([touch], with: event)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 2)
        XCTAssertTrue(batch.allSatisfy { $0.locationReads == 0 })
        XCTAssertEqual(note.changeVersion, revision)

        view.touchesBegan([touch], with: nil)
        event.real = Array(batch.prefix(4095))
        view.touchesMoved([touch], with: event)
        XCTAssertEqual(messages.count, 2)
        view.touchesMoved([touch], with: nil)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 3)
        XCTAssertEqual(note.changeVersion, revision)
        XCTAssertEqual(note.strokeCount, 1)
        XCTAssertEqual(changes, 1)

        view.touchesBegan([touch], with: nil)
        view.touchesMoved([touch], with: event)
        touch.position.x = 105
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 4)
        XCTAssertTrue(messages.last?.contains("4096") == true)
        XCTAssertEqual(note.changeVersion, revision)
        XCTAssertEqual(note.strokeCount, 1)

        touch.position.x = 100
        view.touchesBegan([touch], with: nil)
        view.touchesMoved([touch], with: event)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 4)
        XCTAssertEqual(note.strokeCount, 0)
        XCTAssertEqual(changes, 2)
        XCTAssertTrue(note.undo())
        XCTAssertEqual(note.strokeCount, 1)

        touch.position.x = 20
        view.touchesBegan([touch], with: nil)
        touch.position.x = 100
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.strokeCount, 0)
        XCTAssertEqual(changes, 3)
    }
    @MainActor func testSecondaryFingerCannotTakeOverOrCancelPencilEraser() throws {
        let view = try inputView(), note = view.note
        let pencil = SyntheticInkTouch(50, 1)
        view.touchesBegan([pencil], with: nil)
        pencil.position.x = 150; pencil.seconds = 2
        view.touchesEnded([pencil], with: nil)
        let original = note.changeVersion
        XCTAssertEqual(note.strokeCount, 1)

        view.tool = .eraser
        pencil.position.x = 20
        view.touchesBegan([pencil], with: nil)
        let finger = SyntheticInkTouch(120, 3)
        finger.touchType = .direct
        view.touchesBegan([finger], with: nil)
        view.touchesEnded([finger], with: nil)
        XCTAssertEqual(note.changeVersion, original)
        view.touchesBegan([finger], with: nil)
        view.touchesCancelled([finger], with: nil)
        XCTAssertEqual(note.changeVersion, original)
        pencil.position.x = 100
        view.touchesEnded([pencil], with: nil)
        XCTAssertEqual(note.strokeCount, 0)
        XCTAssertEqual(note.changeVersion, original + 1)
    }
    @MainActor func testLassoOverflowPreservesSelectionAndExactLimitCanRetry() throws {
        let view = try inputView(), note = view.note
        var messages: [String] = []
        var changes = 0
        view.failed = { messages.append($0) }
        view.changed = { changes += 1 }
        let touch = SyntheticInkTouch(50, 1)

        func draw(at y: CGFloat, start: TimeInterval) {
            touch.position = CGPoint(x: 50, y: y)
            touch.seconds = start
            view.touchesBegan([touch], with: nil)
            touch.position.x = 150
            touch.seconds = start + 0.1
            view.touchesEnded([touch], with: nil)
        }
        draw(at: 100, start: 1)
        draw(at: 150, start: 2)
        XCTAssertEqual(note.strokeCount, 2)
        let first = note.stroke(index: 0).id.value
        let second = note.stroke(index: 1).id.value
        let revision = note.changeVersion
        view.tool = .lasso

        let event = SyntheticInkEvent()
        func enclose(from top: CGFloat, to bottom: CGFloat, points: Int) {
            touch.position = CGPoint(x: 30, y: top)
            view.touchesBegan([touch], with: nil)
            let corners = [CGPoint(x: 170, y: top), CGPoint(x: 170, y: bottom),
                           CGPoint(x: 30, y: bottom)]
            let padding = (0..<(points - 4)).map {
                CGPoint(x: $0.isMultiple(of: 2) ? 40 : 30, y: bottom)
            }
            event.real = (corners + padding).map { position in
                let sample = SyntheticInkTouch(0, 3)
                sample.position = position
                return sample
            }
            view.touchesMoved([touch], with: event)
            touch.position = padding.last ?? CGPoint(x: 30, y: bottom)
        }
        enclose(from: 80, to: 120, points: 4)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.selectedStrokeIds.map { $0.value }, [first])

        enclose(from: 130, to: 180, points: 4096)
        XCTAssertTrue(messages.isEmpty)
        touch.position = CGPoint(x: 40, y: 180)
        view.touchesMoved([touch], with: nil)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(messages.count, 1)
        XCTAssertTrue(messages.last?.contains("4096") == true)
        XCTAssertEqual(note.selectedStrokeIds.map { $0.value }, [first])
        XCTAssertEqual(note.changeVersion, revision)

        enclose(from: 130, to: 180, points: 4096)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.selectedStrokeIds.map { $0.value }, [second])
        XCTAssertEqual(note.changeVersion, revision)
        XCTAssertEqual(changes, 2)
        XCTAssertEqual(messages.count, 1)

        let before = note.stroke(index: 1).transform
        touch.position = CGPoint(x: 100, y: 150)
        view.touchesBegan([touch], with: nil)
        touch.position.x = 120
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.stroke(index: 1).transform.tx, before.tx + 20, accuracy: 1e-6)
        XCTAssertEqual(changes, 3)
    }
    @MainActor func testLassoMoveCanUndoRedoAndSurvivesModelReopen() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir); model.create()
        let note = try XCTUnwrap(model.current), id = note.documentId
        model.applyEdit(PreviewEditSetPaper(width: 200, height: 200, paper: .blank))
        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 200, height: 200); view.layoutIfNeeded()
        view.changed = { model.changed() }
        view.failed = { XCTFail($0) }
        let touch = SyntheticInkTouch(50, 1)
        for (index, y) in [100.0, 150.0].enumerated() {
            touch.position = CGPoint(x: 50, y: CGFloat(y)); touch.seconds = Double(index + 1)
            view.touchesBegan([touch], with: nil)
            touch.position.x = 150; touch.seconds += 0.1
            view.touchesEnded([touch], with: nil)
        }
        XCTAssertEqual(note.strokeCount, 2)
        let first = note.stroke(index: 0), second = note.stroke(index: 1)
        view.tool = .lasso
        touch.position = CGPoint(x: 30, y: 80)
        view.touchesBegan([touch], with: nil)
        for corner in [CGPoint(x: 170, y: 80), CGPoint(x: 170, y: 120)] {
            touch.position = corner
            view.touchesMoved([touch], with: nil)
        }
        touch.position = CGPoint(x: 30, y: 120)
        view.touchesEnded([touch], with: nil)
        XCTAssertEqual(note.selectedStrokeIds.map { $0.value }, [first.id.value])
        touch.position = CGPoint(x: 100, y: 100)
        view.touchesBegan([touch], with: nil)
        touch.position.x = 120
        view.touchesEnded([touch], with: nil)
        let moved = note.stroke(index: 0).transform.tx
        XCTAssertEqual(moved, first.transform.tx + 20, accuracy: 1e-6)
        XCTAssertTrue(note.stroke(index: 1) === second)
        model.applyEdit(PreviewEditUndo.shared)
        XCTAssertEqual(note.stroke(index: 0).transform.tx, first.transform.tx)
        model.applyEdit(PreviewEditRedo.shared)
        XCTAssertEqual(note.stroke(index: 0).transform.tx, moved)
        let expected = try note.capture().encode(), file = dir.appendingPathComponent(id + ".ncp")
        try await eventually("redone transform saved") { model.ownerRetirementStatus.pendingWrites == 0 && (try? storedText(file)) == expected && model.status.hasPrefix("已保存") }
        model.close(); XCTAssertNil(model.current)
        let reopened = PreviewModel(directory: dir); reopened.open(id)
        try await eventually("new owner receives lasso edit") { reopened.current != nil }
        XCTAssertEqual(try XCTUnwrap(reopened.current).capture().encode(), expected)
        reopened.close()
    }
    @MainActor func testSiblingSurfaceCannotCancelOrAppendAnotherAcceptedInput() throws {
        let a = try inputView(), note = a.note
        let touchA = SyntheticInkTouch(10, 1)
        a.touchesBegan([touchA], with: nil)
        XCTAssertTrue(note.hasActiveStroke)
        let b = InkUIView(note: note)
        b.frame = a.frame; b.layoutIfNeeded() // Initial configuration must not cancel A.
        b.cancelInk()
        XCTAssertTrue(note.hasActiveStroke, "idle sibling cancelled original accepted input")
        let touchB = SyntheticInkTouch(100, 2)
        b.touchesBegan([touchB], with: nil) // Competing DOWN must preserve A.
        XCTAssertTrue(note.hasActiveStroke); XCTAssertTrue(a.hasInk); XCTAssertFalse(b.hasInk)
        touchA.position.x = 20; touchA.seconds = 1.1
        a.touchesEnded([touchA], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 1); XCTAssertEqual(note.pointCount(index: 0), 2)
        XCTAssertEqual(note.pointX(index: 0, point: 0), 10, accuracy: 0.001)
        XCTAssertEqual(note.pointX(index: 0, point: 1), 20, accuracy: 0.001)
        touchA.position.x = 30; touchA.seconds = 3
        a.touchesBegan([touchA], with: nil)
        note.cancelStroke() // An explicit App-level action cancels A, whose UIKit touch remains stale.
        touchB.position.x = 100; touchB.seconds = 4
        b.touchesBegan([touchB], with: nil)
        touchA.position.x = 199; touchA.seconds = 4.1
        a.touchesMoved([touchA], with: nil); a.touchesEnded([touchA], with: nil)
        a.cancelInk(); NativeInkCanvas.dismantleUIView(a, coordinator: ())
        XCTAssertTrue(note.hasActiveStroke, "stale sibling affected later input")
        var changes = 0; b.changed = { changes += 1 }
        touchB.position.x = 120; touchB.seconds = 4.2
        b.touchesEnded([touchB], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 2); XCTAssertEqual(changes, 1)
        XCTAssertEqual(note.pointCount(index: 1), 2)
        XCTAssertEqual(note.pointX(index: 1, point: 0), 100, accuracy: 0.001)
        XCTAssertEqual(note.pointX(index: 1, point: 1), 120, accuracy: 0.001)
        XCTAssertFalse(note.hasActiveStroke); XCTAssertEqual(note.inputReservedByteCharge, 0)
        XCTAssertTrue(note.retire())
    }
    @MainActor func testToolGesturesConsumeUpWithoutMove() throws {
        let view = try inputView(), note = view.note
        XCTAssertTrue(note.beginStroke(x: 50, y: 100, pressure: 0.5, timeMicros: 1))
        XCTAssertTrue(note.endStroke(x: 150, y: 100, pressure: 0.5, timeMicros: 2))
        var changes = 0
        view.changed = { changes += 1 }
        view.tool = .eraser
        let erase = SyntheticInkTouch(100, 1)
        erase.position.y = 50
        view.touchesBegan([erase], with: nil)
        erase.position.y = 150; erase.seconds = 1.1
        view.touchesEnded([erase], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 0, "Eraser ignored terminal endpoint")
        guard note.totalStrokeCount == 0 else { return }
        XCTAssertEqual(changes, 1)
        XCTAssertTrue(note.undo())
        XCTAssertTrue(note.edit(request: PreviewEditLassoSelect(polygon: [
            PointD(x: 40, y: 90), PointD(x: 160, y: 90),
            PointD(x: 160, y: 110), PointD(x: 40, y: 110)])).accepted)
        view.tool = .lasso
        let drag = SyntheticInkTouch(100, 2)
        view.touchesBegan([drag], with: nil)
        drag.position = CGPoint(x: 130, y: 120); drag.seconds = 2.1
        view.touchesEnded([drag], with: nil)
        XCTAssertEqual(note.stroke(index: 0).transform.tx, 30)
        XCTAssertEqual(note.stroke(index: 0).transform.ty, 20)
        XCTAssertEqual(changes, 2)
        XCTAssertTrue(note.undo())
        XCTAssertEqual(note.stroke(index: 0).transform.tx, 0)
        XCTAssertEqual(note.stroke(index: 0).transform.ty, 0)
        view.tool = .eraser
        let curved = SyntheticInkTouch(100, 3); curved.position.y = 50
        view.touchesBegan([curved], with: nil)
        let middle = SyntheticInkTouch(100, 3.1); middle.position.y = 150
        curved.position = CGPoint(x: 190, y: 50); curved.seconds = 3.2
        let event = SyntheticInkEvent(); event.real = [middle, curved]
        view.touchesEnded([curved], with: event)
        XCTAssertEqual(note.totalStrokeCount, 0, "Eraser ignored coalesced terminal points")
        XCTAssertEqual(changes, 3)
        XCTAssertTrue(note.undo())
        let beforeCancel = try note.capture().encode()
        let cancelled = SyntheticInkTouch(100, 4); cancelled.position.y = 50
        view.touchesBegan([cancelled], with: nil)
        cancelled.position.y = 150
        view.touchesCancelled([cancelled], with: nil)
        XCTAssertEqual(try note.capture().encode(), beforeCancel)
        XCTAssertEqual(changes, 3)
    }
    @MainActor func testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions() throws {
        let view = try inputView(), note = view.note
        let main = SyntheticInkTouch(30, 0.003)
        let event = SyntheticInkEvent()
        event.real = [SyntheticInkTouch(10, 0.001), SyntheticInkTouch(20, 0.002), SyntheticInkTouch(30, 0.003)]
        view.touchesBegan([main], with: event)
        XCTAssertTrue(note.hasActiveStroke); XCTAssertEqual(note.strokeCount, 0)
        // UIKit main touchs are mutable across events; accepted auxiliary values must be copied.
        event.real?[0].position.x = 199
        main.position.x = 50; main.seconds = 0.005
        event.real = [SyntheticInkTouch(40, 0.004), SyntheticInkTouch(50, 0.005)]
        view.touchesMoved([main], with: event)
        main.position.x = 70; main.seconds = 0.007
        event.real = [SyntheticInkTouch(60, 0.006), SyntheticInkTouch(70, 0.007)]
        var changes = 0; view.changed = { changes += 1 }
        view.touchesEnded([main], with: event)
        XCTAssertEqual(changes, 1); XCTAssertEqual(note.strokeCount, 1); XCTAssertEqual(note.pointCount(index: 0), 7)
        for index in 0..<7 {
            XCTAssertEqual(note.pointX(index: 0, point: Int32(index)), Double((index + 1) * 10), accuracy: 0.0001)
            XCTAssertEqual(note.stroke(index: 0).samples.timeMicros(index: Int32(index)), Int64((index + 1) * 1000))
        }
        XCTAssertEqual(event.predictionReads, 0); XCTAssertFalse(view.hasInk)
    }
    @MainActor func testDocumentCapacityRejectsUIKitDownBeforeReadingScalars() throws {
        let budget = try DocumentBudget(maxPages: 1, maxObjects: 10, liveBytes: 8 * 1024 * 1024,
            journalEntries: 1, journalBytes: 8 * 1024 * 1024, identityBytes: 1024 * 1024,
            historyEntries: 10, historyBytes: 1024 * 1024, inputBytes: 1024 * 1024)
        let opened = PagedPreviewNotebook.companion.createValidated(documentId: "full-journal", title: "Before",
            sessionNonce: "capacity", width: 595, height: 842, paper: .blank, budget: budget,
            ownerCheck: { precondition(Thread.isMainThread) })
        let note = try XCTUnwrap(opened.notebook)
        XCTAssertTrue(note.rename(value: "Journal full"))
        let before = note.snapshot()
        var failures = [String]()
        let view = InkUIView(note: note)
        view.changed = { XCTFail("Rejected input published a change") }
        view.failed = { failures.append($0) }
        view.frame = CGRect(x: 0, y: 0, width: 300, height: 400)
        view.layoutIfNeeded()
        let touch = SyntheticInkTouch(30, 1)
        view.touchesBegan([touch], with: nil)
        XCTAssertEqual(touch.locationReads, 0)
        XCTAssertEqual(failures.count, 1)
        XCTAssertEqual(note.lastFailure?.documentReason, .journalCapacity)
        XCTAssertTrue(note.snapshot() === before)
        XCTAssertFalse(note.hasActiveStroke)
        XCTAssertEqual(note.inputReservedByteCharge, 0)
        XCTAssertTrue(note.retire())
    }
    @MainActor func testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery() throws {
        let view = try inputView(), note = view.note, event = SyntheticInkEvent()
        let main = SyntheticInkTouch(0, 1)
        let real = (0..<1024).map { index in
            let touch = SyntheticInkTouch(index == 0 ? -0.0 : Double(index % 199), Double(index) / 1024)
            touch.position.y = CGFloat(index % 197)
            touch.forceValue = CGFloat(index % 9) / 8
            return touch
        }
        event.real = real
        view.touchesBegan([main], with: event)
        XCTAssertTrue(note.hasActiveStroke)
        // Native buffers and the arena must copy scalars before mutable UIKit objects change.
        real[1].position = CGPoint(x: 199, y: 199); real[1].forceValue = 1; real[1].seconds = 99
        view.touchesEnded([main], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 1)
        let samples = note.stroke(index: 0).samples
        XCTAssertEqual(samples.size, 1025)
        for index in 0..<1024 {
            let i = Int32(index)
            let x = index == 0 ? -0.0 : Double(index % 199)
            XCTAssertEqual(samples.x(index: i).bitPattern, x.bitPattern)
            XCTAssertEqual(samples.y(index: i).bitPattern, Double(index % 197).bitPattern)
            XCTAssertEqual(samples.pressure(index: i).bitPattern, (Float(index % 9) / 8).bitPattern)
            XCTAssertEqual(samples.timeMicros(index: i), Int64(Double(index) / 1024 * 1_000_000))
        }
        XCTAssertEqual(samples.timeMicros(index: 1024), 1_000_000)
        let before = try note.capture().encode()
        event.real = (0..<1025).map { SyntheticInkTouch(Double($0 % 199), 2) }
        var status = ""
        view.failed = { status = $0 }
        view.touchesBegan([main], with: event)
        XCTAssertEqual(status, "输入批次超限；本笔未提交")
        XCTAssertFalse(note.hasActiveStroke); XCTAssertEqual(try note.capture().encode(), before)
        event.real = nil; main.seconds = 3
        view.touchesBegan([main], with: event); main.seconds = 4
        view.touchesEnded([main], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 2); XCTAssertEqual(event.predictionReads, 0)
    }
    @MainActor func testNilAndEmptyCoalescedFallbackKeepsEqualTimestampPoints() throws {
        let view = try inputView(), note = view.note
        let main = SyntheticInkTouch(10, 0.001), event = SyntheticInkEvent()
        view.touchesBegan([main], with: event) // nil => original main
        event.real = []; main.position.x = 20
        view.touchesMoved([main], with: event) // empty => original main, same timestamp/different point
        main.position.x = 30; main.seconds = 0.002
        view.touchesEnded([main], with: nil)
        XCTAssertEqual(note.pointCount(index: 0), 3)
        XCTAssertEqual(note.pointX(index: 0, point: 1), 20, accuracy: 0.0001)
        XCTAssertEqual(note.stroke(index: 0).samples.timeMicros(index: 0), note.stroke(index: 0).samples.timeMicros(index: 1))
        XCTAssertTrue(note.undo()); XCTAssertEqual(note.strokeCount, 0)
        XCTAssertTrue(note.redo()); XCTAssertEqual(note.pointCount(index: 0), 3)
    }
    @MainActor func testInvalidTerminalValuesRejectWholeUnfinishedStrokeAndRecover() throws {
        let view = try inputView(), note = view.note
        var failures: [String] = []; view.failed = { failures.append($0) }
        let invalid = [Double.nan, Double.infinity, -1, Double(Int64.max) / 1_000_000]
        for value in invalid {
            let main = SyntheticInkTouch(10, 0.001), event = SyntheticInkEvent()
            view.touchesBegan([main], with: nil)
            event.real = [SyntheticInkTouch(20, 0.002), SyntheticInkTouch(30, value)]
            view.touchesEnded([main], with: event)
            XCTAssertFalse(note.hasActiveStroke); XCTAssertFalse(view.hasInk); XCTAssertEqual(note.strokeCount, 0)
        }
        let badPosition = SyntheticInkTouch(30, 0.003); badPosition.position.x = .nan
        let badForce = SyntheticInkTouch(30, 0.003); badForce.forceValue = .nan
        let badMaximum = SyntheticInkTouch(30, 0.003); badMaximum.maximumValue = .nan
        let outOfRange = SyntheticInkTouch(1e10, 0.003)
        let badOrder = SyntheticInkTouch(30, 0.0005)
        for bad in [badPosition, badForce, badMaximum, outOfRange, badOrder] {
            let main = SyntheticInkTouch(10, 0.001), event = SyntheticInkEvent()
            view.touchesBegan([main], with: nil)
            event.real = [SyntheticInkTouch(20, 0.002), bad]
            view.touchesEnded([main], with: event)
            XCTAssertFalse(note.hasActiveStroke); XCTAssertFalse(view.hasInk); XCTAssertEqual(note.strokeCount, 0)
        }
        XCTAssertEqual(failures, Array(repeating: "输入数据无效；本笔未提交", count: invalid.count + 5))
        let main = SyntheticInkTouch(40, 0.004)
        view.touchesBegan([main], with: nil); main.seconds = 0.005
        view.touchesEnded([main], with: nil)
        XCTAssertEqual(note.strokeCount, 1); XCTAssertEqual(note.pointCount(index: 0), 2)
    }
    @MainActor func testCoordinateSnapshotAndResizeCancelRejectsLateUp() throws {
        let view = try inputView(), note = view.note
        view.viewport.gesture(oldX: 100, oldY: 100, newX: 100, newY: 100, ratio: 2)
        let main = SyntheticInkTouch(60, 0.001)
        view.touchesBegan([main], with: nil)
        main.position.x = 80; main.seconds = 0.002
        view.touchesEnded([main], with: nil)
        XCTAssertEqual(note.pointX(index: 0, point: 0), 80, accuracy: 0.0001)
        XCTAssertEqual(note.pointX(index: 0, point: 1), 90, accuracy: 0.0001)
        let next = SyntheticInkTouch(100, 0.003)
        view.touchesBegan([next], with: nil); XCTAssertTrue(note.hasActiveStroke)
        view.frame.size.width = 240; view.setNeedsLayout(); view.layoutIfNeeded()
        XCTAssertFalse(note.hasActiveStroke)
        next.seconds = 0.004; view.touchesEnded([next], with: nil)
        XCTAssertEqual(note.strokeCount, 1)
    }

    @MainActor func testPDFPreviewImportValidationAndReaderPaging() async throws {
        let directory = directory()
        defer { try? FileManager.default.removeItem(at: directory) }
        var failAnnotationWrite = false
        let store = PDFLibraryStore(directory: directory, beforeCommit: {
            if failAnnotationWrite { throw CocoaError(.fileWriteOutOfSpace) }
        })
        let source = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "crop-rotations", withExtension: "pdf"))
        let original = try Data(contentsOf: source)
        let originalHash = SHA256.hash(data: original).map { String(format: "%02x", $0) }.joined()
        let record = try store.importPDF(from: source)
        XCTAssertEqual(record.pageCount, 4)
        XCTAssertEqual(record.sha256, originalHash)
        XCTAssertEqual(try Data(contentsOf: source), original)
        XCTAssertEqual(try store.list(), [record])
        XCTAssertEqual(try Data(contentsOf: store.fileURL(record.id)), original)

        let damaged = directory.appendingPathComponent("damaged-source.pdf")
        try Data("%PDF-1.7 not a page tree".utf8).write(to: damaged)
        assertPDFImportFailure(.invalid) { try store.importPDF(from: damaged) }
        let encrypted = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "password-aes256", withExtension: "pdf"))
        assertPDFImportFailure(.encrypted) { try store.importPDF(from: encrypted) }
        assertPDFImportFailure(.sourceUnavailable) {
            try store.importPDF(from: directory.appendingPathComponent("missing.pdf"))
        }
        XCTAssertEqual(try store.list().count, 1)
        let remaining = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        XCTAssertFalse(remaining.contains { $0.pathExtension == "import" })

        let partialCopyStore = PDFLibraryStore(directory: directory, copyItem: { _, destination in
            try Data("partial copy".utf8).write(to: destination)
            throw CocoaError(.fileWriteOutOfSpace)
        })
        assertPDFImportFailure(.io) { try partialCopyStore.importPDF(from: source) }
        XCTAssertEqual(try store.list(), [record])
        let afterPartialCopy = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        XCTAssertFalse(afterPartialCopy.contains { $0.pathExtension == "import" },
                       "A failed copy left its partial staging file behind")

        let blockedDirectory = directory.appendingPathComponent("blocked-library")
        try Data("not a directory".utf8).write(to: blockedDirectory)
        let blockedStore = PDFLibraryStore(directory: blockedDirectory)
        assertPDFImportFailure(.io) { try blockedStore.importPDF(from: source) }

        for (sourceURL, failure) in [
            (damaged, PDFImportFailure.invalid),
            (encrypted, PDFImportFailure.encrypted),
            (directory.appendingPathComponent("missing.pdf"), PDFImportFailure.sourceUnavailable),
        ] {
            let model = PDFLibraryModel(store: store)
            model.importPDF(sourceURL)
            try await eventually("PDF import failure is visible: \(failure)") {
                !model.importing && model.status == failure.message
            }
            XCTAssertEqual(model.records, [record])
        }

        let reader = PDFReaderModel(record: record, store: store)
        reader.start()
        try await eventually("PDF first page renders") { reader.renderStatus == "第 1 页已渲染" }
        XCTAssertEqual(reader.pageLabel, "1/4")
        XCTAssertNotNil(reader.image)
        reader.next()
        XCTAssertEqual(reader.pageLabel, "2/4")
        XCTAssertNil(reader.image, "Page 1 remained visible while page 2 was loading")
        XCTAssertNil(reader.renderedPageIndex)
        try await eventually("PDF second page renders") { reader.renderStatus == "第 2 页已渲染" }
        let currentImage = try XCTUnwrap(reader.image)
        reader.finishRender(UIImage(), index: 0, token: 0)
        XCTAssertTrue(reader.image === currentImage, "A late page-1 result replaced page 2")
        XCTAssertEqual(reader.renderStatus, "第 2 页已渲染")
        reader.next(); reader.next()
        try await eventually("PDF fourth page renders after rapid paging") { reader.renderStatus == "第 4 页已渲染" }
        XCTAssertEqual(reader.pageLabel, "4/4")
        reader.previous()
        try await eventually("PDF previous page renders") { reader.renderStatus == "第 3 页已渲染" }
        XCTAssertEqual(reader.pageLabel, "3/4")

        XCTAssertTrue(reader.canAnnotate)
        let canvasSize = CGSize(width: 300, height: 600)
        func mappedPoint(_ x: CGFloat, _ y: CGFloat) throws -> PDFInkPoint {
            let image = try XCTUnwrap(reader.image)
            // Independent geometric oracle: derive the displayed rectangle without
            // calling PDFReaderModel.aspectFitRect or pagePoint for the expected value.
            let scale = min(canvasSize.width / image.size.width,
                            canvasSize.height / image.size.height)
            let rect = CGRect(
                x: (canvasSize.width - image.size.width * scale) / 2,
                y: (canvasSize.height - image.size.height * scale) / 2,
                width: image.size.width * scale,
                height: image.size.height * scale)
            let screen = CGPoint(x: rect.minX + rect.width * x,
                                 y: rect.minY + rect.height * y)
            let mapped = try XCTUnwrap(reader.pagePoint(at: screen, in: canvasSize))
            XCTAssertEqual(mapped.x, Double(x), accuracy: 0.002)
            XCTAssertEqual(mapped.y, Double(y), accuracy: 0.002)
            return mapped
        }
        let thirdStart = try mappedPoint(0.25, 0.35)
        reader.beginAnnotation(at: thirdStart)
        XCTAssertFalse(reader.saveAnnotations(), "Save must be rejected while a stroke is active")
        XCTAssertFalse(reader.saveEnabled)
        reader.appendAnnotation(at: try mappedPoint(0.50, 0.45))
        reader.endAnnotation(at: try mappedPoint(0.65, 0.55))
        XCTAssertEqual(reader.pageStrokes.count, 1)
        XCTAssertTrue(reader.hasUnsavedChanges)
        XCTAssertTrue(reader.saveEnabled)
        reader.next()
        try await eventually("PDF page 4 renders for isolated ink") { reader.renderStatus == "第 4 页已渲染" }
        XCTAssertEqual(reader.pageStrokes.count, 0)
        reader.beginAnnotation(at: try mappedPoint(0.30, 0.40))
        reader.endAnnotation(at: try mappedPoint(0.60, 0.60))
        reader.previous()
        try await eventually("PDF page 3 renders before save") { reader.renderStatus == "第 3 页已渲染" }
        XCTAssertEqual(reader.pageStrokes.count, 1)
        XCTAssertFalse(reader.beginExport(), "Unsaved ink must not be silently omitted from export")

        let zero = Array(repeating: [PDFInkStroke](), count: record.pageCount)
        XCTAssertEqual(try store.saveAnnotations(for: record, pages: zero, expected: 0), 0)
        let previousAnnotation = try store.snapshot(for: record).ink
        failAnnotationWrite = true
        XCTAssertFalse(reader.saveAnnotations())
        XCTAssertEqual(reader.annotationStatus, "批注保存失败，当前笔迹仍保留，请重试")
        XCTAssertTrue(reader.hasUnsavedChanges)
        XCTAssertEqual(reader.pageStrokes.count, 1)
        XCTAssertEqual(try store.snapshot(for: record).ink, previousAnnotation,
                       "A failed save damaged the previous annotation file")
        failAnnotationWrite = false
        XCTAssertTrue(reader.saveAnnotations())
        XCTAssertFalse(reader.hasUnsavedChanges)
        XCTAssertEqual(reader.annotationStatus, "批注已保存 · 共 2 笔")

        reader.beginAnnotation(at: try mappedPoint(0.10, 0.10))
        reader.endAnnotation(at: try mappedPoint(0.20, 0.20))
        XCTAssertTrue(reader.saveAnnotations(), "A modified save must replace the old page array")
        XCTAssertEqual(reader.annotationStatus, "批注已保存 · 共 3 笔")
        XCTAssertTrue(reader.saveAnnotations(), "Repeated save must remain a replacement, not an append")

        let annotationData = try store.snapshot(for: record).ink
        let rawObject = try XCTUnwrap(JSONSerialization.jsonObject(with: annotationData) as? [String: Any])
        XCTAssertEqual(rawObject["schema"] as? Int, 1)
        XCTAssertEqual(rawObject["id"] as? String, record.id)
        XCTAssertEqual(rawObject["source_sha256"] as? String, record.sha256)
        XCTAssertEqual(rawObject["page_count"] as? Int, 4)
        let rawPages = try XCTUnwrap(rawObject["pages"] as? [[String: Any]])
        XCTAssertEqual(rawPages.count, 2, "Saving twice must not duplicate page entries")
        func rawPage(_ index: Int) throws -> [String: Any] {
            try XCTUnwrap(rawPages.first { $0["page_index"] as? Int == index })
        }
        func rawStroke(_ pageIndex: Int, strokeIndex: Int) throws -> [String: Any] {
            let page = try rawPage(pageIndex)
            let strokes = try XCTUnwrap(page["strokes"] as? [[String: Any]])
            return try XCTUnwrap(strokes[strokeIndex])
        }
        func assertEndpoint(_ stroke: [String: Any], pointIndex: Int,
                            x: Double, y: Double) throws {
            let points = try XCTUnwrap(stroke["points"] as? [[Any]])
            let point = try XCTUnwrap(points[pointIndex] as? [Any])
            XCTAssertEqual(try XCTUnwrap(point[0] as? Double), x, accuracy: 0.002)
            XCTAssertEqual(try XCTUnwrap(point[1] as? Double), y, accuracy: 0.002)
        }
        let rawThird = try rawStroke(2, strokeIndex: 0)
        XCTAssertEqual(rawThird["color"] as? String, "#1D4ED8")
        XCTAssertEqual(try XCTUnwrap(rawThird["width"] as? Double), 0.012, accuracy: 0.0000001)
        let thirdPoints = try XCTUnwrap(rawThird["points"] as? [[Any]])
        try assertEndpoint(rawThird, pointIndex: 0, x: 0.25, y: 0.35)
        try assertEndpoint(rawThird, pointIndex: thirdPoints.count - 1, x: 0.65, y: 0.55)
        let rawFourth = try rawStroke(3, strokeIndex: 0)
        try assertEndpoint(rawFourth, pointIndex: 0, x: 0.30, y: 0.40)
        let fourthPoints = try XCTUnwrap(rawFourth["points"] as? [[Any]])
        try assertEndpoint(rawFourth, pointIndex: fourthPoints.count - 1, x: 0.60, y: 0.60)

        let persisted = try store.loadAnnotations(for: record)
        XCTAssertEqual(persisted.map(\.count), [0, 0, 2, 1])
        XCTAssertEqual(try store.list(), [record], "Annotation JSON was mistaken for PDF metadata")
        XCTAssertEqual(try Data(contentsOf: store.fileURL(record.id)), original)
        XCTAssertEqual(try Data(contentsOf: source), original)

        try verifyPDFExportRanges()
        try verifyPDFExportQualityRules()
        let exportSelection = try PDFPageRangeParser.parse("4,2-3,2", pageCount: record.pageCount)
        XCTAssertEqual(exportSelection, [1, 2, 3])
        let exportData = try store.exportComposite(
            for: record, selectedPages: exportSelection, pages: persisted)
        try verifyPDFCompositeExport(data: exportData, source: source)
        let highData = try store.exportComposite(
            for: record, selectedPages: [2], pages: persisted, quality: .high)
        let highDocument = try XCTUnwrap(PDFDocument(data: highData))
        XCTAssertEqual(highDocument.pageCount, 1)
        let highBounds = try XCTUnwrap(highDocument.page(at: 0)).bounds(for: .mediaBox)
        XCTAssertEqual(highBounds.width, 400, accuracy: 0.02)
        XCTAssertEqual(highBounds.height, 300, accuracy: 0.02)
        var cancellationRejected = false
        do {
            _ = try store.exportComposite(
                for: record, selectedPages: [0], pages: persisted, isCancelled: { true })
        } catch let failure as PDFCompositeExportFailure {
            cancellationRejected = failure == .cancelled
        }
        XCTAssertTrue(cancellationRejected, "Cancelled export did not stop before rendering")
        XCTAssertEqual(try Data(contentsOf: store.fileURL(record.id)), original,
                       "Composite export changed the private PDF copy")
        XCTAssertEqual(try store.snapshot(for: record).ink, annotationData,
                       "Composite export changed saved annotations")

        let changedSourceRecord = try store.importPDF(from: source)
        var changedBytes = original
        changedBytes[123] ^= 0x01
        try changedBytes.write(to: store.fileURL(changedSourceRecord.id), options: .atomic)
        XCTAssertThrowsError(try store.exportComposite(
            for: changedSourceRecord, selectedPages: [0],
            pages: Array(repeating: [PDFInkStroke](), count: record.pageCount))) { error in
            guard let failure = error as? PDFCompositeExportFailure, failure == .sourceChanged else {
                return XCTFail("Expected sourceChanged, got \(error)")
            }
        }
        XCTAssertEqual(try Data(contentsOf: store.fileURL(record.id)), original)
        reader.close()

        let reopened = PDFReaderModel(record: record, store: store)
        reopened.start()
        try await eventually("Reopened PDF first page renders") { reopened.renderStatus == "第 1 页已渲染" }
        reopened.next()
        try await eventually("Reopened PDF page 2 renders") { reopened.renderStatus == "第 2 页已渲染" }
        reopened.next()
        try await eventually("Reopened PDF page 3 renders") { reopened.renderStatus == "第 3 页已渲染" }
        XCTAssertEqual(reopened.pageStrokes.count, 2)
        reopened.next()
        try await eventually("Reopened PDF page 4 renders") { reopened.renderStatus == "第 4 页已渲染" }
        XCTAssertEqual(reopened.pageStrokes.count, 1)
        XCTAssertFalse(reopened.hasUnsavedChanges)
        reopened.exportPages([0])
        try await eventually("Reopened reader generates an export document") {
            !reopened.exporting && reopened.exportDocument != nil
        }
        XCTAssertEqual(reopened.annotationStatus, "已生成 1 页标准合成 PDF，请选择保存位置")
        reopened.completeExport(saved: false)
        XCTAssertNil(reopened.exportDocument)
        XCTAssertEqual(reopened.annotationStatus, "已取消或导出未完成，原 PDF 和批注未更改")
        reopened.close()

        func makePage(pageIndex: Any = 0,
                      points: Any = [[0.2, 0.4]],
                      color: Any = "#1D4ED8",
                      width: Any = 0.012) -> [String: Any] {
            [
                "page_index": pageIndex,
                "strokes": [[
                    "color": color,
                    "width": width,
                    "points": points,
                ]],
            ]
        }
        func makeData(id: String, sourceSHA256: String, pageCount: Any,
                      schema: Any = 1,
                      pages: [[String: Any]]) throws -> Data {
            try JSONSerialization.data(withJSONObject: [
                "schema": schema,
                "id": id,
                "source_sha256": sourceSHA256,
                "page_count": pageCount,
                "pages": pages,
            ])
        }
        let validPage = makePage()
        let trailingJSON = try makeData(id: record.id, sourceSHA256: record.sha256,
                                        pageCount: 4, pages: [validPage]) + Data("{}".utf8)
        let invalidAnnotations = try [
            makeData(id: "00000000-0000-0000-0000-000000000000",
                     sourceSHA256: record.sha256, pageCount: 4, pages: [validPage]),
            makeData(id: record.id, sourceSHA256: String(repeating: "0", count: 64),
                     pageCount: 4, pages: [validPage]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 3, pages: [validPage]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [validPage, validPage]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(points: [[1.2, 0.4]])]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(color: "#000000")]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(width: 0.02)]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(width: "0.012")]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4, schema: 1.9,
                     pages: [validPage]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: "4",
                     pages: [validPage]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(pageIndex: -0.9)]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(points: [["0.2", 0.4]])]),
            makeData(id: record.id, sourceSHA256: record.sha256, pageCount: 4,
                     pages: [makePage(points: [[0.2, 0.4, 0.6]])]),
            trailingJSON,
            Data("{not json".utf8),
        ]
        let cold = PDFLibraryStore(directory: directory)
        XCTAssertEqual(try cold.snapshot(for: record).revision, 2)
        XCTAssertEqual(try cold.loadAnnotations(for: record), persisted)
        XCTAssertEqual(try cold.saveAnnotations(for: record, pages: persisted, expected: 1), 2)
        XCTAssertThrowsError(try cold.saveAnnotations(for: record, pages: zero, expected: 1))
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.annotationsURL(record.id).path))

        let legacyDirectory = directory.appendingPathComponent("legacy", isDirectory: true)
        try FileManager.default.createDirectory(at: legacyDirectory, withIntermediateDirectories: true)
        let legacy = PDFLibraryStore(directory: legacyDirectory, beforeCommit: {
            if failAnnotationWrite { throw CocoaError(.fileWriteOutOfSpace) }
        })
        let metadataURL = legacyDirectory.appendingPathComponent(record.id + ".json")
        let raw = try JSONEncoder().encode(record)
        try raw.write(to: metadataURL)
        try original.write(to: legacy.fileURL(record.id))
        let annotationURL = legacy.annotationsURL(record.id)
        for invalidData in invalidAnnotations {
            try invalidData.write(to: annotationURL, options: .atomic)
            XCTAssertThrowsError(try legacy.loadAnnotations(for: record),
                                  "Invalid annotation data must be rejected")
        }
        let corrupt = Data("{corrupt annotation".utf8)
        try corrupt.write(to: annotationURL, options: .atomic)
        let guarded = PDFReaderModel(record: record, store: legacy)
        guarded.start()
        try await eventually("Corrupt annotations block editing") {
            guarded.renderStatus == "第 1 页已渲染"
        }
        XCTAssertFalse(guarded.canAnnotate)
        XCTAssertFalse(guarded.saveAnnotations())
        XCTAssertEqual(guarded.annotationStatus, "批注读取失败或与 PDF 不匹配；为避免覆盖，暂不能编辑")
        XCTAssertFalse(guarded.beginExport(), "Corrupt annotations must block export rather than being omitted")
        XCTAssertEqual(guarded.annotationStatus, "批注数据不可用，为避免误导出，请先修复批注文件")
        XCTAssertEqual(try Data(contentsOf: annotationURL), corrupt,
                       "Failed annotation loading must not be silently overwritten")
        guarded.close()
        try annotationData.write(to: annotationURL)
        failAnnotationWrite = true
        XCTAssertThrowsError(try legacy.snapshot(for: record))
        failAnnotationWrite = false
        XCTAssertEqual(try legacy.snapshot(for: record).revision, 0)
        XCTAssertEqual(try legacy.loadAnnotations(for: record), persisted)
        XCTAssertEqual(try legacy.saveAnnotations(for: record, pages: zero, expected: 0), 1)
        XCTAssertEqual(try PDFLibraryStore(directory: legacyDirectory).loadAnnotations(for: record), zero)
        XCTAssertEqual(try Data(contentsOf: annotationURL), annotationData)
        XCTAssertEqual(try Data(contentsOf: metadataURL), raw)
        XCTAssertEqual(try Data(contentsOf: legacy.fileURL(record.id)), original)
    }

    private func verifyPDFExportQualityRules() throws {
        let standard = try PDFExportQuality.standard.pixelSize(width: 180, height: 300)
        XCTAssertEqual(standard.width, 270, accuracy: 0.001)
        XCTAssertEqual(standard.height, 450, accuracy: 0.001)
        let high = try PDFExportQuality.high.pixelSize(width: 180, height: 300)
        XCTAssertEqual(high.width, 360, accuracy: 0.001)
        XCTAssertEqual(high.height, 600, accuracy: 0.001)
        XCTAssertEqual(PDFExportQuality.high.displayedSize(
            mediaBox: CGSize(width: 400, height: 300), rotation: 90),
                       CGSize(width: 300, height: 400))

        func expect(_ expected: PDFCompositeExportFailure, width: Double, height: Double,
                    quality: PDFExportQuality) {
            do {
                _ = try quality.pixelSize(width: width, height: height)
                XCTFail("Expected \(expected) for \(width)x\(height) at \(quality)")
            } catch let failure as PDFCompositeExportFailure {
                XCTAssertEqual(failure, expected)
            } catch {
                XCTFail("Unexpected error: \(error)")
            }
        }
        expect(.sourceGeometry, width: 0, height: 300, quality: .standard)
        expect(.pixelCapacity, width: 4000, height: 2000, quality: .high)
        expect(.pixelCapacity, width: 6000, height: 3000, quality: .standard)
    }

    private func verifyPDFExportRanges() throws {
        XCTAssertEqual(try PDFPageRangeParser.parse(" 2 , 4-4 ", pageCount: 4), [1, 3])
        XCTAssertEqual(try PDFPageRangeParser.parse("1-2,2-3", pageCount: 4), [0, 1, 2])
        func expect(_ expected: PDFRangeFailure, _ input: String, pageCount: Int = 4) {
            do {
                _ = try PDFPageRangeParser.parse(input, pageCount: pageCount)
                XCTFail("Expected \(expected) for \(input)")
            } catch let failure as PDFRangeFailure {
                XCTAssertEqual(String(describing: failure), String(describing: expected),
                               "Wrong range failure for \(input)")
            } catch {
                XCTFail("Unexpected error for \(input): \(error)")
            }
        }
        expect(.empty, "  ")
        expect(.format, "1,,2")
        expect(.format, "a")
        expect(.format, "1-")
        expect(.reversed, "3-2")
        expect(.outOfBounds, "0")
        expect(.outOfBounds, "1-5")
        expect(.outOfBounds, "999999999999999999999")
        expect(.capacity, "1-4097", pageCount: 5000)
    }

    // PDFKit's extracted string is not a record of the operators embedded in the PDF.
    // The composite renderer must paint an image, with no text or opaque nested form.
    private struct PageContent {
        var hasText = false
        var hasImage = false
        var hasUnknownObject = false
    }

    private func scanPageContent(_ page: PDFPage) throws -> PageContent {
        let stream = try XCTUnwrap(CGPDFContentStreamCreateWithPage(try XCTUnwrap(page.pageRef)))
        defer { CGPDFContentStreamRelease(stream) }
        let table = try XCTUnwrap(CGPDFOperatorTableCreate())
        defer { CGPDFOperatorTableRelease(table) }
        for op in ["BT", "Tj", "TJ", "'", "\""] {
            CGPDFOperatorTableSetCallback(table, op) { _, info in
                info!.assumingMemoryBound(to: PageContent.self).pointee.hasText = true
            }
        }
        CGPDFOperatorTableSetCallback(table, "Do") { scanner, info in
            let result = info!.assumingMemoryBound(to: PageContent.self)
            var name: UnsafePointer<CChar>?
            var object: CGPDFStreamRef?
            var subtype: UnsafePointer<CChar>?
            guard CGPDFScannerPopName(scanner, &name), let name,
                  let resource = CGPDFContentStreamGetResource(CGPDFScannerGetContentStream(scanner), "XObject", name),
                  CGPDFObjectGetValue(resource, .stream, &object), let object,
                  let dictionary = CGPDFStreamGetDictionary(object),
                  CGPDFDictionaryGetName(dictionary, "Subtype", &subtype), let subtype,
                  String(cString: subtype) == "Image" else {
                result.pointee.hasUnknownObject = true
                return
            }
            result.pointee.hasImage = true
        }
        var result = PageContent()
        let scanned = try withUnsafeMutablePointer(to: &result) { pointer in
            let scanner = try XCTUnwrap(CGPDFScannerCreate(stream, table, pointer))
            defer { CGPDFScannerRelease(scanner) }
            return CGPDFScannerScan(scanner)
        }
        XCTAssertTrue(scanned, "Failed to scan the complete page stream")
        return result
    }

    private func verifyPDFCompositeExport(data: Data, source: URL) throws {
        let sourceDocument = try XCTUnwrap(PDFDocument(url: source))
        let exported = try XCTUnwrap(PDFDocument(data: data))
        XCTAssertFalse(exported.isEncrypted)
        XCTAssertEqual(exported.pageCount, 3)
        let sourceIndices = [1, 2, 3]
        // PDFKit's mediaBox thumbnail applies page rotation but not the crop box;
        // these are the reader's displayed dimensions for the 400x300 fixture.
        let expectedSizes = [
            CGSize(width: 300, height: 400),
            CGSize(width: 400, height: 300),
            CGSize(width: 300, height: 400),
        ]
        for (outputIndex, sourceIndex) in sourceIndices.enumerated() {
            let outputPage = try XCTUnwrap(exported.page(at: outputIndex))
            let sourcePage = try XCTUnwrap(sourceDocument.page(at: sourceIndex))
            XCTAssertEqual(sourcePage.rotation, [90, 180, 270][outputIndex])
            let outputBounds = outputPage.bounds(for: .mediaBox)
            let expectedSize = expectedSizes[outputIndex]
            XCTAssertEqual(outputBounds.width, expectedSize.width, accuracy: 0.02,
                           "Output page \(outputIndex + 1) width/order differs from displayed source page \(sourceIndex + 1)")
            XCTAssertEqual(outputBounds.height, expectedSize.height, accuracy: 0.02,
                           "Output page \(outputIndex + 1) height/order differs from displayed source page \(sourceIndex + 1)")
            XCTAssertTrue(outputPage.annotations.isEmpty, "Export must not write editable PDF ink annotations")
            let sourceContent = try scanPageContent(sourcePage)
            XCTAssertTrue(sourceContent.hasText, "Control page must contain text before export")
            let content = try scanPageContent(outputPage)
            XCTAssertTrue(content.hasImage, "Composite page must draw a raster image")
            XCTAssertFalse(content.hasText, "Raster composite must not embed a text layer")
            XCTAssertFalse(content.hasUnknownObject, "Unexpected or unresolved XObject in composite PDF")
        }

        let emptyPage = try exportPixels(try XCTUnwrap(exported.page(at: 0)))
        XCTAssertEqual(countExportInk(emptyPage), 0, "Source page 2 has no annotations but exported blue ink")
        let thirdPage = try exportPixels(try XCTUnwrap(exported.page(at: 1)))
        assertExportInk(thirdPage, x: 0.25, y: 0.35)
        assertExportInk(thirdPage, x: 0.65, y: 0.55)
        let fourthPage = try exportPixels(try XCTUnwrap(exported.page(at: 2)))
        assertExportInk(fourthPage, x: 0.30, y: 0.40)
        assertExportInk(fourthPage, x: 0.60, y: 0.60)
    }

    private func exportPixels(_ page: PDFPage) throws -> (width: Int, height: Int, bytes: [UInt8]) {
        let bounds = page.bounds(for: .mediaBox)
        let thumbnail = page.thumbnail(of: CGSize(width: bounds.width * 3, height: bounds.height * 3),
                                       for: .mediaBox)
        let image = try XCTUnwrap(thumbnail.cgImage)
        let width = image.width
        let height = image.height
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        let context = CGContext(
            data: &bytes, width: width, height: height, bitsPerComponent: 8,
            bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        let bitmapContext = try XCTUnwrap(context)
        bitmapContext.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        return (width, height, bytes)
    }

    private func isExportInk(_ bytes: [UInt8], at pixelIndex: Int) -> Bool {
        let offset = pixelIndex * 4
        let red = Int(bytes[offset])
        let green = Int(bytes[offset + 1])
        let blue = Int(bytes[offset + 2])
        return red >= 8 && red <= 80 && green >= 50 && green <= 125 &&
            blue >= 160 && blue <= 245 && green - red > 15 &&
            blue - red > 70 && blue - green > 45
    }

    private func countExportInk(_ bitmap: (width: Int, height: Int, bytes: [UInt8])) -> Int {
        var count = 0
        for index in stride(from: 0, to: bitmap.width * bitmap.height, by: 1) {
            if isExportInk(bitmap.bytes, at: index) { count += 1 }
        }
        return count
    }

    private func assertExportInk(_ bitmap: (width: Int, height: Int, bytes: [UInt8]),
                                 x: Double, y: Double) {
        let radius = 0.055 * Double(min(bitmap.width, bitmap.height))
        let centerX = x * Double(bitmap.width)
        let centerY = y * Double(bitmap.height)
        let minX = max(0, Int(centerX - radius))
        let maxX = min(bitmap.width - 1, Int(centerX + radius))
        let minY = max(0, Int(centerY - radius))
        let maxY = min(bitmap.height - 1, Int(centerY + radius))
        var count = 0
        for pixelY in minY...maxY {
            for pixelX in minX...maxX {
                let index = pixelY * bitmap.width + pixelX
                if isExportInk(bitmap.bytes, at: index) { count += 1 }
            }
        }
        XCTAssertGreaterThanOrEqual(count, 3,
                                     "No exported ink near normalized endpoint (\(x), \(y)); matching pixels=\(count)")
    }

    private func assertPDFImportFailure(_ expected: PDFImportFailure, _ action: () throws -> Void) {
        XCTAssertThrowsError(try action()) { error in
            guard let failure = error as? PDFImportFailure else {
                return XCTFail("Expected PDFImportFailure, got \(error)")
            }
            XCTAssertEqual(String(describing: failure), String(describing: expected))
        }
    }

}


/// Synthetic UIKit API callbacks only: no injected OS event or real Pencil/latency claim.
final class SyntheticInkTouch: UITouch {
    var position: CGPoint
    var seconds: TimeInterval
    init(_ x: Double, _ seconds: TimeInterval) { self.position = CGPoint(x: x, y: 100); self.seconds = seconds; super.init() }
    override var timestamp: TimeInterval { seconds }
    var touchType: UITouch.TouchType = .pencil
    override var type: UITouch.TouchType { touchType }
    var forceValue: CGFloat = 0.5
    private(set) var locationReads = 0
    var maximumValue: CGFloat = 1
    override var force: CGFloat { forceValue }
    override var maximumPossibleForce: CGFloat { maximumValue }
    override func location(in view: UIView?) -> CGPoint { locationReads += 1; return position }
}
private final class SyntheticInkEvent: UIEvent {
    var real: [SyntheticInkTouch]?
    var predictionReads = 0
    override func coalescedTouches(for touch: UITouch) -> [UITouch]? { real }
    override func predictedTouches(for touch: UITouch) -> [UITouch]? {
        predictionReads += 1; return [SyntheticInkTouch(199, 1)]
    }
}

// A legacy URL identifies the same document, never a fallback for missing SQL rows.
func storedBytes(_ url: URL) throws -> Data {
    let store = try PreviewStore(url.deletingLastPathComponent())
    let id = url.deletingPathExtension().lastPathComponent
    return try store.db.inImmediateTransaction {
        guard let current = try store.generation(id) else { throw CocoaError(.fileReadNoSuchFile) }
        return current.data
    }
}

func storedText(_ url: URL) throws -> String {
    String(decoding: try storedBytes(url), as: UTF8.self)
}

extension PagedHostTests {
    func testUnifiedMigrationRollbackRetryAndTrashABA() throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let id = "migrate"
        let url = dir.appendingPathComponent(id + ".ncp")
        let backup = url.appendingPathExtension("bak")
        func body(_ title: String) -> Data {
            Data("NCPREVIEW\t2\nD\tmigrate\t\(title)\t1\t0\t0\nG\tpage\tlayer\t595.0\t842.0\tBLANK\t0\nEND\n".utf8)
        }
        let old = body("Old"), latest = body("Latest")
        try old.write(to: backup)
        try latest.write(to: url)
        try store.db.exec("""
            CREATE TRIGGER fail_archive BEFORE INSERT ON legacy_source_archive
            WHEN NEW.source_id='migrate.ncp' BEGIN SELECT RAISE(ABORT,'simulated failure'); END
            """)
        XCTAssertThrowsError(try store.open(id))
        XCTAssertThrowsError(try store.save(id, title: "Unsafe", body: body("Unsafe")))
        XCTAssertNil(try store.generation(id))
        XCTAssertNil(try store.generation(id, backup: true))
        try store.db.exec("DROP TRIGGER fail_archive")
        guard case .opened = try store.open(id) else { return XCTFail("Migration retry failed") }
        XCTAssertEqual(try store.generation(id)?.data, latest)
        XCTAssertEqual(try store.generation(id, backup: true)?.data, old)
        let first = try XCTUnwrap(store.catalog().first)
        try store.perform(.previous, note: first)
        XCTAssertEqual(try storedBytes(url), old)
        XCTAssertEqual(try store.generation(id, backup: true)?.data, latest)
        XCTAssertThrowsError(try store.perform(.previous, note: first))
        let active = try XCTUnwrap(store.catalog().first)
        try store.perform(.trash, note: active)
        let trash = try XCTUnwrap(PreviewStore(dir).catalog().first)
        XCTAssertTrue(trash.trashed)
        XCTAssertThrowsError(try store.open(id))
        XCTAssertThrowsError(try store.save(id, title: "Unsafe", body: body("Unsafe")))
        try store.perform(.recover, note: trash)
        XCTAssertThrowsError(try store.perform(.trash, note: active))
        XCTAssertEqual(try storedBytes(url), old)
        XCTAssertEqual(try Data(contentsOf: url), latest)
        XCTAssertEqual(try Data(contentsOf: backup), old)
        try store.db.exec("UPDATE checkpoint_segment SET payload=zeroblob(length(payload))")
        XCTAssertThrowsError(try PreviewStore(dir).open(id))
        XCTAssertThrowsError(try store.save(id, title: "Unsafe", body: latest))
        XCTAssertEqual(try store.generation(id, backup: true)?.data, latest)
    }

    @MainActor func testUnifiedModelTransactionFailureKeepsLedgerAndBothGenerations() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let id = note.documentId
        try await eventually("initial save") { model.status.hasPrefix("已保存") }
        let store = try PreviewStore(dir)
        let first = try XCTUnwrap(store.generation(id))
        XCTAssertTrue(note.rename(value: "第二版"))
        model.changed()
        try await eventually("second save") { model.ownerRetirementStatus.pendingWrites == 0 }
        let second = try XCTUnwrap(store.generation(id))
        try store.db.exec("CREATE TRIGGER fail_commit BEFORE INSERT ON operation BEGIN SELECT RAISE(ABORT,'full'); END")
        XCTAssertTrue(note.rename(value: "第三版"))
        model.changed()
        try await eventually("failed transaction") { model.ownerRetirementStatus.retryRequired == 1 }
        XCTAssertFalse(model.status.hasPrefix("已保存"))
        XCTAssertEqual(try store.generation(id)?.data, second.data)
        XCTAssertEqual(try store.generation(id, backup: true)?.data, first.data)
        try store.db.exec("DROP TRIGGER fail_commit")
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("retry committed") { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(try store.generation(id, backup: true)?.data, second.data)
        XCTAssertTrue(try PreviewFileIO.catalog(dir).isEmpty)
        model.close()
        let fresh = PreviewModel(directory: dir)
        fresh.open(id)
        try await eventually("fresh SQLite model") { fresh.current?.snapshot().title == "第三版" }
        fresh.close()
        for owner in [model, fresh] {
            XCTAssertEqual(owner.beginOwnerRetirement(), .started)
            try await eventually("owner retired") { owner.ownerRetirementStatus.phase == .retired }
        }
    }

    @MainActor func testPageSizePresetsA4AndScreenRatioPersistAcrossReopen() async throws {
        XCTAssertEqual(PageSizePresets.a4(landscape: false), CGSize(width: 595.0, height: 842.0))
        XCTAssertEqual(PageSizePresets.a4(landscape: true), CGSize(width: 842.0, height: 595.0))
        let screen = try XCTUnwrap(PageSizePresets.screen(viewportWidth: 390.0, viewportHeight: 844.0))
        XCTAssertEqual(screen.width, 595.0, accuracy: 0.001)
        XCTAssertEqual(screen.height, 844.0 / 390.0 * 595.0, accuracy: 0.001)
        let landscapeScreen = try XCTUnwrap(PageSizePresets.screen(viewportWidth: 1024.0, viewportHeight: 768.0))
        XCTAssertEqual(landscapeScreen.height, 595.0, accuracy: 0.001)
        XCTAssertEqual(landscapeScreen.width, 1024.0 / 768.0 * 595.0, accuracy: 0.001)
        XCTAssertNil(PageSizePresets.screen(viewportWidth: 0, viewportHeight: 800))
        XCTAssertNil(PageSizePresets.screen(viewportWidth: 400, viewportHeight: -10))
        XCTAssertNil(PageSizePresets.screen(viewportWidth: .nan, viewportHeight: 800))
        XCTAssertNil(PageSizePresets.screen(viewportWidth: 1.0, viewportHeight: 100.0))

        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let id = note.documentId
        model.applyEdit(PreviewEditSetPaper(width: note.currentPage.width, height: note.currentPage.height, paper: .grid))
        XCTAssertFalse(model.applyPageSize(nil))
        XCTAssertEqual(model.status, "当前视口比例无效，未修改页面尺寸")
        XCTAssertTrue(model.applyPageSize(PageSizePresets.a4(landscape: true)))
        XCTAssertEqual(note.currentPage.width, 842.0, accuracy: 0.001)
        XCTAssertEqual(note.currentPage.height, 595.0, accuracy: 0.001)
        XCTAssertEqual(note.currentPage.paper, .grid)
        XCTAssertTrue(model.applyPageSize(screen))
        try await eventually("screen size saved") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.close()

        let fresh = PreviewModel(directory: dir)
        fresh.open(id)
        try await eventually("reopened with screen ratio") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        XCTAssertEqual(reopened.currentPage.width, screen.width, accuracy: 0.001)
        XCTAssertEqual(reopened.currentPage.height, screen.height, accuracy: 0.001)
        XCTAssertEqual(reopened.currentPage.paper, .grid)
        fresh.close()
        for owner in [model, fresh] {
            XCTAssertEqual(owner.beginOwnerRetirement(), .started)
            try await eventually("owner retired") { owner.ownerRetirementStatus.phase == .retired }
        }
    }

    @MainActor func testViewportZoomRange25To400AndFormatter() async throws {
        XCTAssertEqual(ViewportZoomFormatter.minZoom, 0.25, accuracy: 1e-9)
        XCTAssertEqual(ViewportZoomFormatter.maxZoom, 4.0, accuracy: 1e-9)
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: 0.1), "25%")
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: 0.25), "25%")
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: 1.0), "100%")
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: 4.0), "400%")
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: 9.0), "400%")
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: .nan), "100%")

        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let view = InkUIView(note: note)
        var observedZooms: [Double] = []
        view.onZoomChanged = { observedZooms.append($0) }
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        XCTAssertEqual(view.viewport.zoom, 1.0, accuracy: 1e-6)
        XCTAssertFalse(observedZooms.isEmpty)

        for _ in 0..<8 {
            view.viewport.gesture(oldX: 200, oldY: 300, newX: 200, newY: 300, ratio: 1.5)
        }
        view.notifyViewportZoom()
        XCTAssertEqual(view.viewport.zoom, 4.0, accuracy: 1e-6)
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: view.viewport.zoom), "400%")

        for _ in 0..<12 {
            view.viewport.gesture(oldX: 200, oldY: 300, newX: 200, newY: 300, ratio: 1.0 / 1.5)
        }
        view.notifyViewportZoom()
        XCTAssertEqual(view.viewport.zoom, 0.25, accuracy: 1e-6)
        XCTAssertEqual(ViewportZoomFormatter.percentageText(zoom: view.viewport.zoom), "25%")

        view.viewport.reset()
        view.notifyViewportZoom()
        XCTAssertEqual(view.viewport.zoom, 1.0, accuracy: 1e-6)
        XCTAssertEqual(observedZooms.last ?? 0, 1.0, accuracy: 1e-6)

        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("owner retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testReadOnlyModeBlocksEditsAndAllowsNavigation() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        model.applyEdit(PreviewEditInsertPage.shared)
        XCTAssertEqual(note.pageCount, 2)
        let versionBefore = note.changeVersion

        XCTAssertTrue(model.setReadOnly(true))
        XCTAssertTrue(note.isReadOnly)
        XCTAssertEqual(model.status, "阅读模式：单指拖动、双指缩放，不会修改笔迹")

        model.applyEdit(PreviewEditInsertPage.shared)
        XCTAssertEqual(note.pageCount, 2)
        XCTAssertEqual(note.changeVersion, versionBefore)
        XCTAssertEqual(model.status, "阅读模式不能修改笔记")

        XCTAssertFalse(model.applyPageSize(PageSizePresets.a4(landscape: true)))
        XCTAssertEqual(note.currentPage.width, 595.0, accuracy: 0.001)

        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        XCTAssertFalse(view.beginInkForTesting(at: CGPoint(x: 50, y: 50), time: 1000))
        XCTAssertEqual(note.totalStrokeCount, 0)

        // Navigation and page jump remain available in reading mode.
        XCTAssertTrue(model.jumpToPage(input: "1"))
        XCTAssertEqual(note.currentPageIndex, 0)
        XCTAssertTrue(model.jumpToPage(input: "2"))
        XCTAssertEqual(note.currentPageIndex, 1)

        XCTAssertTrue(model.setReadOnly(false))
        XCTAssertFalse(note.isReadOnly)
        XCTAssertEqual(model.status, "已返回编辑模式，当前工具保持不变")
        model.applyEdit(PreviewEditInsertPage.shared)
        XCTAssertEqual(note.pageCount, 3)

        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("owner retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testPageJumpRulesAndNavigation() async throws {
        XCTAssertEqual(PageJumpRules.index(input: "1", pageCount: 3), 0)
        XCTAssertEqual(PageJumpRules.index(input: " 3 ", pageCount: 3), 2)
        XCTAssertNil(PageJumpRules.index(input: "0", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "-1", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "4", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "abc", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "1.5", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "", pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: nil, pageCount: 3))
        XCTAssertNil(PageJumpRules.index(input: "1", pageCount: 0))

        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        model.applyEdit(PreviewEditInsertPage.shared)
        model.applyEdit(PreviewEditInsertPage.shared)
        XCTAssertEqual(note.pageCount, 3)
        XCTAssertEqual(note.currentPageIndex, 2)

        XCTAssertTrue(model.jumpToPage(input: "1"))
        XCTAssertEqual(note.currentPageIndex, 0)
        XCTAssertFalse(model.jumpToPage(input: "99"))
        XCTAssertEqual(note.currentPageIndex, 0)
        XCTAssertEqual(model.status, "请输入 1–3 的有效页码")
        XCTAssertTrue(model.jumpToPage(input: " 2 "))
        XCTAssertEqual(note.currentPageIndex, 1)

        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("owner retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testPageDragReorderPreservesReadingPageAndPersists() async throws {
        XCTAssertEqual(PageDragReorder.plan(pageIds: ["a", "b", "c"], sourceId: "a", targetId: "c"),
                       PageDragMove(sourceId: "a", beforePageId: nil))
        XCTAssertEqual(PageDragReorder.plan(pageIds: ["a", "b", "c"], sourceId: "a", targetId: "b"),
                       PageDragMove(sourceId: "a", beforePageId: "c"))
        XCTAssertEqual(PageDragReorder.plan(pageIds: ["a", "b", "c"], sourceId: "c", targetId: "a"),
                       PageDragMove(sourceId: "c", beforePageId: "a"))
        XCTAssertNil(PageDragReorder.plan(pageIds: ["a", "b", "c"], sourceId: "b", targetId: "b"))
        XCTAssertNil(PageDragReorder.plan(pageIds: ["a", "b", "c"], sourceId: "x", targetId: "a"))

        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let id = note.documentId
        let p1 = note.currentPageId.value
        XCTAssertTrue(note.beginStroke(x: 10, y: 10, pressure: 0.5, timeMicros: 1))
        XCTAssertTrue(note.endStroke(x: 20, y: 20, pressure: 0.5, timeMicros: 2))

        model.applyEdit(PreviewEditInsertPage.shared)
        let p2 = note.currentPageId.value
        for i in 0..<2 {
            XCTAssertTrue(note.beginStroke(x: 30 + Double(i * 5), y: 30, pressure: 0.5, timeMicros: Int64(10 + i * 2)))
            XCTAssertTrue(note.endStroke(x: 40 + Double(i * 5), y: 40, pressure: 0.5, timeMicros: Int64(11 + i * 2)))
        }

        model.applyEdit(PreviewEditInsertPage.shared)
        let p3 = note.currentPageId.value

        // Stay on p2 while dragging p1 after p3 -> [p2, p3, p1], reader stays on p2.
        model.applyEdit(PreviewEditSelectPage(pageId: p2), content: false)
        XCTAssertEqual(note.currentPageId.value, p2)

        XCTAssertTrue(model.setReadOnly(true))
        XCTAssertFalse(model.reorderPage(sourceId: p1, targetId: p3))
        XCTAssertEqual(note.snapshot().pages().map { $0.id.value }, [p1, p2, p3])

        XCTAssertTrue(model.setReadOnly(false))
        XCTAssertTrue(model.reorderPage(sourceId: p1, targetId: p3))
        XCTAssertEqual(note.snapshot().pages().map { $0.id.value }, [p2, p3, p1])
        XCTAssertEqual(note.currentPageId.value, p2)
        XCTAssertEqual(note.strokeCount, 2)

        try await eventually("reordered pages saved") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.close()

        let fresh = PreviewModel(directory: dir)
        fresh.open(id)
        try await eventually("reopened reordered notebook") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        XCTAssertEqual(reopened.snapshot().pages().map { $0.id.value }, [p2, p3, p1])
        fresh.close()
        for owner in [model, fresh] {
            XCTAssertEqual(owner.beginOwnerRetirement(), .started)
            try await eventually("owner retired") { owner.ownerRetirementStatus.phase == .retired }
        }
    }

    @MainActor func testPDFShareImportValidationAndEndToEndImport() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        // Reject remote URL and plain text file.
        let remoteURL = try XCTUnwrap(URL(string: "https://example.com/report.pdf"))
        XCTAssertEqual(PDFShareImportRouter.validateIncomingURL(remoteURL),
                       .rejected(PDFShareImportRouter.unsupportedMessage))

        let textURL = dir.appendingPathComponent("notes.txt")
        try Data("hello world".utf8).write(to: textURL)
        XCTAssertEqual(PDFShareImportRouter.validateIncomingURL(textURL),
                       .rejected(PDFShareImportRouter.unsupportedMessage))

        // Build a valid 2-page PDF.
        let pdfURL = dir.appendingPathComponent("shared-sample.pdf")
        let pdfData = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 200, height: 300)).pdfData { ctx in
            ctx.beginPage()
            ctx.beginPage()
        }
        try pdfData.write(to: pdfURL)
        let originalData = try Data(contentsOf: pdfURL)
        XCTAssertEqual(PDFShareImportRouter.validateIncomingURL(pdfURL), .accepted(pdfURL))

        // Extensionless file with %PDF- magic header is also accepted.
        let magicURL = dir.appendingPathComponent("shared-stream")
        try pdfData.write(to: magicURL)
        XCTAssertEqual(PDFShareImportRouter.validateIncomingURL(magicURL), .accepted(magicURL))

        let storeDir = dir.appendingPathComponent("pdf-store", isDirectory: true)
        let library = PDFLibraryModel(store: PDFLibraryStore(directory: storeDir))

        // Reject non-PDF through library model.
        XCTAssertFalse(library.importSharedPDF(textURL))
        XCTAssertEqual(library.status, PDFShareImportRouter.unsupportedMessage)
        XCTAssertTrue(library.records.isEmpty)

        // Import valid shared PDF and verify automatic open target & source preservation.
        let importedExpectation = expectation(description: "shared pdf imported")
        var importedRecord: PDFDocumentRecord?
        XCTAssertTrue(library.importSharedPDF(pdfURL) { result in
            if case .success(let record) = result { importedRecord = record }
            importedExpectation.fulfill()
        })
        await fulfillment(of: [importedExpectation], timeout: 10.0)
        let record = try XCTUnwrap(importedRecord)
        XCTAssertEqual(record.pageCount, 2)
        XCTAssertEqual(library.records.count, 1)
        XCTAssertEqual(library.activeRecord?.id, record.id)
        XCTAssertEqual(try Data(contentsOf: pdfURL), originalData)

        // Corrupt PDF fails cleanly without losing already-imported records.
        let corruptURL = dir.appendingPathComponent("corrupt.pdf")
        try Data("not-a-real-pdf".utf8).write(to: corruptURL)
        let corruptExpectation = expectation(description: "corrupt pdf rejected")
        var corruptFailed = false
        XCTAssertTrue(library.importSharedPDF(corruptURL) { result in
            if case .failure = result { corruptFailed = true }
            corruptExpectation.fulfill()
        })
        await fulfillment(of: [corruptExpectation], timeout: 10.0)
        XCTAssertTrue(corruptFailed)
        XCTAssertEqual(library.records.count, 1)

        // Verify app Info.plist declares PDF document type for system Open-In / Share.
        let docTypes = Bundle.main.object(forInfoDictionaryKey: "CFBundleDocumentTypes") as? [[String: Any]]
        let supportsPDF = docTypes?.contains { entry in
            (entry["LSItemContentTypes"] as? [String])?.contains("com.adobe.pdf") == true
        } ?? false
        XCTAssertTrue(supportsPDF, "App Info.plist must declare com.adobe.pdf in CFBundleDocumentTypes")
        XCTAssertEqual(Bundle.main.object(forInfoDictionaryKey: "LSSupportsOpeningDocumentsInPlace") as? Bool, true)
    }

    @MainActor func testSwiftSchemaV2UpgradeUnknownVersionRejectAndReadingPositionTransactions() async throws {
        func userVersion(_ db: UnifiedSqliteDatabase) throws -> Int64 {
            var version: Int64 = -1
            try db.query("PRAGMA user_version") { row in
                version = sqlite3_column_int64(row, 0)
            }
            return version
        }
        func tableNames(_ db: UnifiedSqliteDatabase) throws -> Set<String> {
            var names = Set<String>()
            try db.query("SELECT name FROM sqlite_master WHERE type='table'") { row in
                if let ptr = sqlite3_column_text(row, 0) { names.insert(String(cString: ptr)) }
            }
            return names
        }

        // 1. Fresh DB initializes at Schema v2 with reading_position table.
        let freshDir = directory()
        defer { try? FileManager.default.removeItem(at: freshDir) }
        try FileManager.default.createDirectory(at: freshDir, withIntermediateDirectories: true)
        let freshStore = try PreviewStore(freshDir)
        XCTAssertEqual(try userVersion(freshStore.db), 2)
        XCTAssertTrue(try tableNames(freshStore.db).contains("reading_position"))

        // 2. Unknown future schema version (v3) fails closed with zero mutation.
        let v3Dir = directory()
        defer { try? FileManager.default.removeItem(at: v3Dir) }
        try FileManager.default.createDirectory(at: v3Dir, withIntermediateDirectories: true)
        let v3URL = v3Dir.appendingPathComponent(UnifiedStorageSchemaV1.databaseFileName)
        var rawDB: OpaquePointer?
        XCTAssertEqual(sqlite3_open(v3URL.path, &rawDB), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(rawDB, "PRAGMA user_version = 3;", nil, nil, nil), SQLITE_OK)
        sqlite3_close_v2(rawDB)
        let v3Before = try Data(contentsOf: v3URL)
        XCTAssertThrowsError(try PreviewStore(v3Dir))
        XCTAssertEqual(try Data(contentsOf: v3URL), v3Before)

        // 3. v1 DB (12 tables, user_version=1) atomically upgrades to v2 and preserves existing document.
        let v1Dir = directory()
        defer { try? FileManager.default.removeItem(at: v1Dir) }
        try FileManager.default.createDirectory(at: v1Dir, withIntermediateDirectories: true)
        let model = PreviewModel(directory: v1Dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId
        try await eventually("initial v1 seed saved") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("seed owner retired") { model.ownerRetirementStatus.phase == .retired }

        let v1URL = v1Dir.appendingPathComponent(UnifiedStorageSchemaV1.databaseFileName)
        var v1DB: OpaquePointer?
        XCTAssertEqual(sqlite3_open(v1URL.path, &v1DB), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(v1DB, "DROP TABLE reading_position; PRAGMA user_version = 1;", nil, nil, nil), SQLITE_OK)
        sqlite3_close_v2(v1DB)

        let upgraded = try PreviewStore(v1Dir)
        XCTAssertEqual(try userVersion(upgraded.db), 2)
        XCTAssertTrue(try tableNames(upgraded.db).contains("reading_position"))
        let beforeGen = try XCTUnwrap(upgraded.generation(docId))
        var beforeOps: Int64 = 0
        try upgraded.db.query("SELECT COUNT(*) FROM operation WHERE document_id = ?", [.text(docId)]) { row in
            beforeOps = sqlite3_column_int64(row, 0)
        }

        // 4. Monotonic sequence, idempotent replay, stale rejection, and zero content mutation.
        let vp = PreviewViewport()
        vp.configurePage(width: 595, height: 842)
        vp.resize(width: 400, height: 600)
        vp.reset()
        guard case .opened(let snap) = try upgraded.open(docId) else { return XCTFail("expected opened doc") }
        let tempNote = try XCTUnwrap(PagedPreviewNotebook.companion.openRecovery(
            snapshot: snap, sessionNonce: "v2-test",
            budget: DocumentBudget.companion.validated(
                maxPages: 16, maxObjects: 64, liveBytes: 1024 * 1024,
                journalEntries: 64, journalBytes: 1024 * 1024, identityBytes: 1024 * 1024,
                historyEntries: 16, historyBytes: 1024 * 1024, inputBytes: 64 * 1024).budget!,
            ownerCheck: { precondition(Thread.isMainThread) }
        ).notebook)
        defer { _ = tempNote.retire() }

        XCTAssertEqual(try upgraded.loadReadingPosition(docId), .missing)
        let rec1 = try XCTUnwrap(PreviewReadingPosition.shared.capture(space: "local", note: tempNote, viewport: vp, previous: nil))
        let w1 = try upgraded.saveReadingPosition(docId, proposedRecord: rec1)
        XCTAssertEqual(w1, .init(outcome: .saved, storedRecord: rec1))
        XCTAssertEqual(try upgraded.loadReadingPosition(docId), .valid(rec1))
        let replay = try upgraded.saveReadingPosition(docId, proposedRecord: rec1)
        XCTAssertEqual(replay, .init(outcome: .replayed, storedRecord: rec1))

        vp.gesture(oldX: 200, oldY: 300, newX: 200, newY: 300, ratio: 2.0)
        let rec2 = try XCTUnwrap(PreviewReadingPosition.shared.capture(space: "local", note: tempNote, viewport: vp, previous: rec1))
        let w2 = try upgraded.saveReadingPosition(docId, proposedRecord: rec2)
        XCTAssertEqual(w2, .init(outcome: .saved, storedRecord: rec2))
        let stale = try upgraded.saveReadingPosition(docId, proposedRecord: rec1)
        XCTAssertEqual(stale, .init(outcome: .rejectedInvalidOrStale, storedRecord: rec2))

        let afterGen = try XCTUnwrap(upgraded.generation(docId))
        var afterOps: Int64 = 0
        try upgraded.db.query("SELECT COUNT(*) FROM operation WHERE document_id = ?", [.text(docId)]) { row in
            afterOps = sqlite3_column_int64(row, 0)
        }
        XCTAssertEqual(afterGen.revision, beforeGen.revision)
        XCTAssertEqual(afterGen.data, beforeGen.data)
        XCTAssertEqual(afterOps, beforeOps)
    }

    @MainActor func testReadingPositionPersistsAcrossFreshModelReopenAndBackgroundFlush() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir, readingPositionDebounceInterval: 0.35)
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId
        model.applyEdit(PreviewEditInsertPage.shared)
        model.applyEdit(PreviewEditInsertPage.shared)
        let targetPageId = note.currentPageId.value
        try await eventually("3-page doc saved") { model.ownerRetirementStatus.pendingWrites == 0 }

        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        model.bindReadingPositionProvider(identity: view.surfaceIdentity, note: note, viewport: view.viewport)
        view.viewport.gesture(oldX: 200, oldY: 300, newX: 160, newY: 220, ratio: 2.0)
        let expectedCenter = view.viewport.toScene(x: 200, y: 300)

        // Immediate flush on background without waiting for 350ms debounce.
        model.flushForBackground()
        try await eventually("reading position saved on background flush") {
            model.confirmedReadingPosition(docId) != nil && !model.hasInFlightReadingPositionWork(docId)
        }
        model.unbindReadingPositionProvider(identity: view.surfaceIdentity, note: note)
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("first model retired") { model.ownerRetirementStatus.phase == .retired }

        // Reopen in a fresh PreviewModel and verify restore.
        let fresh = PreviewModel(directory: dir)
        fresh.open(docId)
        try await eventually("fresh model opened") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        XCTAssertEqual(reopened.currentPageIndex, 0)
        let reopenedView = InkUIView(note: reopened)
        reopenedView.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        reopenedView.layoutSubviews()
        XCTAssertEqual(fresh.tryRestoreReadingPosition(note: reopened, viewport: reopenedView.viewport), true)
        reopenedView.syncAfterReadingPositionRestore()
        XCTAssertEqual(reopened.currentPageId.value, targetPageId)
        XCTAssertEqual(reopenedView.viewport.zoom, 2.0, accuracy: 0.01)
        let restoredCenter = reopenedView.viewport.toScene(x: 200, y: 300)
        XCTAssertEqual(restoredCenter.x, expectedCenter.x, accuracy: 1.0)
        XCTAssertEqual(restoredCenter.y, expectedCenter.y, accuracy: 1.0)

        // Subsequent resize does not re-run restore over user's new position.
        XCTAssertNil(fresh.tryRestoreReadingPosition(note: reopened, viewport: reopenedView.viewport))

        fresh.close()
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh model retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testReadingPositionSingleInFlightCoalescingAndDeferredLeave() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let firstEntered = DispatchSemaphore(value: 0)
        let releaseFirst = DispatchSemaphore(value: 0)
        defer { releaseFirst.signal() }
        let lock = NSLock()
        var writeAttempts = 0

        let model = PreviewModel(directory: dir, beforeReadingPositionCommit: {
            lock.lock()
            writeAttempts += 1
            let attempt = writeAttempts
            lock.unlock()
            if attempt == 1 {
                firstEntered.signal()
                releaseFirst.wait()
            }
        })
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId
        let p1 = note.currentPageId.value
        model.applyEdit(PreviewEditInsertPage.shared)
        let p2 = note.currentPageId.value
        model.applyEdit(PreviewEditInsertPage.shared)
        let p3 = note.currentPageId.value
        try await eventually("doc saved") { model.ownerRetirementStatus.pendingWrites == 0 }

        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        model.bindReadingPositionProvider(identity: view.surfaceIdentity, note: note, viewport: view.viewport)

        // Start write #1 on p1.
        model.applyEdit(PreviewEditSelectPage(pageId: p1), content: false)
        view.refreshPage()
        XCTAssertTrue(model.captureAndSaveReadingPosition(note: note, viewport: view.viewport))
        var entered = false
        try await eventually("first position write enters commit") {
            if !entered { entered = firstEntered.wait(timeout: .now()) == .success }
            return entered
        }

        // While write #1 is in flight, move to p2 then p3 and leave editor.
        model.applyEdit(PreviewEditSelectPage(pageId: p2), content: false)
        view.refreshPage()
        XCTAssertTrue(model.captureAndSaveReadingPosition(note: note, viewport: view.viewport))
        model.applyEdit(PreviewEditSelectPage(pageId: p3), content: false)
        view.refreshPage()
        view.viewport.gesture(oldX: 200, oldY: 300, newX: 200, newY: 300, ratio: 1.5)
        XCTAssertTrue(model.captureAndSaveReadingPosition(note: note, viewport: view.viewport))
        model.unbindReadingPositionProvider(identity: view.surfaceIdentity, note: note, captureDeferred: true)
        model.close()

        // Release write #1; coalesced deferred write #2 should persist p3 at 1.5x.
        releaseFirst.signal()
        try await eventually("coalesced deferred write settles") {
            !model.hasInFlightReadingPositionWork(docId) && !model.hasPendingReadingPositionRetry(docId)
        }
        lock.lock()
        let totalAttempts = writeAttempts
        lock.unlock()
        XCTAssertEqual(totalAttempts, 2)
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }

        let fresh = PreviewModel(directory: dir)
        fresh.open(docId)
        try await eventually("fresh opened") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        let reopenedView = InkUIView(note: reopened)
        reopenedView.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        reopenedView.layoutSubviews()
        XCTAssertEqual(fresh.tryRestoreReadingPosition(note: reopened, viewport: reopenedView.viewport), true)
        XCTAssertEqual(reopened.currentPageId.value, p3)
        XCTAssertEqual(reopenedView.viewport.zoom, 1.5, accuracy: 0.01)
        fresh.close()
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testReadingPositionWriteFailureReloadsAndRetriesWithoutLosingTarget() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let lock = NSLock()
        var failNext = true

        let model = PreviewModel(directory: dir, beforeReadingPositionCommit: {
            lock.lock()
            let shouldFail = failNext
            lock.unlock()
            if shouldFail { throw CocoaError(.fileWriteOutOfSpace) }
        })
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId
        model.applyEdit(PreviewEditInsertPage.shared)
        let p2 = note.currentPageId.value
        try await eventually("doc saved") { model.ownerRetirementStatus.pendingWrites == 0 }

        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        model.bindReadingPositionProvider(identity: view.surfaceIdentity, note: note, viewport: view.viewport)

        XCTAssertTrue(model.captureAndSaveReadingPosition(note: note, viewport: view.viewport))
        try await eventually("failed write marks retry") {
            !model.hasInFlightReadingPositionWork(docId) && model.hasPendingReadingPositionRetry(docId)
        }
        XCTAssertNil(model.confirmedReadingPosition(docId))

        lock.lock()
        failNext = false
        lock.unlock()
        XCTAssertTrue(model.retryReadingPosition(docId))
        try await eventually("reloaded and retried write succeeds") {
            model.confirmedReadingPosition(docId) != nil && !model.hasInFlightReadingPositionWork(docId) && !model.hasPendingReadingPositionRetry(docId)
        }
        let store = try PreviewStore(dir)
        guard case .valid(let stored) = try store.loadReadingPosition(docId) else {
            return XCTFail("expected valid reading position after retry")
        }
        XCTAssertEqual(stored, model.confirmedReadingPosition(docId))
        XCTAssertEqual(note.currentPageId.value, p2)

        model.unbindReadingPositionProvider(identity: view.surfaceIdentity, note: note)
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testReadingPositionCorruptRowFailClosedAndDeletedPagePreservesBaseline() async throws {
        // Part 1: Corrupt reading_position row fails closed without blocking document open/edit/save.
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let seed = PreviewModel(directory: dir)
        seed.create()
        let seedNote = try XCTUnwrap(seed.current)
        let corruptDocId = seedNote.documentId
        try await eventually("seed saved") { seed.ownerRetirementStatus.pendingWrites == 0 }
        seed.close()
        XCTAssertEqual(seed.beginOwnerRetirement(), .started)
        try await eventually("seed retired") { seed.ownerRetirementStatus.phase == .retired }

        let store = try PreviewStore(dir)
        let badPayload = "CORRUPT_NOT_NCRP1"
        _ = try store.db.executeUpdate(
            "INSERT INTO reading_position (workspace_id, document_id, record_text, updated_at) VALUES ('local', ?, ?, 1)",
            args: [.text(corruptDocId), .text(badPayload)]
        )
        XCTAssertEqual(try store.loadReadingPosition(corruptDocId), .corrupt)

        let reader = PreviewModel(directory: dir)
        reader.open(corruptDocId)
        try await eventually("corrupt-position doc still opens") { reader.current != nil }
        let opened = try XCTUnwrap(reader.current)
        XCTAssertEqual(reader.readingPositionStatus(corruptDocId), .corrupt)
        let view = InkUIView(note: opened)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        XCTAssertEqual(reader.tryRestoreReadingPosition(note: opened, viewport: view.viewport), false)
        XCTAssertFalse(reader.captureAndSaveReadingPosition(note: opened, viewport: view.viewport))
        // Editing and saving document still works; corrupt reading_position row is never silently overwritten.
        reader.applyEdit(PreviewEditInsertPage.shared)
        try await eventually("doc edit saved despite corrupt reading_position") { reader.ownerRetirementStatus.pendingWrites == 0 }
        var rawRow: String?
        try store.db.query("SELECT record_text FROM reading_position WHERE workspace_id='local' AND document_id=?", [.text(corruptDocId)]) { row in
            if let ptr = sqlite3_column_text(row, 0) { rawRow = String(cString: ptr) }
        }
        XCTAssertEqual(rawRow, badPayload)
        reader.close()
        XCTAssertEqual(reader.beginOwnerRetirement(), .started)
        try await eventually("reader retired") { reader.ownerRetirementStatus.phase == .retired }

        // Part 2: Deleted target page makes restore return false while preserving valid baseline for next capture.
        let dir2 = directory()
        defer { try? FileManager.default.removeItem(at: dir2) }
        let m1 = PreviewModel(directory: dir2)
        m1.create()
        let n1 = try XCTUnwrap(m1.current)
        let doc2Id = n1.documentId
        m1.applyEdit(PreviewEditInsertPage.shared)
        try await eventually("2-page doc saved") { m1.ownerRetirementStatus.pendingWrites == 0 }
        let v1 = InkUIView(note: n1)
        v1.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        v1.layoutSubviews()
        XCTAssertTrue(m1.captureAndSaveReadingPosition(note: n1, viewport: v1.viewport))
        try await eventually("page 2 position saved") {
            m1.confirmedReadingPosition(doc2Id) != nil && !m1.hasInFlightReadingPositionWork(doc2Id)
        }
        let firstRecord = try XCTUnwrap(m1.confirmedReadingPosition(doc2Id))
        // Delete page 2 and save document.
        m1.applyEdit(PreviewEditDeletePage.shared)
        XCTAssertEqual(n1.pageCount, 1)
        try await eventually("deleted page saved") { m1.ownerRetirementStatus.pendingWrites == 0 }
        m1.close()
        XCTAssertEqual(m1.beginOwnerRetirement(), .started)
        try await eventually("m1 retired") { m1.ownerRetirementStatus.phase == .retired }

        let m2 = PreviewModel(directory: dir2)
        m2.open(doc2Id)
        try await eventually("m2 opened") { m2.current != nil }
        let n2 = try XCTUnwrap(m2.current)
        let v2 = InkUIView(note: n2)
        v2.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        v2.layoutSubviews()
        XCTAssertEqual(m2.tryRestoreReadingPosition(note: n2, viewport: v2.viewport), false)
        XCTAssertEqual(m2.confirmedReadingPosition(doc2Id), firstRecord)
        // Next capture advances sequence cleanly from the preserved baseline.
        v2.viewport.gesture(oldX: 200, oldY: 300, newX: 200, newY: 300, ratio: 1.5)
        XCTAssertTrue(m2.captureAndSaveReadingPosition(note: n2, viewport: v2.viewport))
        try await eventually("advanced position saved after missing-page restore") {
            m2.confirmedReadingPosition(doc2Id) != firstRecord && !m2.hasInFlightReadingPositionWork(doc2Id)
        }
        XCTAssertNotEqual(m2.confirmedReadingPosition(doc2Id), firstRecord)
        m2.close()
        XCTAssertEqual(m2.beginOwnerRetirement(), .started)
        try await eventually("m2 retired") { m2.ownerRetirementStatus.phase == .retired }
    }

    func testLibraryFolderCrudDepthCyclesCorruptGraphAndAtomicRollback() throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)

        // Create 5-level chain; depth 6 must be rejected.
        var parent: String? = nil
        for level in 1...5 {
            let res = try store.createFolder(id: "f\(level)", name: "层级\(level)", parentId: parent)
            guard case .committed(let row) = res else { return XCTFail("expected committed folder at level \(level)") }
            XCTAssertEqual(row.depth, level)
            parent = row.id
        }
        XCTAssertEqual(try store.createFolder(id: "f6", name: "超深", parentId: "f5"), .rejected(.depthLimit))
        XCTAssertEqual(try store.createFolder(id: "f1", name: "重复", parentId: nil), .rejected(.idExists))
        XCTAssertEqual(try store.createFolder(id: "f-blank", name: "   ", parentId: nil), .rejected(.invalidName))

        // Rename updates name and keeps monotonic modifiedAt.
        let beforeRename = try XCTUnwrap(try store.listFolders().first(where: { $0.id == "f2" }))
        guard case .committed(let renamed) = try store.renameFolder(id: "f2", name: "层级2-新名") else {
            return XCTFail("expected rename committed")
        }
        XCTAssertEqual(renamed.name, "层级2-新名")
        XCTAssertGreaterThanOrEqual(renamed.modifiedAt, beforeRename.modifiedAt)

        // Cycle & depth limit rejections on moveFolder.
        XCTAssertEqual(try store.moveFolder(id: "f2", parentId: "f2"), .rejected(.cycle))
        XCTAssertEqual(try store.moveFolder(id: "f2", parentId: "f4"), .rejected(.cycle))
        guard case .committed = try store.createFolder(id: "b1", name: "分支1", parentId: nil),
              case .committed = try store.createFolder(id: "b2", name: "分支2", parentId: "b1") else {
            return XCTFail("expected branch folders")
        }
        // Moving f2 (height 3: f2->f3->f4->f5) under b2 (depth 2) would make depth 6 -> rejected.
        XCTAssertEqual(try store.moveFolder(id: "f2", parentId: "b2"), .rejected(.depthLimit))

        // Atomic rollback on moveFolder failure leaves depths and parent intact.
        enum RollbackBoom: Error { case injected }
        XCTAssertThrowsError(try store.moveFolder(id: "f3", parentId: "b1", beforeCommit: { throw RollbackBoom.injected }))
        let afterRollback = Dictionary(uniqueKeysWithValues: try store.listFolders().map { ($0.id, $0) })
        XCTAssertEqual(afterRollback["f3"]?.parentId, "f2")
        XCTAssertEqual(afterRollback["f3"]?.depth, 3)
        XCTAssertEqual(afterRollback["f5"]?.depth, 5)

        // Valid move updates subtree depths atomically.
        guard case .committed(let moved) = try store.moveFolder(id: "f3", parentId: "b1") else {
            return XCTFail("expected valid move")
        }
        XCTAssertEqual(moved.parentId, "b1")
        XCTAssertEqual(moved.depth, 2)
        let afterMove = Dictionary(uniqueKeysWithValues: try store.listFolders().map { ($0.id, $0) })
        XCTAssertEqual(afterMove["f4"]?.depth, 3)
        XCTAssertEqual(afterMove["f5"]?.depth, 4)

        // deleteEmptyFolder rejects child folder, active doc, and trashed doc.
        XCTAssertEqual(try store.deleteEmptyFolder(id: "b1"), .rejected(.notEmpty))
        let noteBody = Data(try PagedPreviewNotebook.companion.createValidated(
            documentId: "doc-in-f5", title: "测试笔记", sessionNonce: "s1",
            width: 595, height: 842, paper: .blank, budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: {}
        ).notebook!.captureRecovery().encode().utf8)
        try store.save("doc-in-f5", title: "测试笔记", body: noteBody, folderId: "f5")
        XCTAssertEqual(try store.deleteEmptyFolder(id: "f5"), .rejected(.notEmpty))
        let noteSummary = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-in-f5" }))
        try store.perform(.trash, note: noteSummary)
        // Still referenced by trashed doc -> NOT_EMPTY!
        XCTAssertEqual(try store.deleteEmptyFolder(id: "f5"), .rejected(.notEmpty))
        // Empty folder deletes cleanly.
        XCTAssertEqual(try store.deleteEmptyFolder(id: "b2"), .deleted("b2"))

        // Corrupt graph (wrong stored depth) fails closed.
        _ = try store.db.executeUpdate("UPDATE folder SET depth = 4 WHERE id = 'b1'")
        XCTAssertEqual(try store.createFolder(id: "f-after-corrupt", name: "新", parentId: nil), .rejected(.corruptGraph))
        XCTAssertEqual(try store.renameFolder(id: "f1", name: "改名"), .rejected(.corruptGraph))
        XCTAssertEqual(try store.moveFolder(id: "f1", parentId: nil), .rejected(.corruptGraph))
    }

    @MainActor func testLibraryDocumentMoveFavoritePreservedAcrossSavesAndIsolatedFromGenerations() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId
        try await eventually("gen 0 saved") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.applyEdit(PreviewEditInsertPage.shared)
        try await eventually("gen 1 saved with backup") { model.ownerRetirementStatus.pendingWrites == 0 }
        let view = InkUIView(note: note)
        view.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        view.layoutSubviews()
        XCTAssertTrue(model.captureAndSaveReadingPosition(note: note, viewport: view.viewport))
        try await eventually("reading position saved") {
            model.confirmedReadingPosition(docId) != nil && !model.hasInFlightReadingPositionWork(docId)
        }
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("seed model retired") { model.ownerRetirementStatus.phase == .retired }

        let store = try PreviewStore(dir)
        guard case .committed = try store.createFolder(id: "work", name: "工作", parentId: nil) else {
            return XCTFail("expected folder created")
        }

        struct DocSnapshot: Equatable {
            let revision: Int64
            let modifiedAt: Int64
            let headDescriptor: Data
            let manifestDigest: String
            let currentBody: Data
            let backupBody: Data
            let opCount: Int64
            let taskCount: Int64
            let readingPosition: String?
        }
        func captureSnapshot() throws -> DocSnapshot {
            var rev: Int64 = -1, mod: Int64 = -1
            var head = Data(), manifest = ""
            try store.db.query("SELECT revision,modified_at,head_descriptor,manifest_digest FROM document WHERE id=?", [.text(docId)]) { row in
                rev = sqlite3_column_int64(row, 0)
                mod = sqlite3_column_int64(row, 1)
                if let ptr = sqlite3_column_blob(row, 2) {
                    head = Data(bytes: ptr, count: Int(sqlite3_column_bytes(row, 2)))
                }
                if let ptr = sqlite3_column_text(row, 3) { manifest = String(cString: ptr) }
            }
            var opCount: Int64 = 0, taskCount: Int64 = 0
            try store.db.query("SELECT COUNT(*) FROM operation") { row in opCount = sqlite3_column_int64(row, 0) }
            try store.db.query("SELECT COUNT(*) FROM storage_task") { row in taskCount = sqlite3_column_int64(row, 0) }
            let cur = try XCTUnwrap(try store.generation(docId, backup: false))
            let bak = try XCTUnwrap(try store.generation(docId, backup: true))
            let rp: String?
            if case .valid(let text) = try store.loadReadingPosition(docId) { rp = text } else { rp = nil }
            return DocSnapshot(revision: rev, modifiedAt: mod, headDescriptor: head, manifestDigest: manifest,
                               currentBody: cur.data, backupBody: bak.data, opCount: opCount, taskCount: taskCount, readingPosition: rp)
        }

        let before = try captureSnapshot()
        guard case .committed(let moved) = try store.moveDocumentToFolder(id: docId, folderId: "work") else {
            return XCTFail("expected move committed")
        }
        XCTAssertEqual(moved.folderId, "work")
        guard case .committed(let fav) = try store.setFavorite(id: docId, favorite: true) else {
            return XCTFail("expected favorite committed")
        }
        XCTAssertTrue(fav.favorite)
        let afterOrg = try captureSnapshot()
        XCTAssertEqual(afterOrg, before, "Move and favorite must not touch body, backups, revision, modified_at, operation, storage_task, or reading_position")

        // Subsequent normal save must preserve folder_id and favorite.
        let editor = PreviewModel(directory: dir)
        editor.open(docId)
        try await eventually("editor reopened") { editor.current != nil }
        editor.applyEdit(PreviewEditRename(title: "工作周报"))
        try await eventually("rename saved") { editor.ownerRetirementStatus.pendingWrites == 0 }
        editor.close()
        XCTAssertEqual(editor.beginOwnerRetirement(), .started)
        try await eventually("editor retired") { editor.ownerRetirementStatus.phase == .retired }

        let persisted = try XCTUnwrap(try store.catalog().first(where: { $0.id == docId }))
        XCTAssertEqual(persisted.title, "工作周报")
        XCTAssertEqual(persisted.folderId, "work")
        XCTAssertTrue(persisted.favorite)
    }

    @MainActor func testLibraryOrgFiltersSortLegacyMigrationAndFreshModelReopen() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }

        // Seed 2 DB notes + 1 legacy .ncp file (not yet in SQLite).
        let store = try PreviewStore(dir)
        func saveNote(id: String, title: String) throws {
            let body = Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s-\(id)",
                width: 595, height: 842, paper: .blank, budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
            try store.save(id, title: title, body: body)
        }
        try saveNote(id: "note-b", title: "Beta")
        try saveNote(id: "note-a", title: "Alpha")
        let legacyId = "legacy-note-c"
        let legacyText = try PagedPreviewNotebook.companion.createValidated(
            documentId: legacyId, title: "Gamma Legacy", sessionNonce: "s-legacy",
            width: 595, height: 842, paper: .blank, budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: {}
        ).notebook!.captureRecovery().encode()
        let legacyURL = dir.appendingPathComponent(legacyId + ".ncp")
        let legacyBytes = Data(legacyText.utf8)
        try legacyBytes.write(to: legacyURL)

        let model = PreviewModel(directory: dir)
        model.refresh()
        try await eventually("initial catalog loaded") { model.notes.count == 3 }

        // Create nested folders via serial PreviewModel API.
        var createdRoot: LocalFolder?
        model.createFolder(name: "项目", parentId: nil, id: "proj") {
            if case .committed(let f) = $0 { createdRoot = f }
        }
        try await eventually("root folder created") { createdRoot != nil && !model.transferBusy }
        var createdChild: LocalFolder?
        model.createFolder(name: "2026", parentId: "proj", id: "y2026") {
            if case .committed(let f) = $0 { createdChild = f }
        }
        try await eventually("child folder created") { createdChild != nil && !model.transferBusy }
        try await eventually("folders refreshed") { model.folders.count == 2 }
        XCTAssertEqual(model.folderPath(for: "y2026"), "项目 / 2026")
        // moveTargetsForFolder("proj") excludes "proj" and descendant "y2026".
        XCTAssertTrue(model.moveTargetsForFolder("proj").isEmpty)

        // Move DB note-a and legacy .ncp note into y2026, favorite note-a.
        model.moveDocumentToFolder(noteId: "note-a", folderId: "y2026")
        try await eventually("note-a moved") { !model.transferBusy && model.notes.first(where: { $0.id == "note-a" })?.folderId == "y2026" }
        model.moveDocumentToFolder(noteId: legacyId, folderId: "y2026")
        try await eventually("legacy migrated and moved") { !model.transferBusy && model.notes.first(where: { $0.id == legacyId })?.folderId == "y2026" }
        // Legacy source file bytes remain untouched.
        XCTAssertEqual(try Data(contentsOf: legacyURL), legacyBytes)

        model.setFavorite(noteId: "note-a", favorite: true)
        try await eventually("note-a favorited") { !model.transferBusy && model.notes.first(where: { $0.id == "note-a" })?.favorite == true }

        // Filter: inFolder("y2026") + titleAsc sort.
        model.setLibrarySort(.titleAsc)
        model.setLibraryFolderFilter(.inFolder("y2026"))
        try await eventually("inFolder filtered") { model.notes.map(\.id) == ["note-a", legacyId] }

        // Filter: favoritesOnly inside y2026 -> only note-a.
        model.setLibraryFavoritesOnly(true)
        try await eventually("favorites in folder") { model.notes.map(\.id) == ["note-a"] }

        // Filter: rootOnly + favoritesOnly false -> only note-b.
        model.setLibraryFavoritesOnly(false)
        model.setLibraryFolderFilter(.rootOnly)
        try await eventually("rootOnly filtered") { model.notes.map(\.id) == ["note-b"] }

        // Active folder deletion falls back to .any.
        model.createFolder(name: "临时空目录", parentId: nil, id: "temp-empty")
        try await eventually("temp folder created") { model.folders.contains(where: { $0.id == "temp-empty" }) && !model.transferBusy }
        model.setLibraryFolderFilter(.inFolder("temp-empty"))
        try await eventually("entered temp folder") { model.notes.isEmpty }
        model.deleteEmptyFolder(id: "temp-empty")
        try await eventually("deleted active folder falls back to any") {
            model.libraryFolderFilter == .any && !model.folders.contains(where: { $0.id == "temp-empty" }) && model.notes.count == 3
        }

        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }

        // Fresh model reopens with all organization metadata intact.
        let fresh = PreviewModel(directory: dir)
        fresh.setLibrarySort(.titleAsc)
        try await eventually("fresh loaded") { fresh.notes.count == 3 && fresh.folders.count == 2 }
        XCTAssertEqual(fresh.notes.map(\.id), ["note-a", "note-b", legacyId])
        XCTAssertEqual(fresh.notes.first(where: { $0.id == "note-a" })?.folderId, "y2026")
        XCTAssertEqual(fresh.notes.first(where: { $0.id == "note-a" })?.favorite, true)
        XCTAssertEqual(fresh.notes.first(where: { $0.id == legacyId })?.folderId, "y2026")
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibraryOrgRetainsFolderAndFavoriteDuringUnsavedLedgerWrite() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }

        let store = try PreviewStore(dir)
        guard case .committed = try store.createFolder(id: "inbox", name: "收件箱", parentId: nil) else {
            return XCTFail("expected folder")
        }
        let docId = "retained-org-note"
        let body = Data(try PagedPreviewNotebook.companion.createValidated(
            documentId: docId, title: "原稿", sessionNonce: "s1",
            width: 595, height: 842, paper: .blank, budget: try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8*1024*1024, journalEntries: 128, journalBytes: 8*1024*1024, identityBytes: 2*1024*1024, historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024), ownerCheck: {}
        ).notebook!.captureRecovery().encode().utf8)
        try store.save(docId, title: "原稿", body: body, folderId: "inbox")
        guard case .committed = try store.setFavorite(id: docId, favorite: true) else {
            return XCTFail("expected favorite")
        }

        let model = PreviewModel(directory: dir)
        // First refresh caches folderId/favorite metadata.
        model.setLibraryFolderFilter(.inFolder("inbox"))
        model.setLibraryFavoritesOnly(true)
        try await eventually("cached inbox favorite") {
            model.notes.count == 1 && model.notes[0].id == docId && model.notes[0].favorite && model.notes[0].folderId == "inbox"
        }

        // Trigger a deterministic SQLite write failure so the note stays in ledger.states() while refreshing.
        model.open(docId)
        try await eventually("opened note") { model.current != nil }
        try store.db.exec("CREATE TRIGGER fail_doc_update BEFORE UPDATE ON document BEGIN SELECT RAISE(ABORT, 'injected'); END;")
        defer { try? store.db.exec("DROP TRIGGER IF EXISTS fail_doc_update;") }
        model.applyEdit(PreviewEditRename(title: "未落盘新标题"))
        try await eventually("write failed and retained in ledger") { model.ownerRetirementStatus.retryRequired == 1 }

        // Refresh while filtered to inbox + favoritesOnly: retained overlay must keep folderId & favorite and remain visible!
        model.refresh()
        try await eventually("retained overlay visible in folder + favorites") {
            model.notes.contains(where: { $0.id == docId && $0.title == "未落盘新标题（未保存）" && $0.folderId == "inbox" && $0.favorite })
        }

        try store.db.exec("DROP TRIGGER IF EXISTS fail_doc_update;")
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("retried write drained") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    func testLibrarySearchMatchingWildcardsUnicodeLengthAndTrashIsolation() throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        func encodedBody(id: String, title: String) throws -> Data {
            Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s-\(id)",
                width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
        }
        func saveNote(id: String, title: String, folderId: String? = nil) throws {
            try store.save(id, title: title, body: try encodedBody(id: id, title: title), folderId: folderId)
        }

        // Pure folding rules: ASCII case-insensitive, non-ASCII Unicode scalars untouched.
        XCTAssertEqual(PreviewStore.foldAsciiLowercase("AbC 中文 ÉCOLE 50%_"), "abc 中文 École 50%_")
        XCTAssertNil(PreviewStore.normalizedSearchNeedle("   \t\n  "))
        XCTAssertEqual(PreviewStore.normalizedSearchNeedle("  A  B  "), "a  b")

        guard case .committed = try store.createFolder(id: "f1", name: "数学", parentId: nil) else {
            return XCTFail("expected folder f1")
        }
        try saveNote(id: "note-1", title: "2026 Math 笔记", folderId: "f1")
        try saveNote(id: "note-2", title: "math 草稿")
        try saveNote(id: "note-3", title: "Math 回收站", folderId: "f1")
        try saveNote(id: "note-4", title: "Café 50%_Notes")
        try saveNote(id: "note-5", title: "ÉCOLE α β")
        try saveNote(id: "note-6", title: "école αβ")

        // Trash note-3.
        let note3Summary = try XCTUnwrap(try store.catalog().first(where: { $0.id == "note-3" }))
        try store.perform(.trash, note: note3Summary)

        // Legacy unmigrated .ncp matching "Math", plus a legacy .ncp whose ID is already trashed in SQLite.
        let legacyActiveId = "legacy-math-active"
        try encodedBody(id: legacyActiveId, title: "Math 旧版笔记")
            .write(to: dir.appendingPathComponent(legacyActiveId + ".ncp"))
        let legacyTrashedId = "legacy-math-trashed"
        try saveNote(id: legacyTrashedId, title: "Math 已删旧稿")
        let legacyTrashedSummary = try XCTUnwrap(try store.catalog().first(where: { $0.id == legacyTrashedId }))
        try store.perform(.trash, note: legacyTrashedSummary)
        try encodedBody(id: legacyTrashedId, title: "Math 已删旧稿")
            .write(to: dir.appendingPathComponent(legacyTrashedId + ".ncp"))

        // ASCII case-insensitive + trimmed search excludes trashed DB note AND legacy file for trashed DB ID.
        let mathHits = try store.catalog(sort: .titleAsc, query: "  mAtH  ")
        XCTAssertEqual(mathHits.map(\.id), ["note-1", legacyActiveId, "note-2"])
        XCTAssertTrue(mathHits.allSatisfy { !$0.trashed })

        // Chinese substring matches active + unmigrated legacy only.
        XCTAssertEqual(try store.catalog(sort: .titleAsc, query: "笔记").map(\.id), ["note-1", legacyActiveId])

        // SQL LIKE wildcards '%' and '_' match literally.
        XCTAssertEqual(try store.catalog(query: "50%_").map(\.id), ["note-4"])
        XCTAssertTrue(try store.catalog(query: "%").map(\.id) == ["note-4"])
        XCTAssertTrue(try store.catalog(query: "_").map(\.id) == ["note-4"])

        // Non-ASCII case remains exact (no locale folding); interior spaces are preserved.
        XCTAssertEqual(try store.catalog(query: "école").map(\.id), ["note-6"])
        XCTAssertEqual(try store.catalog(query: "ÉCOLE").map(\.id), ["note-5"])
        XCTAssertEqual(try store.catalog(query: "α β").map(\.id), ["note-5"])
        XCTAssertEqual(try store.catalog(query: "αβ").map(\.id), ["note-6"])

        // Whitespace-only query behaves like empty query and keeps trashed rows visible.
        let blankRows = try store.catalog(query: "   \t\n  ")
        XCTAssertTrue(blankRows.contains(where: { $0.id == "note-3" && $0.trashed }))
        XCTAssertTrue(blankRows.contains(where: { $0.id == legacyTrashedId && $0.trashed }))

        // UTF-16 length boundary: 120 accepted (ASCII & 60 emoji), 121+ rejected BEFORE trimming.
        XCTAssertTrue(try store.catalog(query: String(repeating: "a", count: 120)).isEmpty)
        XCTAssertTrue(try store.catalog(query: String(repeating: "😀", count: 60)).isEmpty)
        XCTAssertThrowsError(try store.catalog(query: String(repeating: "a", count: 121))) { error in
            XCTAssertEqual(error as? CatalogQueryRefusal, .invalidQuery)
        }
        XCTAssertThrowsError(try store.catalog(query: String(repeating: " ", count: 121))) { error in
            XCTAssertEqual(error as? CatalogQueryRefusal, .invalidQuery)
        }
        XCTAssertThrowsError(try store.catalog(query: String(repeating: "😀", count: 61))) { error in
            XCTAssertEqual(error as? CatalogQueryRefusal, .invalidQuery)
        }

        // Narrow/zero-hit search query must never mask disk row capacity refusal.
        let capDir = directory()
        defer { try? FileManager.default.removeItem(at: capDir) }
        let capStore = try PreviewStore(capDir)
        let dummyDescriptor = Data(repeating: 0, count: 48)
        let maxRows = Int(PreviewCatalogBudget.shared.maxDiskRows)
        try capStore.db.inImmediateTransaction {
            for index in 0...maxRows {
                _ = try capStore.db.executeUpdate(
                    """
                    INSERT INTO document(id,workspace_id,folder_id,kind,title,revision,format_version,head_descriptor,manifest_digest,origin,created_at,modified_at)
                    VALUES(?,'local',NULL,'paged',?,0,1,?,?,?,?,?)
                    """,
                    args: [
                        .text("doc-\(index)"),
                        .text("Note \(index)"),
                        .blob(dummyDescriptor),
                        .text(UnifiedStorageSchemaV1.emptySha256Hex),
                        .text("app"),
                        .integer(1),
                        .integer(Int64(index))
                    ]
                )
            }
        }
        XCTAssertThrowsError(try capStore.catalog(query: "no-match-anywhere")) { error in
            XCTAssertTrue(error is CatalogCapacityRefusal)
        }
    }

    @MainActor func testLibrarySearchCombinesWithFolderFavoritesSortAndClearsCleanly() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        func saveNote(id: String, title: String, folderId: String? = nil, favorite: Bool = false) throws {
            let body = Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s-\(id)",
                width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
            try store.save(id, title: title, body: body, folderId: folderId)
            if favorite {
                guard case .committed = try store.setFavorite(id: id, favorite: true) else {
                    throw CocoaError(.fileWriteUnknown)
                }
            }
        }
        guard case .committed = try store.createFolder(id: "proj", name: "项目", parentId: nil),
              case .committed = try store.createFolder(id: "empty", name: "空目录", parentId: "proj") else {
            return XCTFail("expected folders")
        }
        try saveNote(id: "b-plan", title: "Plan Alpha", folderId: "proj", favorite: true)
        try saveNote(id: "a-plan", title: "Plan Alpha", folderId: "proj", favorite: true)
        try saveNote(id: "c-plan", title: "Plan Beta", folderId: "proj", favorite: false)
        try saveNote(id: "d-root", title: "Plan Root", folderId: nil, favorite: true)
        try saveNote(id: "e-trash", title: "Plan Trash", folderId: "proj", favorite: true)
        let trashed = try XCTUnwrap(try store.catalog().first(where: { $0.id == "e-trash" }))
        try store.perform(.trash, note: trashed)

        let model = PreviewModel(directory: dir)
        model.setLibrarySort(.titleAsc)
        model.setLibraryFolderFilter(.inFolder("proj"))
        model.setLibraryFavoritesOnly(true)
        model.setLibrarySearchQuery("  pLaN  ")
        try await eventually("combined search matches proj favorites sorted with id tie-break") {
            model.notes.map(\.id) == ["a-plan", "b-plan"] && model.isSearchActive && !model.searchError
        }

        // Non-matching query displays search-specific empty message.
        model.setLibrarySearchQuery("不存在关键词")
        try await eventually("no matching search hits") {
            model.notes.isEmpty && model.emptyLibraryMessage == "没有匹配标题的笔记。"
        }

        // Deleting active empty child folder falls back to parent while preserving search query.
        model.setLibrarySearchQuery("plan")
        model.setLibraryFolderFilter(.inFolder("empty"))
        try await eventually("entered empty child folder") {
            model.notes.isEmpty && model.libraryFolderFilter == .inFolder("empty")
        }
        model.deleteEmptyFolder(id: "empty")
        try await eventually("deleted child folder falls back to parent keeping search") {
            model.libraryFolderFilter == .inFolder("proj") && model.librarySearchQuery == "plan" &&
                model.notes.map(\.id) == ["a-plan", "b-plan"]
        }

        // resetLibraryFilters() clears folder/favorites while keeping search query and sort.
        model.resetLibraryFilters()
        try await eventually("reset filters keeps search and sort") {
            model.libraryFolderFilter == .any && !model.libraryFavoritesOnly &&
                model.librarySearchQuery == "plan" && model.notes.map(\.id) == ["a-plan", "b-plan", "c-plan", "d-root"]
        }

        // clearLibrarySearch() restores trashed note while keeping folder/favorites/sort.
        model.setLibraryFolderFilter(.rootOnly)
        try await eventually("rootOnly with search") { model.notes.map(\.id) == ["d-root"] }
        model.clearLibrarySearch()
        try await eventually("clear search restores trash and keeps rootOnly") {
            !model.isSearchActive && model.libraryFolderFilter == .rootOnly &&
                model.notes.contains(where: { $0.id == "d-root" && !$0.trashed }) &&
                model.notes.contains(where: { $0.id == "e-trash" && $0.trashed })
        }

        // resetLibraryFiltersAndSearch() clears folder/favorites/search while preserving sort.
        model.setLibraryFavoritesOnly(true)
        model.setLibrarySearchQuery("root")
        try await eventually("filtered before full reset") { model.notes.map(\.id) == ["d-root"] }
        model.resetLibraryFiltersAndSearch()
        try await eventually("full reset keeps sort and shows all notes including trash") {
            model.libraryFolderFilter == .any && !model.libraryFavoritesOnly &&
                model.librarySearchQuery.isEmpty && model.librarySort == .titleAsc &&
                model.notes.count == 5
        }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibrarySearchInvalidQueryAndStaleEpochGuard() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        for (id, title) in [("alpha", "Alpha Note"), ("beta", "Beta Note")] {
            let body = Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s-\(id)",
                width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
            try store.save(id, title: title, body: body)
        }
        let model = PreviewModel(directory: dir)
        try await eventually("initial load") { model.notes.count == 2 }

        // Fire valid query "Alpha" then immediately supersede with invalid >120 UTF-16 query.
        // The stale "Alpha" completion must not overwrite searchError or empty notes.
        model.setLibrarySearchQuery("Alpha")
        model.setLibrarySearchQuery(String(repeating: " ", count: 121))
        XCTAssertTrue(model.searchError)
        XCTAssertFalse(model.catalogError)
        XCTAssertTrue(model.notes.isEmpty)
        XCTAssertEqual(model.status, PreviewStore.invalidSearchQueryMessage)
        XCTAssertEqual(model.emptyLibraryMessage, "搜索词无效或过长，请缩短至 120 个字符以内。")

        // Wait a turn so the queued "Alpha" worker job finishes and is dropped by libraryFilterEpoch.
        try await Task.sleep(nanoseconds: 150_000_000)
        XCTAssertTrue(model.searchError)
        XCTAssertTrue(model.notes.isEmpty)
        XCTAssertEqual(model.status, PreviewStore.invalidSearchQueryMessage)

        // Overlong emoji query (61 emoji = 122 UTF-16 units) also rejected.
        model.setLibrarySearchQuery(String(repeating: "😀", count: 61))
        XCTAssertTrue(model.searchError)
        XCTAssertTrue(model.notes.isEmpty)

        // Valid query clears searchError; rapid "Alpha" -> "Beta" converges on "Beta" only.
        model.setLibrarySearchQuery("Alpha")
        model.setLibrarySearchQuery("Beta")
        try await eventually("converges on latest Beta query") {
            !model.searchError && model.notes.map(\.id) == ["beta"]
        }
        model.clearLibrarySearch()
        try await eventually("clear restores both notes") { model.notes.count == 2 && !model.searchError }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibrarySearchRetainedLedgerUsesCanonicalTitleAndSuppressesStaleDiskRow() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        guard case .committed = try store.createFolder(id: "inbox", name: "收件箱", parentId: nil) else {
            return XCTFail("expected folder")
        }
        let docId = "retained-search-note"
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        let body = Data(try PagedPreviewNotebook.companion.createValidated(
            documentId: docId, title: "原稿", sessionNonce: "s1",
            width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
        ).notebook!.captureRecovery().encode().utf8)
        try store.save(docId, title: "原稿", body: body, folderId: "inbox")
        guard case .committed = try store.setFavorite(id: docId, favorite: true) else {
            return XCTFail("expected favorite")
        }

        let model = PreviewModel(directory: dir)
        model.setLibraryFolderFilter(.inFolder("inbox"))
        model.setLibraryFavoritesOnly(true)
        try await eventually("cached metadata") {
            model.notes.count == 1 && model.notes[0].folderId == "inbox" && model.notes[0].favorite
        }

        model.open(docId)
        try await eventually("opened note") { model.current != nil }
        try store.db.exec("CREATE TRIGGER fail_search_doc_update BEFORE UPDATE ON document BEGIN SELECT RAISE(ABORT, 'injected'); END;")
        defer { try? store.db.exec("DROP TRIGGER IF EXISTS fail_search_doc_update;") }
        model.applyEdit(PreviewEditRename(title: "会议纪要"))
        try await eventually("rename retained in ledger") { model.ownerRetirementStatus.retryRequired == 1 }

        // Searching canonical new title finds the retained row with preserved folder & favorite.
        model.setLibrarySearchQuery("会议")
        try await eventually("finds retained canonical title") {
            model.notes.contains(where: {
                $0.id == docId && $0.title == "会议纪要（未保存）" && $0.folderId == "inbox" && $0.favorite
            })
        }

        // Searching the display-only suffix "未保存" must return empty.
        model.setLibrarySearchQuery("未保存")
        try await eventually("display suffix is not searchable") { model.notes.isEmpty }

        // Searching the stale on-disk title "原稿" must NOT leak the superseded disk row.
        model.setLibrarySearchQuery("原稿")
        try await eventually("stale disk title suppressed by retained ledger") { model.notes.isEmpty }

        try store.db.exec("DROP TRIGGER IF EXISTS fail_search_doc_update;")
        XCTAssertTrue(model.retryRetainedWrites())
        try await eventually("retried write drained") { model.ownerRetirementStatus.pendingWrites == 0 }
        model.setLibrarySearchQuery("会议")
        try await eventually("persisted title searchable after drain") {
            model.notes.count == 1 && model.notes[0].id == docId && model.notes[0].title == "会议纪要"
        }
        model.close()
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    func testLibraryFolderTreeTrashRestoreFallbackDepthLimitAndGroupedNoteGuard() throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        func saveNote(id: String, title: String, folderId: String? = nil, favorite: Bool = false) throws {
            let body = Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s-\(id)",
                width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
            try store.save(id, title: title, body: body, folderId: folderId)
            if favorite {
                guard case .committed = try store.setFavorite(id: id, favorite: true) else {
                    throw CocoaError(.fileWriteUnknown)
                }
            }
        }
        guard case .committed = try store.createFolder(id: "p1", name: "父目录", parentId: nil),
              case .committed = try store.createFolder(id: "a1", name: "项目", parentId: "p1"),
              case .committed = try store.createFolder(id: "a2", name: "子项", parentId: "a1"),
              case .committed = try store.createFolder(id: "a3", name: "深层", parentId: "a2"),
              case .committed = try store.createFolder(id: "e1", name: "空树", parentId: nil) else {
            return XCTFail("expected seed folders")
        }
        try saveNote(id: "doc-a2", title: "A2 笔记", folderId: "a2", favorite: true)
        try saveNote(id: "doc-a3", title: "A3 笔记", folderId: "a3")
        try saveNote(id: "doc-solo", title: "单独回收", folderId: "a2")
        try saveNote(id: "doc-out", title: "无关笔记", folderId: "p1")

        let soloNote = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-solo" }))
        try store.perform(.trash, note: soloNote)

        // Rollback preserves everything active.
        enum Boom: Error { case fail }
        XCTAssertThrowsError(try store.trashFolderTree(id: "a1", beforeCommit: { throw Boom.fail }))
        XCTAssertEqual(try store.listFolders().count, 5)
        XCTAssertTrue(try store.listTrashedFolderGroups().isEmpty)

        // Trash non-empty tree a1 and empty tree e1 -> distinct timestamps.
        guard case .trashed(let g1) = try store.trashFolderTree(id: "a1"),
              case .trashed(let g2) = try store.trashFolderTree(id: "e1") else {
            return XCTFail("expected trashed groups")
        }
        XCTAssertEqual(g1.folders.map(\.id), ["a1", "a2", "a3"])
        XCTAssertEqual(g1.documentIds, ["doc-a2", "doc-a3"])
        XCTAssertTrue(g2.documentIds.isEmpty)
        XCTAssertGreaterThan(g2.deletedAt, g1.deletedAt)

        // Grouped note single restore throws .groupedNote; child folder restore returns .notGroupRoot.
        let groupedNote = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-a2" && $0.trashed }))
        XCTAssertThrowsError(try store.perform(.recover, note: groupedNote)) { error in
            XCTAssertEqual(error as? LocalTrashActionFailure, .groupedNote)
        }
        XCTAssertEqual(try store.restoreFolderTree(rootFolderId: "a2"), .rejected(.notGroupRoot))

        // Earlier individually trashed note can restore and detaches to root.
        let soloTrashed = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-solo" && $0.trashed }))
        try store.perform(.recover, note: soloTrashed)
        let soloActive = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-solo" && !$0.trashed }))
        XCTAssertNil(soloActive.folderId)

        // Moving p1 to depth 4 makes restoring a1 exceed depth 5 -> rejected with .depthLimit.
        guard case .committed = try store.createFolder(id: "d1", name: "D1", parentId: nil),
              case .committed = try store.createFolder(id: "d2", name: "D2", parentId: "d1"),
              case .committed = try store.createFolder(id: "d3", name: "D3", parentId: "d2"),
              case .committed = try store.moveFolder(id: "p1", parentId: "d3") else {
            return XCTFail("expected deep chain")
        }
        XCTAssertEqual(try store.restoreFolderTree(rootFolderId: "a1"), .rejected(.depthLimit))

        // Trashing p1 causes a1 restore to fall back to root with depths 1..3.
        guard case .trashed = try store.trashFolderTree(id: "p1") else { return XCTFail("expected p1 trashed") }
        guard case .restored(let rootFolder, let folderIds, let docIds, let fellBack) = try store.restoreFolderTree(rootFolderId: "a1") else {
            return XCTFail("expected a1 restored")
        }
        XCTAssertTrue(fellBack)
        XCTAssertNil(rootFolder.parentId)
        XCTAssertEqual(rootFolder.depth, 1)
        XCTAssertEqual(folderIds, ["a1", "a2", "a3"])
        XCTAssertEqual(docIds, ["doc-a2", "doc-a3"])
        let restoredNote = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-a2" && !$0.trashed }))
        XCTAssertEqual(restoredNote.folderId, "a2")
        XCTAssertTrue(restoredNote.favorite)

        // Corrupt active folder graph fails closed.
        _ = try store.db.executeUpdate("UPDATE folder SET depth = 5 WHERE id = 'a1'")
        XCTAssertEqual(try store.trashFolderTree(id: "a1"), .rejected(.corruptGraph))
        XCTAssertEqual(try store.restoreFolderTree(rootFolderId: "p1"), .rejected(.corruptGraph))
    }

    @MainActor func testLibraryFolderTreeTrashAndRestoreThroughPreviewModelAndSearchIsolation() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        guard case .committed = try store.createFolder(id: "work", name: "工作", parentId: nil),
              case .committed = try store.createFolder(id: "sub", name: "周报", parentId: "work") else {
            return XCTFail("expected folders")
        }
        let body = Data(try PagedPreviewNotebook.companion.createValidated(
            documentId: "doc-weekly", title: "本周总结", sessionNonce: "s1",
            width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
        ).notebook!.captureRecovery().encode().utf8)
        try store.save("doc-weekly", title: "本周总结", body: body, folderId: "sub")
        guard case .committed = try store.setFavorite(id: "doc-weekly", favorite: true) else {
            return XCTFail("expected favorite")
        }

        let model = PreviewModel(directory: dir)
        model.setLibraryFolderFilter(.inFolder("sub"))
        try await eventually("loaded sub folder") { model.notes.map(\.id) == ["doc-weekly"] }

        // Trash "work" tree while viewing child "sub" -> active filter falls back to .any, trashedFolderGroups populated.
        model.trashFolderTree(id: "work")
        try await eventually("work tree trashed") {
            !model.transferBusy && model.libraryFolderFilter == .any &&
                model.folders.isEmpty && model.trashedFolderGroups.count == 1 &&
                model.trashedFolderGroups[0].rootFolder.id == "work" &&
                model.trashedFolderGroups[0].documentIds == ["doc-weekly"]
        }

        // Single-note recovery of grouped note is blocked with clear message.
        let grouped = try XCTUnwrap(model.notes.first(where: { $0.id == "doc-weekly" && $0.trashed }))
        model.changeLibrary(.recover, grouped)
        try await eventually("grouped note recover refused") {
            !model.transferBusy && model.status == LocalLibraryOrgFailure.groupedNote.message
        }

        // Active search hides both trashed notes and trashedFolderGroups; clearing search restores them.
        model.setLibrarySearchQuery("总结")
        try await eventually("search hides trash groups") {
            model.notes.isEmpty && model.trashedFolderGroups.isEmpty
        }
        model.clearLibrarySearch()
        try await eventually("clear search restores trash groups") {
            model.trashedFolderGroups.count == 1 && model.notes.contains(where: { $0.id == "doc-weekly" && $0.trashed })
        }

        // Whole-tree restore brings back folders & note with folderId & favorite intact.
        model.restoreFolderTree(rootFolderId: "work")
        try await eventually("work tree restored") {
            !model.transferBusy && model.trashedFolderGroups.isEmpty &&
                model.folders.count == 2 &&
                model.notes.contains(where: { $0.id == "doc-weekly" && !$0.trashed && $0.folderId == "sub" && $0.favorite })
        }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }

        // Fresh model sees persisted restored folders & note.
        let fresh = PreviewModel(directory: dir)
        try await eventually("fresh reopened") {
            fresh.folders.count == 2 && fresh.trashedFolderGroups.isEmpty &&
                fresh.notes.contains(where: { $0.id == "doc-weekly" && $0.folderId == "sub" && $0.favorite })
        }
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibrarySearchFolderHitsOrderingScopeAndNavigation() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )
        guard case .committed = try store.createFolder(id: "f-b", name: "Math 课程", parentId: nil),
              case .committed = try store.createFolder(id: "f-a", name: "Math 课程", parentId: nil),
              case .committed = try store.createFolder(id: "f-sub", name: "math 习题", parentId: "f-a"),
              case .committed = try store.createFolder(id: "f-trashed", name: "Math 已回收", parentId: nil) else {
            return XCTFail("expected folders")
        }
        guard case .trashed = try store.trashFolderTree(id: "f-trashed") else {
            return XCTFail("expected trashed folder")
        }
        let body = Data(try PagedPreviewNotebook.companion.createValidated(
            documentId: "doc-inside-sub", title: "无关标题", sessionNonce: "s1",
            width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
        ).notebook!.captureRecovery().encode().utf8)
        try store.save("doc-inside-sub", title: "无关标题", body: body, folderId: "f-sub")

        let model = PreviewModel(directory: dir)
        try await eventually("loaded folders") { model.folders.count == 3 }

        // ASCII case-insensitive search hits active folders ordered by (name ASC, id ASC), excludes trashed folder.
        model.setLibrarySearchQuery("  mAtH  ")
        try await eventually("folder search hits") {
            model.matchingSearchFolders.map(\.id) == ["f-a", "f-b", "f-sub"] && model.notes.isEmpty
        }
        XCTAssertEqual(model.emptyLibraryMessage, "没有匹配标题的笔记（已命中 3 个目录）。")

        // Inside f-a: only descendant f-sub matches (excludes f-a itself and sibling f-b).
        model.setLibraryFolderFilter(.inFolder("f-a"))
        try await eventually("scoped descendant folder hit") {
            model.matchingSearchFolders.map(\.id) == ["f-sub"]
        }

        // rootOnly or favoritesOnly hides folder hits.
        model.setLibraryFolderFilter(.rootOnly)
        XCTAssertTrue(model.matchingSearchFolders.isEmpty)
        model.setLibraryFolderFilter(.any)
        model.setLibraryFavoritesOnly(true)
        XCTAssertTrue(model.matchingSearchFolders.isEmpty)
        model.setLibraryFavoritesOnly(false)

        // Clicking a folder hit opens that folder and clears search so its child notes become visible (without auto-expanding other folders).
        XCTAssertTrue(model.openSearchFolderHit("f-sub"))
        try await eventually("opened matched folder") {
            model.libraryFolderFilter == .inFolder("f-sub") &&
                model.librarySearchQuery.isEmpty &&
                model.notes.map(\.id) == ["doc-inside-sub"]
        }

        // Stale/trashed folder hit navigation returns false without changing filter.
        XCTAssertFalse(model.openSearchFolderHit("f-trashed"))
        XCTAssertEqual(model.libraryFolderFilter, .inFolder("f-sub"))

        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibraryViewModePreferencePersistsAndFallsBackOnInvalidRawValue() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let suiteName = "notecore-view-mode-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        // Default is .list.
        let m1 = PreviewModel(directory: dir, viewModeDefaults: defaults)
        XCTAssertEqual(m1.libraryViewMode, .list)
        m1.toggleLibraryViewMode()
        XCTAssertEqual(m1.libraryViewMode, .grid)
        XCTAssertEqual(m1.beginOwnerRetirement(), .started)
        try await eventually("m1 retired") { m1.ownerRetirementStatus.phase == .retired }

        // Fresh model restores .grid.
        let m2 = PreviewModel(directory: dir, viewModeDefaults: defaults)
        XCTAssertEqual(m2.libraryViewMode, .grid)
        m2.setLibraryViewMode(.list)
        XCTAssertEqual(m2.libraryViewMode, .list)
        XCTAssertEqual(m2.beginOwnerRetirement(), .started)
        try await eventually("m2 retired") { m2.ownerRetirementStatus.phase == .retired }

        // Corrupt/unknown preference value falls back safely to .list.
        defaults.set("corrupt_mode", forKey: "notecore-preview-library.view-mode-v1")
        let m3 = PreviewModel(directory: dir, viewModeDefaults: defaults)
        XCTAssertEqual(m3.libraryViewMode, .list)
        XCTAssertEqual(m3.beginOwnerRetirement(), .started)
        try await eventually("m3 retired") { m3.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testLibraryManualTrashPurgeInspectDriftPinProtectionAndConfirm() async throws {
        let dir = directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try PreviewStore(dir)
        let budget = try DocumentBudget(
            maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 128, journalBytes: 8 * 1024 * 1024, identityBytes: 2 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024
        )

        // Empty trash rejects purge.
        let emptySnap = try store.inspectTrashPurge()
        XCTAssertTrue(emptySnap.isEmpty)
        XCTAssertEqual(try store.purgeTrash(expectedSnapshotToken: emptySnap.snapshotToken), .rejected(.emptyTrash))
        XCTAssertEqual(try store.purgeTrash(expectedSnapshotToken: "bad-token"), .rejected(.invalidId))

        // Active note + empty trashed folder group + nested trashed folder tree with note + standalone trashed note.
        func encodeBody(_ id: String, _ title: String) throws -> Data {
            Data(try PagedPreviewNotebook.companion.createValidated(
                documentId: id, title: title, sessionNonce: "s1",
                width: 595, height: 842, paper: .blank, budget: budget, ownerCheck: {}
            ).notebook!.captureRecovery().encode().utf8)
        }
        try store.save("doc-keep", title: "保留笔记", body: try encodeBody("doc-keep", "保留笔记"))
        guard case .committed = try store.createFolder(id: "f-empty", name: "空目录组") else {
            return XCTFail("create f-empty failed")
        }
        guard case .trashed = try store.trashFolderTree(id: "f-empty") else {
            return XCTFail("trash f-empty failed")
        }
        let onlyEmptyGroup = try store.inspectTrashPurge()
        XCTAssertFalse(onlyEmptyGroup.isEmpty)
        XCTAssertEqual(onlyEmptyGroup.folderCount, 1)
        XCTAssertEqual(onlyEmptyGroup.emptyFolderGroupCount, 1)
        XCTAssertEqual(onlyEmptyGroup.documentCount, 0)

        guard case .committed = try store.createFolder(id: "f-root", name: "项目") else {
            return XCTFail("create f-root failed")
        }
        guard case .committed = try store.createFolder(id: "f-child", name: "子目录", parentId: "f-root") else {
            return XCTFail("create f-child failed")
        }
        try store.save("doc-grouped", title: "组内笔记", body: try encodeBody("doc-grouped", "组内笔记"), folderId: "f-child")
        guard case .trashed = try store.trashFolderTree(id: "f-root") else {
            return XCTFail("trash f-root failed")
        }

        try store.save("doc-solo", title: "独立笔记v0", body: try encodeBody("doc-solo", "独立笔记v0"))
        try store.save("doc-solo", title: "独立笔记v1", body: try encodeBody("doc-solo", "独立笔记v1"))
        let soloRow = try XCTUnwrap(try store.catalog().first(where: { $0.id == "doc-solo" }))
        try store.perform(.trash, note: soloRow)

        // Drift check: old token from onlyEmptyGroup is rejected with zero rows deleted.
        XCTAssertEqual(try store.purgeTrash(expectedSnapshotToken: onlyEmptyGroup.snapshotToken), .rejected(.staleSnapshot))

        // Insert a trashed PDF with resource + active reader_pin to verify fail-closed protection.
        let db = try UnifiedSqliteDatabase(url: dir.appendingPathComponent("notecore.sqlite"))
        let pdfSha = UnifiedSqliteDatabase.sha256Hex(Data("pdf-bytes".utf8))
        let desc = Data(repeating: 0, count: 48)
        let emptySha = UnifiedSqliteDatabase.sha256Hex(Data())
        _ = try db.executeUpdate(
            "INSERT INTO resource VALUES('local', ?, 9, 'application/pdf', 'promoted', 100, 100)",
            args: [UnifiedSqlValue.text(pdfSha)]
        )
        _ = try db.executeUpdate(
            "INSERT INTO document VALUES('doc-pdf', 'local', NULL, 'pdf', '回收PDF', 0, 1, ?, ?, 'pdf_import', 100, 100, 999999, 0)",
            args: [UnifiedSqlValue.blob(desc), UnifiedSqlValue.text(emptySha)]
        )
        _ = try db.executeUpdate(
            "INSERT INTO resource_manifest VALUES('doc-pdf', 0, 0, 'local', ?, 9, 'pdf_source')",
            args: [UnifiedSqlValue.text(pdfSha)]
        )
        _ = try db.executeUpdate(
            "INSERT INTO reader_pin VALUES('pin-1', 'local', ?, 'pdf_renderer', 'viewer', 'dom', NULL, 100)",
            args: [UnifiedSqlValue.text(pdfSha)]
        )

        let pinnedSnap = try store.inspectTrashPurge()
        XCTAssertEqual(pinnedSnap.folderCount, 3)
        XCTAssertEqual(pinnedSnap.folderGroupCount, 2)
        XCTAssertEqual(pinnedSnap.emptyFolderGroupCount, 1)
        XCTAssertEqual(pinnedSnap.pagedNoteCount, 2)
        XCTAssertEqual(pinnedSnap.pdfDocumentCount, 1)
        XCTAssertEqual(try store.purgeTrash(expectedSnapshotToken: pinnedSnap.snapshotToken), .rejected(.blockedByActiveReader))

        // Release pin and test PreviewModel two-step inspect -> impact message -> purge.
        _ = try db.executeUpdate("DELETE FROM reader_pin WHERE pin_id='pin-1'", args: [])

        let model = PreviewModel(directory: dir)
        try await eventually("loaded trash groups") { model.trashedFolderGroups.count == 2 }

        var inspected: LocalTrashPurgeSnapshot?
        var inspectDone = false
        model.inspectTrashPurge { snap in inspected = snap; inspectDone = true }
        try await eventually("inspect done") { inspectDone }
        let snap = try XCTUnwrap(inspected)
        let msg = model.trashPurgeImpactMessage(for: snap)
        XCTAssertTrue(msg.contains("3 个（2 个回收目录组，含 1 个空目录组）"), msg)
        XCTAssertTrue(msg.contains("3 份（手写笔记 2 份、PDF 1 份）"), msg)
        XCTAssertTrue(msg.contains("永久清空后无法从回收站恢复"), msg)

        var purgeOutcome: LocalTrashPurgeResult?
        var purgeDone = false
        model.purgeTrash(expectedSnapshotToken: snap.snapshotToken) { res in purgeOutcome = res; purgeDone = true }
        try await eventually("purge done") { purgeDone }
        guard case .purged(_, let folderIds, let docIds, 2, 2, 1) = purgeOutcome else {
            return XCTFail("expected purged outcome, got \(String(describing: purgeOutcome))")
        }
        XCTAssertEqual(folderIds, ["f-child", "f-empty", "f-root"])
        XCTAssertEqual(docIds, ["doc-grouped", "doc-pdf", "doc-solo"])

        try await eventually("trash refreshed empty") {
            model.trashedFolderGroups.isEmpty && model.notes.map(\.id) == ["doc-keep"]
        }

        // Resource row and app backup remain preserved.
        var resCount: Int64 = 0
        try db.query("SELECT COUNT(*) FROM resource WHERE workspace_id='local' AND sha256=? AND state='promoted'", [UnifiedSqlValue.text(pdfSha)]) { row in
            resCount = sqlite3_column_int64(row, 0)
        }
        XCTAssertEqual(resCount, 1)
        var backupCount: Int64 = 0
        try db.query("SELECT COUNT(*) FROM document_backup WHERE workspace_id='local' AND document_id='doc-solo'", []) { row in
            backupCount = sqlite3_column_int64(row, 0)
        }
        XCTAssertEqual(backupCount, 1)

        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("model retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testMixedMediaAppTargetTypesAndSharedExportsCompiledFromApp() throws {
        // Prove both types are compiled in the ordinary NoteCorePreview app target, not test doubles.
        XCTAssertEqual(String(reflecting: TextBoxOverlayView.self), "NoteCorePreview.TextBoxOverlayView")
        XCTAssertEqual(String(reflecting: ImageResourceStore.self), "NoteCorePreview.ImageResourceStore")
        let appBundle = Bundle.main
        let testBundle = Bundle(for: PagedHostTests.self)
        XCTAssertEqual(appBundle.bundleIdentifier, "dev.notecore.preview")
        XCTAssertEqual(Bundle(for: TextBoxOverlayView.self), appBundle)
        XCTAssertEqual(Bundle(for: ImageResourceStore.self), appBundle)
        XCTAssertNotEqual(Bundle(for: TextBoxOverlayView.self), testBundle)
        XCTAssertNotEqual(Bundle(for: ImageResourceStore.self), testBundle)

        // Verify real TextBoxOverlayView compilation, font substitution notice, and commit callback.
        let overlay = TextBoxOverlayView(frame: CGRect(x: 0, y: 0, width: 320, height: 140))
        XCTAssertTrue(overlay.isHidden)
        XCTAssertFalse(overlay.isOpen)
        let defaultFont = TextBoxOverlayView.resolveFont(requested: nil, size: 18, bold: false)
        XCTAssertFalse(defaultFont.substituted)
        XCTAssertNil(defaultFont.notice)
        let missingFont = TextBoxOverlayView.resolveFont(requested: "NoteCoreMissingFont_T01", size: 20, bold: true)
        XCTAssertTrue(missingFont.substituted)
        XCTAssertTrue(missingFont.notice?.contains("NoteCoreMissingFont_T01") == true)

        var committed: (String, String, Double, Bool, Bool)?
        overlay.onCommit = { id, text, style, confirmed in
            committed = (id, text, style.sizePoints, style.bold, confirmed)
            return true
        }
        overlay.openFor(
            id: "tb-t01",
            text: "混排测试 Hello",
            style: TextBoxOverlayView.Style(sizePoints: 20, argb: 0xff253247, bold: true, fontRequest: "NoteCoreMissingFont_T01")
        )
        XCTAssertTrue(overlay.isOpen)
        XCTAssertEqual(overlay.currentBoxId, "tb-t01")
        XCTAssertTrue(overlay.commitCurrent(forceFinish: true))
        XCTAssertEqual(committed?.0, "tb-t01")
        XCTAssertEqual(committed?.1, "混排测试 Hello")
        XCTAssertEqual(committed?.2, 20)
        XCTAssertEqual(committed?.3, true)
        XCTAssertEqual(committed?.4, true)

        // Verify real ImageResourceStore negative rejections, immutable PNG storage, and subsampled decode.
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = ImageResourceStore(baseDirectory: dir)
        XCTAssertThrowsError(try store.importData(Data()))
        XCTAssertThrowsError(try store.importData(Data("not-a-valid-image".utf8)))

        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 4, height: 4), format: {
            let fmt = UIGraphicsImageRendererFormat()
            fmt.scale = 1
            return fmt
        }())
        let pngData = renderer.pngData { ctx in
            UIColor.systemBlue.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 4, height: 4))
        }
        let meta = try store.importData(pngData)
        XCTAssertEqual(meta.format, .png)
        XCTAssertEqual(meta.pixelWidth, 4)
        XCTAssertEqual(meta.pixelHeight, 4)
        XCTAssertEqual(meta.exifOrientation, 1)
        XCTAssertEqual(meta.byteCount, pngData.count)
        let storedBytes = try Data(contentsOf: store.resourceURL(sha256: meta.sha256))
        XCTAssertEqual(storedBytes, pngData)
        let expectedSha = SHA256.hash(data: pngData).map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(meta.sha256, expectedSha)
        let decoded = try XCTUnwrap(store.decodeSubsampled(sha256: meta.sha256, maxPixelSize: 4))
        XCTAssertGreaterThan(decoded.size.width, 0)
        XCTAssertGreaterThan(decoded.size.height, 0)
        XCTAssertNil(store.decodeSubsampled(sha256: String(repeating: "0", count: 64), maxPixelSize: 4))

        // Verify shared-core NoteCanvasPrototype mixed-media exports compile and execute from Swift.
        let sharedFont = TextBoxFontRules.shared.resolve(
            requested: "NoteCoreMissingFont_T01",
            availableFonts: Set<String>(),
            fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT
        )
        XCTAssertTrue(sharedFont.substituted)
        XCTAssertEqual(sharedFont.requested, "NoteCoreMissingFont_T01")

        let notebook = try PagedPreviewNotebook.companion.create(
            documentId: "t01-mixed-compile",
            title: "T01",
            sessionNonce: "t01-nonce"
        )
        let textId = try XCTUnwrap(TextBoxSessionFacade.shared.createTextBox(
            notebook: notebook,
            x: 16,
            y: 24,
            width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
            height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT,
            text: "混排测试 Hello",
            style: TextBoxStyle(sizePoints: 20, argb: Int32(bitPattern: 0xff253247), bold: true, fontRequest: "NoteCoreMissingFont_T01"),
            compositionConfirmed: true
        ))
        let imageId = try XCTUnwrap(ImageOrderSessionFacade.shared.insertImage(
            notebook: notebook,
            sha256: meta.sha256,
            byteCount: Int64(meta.byteCount),
            format: .png,
            pixelWidth: Int32(meta.pixelWidth),
            pixelHeight: Int32(meta.pixelHeight),
            exifOrientation: Int32(meta.exifOrientation),
            topLeftX: 40,
            topLeftY: 60,
            maxDisplayWidth: 280
        ))
        let order = ImageOrderSessionFacade.shared.pageDrawOrder(notebook: notebook)
        XCTAssertEqual(order, [textId, imageId])
        XCTAssertTrue(ImageOrderSessionFacade.shared.sendToBack(notebook: notebook, id: imageId))
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: notebook), [imageId, textId])
    }

    @MainActor func testTextBoxTapCreateChineseImeGestureMutexCancelAndUndo() throws {
        let note = try PagedPreviewNotebook.companion.create(
            documentId: "t02-ime-edit",
            title: "T02 IME",
            sessionNonce: "t02-nonce"
        )
        let canvas = InkUIView(note: note)
        canvas.frame = CGRect(x: 0, y: 0, width: 600, height: 800)
        canvas.layoutSubviews()
        canvas.tool = .text

        var tappedPoint: CGPoint?
        canvas.onTextCanvasTap = { point in tappedPoint = point }

        // 1. Tap on page in .text tool mode triggers text creation tap without drawing ink.
        let tapTouch = SyntheticInkTouch(180, 220)
        canvas.touchesBegan([tapTouch], with: nil)
        canvas.touchesEnded([tapTouch], with: nil)
        let origin = try XCTUnwrap(tappedPoint)
        XCTAssertEqual(note.totalStrokeCount, 0)
        XCTAssertFalse(note.hasActiveStroke)

        let hostWindow = UIWindow(frame: CGRect(x: 0, y: 0, width: 600, height: 800))
        let overlay = TextBoxOverlayView(frame: CGRect(x: 0, y: 0, width: 360, height: 190))
        hostWindow.addSubview(overlay)
        hostWindow.makeKeyAndVisible()
        defer {
            overlay.removeFromSuperview()
            hostWindow.isHidden = true
        }
        overlay.onCreate = { x, y, text, style, confirmed in
            TextBoxSessionFacade.shared.createTextBox(
                notebook: note,
                x: x,
                y: y,
                width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
                height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT,
                text: text,
                style: style.toSharedStyle(),
                compositionConfirmed: confirmed
            )
        }
        overlay.onCommit = { id, text, style, confirmed in
            guard let existing = TextBoxSessionFacade.shared.findTextBox(notebook: note, id: id, availableFonts: Set<String>()) else {
                return false
            }
            return TextBoxSessionFacade.shared.updateTextBox(
                notebook: note,
                id: id,
                text: text,
                style: style.toSharedStyle(),
                x: existing.x,
                y: existing.y,
                width: existing.width,
                height: existing.height,
                compositionConfirmed: confirmed
            )
        }
        overlay.onDelete = { id in
            _ = TextBoxSessionFacade.shared.deleteTextBox(notebook: note, id: id)
        }

        // 2. Cancel during create-draft leaves document & undo stack untouched.
        overlay.openForCreate(at: origin)
        XCTAssertTrue(overlay.isOpen)
        XCTAssertTrue(overlay.isCreatingNew)
        overlay.textView.text = "临时取消草稿"
        overlay.cancelCurrent()
        XCTAssertFalse(overlay.isOpen)
        XCTAssertTrue(TextBoxSessionFacade.shared.listTextBoxes(notebook: note, availableFonts: Set<String>(), fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT).isEmpty)
        XCTAssertFalse(note.canUndo)

        // 3. Chinese IME composing guard + gesture switch mutex (no duplicate characters, no stray ink).
        overlay.openForCreate(at: origin)
        overlay.textView.setMarkedText("zhongwen", selectedRange: NSRange(location: 8, length: 0))
        XCTAssertFalse(overlay.isCompositionConfirmed)
        XCTAssertFalse(overlay.commitCurrent(forceFinish: false))
        XCTAssertEqual(note.lastFailure?.kind, .invalidInput)
        XCTAssertTrue(TextBoxSessionFacade.shared.listTextBoxes(notebook: note, availableFonts: Set<String>(), fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT).isEmpty)

        // Switch gesture on canvas while IME composing: canvas intercepts tap, creates 0 strokes, does not duplicate text.
        canvas.tool = .pen
        canvas.editingTextBoxActive = true
        var gestureTapCount = 0
        canvas.onTextCanvasTap = { _ in
            gestureTapCount += 1
            if !overlay.isCompositionConfirmed {
                // Keep composing draft without committing or duplicating.
                return
            }
            _ = overlay.commitAndClose(forceFinish: false)
        }
        let dragTouch = SyntheticInkTouch(240, 260)
        canvas.touchesBegan([dragTouch], with: nil)
        canvas.touchesMoved([dragTouch], with: nil)
        canvas.touchesEnded([dragTouch], with: nil)
        XCTAssertEqual(gestureTapCount, 1)
        XCTAssertEqual(note.totalStrokeCount, 0)
        XCTAssertFalse(note.hasActiveStroke)
        XCTAssertEqual(overlay.textView.text, "zhongwen")
        XCTAssertFalse(overlay.isCompositionConfirmed)

        // Confirm Chinese candidate via UITextInput: replaces marked text cleanly without duplication.
        overlay.textView.insertText("中文混排")
        XCTAssertTrue(overlay.isCompositionConfirmed)
        XCTAssertEqual(overlay.textView.text, "中文混排")

        // 4. Selection copy & paste via TextBoxOverlayView selection + UIPasteboard.
        let savedPasteboard = UIPasteboard.general.string
        defer { UIPasteboard.general.string = savedPasteboard }
        overlay.textView.selectedRange = NSRange(location: 0, length: 2)
        XCTAssertEqual(overlay.copySelection(), "中文")
        overlay.textView.selectedRange = NSRange(location: 4, length: 0)
        XCTAssertTrue(overlay.pasteAtSelection())
        XCTAssertEqual(overlay.textView.text, "中文混排中文")

        // 5. Size, color, bold style controls + confirm create.
        overlay.selectSize(26)
        overlay.selectColor(0xffce4d52)
        overlay.toggleBold()
        XCTAssertEqual(overlay.currentStyle.sizePoints, 26)
        XCTAssertEqual(overlay.currentStyle.argb, 0xffce4d52)
        XCTAssertTrue(overlay.currentStyle.bold)
        XCTAssertTrue(overlay.commitAndClose(forceFinish: true))
        XCTAssertFalse(overlay.isOpen)

        let created = try XCTUnwrap(TextBoxSessionFacade.shared.listTextBoxes(
            notebook: note,
            availableFonts: Set<String>(),
            fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT
        ).first)
        XCTAssertEqual(created.text, "中文混排中文")
        XCTAssertEqual(created.style.sizePoints, 26)
        XCTAssertEqual(created.style.argb, Int32(bitPattern: 0xffce4d52))
        XCTAssertTrue(created.style.bold)

        // 6. Cancel on edit preserves original text & style verbatim.
        overlay.openFor(id: created.id, text: created.text, style: .fromSharedStyle(created.style))
        overlay.textView.text = "被取消的修改"
        overlay.selectSize(14)
        overlay.selectColor(0xff21816b)
        overlay.toggleBold()
        overlay.cancelCurrent()
        let afterCancel = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: created.id, availableFonts: Set<String>()))
        XCTAssertEqual(afterCancel.text, "中文混排中文")
        XCTAssertEqual(afterCancel.style.sizePoints, 26)
        XCTAssertEqual(afterCancel.style.argb, Int32(bitPattern: 0xffce4d52))
        XCTAssertTrue(afterCancel.style.bold)

        // 7. Confirm edit, then single-step undo & redo revert/restore text + style atomically.
        overlay.openFor(id: created.id, text: created.text, style: .fromSharedStyle(created.style))
        overlay.textView.text = "中文混排中文-已确认"
        overlay.selectSize(14)
        overlay.selectColor(0xff3568be)
        overlay.toggleBold()
        XCTAssertTrue(overlay.commitAndClose(forceFinish: true))

        let edited = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: created.id, availableFonts: Set<String>()))
        XCTAssertEqual(edited.text, "中文混排中文-已确认")
        XCTAssertEqual(edited.style.sizePoints, 14)
        XCTAssertEqual(edited.style.argb, Int32(bitPattern: 0xff3568be))
        XCTAssertFalse(edited.style.bold)

        XCTAssertTrue(note.undo())
        let undoneEdit = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: created.id, availableFonts: Set<String>()))
        XCTAssertEqual(undoneEdit.text, "中文混排中文")
        XCTAssertEqual(undoneEdit.style.sizePoints, 26)
        XCTAssertEqual(undoneEdit.style.argb, Int32(bitPattern: 0xffce4d52))
        XCTAssertTrue(undoneEdit.style.bold)

        XCTAssertTrue(note.undo())
        XCTAssertNil(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: created.id, availableFonts: Set<String>()))

        XCTAssertTrue(note.redo())
        XCTAssertTrue(note.redo())
        let redone = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: created.id, availableFonts: Set<String>()))
        XCTAssertEqual(redone.text, "中文混排中文-已确认")
        XCTAssertEqual(redone.style.sizePoints, 14)
        XCTAssertEqual(redone.style.argb, Int32(bitPattern: 0xff3568be))
        XCTAssertFalse(redone.style.bold)
    }

    @MainActor func testTextBoxConfirmSaveAndFreshModelReopenExactUnicodeAndStyle() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let sampleText = "中文笔记 Hello 😀e\u{0301}"
        let first = PreviewModel(directory: dir)
        first.create()
        let note = try XCTUnwrap(first.current)
        let style = TextBoxOverlayView.Style(sizePoints: 26, argb: 0xffce4d52, bold: true, fontRequest: nil)
        let boxId = try XCTUnwrap(TextBoxSessionFacade.shared.createTextBox(
            notebook: note,
            x: 42,
            y: 64,
            width: 240,
            height: 88,
            text: sampleText,
            style: style.toSharedStyle(),
            compositionConfirmed: true
        ))
        let docId = note.documentId
        first.changed()
        first.close()
        try await eventually("textbox write acknowledged") {
            first.current == nil && first.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(first.beginOwnerRetirement(), .started)
        try await eventually("first model retired") { first.ownerRetirementStatus.phase == .retired }

        let fresh = PreviewModel(directory: dir)
        fresh.open(docId)
        try await eventually("fresh model reopened textbox note") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        let box = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: reopened, id: boxId, availableFonts: Set<String>()))
        XCTAssertEqual(box.text, sampleText)
        XCTAssertEqual(Array(box.text.utf16), Array(sampleText.utf16))
        XCTAssertEqual(box.style.sizePoints, 26)
        XCTAssertEqual(box.style.argb, Int32(bitPattern: 0xffce4d52))
        XCTAssertTrue(box.style.bold)
        XCTAssertEqual(box.x, 42)
        XCTAssertEqual(box.y, 64)

        // Render reopened page with textbox via real InkUIView to verify drawing path.
        let canvas = InkUIView(note: reopened)
        canvas.frame = CGRect(x: 0, y: 0, width: 400, height: 600)
        canvas.layoutSubviews()
        let renderer = UIGraphicsImageRenderer(size: canvas.bounds.size)
        let image = renderer.image { _ in
            canvas.draw(canvas.bounds)
        }
        XCTAssertGreaterThan(image.size.width, 0)
        XCTAssertGreaterThan(image.size.height, 0)

        fresh.close()
        try await eventually("fresh model closed") { fresh.current == nil && fresh.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("fresh model retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testTextBoxMissingFontSubstitutionOverflowNoticeAndPreservationAcrossMoveZoomReopen() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let missingFont = "NoteCoreMissingCJKFont_T03"
        let longText = "第一行缺失字体样本\n第二行超长溢出文本 ABCDEFGHIJKLMNOPQRSTUVWXYZ\n第三行必须原样保留不能截断或缩字"

        let first = PreviewModel(directory: dir)
        first.create()
        let note = try XCTUnwrap(first.current)
        let style = TextBoxOverlayView.Style(sizePoints: 26, argb: 0xff253247, bold: true, fontRequest: missingFont)
        let boxId = try XCTUnwrap(TextBoxSessionFacade.shared.createTextBox(
            notebook: note,
            x: 32,
            y: 48,
            width: 120,
            height: 40,
            text: longText,
            style: style.toSharedStyle(),
            compositionConfirmed: true
        ))

        // 1. Verify visible font substitution + overflow notice in TextBoxOverlayView without shrinking or truncating.
        let overlay = TextBoxOverlayView(frame: CGRect(x: 0, y: 0, width: 360, height: 200))
        overlay.openFor(id: boxId, text: longText, style: style, logicalBoxSize: CGSize(width: 120, height: 40))
        XCTAssertTrue(overlay.isFontSubstituted)
        XCTAssertTrue(overlay.isOverflowing)
        let notice = try XCTUnwrap(overlay.visibleNoticeText)
        XCTAssertTrue(notice.contains(missingFont), notice)
        XCTAssertTrue(notice.contains("超出逻辑框"), notice)
        XCTAssertEqual(overlay.currentStyle.fontRequest, missingFont)
        XCTAssertEqual(overlay.currentStyle.sizePoints, 26)
        XCTAssertEqual(overlay.textView.text, longText)
        overlay.cancelCurrent()

        // 2. Verify canvas diagnostics and offscreen rendering with fallback/overflow badge.
        let canvas = InkUIView(note: note)
        canvas.frame = CGRect(x: 0, y: 0, width: 420, height: 640)
        canvas.layoutSubviews()
        let initialDiag = try XCTUnwrap(canvas.textBoxRenderDiagnostics().first)
        XCTAssertEqual(initialDiag.id, boxId)
        XCTAssertTrue(initialDiag.substituted)
        XCTAssertTrue(initialDiag.overflowing)
        XCTAssertEqual(initialDiag.logicalRect, CGRect(x: 32, y: 48, width: 120, height: 40))
        XCTAssertEqual(initialDiag.fontRequest, missingFont)

        // 3. Move textbox: updates transform (x, y) while preserving logical box size, text, and fontRequest.
        XCTAssertTrue(TextBoxSessionFacade.shared.moveTextBox(notebook: note, id: boxId, newX: 110, newY: 145))
        let afterMove = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: boxId, availableFonts: Set<String>()))
        XCTAssertEqual(afterMove.x, 110)
        XCTAssertEqual(afterMove.y, 145)
        XCTAssertEqual(afterMove.width, 120)
        XCTAssertEqual(afterMove.height, 40)
        XCTAssertEqual(afterMove.text, longText)
        XCTAssertEqual(afterMove.style.fontRequest, missingFont)
        XCTAssertEqual(afterMove.style.sizePoints, 26)
        XCTAssertTrue(afterMove.style.bold)

        // 4. Viewport zoom in/out renders cleanly and never mutates canonical text, logicalBox, or fontRequest.
        let midX = canvas.bounds.midX
        let midY = canvas.bounds.midY
        canvas.viewport.gesture(oldX: midX, oldY: midY, newX: midX, newY: midY, ratio: 2.0)
        XCTAssertGreaterThan(canvas.viewport.zoom, 1.5)
        let zoomedInImage = UIGraphicsImageRenderer(size: canvas.bounds.size).image { _ in
            canvas.draw(canvas.bounds)
        }
        XCTAssertGreaterThan(zoomedInImage.size.width, 0)
        canvas.viewport.gesture(oldX: midX, oldY: midY, newX: midX, newY: midY, ratio: 0.35)
        let zoomedOutImage = UIGraphicsImageRenderer(size: canvas.bounds.size).image { _ in
            canvas.draw(canvas.bounds)
        }
        XCTAssertGreaterThan(zoomedOutImage.size.height, 0)
        let afterZoom = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: note, id: boxId, availableFonts: Set<String>()))
        XCTAssertEqual(afterZoom.text, longText)
        XCTAssertEqual(afterZoom.style.fontRequest, missingFont)
        XCTAssertEqual(afterZoom.width, 120)
        XCTAssertEqual(afterZoom.height, 40)

        // 5. Save, close, retire, and reopen in a fresh PreviewModel: exact preservation & diagnostics.
        let docId = note.documentId
        first.changed()
        first.close()
        try await eventually("t03 write acknowledged") {
            first.current == nil && first.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(first.beginOwnerRetirement(), .started)
        try await eventually("t03 first model retired") { first.ownerRetirementStatus.phase == .retired }

        let fresh = PreviewModel(directory: dir)
        fresh.open(docId)
        try await eventually("t03 fresh model reopened") { fresh.current != nil }
        let reopened = try XCTUnwrap(fresh.current)
        let reopenedBox = try XCTUnwrap(TextBoxSessionFacade.shared.findTextBox(notebook: reopened, id: boxId, availableFonts: Set<String>()))
        XCTAssertEqual(reopenedBox.text, longText)
        XCTAssertEqual(reopenedBox.style.fontRequest, missingFont)
        XCTAssertEqual(reopenedBox.style.sizePoints, 26)
        XCTAssertTrue(reopenedBox.style.bold)
        XCTAssertEqual(reopenedBox.x, 110)
        XCTAssertEqual(reopenedBox.y, 145)
        XCTAssertEqual(reopenedBox.width, 120)
        XCTAssertEqual(reopenedBox.height, 40)
        XCTAssertTrue(reopenedBox.resolvedFont.substituted)

        let freshCanvas = InkUIView(note: reopened)
        freshCanvas.frame = CGRect(x: 0, y: 0, width: 420, height: 640)
        freshCanvas.layoutSubviews()
        let reopenedDiag = try XCTUnwrap(freshCanvas.textBoxRenderDiagnostics().first)
        XCTAssertTrue(reopenedDiag.substituted)
        XCTAssertTrue(reopenedDiag.overflowing)
        XCTAssertEqual(reopenedDiag.logicalRect, CGRect(x: 110, y: 145, width: 120, height: 40))
        XCTAssertEqual(reopenedDiag.fontRequest, missingFont)

        fresh.close()
        try await eventually("t03 fresh model closed") { fresh.current == nil && fresh.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(fresh.beginOwnerRetirement(), .started)
        try await eventually("t03 fresh model retired") { fresh.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testTextBoxOverflowLiveToggleAndWritingEditingMutexRoundTrip() throws {
        let note = try PagedPreviewNotebook.companion.create(
            documentId: "t03-overflow-mutex",
            title: "T03 Mutex",
            sessionNonce: "t03-mutex-nonce"
        )
        let overlay = TextBoxOverlayView(frame: CGRect(x: 0, y: 0, width: 340, height: 190))
        let smallBox = CGSize(width: 110, height: 36)
        overlay.openForCreate(at: CGPoint(x: 20, y: 20), style: TextBoxOverlayView.Style(sizePoints: 18, argb: 0xff253247, bold: false, fontRequest: nil), logicalBoxSize: smallBox)

        // Short text does not overflow.
        overlay.textView.text = "短"
        overlay.textViewDidChange(overlay.textView)
        XCTAssertFalse(overlay.isOverflowing)
        XCTAssertNil(overlay.visibleNoticeText)

        // Long text triggers visible overflow notice without altering font size or text.
        let overflowingText = "这是一段明显超出110x36逻辑框的中文长文本内容，用于验证实时溢出检测"
        overlay.textView.text = overflowingText
        overlay.textViewDidChange(overlay.textView)
        XCTAssertTrue(overlay.isOverflowing)
        XCTAssertTrue(overlay.visibleNoticeText?.contains("超出逻辑框") == true)
        XCTAssertEqual(overlay.currentStyle.sizePoints, 18)
        XCTAssertEqual(overlay.textView.text, overflowingText)

        // Shortening text clears overflow notice.
        overlay.textView.text = "短"
        overlay.textViewDidChange(overlay.textView)
        XCTAssertFalse(overlay.isOverflowing)
        XCTAssertNil(overlay.visibleNoticeText)
        overlay.cancelCurrent()

        // Bidirectional writing/editing mutex on real InkUIView.
        let canvas = InkUIView(note: note)
        canvas.frame = CGRect(x: 0, y: 0, width: 500, height: 700)
        canvas.layoutSubviews()
        canvas.tool = .pen
        canvas.editingTextBoxActive = true

        let blockedTouch = SyntheticInkTouch(150, 200)
        canvas.touchesBegan([blockedTouch], with: nil)
        canvas.touchesMoved([blockedTouch], with: nil)
        canvas.touchesEnded([blockedTouch], with: nil)
        XCTAssertEqual(note.totalStrokeCount, 0)
        XCTAssertFalse(note.hasActiveStroke)

        // Exiting textbox editing restores normal pen writing cleanly.
        canvas.editingTextBoxActive = false
        XCTAssertTrue(canvas.beginInkForTesting(at: CGPoint(x: 80, y: 90), time: 1_000))
        canvas.moveInkForTesting(to: CGPoint(x: 140, y: 150), time: 2_000)
        canvas.endInkForTesting(at: CGPoint(x: 180, y: 190), time: 3_000)
        XCTAssertEqual(note.totalStrokeCount, 1)
        XCTAssertFalse(note.hasActiveStroke)

        // Active ink stroke cancelled cleanly when switching to text tool.
        XCTAssertTrue(canvas.beginInkForTesting(at: CGPoint(x: 100, y: 100), time: 4_000))
        XCTAssertTrue(note.hasActiveStroke)
        canvas.cancelInk()
        XCTAssertFalse(note.hasActiveStroke)
        XCTAssertEqual(note.totalStrokeCount, 1)
    }

    private func makeQuadrantCGImage(width: Int = 240, height: Int = 120) -> CGImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = false
        let img = UIGraphicsImageRenderer(size: CGSize(width: width, height: height), format: format).image { ctx in
            let hw = CGFloat(width) / 2
            let hh = CGFloat(height) / 2
            // Top-left: Red, Top-right: Green, Bottom-left: Blue, Bottom-right: Yellow
            UIColor(red: 1, green: 0, blue: 0, alpha: 1).setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: hw, height: hh))
            UIColor(red: 0, green: 1, blue: 0, alpha: 1).setFill()
            ctx.fill(CGRect(x: hw, y: 0, width: hw, height: hh))
            UIColor(red: 0, green: 0, blue: 1, alpha: 1).setFill()
            ctx.fill(CGRect(x: 0, y: hh, width: hw, height: hh))
            UIColor(red: 1, green: 1, blue: 0, alpha: 1).setFill()
            ctx.fill(CGRect(x: hw, y: hh, width: hw, height: hh))
        }
        return img.cgImage!
    }

    private func encodeImage(_ cgImage: CGImage, type: UTType, orientation: Int? = nil) throws -> Data {
        let data = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(data, type.identifier as CFString, 1, nil) else {
            throw NSError(domain: "T04Test", code: 1)
        }
        var props: [CFString: Any] = [:]
        if let orientation {
            props[kCGImagePropertyOrientation] = orientation
        }
        CGImageDestinationAddImage(dest, cgImage, props.isEmpty ? nil : props as CFDictionary)
        guard CGImageDestinationFinalize(dest) else {
            throw NSError(domain: "T04Test", code: 2)
        }
        return data as Data
    }

    private func sampleRGBA(_ image: UIImage, x: Int, y: Int) -> (r: Int, g: Int, b: Int, a: Int) {
        let cg = image.cgImage!
        var pixel = [UInt8](repeating: 0, count: 4)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let ctx = CGContext(
            data: &pixel,
            width: 1,
            height: 1,
            bitsPerComponent: 8,
            bytesPerRow: 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        ctx.draw(cg, in: CGRect(x: -x, y: -(cg.height - 1 - y), width: cg.width, height: cg.height))
        return (Int(pixel[0]), Int(pixel[1]), Int(pixel[2]), Int(pixel[3]))
    }

    @MainActor func testImageImportPngAndExifJpegThroughPreviewModelAndReopen() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let tempDir = directory(); defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let cg = makeQuadrantCGImage(width: 240, height: 120)
        let pngData = try encodeImage(cg, type: .png)
        let jpeg6Data = try encodeImage(cg, type: .jpeg, orientation: 6) // 90 deg CW: 240x120 raw -> 120x240 display
        let jpeg3Data = try encodeImage(cg, type: .jpeg, orientation: 3) // 180 deg
        let jpeg8Data = try encodeImage(cg, type: .jpeg, orientation: 8) // 270 deg CW: 240x120 raw -> 120x240 display

        let pngURL = tempDir.appendingPathComponent("sample.png")
        let jpeg6URL = tempDir.appendingPathComponent("sample-exif6.jpg")
        let jpeg3URL = tempDir.appendingPathComponent("sample-exif3.jpg")
        let jpeg8URL = tempDir.appendingPathComponent("sample-exif8.jpg")
        try pngData.write(to: pngURL)
        try jpeg6Data.write(to: jpeg6URL)
        try jpeg3Data.write(to: jpeg3URL)
        try jpeg8Data.write(to: jpeg8URL)

        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId

        let pngRes = try model.insertImage(from: pngURL, targetNote: note, topLeft: CGPoint(x: 20, y: 20), maxDisplayWidth: 240).get()
        let j6Res = try model.insertImage(from: jpeg6URL, targetNote: note, topLeft: CGPoint(x: 300, y: 20), maxDisplayWidth: 240).get()
        let j3Res = try model.insertImage(from: jpeg3URL, targetNote: note, topLeft: CGPoint(x: 20, y: 200), maxDisplayWidth: 240).get()
        let j8Res = try model.insertImage(from: jpeg8URL, targetNote: note, topLeft: CGPoint(x: 300, y: 300), maxDisplayWidth: 240).get()

        XCTAssertEqual(pngRes.meta.format, .png)
        XCTAssertEqual(pngRes.meta.exifOrientation, 1)
        XCTAssertEqual(pngRes.meta.pixelWidth, 240)
        XCTAssertEqual(pngRes.meta.pixelHeight, 120)
        XCTAssertEqual(pngRes.meta.sha256, ImageResourceStore.sha256Hex(pngData))
        XCTAssertEqual(try Data(contentsOf: model.imageStore.resourceURL(sha256: pngRes.meta.sha256)), pngData)

        XCTAssertEqual(j6Res.meta.format, .jpeg)
        XCTAssertEqual(j6Res.meta.exifOrientation, 6)
        XCTAssertEqual(j6Res.meta.sha256, ImageResourceStore.sha256Hex(jpeg6Data))
        XCTAssertEqual(try Data(contentsOf: model.imageStore.resourceURL(sha256: j6Res.meta.sha256)), jpeg6Data)

        XCTAssertEqual(j3Res.meta.exifOrientation, 3)
        XCTAssertEqual(j8Res.meta.exifOrientation, 8)

        // Subsampled decode must remain in raw unrotated coordinates (width > height) so transform applies EXIF strictly once.
        let sub6 = try XCTUnwrap(model.imageStore.decodeSubsampled(
            sha256: j6Res.meta.sha256,
            pixelWidth: 240,
            pixelHeight: 120,
            exifOrientation: 6,
            requiredWidth: 60,
            requiredHeight: 120
        ))
        let sub6CG = try XCTUnwrap(sub6.cgImage)
        XCTAssertGreaterThan(sub6CG.width, sub6CG.height)
        XCTAssertLessThanOrEqual(sub6CG.width, 120)
        XCTAssertLessThanOrEqual(sub6CG.height, 60)

        // Verify exact rendered pixel orientation through real InkUIView draw(_:).
        let canvas = InkUIView(note: note)
        canvas.imageStore = model.imageStore
        canvas.frame = CGRect(x: 0, y: 0, width: 600, height: 600)
        canvas.layoutSubviews()
        let pageBounds = canvas.viewport.pageWidth > 0 ? canvas.bounds : CGRect(x: 0, y: 0, width: 600, height: 600)
        let format = UIGraphicsImageRendererFormat(); format.scale = 1; format.opaque = true
        let rendered = UIGraphicsImageRenderer(size: pageBounds.size, format: format).image { _ in
            canvas.draw(pageBounds)
        }
        let j6ViewModel = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: j6Res.id))
        XCTAssertEqual(j6ViewModel.bounds.right - j6ViewModel.bounds.left, 120, accuracy: 0.5)
        XCTAssertEqual(j6ViewModel.bounds.bottom - j6ViewModel.bounds.top, 240, accuracy: 0.5)

        // Helper mapping page coordinates to view pixels on rendered InkUIView snapshot.
        func samplePage(_ px: CGFloat, _ py: CGFloat) -> (r: Int, g: Int, b: Int, a: Int) {
            let v = canvas.viewport.toView(x: Double(px), y: Double(py))
            return sampleRGBA(rendered, x: Int(round(v.x)), y: Int(round(v.y)))
        }
        // PNG (orientation 1) at (20,20) size 240x120: TL=Red, TR=Green, BL=Blue, BR=Yellow
        let pTL = samplePage(50, 50), pTR = samplePage(230, 50), pBL = samplePage(50, 110), pBR = samplePage(230, 110)
        XCTAssertGreaterThan(pTL.r, 180); XCTAssertLessThan(pTL.g, 80); XCTAssertLessThan(pTL.b, 80)
        XCTAssertGreaterThan(pTR.g, 180); XCTAssertLessThan(pTR.r, 80)
        XCTAssertGreaterThan(pBL.b, 180); XCTAssertLessThan(pBL.r, 80)
        XCTAssertGreaterThan(pBR.r, 180); XCTAssertGreaterThan(pBR.g, 180); XCTAssertLessThan(pBR.b, 80)

        // JPEG EXIF 6 (90 deg CW) at (300,20) display 120x240:
        // Raw TL(Red)->Display TR, Raw TR(Green)->Display BR, Raw BL(Blue)->Display TL, Raw BR(Yellow)->Display BL
        let j6TL = samplePage(330, 50), j6TR = samplePage(390, 50), j6BL = samplePage(330, 230), j6BR = samplePage(390, 230)
        XCTAssertGreaterThan(j6TL.b, 180); XCTAssertLessThan(j6TL.r, 80)
        XCTAssertGreaterThan(j6TR.r, 180); XCTAssertLessThan(j6TR.g, 80)
        XCTAssertGreaterThan(j6BL.r, 180); XCTAssertGreaterThan(j6BL.g, 180); XCTAssertLessThan(j6BL.b, 80)
        XCTAssertGreaterThan(j6BR.g, 180); XCTAssertLessThan(j6BR.r, 80)

        // Save, retire owner, and reopen in a brand-new PreviewModel backed by SQLite.
        model.close()
        try await eventually("t04 images saved") {
            model.current == nil && model.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("t04 model retired") { model.ownerRetirementStatus.phase == .retired }

        let reopenedModel = PreviewModel(directory: dir)
        reopenedModel.open(docId)
        try await eventually("t04 reopened note") { reopenedModel.current?.documentId == docId }
        let reopenedNote = try XCTUnwrap(reopenedModel.current)
        let reopenedImages = ImageOrderSessionFacade.shared.listImages(notebook: reopenedNote)
        XCTAssertEqual(reopenedImages.count, 4)

        let reopenedCanvas = InkUIView(note: reopenedNote)
        reopenedCanvas.imageStore = reopenedModel.imageStore
        reopenedCanvas.frame = CGRect(x: 0, y: 0, width: 600, height: 600)
        reopenedCanvas.layoutSubviews()
        let diags = reopenedCanvas.imageRenderDiagnostics()
        XCTAssertEqual(diags.count, 4)
        for d in diags {
            XCTAssertTrue(d.decodedAvailable)
            XCTAssertNotNil(d.decodedPixelSize)
        }
        let reopenedJ6 = try XCTUnwrap(reopenedImages.first { $0.id == j6Res.id })
        XCTAssertEqual(reopenedJ6.sha256, j6Res.meta.sha256)
        XCTAssertEqual(reopenedJ6.byteCount, Int64(jpeg6Data.count))
        XCTAssertEqual(reopenedJ6.format, .jpeg)
        XCTAssertEqual(reopenedJ6.exifOrientation, 6)
        XCTAssertEqual(reopenedJ6.pixelWidth, 240)
        XCTAssertEqual(reopenedJ6.pixelHeight, 120)

        let reopenedJ3 = try XCTUnwrap(reopenedImages.first { $0.id == j3Res.id })
        XCTAssertEqual(reopenedJ3.exifOrientation, 3)
        let reopenedJ8 = try XCTUnwrap(reopenedImages.first { $0.id == j8Res.id })
        XCTAssertEqual(reopenedJ8.exifOrientation, 8)
        let reopenedPng = try XCTUnwrap(reopenedImages.first { $0.id == pngRes.id })
        XCTAssertEqual(reopenedPng.sha256, pngRes.meta.sha256)
        XCTAssertEqual(reopenedPng.format, .png)

        reopenedModel.close()
        try await eventually("t04 reopened closed") {
            reopenedModel.current == nil && reopenedModel.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(reopenedModel.beginOwnerRetirement(), .started)
        try await eventually("t04 reopened retired") { reopenedModel.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testImageImportRejectsCorruptCancelOversizedAndReadOnlyWithoutHalfObject() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let tempDir = directory(); defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let baselineVersion = note.changeVersion

        // Empty / invalid magic bytes.
        XCTAssertThrowsError(try model.insertImageData(Data(), targetNote: note).get())
        XCTAssertThrowsError(try model.insertImageData(Data("fake-png-bytes".utf8), targetNote: note).get())

        // Truncated valid PNG and JPEG headers must be rejected before creating object or resource file.
        let cg = makeQuadrantCGImage(width: 120, height: 80)
        let fullPng = try encodeImage(cg, type: .png)
        let truncatedPng = fullPng.prefix(max(16, fullPng.count / 3))
        XCTAssertThrowsError(try model.insertImageData(Data(truncatedPng), targetNote: note).get())

        let fullJpeg = try encodeImage(cg, type: .jpeg, orientation: 6)
        let truncatedJpeg = fullJpeg.prefix(max(16, fullJpeg.count / 3))
        XCTAssertThrowsError(try model.insertImageData(Data(truncatedJpeg), targetNote: note).get())

        // Oversized bounded file read rejects without reading unbounded memory.
        let smallStore = ImageResourceStore(baseDirectory: tempDir, maxBytes: 64)
        let bigFile = tempDir.appendingPathComponent("big.png")
        try fullPng.write(to: bigFile)
        XCTAssertThrowsError(try smallStore.importFromFileURL(bigFile)) { err in
            XCTAssertEqual(err as? ImageResourceError, .oversized(maxBytes: 64))
        }

        // Existing resource digest mismatch must refuse silent reuse.
        let expectedSha = ImageResourceStore.sha256Hex(fullPng)
        let mismatchDir = tempDir.appendingPathComponent("mismatch", isDirectory: true)
        let mismatchStore = ImageResourceStore(baseDirectory: mismatchDir)
        let targetURL = mismatchStore.resourceURL(sha256: expectedSha)
        try FileManager.default.createDirectory(at: targetURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data("corrupted-existing-blob".utf8).write(to: targetURL)
        XCTAssertThrowsError(try mismatchStore.importData(fullPng)) { err in
            XCTAssertEqual(err as? ImageResourceError, .existingDigestMismatch)
        }

        // Read-only mode refuses image insertion with zero object/resource mutation.
        XCTAssertTrue(note.setReadOnly(value: true))
        XCTAssertThrowsError(try model.insertImageData(fullPng, targetNote: note).get())
        XCTAssertTrue(note.setReadOnly(value: false))

        // Verify system pickers configuration and cancel callbacks leave zero half-objects.
        var docCancelled = false
        let docPicker = SystemImageDocumentPicker(onPick: { _ in XCTFail("unexpected pick") }, onCancel: { docCancelled = true })
        let docCoord = docPicker.makeCoordinator()
        let docVC = docPicker.makeConfiguredController(delegate: docCoord)
        XCTAssertFalse(docVC.allowsMultipleSelection)
        docCoord.documentPickerWasCancelled(docVC)
        XCTAssertTrue(docCancelled)

        var photosCancelled = false
        let photosPicker = SystemPhotoLibraryPicker(maxBytes: 1024 * 1024, onResult: { _ in XCTFail("unexpected pick") }, onCancel: { photosCancelled = true })
        let photosCoord = photosPicker.makeCoordinator()
        let photosVC = photosPicker.makeConfiguredController(delegate: photosCoord)
        XCTAssertEqual(photosVC.configuration.selectionLimit, 1)
        XCTAssertEqual(photosVC.configuration.preferredAssetRepresentationMode, .current)
        photosCoord.picker(photosVC, didFinishPicking: [])
        XCTAssertTrue(photosCancelled)

        // Confirm zero objects inserted, zero resources created, and version untouched across all rejections.
        XCTAssertTrue(ImageOrderSessionFacade.shared.listImages(notebook: note).isEmpty)
        XCTAssertEqual(note.changeVersion, baselineVersion)
        let resDir = dir.appendingPathComponent("resources", isDirectory: true)
        let storedFiles = (try? FileManager.default.contentsOfDirectory(atPath: resDir.path)) ?? []
        XCTAssertTrue(storedFiles.isEmpty)

        // Stale targetNote rejection after closing note.
        model.close()
        try await eventually("t04 neg closed") {
            model.current == nil && model.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertThrowsError(try model.insertImageData(fullPng, targetNote: note).get())
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("t04 neg retired") { model.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testImageMoveScaleRotateZOrderDeleteStepwiseUndoRedoAndReopen() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let docId = note.documentId

        // Create overlapping ink stroke (blue, thick) and text box ("重叠文字") first.
        XCTAssertTrue(note.selectPen(argb: Int32(bitPattern: 0xff0000ff), width: 14, kind: .monoline))
        XCTAssertTrue(note.beginStroke(x: 80, y: 120, pressure: 0.5, timeMicros: 1))
        XCTAssertTrue(note.endStroke(x: 240, y: 120, pressure: 0.5, timeMicros: 2))
        let strokeId = note.stroke(index: 0).id.value

        let textId = try XCTUnwrap(TextBoxSessionFacade.shared.createTextBox(
            notebook: note,
            x: 80,
            y: 80,
            width: 180,
            height: 80,
            text: "重叠文字 Hello",
            style: TextBoxStyle(sizePoints: 20, argb: Int32(bitPattern: 0xff008000), bold: true, fontRequest: nil),
            compositionConfirmed: true
        ))

        // Insert opaque solid red 160x80 PNG image overlapping ink & text.
        let redFmt = UIGraphicsImageRendererFormat(); redFmt.scale = 1; redFmt.opaque = true
        let redPng = UIGraphicsImageRenderer(size: CGSize(width: 160, height: 80), format: redFmt).pngData { ctx in
            UIColor(red: 1, green: 0, blue: 0, alpha: 1).setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 160, height: 80))
        }
        let imgRes = try model.insertImageData(redPng, targetNote: note, topLeft: CGPoint(x: 100, y: 80), maxDisplayWidth: 160).get()
        let imgId = imgRes.id
        let initialImg = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note), [strokeId, textId, imgId])

        // Wire real InkUIView for drag move & pixel Z-order checks.
        let canvas = InkUIView(note: note)
        canvas.imageStore = model.imageStore
        canvas.frame = CGRect(x: 0, y: 0, width: 600, height: 600)
        canvas.layoutSubviews()
        canvas.tool = .image
        var lastSelected: String? = "unset"
        canvas.onImageSelected = { hit in lastSelected = hit?.id }
        canvas.onImageMoved = { id, dx, dy in
            XCTAssertTrue(ImageOrderSessionFacade.shared.moveImage(notebook: note, id: id, dx: dx, dy: dy))
        }

        // 1. Tapping empty paper background must NOT select anything.
        let bgViewPt = canvas.viewport.toView(x: 450, y: 450)
        let bgTouch = SyntheticInkTouch(bgViewPt.x, 1.0)
        bgTouch.position = CGPoint(x: bgViewPt.x, y: bgViewPt.y)
        canvas.touchesBegan([bgTouch], with: nil)
        canvas.touchesEnded([bgTouch], with: nil)
        XCTAssertNil(lastSelected)
        XCTAssertNil(canvas.selectedImageId)

        // 2. Drag move image by (+20, +10) in page coordinates through real InkUIView touch handlers.
        let startView = canvas.viewport.toView(x: 150, y: 120)
        let endView = canvas.viewport.toView(x: 170, y: 130)
        let dragTouch = SyntheticInkTouch(startView.x, 2.0)
        dragTouch.position = CGPoint(x: startView.x, y: startView.y)
        canvas.touchesBegan([dragTouch], with: nil)
        XCTAssertEqual(canvas.selectedImageId, imgId)
        XCTAssertEqual(lastSelected, imgId)
        dragTouch.position = CGPoint(x: endView.x, y: endView.y)
        dragTouch.seconds = 2.1
        canvas.touchesMoved([dragTouch], with: nil)
        dragTouch.seconds = 2.2
        canvas.touchesEnded([dragTouch], with: nil)

        let afterMove = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(afterMove.bounds.left, initialImg.bounds.left + 20, accuracy: 0.75)
        XCTAssertEqual(afterMove.bounds.top, initialImg.bounds.top + 10, accuracy: 0.75)

        // 3. Uniform scale (1.25x): aspect ratio preserved.
        XCTAssertTrue(ImageOrderSessionFacade.shared.scaleImage(notebook: note, id: imgId, scaleFactor: 1.25))
        let afterScale = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        let scaledW = afterScale.bounds.right - afterScale.bounds.left
        let scaledH = afterScale.bounds.bottom - afterScale.bounds.top
        XCTAssertEqual(scaledW, 160 * 1.25, accuracy: 0.5)
        XCTAssertEqual(scaledH, 80 * 1.25, accuracy: 0.5)
        XCTAssertEqual(scaledW / scaledH, 2.0, accuracy: 0.01)

        // 4. Rotate 90 degrees around center: width and height swap.
        XCTAssertTrue(ImageOrderSessionFacade.shared.rotateImage(notebook: note, id: imgId, rotationDegrees: 90.0))
        let afterRotate = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        let rotW = afterRotate.bounds.right - afterRotate.bounds.left
        let rotH = afterRotate.bounds.bottom - afterRotate.bounds.top
        XCTAssertEqual(rotW, scaledH, accuracy: 0.5)
        XCTAssertEqual(rotH, scaledW, accuracy: 0.5)

        // Helper: render InkUIView and sample the blue ink overlap point (200, 120).
        func sampleInkOverlap() -> (r: Int, g: Int, b: Int, a: Int) {
            let fmt = UIGraphicsImageRendererFormat(); fmt.scale = 1; fmt.opaque = true
            let img = UIGraphicsImageRenderer(size: canvas.bounds.size, format: fmt).image { _ in
                canvas.draw(canvas.bounds)
            }
            let vp = canvas.viewport.toView(x: 200, y: 120)
            return sampleRGBA(img, x: Int(round(vp.x)), y: Int(round(vp.y)))
        }

        // 5. Send image to back -> ink draws ON TOP of image (blue pixel visible over red image).
        XCTAssertTrue(ImageOrderSessionFacade.shared.sendToBack(notebook: note, id: imgId))
        let afterBackOrder = ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note)
        XCTAssertEqual(afterBackOrder, [imgId, strokeId, textId])
        let backPixel = sampleInkOverlap()
        XCTAssertGreaterThan(backPixel.b, 180)
        XCTAssertLessThan(backPixel.r, 80)

        // 6. Bring image to front -> image draws ON TOP of ink (red pixel covers blue ink).
        XCTAssertTrue(ImageOrderSessionFacade.shared.bringToFront(notebook: note, id: imgId))
        let afterFrontOrder = ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note)
        XCTAssertEqual(afterFrontOrder, [strokeId, textId, imgId])
        let frontPixel = sampleInkOverlap()
        XCTAssertGreaterThan(frontPixel.r, 180)
        XCTAssertLessThan(frontPixel.b, 80)

        // 7. Delete image.
        XCTAssertTrue(ImageOrderSessionFacade.shared.deleteImage(notebook: note, id: imgId))
        XCTAssertNil(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))

        // 8. Stepwise undo all 6 steps back to initial insert.
        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo delete
        XCTAssertNotNil(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note), [strokeId, textId, imgId])

        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo bringToFront
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note), [imgId, strokeId, textId])

        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo sendToBack
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note), [strokeId, textId, imgId])

        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo rotate
        let undoRotate = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(undoRotate.bounds.right - undoRotate.bounds.left, scaledW, accuracy: 0.5)

        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo scale
        let undoScale = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(undoScale.bounds.left, afterMove.bounds.left, accuracy: 0.5)

        XCTAssertTrue(note.edit(request: PreviewEditUndo.shared).accepted) // undo move
        let undoMove = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        XCTAssertEqual(undoMove.bounds.left, initialImg.bounds.left, accuracy: 0.5)
        XCTAssertEqual(undoMove.bounds.top, initialImg.bounds.top, accuracy: 0.5)

        // 9. Stepwise redo move -> scale -> rotate -> sendToBack (keep image behind ink & text for reopen verification).
        XCTAssertTrue(note.edit(request: PreviewEditRedo.shared).accepted) // redo move
        XCTAssertTrue(note.edit(request: PreviewEditRedo.shared).accepted) // redo scale
        XCTAssertTrue(note.edit(request: PreviewEditRedo.shared).accepted) // redo rotate
        XCTAssertTrue(note.edit(request: PreviewEditRedo.shared).accepted) // redo sendToBack
        let expectedBeforeSave = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: imgId))
        let expectedOrder = ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note)
        XCTAssertEqual(expectedOrder, [imgId, strokeId, textId])

        // 10. Save, close, retire owner, and reopen in fresh PreviewModel to verify order, affine geometry, and SHA-256.
        model.changed()
        model.close()
        try await eventually("t05 saved") {
            model.current == nil && model.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("t05 retired") { model.ownerRetirementStatus.phase == .retired }

        let reopenedModel = PreviewModel(directory: dir)
        reopenedModel.open(docId)
        try await eventually("t05 reopened") { reopenedModel.current?.documentId == docId }
        let reopenedNote = try XCTUnwrap(reopenedModel.current)
        XCTAssertEqual(ImageOrderSessionFacade.shared.pageDrawOrder(notebook: reopenedNote), expectedOrder)
        let reopenedImg = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: reopenedNote, id: imgId))
        XCTAssertEqual(reopenedImg.sha256, imgRes.meta.sha256)
        XCTAssertEqual(reopenedImg.byteCount, Int64(redPng.count))
        XCTAssertEqual(reopenedImg.transform.a, expectedBeforeSave.transform.a, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.transform.b, expectedBeforeSave.transform.b, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.transform.c, expectedBeforeSave.transform.c, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.transform.d, expectedBeforeSave.transform.d, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.transform.tx, expectedBeforeSave.transform.tx, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.transform.ty, expectedBeforeSave.transform.ty, accuracy: 1e-6)
        XCTAssertEqual(reopenedImg.bounds.left, expectedBeforeSave.bounds.left, accuracy: 1e-4)
        XCTAssertEqual(reopenedImg.bounds.top, expectedBeforeSave.bounds.top, accuracy: 1e-4)
        XCTAssertEqual(reopenedImg.bounds.right, expectedBeforeSave.bounds.right, accuracy: 1e-4)
        XCTAssertEqual(reopenedImg.bounds.bottom, expectedBeforeSave.bounds.bottom, accuracy: 1e-4)

        reopenedModel.close()
        try await eventually("t05 reopened closed") {
            reopenedModel.current == nil && reopenedModel.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(reopenedModel.beginOwnerRetirement(), .started)
        try await eventually("t05 reopened retired") { reopenedModel.ownerRetirementStatus.phase == .retired }
    }

    @MainActor func testImageSelectionRejectsBackgroundReadOnlyAndCancelledDrag() async throws {
        let dir = directory(); defer { try? FileManager.default.removeItem(at: dir) }
        let model = PreviewModel(directory: dir)
        model.create()
        let note = try XCTUnwrap(model.current)
        let fmt = UIGraphicsImageRendererFormat(); fmt.scale = 1; fmt.opaque = true
        let png = UIGraphicsImageRenderer(size: CGSize(width: 100, height: 100), format: fmt).pngData { ctx in
            UIColor.systemTeal.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 100, height: 100))
        }
        let res = try model.insertImageData(png, targetNote: note, topLeft: CGPoint(x: 50, y: 50), maxDisplayWidth: 100).get()
        let before = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: res.id))

        let canvas = InkUIView(note: note)
        canvas.imageStore = model.imageStore
        canvas.frame = CGRect(x: 0, y: 0, width: 600, height: 600)
        canvas.layoutSubviews()
        canvas.tool = .image
        var movedCalls = 0
        canvas.onImageMoved = { _, _, _ in movedCalls += 1 }

        // Select image, then cancel drag mid-gesture: must not invoke onImageMoved or mutate geometry.
        let p0 = canvas.viewport.toView(x: 80, y: 80)
        let p1 = canvas.viewport.toView(x: 160, y: 140)
        let drag = SyntheticInkTouch(p0.x, 1.0)
        drag.position = CGPoint(x: p0.x, y: p0.y)
        canvas.touchesBegan([drag], with: nil)
        XCTAssertEqual(canvas.selectedImageId, res.id)
        drag.position = CGPoint(x: p1.x, y: p1.y)
        drag.seconds = 1.1
        canvas.touchesMoved([drag], with: nil)
        drag.seconds = 1.2
        canvas.touchesCancelled([drag], with: nil)
        XCTAssertEqual(movedCalls, 0)
        let afterCancel = try XCTUnwrap(ImageOrderSessionFacade.shared.findImage(notebook: note, id: res.id))
        XCTAssertEqual(afterCancel.bounds.left, before.bounds.left, accuracy: 1e-6)

        // Tap background clears selection without mutating anything.
        let bg = canvas.viewport.toView(x: 400, y: 400)
        let bgTouch = SyntheticInkTouch(bg.x, 2.0)
        bgTouch.position = CGPoint(x: bg.x, y: bg.y)
        canvas.touchesBegan([bgTouch], with: nil)
        canvas.touchesEnded([bgTouch], with: nil)
        XCTAssertNil(canvas.selectedImageId)

        // Read-only mode blocks selection, transform, z-order, and delete.
        XCTAssertTrue(note.setReadOnly(value: true))
        let roTouch = SyntheticInkTouch(p0.x, 3.0)
        roTouch.position = CGPoint(x: p0.x, y: p0.y)
        canvas.touchesBegan([roTouch], with: nil)
        canvas.touchesEnded([roTouch], with: nil)
        XCTAssertNil(canvas.selectedImageId)
        XCTAssertFalse(ImageOrderSessionFacade.shared.moveImage(notebook: note, id: res.id, dx: 10, dy: 10))
        XCTAssertFalse(ImageOrderSessionFacade.shared.scaleImage(notebook: note, id: res.id, scaleFactor: 1.5))
        XCTAssertFalse(ImageOrderSessionFacade.shared.rotateImage(notebook: note, id: res.id, rotationDegrees: 90))
        XCTAssertFalse(ImageOrderSessionFacade.shared.sendToBack(notebook: note, id: res.id))
        XCTAssertFalse(ImageOrderSessionFacade.shared.deleteImage(notebook: note, id: res.id))

        model.close()
        try await eventually("t05 neg closed") {
            model.current == nil && model.ownerRetirementStatus.pendingWrites == 0
        }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually("t05 neg retired") { model.ownerRetirementStatus.phase == .retired }
    }
}
